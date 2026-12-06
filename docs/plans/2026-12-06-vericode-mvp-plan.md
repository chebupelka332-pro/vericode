# Vericode MVP v0.1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use teamlead SDD (`sdd.md`) to implement this plan in parallel waves with per-task worktrees. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build and ship `Vericode MVP v0.1` — a zero-dependency-intrusion verification engine, SQLite semantic graph, two-layer Passport lock, shadow Java (`Spoon` + `jqwik` + `PITest`) verifier, and multi-host CLI plugin (`Claude Code`, `Codex`, `OpenCode`, `Antigravity`), complete with CI/Release automation on GitHub.

**Architecture:** Hourglass architecture with 4 Gradle modules (`vericode-spi`, `vericode-core`, `vericode-driver-java`, `vericode-cli`) plus root-level multi-host `plugin-bundle` scripts/manifests. `vericode mcp` runs as a persistent warm JVM process over stdio JSON-RPC (keeping `stdout` strictly reserved for JSON-RPC frames), while `bin/vericode-hook` runs as a `<10ms` zero-dependency Python 3 script reading `.vericode/{config,state,locks}.json` directly.

**Tech Stack:** Java 21 LTS, Gradle 8.12+ (Kotlin DSL + Shadow plugin `8.3.5`), Jackson `2.18.2` (JSON + YAML), SQLite JDBC `3.47.1.0`, Spoon `11.1.0`, jqwik `1.9.2`, JUnit Jupiter & Platform Launcher `5.11.4` / `1.11.4`, PITest `1.17.3` (`pitest-command-line` + `pitest-junit5-plugin:1.2.1`), Picocli `4.7.6`, Python 3 (`unittest` for hooks).

**Spec:** `docs/specs/2026-12-06-vericode-mvp-design.md`

## Global Constraints

- **JDK Target:** Compile and test with Java 21 LTS (`/usr/lib/jvm/java-21-temurin-jdk`). Target projects supported: Java 17–25.
- **Zero Target-Project Build Intrusion:** Never modify a target project's `pom.xml` or `build.gradle*`.
- **Sandbox & Offline Builds:** Once dependencies are cached in `/tmp/vericode-gradle-cache`, run Gradle builds with `JAVA_HOME=/usr/lib/jvm/java-21-temurin-jdk GRADLE_USER_HOME=/tmp/vericode-gradle-cache ./gradlew --offline --no-daemon`. Full suites MUST run through `test-lock`.
- **Stdio Purity:** `vericode mcp` MUST never print logs or stack traces to `System.out`; redirect `System.out` before starting MCP only via a dedicated `PrintStream` held by `McpStdioServer` and route `System.setOut(System.err)` for third-party libraries (`Spoon`, `PITest`, `jqwik`).
- **XDG Vault Override:** `SnapshotVault` defaults to `~/.local/share/vericode/vault/<project-hash>/` (or `$XDG_DATA_HOME/vericode/vault/...`), overridable via constructor/env `VERICODE_VAULT_DIR` so sandboxed tests use `@TempDir` without touching `$HOME`.
- **Clean Commits:** Conventional commit messages (`feat:`, `fix:`, `test:`, `docs:`, `ci:`), no `Co-Authored-By` trailers, no useless code comments.

## Review Focus

1. **Stdio Corruption in MCP Mode:** `Spoon`, `jqwik`, or `PITest` printing progress banners to `System.out` during `vericode_verify` will corrupt the MCP JSON-RPC stream in Claude Code / Codex / OpenCode / Antigravity. `McpStdioServer` must capture the real `FileDescriptor.out` stream first and redirect `System.setOut(System.err)` — tested explicitly in Task 6 & Task 7.
2. **Path Traversal / Symlink Bypass in `bin/vericode-hook` & `SnapshotVault`:** Relative paths like `./src/../.vericode/specs/X.yaml` or shell commands touching locked files must resolve via `os.path.realpath` / `Path.toRealPath` (or normalized absolute paths) before whitelist/blacklist comparison — tested in Task 2 & Task 4.
3. **Vacuous `@ChecksRule` Harness Passing Stub Gate:** A `*Check.java` method annotated `@ChecksRule("R1")` that catches exceptions or has no real assertion could pass on an empty stub; `StubFailureValidator` must verify that running `Check.java` against a generated throwing/default stub produces at least one failed test — tested in Task 5.
4. **Deadlock in `on-stop` Hook on Repeated Continuation:** If an agent is already in `continuationActive: true` (or `stop_hook_active: true` in Claude Code) or state transitions to `AWAITING_HUMAN`, `bin/vericode-hook` must allow stopping rather than trapping the CLI in an infinite turn loop — tested in Task 4.
5. **PITest Subprocess Classpath & Target Scoping:** Running `PITest` over an entire project takes minutes; `PitestMutationRunner` must restrict `targetClasses` strictly to `spec.targetClass()` and pass the shadow classes directory + `vericode` runtime jars (`jqwik`, `junit-platform`, `pitest-junit5-plugin`) so mutation runs finish in `<10s` — tested in Task 5.

---

### Task 1: Multi-Module Gradle Skeleton & `vericode-spi` Models

**Files:**
- Create: `settings.gradle.kts`
- Create: `build.gradle.kts`
- Create: `gradle.properties`
- Create: `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar`, `gradle/wrapper/gradle-wrapper.properties`
- Create: `vericode-spi/build.gradle.kts`
- Create: `vericode-core/build.gradle.kts`
- Create: `vericode-driver-java/build.gradle.kts`
- Create: `vericode-cli/build.gradle.kts`
- Create: `vericode-spi/src/main/java/io/vericode/spi/ChecksRule.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/LanguageDriver.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/model/PassportSpec.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/model/PassportYamlIO.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/model/GraphModels.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/model/ProjectState.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/model/VerificationModels.java`
- Create: `vericode-spi/src/main/java/io/vericode/spi/model/MatrixModels.java`
- Test: `vericode-spi/src/test/java/io/vericode/spi/PassportYamlIOTest.java`

**Interfaces:**
- Consumes: JDK 21 standard library, Jackson (`jackson-databind:2.18.2`, `jackson-dataformat-yaml:2.18.2`, `jackson-datatype-jsr310:2.18.2`).
- Produces (exact types relied upon by Tasks 2, 3, 5, 6, 7):
  - `io.vericode.spi.ChecksRule`: `@Retention(RUNTIME) @Target(METHOD) public @interface ChecksRule { String value(); }`
  - `io.vericode.spi.model.PassportSpec`:
    ```java
    public record PassportSpec(
        String capsule,
        String targetClass,
        String entryMethod,
        String intent,
        SignatureSpec signature,
        List<EffectAllowance> effects,
        List<RuleDef> rules,
        List<ExampleDef> examples
    ) {
        public record SignatureSpec(String input, String output, String errors, String resultWrapper) {}
        public record EffectAllowance(String port, List<String> methods) {}
        public record RuleDef(String id, String text) {}
        public record ExampleDef(String id, String description, Map<String, Object> given, Map<String, Object> expect) {}
    }
    ```
  - `io.vericode.spi.model.PassportYamlIO`: `public static PassportSpec read(Path yamlFile)`, `public static PassportSpec fromYaml(String yaml)`, `public static String toYaml(PassportSpec spec)`, `public static ObjectMapper jsonMapper()`.
  - `io.vericode.spi.model.GraphModels`:
    - `enum NodeKind { CAPSULE, EFFECT_PORT, RECORD_DTO, ENDPOINT, SERVICE, REPOSITORY, ENTITY, CLASS, METHOD }`
    - `enum EdgeKind { CALLS, USES_PORT, ACCEPTS_TYPE, RETURNS_TYPE, IMPLEMENTS, EXPOSES_HTTP, TOUCHES_TABLE }`
    - `record GraphNode(String id, NodeKind kind, String name, String filePath, int startLine, int endLine, String signature, Map<String, String> metadata)`
    - `record GraphEdge(String fromId, String toId, EdgeKind kind)`
    - `record IndexedFileDelta(String relativePath, String sha256, List<GraphNode> nodes, List<GraphEdge> edges)`
    - `record GraphDelta(List<IndexedFileDelta> upsertedFiles, List<String> deletedRelativePaths)`
    - `record PassportNodeSummary(String capsuleId, String nodeId, String specPath, String intent, int rulesCount, String lockSha256)`
    - `record SliceResult(String query, int totalGraphNodes, List<GraphNode> nodes, List<GraphEdge> edges, List<PassportNodeSummary> passports, String formattedContext)`
  - `io.vericode.spi.model.ProjectState`:
    - `enum ProjectMode { SOLO, TEAM }`
    - `enum TaskPhase { IDLE, SPEC_DRAFT, LOCKED_IMPL, WIRING, AWAITING_HUMAN, CERTIFIED }`
    - `record VericodeConfig(ProjectMode mode, List<String> sourceRoots, String testSourceRoot, int maxVerifyAttempts, int idleEditMaxLines, boolean blockIdleBranching, boolean allowBoundaryNullable, double mutationThreshold, boolean exportJUnitTests)` (with `static VericodeConfig defaults()`: `SOLO`, `["src/main/java"]`, `"src/test/java"`, `3`, `20`, `true`, `true`, `0.85`, `false`)
    - `record TaskState(String activeCapsuleId, TaskPhase phase, TaskPhase previousPhase, int attempt, int maxAttempts, int idleEditedLines, boolean continuationActive, String targetClassFile, List<String> lockedPaths, String awaitingReason)` (with `static TaskState idle()`)
    - `record LockedCapsuleEntry(String capsuleId, String targetClass, String targetClassFile, String specPath, String harnessPath, Map<String, String> fileSha256, long certifiedAtEpochMs)`
    - `record LocksRegistry(Map<String, LockedCapsuleEntry> capsules)`
    - *(Exact Jackson JSON field names in `.vericode/{config,state,locks}.json` match the camelCase record component names above verbatim; enum values serialize as exact uppercase names e.g. `"LOCKED_IMPL"`, `"SOLO"`.)*
  - `io.vericode.spi.model.VerificationModels`:
    - `enum VerifyStatus { PASSED, FAILED }`
    - `enum VerifyGate { TAMPER_CHECK, SPEC_COMPILE, STUB_FAILURE_GATE, AST_PURITY, SHADOW_COMPILE, CONTRACT_PBT, MUTATION_GATE, WIRING_CHECK }`
    - `record ViolationItem(String ruleId, String ruleText, String file, int line, Map<String, Object> minimalCounterexample, String hint)`
    - `record VerificationConfig(List<String> sourceRoots, String testSourceRoot, int pbtTries, double mutationThreshold, boolean runMutations, boolean exportJUnitTests)`
    - `record SpecValidationResult(VerifyStatus status, VerifyGate failedGate, String targetClassRelativePath, List<String> resolvedProtectedPaths, List<ViolationItem> violations)`
    - `record VerificationReport(VerifyStatus status, int attempt, int maxAttempts, VerifyGate failedGate, int examplesPassed, int propertiesPassed, int pbtTriesRun, int mutantsTotal, int mutantsKilled, List<ViolationItem> violations, List<String> restoredTamperedFiles)`
    - `record WiringReport(VerifyStatus status, VerifyGate failedGate, int hostTestsRun, List<String> exportedTestFiles, List<ViolationItem> violations, String evidenceCardMarkdown)`
  - `io.vericode.spi.model.MatrixModels`:
    - `record ScenarioVector(String id, String description, Map<String, Object> input)`
    - `record FormalizerAnswer(String scenarioId, Map<String, Object> expectedOutput, List<String> expectedEffects, String rationale)`
    - `record MatrixConflict(String clusterId, List<String> scenarioIds, Map<String, Object> sampleInput, FormalizerAnswer optionA, FormalizerAnswer optionB)`
    - `record MatrixDiffResult(int totalScenarios, List<String> agreedScenarioIds, List<MatrixConflict> conflicts)`
  - `io.vericode.spi.LanguageDriver`:
    ```java
    public interface LanguageDriver {
        String languageId();
        boolean supportsWorkspace(Path workspaceRoot);
        List<Path> discoverSourceFiles(Path workspaceRoot, VericodeConfig config);
        GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths);
        SpecValidationResult validateAndCompileSpec(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile);
        VerificationReport runVerification(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile, VerificationConfig verifyConfig);
        WiringReport runWiringCheck(Path workspaceRoot, VericodeConfig config, PassportSpec spec, VerificationConfig verifyConfig);
    }
    ```

- [ ] **Step 1: Scaffold Gradle wrapper and all 4 module `build.gradle.kts` files with pinned dependencies**
  Copy pre-seeded Gradle wrapper files from `/tmp/vericode-cache-warmup/{gradlew,gradlew.bat,gradle}` into repo root. Configure root `build.gradle.kts` (`sourceCompatibility = JavaVersion.VERSION_21`, `options.compilerArgs.add("-parameters")`, JUnit Platform, UTF-8, `-Xmx1g` for test workers, `testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")`, `testImplementation("org.assertj:assertj-core:3.27.2")`, `testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")`) and module dependencies:
  - `vericode-spi`: `api("com.fasterxml.jackson.core:jackson-databind:2.18.2")`, `api("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.18.2")`, `api("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.18.2")`.
  - `vericode-core`: `api(project(":vericode-spi"))`, `implementation("org.xerial:sqlite-jdbc:3.47.1.0")`, `runtimeOnly("org.slf4j:slf4j-nop:2.0.16")`.
  - `vericode-driver-java`: `api(project(":vericode-spi"))`, `implementation("fr.inria.gforge.spoon:spoon-core:11.1.0")`, `implementation("net.jqwik:jqwik:1.9.2")`, `implementation("org.junit.jupiter:junit-jupiter:5.11.4")`, `implementation("org.junit.platform:junit-platform-launcher:1.11.4")`, `implementation("org.pitest:pitest-entry:1.17.3")`, `implementation("org.pitest:pitest-command-line:1.17.3")`, `runtimeOnly("org.pitest:pitest-junit5-plugin:1.2.1")`.
  - `vericode-cli`: `implementation(project(":vericode-core"))`, `runtimeOnly(project(":vericode-driver-java"))`, `testImplementation(project(":vericode-driver-java"))`, `implementation("info.picocli:picocli:4.7.6")`, plus `com.gradleup.shadow` (`8.3.5`) producing `vericode-all.jar` (`archiveFileName.set("vericode-all.jar")`, `duplicatesStrategy = DuplicatesStrategy.INCLUDE`, `mergeServiceFiles()`, `exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class", "META-INF/versions/*/module-info.class")`, NO `minimize()`, and `tasks.test { dependsOn(tasks.shadowJar) }`). Configure `PassportYamlIO.jsonMapper()` with `DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES = false`.
- [ ] **Step 2: Write failing `PassportYamlIOTest` testing spec YAML round-trip, validation of missing `capsule`/`targetClass`/`rules`, and JSON serialization of `VerificationReport` and `TaskState`**
- [ ] **Step 3: Implement all `vericode-spi` records, `PassportYamlIO`, `@ChecksRule`, and `LanguageDriver`**
- [ ] **Step 4: Run `./gradlew :vericode-spi:test` and warm all module configurations**
- [ ] **Step 5: Commit `feat(spi): initialize multi-module Gradle build and SPI models`**

---

### Task 2: `vericode-core` Engine (SQLite Graph, Zero-Trust Vault, Matrix Differ, Evidence Card & Lifecycle)

**Files:**
- Create: `vericode-core/src/main/java/io/vericode/core/VericodeEngine.java`
- Create: `vericode-core/src/main/java/io/vericode/core/workspace/ProjectWorkspaceManager.java`
- Create: `vericode-core/src/main/java/io/vericode/core/graph/SqliteGraphStore.java`
- Create: `vericode-core/src/main/java/io/vericode/core/vault/SnapshotVault.java`
- Create: `vericode-core/src/main/java/io/vericode/core/matrix/MatrixDiffer.java`
- Create: `vericode-core/src/main/java/io/vericode/core/evidence/EvidenceCardRenderer.java`
- Test: `vericode-core/src/test/java/io/vericode/core/graph/SqliteGraphStoreTest.java`
- Test: `vericode-core/src/test/java/io/vericode/core/vault/SnapshotVaultTest.java`
- Test: `vericode-core/src/test/java/io/vericode/core/matrix/MatrixDifferTest.java`
- Test: `vericode-core/src/test/java/io/vericode/core/VericodeEngineLifecycleTest.java`

**Interfaces:**
- Consumes: `io.vericode.spi.*` and `io.vericode.spi.model.*` from Task 1.
- Produces:
  - `io.vericode.core.VericodeEngine`:
    ```java
    public final class VericodeEngine {
        public VericodeEngine(Path vaultBaseDir, List<LanguageDriver> drivers);
        public VericodeConfig initWorkspace(Path workspaceRoot, ProjectMode mode);
        public EngineStatus status(Path workspaceRoot);
        public SliceResult slice(Path workspaceRoot, String query, int depth, int maxTokens);
        public MatrixDiffResult diffMatrix(List<ScenarioVector> scenarios, List<FormalizerAnswer> answersA, List<FormalizerAnswer> answersB);
        public SpecValidationResult lockSpec(Path workspaceRoot, String capsuleId);
        public VerificationReport verify(Path workspaceRoot, String capsuleId);
        public Map<String, VerificationReport> verifyAll(Path workspaceRoot);
        public WiringReport wireCheck(Path workspaceRoot, String capsuleId);
        public TaskState requestUnlock(Path workspaceRoot, String capsuleId, String reason);
        public TaskState unlock(Path workspaceRoot, String capsuleId);
        public record EngineStatus(ProjectMode mode, TaskState state, int indexedFiles, int totalNodes, int certifiedCapsules, String driverId) {}
    }
    ```

- [ ] **Step 1: Write failing tests for `SqliteGraphStore`, `SnapshotVault` (including path normalization & tamper auto-restore), `MatrixDiffer` (clustering <=5 conflicts), and `VericodeEngineLifecycleTest` (using a fake `LanguageDriver`: `IDLE -> lockSpec -> LOCKED_IMPL -> 3 failures -> AWAITING_HUMAN -> unlock -> verify pass -> WIRING -> wireCheck -> CERTIFIED` + `locks.json` persistence)**
- [ ] **Step 2: Run `:vericode-core:test` to verify compilation/test failure**
- [ ] **Step 3: Implement `ProjectWorkspaceManager` (`.git/info/exclude` in `SOLO` mode, `.vericode/.gitignore` in `TEAM` mode), `SqliteGraphStore` (`WITH RECURSIVE` slice + token budget formatter), `SnapshotVault` (SHA-256 + byte backup + atomic restore), `MatrixDiffer`, `EvidenceCardRenderer`, and `VericodeEngine` (automatically discovering and snapshotting existing `*Test.java` / `*Tests.java` files in the capsule's package during `lockSpec`)**
- [ ] **Step 4: Run `:vericode-core:test` via offline Gradle and verify 100% pass**
- [ ] **Step 5: Commit `feat(core): implement SQLite semantic graph, Zero-Trust vault, matrix differ, and engine lifecycle`**

---

### Task 3: `vericode-driver-java` Part A — Build Classpath Resolver, `Spoon` Graph Indexer & `PureCore` AST Guard

**Files:**
- Create: `vericode-driver-java/src/main/java/io/vericode/java/classpath/BuildClasspathResolver.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/ast/SpoonGraphIndexer.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/ast/SpoonPurityGuard.java`
- Test: `vericode-driver-java/src/test/java/io/vericode/java/classpath/BuildClasspathResolverTest.java`
- Test: `vericode-driver-java/src/test/java/io/vericode/java/ast/SpoonGraphIndexerTest.java`
- Test: `vericode-driver-java/src/test/java/io/vericode/java/ast/SpoonPurityGuardTest.java`

**Interfaces:**
- Consumes: `io.vericode.spi.model.*` from Task 1, `Spoon` (`11.1.0`).
- Produces (consumed by Task 5 `JavaLanguageDriver`):
  - `io.vericode.java.classpath.BuildClasspathResolver`:
    - `public List<Path> resolveProjectClasspath(Path workspaceRoot)` (hashes `pom.xml` / `build.gradle*` / `gradle/libs.versions.toml`, caches in `.vericode/cache/cp.txt`, supports Maven, Gradle via generated `.vericode/cache/extract-cp.init.gradle`, and offline directory scan fallback for `target/classes` / `build/classes/java/main`).
    - `public String targetClassToRelativeSourcePath(Path workspaceRoot, VericodeConfig config, String targetClassFqn)`
  - `io.vericode.java.ast.SpoonGraphIndexer`:
    - `public GraphDelta index(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths)`
  - `io.vericode.java.ast.SpoonPurityGuard`:
    - `public List<ViolationItem> checkCapsulePurity(Path workspaceRoot, Path capsuleJavaFile, PassportSpec spec)` (enforces `VC-PURE-01..05` and `VC-ANTI-01`)
    - `public List<ViolationItem> checkSpecHarnessCoverage(Path checkJavaFile, PassportSpec spec)` (verifies every `RuleDef` ID in `spec.rules()` is referenced by `@ChecksRule("<id>")` on at least one test/property method containing an assertion or verification call)
    - `public List<ViolationItem> checkAdapterWiringThinness(Path workspaceRoot, List<Path> sourceFiles, PassportSpec spec)` (checks callers outside `targetClass` that invoke `spec.targetClass() + "." + spec.entryMethod()` have cyclomatic complexity `<= 4` and no `for`/`while`/`do` loops)

- [ ] **Step 1: Write failing unit tests covering: (a) `SpoonGraphIndexerTest` indexing `@RestController`, `@Service`, `@Entity`, `record`, `sealed interface`, and call edges; (b) `SpoonPurityGuardTest` triggering every single rule `VC-PURE-01..05`, `VC-ANTI-01`, missing `@ChecksRule`, and bloated adapter wiring (`CC > 4`), plus passing a clean `record` + `sealed Result` + `@EffectPort` capsule; (c) `BuildClasspathResolverTest` caching & invalidating by build-file hash**
- [ ] **Step 2: Run `:vericode-driver-java:test` to verify failure**
- [ ] **Step 3: Implement `BuildClasspathResolver` (with pure filesystem scan fallback when `mvn`/external `gradle` are absent), `SpoonGraphIndexer` (`complianceLevel=21`, `noClasspath=true`), and `SpoonPurityGuard` (respecting `VericodeConfig.allowBoundaryNullable()` for `Optional.ofNullable` in `VC-PURE-02`)**
- [ ] **Step 4: Run `:vericode-driver-java:test` and confirm all AST & classpath tests pass**
- [ ] **Step 5: Commit `feat(driver-java): add Spoon AST graph indexer, PureCore guard, and classpath resolver`**

---

### Task 4: Multi-Host Plugin Bundle & `<10ms` Polyglot Hook (`Claude Code`, `Codex`, `OpenCode`, `Antigravity`)

**Files:**
- Create: `bin/vericode`
- Create: `bin/vericode-hook`
- Create: `plugin.json`
- Create: `mcp_config.json`
- Create: `hooks.json`
- Create: `.claude-plugin/plugin.json`
- Create: `.claude-plugin/mcp.json`
- Create: `hooks/hooks.json`
- Create: `index.js`
- Create: `package.json`
- Create: `codex/config.toml.snippet`
- Create: `codex/hooks.json`
- Create: `AGENTS.md`
- Create: `skills/vericode-task/SKILL.md`
- Create: `skills/vericode-untangle/SKILL.md`
- Test: `tests/hooks/test_vericode_hook.py`

**Interfaces:**
- Consumes: JSON schemas of `.vericode/config.json`, `.vericode/state.json`, and `.vericode/locks.json` defined in Task 1 (`ProjectState`).
- Produces:
  - `bin/vericode`: executable POSIX shell launcher resolving `JAVA_HOME` (preferring Java 21+ at `/usr/lib/jvm/java-21-temurin-jdk` or `PATH`), launching local `vericode-cli/build/libs/vericode-all.jar` when present or downloading/verifying `~/.local/share/vericode/lib/vericode-all.jar` from `https://github.com/chebupelka332-pro/vericode/releases`.
  - `bin/vericode-hook`: executable Python 3 script (`vericode-hook pre-tool | on-stop | on-prompt`) supporting all 4 host CLI JSON contracts (`Antigravity`, `Claude Code`, `Codex`, `OpenCode`), normalizing target paths via `os.path.realpath`, enforcing `locks.json` in all phases, enforcing parameterized `idleEditMaxLines` (`0`, `>0`, `-1`) + `blockIdleBranching` in `IDLE`, `targetClassFile` whitelist in `LOCKED_IMPL`, adapter rules in `WIRING`, `on-stop` continuation guard (respecting `continuationActive` / `stop_hook_active`), and human prompt unlock in `AWAITING_HUMAN`.

- [ ] **Step 1: Write failing `tests/hooks/test_vericode_hook.py` exercising all 4 host formats, symlink/relative path traversal `src/../.vericode/specs/A.yaml`, `idleEditMaxLines` (`0`, `20`, `-1`), `blockIdleBranching`, `LOCKED_IMPL` whitelist, `WIRING` capsule lock, `on-stop` loop prevention, `on-prompt` human unlock, and `<25ms` wall-clock latency**
- [ ] **Step 2: Run `python3 -m unittest discover -s tests/hooks -v` to confirm failure**
- [ ] **Step 3: Implement `bin/vericode-hook`, `bin/vericode` (`chmod +x`), manifests (`plugin.json`, `mcp_config.json`, `hooks.json`, `.claude-plugin/*`, `hooks/hooks.json`, `index.js`, `package.json`, `codex/*`), `AGENTS.md`, and harness-agnostic `skills/vericode-task/SKILL.md` + `skills/vericode-untangle/SKILL.md`**
- [ ] **Step 4: Run `python3 -m unittest discover -s tests/hooks -v` and verify all hook tests pass under budget**
- [ ] **Step 5: Commit `feat(plugin): add multi-host plugin bundle, skills, and sub-10ms polyglot hook`**

---

### Task 5: `vericode-driver-java` Part B — Shadow Compiler, Stub Gate, `jqwik` Runner, `PITest` Runner & `JavaLanguageDriver`

**Files:**
- Create: `vericode-driver-java/src/main/java/io/vericode/java/shadow/ShadowJavaCompiler.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/shadow/StubFailureValidator.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/shadow/JqwikShadowRunner.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/shadow/PitestMutationRunner.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/shadow/FastHostTestRunner.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/shadow/JUnit5ExampleExporter.java`
- Create: `vericode-driver-java/src/main/java/io/vericode/java/JavaLanguageDriver.java`
- Create: `vericode-driver-java/src/main/resources/META-INF/services/io.vericode.spi.LanguageDriver`
- Test: `vericode-driver-java/src/test/java/io/vericode/java/JavaLanguageDriverTest.java`

**Interfaces:**
- Consumes: `vericode-spi` (Task 1) and `BuildClasspathResolver`, `SpoonGraphIndexer`, `SpoonPurityGuard` (Task 3).
- Produces: `io.vericode.java.JavaLanguageDriver` registered via `META-INF/services/io.vericode.spi.LanguageDriver`.

- [ ] **Step 1: Write failing `JavaLanguageDriverTest` creating a real mini Java domain project in `@TempDir` and testing: (1) vacuous `Check.java` rejected by `STUB_FAILURE_GATE`; (2) valid `Check.java` passing `validateAndCompileSpec`; (3) buggy capsule caught by `CONTRACT_PBT` with shrunk counterexample mapped to `@ChecksRule("R1")`; (4) capsule with dead/untested branch caught by `MUTATION_GATE` (`PITest`) with exact surviving line number; (5) clean capsule passing 100% of gates + `runWiringCheck` running fast unit tests while skipping `@SpringBootTest` and exporting JUnit 5 test**
- [ ] **Step 2: Run `:vericode-driver-java:test --tests io.vericode.java.JavaLanguageDriverTest` to confirm failure**
- [ ] **Step 3: Implement `ShadowJavaCompiler` (`ToolProvider.getSystemJavaCompiler()` merging project classpath + `vericode` runtime classpath), `StubFailureValidator` (isolated `URLClassLoader` with `TCCL` restore; AST-generated throwing/default stub must fail >=1 check; populates `targetClassRelativePath` and `resolvedProtectedPaths`), `JqwikShadowRunner` (`URLClassLoader` with `TCCL` restore, `jqwik.tries.default` + `jqwik.reporting.usejunitplatform=true`, shrunk sample + `@ChecksRule` mapping), `PitestMutationRunner` (auto-generating synthetic JUnit Jupiter `@Test` bridge `<CapsuleId>CheckPitBridge` so `pitest-junit5-plugin` executes both `@Property` and `@Test` methods reliably; invoking PITest with `--classPathFile` and `--mutableCodePaths` restricted strictly to `shadowClassesDir`, enforcing `>= mutationThreshold` overall and `0` surviving return-value mutants on error branches), `FastHostTestRunner`, `JUnit5ExampleExporter`, and `JavaLanguageDriver`**
- [ ] **Step 4: Run `:vericode-driver-java:test` and confirm all tests pass**
- [ ] **Step 5: Commit `feat(driver-java): implement shadow compiler, stub gate, jqwik PBT, and PITest mutation runner`**

---

### Task 6: `vericode-cli` — Stdio MCP Server, CLI Subcommands & Multi-Host `setup` Installer

**Files:**
- Create: `vericode-cli/src/main/java/io/vericode/cli/VericodeCli.java`
- Create: `vericode-cli/src/main/java/io/vericode/cli/mcp/McpStdioServer.java`
- Create: `vericode-cli/src/main/java/io/vericode/cli/setup/HostSetupInstaller.java`
- Test: `vericode-cli/src/test/java/io/vericode/cli/mcp/McpStdioServerTest.java`
- Test: `vericode-cli/src/test/java/io/vericode/cli/setup/HostSetupInstallerTest.java`

**Interfaces:**
- Consumes: `VericodeEngine` (`vericode-core`, Task 2), `LanguageDriver` via `ServiceLoader` (`vericode-spi`, Task 1).
- Produces:
  - `io.vericode.cli.VericodeCli`: Picocli commands `mcp`, `setup`, `init`, `status`, `slice`, `diff-matrix`, `lock`, `verify` (supporting `--all` for team CI), `wire-check`, `unlock`, `hook` (delegating to `bin/vericode-hook`).
  - `io.vericode.cli.mcp.McpStdioServer`: JSON-RPC 2.0 server handling `initialize`, `notifications/initialized`, `ping`, `tools/list`, `tools/call` for all 7 tools (`vericode_status`, `vericode_slice`, `vericode_diff_matrix`, `vericode_lock_spec`, `vericode_verify`, `vericode_wire_check`, `vericode_request_unlock`), isolating `System.out` from stray library prints.
  - `io.vericode.cli.setup.HostSetupInstaller`: idempotently installs MCP + hook configs into target home/project directories for `claude`, `codex`, `opencode`, `agy`, or `all`.

- [ ] **Step 1: Write failing `McpStdioServerTest` (including a noisy `LanguageDriver` writing to `System.out.println` during `vericode_verify` to prove `stdout` stays 100% valid JSON-RPC!) and `HostSetupInstallerTest` (verifying non-destructive config merge for Claude, Codex TOML, OpenCode JSON, and Antigravity in `@TempDir`)**
- [ ] **Step 2: Run `:vericode-cli:test` to confirm failure**
- [ ] **Step 3: Implement `McpStdioServer`, `HostSetupInstaller`, and `VericodeCli`**
- [ ] **Step 4: Run `:vericode-cli:test` and `:vericode-cli:shadowJar` to verify CLI and fat-JAR assembly**
- [ ] **Step 5: Commit `feat(cli): add stdio MCP server, CLI subcommands, and multi-host setup installer`**

---

### Task 7: End-to-End Dogfooding Suite, Documentation & GitHub Release Pipeline

**Files:**
- Create: `vericode-cli/src/test/java/io/vericode/e2e/EndToEndWorkflowIT.java`
- Create: `README.md`
- Create: `CONTRIBUTING.md`
- Create: `.github/workflows/ci.yml`
- Create: `.github/workflows/release.yml`

**Interfaces:**
- Consumes: All modules from Tasks 1–6 (`vericode-all.jar`, `bin/vericode`, `bin/vericode-hook`).
- Produces: End-to-end verified release distribution, complete project documentation, and GitHub Actions CI + tag-driven Release workflow.

- [ ] **Step 1: Write `EndToEndWorkflowIT` spawning `bin/vericode mcp` as a real OS subprocess against a sample zero-dependency Java billing project in `@TempDir` and driving the complete JSON-RPC lifecycle (`vericode_slice` -> `vericode_diff_matrix` -> `vericode_lock_spec` -> tamper simulation & auto-restore -> `vericode_verify` catching bug then passing `jqwik` + `PITest` -> `vericode_wire_check` -> `CERTIFIED` Evidence Card)**
- [ ] **Step 2: Run `:vericode-cli:test --tests io.vericode.e2e.EndToEndWorkflowIT` and fix any integration seam**
- [ ] **Step 3: Write `README.md` (clear overview, architecture, quickstart for Claude Code / Codex / OpenCode / Antigravity, Passport YAML guide, CLI/MCP reference) and `CONTRIBUTING.md`**
- [ ] **Step 4: Create `.github/workflows/ci.yml` (JDK 21 Gradle suite + Python hook suite) and `.github/workflows/release.yml` (on `v*` tags: builds `vericode-all.jar` + `vericode-plugin-bundle.tar.gz` + `SHA256SUMS.txt` and creates GitHub Release via `softprops/action-gh-release@v2`)**
- [ ] **Step 5: Run full Gradle test suite + Python hook suite via `test-lock`, then commit `docs(release): add E2E integration suite, README, and GitHub CI/Release workflows`**
