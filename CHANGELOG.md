# Changelog

All notable changes to **Vericode** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- Repository governance standards: `CHANGELOG.md`, GitHub Issue Forms, Pull Request template, structured labels/milestones, and `scripts/sync-project-board.py` for GitHub Projects v2 synchronization.

## [0.2.0] - 2026-12-10

### Added
- **Go (`1.20–1.26+`) Language Driver (`vericode-driver-go`):**
  - Embedded pure-stdlib `vericode-go-helper` (`go/parser`, `go/ast`, `go/types`) for incremental AST semantic graph indexing (`vericode_slice`), `VC-PURE-01..05` & `VC-ANTI-01` capsule purity checks, 3-variant degenerate stub generation, and linear switch-dispatched mutation instrumentation.
  - Zero-intrusion `GoOverlayTestRunner` executing virtual test harnesses and overrides via `go test -c -overlay` while virtually masking existing `*_test.go` files without modifying `go.mod` or writing temporary files into target packages.
  - Auto-shrinking `VcCheck` / `vcForAll` property-based runtime (up to 80 shrink rounds with JSON counterexample sanitization) and single-binary `GoMutationRunner` enforcing mutation thresholds and zero surviving error-return mutants.
  - End-to-end fat-JAR MCP test suite (`GoEndToEndWorkflowIT`) covering single modules and `go.work` multi-module umbrellas.
- **Multi-language SPI & Core Generalization:**
  - Added `harnessRelativePath`, `defaultConfig`, and `workspacePriority` to `LanguageDriver`.
  - Extended `SqliteGraphStore` to link Go file-path `targetClass` + `entryMethod` capsules alongside Java FQNs.
  - Extended `bin/vericode-hook` to govern `.go` files (excluding `*_test.go`), detect `go.mod` module boundaries under `go.work` umbrellas, auto-transition on `<Id>_check_test.go`, and strip Go comments/strings/runes before `IDLE` branching checks.
  - Added Go 1.24 toolchain setup to GitHub Actions `ci.yml` and `release.yml`.

## [0.1.2] - 2026-12-07

### Fixed
- Resolved relative `workspaceRoot` paths in `McpStdioServer` against the active session directory.
- Rejected `$HOME` (`user.home`) without explicit build markers in `JavaLanguageDriver` and scoped `bin/vericode-hook` upward resolution strictly from the target file path.

## [0.1.1] - 2026-12-07

### Added
- Multi-repository umbrella root and `$HOME` workspace discovery (`discoveredWorkspaces` in `vericode_status` and `workspaceRoot` parameter across MCP tools).
- Automatic transition into `SPEC_DRAFT` when authoring `.vericode/specs/<Id>.yaml` so agents can write throwing signature stubs before calling `vericode_lock_spec`.

## [0.1.0] - 2026-12-07

### Added
- Initial Vericode MVP:
  - `vericode-spi` & `vericode-core`: SQLite semantic graph (`vericode_slice`), SHA-256 XDG `SnapshotVault`, dual-matrix `MatrixDiffer`, `EvidenceCardRenderer`, and 6-phase lifecycle (`VericodeEngine`).
  - `vericode-driver-java`: Java 17–25 shadow compiler, Spoon AST indexer & `VC-PURE-01..05` purity guard, Stub Failure Gate, `jqwik` property-based runner, `PITest` mutation runner, and `JUnit5ExampleExporter`.
  - `vericode-cli` & multi-CLI plugin bundle (`Claude Code`, `OpenAI Codex CLI`, `OpenCode`, `Antigravity CLI`) with sub-10ms `bin/vericode-hook`, `vericode-task`, and `vericode-untangle` skills.
