package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"go/ast"
	"go/format"
	"go/parser"
	"go/printer"
	"go/token"
	"go/types"
	"io"
	"os"
	"path/filepath"
	"strings"
)

type PassportSpec struct {
	Capsule     string            `json:"capsule"`
	TargetClass string            `json:"targetClass"`
	EntryMethod string            `json:"entryMethod"`
	Intent      string            `json:"intent"`
	Signature   *SignatureSpec    `json:"signature"`
	Effects     []EffectAllowance `json:"effects"`
	Rules       []RuleDef         `json:"rules"`
}

type SignatureSpec struct {
	Input         string `json:"input"`
	Output        string `json:"output"`
	Errors        string `json:"errors"`
	ResultWrapper string `json:"resultWrapper"`
}

type EffectAllowance struct {
	Port    string   `json:"port"`
	Methods []string `json:"methods"`
}

type RuleDef struct {
	ID   string `json:"id"`
	Text string `json:"text"`
}

type VericodeConfig struct {
	AllowBoundaryNullable bool `json:"allowBoundaryNullable"`
}

type GraphNode struct {
	ID        string            `json:"id"`
	Kind      string            `json:"kind"`
	Name      string            `json:"name"`
	FilePath  string            `json:"filePath"`
	StartLine int               `json:"startLine"`
	EndLine   int               `json:"endLine"`
	Signature string            `json:"signature"`
	Metadata  map[string]string `json:"metadata"`
}

type GraphEdge struct {
	FromID string `json:"fromId"`
	ToID   string `json:"toId"`
	Kind   string `json:"kind"`
}

type IndexedFileDelta struct {
	RelativePath string      `json:"relativePath"`
	Sha256       string      `json:"sha256"`
	Nodes        []GraphNode `json:"nodes"`
	Edges        []GraphEdge `json:"edges"`
}

type GraphDelta struct {
	UpsertedFiles        []IndexedFileDelta `json:"upsertedFiles"`
	DeletedRelativePaths []string           `json:"deletedRelativePaths"`
}

type ViolationItem struct {
	RuleID                string         `json:"ruleId"`
	RuleText              string         `json:"ruleText"`
	File                  string         `json:"file"`
	Line                  int            `json:"line"`
	MinimalCounterexample map[string]any `json:"minimalCounterexample"`
	Hint                  string         `json:"hint"`
}

type ViolationsResponse struct {
	Violations []ViolationItem `json:"violations"`
}

type PathsResponse struct {
	Paths []string `json:"paths"`
}

type StubVariants struct {
	PackageName          string  `json:"packageName"`
	PanicStubSource      string  `json:"panicStubSource"`
	ZeroReturnStubSource string  `json:"zeroReturnStubSource"`
	NilErrorStubSource   *string `json:"nilErrorStubSource"`
}

type MutantSite struct {
	ID            string `json:"id"`
	Line          int    `json:"line"`
	Mutator       string `json:"mutator"`
	Description   string `json:"description"`
	IsErrorReturn bool   `json:"isErrorReturn"`
}

type MutantPlan struct {
	PackageName        string       `json:"packageName"`
	InstrumentedSource string       `json:"instrumentedSource"`
	Mutants            []MutantSite `json:"mutants"`
}

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: vericode-go-helper <subcommand>")
		os.Exit(2)
	}
	subcommand := os.Args[1]
	stdinBytes, err := io.ReadAll(os.Stdin)
	if err != nil {
		fmt.Fprintf(os.Stderr, "failed reading stdin: %v\n", err)
		os.Exit(1)
	}

	var result any
	switch subcommand {
	case "index":
		result, err = runIndex(stdinBytes)
	case "check-purity":
		result, err = runCheckPurity(stdinBytes)
	case "check-harness":
		result, err = runCheckHarness(stdinBytes)
	case "check-wiring":
		result, err = runCheckWiring(stdinBytes)
	case "resolve-protected":
		result, err = runResolveProtected(stdinBytes)
	case "gen-stub":
		result, err = runGenStub(stdinBytes)
	case "gen-mutants":
		result, err = runGenMutants(stdinBytes)
	default:
		fmt.Fprintf(os.Stderr, "unknown subcommand: %s\n", subcommand)
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "%s failed: %v\n", subcommand, err)
		os.Exit(1)
	}

	enc := json.NewEncoder(os.Stdout)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(result); err != nil {
		fmt.Fprintf(os.Stderr, "failed encoding response: %v\n", err)
		os.Exit(1)
	}
}

func readModulePath(workspaceRoot string) string {
	if workspaceRoot == "" {
		return ""
	}
	data, err := os.ReadFile(filepath.Join(workspaceRoot, "go.mod"))
	if err != nil {
		return ""
	}
	for _, rawLine := range strings.Split(string(data), "\n") {
		line := rawLine
		if idx := strings.Index(line, "//"); idx >= 0 {
			line = line[:idx]
		}
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[0] == "module" {
			return strings.Trim(fields[1], `"'`)
		}
	}
	return ""
}

func resolveModuleSubdir(workspaceRoot, modulePath, importPath string) (string, bool) {
	if workspaceRoot == "" || modulePath == "" {
		return "", false
	}
	if importPath == modulePath {
		return workspaceRoot, true
	}
	prefix := modulePath + "/"
	if strings.HasPrefix(importPath, prefix) {
		rel := strings.TrimPrefix(importPath, prefix)
		dir := filepath.Join(workspaceRoot, filepath.FromSlash(rel))
		info, err := os.Stat(dir)
		if err == nil && info.IsDir() {
			return dir, true
		}
	}
	return "", false
}

type loadedPackage struct {
	pkg   *types.Package
	files []*ast.File
	paths []string
	info  *types.Info
}

type moduleTypeLoader struct {
	workspaceRoot string
	modulePath    string
	fset          *token.FileSet
	cache         map[string]*loadedPackage
	visiting      map[string]bool
	stdlib        map[string]*types.Package
}

func newModuleTypeLoader(workspaceRoot string) *moduleTypeLoader {
	return &moduleTypeLoader{
		workspaceRoot: workspaceRoot,
		modulePath:    readModulePath(workspaceRoot),
		fset:          token.NewFileSet(),
		cache:         make(map[string]*loadedPackage),
		visiting:      make(map[string]bool),
		stdlib:        buildStdlibStubs(),
	}
}

func buildStdlibStubs() map[string]*types.Package {
	stubs := make(map[string]*types.Package)
	errType := types.Universe.Lookup("error").Type()
	strType := types.Typ[types.String]
	anyType := types.Universe.Lookup("any").Type()

	errPkg := types.NewPackage("errors", "errors")
	errPkg.Scope().Insert(types.NewFunc(
		token.NoPos,
		errPkg,
		"New",
		types.NewSignatureType(
			nil, nil, nil,
			types.NewTuple(types.NewVar(token.NoPos, errPkg, "text", strType)),
			types.NewTuple(types.NewVar(token.NoPos, errPkg, "", errType)),
			false,
		),
	))
	errPkg.MarkComplete()
	stubs["errors"] = errPkg

	fmtPkg := types.NewPackage("fmt", "fmt")
	fmtPkg.Scope().Insert(types.NewFunc(
		token.NoPos,
		fmtPkg,
		"Errorf",
		types.NewSignatureType(
			nil, nil, nil,
			types.NewTuple(
				types.NewVar(token.NoPos, fmtPkg, "format", strType),
				types.NewVar(token.NoPos, fmtPkg, "a", types.NewSlice(anyType)),
			),
			types.NewTuple(types.NewVar(token.NoPos, fmtPkg, "", errType)),
			true,
		),
	))
	fmtPkg.Scope().Insert(types.NewFunc(
		token.NoPos,
		fmtPkg,
		"Sprintf",
		types.NewSignatureType(
			nil, nil, nil,
			types.NewTuple(
				types.NewVar(token.NoPos, fmtPkg, "format", strType),
				types.NewVar(token.NoPos, fmtPkg, "a", types.NewSlice(anyType)),
			),
			types.NewTuple(types.NewVar(token.NoPos, fmtPkg, "", strType)),
			true,
		),
	))
	fmtPkg.MarkComplete()
	stubs["fmt"] = fmtPkg
	return stubs
}

func (l *moduleTypeLoader) Import(path string) (*types.Package, error) {
	if path == "unsafe" {
		return types.Unsafe, nil
	}
	if loaded, ok := l.cache[path]; ok {
		return loaded.pkg, nil
	}
	if stub, ok := l.stdlib[path]; ok {
		return stub, nil
	}
	if l.visiting[path] {
		return types.NewPackage(path, guessPackageName(path)), nil
	}
	if dir, ok := resolveModuleSubdir(l.workspaceRoot, l.modulePath, path); ok {
		loaded, err := l.loadDir(path, dir)
		if err == nil && loaded.pkg != nil {
			return loaded.pkg, nil
		}
	}
	pkg := types.NewPackage(path, guessPackageName(path))
	pkg.MarkComplete()
	return pkg, nil
}

func (l *moduleTypeLoader) loadDir(importPath string, dir string) (*loadedPackage, error) {
	if loaded, ok := l.cache[importPath]; ok {
		return loaded, nil
	}
	l.visiting[importPath] = true
	defer delete(l.visiting, importPath)

	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, err
	}
	var paths []string
	var files []*ast.File
	pkgName := ""
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		if !strings.HasSuffix(name, ".go") || strings.HasSuffix(name, "_test.go") {
			continue
		}
		fullPath := filepath.Join(dir, name)
		f, parseErr := parser.ParseFile(l.fset, fullPath, nil, parser.ParseComments)
		if parseErr != nil {
			continue
		}
		if pkgName == "" {
			pkgName = f.Name.Name
		} else if f.Name.Name != pkgName {
			continue
		}
		paths = append(paths, fullPath)
		files = append(files, f)
	}
	if len(files) == 0 {
		pkg := types.NewPackage(importPath, guessPackageName(importPath))
		pkg.MarkComplete()
		loaded := &loadedPackage{pkg: pkg, info: &types.Info{}}
		l.cache[importPath] = loaded
		return loaded, nil
	}

	info := &types.Info{
		Types:      make(map[ast.Expr]types.TypeAndValue),
		Defs:       make(map[*ast.Ident]types.Object),
		Uses:       make(map[*ast.Ident]types.Object),
		Selections: make(map[*ast.SelectorExpr]*types.Selection),
	}
	cfg := types.Config{
		Importer: l,
		Error:    func(error) {},
	}
	pkg, _ := cfg.Check(importPath, l.fset, files, info)
	if pkg == nil {
		pkg = types.NewPackage(importPath, pkgName)
		pkg.MarkComplete()
	}
	loaded := &loadedPackage{
		pkg:   pkg,
		files: files,
		paths: paths,
		info:  info,
	}
	l.cache[importPath] = loaded
	return loaded, nil
}

func (l *moduleTypeLoader) loadForFile(filePath string) (*loadedPackage, *ast.File, error) {
	absFile, err := filepath.Abs(filePath)
	if err != nil {
		absFile = filePath
	}
	dir := filepath.Dir(absFile)
	importPath := l.dirToImportPath(dir)
	loaded, err := l.loadDir(importPath, dir)
	if err != nil {
		return nil, nil, err
	}
	for i, p := range loaded.paths {
		if sameFilePath(p, absFile) {
			return loaded, loaded.files[i], nil
		}
	}
	f, err := parser.ParseFile(l.fset, absFile, nil, parser.ParseComments)
	if err != nil {
		return nil, nil, err
	}
	return loaded, f, nil
}

func (l *moduleTypeLoader) dirToImportPath(dir string) string {
	if l.workspaceRoot != "" && l.modulePath != "" {
		rel, err := filepath.Rel(l.workspaceRoot, dir)
		if err == nil && !strings.HasPrefix(rel, "..") {
			slash := filepath.ToSlash(rel)
			if slash == "." || slash == "" {
				return l.modulePath
			}
			return l.modulePath + "/" + slash
		}
	}
	return filepath.ToSlash(dir)
}

func guessPackageName(importPath string) string {
	parts := strings.Split(strings.TrimSuffix(importPath, "/"), "/")
	last := parts[len(parts)-1]
	if strings.HasPrefix(last, "v") && len(last) > 1 && isAllDigits(last[1:]) && len(parts) >= 2 {
		last = parts[len(parts)-2]
	}
	if dot := strings.LastIndex(last, ".v"); dot > 0 && isAllDigits(last[dot+2:]) {
		last = last[:dot]
	}
	if idx := strings.LastIndex(last, "-"); idx >= 0 && idx+1 < len(last) {
		last = last[idx+1:]
	}
	return last
}

func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func sameFilePath(a, b string) bool {
	ca := filepath.Clean(a)
	cb := filepath.Clean(b)
	if ca == cb {
		return true
	}
	ra, errA := filepath.EvalSymlinks(ca)
	rb, errB := filepath.EvalSymlinks(cb)
	return errA == nil && errB == nil && ra == rb
}

func toRelativeSlash(workspaceRoot, filePath string) string {
	if workspaceRoot == "" {
		return filepath.ToSlash(filePath)
	}
	absRoot, err1 := filepath.Abs(workspaceRoot)
	absFile, err2 := filepath.Abs(filePath)
	if err1 == nil && err2 == nil {
		if rel, err := filepath.Rel(absRoot, absFile); err == nil && !strings.HasPrefix(rel, "..") {
			return filepath.ToSlash(rel)
		}
	}
	return filepath.ToSlash(filePath)
}

func fileSha256(path string) (string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:]), nil
}

func exprToString(fset *token.FileSet, expr ast.Expr) string {
	if expr == nil {
		return ""
	}
	var buf bytes.Buffer
	_ = printer.Fprint(&buf, fset, expr)
	return buf.String()
}

func formatGoFile(fset *token.FileSet, file *ast.File) (string, error) {
	var buf bytes.Buffer
	if err := printer.Fprint(&buf, fset, file); err != nil {
		return "", err
	}
	formatted, err := format.Source(buf.Bytes())
	if err != nil {
		return buf.String(), nil
	}
	return string(formatted), nil
}

func buildImportAliasMap(file *ast.File) map[string]string {
	aliases := make(map[string]string)
	for _, imp := range file.Imports {
		path := strings.Trim(imp.Path.Value, `"`)
		var name string
		if imp.Name != nil {
			name = imp.Name.Name
		} else {
			name = guessPackageName(path)
		}
		if name != "_" && name != "." {
			aliases[name] = path
		}
	}
	return aliases
}

func funcTypeReturnSlots(ft *ast.FuncType) []ast.Expr {
	if ft == nil || ft.Results == nil {
		return nil
	}
	var slots []ast.Expr
	for _, f := range ft.Results.List {
		if len(f.Names) == 0 {
			slots = append(slots, f.Type)
		} else {
			for range f.Names {
				slots = append(slots, f.Type)
			}
		}
	}
	return slots
}

func isErrorReturnFuncType(ft *ast.FuncType) bool {
	slots := funcTypeReturnSlots(ft)
	if len(slots) == 0 {
		return false
	}
	ident, ok := unwrapParens(slots[len(slots)-1]).(*ast.Ident)
	return ok && ident.Name == "error"
}

func unwrapParens(expr ast.Expr) ast.Expr {
	for {
		p, ok := expr.(*ast.ParenExpr)
		if !ok {
			return expr
		}
		expr = p.X
	}
}
