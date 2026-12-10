# Vericode Agent Contract

Vericode enforces zero-drift intent crystallization and out-of-band verification for Java projects.

## Core Rules
1. **Use `vericode_slice` before reading raw files** when exploring or modifying domain logic.
   - **Multi-repo / `$HOME` workspaces:** If running from a multi-repo umbrella root or `$HOME`, call `vericode_status` first to inspect `discoveredWorkspaces`, then pass `workspaceRoot` pointing to the target sub-project (e.g. `shift-profile/service`) on all `vericode_*` calls.
2. **Respect phase locks (`.vericode/state.json`, `.vericode/locks.json`):**
   - `IDLE`: Small non-branching `.java` edits within `idleEditMaxLines` are permitted; any new feature or branching logic requires a Task Passport (`vericode-task` skill).
   - `SPEC_DRAFT`: Author `.vericode/specs/<Id>.yaml` **first** (this automatically transitions the workspace into `SPEC_DRAFT`), then author `.vericode/harnesses/<Id>Check.java` and throwing signature stubs, and finally call `vericode_lock_spec`.
   - `LOCKED_IMPL`: Edit **only** `targetClassFile`. Do not touch specs, harnesses, tests, or other classes. Call `vericode_verify` when ready.
   - `WIRING`: `targetClassFile`, `.vericode/`, and `lockedPaths` are frozen. Wire only thin adapters/controllers, then call `vericode_wire_check`.
   - `AWAITING_HUMAN`: Explain `awaitingReason` clearly and wait for explicit human unlock (`vericode unlock` or prompt confirmation).
3. **Never bypass locks** via shell commands, relative path traversal, or editing `.vericode/` internal JSON/DB files. Use `vericode_request_unlock` if a spec/port change is needed.
4. **Maintain `HANDOFF.md` continuously (Vericode repo only):** When working inside the Vericode repository itself (where `HANDOFF.md` exists at the repository root), update `HANDOFF.md` throughout the conversation whenever project state, commits/tags, architectural decisions, environment facts, pitfalls, or next steps change, so the user can restart the session at any moment without losing context.
