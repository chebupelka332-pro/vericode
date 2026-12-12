# Contributing to Vericode

Contributions are welcome! This guide covers building, testing, extending language drivers, and preparing pull requests.

## Prerequisites

- **JDK 21+** (Eclipse Temurin 21 recommended)
- **Go 1.20–1.26+** (`1.24+` recommended; zero third-party Go modules required)
- **Python 3.10+** (for `bin/vericode-hook` and `tests/hooks`)

## Build & Test

Run the full Java/Go test suite, assemble the fat JAR (`vericode-cli/build/libs/vericode-all.jar`), and run the Python hook suite:

```bash
./gradlew --no-daemon test shadowJar
python3 -m unittest discover -s tests/hooks -v
```

Run a focused module or test class while iterating:

```bash
./gradlew --no-daemon :vericode-driver-java:test --tests io.vericode.java.JavaLanguageDriverTest
./gradlew --no-daemon :vericode-driver-go:test --tests io.vericode.go.GoLanguageDriverTest
./gradlew --no-daemon :vericode-cli:test --tests io.vericode.e2e.EndToEndWorkflowIT
./gradlew --no-daemon :vericode-cli:test --tests io.vericode.e2e.GoEndToEndWorkflowIT
```

## Architecture Overview

- `vericode-spi` — Language-agnostic SPI (`LanguageDriver`, `@ChecksRule`) and immutable models (`PassportSpec`, `GraphModels`, `ProjectState`, `VerificationModels`, `MatrixModels`).
- `vericode-core` — SQLite semantic graph store, SHA-256 `SnapshotVault`, `MatrixDiffer`, `EvidenceCardRenderer`, and `VericodeEngine`.
- `vericode-driver-java` — Java `LanguageDriver` (`Spoon` AST graph indexer & purity guard, `BuildClasspathResolver`, `ShadowJavaCompiler`, `StubFailureValidator`, `JqwikShadowRunner`, `PitestMutationRunner`, `FastHostTestRunner`).
- `vericode-driver-go` — Go `LanguageDriver` (`GoToolchainEnv` with sandbox `GOCACHE` fallback, embedded zero-dependency `go-helper` using `go/ast` + `go/types`, `GoOverlayTestRunner` via `go test -c -overlay`, auto-shrinking `VcCheck`/`vcForAll` PBT runtime, `GoMutationRunner` AST switch-mutants, `GoExampleExporter`).
- `vericode-cli` — Picocli CLI (`vericode`), `McpStdioServer` (JSON-RPC 2.0 over stdio), and `HostSetupInstaller`.
- Root plugin bundle — `bin/vericode`, `bin/vericode-hook`, host manifests (`claude`, `codex`, `opencode`, `agy`), and `skills/`.

## Extending Vericode with a New `LanguageDriver`

1. Create a new module depending on `:vericode-spi`.
2. Implement `io.vericode.spi.LanguageDriver`:
   - `languageId()` and `supportsWorkspace(Path)`
   - `discoverSourceFiles(...)` and `indexFiles(...)` for incremental AST graph updates
   - `validateAndCompileSpec(...)` enforcing rule-to-check coverage and a non-degeneracy Stub Failure Gate
   - `runVerification(...)` executing purity/static checks, property-based contract checks, and mutation checks
   - `runWiringCheck(...)` validating thin adapter wiring and fast unit tests
3. Register the implementation in `META-INF/services/io.vericode.spi.LanguageDriver`.
4. Ensure any third-party libraries invoked during MCP mode never write to `System.out` (route diagnostics to `System.err`).

## Repository Workflow & Release Process

1. **Track work via GitHub Issues & Project Board:**
   - Open or claim a GitHub Issue with the appropriate `area:*` label, `priority:*` label, and target Milestone (`v0.2.1`, `v0.2.x`, `v0.3.0`, `v1.0.0`).
   - Add the `status:in-progress` label when starting active work and run `python3 scripts/sync-project-board.py` to synchronize the **Vericode Roadmap** GitHub Project board.
2. **Short-lived Branches & Pull Requests:**
   - Branch off `main` using `feat/<slug>`, `fix/<slug>`, `docs/<slug>`, `chore/<slug>`, or `ci/<slug>`.
   - Reference the tracked issue (`Closes #<number>`) in the PR description, update `CHANGELOG.md` under `## [Unreleased]`, wait for GitHub Actions CI (`ci.yml`) to pass, and merge (`gh pr merge --squash --delete-branch`).
3. **Cutting a Release (`vX.Y.Z`):**
   - Synchronize the version string across `build.gradle.kts`, `plugin.json`, `.claude-plugin/plugin.json`, `package.json`, `VericodeCli.java`, and `McpStdioServer.java`.
   - Move `## [Unreleased]` notes into `## [X.Y.Z] - YYYY-MM-DD` in `CHANGELOG.md`.
   - Merge to `main`, create an annotated tag `git tag -a vX.Y.Z -m "Release vX.Y.Z: ..."`, push the tag to trigger `.github/workflows/release.yml`, close the completed Milestone, and run `python3 scripts/sync-project-board.py`.

## Pull Request Checklist

- All Gradle tests (`./gradlew --no-daemon test shadowJar`) and hook tests (`python3 -m unittest discover -s tests/hooks -v`) pass.
- No modifications are required in target projects (`Zero-Dependency Drop-In` contract).
- `bin/vericode mcp` preserves strict stdio JSON-RPC purity (no stray stdout output).
- `CHANGELOG.md` (and `HANDOFF.md` when architecture/state changes) updated.
- Clean conventional commits (`feat:`, `fix:`, `test:`, `docs:`, `ci:`, `chore:`), no generated `.jqwik-database` or `.vericode/` artifacts committed.
