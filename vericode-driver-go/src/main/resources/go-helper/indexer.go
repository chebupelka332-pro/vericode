package main

import (
	"encoding/json"
	"go/ast"
	"go/token"
	"go/types"
	"path"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
)

type indexRequest struct {
	WorkspaceRoot        string   `json:"workspaceRoot"`
	ChangedFiles         []string `json:"changedFiles"`
	DeletedRelativePaths []string `json:"deletedRelativePaths"`
}

var goBuiltinTypes = map[string]bool{
	"any": true, "bool": true, "byte": true, "comparable": true,
	"complex64": true, "complex128": true, "error": true,
	"float32": true, "float64": true, "int": true, "int8": true,
	"int16": true, "int32": true, "int64": true, "rune": true,
	"string": true, "uint": true, "uint8": true, "uint16": true,
	"uint32": true, "uint64": true, "uintptr": true,
}

var goBuiltinFuncs = map[string]bool{
	"append": true, "cap": true, "clear": true, "close": true,
	"complex": true, "copy": true, "delete": true, "imag": true,
	"len": true, "make": true, "max": true, "min": true, "new": true,
	"panic": true, "print": true, "println": true, "real": true, "recover": true,
}

var routerMethods = map[string]bool{
	"Handle": true, "HandleFunc": true,
	"GET": true, "POST": true, "PUT": true, "DELETE": true, "PATCH": true,
	"Get": true, "Post": true, "Put": true, "Delete": true, "Patch": true,
}

func runIndex(raw []byte) (GraphDelta, error) {
	var req indexRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return GraphDelta{}, err
	}
	loader := newModuleTypeLoader(req.WorkspaceRoot)
	upserted := make([]IndexedFileDelta, 0, len(req.ChangedFiles))

	for _, filePath := range req.ChangedFiles {
		if !strings.HasSuffix(filePath, ".go") || strings.HasSuffix(filePath, "_test.go") {
			continue
		}
		sha, err := fileSha256(filePath)
		if err != nil {
			continue
		}
		loaded, fileAst, err := loader.loadForFile(filePath)
		if err != nil || fileAst == nil {
			continue
		}
		rel := toRelativeSlash(req.WorkspaceRoot, filePath)
		pkgPrefix := path.Dir(rel)
		if pkgPrefix == "." || pkgPrefix == "" {
			pkgPrefix = fileAst.Name.Name
		}
		imports := buildImportAliasMap(fileAst)
		nodes, edges := extractFileGraph(loader, loaded, fileAst, rel, pkgPrefix, imports)
		upserted = append(upserted, IndexedFileDelta{
			RelativePath: rel,
			Sha256:       sha,
			Nodes:        nodes,
			Edges:        edges,
		})
	}

	deleted := req.DeletedRelativePaths
	if deleted == nil {
		deleted = []string{}
	}
	return GraphDelta{
		UpsertedFiles:        upserted,
		DeletedRelativePaths: deleted,
	}, nil
}

func extractFileGraph(
	loader *moduleTypeLoader,
	loaded *loadedPackage,
	file *ast.File,
	relPath string,
	pkgPrefix string,
	imports map[string]string,
) ([]GraphNode, []GraphEdge) {
	nodes := make([]GraphNode, 0)
	edges := make([]GraphEdge, 0)
	seenEdges := make(map[GraphEdge]bool)

	addEdge := func(from, to, kind string) {
		if from == "" || to == "" {
			return
		}
		e := GraphEdge{FromID: from, ToID: to, Kind: kind}
		if !seenEdges[e] {
			seenEdges[e] = true
			edges = append(edges, e)
		}
	}

	for _, decl := range file.Decls {
		switch d := decl.(type) {
		case *ast.GenDecl:
			if d.Tok != token.TYPE {
				continue
			}
			for _, spec := range d.Specs {
				ts, ok := spec.(*ast.TypeSpec)
				if !ok {
					continue
				}
				nodeID := pkgPrefix + "." + ts.Name.Name
				kind := "CLASS"
				sig := "type " + ts.Name.Name + " " + exprToString(loader.fset, ts.Type)
				switch t := ts.Type.(type) {
				case *ast.StructType:
					kind = "RECORD_DTO"
					if hasDbOrGormTag(t) {
						kind = "ENTITY"
					}
					sig = "type " + ts.Name.Name + " struct"
				case *ast.InterfaceType:
					kind = "EFFECT_PORT"
					sig = "type " + ts.Name.Name + " interface"
				}
				nodes = append(nodes, GraphNode{
					ID:        nodeID,
					Kind:      kind,
					Name:      ts.Name.Name,
					FilePath:  relPath,
					StartLine: loader.fset.Position(ts.Pos()).Line,
					EndLine:   loader.fset.Position(ts.End()).Line,
					Signature: sig,
					Metadata:  map[string]string{},
				})
			}
		case *ast.FuncDecl:
			funcID := pkgPrefix + "." + d.Name.Name
			recvPrefix := ""
			if d.Recv != nil && len(d.Recv.List) > 0 {
				recvType := baseIdentName(d.Recv.List[0].Type)
				if recvType != "" {
					funcID = pkgPrefix + "." + recvType + "." + d.Name.Name
					recvPrefix = "(" + exprToString(loader.fset, d.Recv.List[0].Type) + ") "
				}
			}
			kind := "METHOD"
			if isEndpointFunc(loader.fset, d) {
				kind = "ENDPOINT"
			}
			sig := "func " + recvPrefix + d.Name.Name + strings.TrimPrefix(exprToString(loader.fset, d.Type), "func")
			nodes = append(nodes, GraphNode{
				ID:        funcID,
				Kind:      kind,
				Name:      d.Name.Name,
				FilePath:  relPath,
				StartLine: loader.fset.Position(d.Pos()).Line,
				EndLine:   loader.fset.Position(d.End()).Line,
				Signature: sig,
				Metadata:  map[string]string{},
			})

			if d.Type.Params != nil {
				for _, field := range d.Type.Params.List {
					for _, tRef := range collectTypeRefs(field.Type, loader.modulePath, pkgPrefix, imports) {
						addEdge(funcID, tRef, "ACCEPTS_TYPE")
					}
				}
			}
			if d.Type.Results != nil {
				for _, field := range d.Type.Results.List {
					for _, tRef := range collectTypeRefs(field.Type, loader.modulePath, pkgPrefix, imports) {
						addEdge(funcID, tRef, "RETURNS_TYPE")
					}
				}
			}
			if d.Body != nil {
				ast.Inspect(d.Body, func(n ast.Node) bool {
					call, ok := n.(*ast.CallExpr)
					if !ok {
						return true
					}
					calleeID := resolveCallTarget(call, loader, loaded, pkgPrefix, imports)
					addEdge(funcID, calleeID, "CALLS")
					return true
				})
			}
		}
	}

	return nodes, edges
}

func hasDbOrGormTag(st *ast.StructType) bool {
	if st == nil || st.Fields == nil {
		return false
	}
	for _, field := range st.Fields.List {
		if field.Tag == nil {
			continue
		}
		unquoted, err := strconv.Unquote(field.Tag.Value)
		if err != nil {
			continue
		}
		tag := reflect.StructTag(unquoted)
		if _, ok := tag.Lookup("db"); ok {
			return true
		}
		if _, ok := tag.Lookup("gorm"); ok {
			return true
		}
	}
	return false
}

func isEndpointFunc(fset *token.FileSet, fn *ast.FuncDecl) bool {
	if fn.Type.Params != nil {
		for _, field := range fn.Type.Params.List {
			typeStr := exprToString(fset, field.Type)
			if strings.Contains(typeStr, "http.ResponseWriter") ||
				strings.Contains(typeStr, "gin.Context") ||
				strings.Contains(typeStr, "echo.Context") ||
				strings.Contains(typeStr, "fiber.Ctx") {
				return true
			}
		}
	}
	found := false
	if fn.Body != nil {
		ast.Inspect(fn.Body, func(n ast.Node) bool {
			if found {
				return false
			}
			call, ok := n.(*ast.CallExpr)
			if !ok {
				return true
			}
			if sel, ok := call.Fun.(*ast.SelectorExpr); ok {
				if routerMethods[sel.Sel.Name] && len(call.Args) >= 1 {
					if lit, ok := call.Args[0].(*ast.BasicLit); ok && lit.Kind == token.STRING {
						if unq, err := strconv.Unquote(lit.Value); err == nil && strings.HasPrefix(unq, "/") {
							found = true
							return false
						}
					}
				}
			}
			return true
		})
	}
	return found
}

func baseIdentName(expr ast.Expr) string {
	switch t := expr.(type) {
	case *ast.Ident:
		return t.Name
	case *ast.StarExpr:
		return baseIdentName(t.X)
	case *ast.IndexExpr:
		return baseIdentName(t.X)
	case *ast.IndexListExpr:
		return baseIdentName(t.X)
	case *ast.SelectorExpr:
		return t.Sel.Name
	default:
		return ""
	}
}

func normalizeImportTarget(modulePath, pkgPrefix, importPath string) string {
	if modulePath != "" && strings.HasPrefix(importPath, modulePath+"/") {
		return strings.TrimPrefix(importPath, modulePath+"/")
	}
	if modulePath != "" && importPath == modulePath {
		return "."
	}
	return importPath
}

func collectTypeRefs(expr ast.Expr, modulePath, pkgPrefix string, imports map[string]string) []string {
	var refs []string
	var walk func(ast.Expr)
	walk = func(e ast.Expr) {
		if e == nil {
			return
		}
		switch t := e.(type) {
		case *ast.Ident:
			if !goBuiltinTypes[t.Name] {
				refs = append(refs, pkgPrefix+"."+t.Name)
			}
		case *ast.SelectorExpr:
			if x, ok := t.X.(*ast.Ident); ok {
				if impPath, exists := imports[x.Name]; exists {
					refs = append(refs, normalizeImportTarget(modulePath, pkgPrefix, impPath)+"."+t.Sel.Name)
				} else {
					refs = append(refs, x.Name+"."+t.Sel.Name)
				}
			}
		case *ast.StarExpr:
			walk(t.X)
		case *ast.ArrayType:
			walk(t.Elt)
		case *ast.MapType:
			walk(t.Key)
			walk(t.Value)
		case *ast.Ellipsis:
			walk(t.Elt)
		case *ast.ParenExpr:
			walk(t.X)
		case *ast.IndexExpr:
			walk(t.X)
			walk(t.Index)
		case *ast.IndexListExpr:
			walk(t.X)
			for _, idx := range t.Indices {
				walk(idx)
			}
		}
	}
	walk(expr)
	return refs
}

func resolveCallTarget(
	call *ast.CallExpr,
	loader *moduleTypeLoader,
	loaded *loadedPackage,
	pkgPrefix string,
	imports map[string]string,
) string {
	switch fun := call.Fun.(type) {
	case *ast.Ident:
		if goBuiltinFuncs[fun.Name] {
			return ""
		}
		return pkgPrefix + "." + fun.Name
	case *ast.SelectorExpr:
		if x, ok := fun.X.(*ast.Ident); ok {
			if impPath, exists := imports[x.Name]; exists {
				return normalizeImportTarget(loader.modulePath, pkgPrefix, impPath) + "." + fun.Sel.Name
			}
		}
		if loaded != nil && loaded.info != nil {
			if recvType := loaded.info.TypeOf(fun.X); recvType != nil {
				if id := formatNamedTypeForEdge(recvType, loader.modulePath); id != "" {
					return id + "." + fun.Sel.Name
				}
			}
		}
		if x, ok := fun.X.(*ast.Ident); ok {
			return pkgPrefix + "." + x.Name + "." + fun.Sel.Name
		}
		return filepath.ToSlash(pkgPrefix) + "." + fun.Sel.Name
	}
	return ""
}

func formatNamedTypeForEdge(t types.Type, modulePath string) string {
	for {
		p, ok := t.(*types.Pointer)
		if !ok {
			break
		}
		t = p.Elem()
	}
	named, ok := t.(*types.Named)
	if !ok || named.Obj() == nil {
		return ""
	}
	obj := named.Obj()
	if obj.Pkg() == nil {
		return obj.Name()
	}
	pkgPath := normalizeImportTarget(modulePath, "", obj.Pkg().Path())
	return pkgPath + "." + obj.Name()
}
