import json
import os
import subprocess
import sys
import tempfile
import time
import unittest


REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
HOOK_BIN = os.path.join(REPO_ROOT, "bin", "vericode-hook")
CLI_BIN = os.path.join(REPO_ROOT, "bin", "vericode")


class VericodeHookTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.ws = os.path.realpath(self.tmp.name)
        self.vericode_dir = os.path.join(self.ws, ".vericode")
        os.makedirs(self.vericode_dir, exist_ok=True)
        os.makedirs(os.path.join(self.ws, "src", "main", "java", "com", "acme"), exist_ok=True)
        self._write_json("config.json", {
            "mode": "SOLO",
            "idleEditMaxLines": 20,
            "blockIdleBranching": True,
        })
        self._write_json("state.json", {
            "activeCapsuleId": None,
            "phase": "IDLE",
            "previousPhase": None,
            "attempt": 0,
            "maxAttempts": 3,
            "idleEditedLines": 0,
            "continuationActive": False,
            "targetClassFile": None,
            "lockedPaths": [],
            "awaitingReason": None,
        })
        self._write_json("locks.json", {"capsules": {}})

    def tearDown(self):
        self.tmp.cleanup()

    def _write_json(self, name, data):
        with open(os.path.join(self.vericode_dir, name), "w", encoding="utf-8") as f:
            json.dump(data, f)

    def _read_json(self, name):
        with open(os.path.join(self.vericode_dir, name), "r", encoding="utf-8") as f:
            return json.load(f)

    def _run_hook(self, args, payload, cwd=None, env=None):
        run_env = os.environ.copy()
        if env:
            run_env.update(env)
        proc = subprocess.run(
            [HOOK_BIN] + args,
            input=json.dumps(payload),
            text=True,
            capture_output=True,
            cwd=cwd or self.ws,
            env=run_env,
        )
        return proc

    def test_host_formats_pre_tool_deny(self):
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
            "lockedPaths": [],
            "continuationActive": False,
            "idleEditedLines": 0,
        })

        # Antigravity
        p_agy = self._run_hook(["pre-tool"], {
            "hookEventName": "PreToolUse",
            "cwd": self.ws,
            "toolCall": {"name": "write_file", "args": {"Path": "src/main/java/com/acme/Other.java", "Content": "class Other {}"}},
        })
        self.assertEqual(p_agy.returncode, 0)
        self.assertEqual(json.loads(p_agy.stdout)["decision"], "deny")

        # Claude Code
        p_claude = self._run_hook(["pre-tool"], {
            "hook_event_name": "PreToolUse",
            "cwd": self.ws,
            "tool_name": "Write",
            "tool_input": {"file_path": "src/main/java/com/acme/Other.java", "content": "class Other {}"},
        })
        self.assertEqual(p_claude.returncode, 0)
        out_claude = json.loads(p_claude.stdout)
        self.assertEqual(out_claude["hookSpecificOutput"]["permissionDecision"], "deny")

        # Codex
        p_codex = self._run_hook(["--host", "codex", "pre-tool"], {
            "hook_event_name": "PreToolUse",
            "cwd": self.ws,
            "tool_name": "Write",
            "tool_input": {"file_path": "src/main/java/com/acme/Other.java", "content": "class Other {}"},
        })
        self.assertEqual(p_codex.returncode, 0)
        self.assertEqual(json.loads(p_codex.stdout)["hookSpecificOutput"]["permissionDecision"], "deny")

        # OpenCode
        p_oc = self._run_hook(["--host", "opencode", "pre-tool"], {
            "cwd": self.ws,
            "tool_name": "write",
            "tool_input": {"filePath": "src/main/java/com/acme/Other.java", "content": "class Other {}"},
        })
        self.assertEqual(p_oc.returncode, 0)
        out_oc = json.loads(p_oc.stdout)
        self.assertFalse(out_oc["allow"])
        self.assertTrue(len(out_oc["reason"]) > 0)

    def test_path_traversal_and_symlink_bypass_blocked(self):
        spec_dir = os.path.join(self.vericode_dir, "specs")
        os.makedirs(spec_dir, exist_ok=True)
        spec_file = os.path.join(spec_dir, "A.yaml")
        with open(spec_file, "w", encoding="utf-8") as f:
            f.write("capsule: A\n")

        self._write_json("locks.json", {
            "capsules": {
                "A": {
                    "capsuleId": "A",
                    "targetClass": "com.acme.A",
                    "targetClassFile": "src/main/java/com/acme/A.java",
                    "specPath": ".vericode/specs/A.yaml",
                    "harnessPath": ".vericode/harnesses/ACheck.java",
                    "fileSha256": {},
                }
            }
        })

        # Relative path traversal src/../.vericode/specs/A.yaml
        p_trav = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/../.vericode/specs/A.yaml", "Replacement": "hacked"}},
        })
        self.assertEqual(json.loads(p_trav.stdout)["decision"], "deny")

        # Symlink pointing to locked spec
        link_path = os.path.join(self.ws, "sneaky_link.yaml")
        os.symlink(spec_file, link_path)
        p_sym = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "write_file", "args": {"Path": "sneaky_link.yaml", "Content": "hacked"}},
        })
        self.assertEqual(json.loads(p_sym.stdout)["decision"], "deny")

        # Shell command touching .vericode or locked file
        p_sh = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "run_command", "args": {"CommandLine": "sed -i 's/a/b/' src/../.vericode/specs/A.yaml"}},
        })
        self.assertEqual(json.loads(p_sh.stdout)["decision"], "deny")

        p_rm = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "run_command", "args": {"CommandLine": "rm -f .vericode/locks.json"}},
        })
        self.assertEqual(json.loads(p_rm.stdout)["decision"], "deny")

    def test_apply_patch_locked_file_blocked(self):
        self._write_json("locks.json", {
            "capsules": {
                "A": {
                    "capsuleId": "A",
                    "targetClassFile": "src/main/java/com/acme/A.java",
                    "specPath": ".vericode/specs/A.yaml",
                    "harnessPath": ".vericode/harnesses/ACheck.java",
                    "fileSha256": {},
                }
            }
        })
        patch_text = "*** Begin Patch\n*** Update File: src/main/java/com/acme/A.java\n@@\n-old\n+new\n*** End Patch\n"
        p = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "apply_patch", "args": {"input": patch_text}},
        })
        self.assertEqual(json.loads(p.stdout)["decision"], "deny")

    def test_idle_edit_max_lines_and_branching(self):
        # idleEditMaxLines = 0 blocks any .java edit
        self._write_json("config.json", {"idleEditMaxLines": 0, "blockIdleBranching": True})
        p0 = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Foo.java", "Replacement": "int x = 1;"}},
        })
        self.assertEqual(json.loads(p0.stdout)["decision"], "deny")

        # idleEditMaxLines = 20 with blockIdleBranching = True
        self._write_json("config.json", {"idleEditMaxLines": 20, "blockIdleBranching": True})
        self._write_json("state.json", {"phase": "IDLE", "idleEditedLines": 0})

        # Small non-branching edit (3 lines) -> allowed and increments counter
        p_ok = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Foo.java", "Replacement": "int a = 1;\nint b = 2;\nint c = 3;"}},
        })
        self.assertEqual(json.loads(p_ok.stdout)["decision"], "allow")
        self.assertEqual(self._read_json("state.json")["idleEditedLines"], 3)

        # Branching edit -> denied
        p_branch = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Foo.java", "Replacement": "if (a > 0) {\n  return 1;\n}"}},
        })
        self.assertEqual(json.loads(p_branch.stdout)["decision"], "deny")

        # Exceeding 20 lines cumulative -> denied
        big_edit = "\n".join([f"int v{i} = {i};" for i in range(18)])
        p_big = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Foo.java", "Replacement": big_edit}},
        })
        self.assertEqual(json.loads(p_big.stdout)["decision"], "deny")

        # idleEditMaxLines = -1 allows unlimited + branching
        self._write_json("config.json", {"idleEditMaxLines": -1, "blockIdleBranching": True})
        p_unlim = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Foo.java", "Replacement": "if (x > 0) {\n" + big_edit + "\n}"}},
        })
        self.assertEqual(json.loads(p_unlim.stdout)["decision"], "allow")

    def test_locked_impl_whitelist_and_wiring_lock(self):
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
            "lockedPaths": [],
        })
        p_allow = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "write_file", "args": {"Path": "src/main/java/com/acme/Cap1.java", "Content": "class Cap1 {}"}},
        })
        self.assertEqual(json.loads(p_allow.stdout)["decision"], "allow")

        p_deny_test = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "write_file", "args": {"Path": "src/test/java/com/acme/Cap1Test.java", "Content": "class Cap1Test {}"}},
        })
        self.assertEqual(json.loads(p_deny_test.stdout)["decision"], "deny")

        # WIRING phase: targetClassFile and lockedPaths denied, adapter allowed
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "WIRING",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
            "lockedPaths": ["src/main/java/com/acme/Port.java"],
        })
        p_wire_cap = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Cap1.java", "Replacement": "x"}},
        })
        self.assertEqual(json.loads(p_wire_cap.stdout)["decision"], "deny")

        p_wire_port = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Port.java", "Replacement": "x"}},
        })
        self.assertEqual(json.loads(p_wire_port.stdout)["decision"], "deny")

        p_wire_adapter = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "edit_file", "args": {"Path": "src/main/java/com/acme/Controller.java", "Replacement": "x"}},
        })
        self.assertEqual(json.loads(p_wire_adapter.stdout)["decision"], "allow")

    def test_on_stop_continuation_and_loop_prevention(self):
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "continuationActive": False,
        })
        # First stop -> continue (Antigravity) and sets continuationActive=True
        p1 = self._run_hook(["on-stop"], {"hookEventName": "Stop", "cwd": self.ws})
        self.assertEqual(p1.returncode, 0)
        self.assertEqual(json.loads(p1.stdout)["decision"], "continue")
        self.assertTrue(self._read_json("state.json")["continuationActive"])

        # Second stop -> allow (prevents infinite loop)
        p2 = self._run_hook(["on-stop"], {"hookEventName": "Stop", "cwd": self.ws})
        self.assertEqual(p2.returncode, 0)
        self.assertEqual(json.loads(p2.stdout)["decision"], "allow")

        # Claude Code stop_hook_active=True -> allow
        p_claude = self._run_hook(["on-stop"], {"hook_event_name": "Stop", "cwd": self.ws, "stop_hook_active": True})
        self.assertEqual(p_claude.returncode, 0)

        # Claude Code WIRING with continuationActive=False -> exit 2
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "WIRING",
            "continuationActive": False,
        })
        p_claude_block = self._run_hook(["on-stop"], {"hook_event_name": "Stop", "cwd": self.ws, "stop_hook_active": False})
        self.assertEqual(p_claude_block.returncode, 2)
        self.assertIn("vericode_wire_check", p_claude_block.stderr)

    def test_on_prompt_resets_continuation_and_unlocks_awaiting_human(self):
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "AWAITING_HUMAN",
            "attempt": 3,
            "continuationActive": True,
            "awaitingReason": "3 failed attempts",
        })
        p = self._run_hook(["on-prompt"], {
            "hookEventName": "PreInvocation",
            "cwd": self.ws,
            "lastUserInput": "Да, разблокируй паспорт",
        })
        self.assertEqual(p.returncode, 0)
        st = self._read_json("state.json")
        self.assertFalse(st["continuationActive"])
        self.assertEqual(st["phase"], "SPEC_DRAFT")
        self.assertEqual(st["attempt"], 0)
        self.assertIsNone(st["awaitingReason"])

    def test_cli_hook_delegation(self):
        p = subprocess.run(
            [CLI_BIN, "hook", "pre-tool"],
            input=json.dumps({
                "cwd": self.ws,
                "toolCall": {"name": "read_file", "args": {"Path": "src/main/java/com/acme/Foo.java"}},
            }),
            text=True,
            capture_output=True,
            cwd=self.ws,
        )
        self.assertEqual(p.returncode, 0)
        self.assertEqual(json.loads(p.stdout)["decision"], "allow")

    def test_hook_latency_under_budget(self):
        import importlib.machinery
        import importlib.util
        import io

        loader = importlib.machinery.SourceFileLoader("vericode_hook_mod", HOOK_BIN)
        spec = importlib.util.spec_from_loader("vericode_hook_mod", loader)
        mod = importlib.util.module_from_spec(spec)
        loader.exec_module(mod)

        payload = json.dumps({
            "cwd": self.ws,
            "toolCall": {"name": "read_file", "args": {"Path": "src/main/java/com/acme/Foo.java"}},
        })

        # In-process hook logic must be < 5ms
        t0 = time.perf_counter()
        runs = 20
        for _ in range(runs):
            old_stdin, old_stdout, old_argv = sys.stdin, sys.stdout, sys.argv
            try:
                sys.stdin = io.StringIO(payload)
                sys.stdout = io.StringIO()
                sys.argv = [HOOK_BIN, "pre-tool"]
                with self.assertRaises(SystemExit) as cm:
                    mod.main()
                self.assertEqual(cm.exception.code, 0)
            finally:
                sys.stdin, sys.stdout, sys.argv = old_stdin, old_stdout, old_argv
        in_proc_ms = ((time.perf_counter() - t0) / runs) * 1000.0
        self.assertLess(in_proc_ms, 5.0, f"In-process hook latency {in_proc_ms:.2f}ms exceeded 5ms")

        # Cold subprocess invocation (including python3 startup) must stay well under 75ms
        subprocess.run([HOOK_BIN, "pre-tool"], input=payload, text=True, capture_output=True, cwd=self.ws)
        t1 = time.perf_counter()
        sub_runs = 5
        for _ in range(sub_runs):
            proc = subprocess.run([HOOK_BIN, "pre-tool"], input=payload, text=True, capture_output=True, cwd=self.ws)
            self.assertEqual(proc.returncode, 0)
        sub_ms = ((time.perf_counter() - t1) / sub_runs) * 1000.0
        self.assertLess(sub_ms, 75.0, f"Subprocess hook latency {sub_ms:.2f}ms exceeded 75ms")

    def test_shell_destructive_git_basename_and_locked_impl_redirections(self):
        self._write_json("locks.json", {
            "capsules": {
                "A": {
                    "capsuleId": "A",
                    "targetClassFile": "src/main/java/com/acme/A.java",
                    "specPath": ".vericode/specs/A.yaml",
                    "harnessPath": ".vericode/harnesses/ACheck.java",
                    "fileSha256": {},
                }
            }
        })
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
            "lockedPaths": [],
        })

        for cmd in (
            "git reset --hard HEAD",
            "git checkout -- .",
            "git restore .",
            "git clean -fd",
            "rm A.java",
            "sed -i 's/old/new/' A.yaml",
            "echo hack > src/main/java/com/acme/Other.java",
            "cat foo | tee src/main/java/com/acme/Other.java",
            "python3 -c \"open('x.java','w').write('y')\"",
            "node -e \"require('fs').writeFileSync('x.java','y')\"",
        ):
            p = self._run_hook(["pre-tool"], {
                "cwd": self.ws,
                "toolCall": {"name": "run_command", "args": {"CommandLine": cmd}},
            })
            self.assertEqual(json.loads(p.stdout)["decision"], "deny", f"Expected deny for: {cmd}")

        for allowed_cmd in (
            "./gradlew test",
            "git status",
            "git diff",
            "python3 -c \"print('ok')\" > /tmp/out.txt",
            "echo ok > /dev/null",
        ):
            p = self._run_hook(["pre-tool"], {
                "cwd": self.ws,
                "toolCall": {"name": "run_command", "args": {"CommandLine": allowed_cmd}},
            })
            self.assertEqual(json.loads(p.stdout)["decision"], "allow", f"Expected allow for: {allowed_cmd}")

    def test_idle_difflib_net_added_lines_ignores_unchanged_context(self):
        self._write_json("config.json", {"idleEditMaxLines": 5, "blockIdleBranching": True})
        self._write_json("state.json", {"phase": "IDLE", "idleEditedLines": 0})

        old_block = "if (existing > 0) {\n    int a = 1;\n    int b = 2;\n    int c = 3;\n}"
        new_block = "if (existing > 0) {\n    int a = 1;\n    int b = 2;\n    int c = 3;\n    int d = 4;\n}"
        p = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {
                "name": "edit_file",
                "args": {
                    "Path": "src/main/java/com/acme/Foo.java",
                    "Target": old_block,
                    "Replacement": new_block,
                },
            },
        })
        self.assertEqual(json.loads(p.stdout)["decision"], "allow")
        self.assertEqual(self._read_json("state.json")["idleEditedLines"], 1)

        # Adding a new branching line in Edits array must still be denied
        p_branch = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {
                "name": "edit_file",
                "args": {
                    "Path": "src/main/java/com/acme/Foo.java",
                    "Edits": [{"Target": "int d = 4;", "Replacement": "int d = 4;\nif (d > 0) { d = 5; }"}],
                },
            },
        })
        self.assertEqual(json.loads(p_branch.stdout)["decision"], "deny")

    def test_manifests_and_opencode_plugin_valid(self):
        json_files = [
            "plugin.json",
            "mcp_config.json",
            "hooks.json",
            ".mcp.json",
            ".claude-plugin/plugin.json",
            ".claude-plugin/mcp.json",
            "hooks/hooks.json",
            "package.json",
            "codex/hooks.json",
        ]
        loaded = {}
        for rel in json_files:
            with open(os.path.join(REPO_ROOT, rel), "r", encoding="utf-8") as f:
                loaded[rel] = json.load(f)

        self.assertEqual(loaded["hooks.json"]["hooks"]["PreToolUse"][0]["hooks"][0]["command"], "python3 ./bin/vericode-hook pre-tool")
        self.assertEqual(loaded["mcp_config.json"]["mcpServers"]["vericode"]["command"], "sh")
        self.assertIn("${CLAUDE_PLUGIN_ROOT}", loaded[".mcp.json"]["mcpServers"]["vericode"]["command"])
        self.assertIn("mcpServers", loaded[".claude-plugin/plugin.json"])
        self.assertIn("${VERICODE_HOME:-.}", loaded["codex/hooks.json"]["hooks"]["PreToolUse"][0]["hooks"][0]["command"])

        with open(os.path.join(REPO_ROOT, "index.js"), "r", encoding="utf-8") as f:
            index_src = f.read()
        self.assertIn("(output && output.args)", index_src)

    def test_opencode_index_js_rejects_denied_tool(self):
        import shutil
        if not shutil.which("node"):
            self.skipTest("node not installed")
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
            "lockedPaths": [],
        })
        index_url = "file://" + os.path.join(REPO_ROOT, "index.js")
        script = f"""
import VericodePlugin from {json.dumps(index_url)};
const plugin = await VericodePlugin({{ directory: {json.dumps(self.ws)} }});
let rejected = false;
try {{
  await plugin["tool.execute.before"](
    {{ tool: "write", sessionID: "s1", callID: "c1" }},
    {{ args: {{ filePath: "src/main/java/com/acme/Other.java", content: "class Other {{}}" }} }}
  );
}} catch (err) {{
  rejected = err.message.includes("LOCKED_IMPL");
}}
if (!rejected) process.exit(1);
"""
        proc = subprocess.run(["node", "--input-type=module", "-e", script], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, f"index.js did not reject denied tool: {proc.stderr}")

    def test_on_prompt_ignores_mid_turn_invocation_num_gt_1(self):
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "AWAITING_HUMAN",
            "attempt": 3,
            "continuationActive": True,
            "awaitingReason": "3 failed attempts",
        })
        p2 = self._run_hook(["on-prompt"], {
            "hookEventName": "PreInvocation",
            "invocationNum": 2,
            "cwd": self.ws,
            "lastUserInput": "unlock",
        })
        self.assertEqual(p2.returncode, 0)
        st = self._read_json("state.json")
        self.assertTrue(st["continuationActive"])
        self.assertEqual(st["phase"], "AWAITING_HUMAN")

        p1 = self._run_hook(["on-prompt"], {
            "hookEventName": "PreInvocation",
            "invocationNum": 1,
            "cwd": self.ws,
            "lastUserInput": "unlock",
        })
        self.assertEqual(p1.returncode, 0)
        st2 = self._read_json("state.json")
        self.assertFalse(st2["continuationActive"])
        self.assertEqual(st2["phase"], "SPEC_DRAFT")

    def test_on_prompt_unlock_clears_locked_paths_idle_lines_and_capsule_lock(self):
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "AWAITING_HUMAN",
            "attempt": 3,
            "idleEditedLines": 12,
            "lockedPaths": ["src/main/java/com/acme/Cap1.java", "src/test/java/com/acme/Cap1Test.java"],
            "continuationActive": True,
            "awaitingReason": "3 failed attempts",
        })
        self._write_json("locks.json", {
            "capsules": {
                "Cap1": {
                    "targetClassFile": "src/main/java/com/acme/Cap1.java",
                    "specPath": ".vericode/specs/Cap1.yaml",
                    "harnessPath": ".vericode/harnesses/Cap1Check.java",
                },
                "OtherCap": {
                    "targetClassFile": "src/main/java/com/acme/OtherCap.java",
                },
            }
        })
        p = self._run_hook(["--host", "claude", "on-prompt"], {
            "cwd": self.ws,
            "prompt": "unlock",
        })
        self.assertEqual(p.returncode, 0)
        st = self._read_json("state.json")
        self.assertEqual(st["phase"], "SPEC_DRAFT")
        self.assertEqual(st["attempt"], 0)
        self.assertEqual(st["idleEditedLines"], 0)
        self.assertEqual(st["lockedPaths"], [])
        self.assertIsNone(st["awaitingReason"])
        self.assertFalse(st["continuationActive"])
        locks = self._read_json("locks.json")
        self.assertNotIn("Cap1", locks["capsules"])
        self.assertIn("OtherCap", locks["capsules"])

    def test_idle_vericode_shell_protection_and_fd_duplication_allowed(self):
        # IDLE with empty locks still blocks .vericode/ shell mutation
        for cmd in (
            "rm -rf .vericode/state.json",
            "echo '{}' > .vericode/locks.json",
            "python3 -c \"open('.vericode/state.json','w').write('{}')\"",
        ):
            p = self._run_hook(["pre-tool"], {
                "cwd": self.ws,
                "toolCall": {"name": "run_command", "args": {"CommandLine": cmd}},
            })
            self.assertEqual(json.loads(p.stdout)["decision"], "deny", f"Expected deny in IDLE for: {cmd}")

        # idleEditMaxLines == 0 blocks shell redirections/inline scripts to .java
        self._write_json("config.json", {"idleEditMaxLines": 0, "blockIdleBranching": True})
        for cmd in (
            "echo 'class A {}' > src/main/java/com/acme/A.java",
            "python3 -c \"open('src/main/java/com/acme/A.java','w').write('x')\"",
        ):
            p = self._run_hook(["pre-tool"], {
                "cwd": self.ws,
                "toolCall": {"name": "run_command", "args": {"CommandLine": cmd}},
            })
            self.assertEqual(json.loads(p.stdout)["decision"], "deny", f"Expected deny for idleEditMaxLines=0: {cmd}")

        # LOCKED_IMPL allows fd duplications like 2>&1 and >&2
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
            "lockedPaths": [],
        })
        for ok_cmd in ("./gradlew test 2>&1", "git status >&2"):
            p = self._run_hook(["pre-tool"], {
                "cwd": self.ws,
                "toolCall": {"name": "run_command", "args": {"CommandLine": ok_cmd}},
            })
            self.assertEqual(json.loads(p.stdout)["decision"], "allow", f"Expected allow for fd dup: {ok_cmd}")

    def test_round2_fixes_coverage(self):
        # 1. hooks.json flat Stop and PreInvocation arrays
        with open(os.path.join(REPO_ROOT, "hooks.json"), "r", encoding="utf-8") as f:
            hj = json.load(f)
        self.assertIsInstance(hj["hooks"]["Stop"][0].get("command"), str)
        self.assertIsInstance(hj["hooks"]["PreInvocation"][0].get("command"), str)

        # 2. AWAITING_HUMAN blocks writes, empty-target write tools, and mutating shell commands
        self._write_json("state.json", {"activeCapsuleId": "Cap1", "phase": "AWAITING_HUMAN"})
        p_aw_write = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "write_file", "args": {"Path": "src/main/java/com/acme/Other.java", "Content": "x"}},
        })
        self.assertEqual(json.loads(p_aw_write.stdout)["decision"], "deny")
        p_aw_empty = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "write_file", "args": {}},
        })
        self.assertEqual(json.loads(p_aw_empty.stdout)["decision"], "deny")
        p_aw_sh = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "run_command", "args": {"CommandLine": "rm -f foo.txt"}},
        })
        self.assertEqual(json.loads(p_aw_sh.stdout)["decision"], "deny")
        p_aw_ro = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "run_command", "args": {"CommandLine": "git status"}},
        })
        self.assertEqual(json.loads(p_aw_ro.stdout)["decision"], "allow")

        # 3. Quoted shell wrappers, no-space >A.java, perl/ruby/bash -c
        self._write_json("config.json", {"idleEditMaxLines": 0, "blockIdleBranching": True})
        self._write_json("state.json", {"phase": "IDLE", "idleEditedLines": 0})
        for cmd in (
            'sh -c "rm -f .vericode/locks.json"',
            "python3 -c \"open('src/main/java/com/acme/A.java','w').write('x')\"",
            "echo x >src/main/java/com/acme/A.java",
            "perl -e 'open F, \">src/main/java/com/acme/A.java\"'",
        ):
            p = self._run_hook(["pre-tool"], {
                "cwd": self.ws,
                "toolCall": {"name": "run_command", "args": {"CommandLine": cmd}},
            })
            self.assertEqual(json.loads(p.stdout)["decision"], "deny", f"Expected deny for: {cmd}")

        # 4. emit_on_prompt agy injectSteps
        self._write_json("state.json", {"activeCapsuleId": "Cap1", "phase": "AWAITING_HUMAN"})
        p_prompt = self._run_hook(["on-prompt"], {
            "hookEventName": "PreInvocation",
            "invocationNum": 1,
            "cwd": self.ws,
            "lastUserInput": "unlock",
        })
        out_prompt = json.loads(p_prompt.stdout)
        self.assertIn("injectSteps", out_prompt)
        self.assertIn("systemMessage", out_prompt["injectSteps"][0])

        # 5. Symlink FooTest.java -> Foo.java caught in IDLE + ReplacementContent/TargetContent
        real_java = os.path.join(self.ws, "src", "main", "java", "com", "acme", "Foo.java")
        with open(real_java, "w", encoding="utf-8") as f:
            f.write("class Foo {}\n")
        sym_test = os.path.join(self.ws, "src", "main", "java", "com", "acme", "FooTest.java")
        os.symlink(real_java, sym_test)
        self._write_json("config.json", {"idleEditMaxLines": 5, "blockIdleBranching": True})
        self._write_json("state.json", {"phase": "IDLE", "idleEditedLines": 0})
        p_sym_idle = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {
                "name": "replace_file_content",
                "args": {
                    "TargetFile": "src/main/java/com/acme/FooTest.java",
                    "TargetContent": "class Foo {\n}",
                    "ReplacementContent": "class Foo {\n  int a = 1;\n  int b = 2;\n}",
                },
            },
        })
        self.assertEqual(json.loads(p_sym_idle.stdout)["decision"], "allow")
        self.assertEqual(self._read_json("state.json")["idleEditedLines"], 2)

        # 7. apply_patch *** Move to: and notebook_path
        self._write_json("state.json", {
            "activeCapsuleId": "Cap1",
            "phase": "LOCKED_IMPL",
            "targetClassFile": "src/main/java/com/acme/Cap1.java",
        })
        p_move = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "apply_patch", "args": {"input": "*** Begin Patch\n*** Move to: src/main/java/com/acme/Other.java\n*** End Patch"}},
        })
        self.assertEqual(json.loads(p_move.stdout)["decision"], "deny")
        p_nb = self._run_hook(["pre-tool"], {
            "cwd": self.ws,
            "toolCall": {"name": "NotebookEdit", "args": {"notebook_path": "other.ipynb"}},
        })
        self.assertEqual(json.loads(p_nb.stdout)["decision"], "deny")

    def test_multi_repo_umbrella_and_home_isolation(self):
        umbrella = os.path.join(self.ws, "shift-app")
        umbrella_v = os.path.join(umbrella, ".vericode")
        os.makedirs(umbrella_v, exist_ok=True)
        with open(os.path.join(umbrella_v, "config.json"), "w", encoding="utf-8") as f:
            json.dump({"idleEditMaxLines": 20, "blockIdleBranching": True}, f)
        with open(os.path.join(umbrella_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({"phase": "IDLE", "idleEditedLines": 18}, f)
        with open(os.path.join(umbrella_v, "locks.json"), "w", encoding="utf-8") as f:
            json.dump({"capsules": {}}, f)

        child = os.path.join(umbrella, "shift-profile", "service")
        child_v = os.path.join(child, ".vericode")
        child_java_dir = os.path.join(child, "src", "main", "java", "com", "acme")
        os.makedirs(child_v, exist_ok=True)
        os.makedirs(child_java_dir, exist_ok=True)
        with open(os.path.join(child, "build.gradle"), "w", encoding="utf-8") as f:
            f.write("plugins { id 'java' }\n")
        with open(os.path.join(child_v, "config.json"), "w", encoding="utf-8") as f:
            json.dump({"idleEditMaxLines": 20, "blockIdleBranching": True}, f)
        with open(os.path.join(child_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({"phase": "IDLE", "idleEditedLines": 0}, f)
        with open(os.path.join(child_v, "locks.json"), "w", encoding="utf-8") as f:
            json.dump({"capsules": {}}, f)

        # 5-line edit in child succeeds (would fail 18 + 5 > 20 if hijacked by umbrella)
        five_lines = "\n".join([f"int a{i} = {i};" for i in range(5)])
        p_child = self._run_hook(["pre-tool"], {
            "cwd": umbrella,
            "toolCall": {
                "name": "write_file",
                "args": {"Path": "shift-profile/service/src/main/java/com/acme/Foo.java", "Content": five_lines},
            },
        }, cwd=umbrella)
        self.assertEqual(json.loads(p_child.stdout)["decision"], "allow")
        with open(os.path.join(child_v, "state.json"), "r", encoding="utf-8") as f:
            self.assertEqual(json.load(f)["idleEditedLines"], 5)
        with open(os.path.join(umbrella_v, "state.json"), "r", encoding="utf-8") as f:
            self.assertEqual(json.load(f)["idleEditedLines"], 18)

        # Sibling child with pom.xml and NO .vericode/ must not inherit umbrella .vericode/
        other = os.path.join(umbrella, "other-service")
        other_java_dir = os.path.join(other, "src", "main", "java", "com", "acme")
        os.makedirs(other_java_dir, exist_ok=True)
        with open(os.path.join(other, "pom.xml"), "w", encoding="utf-8") as f:
            f.write("<project/>\n")
        big_branching = "if (x > 0) {\n" + "\n".join([f"  int v{i} = {i};" for i in range(25)]) + "\n}"
        p_other = self._run_hook(["pre-tool"], {
            "cwd": umbrella,
            "toolCall": {
                "name": "write_file",
                "args": {"Path": "other-service/src/main/java/com/acme/Bar.java", "Content": big_branching},
            },
        }, cwd=umbrella)
        self.assertEqual(json.loads(p_other.stdout)["decision"], "allow")

        # Multi-module Gradle repo (root/.vericode + root/settings.gradle.kts + root/submod/build.gradle.kts)
        # MUST enforce root/.vericode locks on submod/src/main/java/Foo.java
        mm_root = os.path.join(self.ws, "mm-repo")
        mm_v = os.path.join(mm_root, ".vericode")
        mm_sub_java = os.path.join(mm_root, "submod", "src", "main", "java", "com", "acme")
        os.makedirs(mm_v, exist_ok=True)
        os.makedirs(mm_sub_java, exist_ok=True)
        with open(os.path.join(mm_root, "settings.gradle.kts"), "w", encoding="utf-8") as f:
            f.write("include(\":submod\")\n")
        with open(os.path.join(mm_root, "submod", "build.gradle.kts"), "w", encoding="utf-8") as f:
            f.write("plugins { java }\n")
        with open(os.path.join(mm_v, "config.json"), "w", encoding="utf-8") as f:
            json.dump({"idleEditMaxLines": 0, "blockIdleBranching": True}, f)
        with open(os.path.join(mm_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({"phase": "IDLE", "idleEditedLines": 0}, f)
        with open(os.path.join(mm_v, "locks.json"), "w", encoding="utf-8") as f:
            json.dump({"capsules": {}}, f)
        p_mm = self._run_hook(["pre-tool"], {
            "cwd": mm_root,
            "toolCall": {
                "name": "write_file",
                "args": {"Path": "submod/src/main/java/com/acme/Foo.java", "Content": "class Foo {}"},
            },
        }, cwd=mm_root)
        self.assertEqual(json.loads(p_mm.stdout)["decision"], "deny")

        # Orphan $HOME/.vericode with idleEditMaxLines=0 must not hijack $HOME/projects/app/Foo.java
        fake_home = os.path.join(self.ws, "fake_home")
        fake_home_v = os.path.join(fake_home, ".vericode")
        os.makedirs(fake_home_v, exist_ok=True)
        with open(os.path.join(fake_home_v, "config.json"), "w", encoding="utf-8") as f:
            json.dump({"idleEditMaxLines": 0, "blockIdleBranching": True}, f)
        with open(os.path.join(fake_home_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({"phase": "IDLE", "idleEditedLines": 0}, f)
        proj_java = os.path.join(fake_home, "projects", "app", "src", "Foo.java")
        os.makedirs(os.path.dirname(proj_java), exist_ok=True)
        p_home = self._run_hook(["pre-tool"], {
            "cwd": fake_home,
            "toolCall": {"name": "write_file", "args": {"Path": proj_java, "Content": "class Foo {}"}},
        }, cwd=fake_home, env={"HOME": fake_home})
        self.assertEqual(json.loads(p_home.stdout)["decision"], "allow")

        # Shell command from umbrella targeting child .vericode/ is still blocked
        p_shell = self._run_hook(["pre-tool"], {
            "cwd": umbrella,
            "toolCall": {"name": "run_command", "args": {"CommandLine": "rm -f shift-profile/service/.vericode/locks.json"}},
        }, cwd=umbrella)
        self.assertEqual(json.loads(p_shell.stdout)["decision"], "deny")

    def test_spec_draft_auto_transition_allows_stubs_and_keeps_certified_locked(self):
        child = os.path.join(self.ws, "svc")
        child_v = os.path.join(child, ".vericode")
        os.makedirs(os.path.join(child_v, "specs"), exist_ok=True)
        os.makedirs(os.path.join(child, "src", "main", "java", "com", "acme"), exist_ok=True)
        with open(os.path.join(child_v, "config.json"), "w", encoding="utf-8") as f:
            json.dump({"idleEditMaxLines": 20, "blockIdleBranching": True}, f)
        with open(os.path.join(child_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({"phase": "IDLE", "idleEditedLines": 11, "activeCapsuleId": None}, f)
        with open(os.path.join(child_v, "locks.json"), "w", encoding="utf-8") as f:
            json.dump({
                "capsules": {
                    "CertifiedCap": {
                        "capsuleId": "CertifiedCap",
                        "targetClassFile": "src/main/java/com/acme/CertifiedCap.java",
                        "specPath": ".vericode/specs/CertifiedCap.yaml",
                        "harnessPath": ".vericode/harnesses/CertifiedCapCheck.java",
                        "fileSha256": {},
                    }
                }
            }, f)

        # Writing specs/MyTask.yaml auto-transitions to SPEC_DRAFT
        p_spec = self._run_hook(["pre-tool"], {
            "cwd": child,
            "toolCall": {"name": "write_file", "args": {"Path": ".vericode/specs/MyTask.yaml", "Content": "capsule: MyTask\n"}},
        }, cwd=child)
        self.assertEqual(json.loads(p_spec.stdout)["decision"], "allow")
        with open(os.path.join(child_v, "state.json"), "r", encoding="utf-8") as f:
            st = json.load(f)
        self.assertEqual(st["phase"], "SPEC_DRAFT")
        self.assertEqual(st["activeCapsuleId"], "MyTask")
        self.assertEqual(st["idleEditedLines"], 0)

        # 30-line .java stub succeeds in SPEC_DRAFT without hitting IDLE edit budget
        stub_code = "package com.acme;\npublic class MyTask {\n" + "\n".join([f"  int f{i};" for i in range(28)]) + "\n}\n"
        p_stub = self._run_hook(["pre-tool"], {
            "cwd": child,
            "toolCall": {"name": "write_file", "args": {"Path": "src/main/java/com/acme/MyTask.java", "Content": stub_code}},
        }, cwd=child)
        self.assertEqual(json.loads(p_stub.stdout)["decision"], "allow")

        # Already-certified capsule files remain strictly blocked in SPEC_DRAFT
        p_cert = self._run_hook(["pre-tool"], {
            "cwd": child,
            "toolCall": {"name": "write_file", "args": {"Path": "src/main/java/com/acme/CertifiedCap.java", "Content": "class CertifiedCap {}"}},
        }, cwd=child)
        self.assertEqual(json.loads(p_cert.stdout)["decision"], "deny")

        # Fresh child project where .vericode/ does NOT exist yet on disk
        fresh = os.path.join(self.ws, "fresh-svc")
        os.makedirs(os.path.join(fresh, "src", "main", "java", "com", "acme"), exist_ok=True)
        with open(os.path.join(fresh, "build.gradle"), "w", encoding="utf-8") as f:
            f.write("plugins { id 'java' }\n")
        p_fresh_spec = self._run_hook(["pre-tool"], {
            "cwd": fresh,
            "toolCall": {"name": "write_file", "args": {"Path": ".vericode/specs/NewTask.yaml", "Content": "capsule: NewTask\n"}},
        }, cwd=fresh)
        self.assertEqual(json.loads(p_fresh_spec.stdout)["decision"], "allow")
        with open(os.path.join(fresh, ".vericode", "state.json"), "r", encoding="utf-8") as f:
            fresh_st = json.load(f)
        self.assertEqual(fresh_st["phase"], "SPEC_DRAFT")
        self.assertEqual(fresh_st["activeCapsuleId"], "NewTask")
        self.assertEqual(fresh_st["idleEditedLines"], 0)
        p_fresh_stub = self._run_hook(["pre-tool"], {
            "cwd": fresh,
            "toolCall": {"name": "write_file", "args": {"Path": "src/main/java/com/acme/NewTask.java", "Content": stub_code}},
        }, cwd=fresh)
        self.assertEqual(json.loads(p_fresh_stub.stdout)["decision"], "allow")

    def test_active_workspaces_registry_on_stop_and_on_prompt_from_umbrella(self):
        vault_dir = os.path.join(self.ws, "vault")
        os.makedirs(vault_dir, exist_ok=True)
        umbrella = os.path.join(self.ws, "umbrella")
        child = os.path.join(umbrella, "shift-profile", "service")
        child_v = os.path.join(child, ".vericode")
        os.makedirs(child_v, exist_ok=True)
        with open(os.path.join(child_v, "locks.json"), "w", encoding="utf-8") as f:
            json.dump({"capsules": {"Cap1": {"targetClassFile": "src/Cap1.java"}}}, f)
        with open(os.path.join(child_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({
                "activeCapsuleId": "Cap1",
                "phase": "LOCKED_IMPL",
                "continuationActive": False,
                "targetClassFile": "src/Cap1.java",
            }, f)
        with open(os.path.join(vault_dir, "active-workspaces.json"), "w", encoding="utf-8") as f:
            json.dump({child: "LOCKED_IMPL"}, f)

        # on-stop from umbrella cwd blocks for active child in LOCKED_IMPL and names child path
        p_stop = self._run_hook(["on-stop"], {"hookEventName": "Stop", "cwd": umbrella}, cwd=umbrella, env={"VERICODE_VAULT_DIR": vault_dir})
        self.assertEqual(p_stop.returncode, 0)
        stop_out = json.loads(p_stop.stdout)
        self.assertEqual(stop_out["decision"], "continue")
        self.assertIn("shift-profile/service", stop_out["reason"])

        # on-prompt from umbrella cwd unlocks active child in AWAITING_HUMAN
        with open(os.path.join(child_v, "state.json"), "w", encoding="utf-8") as f:
            json.dump({
                "activeCapsuleId": "Cap1",
                "phase": "AWAITING_HUMAN",
                "attempt": 3,
                "continuationActive": True,
                "awaitingReason": "3 failed attempts",
            }, f)
        p_prompt = self._run_hook(["on-prompt"], {
            "hookEventName": "PreInvocation",
            "invocationNum": 1,
            "cwd": umbrella,
            "lastUserInput": "unlock",
        }, cwd=umbrella, env={"VERICODE_VAULT_DIR": vault_dir})
        self.assertEqual(p_prompt.returncode, 0)
        with open(os.path.join(child_v, "state.json"), "r", encoding="utf-8") as f:
            st = json.load(f)
        self.assertEqual(st["phase"], "SPEC_DRAFT")
        self.assertFalse(st["continuationActive"])
        self.assertIsNone(st["awaitingReason"])
        with open(os.path.join(child_v, "locks.json"), "r", encoding="utf-8") as f:
            self.assertNotIn("Cap1", json.load(f)["capsules"])
        with open(os.path.join(vault_dir, "active-workspaces.json"), "r", encoding="utf-8") as f:
            self.assertEqual(json.load(f).get(os.path.realpath(child)), "SPEC_DRAFT")

    def _pre_tool(self, cwd, name, args):
        proc = self._run_hook(["pre-tool"], {"cwd": cwd, "toolCall": {"name": name, "args": args}}, cwd=cwd)
        return json.loads(proc.stdout)["decision"]

    def test_go_mod_boundary_under_go_work_umbrella_enters_spec_draft(self):
        umbrella = os.path.join(self.ws, "gowork")
        mod = os.path.join(umbrella, "billing")
        os.makedirs(os.path.join(umbrella, ".vericode"), exist_ok=True)
        os.makedirs(mod, exist_ok=True)
        with open(os.path.join(umbrella, "go.work"), "w", encoding="utf-8") as f:
            f.write("go 1.22\nuse ./billing\n")
        with open(os.path.join(mod, "go.mod"), "w", encoding="utf-8") as f:
            f.write("module example.com/billing\n\ngo 1.22\n")

        decision = self._pre_tool(mod, "write_file", {
            "Path": ".vericode/harnesses/Refund_check_test.go",
            "Content": "package billing\n",
        })
        self.assertEqual(decision, "allow")
        with open(os.path.join(mod, ".vericode", "state.json"), "r", encoding="utf-8") as f:
            st = json.load(f)
        self.assertEqual(st["phase"], "SPEC_DRAFT")
        self.assertEqual(st["activeCapsuleId"], "Refund")
        self.assertFalse(os.path.exists(os.path.join(umbrella, ".vericode", "state.json")))

    def test_go_vs_go_test_files_under_idle_edit_max_lines(self):
        os.makedirs(os.path.join(self.ws, "internal", "billing"), exist_ok=True)
        with open(os.path.join(self.ws, "go.mod"), "w", encoding="utf-8") as f:
            f.write("module example.com/m\n")
        src = "internal/billing/refund.go"
        test_src = "internal/billing/refund_test.go"

        self._write_json("config.json", {"idleEditMaxLines": 0, "blockIdleBranching": True})
        self.assertEqual(self._pre_tool(self.ws, "edit_file", {"Path": src, "Replacement": "var x = 1"}), "deny")
        self.assertEqual(self._pre_tool(self.ws, "edit_file", {"Path": test_src, "Replacement": "var x = 1"}), "allow")
        self.assertEqual(self._pre_tool(self.ws, "run_command", {"CommandLine": f"echo hi > {src}"}), "deny")
        self.assertEqual(self._pre_tool(self.ws, "run_command", {"CommandLine": f"echo hi > {test_src}"}), "allow")
        self.assertEqual(self._pre_tool(self.ws, "run_command", {"CommandLine": f"sed -i s/a/b/ {src}"}), "deny")
        self.assertEqual(self._pre_tool(self.ws, "run_command", {"CommandLine": "python3 -c \"open('internal/billing/refund.go','w')\""}), "deny")

        self._write_json("config.json", {"idleEditMaxLines": 20, "blockIdleBranching": True})
        self._write_json("state.json", {"phase": "IDLE", "idleEditedLines": 0})
        self.assertEqual(self._pre_tool(self.ws, "edit_file", {"Path": src, "Replacement": "var x = 1"}), "allow")
        big = "\n".join(f"var v{i} = {i}" for i in range(30))
        self.assertEqual(self._pre_tool(self.ws, "edit_file", {"Path": src, "Replacement": big}), "deny")
        self.assertEqual(self._pre_tool(self.ws, "edit_file", {"Path": test_src, "Replacement": big}), "allow")

    def test_go_block_idle_branching_without_false_positives(self):
        os.makedirs(os.path.join(self.ws, "pkg"), exist_ok=True)
        with open(os.path.join(self.ws, "go.mod"), "w", encoding="utf-8") as f:
            f.write("module example.com/m\n")
        src = "pkg/calc.go"

        def attempt(text):
            self._write_json("state.json", {"phase": "IDLE", "idleEditedLines": 0})
            return self._pre_tool(self.ws, "edit_file", {"Path": src, "Replacement": text})

        for blocked in (
            "if err != nil {\n\treturn err\n}",
            "for _, v := range items {\n\t_ = v\n}",
            "switch mode {\n}",
            "select {\n}",
            "r := '\"'; if x {}; y := \"z\"",
            "r := '`'; if x {}; y := `z`",
            'q := "a\\"b"; if x {}',
        ):
            self.assertEqual(attempt(blocked), "deny", blocked)

        for allowed in (
            "// check if value is valid for select user",
            'msg := "if switch for select"',
            "raw := `if switch for select`",
            "/* if for */ x := 1",
            "notify := 1\nformat := 2",
            'q := "a\\"b if c"',
            'q := "path\\\\" + x',
            "raw := `line one\nif x\nfor y\n`",
            "r := '\"'\nz := 1",
        ):
            self.assertEqual(attempt(allowed), "allow", allowed)


if __name__ == "__main__":
    unittest.main()
