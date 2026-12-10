package main

import (
	"encoding/json"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

type genStubRequest struct {
	CapsuleFile string `json:"capsuleFile"`
	EntryMethod string `json:"entryMethod"`
}

func runGenStub(raw []byte) (StubVariants, error) {
	var req genStubRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return StubVariants{}, err
	}
	srcBytes, err := os.ReadFile(req.CapsuleFile)
	if err != nil {
		return StubVariants{}, err
	}

	panicSrc, pkgName, returnsError, err := buildStubVariant(req.CapsuleFile, srcBytes, req.EntryMethod, stubModePanic)
	if err != nil {
		return StubVariants{}, err
	}
	zeroSrc, _, _, err := buildStubVariant(req.CapsuleFile, srcBytes, req.EntryMethod, stubModeZero)
	if err != nil {
		return StubVariants{}, err
	}

	var nilErrPtr *string
	if returnsError {
		nilErrSrc, _, _, err := buildStubVariant(req.CapsuleFile, srcBytes, req.EntryMethod, stubModeNilError)
		if err != nil {
			return StubVariants{}, err
		}
		nilErrPtr = &nilErrSrc
	}

	return StubVariants{
		PackageName:          pkgName,
		PanicStubSource:      panicSrc,
		ZeroReturnStubSource: zeroSrc,
		NilErrorStubSource:   nilErrPtr,
	}, nil
}

type stubMode int

const (
	stubModePanic stubMode = iota
	stubModeZero
	stubModeNilError
)

func buildStubVariant(filePath string, src []byte, entryMethod string, mode stubMode) (string, string, bool, error) {
	fset := token.NewFileSet()
	file, err := parser.ParseFile(fset, filePath, src, parser.ParseComments)
	if err != nil {
		return "", "", false, err
	}

	var targetFn *ast.FuncDecl
	for _, decl := range file.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if ok && fn.Name.Name == entryMethod {
			targetFn = fn
			break
		}
	}
	if targetFn == nil {
		return "", "", false, fmt.Errorf("entryMethod %q not found in %s", entryMethod, filePath)
	}

	slots := funcTypeReturnSlots(targetFn.Type)
	returnsError := isErrorReturnFuncType(targetFn.Type)

	needsStubErrType := false
	switch mode {
	case stubModePanic:
		targetFn.Body = &ast.BlockStmt{
			List: []ast.Stmt{
				&ast.ExprStmt{
					X: &ast.CallExpr{
						Fun: ast.NewIdent("panic"),
						Args: []ast.Expr{
							&ast.BasicLit{Kind: token.STRING, Value: `"vericode_stub"`},
						},
					},
				},
			},
		}
	case stubModeZero, stubModeNilError:
		stmts := make([]ast.Stmt, 0, len(slots)+1)
		retExprs := make([]ast.Expr, 0, len(slots))
		for i, slotType := range slots {
			isErrSlot := returnsError && i == len(slots)-1
			if isErrSlot {
				if mode == stubModeNilError {
					retExprs = append(retExprs, ast.NewIdent("nil"))
				} else {
					needsStubErrType = true
					retExprs = append(retExprs, &ast.CallExpr{
						Fun: ast.NewIdent("__vcStubErr"),
						Args: []ast.Expr{
							&ast.BasicLit{Kind: token.STRING, Value: `"vericode_stub"`},
						},
					})
				}
				continue
			}
			varName := "__vcZ" + strconv.Itoa(i)
			stmts = append(stmts, &ast.DeclStmt{
				Decl: &ast.GenDecl{
					Tok: token.VAR,
					Specs: []ast.Spec{
						&ast.ValueSpec{
							Names: []*ast.Ident{ast.NewIdent(varName)},
							Type:  slotType,
						},
					},
				},
			})
			retExprs = append(retExprs, ast.NewIdent(varName))
		}
		if len(retExprs) > 0 {
			stmts = append(stmts, &ast.ReturnStmt{Results: retExprs})
		}
		targetFn.Body = &ast.BlockStmt{List: stmts}
	}

	pruneUnusedImports(file, filePath)
	if needsStubErrType && !hasTopLevelType(file, "__vcStubErr") {
		file.Decls = append(file.Decls, buildVcStubErrTypeDecl(), buildVcStubErrMethodDecl())
	}

	formatted, err := formatGoFile(fset, file)
	if err != nil {
		return "", "", false, err
	}
	return formatted, file.Name.Name, returnsError, nil
}

func pruneUnusedImports(file *ast.File, capsuleFilePath string) {
	usedQualifiers := make(map[string]bool)
	for _, decl := range file.Decls {
		if gd, ok := decl.(*ast.GenDecl); ok && gd.Tok == token.IMPORT {
			continue
		}
		ast.Inspect(decl, func(n ast.Node) bool {
			sel, ok := n.(*ast.SelectorExpr)
			if !ok {
				return true
			}
			if id, ok := sel.X.(*ast.Ident); ok && id.Obj == nil {
				usedQualifiers[id.Name] = true
			}
			return true
		})
	}

	wsRoot, modPath := findEnclosingModuleRoot(capsuleFilePath)
	keptDecls := make([]ast.Decl, 0, len(file.Decls))
	keptImports := make([]*ast.ImportSpec, 0, len(file.Imports))
	for _, decl := range file.Decls {
		gd, ok := decl.(*ast.GenDecl)
		if !ok || gd.Tok != token.IMPORT {
			keptDecls = append(keptDecls, decl)
			continue
		}
		keptSpecs := make([]ast.Spec, 0, len(gd.Specs))
		for _, spec := range gd.Specs {
			imp, ok := spec.(*ast.ImportSpec)
			if !ok {
				continue
			}
			if isImportUsed(imp, usedQualifiers, wsRoot, modPath) {
				keptSpecs = append(keptSpecs, imp)
				keptImports = append(keptImports, imp)
			}
		}
		if len(keptSpecs) > 0 {
			gd.Specs = keptSpecs
			keptDecls = append(keptDecls, gd)
		}
	}
	file.Decls = keptDecls
	file.Imports = keptImports
}

func isImportUsed(imp *ast.ImportSpec, usedQualifiers map[string]bool, wsRoot, modPath string) bool {
	if imp.Name != nil {
		if imp.Name.Name == "_" || imp.Name.Name == "." {
			return true
		}
		return usedQualifiers[imp.Name.Name]
	}
	impPath := strings.Trim(imp.Path.Value, `"`)
	if realPkg := resolveLocalDeclaredPkgName(wsRoot, modPath, impPath); realPkg != "" {
		return usedQualifiers[realPkg]
	}
	for _, candidate := range importQualifierCandidates(impPath) {
		if usedQualifiers[candidate] {
			return true
		}
	}
	return false
}

func importQualifierCandidates(impPath string) []string {
	parts := strings.Split(strings.TrimSuffix(impPath, "/"), "/")
	last := parts[len(parts)-1]
	seen := make(map[string]bool)
	var candidates []string
	add := func(s string) {
		if s != "" && !seen[s] {
			seen[s] = true
			candidates = append(candidates, s)
		}
	}
	add(last)
	add(guessPackageName(impPath))
	if dot := strings.LastIndex(last, ".v"); dot > 0 && isAllDigits(last[dot+2:]) {
		add(last[:dot])
	}
	if strings.HasPrefix(last, "v") && len(last) > 1 && isAllDigits(last[1:]) && len(parts) >= 2 {
		add(parts[len(parts)-2])
	}
	return candidates
}

func findEnclosingModuleRoot(filePath string) (string, string) {
	dir := filepath.Dir(filePath)
	for {
		modFile := filepath.Join(dir, "go.mod")
		if _, err := os.Stat(modFile); err == nil {
			modPath := readModulePath(dir)
			if modPath != "" {
				return dir, modPath
			}
			return "", ""
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return "", ""
		}
		dir = parent
	}
}

func resolveLocalDeclaredPkgName(wsRoot, modPath, impPath string) string {
	dir, ok := resolveModuleSubdir(wsRoot, modPath, impPath)
	if !ok {
		return ""
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return ""
	}
	fset := token.NewFileSet()
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".go") || strings.HasSuffix(entry.Name(), "_test.go") {
			continue
		}
		f, err := parser.ParseFile(fset, filepath.Join(dir, entry.Name()), nil, parser.PackageClauseOnly)
		if err == nil && f.Name != nil {
			return f.Name.Name
		}
	}
	return ""
}

func hasTopLevelType(file *ast.File, name string) bool {
	for _, decl := range file.Decls {
		gd, ok := decl.(*ast.GenDecl)
		if !ok || gd.Tok != token.TYPE {
			continue
		}
		for _, s := range gd.Specs {
			if ts, ok := s.(*ast.TypeSpec); ok && ts.Name.Name == name {
				return true
			}
		}
	}
	return false
}

func buildVcStubErrTypeDecl() ast.Decl {
	return &ast.GenDecl{
		Tok: token.TYPE,
		Specs: []ast.Spec{
			&ast.TypeSpec{
				Name: ast.NewIdent("__vcStubErr"),
				Type: ast.NewIdent("string"),
			},
		},
	}
}

func buildVcStubErrMethodDecl() ast.Decl {
	return &ast.FuncDecl{
		Recv: &ast.FieldList{
			List: []*ast.Field{
				{
					Names: []*ast.Ident{ast.NewIdent("e")},
					Type:  ast.NewIdent("__vcStubErr"),
				},
			},
		},
		Name: ast.NewIdent("Error"),
		Type: &ast.FuncType{
			Params: &ast.FieldList{},
			Results: &ast.FieldList{
				List: []*ast.Field{
					{Type: ast.NewIdent("string")},
				},
			},
		},
		Body: &ast.BlockStmt{
			List: []ast.Stmt{
				&ast.ReturnStmt{
					Results: []ast.Expr{
						&ast.CallExpr{
							Fun:  ast.NewIdent("string"),
							Args: []ast.Expr{ast.NewIdent("e")},
						},
					},
				},
			},
		},
	}
}
