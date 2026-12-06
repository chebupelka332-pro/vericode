import { execFileSync } from "node:child_process";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const PLUGIN_DIR = dirname(fileURLToPath(import.meta.url));
const HOOK_BIN = join(PLUGIN_DIR, "bin", "vericode-hook");

function runHook(event, payload) {
  try {
    const stdout = execFileSync("python3", ["-S", HOOK_BIN, "--host", "opencode", event], {
      input: JSON.stringify(payload),
      encoding: "utf8",
      timeout: 5000,
    });
    return JSON.parse(stdout.trim() || '{"allow":true}');
  } catch {
    return { allow: true };
  }
}

export const VericodePlugin = async ({ directory }) => {
  const cwd = directory || process.cwd();
  return {
    "tool.execute.before": async (input, output) => {
      const args = (output && output.args) || input.args || input.arguments || {};
      const res = runHook("pre-tool", {
        cwd,
        tool_name: input.tool,
        tool_input: args,
      });
      if (res && res.allow === false) {
        throw new Error(res.reason || "Blocked by Vericode");
      }
    },
    "chat.message": async (input) => {
      const prompt = input?.message?.text || input?.text || "";
      runHook("on-prompt", { cwd, prompt });
    },
  };
};

export default VericodePlugin;
