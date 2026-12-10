---
name: vericode-untangle
description: Extract a pure, verified Vericode capsule from tangled legacy Java or Go code using the Strangler Fig pattern.
---

# Vericode Untangle (Strangler Extraction)

Use this skill when refactoring or extending a legacy Java or Go service/controller/handler that mixes business rules with persistence, HTTP, or side effects.

1. **Map Dependencies (`vericode_slice`):**
   - Call `vericode_slice(query, depth=2)` on the legacy class/method to identify all external calls (repositories, clocks, HTTP clients, static helpers).

2. **Carve Effect Ports:**
   - Define minimal `@EffectPort` interfaces representing only the side-effect operations the extracted business logic needs (e.g., `OrderPort`, `ClockPort`); in Go, small interfaces in the capsule's package.
   - In Go, keep inputs/outputs as plain value structs and errors as `var ErrX = errors.New(...)`.
   - Keep DTOs (`record`) and error types (`sealed interface`) pure and immutable.

3. **Crystallize & Certify New Capsule (`vericode-task`):**
   - Run the `vericode-task` workflow (`scenarios_input.json` -> dual blind matrix -> `vericode_diff_matrix` -> human forks -> `YAML` + `Check.java` (Go: `_check_test.go`) + stubs -> `vericode_lock_spec` -> `vericode_verify`).

4. **Strangle Legacy Caller (`WIRING` -> `vericode_wire_check`):**
   - In `WIRING` phase, replace the legacy inline logic with a thin delegation to the certified capsule, passing adapter implementations of the `@EffectPort` interfaces.
   - Run `vericode_wire_check(capsuleId)` to confirm existing package tests still pass and certify the capsule.
