# Vericode

[![CI](https://github.com/chebupelka332-pro/vericode/actions/workflows/ci.yml/badge.svg)](https://github.com/chebupelka332-pro/vericode/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Java 21+](https://img.shields.io/badge/Java-21%2B-orange.svg)](https://adoptium.net/)

**Zero-drift intent crystallization and out-of-band verification harness for AI coding agents.**

Vericode lets terminal AI agents (`Claude Code`, `OpenAI Codex CLI`, `OpenCode`, `Antigravity CLI`) build Java business logic without drowning humans in raw code diffs—and without allowing agents to silently invent edge-case behavior or weaken tests to match buggy code.

> **Обзор на русском:** `Vericode` — локальный верификационно-графовый движок (AST-граф `Spoon` + `SQLite`) и мульти-клиентный плагин (`MCP` + быстрые `<10ms` хуки). Человек утверждает короткий `YAML`-паспорт и решает 2–5 спорных развилок до начала кодинга, а нейросеть реализует чистую капсулу под внеполосным контролем (`AST Purity` → `jqwik` PBT → байткодные мутации `PITest`) без физического права менять залоченный паспорт.

---

## Hourglass Architecture

```mermaid
flowchart TD
    H["Human Intent (Prompt + 2–5 Edge-Case Forks)"] --> S["vericode_slice (SQLite + Spoon AST Graph)"]
    S --> M["vericode_diff_matrix (Dual Blind Formalization)"]
    M --> L["vericode_lock_spec (Passport YAML + jqwik Harness + Stub Failure Gate)"]
    L -->|SHA-256 Snapshot Vault| V["vericode_verify (Tamper Check -> AST Purity -> Shadow Compile -> jqwik -> PITest)"]
    V -->|WIRING Phase| W["vericode_wire_check (Thin Adapter Check + Fast Host Unit Tests)"]
    W --> E["Evidence Card & Certified locks.json"]
```

### Core Guarantees

- **Zero Target-Project Intrusion:** Never modifies `pom.xml` or `build.gradle*`. Resolves project classpaths externally and executes shadow compilation (`javax.tools.JavaCompiler`), `Spoon`, `jqwik`, and `PITest` out-of-band in `.vericode/cache/`.
- **Out-of-Band Tamper Protection:** Locked specs (`.vericode/specs/<Id>.yaml`), shadow harnesses (`.vericode/harnesses/<Id>Check.java`), `@EffectPort` signatures, and existing package tests are snapshotted to an external XDG Vault (`~/.local/share/vericode/vault/<project-hash>/`). Direct edits are blocked by `bin/vericode-hook` (`<10ms`) and auto-reverted by `TAMPER_CHECK`.
- **Anti-Vacuity Stub Failure Gate:** `vericode_lock_spec` synthesizes both a throwing stub and a trivial default-return stub for `targetClass` and rejects any harness that still passes.
- **Strict Stdio Purity:** `vericode mcp` isolates `System.out` exclusively for JSON-RPC 2.0 frames while routing third-party engine output to `System.err`.

---

## Quickstart & Installation

### Requirements

- **JDK 21+** (to run the `vericode` engine; supports target projects on **Java 17–25**)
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

## PureCore AST Rules

During `LOCKED_IMPL`, `SpoonPurityGuard` inspects `targetClass` before compilation and rejects any violation:

| Rule ID | Forbidden Construct | Purpose |
| :--- | :--- | :--- |
| `VC-PURE-01` | Non-`final` fields, mutable static state, mutating setters/collection mutations on fields | Prevents aliasing and hidden mutable state |
| `VC-PURE-02` | `null` literals in capsule logic (optional boundary `Optional.ofNullable` controlled by `allowBoundaryNullable`) | Eliminates capsule-originated `NullPointerException` |
| `VC-PURE-03` | Non-deterministic calls & hidden I/O (`System.currentTimeMillis/nanoTime`, `*.now()`, `UUID.randomUUID`, `Random`, `java.io.*`, `java.nio.file.*`, `java.net.*`, `java.sql.*`, `Thread`) | Guarantees deterministic execution across every PBT seed |
| `VC-PURE-04` | Framework/ORM imports inside capsules (`org.springframework.*`, `jakarta.persistence.*`, `org.hibernate.*`, `lombok.*`) | Keeps domain logic DI-independent and fast to test |
| `VC-PURE-05` | Calling any `@EffectPort` or external dependency method not listed in `effects:` | Mechanical effect capability boundary |
| `VC-ANTI-01` | `@SuppressWarnings`, `@Disabled`, empty `catch` blocks, `System.exit`, reflection (`java.lang.reflect.*`, `MethodHandles`) | Closes verification bypasses |

---

## Solo vs Team Modes

| Mode | Init Command | `.vericode/` Git Handling | Best For |
| :--- | :--- | :--- | :--- |
| `SOLO` (default) | `vericode init --solo` | Appends `.vericode/` to `.git/info/exclude` without touching `.gitignore` | Individual developers keeping corporate repos untouched |
| `TEAM` | `vericode init --team` | Commits `config.json`, `locks.json`, `specs/*.yaml`, `harnesses/*Check.java`; ignores `index.db`, `cache/`, `state.json` | Teams running `vericode verify --all` deterministically in CI |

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
- `vericode_slice` — Incremental Spoon + SQLite AST graph update and recursive context slice.
- `vericode_diff_matrix` — Deterministic comparison and clustering of conflicting formalizer answers.
- `vericode_lock_spec` — Validates `YAML` + `*Check.java` rule coverage and Stub Failure Gate; locks Vault snapshot (`LOCKED_IMPL`).
- `vericode_verify` — Executes `TAMPER_CHECK` -> `AST_PURITY` -> `SHADOW_COMPILE` -> `CONTRACT_PBT` (`jqwik`) -> `MUTATION_GATE` (`PITest`), transitioning to `WIRING` or escalating to `AWAITING_HUMAN` after `maxVerifyAttempts`.
- `vericode_wire_check` — Verifies adapter cyclomatic thinness (`<= 4`), compiles host + tests, runs fast package unit tests, updates `locks.json`, and outputs the Markdown **Evidence Card** (`CERTIFIED`).
- `vericode_request_unlock` — Transitions state to `AWAITING_HUMAN` so the agent can explain why a spec or port change is needed.

---

## License

MIT — see [LICENSE](LICENSE).
