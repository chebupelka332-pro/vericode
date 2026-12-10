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

## Pull Request Checklist

- All Gradle tests (`./gradlew --no-daemon test shadowJar`) and hook tests (`python3 -m unittest discover -s tests/hooks -v`) pass.
- No modifications are required in target projects (`Zero-Dependency Drop-In` contract).
- `bin/vericode mcp` preserves strict stdio JSON-RPC purity (no stray stdout output).
- Clean conventional commits (`feat:`, `fix:`, `test:`, `docs:`, `ci:`), no generated `.jqwik-database` or `.vericode/` artifacts committed.
