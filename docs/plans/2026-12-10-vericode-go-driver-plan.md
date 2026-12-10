# Vericode Go Language Driver (`v0.2.0`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended), teamlead SDD (`sdd.md`), or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add first-class Go (`1.20–1.26+`) verification and semantic graph support (`vericode-driver-go`) to Vericode while removing remaining Java-specific assumptions from `vericode-spi`, `vericode-core`, and `bin/vericode-hook`, and ship `v0.2.0`.

**Architecture:** Generalize `LanguageDriver` SPI (`harnessRelativePath`, `defaultConfig`, `workspacePriority`), extend `bin/vericode-hook` for `go.mod` and `.go` files, and implement `vericode-driver-go` backed by an embedded zero-dependency Go stdlib helper (`vericode-go-helper` using `go/parser`, `go/ast`, `go/types`, `go/printer`) plus `go test -overlay` virtual harness/PBT/switch-mutation execution.

**Tech Stack:** Java 21 LTS, Gradle 8.14 (Kotlin DSL + Shadow `8.3.5`), Go `1.20+` (`1.26.3` locally, pure `std` packages only), JUnit 5 + AssertJ, Python 3 (`unittest`).

**Spec:** `docs/specs/2026-12-10-vericode-go-driver-design.md`

## Global Constraints

- **Zero Target-Project Intrusion:** Never modify a target Go project's `go.mod` or `go.sum`, never run `go get`, and never write temporary `*_test.go` files directly inside target source packages (use `go test -overlay` exclusively).
- **Sandbox `GOCACHE` Fallback:** `GoToolchainEnv` MUST check whether `go env GOCACHE` is writable; when unwritable (inside agent sandboxes), automatically set `GOCACHE=<workspaceRoot>/.vericode/cache/go-build` (or `/tmp/vericode-gocache`) so `go build` / `go test` never fails with `package testing is not in std`.
- **Stdio Purity:** Neither `GoLanguageDriver` nor `vericode-go-helper` / `go test` subprocesses may leak output to `Vericode`'s `System.out`.
- **Backward Compatibility:** All existing 72+ Java unit/E2E tests and 20 Python hook tests must continue passing without regression.
- **Clean Commits & Code:** Conventional commits (`feat:`, `fix:`, `docs:`, `ci:`), no `Co-Authored-By` trailers, no useless code comments.

## Review Focus

1. **Sandbox `GOCACHE` Failure (`package testing is not in std`):** When `~/.cache/go-build` is unmounted/read-only in sandboxed runs, `go build` and `go test` fail immediately unless `GOCACHE` is redirected to a writable cache path — tested explicitly in Task 3 & Task 4.
2. **Existing Package `*_test.go` Interference in `-overlay`:** `go test -c -overlay ./<pkgDir>` compiles all existing `*_test.go` in `<pkgDir>`; `GoOverlayTestRunner` must mask every existing `*_test.go` in `<pkgDir>` via `overlay.json` -> empty `package <pkg>` stub file during `SPEC_COMPILE`, `STUB_FAILURE_GATE`, `CONTRACT_PBT`, and `MUTATION_GATE`, and unmask them in `WIRING_CHECK` — tested in Task 4.
3. **`testing.T.FailNow` Killing `vcForAll` Shrinking Prematurely:** Calling `t.Fatalf` directly inside a property trial terminates the goroutine via `runtime.Goexit()` and taints `t.Failed()`; `vcForAll` must pass an isolated `*VcCheck` trial context using internal `panic`/`recover` and touch outer `*testing.T` only once after shrinking — tested in Task 4.
4. **Invalid `string + string` or `const` Mutations Breaking Switch-Mutant Compilation:** Mutating `+` to `-` on strings or mutating expressions outside `FuncDecl.Body` causes `go test -c` compile errors; `vericode-go-helper gen-mutants` must mutate only inside `FuncDecl.Body` and use `go/types` to restrict `+` -> `-` strictly to numeric operands — tested in Task 3.
5. **Go Comment / String False Positives in `bin/vericode-hook` `blockIdleBranching`:** Unlike Java (`if (`), Go keywords have no parentheses (`if err != nil {`), so comments like `// return error if empty` or strings `"for example"` would falsely trigger `blockIdleBranching` unless comments and string literals are stripped before regex matching — tested in Task 2.

---

### Task 1: Multi-Language SPI, Core Generalization & `vericode-driver-go` Gradle Scaffold

**Files:**
- Modify: `settings.gradle.kts`
- Create: `vericode-driver-go/build.gradle.kts`
- Modify: `vericode-cli/build.gradle.kts`
- Modify: `vericode-spi/src/main/java/io/vericode/spi/LanguageDriver.java`
- Modify: `vericode-driver-java/src/main/java/io/vericode/java/JavaLanguageDriver.java`
- Modify: `vericode-core/src/main/java/io/vericode/core/workspace/ProjectWorkspaceManager.java`
- Modify: `vericode-core/src/main/java/io/vericode/core/graph/SqliteGraphStore.java`
- Modify: `vericode-core/src/main/java/io/vericode/core/VericodeEngine.java`
- Test: `vericode-core/src/test/java/io/vericode/core/MultiLanguageCoreTest.java`

**Interfaces:**
- Produces on `io.vericode.spi.LanguageDriver`:
  ```java
  default String harnessRelativePath(String capsuleId) {
      return ".vericode/harnesses/" + capsuleId + "Check.java";
  }

  default VericodeConfig defaultConfig(ProjectMode mode) {
      VericodeConfig d = VericodeConfig.defaults();
      return new VericodeConfig(mode, d.sourceRoots(), d.testSourceRoot(),
              d.maxVerifyAttempts(), d.idleEditMaxLines(), d.blockIdleBranching(),
              d.allowBoundaryNullable(), d.mutationThreshold(), d.exportJUnitTests());
  }

  default int workspacePriority(Path workspaceRoot) {
      return supportsWorkspace(workspaceRoot) ? 50 : 0;
  }
  ```
- Produces on `ProjectWorkspaceManager`:
  - `public VericodeConfig initWorkspace(Path workspaceRoot, ProjectMode mode, LanguageDriver driver)`
  - `public VericodeConfig initIfMissing(Path workspaceRoot, LanguageDriver driver)`
  - `public Path harnessFile(Path workspaceRoot, LanguageDriver driver, String capsuleId)`

- [ ] **Step 1: Add `vericode-driver-go` module to `settings.gradle.kts`, create `vericode-driver-go/build.gradle.kts` (`api(project(":vericode-spi"))`), and add `runtimeOnly(project(":vericode-driver-go"))` + `testImplementation(project(":vericode-driver-go"))` to `vericode-cli/build.gradle.kts`**
- [ ] **Step 2: Write failing `MultiLanguageCoreTest` testing: (a) driver with `harnessRelativePath` returning `.vericode/harnesses/<Id>_check_test.go` and `defaultConfig` returning `sourceRoots=["."]`; (b) `workspacePriority` choosing explicit `go.mod` driver (`100`) over fallback flat-Java driver (`10`); (c) `SqliteGraphStore` linking a Passport with `targetClass: "internal/billing/refund.go"` and `entryMethod: "ExecuteRefund"` to its `METHOD`/`CAPSULE` node**
- [ ] **Step 3: Implement `LanguageDriver` default methods, `JavaLanguageDriver.workspacePriority` (`100` for `PROJECT_MARKER_FILES`, `10` for `src/main/java` or flat `.java`, `0` otherwise), `ProjectWorkspaceManager` driver-aware config/harness resolution, `SqliteGraphStore` file+entryMethod passport linking, and `VericodeEngine` updates**
- [ ] **Step 4: Run `./gradlew :vericode-spi:test :vericode-core:test :vericode-driver-java:test`**
  Expected: PASS
- [ ] **Step 5: Commit `feat(core): generalize LanguageDriver SPI, harness paths, priority, and graph linking`**

---

### Task 2: Go Support in `bin/vericode-hook`, `AGENTS.md`, and Skills

**Files:**
- Modify: `bin/vericode-hook`
- Modify: `AGENTS.md`
- Modify: `skills/vericode-task/SKILL.md`
- Modify: `skills/vericode-untangle/SKILL.md`
- Test: `tests/hooks/test_vericode_hook.py`

**Interfaces:**
- Consumes: `.vericode/{config,state,locks}.json` schema, Go harness naming `.vericode/harnesses/<CapsuleId>_check_test.go`.

- [ ] **Step 1: Write failing Python unit tests in `tests/hooks/test_vericode_hook.py` covering: (1) `go.mod` project boundary isolation under a `go.work` umbrella folder with an orphan `.vericode/`; (2) writing `<mod>/.vericode/harnesses/Pay_check_test.go` or `specs/Pay.yaml` auto-transitioning to `SPEC_DRAFT`; (3) `IDLE` line budget & `idleEditMaxLines=0` enforced on `.go` files while exempting `*_test.go`; (4) Go `blockIdleBranching` blocking `if err != nil {` / `for _, x := range xs` / `select {` while allowing `// check if valid for user` comments and `"select * from orders"` string literals**
- [ ] **Step 2: Run `python3 -m unittest discover -s tests/hooks -v` to confirm failure**
- [ ] **Step 3: Update `bin/vericode-hook` (`"go.mod"` in `_BUILD_MARKERS`, `_check_test.go` in `_extract_draft_capsule_id`, `.go` / `*_test.go` in `IDLE` & shell checks, Go comment/string stripper + `\b(?:if|switch|for|select)\b` branching check) and document Go workflow in `AGENTS.md` and `skills/vericode-{task,untangle}/SKILL.md`**
- [ ] **Step 4: Run `python3 -m unittest discover -s tests/hooks -v`**
  Expected: PASS (`<25ms` per hook invocation)
- [ ] **Step 5: Commit `feat(plugin): add Go module boundaries, harness detection, and IDLE branching rules to hook and skills`**

---

### Task 3: Embedded Go AST Helper (`vericode-go-helper`) & `GoHelperLauncher`

**Files:**
- Create: `vericode-driver-go/src/main/resources/go-helper/main.go`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoToolchainEnv.java`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoHelperLauncher.java`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoHelperModels.java`
- Test: `vericode-driver-go/src/test/java/io/vericode/go/GoHelperLauncherTest.java`

**Interfaces:**
- Consumes: Go `1.20+` stdlib (`go/token`, `go/parser`, `go/ast`, `go/types`, `go/printer`, `encoding/json`), `io.vericode.spi.model.*`.
- Produces:
  - `io.vericode.go.GoToolchainEnv`:
    - `public Optional<Path> findGoBinary()`
    - `public Map<String, String> buildGoEnv(Path workspaceRoot)` (ensures writable `GOCACHE` and `GOPATH` fallback under `<workspaceRoot>/.vericode/cache/` or `/tmp/vericode-gocache` when default cache is unwritable)
  - `io.vericode.go.GoHelperLauncher`:
    - `public Path ensureCompiledHelper(Path workspaceRoot)`
    - `public GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths)`
    - `public List<ViolationItem> checkCapsulePurity(Path workspaceRoot, Path capsuleFile, PassportSpec spec, VericodeConfig config)`
    - `public List<ViolationItem> checkHarnessCoverage(Path checkFile, PassportSpec spec)`
    - `public List<ViolationItem> checkWiringThinness(Path workspaceRoot, List<Path> goFiles, PassportSpec spec)`
    - `public StubVariants generateStubs(Path capsuleFile, String entryMethod)` (`record StubVariants(String packageName, String panicStubSource, String zeroReturnStubSource)`)
    - `public MutantPlan generateSwitchMutants(Path workspaceRoot, Path capsuleFile, String entryMethod)` (`record MutantSite(String id, int line, String mutator, String description, boolean isErrorReturn)`, `record MutantPlan(String packageName, String instrumentedSource, List<MutantSite> mutants)`)

- [ ] **Step 1: Write failing `GoHelperLauncherTest` testing: (a) `GoToolchainEnv` writable `GOCACHE` fallback when `GOCACHE` points to a read-only path; (b) `indexFiles` extracting Go structs (`RECORD_DTO`), interfaces (`EFFECT_PORT`), functions/methods (`METHOD`), HTTP handlers (`ENDPOINT`), and `CALLS`/`ACCEPTS_TYPE`/`RETURNS_TYPE` edges; (c) `checkCapsulePurity` catching every rule `VC-PURE-01..05` & `VC-ANTI-01` (including cross-package `internal/ports` interface calls, `_ = port.Save(...)`, `time.Now()`, `go fn()`, mutable package `var`) while passing idiomatic `return out, nil`, `return nil, ErrX`, `_, ok := m[k]`, `var ErrX = errors.New(...)`, and value-receiver `Deps`; (d) `checkHarnessCoverage` enforcing `//vericode:rule R1` / `vcForAll` and rejecting `t.Skip()`; (e) `checkWiringThinness` flagging loops and `CC > 4`; (f) `generateStubs` preserving structs/sentinel errors in `capsuleFile`; (g) `generateSwitchMutants` mutating numeric/relational/logical/if-cond/error-returns while skipping `string + string` and `const` declarations**
- [ ] **Step 2: Run `:vericode-driver-go:test` to confirm failure**
- [ ] **Step 3: Implement `go-helper/main.go` (pure Go `std`, parsing same-module internal imports from `<workspaceRoot>/go.mod` on disk + `go/types` local type check with permissive dummy external importer), `GoToolchainEnv`, `GoHelperModels`, and `GoHelperLauncher`**
- [ ] **Step 4: Run `./gradlew :vericode-driver-go:test`**
  Expected: PASS
- [ ] **Step 5: Commit `feat(driver-go): add pure-std Go AST helper, purity guard, stubber, and switch-mutant generator`**

---

### Task 4: `go test -overlay` Runner, `VcCheck` Auto-Shrinking PBT Runtime, Switch-Mutation Runner & `GoLanguageDriver`

**Files:**
- Create: `vericode-driver-go/src/main/resources/go-helper/runtime_test.go.tmpl`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoOverlayTestRunner.java`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoMutationRunner.java`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoExampleExporter.java`
- Create: `vericode-driver-go/src/main/java/io/vericode/go/GoLanguageDriver.java`
- Create: `vericode-driver-go/src/main/resources/META-INF/services/io.vericode.spi.LanguageDriver`
- Test: `vericode-driver-go/src/test/java/io/vericode/go/GoLanguageDriverTest.java`

**Interfaces:**
- Consumes: `vericode-spi` (Task 1) and `GoToolchainEnv`, `GoHelperLauncher`, `GoHelperModels` (Task 3).
- Produces: `io.vericode.go.GoLanguageDriver` registered in `META-INF/services/io.vericode.spi.LanguageDriver` (`languageId() = "go"`, `workspacePriority() = 100` when `go.mod` exists and `dir != user.home`, `harnessRelativePath(id) = ".vericode/harnesses/" + id + "_check_test.go"`).

- [ ] **Step 1: Write failing `GoLanguageDriverTest` exercising a multi-package Go module (`go.mod`, `internal/ports/order_port.go`, `internal/billing/refund_capsule.go`, plus an existing `internal/billing/legacy_test.go` with `TestMain` to verify masking!) across: (1) vacuous harness rejected by `STUB_FAILURE_GATE`; (2) valid `RefundOrder_check_test.go` using `vcForAll(t, "R1", func(c *VcCheck, in ...))` passing `validateAndCompileSpec` and populating `resolvedProtectedPaths` (`internal/ports/order_port.go`, `internal/billing/legacy_test.go`); (3) buggy Go capsule failing `CONTRACT_PBT` with shrunk `minimalCounterexample` and `ruleId = "R1"`; (4) capsule with untested branch or surviving error-return failing `MUTATION_GATE` with exact line number; (5) clean Go capsule passing all gates + `runWiringCheck` running `legacy_test.go` via `go test -short` and exporting `refund_order_examples_test.go` when `exportJUnitTests=true`; (6) verifying zero untracked files left in `internal/billing/` during shadow runs**
- [ ] **Step 2: Run `:vericode-driver-go:test --tests io.vericode.go.GoLanguageDriverTest` to confirm failure**
- [ ] **Step 3: Implement `runtime_test.go.tmpl` (`VcCheck` with `panic`/`recover` trial isolation, `reflect`-based struct/slice/number generator + deterministic shrinker + `VERICODE_FAIL_JSON` output), `GoOverlayTestRunner` (masking existing `*_test.go` with `package <pkg>`, compiling `go test -c -overlay`), `GoMutationRunner` (single `go test -c -overlay` compile + `VERICODE_MUTANT_ID` runs + `isErrorReturn` 0-survivor check + `mutantsTotal == 0` failure), `GoExampleExporter`, and `GoLanguageDriver`**
- [ ] **Step 4: Run `./gradlew :vericode-driver-go:test`**
  Expected: PASS
- [ ] **Step 5: Commit `feat(driver-go): implement go test -overlay runner, auto-shrinking VcCheck PBT runtime, and GoLanguageDriver`**

---

### Task 5: Real Fat-JAR `GoEndToEndWorkflowIT`, `v0.2.0` Version Sync, CI Go Setup & Docs

**Files:**
- Create: `vericode-cli/src/test/java/io/vericode/e2e/GoEndToEndWorkflowIT.java`
- Modify: `build.gradle.kts`
- Modify: `plugin.json`
- Modify: `.claude-plugin/plugin.json`
- Modify: `package.json`
- Modify: `vericode-cli/src/main/java/io/vericode/cli/VericodeCli.java`
- Modify: `vericode-cli/src/main/java/io/vericode/cli/mcp/McpStdioServer.java`
- Modify: `.github/workflows/ci.yml`
- Modify: `.github/workflows/release.yml`
- Modify: `README.md`
- Modify: `CONTRIBUTING.md`

**Interfaces:**
- Consumes: All modules from Tasks 1–4 (`vericode-all.jar`, `bin/vericode`, `bin/vericode-hook`).

- [ ] **Step 1: Write `GoEndToEndWorkflowIT` spawning real `<repoRoot>/bin/vericode mcp` (`vericode-all.jar`) over stdio pipes against a `go.work` umbrella containing a Go module `billing-svc/go.mod`, driving the complete JSON-RPC lifecycle (`vericode_status` discovering `billing-svc` -> `vericode_slice` -> `vericode_diff_matrix` -> `bin/vericode-hook` auto-entering `SPEC_DRAFT` & blocking `.go` branching in `IDLE` -> vacuous harness rejected -> `vericode_lock_spec` -> tamper auto-restore -> `AST_PURITY` catching `time.Now()` -> `CONTRACT_PBT` shrunk counterexample -> clean Go capsule passing `MUTATION_GATE` -> thin Go HTTP handler passing `vericode_wire_check` -> `CERTIFIED` Evidence Card, asserting 100% valid JSON-RPC on `stdout`)**
- [ ] **Step 2: Synchronize version string to `"0.2.0"` across `build.gradle.kts`, `plugin.json`, `.claude-plugin/plugin.json`, `package.json`, `VericodeCli.java`, and `McpStdioServer.java` (updating any test asserting `"0.1.0"` if present)**
- [ ] **Step 3: Add `actions/setup-go@v5` (`go-version: '1.23'`) to `.github/workflows/ci.yml` and `.github/workflows/release.yml`, and document Go support, Go Passport YAML, `vcForAll`, and `VC-PURE` Go rules in `README.md` and `CONTRIBUTING.md`**
- [ ] **Step 4: Run full Gradle test suite + `shadowJar` + Python hook suite**
  Run: `./gradlew --no-daemon test shadowJar && python3 -m unittest discover -s tests/hooks -v`
  Expected: 100% PASS across Java + Go + E2E + Python suites
- [ ] **Step 5: Commit `feat(release): add Go E2E suite, CI Go toolchain, docs, and bump to v0.2.0`**
