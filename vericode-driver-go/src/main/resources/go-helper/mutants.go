package main

import (
	"bytes"
	"encoding/json"
	"go/ast"
	"go/constant"
	"go/format"
	"go/parser"
	"go/printer"
	"go/token"
	"go/types"
	"strconv"
	"strings"
)

type genMutantsRequest struct {
	WorkspaceRoot string `json:"workspaceRoot"`
	CapsuleFile   string `json:"capsuleFile"`
	EntryMethod   string `json:"entryMethod"`
}

func runGenMutants(raw []byte) (MutantPlan, error) {
	var req genMutantsRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return MutantPlan{}, err
	}
	loader := newModuleTypeLoader(req.WorkspaceRoot)
	loaded, file, err := loader.loadForFile(req.CapsuleFile)
	if err != nil {
		return MutantPlan{}, err
	}

	m := &mutantRewriter{
		fset:         loader.fset,
		loaded:       loaded,
		importByPath: buildImportPathToAlias(file),
		mutants:      make([]MutantSite, 0),
	}

	for _, decl := range file.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if !ok || fn.Body == nil {
			continue
		}
		m.rewriteBlock(fn.Body, fn.Type)
	}

	injectMutantRuntime(file)

	var preservedComments []*ast.CommentGroup
	for _, cg := range file.Comments {
		txt := cg.Text()
		if strings.HasPrefix(txt, "go:build") || strings.HasPrefix(txt, "+build") {
			preservedComments = append(preservedComments, cg)
		}
	}
	file.Comments = preservedComments

	var buf bytes.Buffer
	if err := printer.Fprint(&buf, token.NewFileSet(), file); err != nil {
		return MutantPlan{}, err
	}
	src := buf.String()
	if formatted, fmtErr := format.Source(buf.Bytes()); fmtErr == nil {
		src = string(formatted)
	}

	return MutantPlan{
		PackageName:        file.Name.Name,
		InstrumentedSource: src,
		Mutants:            m.mutants,
	}, nil
}

type mutantRewriter struct {
	fset         *token.FileSet
	loaded       *loadedPackage
	importByPath map[string]string
	counter      int
	mutants      []MutantSite
}

func (m *mutantRewriter) nextMutant(pos token.Pos, mutator, desc string, isErrRet bool) string {
	m.counter++
	id := "M" + strconv.Itoa(m.counter)
	line := 1
	if pos.IsValid() {
		line = m.fset.Position(pos).Line
	}
	m.mutants = append(m.mutants, MutantSite{
		ID:            id,
		Line:          line,
		Mutator:       mutator,
		Description:   desc,
		IsErrorReturn: isErrRet,
	})
	return id
}

func (m *mutantRewriter) rewriteBlock(block *ast.BlockStmt, ft *ast.FuncType) {
	if block == nil {
		return
	}
	for i, stmt := range block.List {
		block.List[i] = m.rewriteStmt(stmt, ft)
	}
}

func (m *mutantRewriter) rewriteStmt(stmt ast.Stmt, ft *ast.FuncType) ast.Stmt {
	if stmt == nil {
		return nil
	}
	switch s := stmt.(type) {
	case *ast.BlockStmt:
		m.rewriteBlock(s, ft)
	case *ast.DeclStmt:
		if gd, ok := s.Decl.(*ast.GenDecl); ok && gd.Tok == token.VAR {
			for _, spec := range gd.Specs {
				if vs, ok := spec.(*ast.ValueSpec); ok {
					for i, val := range vs.Values {
						vs.Values[i] = m.rewriteExpr(val, ft, true)
					}
				}
			}
		}
	case *ast.AssignStmt:
		for i, rhs := range s.Rhs {
			s.Rhs[i] = m.rewriteExpr(rhs, ft, true)
		}
	case *ast.ExprStmt:
		s.X = m.rewriteExpr(s.X, ft, true)
	case *ast.ReturnStmt:
		origLastIsNil := false
		if len(s.Results) > 0 {
			if id, ok := unwrapParens(s.Results[len(s.Results)-1]).(*ast.Ident); ok && id.Name == "nil" {
				origLastIsNil = true
			}
		}
		for i, res := range s.Results {
			s.Results[i] = m.rewriteExpr(res, ft, true)
		}
		slots := funcTypeReturnSlots(ft)
		singleForward := len(s.Results) == 1 && len(slots) > 1
		if len(s.Results) > 0 && !singleForward && isErrorReturnFuncType(ft) && !origLastIsNil {
			lastIdx := len(s.Results) - 1
			id := m.nextMutant(s.Pos(), "ERROR_RETURN", "Suppress error return -> nil", true)
			s.Results[lastIdx] = wrapErrorReturnClosure(id, s.Results[lastIdx])
		}
	case *ast.IfStmt:
		if s.Init != nil {
			s.Init = m.rewriteStmt(s.Init, ft)
		}
		if s.Cond != nil {
			condPos := s.Cond.Pos()
			condExpr := m.rewriteExpr(s.Cond, ft, true)
			id := m.nextMutant(condPos, "IF_COND", "Negate if condition", false)
			s.Cond = wrapIfCondCall(id, condExpr, m.isNamedBoolExpr(s.Cond))
		}
		m.rewriteBlock(s.Body, ft)
		if s.Else != nil {
			s.Else = m.rewriteStmt(s.Else, ft)
		}
	case *ast.ForStmt:
		if s.Init != nil {
			s.Init = m.rewriteStmt(s.Init, ft)
		}
		if s.Cond != nil {
			s.Cond = m.rewriteExpr(s.Cond, ft, true)
		}
		if s.Post != nil {
			s.Post = m.rewriteStmt(s.Post, ft)
		}
		m.rewriteBlock(s.Body, ft)
	case *ast.RangeStmt:
		s.X = m.rewriteExpr(s.X, ft, true)
		m.rewriteBlock(s.Body, ft)
	case *ast.SwitchStmt:
		if s.Init != nil {
			s.Init = m.rewriteStmt(s.Init, ft)
		}
		if s.Tag != nil {
			s.Tag = m.rewriteExpr(s.Tag, ft, true)
		}
		if s.Body != nil {
			allowBoolLit := s.Tag == nil
			for _, item := range s.Body.List {
				cc, ok := item.(*ast.CaseClause)
				if !ok {
					continue
				}
				for i, ce := range cc.List {
					cc.List[i] = m.rewriteExpr(ce, ft, allowBoolLit)
				}
				for i, bStmt := range cc.Body {
					cc.Body[i] = m.rewriteStmt(bStmt, ft)
				}
			}
		}
	case *ast.TypeSwitchStmt:
		if s.Init != nil {
			s.Init = m.rewriteStmt(s.Init, ft)
		}
		if s.Body != nil {
			for _, item := range s.Body.List {
				cc, ok := item.(*ast.CaseClause)
				if !ok {
					continue
				}
				for i, bStmt := range cc.Body {
					cc.Body[i] = m.rewriteStmt(bStmt, ft)
				}
			}
		}
	case *ast.DeferStmt:
		if s.Call != nil {
			s.Call = m.rewriteExpr(s.Call, ft, true).(*ast.CallExpr)
		}
	case *ast.LabeledStmt:
		s.Stmt = m.rewriteStmt(s.Stmt, ft)
	}
	return stmt
}

func (m *mutantRewriter) rewriteExpr(expr ast.Expr, ft *ast.FuncType, allowBoolLit bool) ast.Expr {
	if expr == nil {
		return nil
	}
	switch e := expr.(type) {
	case *ast.Ident:
		if allowBoolLit && (e.Name == "true" || e.Name == "false") && m.isUniverseBool(e) {
			flipped := "false"
			if e.Name == "false" {
				flipped = "true"
			}
			retType := m.boolReturnTypeName(e)
			id := m.nextMutant(e.Pos(), "BOOL_LITERAL", e.Name+" -> "+flipped, false)
			return wrapBoolLiteralClosure(retType, id, ast.NewIdent(flipped), ast.NewIdent(e.Name))
		}
		return e
	case *ast.ParenExpr:
		e.X = m.rewriteExpr(e.X, ft, allowBoolLit)
		return e
	case *ast.UnaryExpr:
		if m.isCompileTimeConstant(e) {
			return e
		}
		if e.Op == token.AND {
			return e
		}
		origXConst := m.isCompileTimeConstant(e.X)
		e.X = m.rewriteExpr(e.X, ft, allowBoolLit)
		if e.Op == token.NOT {
			retType := m.boolReturnTypeName(e)
			id := m.nextMutant(e.Pos(), "LOGICAL_NOT", "!x -> x", false)
			return wrapUnaryNotClosure(retType, id, e.X, origXConst)
		}
		return e
	case *ast.BinaryExpr:
		if m.isCompileTimeConstant(e) {
			return e
		}
		origPos := e.Pos()
		origXConstOrNil := m.isConstantOrNilExpr(e.X)
		origYConstOrNil := m.isConstantOrNilExpr(e.Y)
		origYZero := m.isConstantZero(e.Y)

		e.X = m.rewriteExpr(e.X, ft, allowBoolLit)
		e.Y = m.rewriteExpr(e.Y, ft, allowBoolLit)

		if e.Op == token.LAND || e.Op == token.LOR {
			flippedOp := token.LOR
			if e.Op == token.LOR {
				flippedOp = token.LAND
			}
			retType := m.boolReturnTypeName(e)
			id := m.nextMutant(origPos, "LOGICAL", e.Op.String()+" -> "+flippedOp.String(), false)
			return wrapLogicalClosure(retType, id, e.Op, flippedOp, e.X, e.Y, origXConstOrNil, origYConstOrNil)
		}
		if flippedOp, kind, ok := flipRelationalOp(e.Op); ok {
			retType := m.boolReturnTypeName(e)
			id := m.nextMutant(origPos, kind, e.Op.String()+" -> "+flippedOp.String(), false)
			return wrapBinaryClosure(retType, id, e.Op, flippedOp, e.X, e.Y, origXConstOrNil, origYConstOrNil)
		}
		if flippedOp, ok := m.flipArithmeticOp(e, origYZero); ok {
			retType, typeOk := m.concreteNumericTypeName(e)
			if typeOk {
				id := m.nextMutant(origPos, "ARITHMETIC", e.Op.String()+" -> "+flippedOp.String(), false)
				return wrapBinaryClosure(retType, id, e.Op, flippedOp, e.X, e.Y, origXConstOrNil, origYConstOrNil)
			}
		}
		return e
	case *ast.CallExpr:
		e.Fun = m.rewriteExpr(e.Fun, ft, false)
		for i, arg := range e.Args {
			e.Args[i] = m.rewriteExpr(arg, ft, true)
		}
		return e
	case *ast.SelectorExpr:
		e.X = m.rewriteExpr(e.X, ft, false)
		return e
	case *ast.IndexExpr:
		e.X = m.rewriteExpr(e.X, ft, false)
		e.Index = m.rewriteExpr(e.Index, ft, true)
		return e
	case *ast.SliceExpr:
		e.X = m.rewriteExpr(e.X, ft, false)
		e.Low = m.rewriteExpr(e.Low, ft, true)
		e.High = m.rewriteExpr(e.High, ft, true)
		e.Max = m.rewriteExpr(e.Max, ft, true)
		return e
	case *ast.CompositeLit:
		for i, elt := range e.Elts {
			if kv, ok := elt.(*ast.KeyValueExpr); ok {
				kv.Value = m.rewriteExpr(kv.Value, ft, true)
			} else {
				e.Elts[i] = m.rewriteExpr(elt, ft, true)
			}
		}
		return e
	case *ast.FuncLit:
		if e.Body != nil {
			m.rewriteBlock(e.Body, e.Type)
		}
		return e
	case *ast.TypeAssertExpr:
		e.X = m.rewriteExpr(e.X, ft, false)
		return e
	case *ast.StarExpr:
		e.X = m.rewriteExpr(e.X, ft, false)
		return e
	default:
		return expr
	}
}

func (m *mutantRewriter) isCompileTimeConstant(expr ast.Expr) bool {
	if m.loaded == nil || m.loaded.info == nil {
		return false
	}
	tv, ok := m.loaded.info.Types[expr]
	return ok && tv.Value != nil
}

func (m *mutantRewriter) isConstantOrNilExpr(expr ast.Expr) bool {
	if id, ok := unwrapParens(expr).(*ast.Ident); ok && id.Name == "nil" {
		return true
	}
	return m.isCompileTimeConstant(expr)
}

func (m *mutantRewriter) isConstantZero(expr ast.Expr) bool {
	if m.loaded == nil || m.loaded.info == nil {
		return false
	}
	tv, ok := m.loaded.info.Types[expr]
	if !ok || tv.Value == nil {
		return false
	}
	if tv.Value.Kind() != constant.Int && tv.Value.Kind() != constant.Float {
		return false
	}
	return constant.Sign(tv.Value) == 0
}

func (m *mutantRewriter) isUniverseBool(id *ast.Ident) bool {
	if m.loaded != nil && m.loaded.info != nil {
		if obj := m.loaded.info.Uses[id]; obj != nil {
			return obj == types.Universe.Lookup("true") || obj == types.Universe.Lookup("false")
		}
	}
	return true
}

func (m *mutantRewriter) isNamedBoolExpr(expr ast.Expr) string {
	if m.loaded == nil || m.loaded.info == nil {
		return ""
	}
	tv, ok := m.loaded.info.Types[expr]
	if !ok || tv.Type == nil {
		return ""
	}
	if named, ok := tv.Type.(*types.Named); ok {
		if s, ok := m.formatType(named); ok {
			return s
		}
	}
	return ""
}

func (m *mutantRewriter) boolReturnTypeName(expr ast.Expr) string {
	if named := m.isNamedBoolExpr(expr); named != "" {
		return named
	}
	return "bool"
}

func (m *mutantRewriter) concreteNumericTypeName(expr ast.Expr) (string, bool) {
	if m.loaded == nil || m.loaded.info == nil {
		return "", false
	}
	tv, ok := m.loaded.info.Types[expr]
	if !ok || tv.Type == nil || tv.Value != nil {
		return "", false
	}
	basic, ok := tv.Type.Underlying().(*types.Basic)
	if !ok {
		return "", false
	}
	info := basic.Info()
	if (info&(types.IsInteger|types.IsFloat)) == 0 || (info&types.IsUntyped) != 0 || basic.Kind() == types.Uintptr {
		return "", false
	}
	return m.formatType(tv.Type)
}

func (m *mutantRewriter) formatType(t types.Type) (string, bool) {
	if t == nil {
		return "", false
	}
	ok := true
	str := types.TypeString(t, func(pkg *types.Package) string {
		if pkg == nil || (m.loaded != nil && pkg == m.loaded.pkg) {
			return ""
		}
		if alias, exists := m.importByPath[pkg.Path()]; exists {
			return alias
		}
		ok = false
		return pkg.Name()
	})
	if !ok || str == "" || strings.Contains(str, "invalid type") {
		return "", false
	}
	return str, true
}

func (m *mutantRewriter) flipArithmeticOp(e *ast.BinaryExpr, rhsIsZero bool) (token.Token, bool) {
	switch e.Op {
	case token.ADD:
		if _, ok := m.concreteNumericTypeName(e); ok {
			return token.SUB, true
		}
		return 0, false
	case token.SUB:
		return token.ADD, true
	case token.MUL:
		if rhsIsZero {
			return 0, false
		}
		return token.QUO, true
	case token.QUO:
		return token.MUL, true
	default:
		return 0, false
	}
}

func flipRelationalOp(op token.Token) (token.Token, string, bool) {
	switch op {
	case token.GTR:
		return token.GEQ, "RELATIONAL", true
	case token.GEQ:
		return token.GTR, "RELATIONAL", true
	case token.LSS:
		return token.LEQ, "RELATIONAL", true
	case token.LEQ:
		return token.LSS, "RELATIONAL", true
	case token.EQL:
		return token.NEQ, "RELATIONAL", true
	case token.NEQ:
		return token.EQL, "RELATIONAL", true
	default:
		return 0, "", false
	}
}

func parseTypeExpr(typeName string) ast.Expr {
	retTypeExpr, err := parser.ParseExpr(typeName)
	if err != nil {
		return ast.NewIdent(typeName)
	}
	return retTypeExpr
}

func makeMutantCheckIf(mutantID string, mutatedExpr ast.Expr) ast.Stmt {
	return &ast.IfStmt{
		Cond: &ast.BinaryExpr{
			X:  &ast.CallExpr{Fun: ast.NewIdent("__vcMut_active")},
			Op: token.EQL,
			Y:  &ast.BasicLit{Kind: token.STRING, Value: strconv.Quote(mutantID)},
		},
		Body: &ast.BlockStmt{
			List: []ast.Stmt{
				&ast.ReturnStmt{Results: []ast.Expr{mutatedExpr}},
			},
		},
	}
}

func wrapImmediateClosure(returnTypeName string, stmts []ast.Stmt) ast.Expr {
	return &ast.CallExpr{
		Fun: &ast.FuncLit{
			Type: &ast.FuncType{
				Params: &ast.FieldList{},
				Results: &ast.FieldList{
					List: []*ast.Field{{Type: parseTypeExpr(returnTypeName)}},
				},
			},
			Body: &ast.BlockStmt{List: stmts},
		},
	}
}

func wrapErrorReturnClosure(mutantID string, origExpr ast.Expr) ast.Expr {
	return wrapImmediateClosure("error", []ast.Stmt{
		makeMutantCheckIf(mutantID, ast.NewIdent("nil")),
		&ast.ReturnStmt{Results: []ast.Expr{origExpr}},
	})
}

func wrapBoolLiteralClosure(returnTypeName, mutantID string, mutatedExpr, origExpr ast.Expr) ast.Expr {
	return wrapImmediateClosure(returnTypeName, []ast.Stmt{
		makeMutantCheckIf(mutantID, mutatedExpr),
		&ast.ReturnStmt{Results: []ast.Expr{origExpr}},
	})
}

func wrapUnaryNotClosure(returnTypeName, mutantID string, operand ast.Expr, operandIsConst bool) ast.Expr {
	stmts := make([]ast.Stmt, 0, 3)
	ref := operand
	if !operandIsConst {
		stmts = append(stmts, &ast.AssignStmt{
			Lhs: []ast.Expr{ast.NewIdent("__vcV")},
			Tok: token.DEFINE,
			Rhs: []ast.Expr{operand},
		})
		ref = ast.NewIdent("__vcV")
	}
	stmts = append(stmts,
		makeMutantCheckIf(mutantID, ref),
		&ast.ReturnStmt{Results: []ast.Expr{&ast.UnaryExpr{Op: token.NOT, X: ref}}},
	)
	return wrapImmediateClosure(returnTypeName, stmts)
}

func wrapBinaryClosure(
	returnTypeName, mutantID string,
	origOp, flippedOp token.Token,
	lhs, rhs ast.Expr,
	lhsConstOrNil, rhsConstOrNil bool,
) ast.Expr {
	stmts := make([]ast.Stmt, 0, 4)
	lhsRef := lhs
	rhsRef := rhs
	if !lhsConstOrNil {
		stmts = append(stmts, &ast.AssignStmt{
			Lhs: []ast.Expr{ast.NewIdent("__vcL")},
			Tok: token.DEFINE,
			Rhs: []ast.Expr{lhs},
		})
		lhsRef = ast.NewIdent("__vcL")
	}
	if !rhsConstOrNil {
		stmts = append(stmts, &ast.AssignStmt{
			Lhs: []ast.Expr{ast.NewIdent("__vcR")},
			Tok: token.DEFINE,
			Rhs: []ast.Expr{rhs},
		})
		rhsRef = ast.NewIdent("__vcR")
	}
	stmts = append(stmts,
		makeMutantCheckIf(mutantID, &ast.BinaryExpr{X: lhsRef, Op: flippedOp, Y: rhsRef}),
		&ast.ReturnStmt{Results: []ast.Expr{&ast.BinaryExpr{X: lhsRef, Op: origOp, Y: rhsRef}}},
	)
	return wrapImmediateClosure(returnTypeName, stmts)
}

func wrapLogicalClosure(
	returnTypeName, mutantID string,
	origOp, flippedOp token.Token,
	lhs, rhs ast.Expr,
	lhsConstOrNil, rhsConstOrNil bool,
) ast.Expr {
	stmts := make([]ast.Stmt, 0, 4)
	lhsVal := lhs
	if returnTypeName != "bool" {
		lhsVal = &ast.CallExpr{Fun: parseTypeExpr(returnTypeName), Args: []ast.Expr{lhs}}
	}
	lhsRef := lhsVal
	if !lhsConstOrNil {
		stmts = append(stmts, &ast.AssignStmt{
			Lhs: []ast.Expr{ast.NewIdent("__vcL")},
			Tok: token.DEFINE,
			Rhs: []ast.Expr{lhsVal},
		})
		lhsRef = ast.NewIdent("__vcL")
	}
	rhsRef := rhs
	if !rhsConstOrNil {
		rhsRet := rhs
		if returnTypeName != "bool" {
			rhsRet = &ast.CallExpr{Fun: parseTypeExpr(returnTypeName), Args: []ast.Expr{rhs}}
		}
		stmts = append(stmts, &ast.AssignStmt{
			Lhs: []ast.Expr{ast.NewIdent("__vcR")},
			Tok: token.DEFINE,
			Rhs: []ast.Expr{
				&ast.FuncLit{
					Type: &ast.FuncType{
						Params:  &ast.FieldList{},
						Results: &ast.FieldList{List: []*ast.Field{{Type: parseTypeExpr(returnTypeName)}}},
					},
					Body: &ast.BlockStmt{
						List: []ast.Stmt{&ast.ReturnStmt{Results: []ast.Expr{rhsRet}}},
					},
				},
			},
		})
		rhsRef = &ast.CallExpr{Fun: ast.NewIdent("__vcR")}
	}
	stmts = append(stmts,
		makeMutantCheckIf(mutantID, &ast.BinaryExpr{X: lhsRef, Op: flippedOp, Y: rhsRef}),
		&ast.ReturnStmt{Results: []ast.Expr{&ast.BinaryExpr{X: lhsRef, Op: origOp, Y: rhsRef}}},
	)
	return wrapImmediateClosure(returnTypeName, stmts)
}

func wrapIfCondCall(mutantID string, condExpr ast.Expr, namedBoolType string) ast.Expr {
	arg := condExpr
	if namedBoolType != "" {
		arg = &ast.CallExpr{
			Fun:  ast.NewIdent("bool"),
			Args: []ast.Expr{condExpr},
		}
	}
	call := ast.Expr(&ast.CallExpr{
		Fun: ast.NewIdent("__vcMut_cond"),
		Args: []ast.Expr{
			&ast.BasicLit{Kind: token.STRING, Value: strconv.Quote(mutantID)},
			arg,
		},
	})
	if namedBoolType != "" {
		call = &ast.CallExpr{
			Fun:  parseTypeExpr(namedBoolType),
			Args: []ast.Expr{call},
		}
	}
	return call
}

func buildImportPathToAlias(file *ast.File) map[string]string {
	m := make(map[string]string)
	for _, imp := range file.Imports {
		impPath := strings.Trim(imp.Path.Value, `"`)
		if imp.Name != nil {
			if imp.Name.Name == "." {
				m[impPath] = ""
			} else if imp.Name.Name != "_" {
				m[impPath] = imp.Name.Name
			}
		} else {
			m[impPath] = guessPackageName(impPath)
		}
	}
	return m
}

func injectMutantRuntime(file *ast.File) {
	importDecl := &ast.GenDecl{
		Tok: token.IMPORT,
		Specs: []ast.Spec{
			&ast.ImportSpec{
				Name: ast.NewIdent("__vcMut_syscall"),
				Path: &ast.BasicLit{Kind: token.STRING, Value: `"syscall"`},
			},
		},
	}
	insertIdx := 0
	for i, decl := range file.Decls {
		if gd, ok := decl.(*ast.GenDecl); ok && gd.Tok == token.IMPORT {
			insertIdx = i + 1
		}
	}
	newDecls := make([]ast.Decl, 0, len(file.Decls)+3)
	newDecls = append(newDecls, file.Decls[:insertIdx]...)
	newDecls = append(newDecls, importDecl)
	newDecls = append(newDecls, file.Decls[insertIdx:]...)

	activeFn := &ast.FuncDecl{
		Name: ast.NewIdent("__vcMut_active"),
		Type: &ast.FuncType{
			Params: &ast.FieldList{},
			Results: &ast.FieldList{
				List: []*ast.Field{{Type: ast.NewIdent("string")}},
			},
		},
		Body: &ast.BlockStmt{
			List: []ast.Stmt{
				&ast.AssignStmt{
					Lhs: []ast.Expr{ast.NewIdent("v"), ast.NewIdent("_")},
					Tok: token.DEFINE,
					Rhs: []ast.Expr{
						&ast.CallExpr{
							Fun: &ast.SelectorExpr{
								X:   ast.NewIdent("__vcMut_syscall"),
								Sel: ast.NewIdent("Getenv"),
							},
							Args: []ast.Expr{
								&ast.BasicLit{Kind: token.STRING, Value: `"VERICODE_MUTANT_ID"`},
							},
						},
					},
				},
				&ast.ReturnStmt{Results: []ast.Expr{ast.NewIdent("v")}},
			},
		},
	}

	condFn := &ast.FuncDecl{
		Name: ast.NewIdent("__vcMut_cond"),
		Type: &ast.FuncType{
			Params: &ast.FieldList{
				List: []*ast.Field{
					{Names: []*ast.Ident{ast.NewIdent("id")}, Type: ast.NewIdent("string")},
					{Names: []*ast.Ident{ast.NewIdent("v")}, Type: ast.NewIdent("bool")},
				},
			},
			Results: &ast.FieldList{
				List: []*ast.Field{{Type: ast.NewIdent("bool")}},
			},
		},
		Body: &ast.BlockStmt{
			List: []ast.Stmt{
				&ast.IfStmt{
					Cond: &ast.BinaryExpr{
						X:  &ast.CallExpr{Fun: ast.NewIdent("__vcMut_active")},
						Op: token.EQL,
						Y:  ast.NewIdent("id"),
					},
					Body: &ast.BlockStmt{
						List: []ast.Stmt{
							&ast.ReturnStmt{
								Results: []ast.Expr{
									&ast.UnaryExpr{Op: token.NOT, X: ast.NewIdent("v")},
								},
							},
						},
					},
				},
				&ast.ReturnStmt{Results: []ast.Expr{ast.NewIdent("v")}},
			},
		},
	}

	newDecls = append(newDecls, activeFn, condFn)
	file.Decls = newDecls
}
