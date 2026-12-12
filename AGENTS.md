# Vericode Agent Contract

Vericode enforces zero-drift intent crystallization and out-of-band verification for Java and Go projects.

## Core Rules
1. **Use `vericode_slice` before reading raw files** when exploring or modifying domain logic.
   - **Multi-repo / `$HOME` workspaces:** If running from a multi-repo umbrella root or `$HOME`, call `vericode_status` first to inspect `discoveredWorkspaces`, then pass `workspaceRoot` pointing to the target sub-project (e.g. `shift-profile/service`) on all `vericode_*` calls.
   - **Go workspaces:** A Go workspace is a directory containing `go.mod`. If running from a `go.work` or multi-repo root, inspect `vericode_status` -> `discoveredWorkspaces` and pass `workspaceRoot`.
2. **Respect phase locks (`.vericode/state.json`, `.vericode/locks.json`):**
   - `IDLE`: Small non-branching `.java` / `.go` edits (excluding `*Test.java`, `*Tests.java`, `*_test.go`) within `idleEditMaxLines` are permitted; any new feature or branching logic requires a Task Passport (`vericode-task` skill).
   - `SPEC_DRAFT`: Author `.vericode/specs/<Id>.yaml` **first** (this automatically transitions the workspace into `SPEC_DRAFT`), then author `.vericode/harnesses/<Id>Check.java` (Go: `<Id>_check_test.go`) and throwing signature stubs, and finally call `vericode_lock_spec`.
   - `LOCKED_IMPL`: Edit **only** `targetClassFile`. Do not touch specs, harnesses, tests, or other classes. Call `vericode_verify` when ready.
   - `WIRING`: `targetClassFile`, `.vericode/`, and `lockedPaths` are frozen. Wire only thin adapters/controllers, then call `vericode_wire_check`.
   - `AWAITING_HUMAN`: Explain `awaitingReason` clearly and wait for explicit human unlock (`vericode unlock` or prompt confirmation).
   - **Go conventions:** Passport `targetClass` = relative `.go` file path (e.g. `internal/billing/refund_capsule.go`), `entryMethod` = function name (e.g. `ExecuteRefund`), `effects` = Go interface names + allowed methods. Harness `.vericode/harnesses/<Id>_check_test.go` lives in the same `package` and links every rule `R1..Rn` via `//vericode:rule R1` and/or `vcForAll(t, "R1", func(c *VcCheck, in InputStruct) { c.Assert(...) })`. Pure Go capsule: package function `func ...(cmd Input, port Port) (Output, error)` on value structs; `nil` only for `error` returns / `err != nil` checks / error-branch zero slices; no mutable package `var` except `var ErrX = errors.New(...)`; no goroutines, channels, I/O, or `time.Now()`.
3. **Never bypass locks** via shell commands, relative path traversal, or editing `.vericode/` internal JSON/DB files. Use `vericode_request_unlock` if a spec/port change is needed.
4. **Maintain `HANDOFF.md` continuously (Vericode repo only):** When working inside the Vericode repository itself (where `HANDOFF.md` exists at the repository root), update `HANDOFF.md` throughout the conversation whenever project state, commits/tags, architectural decisions, environment facts, pitfalls, or next steps change, so the user can restart the session at any moment without losing context.
5. **Follow GitHub Issue, Branch/PR, and Project Board workflow (Vericode repo only):** When working inside the Vericode repository itself:
   - Track features, bugfixes, and tech-debt items as GitHub Issues with `area:*`, `priority:*`, and a Milestone; apply `status:in-progress` when starting work.
   - Work in short-lived branches (`feat/<slug>`, `fix/<slug>`, `docs/<slug>`, `chore/<slug>`, `ci/<slug>`) instead of pushing directly to `main`; open a Pull Request referencing `Closes #<issue>`, wait for CI to pass, and merge cleanly (`gh pr merge --squash --delete-branch`).
   - Update `CHANGELOG.md` (`[Unreleased]` or the new version section on release) and run `python3 scripts/sync-project-board.py` whenever issues, milestones, or PRs change state so the **Vericode Roadmap** GitHub Project v2 board always reflects reality.
