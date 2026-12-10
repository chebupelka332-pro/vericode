package main

import (
	"encoding/json"
	"go/ast"
	"go/parser"
	"go/token"
	"go/types"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

type checkHarnessRequest struct {
	CheckFile string        `json:"checkFile"`
	Spec      *PassportSpec `json:"spec"`
}

type checkWiringRequest struct {
	WorkspaceRoot string        `json:"workspaceRoot"`
	GoFiles       []string      `json:"goFiles"`
	Spec          *PassportSpec `json:"spec"`
}

type resolveProtectedRequest struct {
	WorkspaceRoot string        `json:"workspaceRoot"`
	CapsuleFile   string        `json:"capsuleFile"`
	Spec          *PassportSpec `json:"spec"`
}

var (
	vericodeRuleCommentRe = regexp.MustCompile(`//\s*vericode:rule\s+([A-Za-z0-9_-]+)`)
	checksRuleCommentRe   = regexp.MustCompile(`@ChecksRule\(\s*"([^"]+)"\s*\)`)
)

func runCheckHarness(raw []byte) (ViolationsResponse, error) {
	var req checkHarnessRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return ViolationsResponse{}, err
	}
	fset := token.NewFileSet()
	file, err := parser.ParseFile(fset, req.CheckFile, nil, parser.ParseComments)
	if err != nil {
		return ViolationsResponse{}, err
	}

	v := newViolationSet(filepath.ToSlash(req.CheckFile))
	covered := make(map[string]bool)

	for _, decl := range file.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if !ok || fn.Recv != nil || fn.Body == nil || !strings.HasPrefix(fn.Name.Name, "Test") {
			continue
		}
		fnStartLine := fset.Position(fn.Pos()).Line
		fnEndLine := fset.Position(fn.End()).Line

		tReceivers := collectTestingReceivers(fset, fn.Type.Params)
		hasSkip := false
		skipLine := fnStartLine
		hasAssert := false
		var ruleCalls []string

		var walkHarness func(node ast.Node, vcReceivers map[string]bool)
		walkHarness = func(node ast.Node, vcReceivers map[string]bool) {
			if node == nil {
				return
			}
			ast.Inspect(node, func(n ast.Node) bool {
				if n == nil {
					return false
				}
				if lit, ok := n.(*ast.FuncLit); ok && n != node {
					nextVc := copyBoolMap(vcReceivers)
					collectVcCheckReceivers(fset, lit.Type.Params, nextVc)
					walkHarness(lit.Body, nextVc)
					return false
				}
				call, ok := n.(*ast.CallExpr)
				if !ok {
					return true
				}
				funExpr := unwrapGenericIndex(call.Fun)
				switch fun := funExpr.(type) {
				case *ast.Ident:
					if fun.Name == "vcForAll" || fun.Name == "vcCheckRule" {
						hasAssert = true
						if len(call.Args) >= 2 {
							if lit, ok := call.Args[1].(*ast.BasicLit); ok && lit.Kind == token.STRING {
								if unq, err := strconv.Unquote(lit.Value); err == nil && unq != "" {
									ruleCalls = append(ruleCalls, unq)
								}
							}
						}
					}
				case *ast.SelectorExpr:
					recvIdent, ok := unwrapParens(fun.X).(*ast.Ident)
					if !ok {
						return true
					}
					sel := fun.Sel.Name
					if tReceivers[recvIdent.Name] {
						if sel == "Skip" || sel == "SkipNow" || sel == "Skipf" {
							hasSkip = true
							skipLine = fset.Position(call.Pos()).Line
						}
						if isTestingAssertionMethod(sel) {
							hasAssert = true
						}
					} else if vcReceivers[recvIdent.Name] {
						if isVcCheckAssertionMethod(sel) {
							hasAssert = true
						}
					}
				}
				return true
			})
		}
		walkHarness(fn.Body, map[string]bool{})

		if hasSkip {
			v.add("VC-ANTI-01", "t.Skip* is forbidden in verification harness test "+fn.Name.Name, skipLine,
				"Remove t.Skip* and ensure all property/example checks execute")
			continue
		}
		if !hasAssert {
			v.add("VC-ANTI-01", "Harness test "+fn.Name.Name+" contains no assertions or failure calls", fnStartLine,
				"Add vcForAll, c.Assert*, t.Fatal*, or t.Error* checks")
			continue
		}

		for _, r := range ruleCalls {
			covered[r] = true
		}
		if fn.Doc != nil {
			for _, c := range fn.Doc.List {
				extractRuleComments(c.Text, covered)
			}
		}
		for _, cg := range file.Comments {
			cLine := fset.Position(cg.Pos()).Line
			if cLine >= fnStartLine-2 && cLine <= fnEndLine {
				for _, c := range cg.List {
					extractRuleComments(c.Text, covered)
				}
			}
		}
	}

	if req.Spec != nil {
		for _, rule := range req.Spec.Rules {
			if !covered[rule.ID] {
				v.add(rule.ID, rule.Text, 1,
					"Rule "+rule.ID+" is not referenced by any Test* function with //vericode:rule "+rule.ID+" or vcForAll(t, \""+rule.ID+"\", ...) and an assertion without t.Skip*")
			}
		}
	}

	return ViolationsResponse{Violations: v.items}, nil
}

func unwrapGenericIndex(expr ast.Expr) ast.Expr {
	for {
		switch t := unwrapParens(expr).(type) {
		case *ast.IndexExpr:
			expr = t.X
		case *ast.IndexListExpr:
			expr = t.X
		default:
			return expr
		}
	}
}

func collectTestingReceivers(fset *token.FileSet, params *ast.FieldList) map[string]bool {
	out := make(map[string]bool)
	if params == nil {
		return out
	}
	for _, field := range params.List {
		tStr := exprToString(fset, field.Type)
		if strings.HasSuffix(tStr, "testing.T") || strings.HasSuffix(tStr, "testing.TB") {
			for _, n := range field.Names {
				out[n.Name] = true
			}
		}
	}
	return out
}

func collectVcCheckReceivers(fset *token.FileSet, params *ast.FieldList, out map[string]bool) {
	if params == nil {
		return
	}
	for _, field := range params.List {
		if baseIdentName(field.Type) == "VcCheck" {
			for _, n := range field.Names {
				out[n.Name] = true
			}
		}
	}
}

func copyBoolMap(src map[string]bool) map[string]bool {
	dst := make(map[string]bool, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

func isTestingAssertionMethod(sel string) bool {
	switch sel {
	case "Error", "Errorf", "Fatal", "Fatalf", "Fail", "FailNow":
		return true
	default:
		return false
	}
}

func isVcCheckAssertionMethod(sel string) bool {
	if strings.HasPrefix(sel, "Assert") {
		return true
	}
	return isTestingAssertionMethod(sel)
}

func extractRuleComments(text string, out map[string]bool) {
	for _, m := range vericodeRuleCommentRe.FindAllStringSubmatch(text, -1) {
		if len(m) >= 2 && m[1] != "" {
			out[strings.TrimSpace(m[1])] = true
		}
	}
	for _, m := range checksRuleCommentRe.FindAllStringSubmatch(text, -1) {
		if len(m) >= 2 && m[1] != "" {
			out[strings.TrimSpace(m[1])] = true
		}
	}
}

func runCheckWiring(raw []byte) (ViolationsResponse, error) {
	var req checkWiringRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return ViolationsResponse{}, err
	}
	if req.Spec == nil || strings.TrimSpace(req.Spec.EntryMethod) == "" {
		return ViolationsResponse{Violations: []ViolationItem{}}, nil
	}

	capsulePath := resolveCapsulePath(req.WorkspaceRoot, req.Spec)
	loader := newModuleTypeLoader(req.WorkspaceRoot)
	capsulePkgImport, capsulePkgName, capsuleRecvType := inspectCapsuleEntryTarget(loader, capsulePath, req.Spec.EntryMethod)
	capsuleRelDir := filepath.ToSlash(filepath.Dir(toRelativeSlash(req.WorkspaceRoot, capsulePath)))

	violations := make([]ViolationItem, 0)
	seenFuncs := make(map[string]bool)

	for _, filePath := range req.GoFiles {
		if !strings.HasSuffix(filePath, ".go") || strings.HasSuffix(filePath, "_test.go") {
			continue
		}
		if capsulePath != "" && sameFilePath(filePath, capsulePath) {
			continue
		}
		loaded, fileAst, err := loader.loadForFile(filePath)
		if err != nil || fileAst == nil {
			continue
		}

		relFile := toRelativeSlash(req.WorkspaceRoot, filePath)
		fileRelDir := path.Dir(relFile)
		samePkg := capsuleRelDir != "" && fileRelDir == capsuleRelDir
		importedAliases, dotImported := findMatchingImportAliases(fileAst, capsulePkgImport, capsulePkgName)
		if !samePkg && len(importedAliases) == 0 && !dotImported {
			continue
		}

		for _, decl := range fileAst.Decls {
			fn, ok := decl.(*ast.FuncDecl)
			if !ok || fn.Body == nil {
				continue
			}
			if !callsCapsuleEntryMethod(fn.Body, loaded, req.Spec.EntryMethod, capsulePkgImport, capsuleRecvType, samePkg, importedAliases, dotImported) {
				continue
			}
			fnLine := loader.fset.Position(fn.Pos()).Line
			fnKey := relFile + ":" + fn.Name.Name + ":" + strconv.Itoa(fnLine)
			if seenFuncs[fnKey] {
				continue
			}
			seenFuncs[fnKey] = true

			hasLoop, cc := analyzeWiringComplexity(fn.Body)
			if cc > 4 {
				violations = append(violations, ViolationItem{
					RuleID:   "VC-WIRE-01",
					RuleText: "Adapter calling " + req.Spec.EntryMethod + " must have cyclomatic complexity <= 4",
					File:     relFile,
					Line:     fnLine,
					MinimalCounterexample: map[string]any{
						"complexity": cc,
						"method":     fn.Name.Name,
					},
					Hint: "Move branching business logic into the capsule; keep adapters thin",
				})
			}
			if hasLoop {
				violations = append(violations, ViolationItem{
					RuleID:   "VC-WIRE-02",
					RuleText: "Adapter calling " + req.Spec.EntryMethod + " must not contain loops",
					File:     relFile,
					Line:     fnLine,
					MinimalCounterexample: map[string]any{
						"method": fn.Name.Name,
					},
					Hint: "Remove for/range loops from the adapter; iterate inside the capsule",
				})
			}
		}
	}

	return ViolationsResponse{Violations: violations}, nil
}

func resolveCapsulePath(workspaceRoot string, spec *PassportSpec) string {
	if spec == nil {
		return ""
	}
	raw := strings.TrimSpace(strings.ReplaceAll(spec.TargetClass, `\`, `/`))
	for strings.HasPrefix(raw, "./") {
		raw = raw[2:]
	}
	if raw == "" {
		return ""
	}
	var candidate string
	if filepath.IsAbs(raw) {
		candidate = filepath.Clean(raw)
	} else {
		candidate = filepath.Join(workspaceRoot, filepath.FromSlash(raw))
	}
	info, err := os.Stat(candidate)
	if err != nil || !info.IsDir() {
		return candidate
	}
	return resolveCapsuleInDir(candidate, spec.EntryMethod)
}

func resolveCapsuleInDir(dir, entryMethod string) string {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return dir
	}
	var goFiles []string
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		if strings.HasSuffix(name, ".go") && !strings.HasSuffix(name, "_test.go") {
			goFiles = append(goFiles, filepath.Join(dir, name))
		}
	}
	if len(goFiles) == 0 {
		return dir
	}
	sort.Strings(goFiles)
	if strings.TrimSpace(entryMethod) != "" {
		fset := token.NewFileSet()
		for _, f := range goFiles {
			parsed, parseErr := parser.ParseFile(fset, f, nil, 0)
			if parseErr != nil {
				continue
			}
			for _, decl := range parsed.Decls {
				if fn, ok := decl.(*ast.FuncDecl); ok && fn.Name.Name == entryMethod {
					return f
				}
			}
		}
	}
	return goFiles[0]
}

func inspectCapsuleEntryTarget(loader *moduleTypeLoader, capsulePath, entryMethod string) (string, string, string) {
	if capsulePath == "" {
		return "", "", ""
	}
	loaded, fileAst, err := loader.loadForFile(capsulePath)
	if err != nil || fileAst == nil {
		return "", "", ""
	}
	pkgImport := loader.dirToImportPath(filepath.Dir(capsulePath))
	pkgName := fileAst.Name.Name
	if loaded != nil && loaded.pkg != nil {
		pkgImport = loaded.pkg.Path()
		pkgName = loaded.pkg.Name()
	}
	recvType := ""
	for _, decl := range fileAst.Decls {
		fn, ok := decl.(*ast.FuncDecl)
		if !ok || fn.Name.Name != entryMethod {
			continue
		}
		if fn.Recv != nil && len(fn.Recv.List) > 0 {
			recvType = baseIdentName(fn.Recv.List[0].Type)
		}
		break
	}
	return pkgImport, pkgName, recvType
}

func findMatchingImportAliases(file *ast.File, targetImport, targetPkgName string) (map[string]bool, bool) {
	aliases := make(map[string]bool)
	dot := false
	for _, imp := range file.Imports {
		impPath := strings.Trim(imp.Path.Value, `"`)
		if impPath != targetImport {
			continue
		}
		if imp.Name != nil {
			if imp.Name.Name == "." {
				dot = true
			} else if imp.Name.Name != "_" {
				aliases[imp.Name.Name] = true
			}
		} else {
			if targetPkgName != "" {
				aliases[targetPkgName] = true
			}
			aliases[guessPackageName(impPath)] = true
		}
	}
	return aliases, dot
}

func callsCapsuleEntryMethod(
	body *ast.BlockStmt,
	loaded *loadedPackage,
	entryMethod string,
	capsulePkgImport string,
	capsuleRecvType string,
	samePkg bool,
	importedAliases map[string]bool,
	dotImported bool,
) bool {
	matched := false
	ast.Inspect(body, func(n ast.Node) bool {
		if matched {
			return false
		}
		call, ok := n.(*ast.CallExpr)
		if !ok {
			return true
		}
		switch fun := call.Fun.(type) {
		case *ast.Ident:
			if capsuleRecvType == "" && fun.Name == entryMethod && (samePkg || dotImported) {
				matched = true
				return false
			}
		case *ast.SelectorExpr:
			if fun.Sel.Name != entryMethod {
				return true
			}
			if capsuleRecvType == "" {
				if x, ok := fun.X.(*ast.Ident); ok && importedAliases[x.Name] {
					if isPackageIdent(x, loaded) {
						matched = true
						return false
					}
				}
			} else {
				if loaded != nil && loaded.info != nil {
					if recvT := loaded.info.TypeOf(fun.X); recvT != nil {
						for {
							p, ok := recvT.(*types.Pointer)
							if !ok {
								break
							}
							recvT = p.Elem()
						}
						if named, ok := recvT.(*types.Named); ok && named.Obj() != nil {
							if named.Obj().Name() == capsuleRecvType {
								if named.Obj().Pkg() == nil || named.Obj().Pkg().Path() == capsulePkgImport {
									matched = true
									return false
								}
							}
						}
					}
				}
			}
		}
		return true
	})
	return matched
}

func analyzeWiringComplexity(body *ast.BlockStmt) (bool, int) {
	hasLoop := false
	cc := 1
	ast.Inspect(body, func(n ast.Node) bool {
		switch node := n.(type) {
		case *ast.IfStmt:
			cc++
		case *ast.ForStmt, *ast.RangeStmt:
			hasLoop = true
			cc++
		case *ast.CaseClause:
			if len(node.List) > 0 {
				cc++
			}
		case *ast.CommClause:
			if node.Comm != nil {
				cc++
			}
		case *ast.BinaryExpr:
			if node.Op == token.LAND || node.Op == token.LOR {
				cc++
			}
		}
		return true
	})
	return hasLoop, cc
}

func runResolveProtected(raw []byte) (PathsResponse, error) {
	var req resolveProtectedRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		return PathsResponse{}, err
	}
	absCapsule := req.CapsuleFile
	if !filepath.IsAbs(absCapsule) && req.WorkspaceRoot != "" {
		absCapsule = filepath.Join(req.WorkspaceRoot, filepath.FromSlash(req.CapsuleFile))
	}
	pkgDir := filepath.Dir(absCapsule)
	modulePath := readModulePath(req.WorkspaceRoot)

	targetTypes := collectProtectedTypeNames(req.Spec)
	candidateDirs := []string{pkgDir}
	seenDirs := map[string]bool{filepath.Clean(pkgDir): true}
	protected := make(map[string]bool)

	fset := token.NewFileSet()
	entries, err := os.ReadDir(pkgDir)
	if err == nil {
		for _, entry := range entries {
			if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".go") {
				continue
			}
			fullPath := filepath.Join(pkgDir, entry.Name())
			if sameFilePath(fullPath, absCapsule) {
				if strings.HasSuffix(entry.Name(), "_test.go") {
					continue
				}
			} else if strings.HasSuffix(entry.Name(), "_test.go") {
				protected[toRelativeSlash(req.WorkspaceRoot, fullPath)] = true
				continue
			}
			f, parseErr := parser.ParseFile(fset, fullPath, nil, 0)
			if parseErr != nil {
				continue
			}
			for _, imp := range f.Imports {
				impPath := strings.Trim(imp.Path.Value, `"`)
				if subDir, ok := resolveModuleSubdir(req.WorkspaceRoot, modulePath, impPath); ok {
					cleanSub := filepath.Clean(subDir)
					if !seenDirs[cleanSub] {
						seenDirs[cleanSub] = true
						candidateDirs = append(candidateDirs, cleanSub)
					}
				}
			}
		}
	}

	if len(targetTypes) > 0 {
		for _, dir := range candidateDirs {
			dirEntries, dirErr := os.ReadDir(dir)
			if dirErr != nil {
				continue
			}
			for _, entry := range dirEntries {
				if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".go") || strings.HasSuffix(entry.Name(), "_test.go") {
					continue
				}
				fullPath := filepath.Join(dir, entry.Name())
				if sameFilePath(fullPath, absCapsule) {
					continue
				}
				f, parseErr := parser.ParseFile(fset, fullPath, nil, 0)
				if parseErr != nil {
					continue
				}
				if declaresAnyTargetType(f, targetTypes) {
					protected[toRelativeSlash(req.WorkspaceRoot, fullPath)] = true
				}
			}
		}
	}

	result := make([]string, 0, len(protected))
	for p := range protected {
		result = append(result, p)
	}
	sort.Strings(result)
	return PathsResponse{Paths: result}, nil
}

func collectProtectedTypeNames(spec *PassportSpec) map[string]bool {
	names := make(map[string]bool)
	if spec == nil {
		return names
	}
	addTokens := func(raw string) {
		if strings.TrimSpace(raw) == "" {
			return
		}
		replacer := strings.NewReplacer(
			"[", " ", "]", " ", "*", " ", ",", " ",
			"<", " ", ">", " ", "|", " ", "&", " ",
			"(", " ", ")", " ",
		)
		for _, tok := range strings.Fields(replacer.Replace(raw)) {
			if idx := strings.LastIndex(tok, "."); idx >= 0 {
				tok = tok[idx+1:]
			}
			if tok != "" && !goBuiltinTypes[tok] {
				names[tok] = true
			}
		}
	}
	if spec.Signature != nil {
		addTokens(spec.Signature.Input)
		addTokens(spec.Signature.Output)
		addTokens(spec.Signature.Errors)
		addTokens(spec.Signature.ResultWrapper)
	}
	for _, eff := range spec.Effects {
		addTokens(eff.Port)
	}
	return names
}

func declaresAnyTargetType(file *ast.File, targetTypes map[string]bool) bool {
	for _, decl := range file.Decls {
		gd, ok := decl.(*ast.GenDecl)
		if !ok || gd.Tok != token.TYPE {
			continue
		}
		for _, s := range gd.Specs {
			ts, ok := s.(*ast.TypeSpec)
			if ok && targetTypes[ts.Name.Name] {
				return true
			}
		}
	}
	return false
}
