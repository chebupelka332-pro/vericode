---
name: vericode-task
description: Implement a Java or Go feature or fix using Vericode intent crystallization, dual blind formalization, out-of-band verification, and certified wiring.
---

# Vericode Task Workflow

Follow these steps strictly in order:

1. **Slice Context (`vericode_slice`):**
   - If running from a multi-repo umbrella root or `$HOME`, call `vericode_status()` first to discover `discoveredWorkspaces`, and pass `workspaceRoot` pointing to the target sub-project (e.g. `shift-profile/service`) on all `vericode_*` calls. A Go workspace is a directory containing `go.mod`; from a `go.work` or multi-repo root, inspect `discoveredWorkspaces` the same way.
   - Call `vericode_slice(query, depth=2, maxTokens=2500)` to inspect existing capsules, `@EffectPort` interfaces, DTOs, and neighbor passports.
   - Call `vericode_status()` if you need to check the current project phase or active capsule.

2. **Generate Tricky Input Matrix (`scenarios_input.json`):**
   - Design 12–20 boundary/edge-case test vectors (zero/negative values, missing port records, idempotency, state combinations).
   - Strictly omit expected outputs from `scenarios_input.json`.

3. **Dual Blind Formalization:**
   - Launch two isolated subagents in parallel (Agent A: business-goal perspective; Agent B: defensive invariants & data consistency).
   - Pass each subagent *only* the original user prompt, the `vericode_slice` output, and `scenarios_input.json`.
   - Each returns JSON expected outputs, expected `calledEffects`, and rules `R1..Rn`.

4. **Mechanical Diff & Human Forks (`vericode_diff_matrix`):**
   - Call `vericode_diff_matrix(scenariosJson, answersAJson, answersBJson)`.
   - Present the clustered divergences (up to 3–5 concrete forks in plain language) to the user and ask them to decide.

5. **Write Passport, Shadow Harness & Stubs, then Lock (`vericode_lock_spec`):**
   - Write `.vericode/specs/<CapsuleId>.yaml` **first** (capsule, targetClass, entryMethod, signature, effects, rules `R1..Rn`, examples `EX1..EXn`). Writing this file automatically transitions the target workspace from `IDLE`/`CERTIFIED` into `SPEC_DRAFT` so subsequent stub creation is not constrained by `idleEditMaxLines`.
   - Write `.vericode/harnesses/<CapsuleId>Check.java` using `jqwik` (`@Property` methods annotated `@ChecksRule("R1")`, etc.) and deterministic checks for all `examples`.
   - Create empty signature stubs (`throw new UnsupportedOperationException()`) for `targetClass`, input/output `record`s, `sealed` error types, and `@EffectPort` interfaces so `<CapsuleId>Check.java` compiles.
   - **Go:** Passport `targetClass` = relative `.go` path (e.g. `internal/billing/refund_capsule.go`), `entryMethod` = function name (e.g. `ExecuteRefund`), `effects` = Go interface names + allowed methods. Write `.vericode/harnesses/<CapsuleId>_check_test.go` in the same `package`, linking every rule via `//vericode:rule R1` and/or `vcForAll(t, "R1", func(c *VcCheck, in InputStruct) { c.Assert(...) })`. Stubs are `panic("unimplemented")`-style bodies for the function, structs, error values, and port interfaces.
   - Call `vericode_lock_spec(capsuleId)` to validate compilation, rule coverage, and the Stub Failure Gate, transitioning to `LOCKED_IMPL`.

6. **Implement Pure Capsule (`LOCKED_IMPL` -> `vericode_verify`):**
   - Implement **only** `targetClassFile` (pure domain logic using only declared `@EffectPort`s; no I/O, reflection, static mutable state, or undeclared dependencies).
   - **Go idiom:** pure package function `func ...(cmd Input, port Port) (Output, error)` on value structs; `nil` only for `error` returns / `err != nil` checks / error-branch zero slices; no mutable package `var` except `var ErrX = errors.New(...)`; no goroutines, channels, I/O, or `time.Now()`.
   - Call `vericode_verify(capsuleId)`. Fix any AST purity, `jqwik`, or `PITest` mutation failures and re-verify (up to `maxAttempts`).
   - If blocked on a spec/port flaw, call `vericode_request_unlock(capsuleId, reason)` instead of trying to edit locked files.

7. **Wire Thin Adapter (`WIRING` -> `vericode_wire_check`):**
   - Once `vericode_verify` transitions to `WIRING`, implement the thin adapter/controller/repository glue outside the frozen capsule and `lockedPaths`.
   - Call `vericode_wire_check(capsuleId)` to verify compilation and package tests, record the certification in `locks.json`, and present the **Evidence Card** to the user.
