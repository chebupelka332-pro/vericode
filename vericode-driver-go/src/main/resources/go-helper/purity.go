package main

import (
	"encoding/json"
	"go/ast"
	"go/token"
	"go/types"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

type checkPurityRequest struct {
	WorkspaceRoot string          `json:"workspaceRoot"`
	CapsuleFile   string          `json:"capsuleFile"`
	Spec          *PassportSpec   `json:"spec"`
	Config        *VericodeConfig `json:"config"`
}

var forbiddenStdImportsExact = map[string]bool{
	"os":               true,
	"os/exec":          true,
	"os/signal":        true,
	"os/user":          true,
	"io":               true,
	"io/fs":            true,
	"io/ioutil":        true,
	"bufio":            true,
	"net":              true,
	"net/http":         true,
	"net/rpc":          true,
	"net/smtp":         true,
	"net/mail":         true,
	"database/sql":     true,
	"syscall":          true,
	"unsafe":           true,
	"reflect":          true,
	"sync":             true,
	"sync/atomic":      true,
	"math/rand":        true,
	"math/rand/v2":     true,
	"crypto/rand":      true,
}

var forbiddenStdImportPrefixes = []string{
	"os/", "net/http/", "net/rpc/", "database/sql/", "sync/", "math/rand/",
}

var forbiddenTimeCalls = map[string]bool{
	"Now": true, "Since": true, "Until": true, "Sleep": true,
	"After": true, "AfterFunc": true, "Tick": true, "NewTimer": true, "NewTicker": true,
}

var forbiddenFrameworkPrefixes = []string{
	"gorm.io/",
	"github.com/gin-gonic/",
	"github.com/labstack/echo",
	"github.com/gofiber/",
	"github.com/jackc/",
	"github.com/lib/pq",
	"github.com/redis/",
	"google.golang.org/grpc",
}

var nolintPattern = regexp.MustCompile(`(?i)(//|/\*)\s*nolint\b`)

func runCheckPurity(raw []byte) (ViolationsResponse, error) {
	var req checkPurityRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return ViolationsResponse{}, err
	}

	loader := newModuleTypeLoader(req.WorkspaceRoot)
	loaded, file, err := loader.loadForFile(req.CapsuleFile)
	if err != nil {
		return ViolationsResponse{}, err
	}

	displayFile := toRelativeSlash(req.WorkspaceRoot, req.CapsuleFile)
	v := newViolationSet(displayFile)

	importAliases := buildImportAliasMap(file)
	checkForbiddenImports(loader.fset, file, v)
	checkPackageVarsAndReceivers(loader.fset, file, loaded, req.Spec, v)
	checkCapsuleBodies(loader.fset, file, loaded, req.Spec, importAliases, v)
	checkAntiCheatComments(loader.fset, file, v)

	return ViolationsResponse{Violations: v.items}, nil
}

type violationSet struct {
	file  string
	seen  map[string]bool
	items []ViolationItem
}

func newViolationSet(file string) *violationSet {
	return &violationSet{
		file:  file,
		seen:  make(map[string]bool),
		items: make([]ViolationItem, 0),
	}
}

func (vs *violationSet) add(ruleID, ruleText string, line int, hint string) {
	key := ruleID + ":" + strconv.Itoa(line) + ":" + ruleText
	if vs.seen[key] {
		return
	}
	vs.seen[key] = true
	vs.items = append(vs.items, ViolationItem{
		RuleID:                ruleID,
		RuleText:              ruleText,
		File:                  vs.file,
		Line:                  line,
		MinimalCounterexample: map[string]any{},
		Hint:                  hint,
	})
}

func checkForbiddenImports(fset *token.FileSet, file *ast.File, v *violationSet) {
	for _, imp := range file.Imports {
		impPath := strings.Trim(imp.Path.Value, `"`)
		line := fset.Position(imp.Pos()).Line
		if impPath == "time" && imp.Name != nil && imp.Name.Name == "." {
			v.add("VC-PURE-03", "Dot-import of time package is forbidden inside a capsule", line,
				"Remove dot-import of time and inject current time via a ClockPort interface parameter")
		}
		if isForbiddenStdImport(impPath) {
			v.add("VC-PURE-03", "Forbidden non-deterministic or I/O import: "+impPath, line,
				"Remove import "+impPath+" and inject external effects via an explicit interface port")
		}
		if isForbiddenFrameworkImport(impPath) {
			v.add("VC-PURE-04", "Forbidden framework/infrastructure import: "+impPath, line,
				"Keep ORM, HTTP, and database drivers in thin adapter packages outside the capsule")
		}
	}
}

func isForbiddenStdImport(impPath string) bool {
	if forbiddenStdImportsExact[impPath] {
		return true
	}
	for _, prefix := range forbiddenStdImportPrefixes {
		if strings.HasPrefix(impPath, prefix) {
			return true
		}
	}
	return false
}

func isForbiddenFrameworkImport(impPath string) bool {
	for _, prefix := range forbiddenFrameworkPrefixes {
		if impPath == prefix || strings.HasPrefix(impPath, prefix+"/") || (strings.HasSuffix(prefix, "/") && strings.HasPrefix(impPath, prefix)) {
			return true
		}
	}
	return false
}

func checkPackageVarsAndReceivers(
	fset *token.FileSet,
	file *ast.File,
	loaded *loadedPackage,
	spec *PassportSpec,
	v *violationSet,
) {
	importAliases := buildImportAliasMap(file)
	pkgVarNames := make(map[string]bool)

	for _, decl := range file.Decls {
		switch d := decl.(type) {
		case *ast.GenDecl:
			if d.Tok != token.VAR {
				continue
			}
			for _, s := range d.Specs {
				vs, ok := s.(*ast.ValueSpec)
				if !ok {
					continue
				}
				for _, ident := range vs.Names {
					pkgVarNames[ident.Name] = true
				}
				if !isSentinelErrorVarSpec(vs, importAliases) {
					line := fset.Position(vs.Pos()).Line
					v.add("VC-PURE-01", "Mutable package-level var is forbidden inside a capsule", line,
						"Only immutable sentinel errors (var ErrX = errors.New(...)) are allowed at package level")
				}
			}
		case *ast.FuncDecl:
			if d.Recv != nil {
				for _, field := range d.Recv.List {
					if _, isPtr := unwrapParens(field.Type).(*ast.StarExpr); isPtr {
						line := fset.Position(field.Pos()).Line
						v.add("VC-PURE-01", "Pointer receiver method is forbidden inside a capsule", line,
							"Use a package function or value receiver (c Capsule) instead of pointer receiver (*T)")
					}
				}
			}
			if spec != nil && d.Name.Name == spec.EntryMethod && d.Type.Params != nil {
				for _, param := range d.Type.Params.List {
					if isForbiddenPointerParam(param.Type, loaded) {
						line := fset.Position(param.Pos()).Line
						v.add("VC-PURE-01", "Pointer parameter is forbidden on capsule entryMethod "+spec.EntryMethod, line,
							"Pass domain structs by value and external ports as interfaces (interfaces are values in Go)")
					}
				}
			}
		}
	}

	for _, decl := range file.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if !ok || fn.Body == nil {
			continue
		}
		ast.Inspect(fn.Body, func(n ast.Node) bool {
			switch stmt := n.(type) {
			case *ast.AssignStmt:
				for _, lhs := range stmt.Lhs {
					checkPkgVarMutation(lhs, stmt.Tok, pkgVarNames, loaded, fset, v)
				}
			case *ast.IncDecStmt:
				checkPkgVarMutation(stmt.X, token.ASSIGN, pkgVarNames, loaded, fset, v)
			}
			return true
		})
	}
}

func isSentinelErrorVarSpec(vs *ast.ValueSpec, importAliases map[string]string) bool {
	if len(vs.Names) == 0 || len(vs.Values) != len(vs.Names) {
		return false
	}
	for i, name := range vs.Names {
		if !strings.HasPrefix(name.Name, "Err") && !strings.HasPrefix(name.Name, "err") {
			return false
		}
		if !isErrorConstructorCall(vs.Values[i], importAliases) {
			return false
		}
	}
	return true
}

func isErrorConstructorCall(expr ast.Expr, importAliases map[string]string) bool {
	call, ok := unwrapParens(expr).(*ast.CallExpr)
	if !ok {
		return false
	}
	sel, ok := call.Fun.(*ast.SelectorExpr)
	if !ok {
		return false
	}
	pkgIdent, ok := sel.X.(*ast.Ident)
	if !ok {
		return false
	}
	impPath, ok := importAliases[pkgIdent.Name]
	if !ok {
		return false
	}
	return (impPath == "errors" && sel.Sel.Name == "New") ||
		(impPath == "fmt" && sel.Sel.Name == "Errorf")
}

func isForbiddenPointerParam(paramType ast.Expr, loaded *loadedPackage) bool {
	star, isStar := unwrapParens(paramType).(*ast.StarExpr)
	if !isStar {
		return false
	}
	if loaded != nil && loaded.info != nil {
		if t := loaded.info.TypeOf(star); t != nil {
			if ptr, ok := t.(*types.Pointer); ok {
				if _, isIface := ptr.Elem().Underlying().(*types.Interface); isIface {
					return true
				}
				if _, isStruct := ptr.Elem().Underlying().(*types.Struct); isStruct {
					return true
				}
			}
		}
	}
	return true
}

func checkPkgVarMutation(
	lhs ast.Expr,
	tok token.Token,
	pkgVarNames map[string]bool,
	loaded *loadedPackage,
	fset *token.FileSet,
	v *violationSet,
) {
	ident, ok := unwrapParens(lhs).(*ast.Ident)
	if !ok || ident.Name == "_" {
		return
	}
	if loaded != nil && loaded.info != nil && loaded.pkg != nil {
		if tok == token.DEFINE && loaded.info.Defs[ident] != nil {
			return
		}
		if obj := loaded.info.Uses[ident]; obj != nil {
			if _, isVar := obj.(*types.Var); isVar && obj.Parent() == loaded.pkg.Scope() {
				v.add("VC-PURE-01", "Mutation of package-level variable '"+ident.Name+"' is forbidden",
					fset.Position(ident.Pos()).Line,
					"Remove package-level mutable state and pass state explicitly")
			}
			return
		}
	}
	if tok != token.DEFINE && pkgVarNames[ident.Name] {
		v.add("VC-PURE-01", "Mutation of package-level variable '"+ident.Name+"' is forbidden",
			fset.Position(ident.Pos()).Line,
			"Remove package-level mutable state and pass state explicitly")
	}
}

type portHints struct {
	resolvedPortTypeIDs map[string]bool
	astPortVars         map[string]string
	astStructPorts      map[string]string
}

func checkCapsuleBodies(
	fset *token.FileSet,
	file *ast.File,
	loaded *loadedPackage,
	spec *PassportSpec,
	importAliases map[string]string,
	v *violationSet,
) {
	allowedEffects := buildAllowedEffects(spec)
	hints := collectPortHints(file, loaded, importAliases, spec)

	for _, decl := range file.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if !ok || fn.Body == nil {
			continue
		}
		allowedNilNodes := collectAllowedNilIdents(fn)
		walkPurityNode(fn.Body, fset, loaded, importAliases, allowedEffects, hints, allowedNilNodes, v)
	}
}

func walkPurityNode(
	root ast.Node,
	fset *token.FileSet,
	loaded *loadedPackage,
	importAliases map[string]string,
	allowedEffects map[string]map[string]bool,
	hints *portHints,
	allowedNilNodes map[*ast.Ident]bool,
	v *violationSet,
) {
	ast.Inspect(root, func(n ast.Node) bool {
		if n == nil {
			return false
		}
		switch node := n.(type) {
		case *ast.GoStmt:
			v.add("VC-PURE-03", "Goroutine launch ('go') is forbidden inside a capsule",
				fset.Position(node.Pos()).Line,
				"Keep concurrency orchestration outside the pure capsule")
		case *ast.SendStmt:
			v.add("VC-PURE-03", "Channel send ('<-') is forbidden inside a capsule",
				fset.Position(node.Pos()).Line,
				"Remove channel operations from the pure capsule")
		case *ast.ChanType:
			v.add("VC-PURE-03", "Channel type/creation is forbidden inside a capsule",
				fset.Position(node.Pos()).Line,
				"Remove channels from the pure capsule")
		case *ast.UnaryExpr:
			if node.Op == token.ARROW {
				v.add("VC-PURE-03", "Channel receive ('<-') is forbidden inside a capsule",
					fset.Position(node.Pos()).Line,
					"Remove channel operations from the pure capsule")
			}
		case *ast.SelectorExpr:
			checkForbiddenTimeSelector(node, fset, loaded, importAliases, v)
		case *ast.CallExpr:
			checkForbiddenCalls(node, fset, loaded, importAliases, allowedEffects, hints, v)
		case *ast.AssignStmt:
			checkBlankCallDiscard(node, fset, v)
		case *ast.Ident:
			if node.Name == "nil" && !allowedNilNodes[node] {
				if isUniverseNil(node, loaded) {
					v.add("VC-PURE-02", "Disallowed 'nil' usage inside a capsule",
						fset.Position(node.Pos()).Line,
						"Use value structs; 'nil' is only allowed for error returns (return out, nil / return nil, err) and == nil / != nil checks")
				}
			}
			checkForbiddenTimeIdent(node, fset, loaded, v)
		}
		return true
	})
}

func isUniverseNil(ident *ast.Ident, loaded *loadedPackage) bool {
	if loaded != nil && loaded.info != nil {
		if obj := loaded.info.Uses[ident]; obj != nil {
			return obj == types.Universe.Lookup("nil")
		}
	}
	return true
}

func collectAllowedNilIdents(fn *ast.FuncDecl) map[*ast.Ident]bool {
	allowed := make(map[*ast.Ident]bool)
	var walk func(node ast.Node, enclosingFT *ast.FuncType)
	walk = func(node ast.Node, enclosingFT *ast.FuncType) {
		if node == nil {
			return
		}
		switch n := node.(type) {
		case *ast.FuncLit:
			if n.Body != nil {
				walk(n.Body, n.Type)
			}
			return
		case *ast.BinaryExpr:
			if n.Op == token.EQL || n.Op == token.NEQ {
				if id, ok := unwrapParens(n.X).(*ast.Ident); ok && id.Name == "nil" {
					allowed[id] = true
				}
				if id, ok := unwrapParens(n.Y).(*ast.Ident); ok && id.Name == "nil" {
					allowed[id] = true
				}
			}
		case *ast.ReturnStmt:
			markAllowedNilsInReturn(n, enclosingFT, allowed)
		}
		ast.Inspect(node, func(child ast.Node) bool {
			if child == nil || child == node {
				return true
			}
			switch c := child.(type) {
			case *ast.FuncLit:
				if c.Body != nil {
					walk(c.Body, c.Type)
				}
				return false
			case *ast.BinaryExpr:
				if c.Op == token.EQL || c.Op == token.NEQ {
					if id, ok := unwrapParens(c.X).(*ast.Ident); ok && id.Name == "nil" {
						allowed[id] = true
					}
					if id, ok := unwrapParens(c.Y).(*ast.Ident); ok && id.Name == "nil" {
						allowed[id] = true
					}
				}
			case *ast.ReturnStmt:
				markAllowedNilsInReturn(c, enclosingFT, allowed)
			}
			return true
		})
	}
	if fn.Body != nil {
		walk(fn.Body, fn.Type)
	}
	return allowed
}

func markAllowedNilsInReturn(ret *ast.ReturnStmt, ft *ast.FuncType, allowed map[*ast.Ident]bool) {
	if !isErrorReturnFuncType(ft) || len(ret.Results) == 0 {
		return
	}
	slots := funcTypeReturnSlots(ft)
	if len(ret.Results) == 1 && len(slots) > 1 {
		return
	}
	lastIdx := len(ret.Results) - 1
	lastIdent, lastIsNil := unwrapParens(ret.Results[lastIdx]).(*ast.Ident)
	lastIsNil = lastIsNil && lastIdent.Name == "nil"

	if lastIsNil {
		allowed[lastIdent] = true
		return
	}
	for i := 0; i < lastIdx; i++ {
		if id, ok := unwrapParens(ret.Results[i]).(*ast.Ident); ok && id.Name == "nil" {
			allowed[id] = true
		}
	}
}

func checkForbiddenCalls(
	call *ast.CallExpr,
	fset *token.FileSet,
	loaded *loadedPackage,
	importAliases map[string]string,
	allowedEffects map[string]map[string]bool,
	hints *portHints,
	v *violationSet,
) {
	switch fun := call.Fun.(type) {
	case *ast.Ident:
		if fun.Name == "recover" && isBuiltinObject(fun, loaded) {
			v.add("VC-ANTI-01", "recover() is forbidden inside a capsule",
				fset.Position(call.Pos()).Line,
				"Return explicit error values instead of catching panics with recover()")
		}
	case *ast.SelectorExpr:
		if pkgIdent, ok := fun.X.(*ast.Ident); ok {
			if _, exists := importAliases[pkgIdent.Name]; exists && isPackageIdent(pkgIdent, loaded) {
				return
			}
		}
		checkEffectPortCall(fun, fset, loaded, allowedEffects, hints, v)
	}
}

func reportForbiddenTime(name string, line int, v *violationSet) {
	v.add("VC-PURE-03", "Non-deterministic time."+name+" reference is forbidden inside a capsule",
		line,
		"Inject current time via a ClockPort interface parameter")
}

func checkForbiddenTimeSelector(
	sel *ast.SelectorExpr,
	fset *token.FileSet,
	loaded *loadedPackage,
	importAliases map[string]string,
	v *violationSet,
) {
	if sel == nil || sel.Sel == nil || !forbiddenTimeCalls[sel.Sel.Name] {
		return
	}
	if pkgIdent, ok := sel.X.(*ast.Ident); ok {
		if impPath, exists := importAliases[pkgIdent.Name]; exists && impPath == "time" && isPackageIdent(pkgIdent, loaded) {
			reportForbiddenTime(sel.Sel.Name, fset.Position(sel.Pos()).Line, v)
			return
		}
	}
	if loaded != nil && loaded.info != nil {
		if obj := loaded.info.Uses[sel.Sel]; obj != nil && obj.Pkg() != nil && obj.Pkg().Path() == "time" {
			reportForbiddenTime(sel.Sel.Name, fset.Position(sel.Pos()).Line, v)
		}
	}
}

func checkForbiddenTimeIdent(
	ident *ast.Ident,
	fset *token.FileSet,
	loaded *loadedPackage,
	v *violationSet,
) {
	if ident == nil || loaded == nil || loaded.info == nil {
		return
	}
	if obj := loaded.info.Uses[ident]; obj != nil && obj.Pkg() != nil && obj.Pkg().Path() == "time" && forbiddenTimeCalls[obj.Name()] {
		reportForbiddenTime(obj.Name(), fset.Position(ident.Pos()).Line, v)
	}
}

func isBuiltinObject(ident *ast.Ident, loaded *loadedPackage) bool {
	if loaded != nil && loaded.info != nil {
		if obj := loaded.info.Uses[ident]; obj != nil {
			_, isBuiltin := obj.(*types.Builtin)
			return isBuiltin
		}
	}
	return true
}

func isPackageIdent(ident *ast.Ident, loaded *loadedPackage) bool {
	if loaded != nil && loaded.info != nil {
		if obj := loaded.info.Uses[ident]; obj != nil {
			_, isPkg := obj.(*types.PkgName)
			return isPkg
		}
	}
	return true
}

func buildAllowedEffects(spec *PassportSpec) map[string]map[string]bool {
	effects := make(map[string]map[string]bool)
	if spec == nil {
		return effects
	}
	for _, eff := range spec.Effects {
		portKey := strings.TrimSpace(eff.Port)
		if portKey == "" {
			continue
		}
		methods := effects[portKey]
		if methods == nil {
			methods = make(map[string]bool)
			effects[portKey] = methods
		}
		for _, m := range eff.Methods {
			methods[strings.TrimSpace(m)] = true
		}
	}
	return effects
}

func collectPortHints(
	file *ast.File,
	loaded *loadedPackage,
	importAliases map[string]string,
	spec *PassportSpec,
) *portHints {
	hints := &portHints{
		resolvedPortTypeIDs: make(map[string]bool),
		astPortVars:         make(map[string]string),
		astStructPorts:      make(map[string]string),
	}
	if spec == nil {
		return hints
	}

	interfaceNames := make(map[string]bool)
	structFields := make(map[string]map[string]ast.Expr)

	scanFiles := []*ast.File{file}
	if loaded != nil && len(loaded.files) > 0 {
		scanFiles = loaded.files
	}
	for _, f := range scanFiles {
		for _, decl := range f.Decls {
			gd, ok := decl.(*ast.GenDecl)
			if !ok || gd.Tok != token.TYPE {
				continue
			}
			for _, s := range gd.Specs {
				ts, ok := s.(*ast.TypeSpec)
				if !ok {
					continue
				}
				switch t := ts.Type.(type) {
				case *ast.InterfaceType:
					interfaceNames[ts.Name.Name] = true
				case *ast.StructType:
					if t.Fields != nil {
						fm := make(map[string]ast.Expr)
						for _, field := range t.Fields.List {
							for _, n := range field.Names {
								fm[n.Name] = field.Type
							}
						}
						structFields[ts.Name.Name] = fm
					}
				}
			}
		}
	}

	var entryFn *ast.FuncDecl
	for _, decl := range file.Decls {
		if fn, ok := decl.(*ast.FuncDecl); ok && fn.Name.Name == spec.EntryMethod {
			entryFn = fn
			break
		}
	}
	if entryFn == nil {
		return hints
	}

	externalPortTypes := make(map[string]bool)
	inspectPortFieldList := func(fields *ast.FieldList) {
		if fields == nil {
			return
		}
		for _, param := range fields.List {
			if portLabel, isPort := classifyPortExpr(param.Type, loaded, interfaceNames, importAliases); isPort {
				for _, n := range param.Names {
					hints.astPortVars[n.Name] = portLabel
				}
				externalPortTypes[portLabel] = true
				continue
			}
			tName := baseIdentName(param.Type)
			if fm, isStruct := structFields[tName]; isStruct {
				for _, pn := range param.Names {
					for fnName, fTypeExpr := range fm {
						if portLabel, isPort := classifyPortExpr(fTypeExpr, loaded, interfaceNames, importAliases); isPort {
							hints.astStructPorts[pn.Name+"."+fnName] = portLabel
							externalPortTypes[portLabel] = true
						}
					}
				}
			}
		}
	}
	inspectPortFieldList(entryFn.Recv)
	inspectPortFieldList(entryFn.Type.Params)

	if len(externalPortTypes) > 0 {
		for _, decl := range file.Decls {
			fn, ok := decl.(*ast.FuncDecl)
			if !ok || fn.Type.Params == nil {
				continue
			}
			for _, param := range fn.Type.Params.List {
				if portLabel, isPort := classifyPortExpr(param.Type, loaded, interfaceNames, importAliases); isPort && externalPortTypes[portLabel] {
					for _, n := range param.Names {
						hints.astPortVars[n.Name] = portLabel
					}
				}
			}
		}
	}

	return hints
}

func classifyPortExpr(
	expr ast.Expr,
	loaded *loadedPackage,
	localInterfaces map[string]bool,
	importAliases map[string]string,
) (string, bool) {
	unwrapped := unwrapParens(expr)
	if star, isStar := unwrapped.(*ast.StarExpr); isStar {
		unwrapped = unwrapParens(star.X)
	}
	if loaded != nil && loaded.info != nil {
		if resolved := loaded.info.TypeOf(unwrapped); isValidResolvedType(resolved) {
			for {
				p, ok := resolved.(*types.Pointer)
				if !ok {
					break
				}
				resolved = p.Elem()
			}
			if _, isTP := resolved.(*types.TypeParam); isTP {
				return "", false
			}
			iface, isIface := resolved.Underlying().(*types.Interface)
			if !isIface {
				return "", false
			}
			errType := types.Universe.Lookup("error").Type()
			if types.Identical(resolved, errType) || iface.NumMethods() == 0 {
				return "", false
			}
			cands := portTypeCandidates(resolved)
			if len(cands) > 0 {
				return cands[0], true
			}
			return resolved.String(), true
		}
	}

	switch t := unwrapped.(type) {
	case *ast.Ident:
		if localInterfaces[t.Name] {
			return t.Name, true
		}
	case *ast.SelectorExpr:
		if pkgIdent, ok := t.X.(*ast.Ident); ok {
			if impPath, exists := importAliases[pkgIdent.Name]; exists && isExternalNonStdImport(impPath) {
				return pkgIdent.Name + "." + t.Sel.Name, true
			}
		}
	}
	return "", false
}

func isExternalNonStdImport(impPath string) bool {
	firstSeg := impPath
	if idx := strings.Index(impPath, "/"); idx >= 0 {
		firstSeg = impPath[:idx]
	}
	return strings.Contains(firstSeg, ".")
}

func isValidResolvedType(t types.Type) bool {
	if t == nil {
		return false
	}
	if b, ok := t.(*types.Basic); ok && b.Kind() == types.Invalid {
		return false
	}
	return true
}

func checkEffectPortCall(
	sel *ast.SelectorExpr,
	fset *token.FileSet,
	loaded *loadedPackage,
	allowedEffects map[string]map[string]bool,
	hints *portHints,
	v *violationSet,
) {
	methodName := sel.Sel.Name
	line := fset.Position(sel.Pos()).Line

	if loaded != nil && loaded.info != nil {
		if recvType := loaded.info.TypeOf(sel.X); isValidResolvedType(recvType) {
			for {
				p, ok := recvType.(*types.Pointer)
				if !ok {
					break
				}
				recvType = p.Elem()
			}
			if _, isTP := recvType.(*types.TypeParam); isTP {
				return
			}
			iface, isIface := recvType.Underlying().(*types.Interface)
			if !isIface {
				return
			}
			errType := types.Universe.Lookup("error").Type()
			if types.Identical(recvType, errType) || iface.NumMethods() == 0 {
				return
			}
			candidates := portTypeCandidates(recvType)
			if isKnownPortOrMatchesEffects(sel.X, candidates, hints) {
				if !isEffectMethodAllowed(candidates, methodName, allowedEffects) {
					portLabel := recvType.String()
					if len(candidates) > 0 {
						portLabel = candidates[0]
					}
					v.add("VC-PURE-05", "Undeclared effect port call "+portLabel+"."+methodName+"()", line,
						"Declare port "+portLabel+" and method "+methodName+" in the Passport YAML effects section")
				}
			}
			return
		}
	}

	switch rx := sel.X.(type) {
	case *ast.Ident:
		if portName, ok := hints.astPortVars[rx.Name]; ok {
			cands := candidatesForAstPortLabel(portName)
			if !isEffectMethodAllowed(cands, methodName, allowedEffects) {
				v.add("VC-PURE-05", "Undeclared effect port call "+portName+"."+methodName+"()", line,
					"Declare port "+portName+" and method "+methodName+" in the Passport YAML effects section")
			}
		}
	case *ast.SelectorExpr:
		if base, ok := rx.X.(*ast.Ident); ok {
			if portName, ok := hints.astStructPorts[base.Name+"."+rx.Sel.Name]; ok {
				cands := candidatesForAstPortLabel(portName)
				if !isEffectMethodAllowed(cands, methodName, allowedEffects) {
					v.add("VC-PURE-05", "Undeclared effect port call "+portName+"."+methodName+"()", line,
						"Declare port "+portName+" and method "+methodName+" in the Passport YAML effects section")
				}
			}
		}
	}
}

func isKnownPortOrMatchesEffects(expr ast.Expr, candidates []string, hints *portHints) bool {
	switch rx := unwrapParens(expr).(type) {
	case *ast.Ident:
		if _, ok := hints.astPortVars[rx.Name]; ok {
			return true
		}
	case *ast.SelectorExpr:
		if base, ok := rx.X.(*ast.Ident); ok {
			if _, ok := hints.astStructPorts[base.Name+"."+rx.Sel.Name]; ok {
				return true
			}
		}
	}
	for _, c := range candidates {
		for _, astLabel := range hints.astPortVars {
			if matchesPortKey(astLabel, []string{c}) {
				return true
			}
		}
		for _, astLabel := range hints.astStructPorts {
			if matchesPortKey(astLabel, []string{c}) {
				return true
			}
		}
	}
	return false
}

func candidatesForAstPortLabel(portLabel string) []string {
	if idx := strings.LastIndex(portLabel, "."); idx >= 0 {
		return []string{portLabel[idx+1:], portLabel}
	}
	return []string{portLabel}
}

func portTypeCandidates(t types.Type) []string {
	named, ok := t.(*types.Named)
	if !ok || named.Obj() == nil {
		return nil
	}
	simple := named.Obj().Name()
	candidates := []string{simple}
	if pkg := named.Obj().Pkg(); pkg != nil {
		candidates = append(candidates, pkg.Name()+"."+simple)
		candidates = append(candidates, pkg.Path()+"."+simple)
	}
	return candidates
}

func isEffectMethodAllowed(candidates []string, methodName string, allowedEffects map[string]map[string]bool) bool {
	for portKey, methods := range allowedEffects {
		if !methods[methodName] {
			continue
		}
		if matchesPortKey(portKey, candidates) {
			return true
		}
	}
	return false
}

func matchesPortKey(portKey string, candidates []string) bool {
	for _, c := range candidates {
		if portKey == c {
			return true
		}
	}
	if !strings.Contains(portKey, ".") && !strings.Contains(portKey, "/") {
		for _, c := range candidates {
			if c == portKey || strings.HasSuffix(c, "."+portKey) {
				return true
			}
		}
	} else {
		simpleKey := portKey
		if idx := strings.LastIndex(portKey, "."); idx >= 0 {
			simpleKey = portKey[idx+1:]
		} else {
			simpleKey = filepath.Base(portKey)
		}
		for _, c := range candidates {
			if c == simpleKey || strings.HasSuffix(c, "."+simpleKey) {
				return true
			}
		}
	}
	return false
}

func checkBlankCallDiscard(stmt *ast.AssignStmt, fset *token.FileSet, v *violationSet) {
	if len(stmt.Rhs) == 1 && len(stmt.Lhs) >= 1 {
		if _, isCall := unwrapParens(stmt.Rhs[0]).(*ast.CallExpr); isCall {
			for _, lhs := range stmt.Lhs {
				if id, ok := unwrapParens(lhs).(*ast.Ident); ok && id.Name == "_" {
					v.add("VC-ANTI-01", "Discarding call return value via blank identifier '_' is forbidden",
						fset.Position(id.Pos()).Line,
						"Handle all return values and errors explicitly instead of assigning to '_'")
					return
				}
			}
		}
		return
	}
	if len(stmt.Rhs) == len(stmt.Lhs) {
		for i, lhs := range stmt.Lhs {
			id, ok := unwrapParens(lhs).(*ast.Ident)
			if !ok || id.Name != "_" {
				continue
			}
			if _, isCall := unwrapParens(stmt.Rhs[i]).(*ast.CallExpr); isCall {
				v.add("VC-ANTI-01", "Discarding call return value via blank identifier '_' is forbidden",
					fset.Position(id.Pos()).Line,
					"Handle all return values and errors explicitly instead of assigning to '_'")
			}
		}
	}
}

func checkAntiCheatComments(fset *token.FileSet, file *ast.File, v *violationSet) {
	for _, cg := range file.Comments {
		for _, c := range cg.List {
			if nolintPattern.MatchString(c.Text) {
				v.add("VC-ANTI-01", "Suppressing linter directives (//nolint) is forbidden inside a capsule",
					fset.Position(c.Pos()).Line,
					"Remove //nolint and fix the underlying issue")
			}
		}
	}
}
