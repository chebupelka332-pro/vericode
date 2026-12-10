# Vericode

[![CI](https://github.com/chebupelka332-pro/vericode/actions/workflows/ci.yml/badge.svg)](https://github.com/chebupelka332-pro/vericode/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Java 21+](https://img.shields.io/badge/Java-21%2B-orange.svg)](https://adoptium.net/)
[![Go 1.20+](https://img.shields.io/badge/Go-1.20--1.26%2B-00ADD8.svg)](https://go.dev/)

**Zero-drift intent crystallization and out-of-band verification harness for AI coding agents.**

Vericode lets terminal AI agents (`Claude Code`, `OpenAI Codex CLI`, `OpenCode`, `Antigravity CLI`) build Java and Go business logic without drowning humans in raw code diffs—and without allowing agents to silently invent edge-case behavior or weaken tests to match buggy code.

> **Обзор на русском:** `Vericode` — локальный верификационно-графовый движок (AST-графы `Spoon` для Java и встроенный stdlib-хелпер `go/ast` + `go/types` для Go, с кэшем в `SQLite`) и мульти-клиентный плагин (`MCP` + быстрые `<10ms` хуки). Человек утверждает короткий `YAML`-паспорт и решает 2–5 спорных развилок до начала кодинга, а нейросеть реализует чистую капсулу под внеполосным контролем (`AST Purity` → `PBT` → `Mutation Gate`) без физического права менять залоченный паспорт.

---

## Hourglass Architecture

```mermaid
flowchart TD
    H["Human Intent (Prompt + 2–5 Edge-Case Forks)"] --> S["vericode_slice (SQLite + Spoon / Go AST Graph)"]
    S --> M["vericode_diff_matrix (Dual Blind Formalization)"]
    M --> L["vericode_lock_spec (Passport YAML + Shadow Harness + Stub Failure Gate)"]
    L -->|SHA-256 Snapshot Vault| V["vericode_verify (Tamper Check -> AST Purity -> Shadow Compile -> PBT -> Mutation Gate)"]
    V -->|WIRING Phase| W["vericode_wire_check (Thin Adapter Check + Fast Host Unit Tests)"]
    W --> E["Evidence Card & Certified locks.json"]
```

### Core Guarantees

- **Zero Target-Project Intrusion:**
  - **Java:** Never modifies `pom.xml` or `build.gradle*`. Resolves project classpaths externally and executes shadow compilation (`javax.tools.JavaCompiler`), `Spoon`, `jqwik`, and `PITest` out-of-band in `.vericode/cache/`.
  - **Go (`1.20–1.26+`):** Never modifies `go.mod` or `go.sum`, never runs `go get`, and leaves zero temporary `*_test.go` files inside target packages. Uses `go test -c -overlay` with a virtualized runtime (`VcCheck`/`vcForAll`), masking existing `*_test.go` during capsule gates and unmasking them for `go test -short` in `WIRING`.
- **Out-of-Band Tamper Protection:** Locked specs (`.vericode/specs/<Id>.yaml`), shadow harnesses (`.vericode/harnesses/<Id>Check.java` or `<Id>_check_test.go`), port interfaces, and existing package tests are snapshotted to an external XDG Vault (`~/.local/share/vericode/vault/<project-hash>/`). Direct edits are blocked by `bin/vericode-hook` (`<10ms`) and auto-reverted by `TAMPER_CHECK`.
- **Anti-Vacuity Stub Failure Gate:** `vericode_lock_spec` synthesizes throwing/panic and degenerate zero-return stubs for `targetClass` and rejects any harness that still passes.
- **Multi-Repo & `go.work` Support:** From an umbrella folder or `go.work` root, `vericode_status` lists child projects in `discoveredWorkspaces` so calls can target a specific `workspaceRoot`.
- **Strict Stdio Purity:** `vericode mcp` isolates `System.out` exclusively for JSON-RPC 2.0 frames while routing third-party engine and Go subprocess output to `System.err`.

---

## Quickstart & Installation

### Requirements

- **JDK 21+** (to run the `vericode` engine; supports target projects on **Java 17–25**)
- **Go 1.20–1.26+** (required when verifying Go modules)
- **Python 3.10+** (for the `<10ms` zero-dependency `bin/vericode-hook`)

### 1. Install from Release Bundle (or Source)

```bash
mkdir -p ~/.local/share/vericode && curl -fsSL https://github.com/chebupelka332-pro/vericode/releases/latest/download/vericode-plugin-bundle.tar.gz \
  | tar -xz -C ~/.local/share/vericode
export PATH="$HOME/.local/share/vericode/bin:$PATH"
```

Or build locally from source:

```bash
git clone https://github.com/chebupelka332-pro/vericode.git
cd vericode
./gradlew --no-daemon shadowJar
export PATH="$PWD/bin:$PATH"
```

### 2. Configure Your Agent Host

`vericode setup` idempotently merges MCP server and hook configurations for one or all supported hosts:

```bash
vericode setup --host claude     # .claude.json + .claude/settings.json (or --project for repo-local)
vericode setup --host codex      # ~/.codex/config.toml + ~/.codex/hooks.json
vericode setup --host opencode   # ~/.config/opencode/opencode.json
vericode setup --host agy        # ~/.gemini/config/plugins/vericode/
vericode setup --host all        # Configure all 4 hosts at once
```

---

## Passport YAML Example

`.vericode/specs/RefundOrder.yaml`

```yaml
capsule: RefundOrder
targetClass: com.acme.billing.domain.RefundOrderCapsule
entryMethod: execute
intent: "Partial refund of a paid order respecting cash vs bonus bounds"

signature:
  input: com.acme.billing.domain.RefundCommand
  output: com.acme.billing.domain.RefundReceipt
  errors: com.acme.billing.domain.RefundError
  resultWrapper: com.acme.shared.Result

effects:
  - port: com.acme.billing.domain.port.OrderPort
    methods: [findById, saveRefund]
  - port: com.acme.billing.domain.port.ClockPort
    methods: [now]

rules:
  - id: R1
    text: "Cash refund must not exceed cash paid (total - paidByBonus)."
  - id: R2
    text: "Non-positive amount or unknown order returns RefundError without calling saveRefund."

examples:
  - id: EX1
    description: "Rejects refund exceeding cash paid"
    given:
      orderId: "ord-1"
      amount: 600
      cashPaid: 500
    expect:
      error: "EXCEEDS_CASH_PAID"
```

---

## Go Capsule & Harness Conventions (`v0.2.0`)

For Go modules (`go.mod`), passports address a relative `.go` file and exported package function:

```yaml
capsule: RefundOrder
targetClass: internal/billing/refund_capsule.go
entryMethod: ExecuteRefund
intent: "Refund order up to cash paid amount without exceeding cash payment"

signature:
  input: RefundCommand
  output: RefundReceipt
  errors: error

effects:
  - port: OrderPort
    methods: [FindCashPaid, RecordRefund]

rules:
  - id: R1
    text: "Cash refund must not exceed cashPaid"
```

- **Shadow Harness (`.vericode/harnesses/<Id>_check_test.go`):** Written in the same `package` as `targetClass`, linking every rule `R1..Rn` via `//vericode:rule R1` and/or `vcForAll(t, "R1", func(c *VcCheck, in InputStruct) { c.Assert(...) })`. Run via `go test -overlay` with automatic counterexample shrinking and AST switch-mutation testing (`MUTATION_GATE`).
- **Pure Go Capsule Rules (`VC-PURE-01..05` & `VC-ANTI-01`):**
  - Package function `func ...(cmd Input, port Port) (Output, error)` or value-receiver method on value structs (no pointer receivers/parameters on `entryMethod`, no mutable package `var` except `var ErrX = errors.New(...)`).
  - `nil` allowed only for `error` returns, `err != nil` checks, and error-branch zero slices.
  - No `time.Now`, `math/rand`, `crypto/rand`, `os`/`io`/`net`/`database/sql`, `reflect`, `unsafe`, `sync`, goroutines/channels, ORM/web framework imports, or `//nolint` / `t.Skip()`.

---

## PureCore AST Rules

During `LOCKED_IMPL`, `SpoonPurityGuard` (Java) or `vericode-go-helper check-purity` (Go) inspects `targetClass` before compilation and rejects any violation:

| Rule ID | Forbidden Construct | Purpose |
| :--- | :--- | :--- |
| `VC-PURE-01` | Non-`final` fields / mutable static state (Java); mutable package `var`, pointer receivers/params (Go) | Prevents aliasing and hidden mutable state |
| `VC-PURE-02` | `null` literals outside boundary `Optional.ofNullable` (Java) or non-`error` `nil` outside error branches (Go) | Eliminates null-dereference bugs |
| `VC-PURE-03` | Non-deterministic calls & hidden I/O (`System.currentTimeMillis`, `time.Now`, `Random`, `java.io`/`os`/`net`/`sql`, threads/goroutines) | Guarantees deterministic execution across every PBT seed |
| `VC-PURE-04` | Framework/ORM imports inside capsules (`springframework`, `jakarta.persistence`, `gorm.io`, `gin-gonic`, `echo`, `gofiber`) | Keeps domain logic DI-independent and fast to test |
| `VC-PURE-05` | Calling any port/interface method not listed in `effects:` | Mechanical effect capability boundary |
| `VC-ANTI-01` | `@SuppressWarnings`, `@Disabled`, empty `catch`, reflection, `//nolint`, `t.Skip()` | Closes verification bypasses |

---

## Solo vs Team Modes

| Mode | Init Command | `.vericode/` Git Handling | Best For |
| :--- | :--- | :--- | :--- |
| `SOLO` (default) | `vericode init --solo` | Appends `.vericode/` to `.git/info/exclude` without touching `.gitignore` | Individual developers keeping corporate repos untouched |
| `TEAM` | `vericode init --team` | Commits `config.json`, `locks.json`, `specs/*.yaml`, `harnesses/*Check.java` / `*_check_test.go`; ignores `index.db`, `cache/`, `state.json` | Teams running `vericode verify --all` deterministically in CI |

---

## CLI & MCP Reference

### CLI Commands (`vericode`)

| Command | Description |
| :--- | :--- |
| `vericode mcp [--workspace DIR]` | Start the warm JSON-RPC 2.0 stdio MCP server |
| `vericode setup --host claude\|codex\|opencode\|agy\|all` | Install MCP & hook configs into target host CLI(s) |
| `vericode init [--solo\|--team] [--workspace DIR]` | Initialize `.vericode/` workspace configuration |
| `vericode status [--workspace DIR]` | Show current mode, phase, graph counts, and certified capsules |
| `vericode slice <query> [--depth N] [--max-tokens N]` | Incrementally index workspace and return a token-bounded AST slice |
| `vericode diff-matrix --scenarios F --answers-a F --answers-b F` | Diff two formalizer answer sets over a scenario matrix |
| `vericode lock <capsuleId> [--workspace DIR]` | Validate harness coverage + Stub Failure Gate and lock snapshot |
| `vericode verify [<capsuleId> \| --all] [--workspace DIR]` | Run full verification cascade (or all certified capsules in CI) |
| `vericode wire-check <capsuleId> [--workspace DIR]` | Validate thin adapter wiring, package tests, and render Evidence Card |
| `vericode unlock <capsuleId> [--workspace DIR]` | Human unlock transitioning `AWAITING_HUMAN` / certified capsule to `SPEC_DRAFT` |
| `vericode hook <pre-tool\|on-stop\|on-prompt> [--host H]` | Delegate to `bin/vericode-hook` |

### MCP Tools

- `vericode_status` — Project mode, active task phase, indexed node counts, certified capsule count.
- `vericode_slice` — Incremental AST graph update (`Spoon` / Go stdlib) and recursive context slice.
- `vericode_diff_matrix` — Deterministic comparison and clustering of conflicting formalizer answers.
- `vericode_lock_spec` — Validates `YAML` + `*Check.java` / `*_check_test.go` rule coverage and Stub Failure Gate; locks Vault snapshot (`LOCKED_IMPL`).
- `vericode_verify` — Executes `TAMPER_CHECK` -> `AST_PURITY` -> `SHADOW_COMPILE` -> `CONTRACT_PBT` (`jqwik` / `VcCheck`) -> `MUTATION_GATE` (`PITest` / Go switch-mutants), transitioning to `WIRING` or escalating to `AWAITING_HUMAN` after `maxVerifyAttempts`.
- `vericode_wire_check` — Verifies adapter cyclomatic thinness (`<= 4`), compiles host + tests, runs fast package unit tests, updates `locks.json`, and outputs the Markdown **Evidence Card** (`CERTIFIED`).
- `vericode_request_unlock` — Transitions state to `AWAITING_HUMAN` so the agent can explain why a spec or port change is needed.

---

## License

MIT — see [LICENSE](LICENSE).
