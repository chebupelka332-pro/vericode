package main

import (
	"encoding/json"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"os"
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

	pruneUnusedImports(file)
	if needsStubErrType && !hasTopLevelType(file, "__vcStubErr") {
		file.Decls = append(file.Decls, buildVcStubErrTypeDecl(), buildVcStubErrMethodDecl())
	}

	formatted, err := formatGoFile(fset, file)
	if err != nil {
		return "", "", false, err
	}
	return formatted, file.Name.Name, returnsError, nil
}

func pruneUnusedImports(file *ast.File) {
	usedIdents := make(map[string]bool)
	for _, decl := range file.Decls {
		if gd, ok := decl.(*ast.GenDecl); ok && gd.Tok == token.IMPORT {
			continue
		}
		ast.Inspect(decl, func(n ast.Node) bool {
			if id, ok := n.(*ast.Ident); ok {
				usedIdents[id.Name] = true
			}
			return true
		})
	}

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
			if isImportUsed(imp, usedIdents) {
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

func isImportUsed(imp *ast.ImportSpec, usedIdents map[string]bool) bool {
	if imp.Name != nil {
		if imp.Name.Name == "_" || imp.Name.Name == "." {
			return true
		}
		return usedIdents[imp.Name.Name]
	}
	impPath := strings.Trim(imp.Path.Value, `"`)
	parts := strings.Split(strings.TrimSuffix(impPath, "/"), "/")
	last := parts[len(parts)-1]
	if usedIdents[last] || usedIdents[guessPackageName(impPath)] {
		return true
	}
	if strings.HasPrefix(last, "v") && len(last) > 1 && isAllDigits(last[1:]) && len(parts) >= 2 {
		if usedIdents[parts[len(parts)-2]] {
			return true
		}
	}
	return false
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
