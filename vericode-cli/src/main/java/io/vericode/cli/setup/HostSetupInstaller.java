package io.vericode.cli.setup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

public final class HostSetupInstaller {

    public static final List<String> HOSTS = List.of("claude", "codex", "opencode", "agy");

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final String HOOK_MARKER = "vericode-hook";
    private static final String PRE_TOOL_MATCHER = "Edit|Write|MultiEdit|Bash|NotebookEdit|apply_patch";

    private final Path bundleDir;

    public HostSetupInstaller(Path bundleDir) {
        this.bundleDir = bundleDir.toAbsolutePath().normalize();
        if (!Files.isRegularFile(this.bundleDir.resolve("bin/vericode"))) {
            throw new IllegalArgumentException("Not a Vericode plugin bundle (bin/vericode missing): " + this.bundleDir);
        }
    }

    public static Path locateBundle(String explicitDir) {
        List<Path> candidates = new ArrayList<>();
        if (explicitDir != null && !explicitDir.isBlank()) {
            candidates.add(Path.of(explicitDir));
        }
        String env = System.getenv("VERICODE_HOME");
        if (env != null && !env.isBlank()) {
            candidates.add(Path.of(env));
        }
        try {
            Path jar = Path.of(HostSetupInstaller.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path jarDir = jar.toAbsolutePath().getParent();
            if (jarDir != null) {
                candidates.add(jarDir.resolve("../../.."));
                candidates.add(jarDir.resolve(".."));
            }
        } catch (URISyntaxException | RuntimeException ignored) {
        }
        candidates.add(Path.of("").toAbsolutePath());
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized.resolve("bin/vericode"))) {
                return normalized;
            }
        }
        throw new IllegalStateException("Cannot locate Vericode bundle; pass --bundle-dir or set VERICODE_HOME");
    }

    public List<String> install(String host, Path homeDir, Path projectDir) {
        List<String> actions = new ArrayList<>();
        if (host.equals("all")) {
            for (String h : HOSTS) {
                actions.addAll(install(h, homeDir, projectDir));
            }
            return actions;
        }
        switch (host) {
            case "claude" -> installClaude(homeDir, projectDir, actions);
            case "codex" -> installCodex(homeDir, actions);
            case "opencode" -> installOpencode(homeDir, projectDir, actions);
            case "agy" -> installAgy(homeDir, actions);
            default -> throw new IllegalArgumentException("Unknown host: " + host + " (expected claude|codex|opencode|agy|all)");
        }
        return actions;
    }

    private String vericodeBin() {
        return bundleDir.resolve("bin/vericode").toString();
    }

    private String hookCommand(String host, String event) {
        return shellQuote(bundleDir.resolve("bin/vericode-hook").toString()) + " --host " + host + " " + event;
    }

    private static String shellQuote(String path) {
        if (path.matches("[A-Za-z0-9_@%+=:,./-]+")) {
            return path;
        }
        return "'" + path.replace("'", "'\\''") + "'";
    }

    private void installClaude(Path homeDir, Path projectDir, List<String> actions) {
        Path mcpFile;
        Path settingsFile;
        if (projectDir != null) {
            mcpFile = projectDir.resolve(".mcp.json");
            settingsFile = projectDir.resolve(".claude/settings.json");
        } else {
            mcpFile = homeDir.resolve(".claude.json");
            settingsFile = homeDir.resolve(".claude/settings.json");
        }
        ObjectNode mcp = readObject(mcpFile);
        ObjectNode server = object(mcp, "mcpServers").putObject("vericode");
        server.put("command", vericodeBin());
        server.putArray("args").add("mcp");
        write(mcpFile, mcp);
        actions.add("claude: MCP server -> " + mcpFile);

        ObjectNode settings = readObject(settingsFile);
        mergeHooks(settings, "claude");
        write(settingsFile, settings);
        actions.add("claude: hooks -> " + settingsFile);
    }

    private void installCodex(Path homeDir, List<String> actions) {
        Path configFile = homeDir.resolve(".codex/config.toml");
        String existing = readString(configFile);
        write(configFile, mergeCodexToml(existing));
        actions.add("codex: MCP server -> " + configFile);

        Path hooksFile = homeDir.resolve(".codex/hooks.json");
        ObjectNode hooks = readObject(hooksFile);
        mergeHooks(hooks, "codex");
        write(hooksFile, hooks);
        actions.add("codex: hooks -> " + hooksFile);
    }

    private void installOpencode(Path homeDir, Path projectDir, List<String> actions) {
        Path file = projectDir != null
                ? projectDir.resolve("opencode.json")
                : homeDir.resolve(".config/opencode/opencode.json");
        ObjectNode root = readObject(file);
        if (!root.has("$schema")) {
            root.put("$schema", "https://opencode.ai/config.json");
        }
        ObjectNode server = object(root, "mcp").putObject("vericode");
        server.put("type", "local");
        server.putArray("command").add(vericodeBin()).add("mcp");
        server.put("enabled", true);

        String pluginPath = bundleDir.resolve("index.js").toString();
        JsonNode existingPlugin = root.get("plugin");
        if (existingPlugin != null && existingPlugin.isObject()) {
            ((ObjectNode) existingPlugin).putObject("vericode").put("enabled", true);
        } else {
            ArrayNode plugins = existingPlugin != null && existingPlugin.isArray()
                    ? (ArrayNode) existingPlugin
                    : root.putArray("plugin");
            boolean present = false;
            for (JsonNode p : plugins) {
                if (p.asText().equals(pluginPath)) {
                    present = true;
                }
            }
            if (!present) {
                plugins.add(pluginPath);
            }
        }
        write(file, root);
        actions.add("opencode: MCP server and plugin -> " + file);
    }

    private void installAgy(Path homeDir, List<String> actions) {
        Path target = homeDir.resolve(".gemini/config/plugins/vericode");
        try {
            Files.createDirectories(target);
            copyIfExists(bundleDir.resolve("plugin.json"), target.resolve("plugin.json"));
            copyIfExists(bundleDir.resolve("AGENTS.md"), target.resolve("rules/AGENTS.md"));
            Path skills = bundleDir.resolve("skills");
            if (Files.isDirectory(skills)) {
                copyTree(skills, target.resolve("skills"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ObjectNode mcp = JSON.createObjectNode();
        ObjectNode server = mcp.putObject("mcpServers").putObject("vericode");
        server.put("command", vericodeBin());
        server.putArray("args").add("mcp");
        write(target.resolve("mcp_config.json"), mcp);

        ObjectNode hooks = JSON.createObjectNode();
        ObjectNode hookRoot = hooks.putObject("hooks");
        hookRoot.putArray("PreToolUse").add(nestedHook("agy", "pre-tool", ".*"));
        hookRoot.putArray("Stop").add(flatHook("agy", "on-stop"));
        hookRoot.putArray("PreInvocation").add(flatHook("agy", "on-prompt"));
        write(target.resolve("hooks.json"), hooks);
        actions.add("agy: plugin -> " + target);
    }

    private void mergeHooks(ObjectNode root, String host) {
        ObjectNode hooks = object(root, "hooks");
        upsertHook(hooks, "PreToolUse", nestedHook(host, "pre-tool", PRE_TOOL_MATCHER));
        upsertHook(hooks, "Stop", nestedHook(host, "on-stop", null));
        upsertHook(hooks, "UserPromptSubmit", nestedHook(host, "on-prompt", null));
    }

    private ObjectNode nestedHook(String host, String event, String matcher) {
        ObjectNode entry = JSON.createObjectNode();
        if (matcher != null) {
            entry.put("matcher", matcher);
        }
        entry.putArray("hooks").add(flatHook(host, event));
        return entry;
    }

    private ObjectNode flatHook(String host, String event) {
        ObjectNode hook = JSON.createObjectNode();
        hook.put("type", "command");
        hook.put("command", hookCommand(host, event));
        hook.put("timeout", 5);
        return hook;
    }

    private static void upsertHook(ObjectNode hooks, String event, ObjectNode entry) {
        ArrayNode current = hooks.get(event) instanceof ArrayNode a ? a : JSON.createArrayNode();
        ArrayNode kept = JSON.createArrayNode();
        for (JsonNode node : current) {
            if (!node.toString().contains(HOOK_MARKER)) {
                kept.add(node);
            }
        }
        kept.add(entry);
        hooks.set(event, kept);
    }

    String mergeCodexToml(String existing) {
        String block = "[mcp_servers.vericode]\n"
                + "command = " + tomlString(vericodeBin()) + "\n"
                + "args = [\"mcp\"]\n"
                + "startup_timeout_sec = 15\n";
        List<String> kept = new ArrayList<>();
        boolean skipping = false;
        boolean featuresSeen = false;
        boolean inFeatures = false;
        boolean hooksFlagSeen = false;
        for (String line : existing.split("\\R", -1)) {
            String trimmed = line.strip();
            if (trimmed.startsWith("[")) {
                if (inFeatures && !hooksFlagSeen) {
                    appendUnderSection(kept, "hooks = true");
                    hooksFlagSeen = true;
                }
                skipping = trimmed.equals("[mcp_servers.vericode]") || trimmed.startsWith("[mcp_servers.vericode.");
                inFeatures = trimmed.equals("[features]");
                if (inFeatures) {
                    featuresSeen = true;
                }
            }
            if (skipping) {
                continue;
            }
            if (inFeatures && trimmed.matches("^hooks\\s*=.*")) {
                hooksFlagSeen = true;
                kept.add("hooks = true");
                continue;
            }
            kept.add(line);
        }
        if (inFeatures && !hooksFlagSeen) {
            appendUnderSection(kept, "hooks = true");
        }
        String body = String.join("\n", kept).stripTrailing();
        StringBuilder out = new StringBuilder(body);
        if (!body.isEmpty()) {
            out.append("\n\n");
        }
        out.append(block);
        if (!featuresSeen) {
            out.append("\n[features]\nhooks = true\n");
        }
        return out.toString();
    }

    private static void appendUnderSection(List<String> lines, String entry) {
        int insertAt = lines.size();
        while (insertAt > 0 && lines.get(insertAt - 1).isBlank()) {
            insertAt--;
        }
        lines.add(insertAt, entry);
    }

    private static String tomlString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static ObjectNode object(ObjectNode parent, String field) {
        if (parent.get(field) instanceof ObjectNode o) {
            return o;
        }
        return parent.putObject(field);
    }

    private static ObjectNode readObject(Path file) {
        if (!Files.isRegularFile(file)) {
            return JSON.createObjectNode();
        }
        try {
            String text = Files.readString(file);
            if (text.isBlank()) {
                return JSON.createObjectNode();
            }
            JsonNode node = JSON.readTree(text);
            if (!(node instanceof ObjectNode obj)) {
                throw new IllegalStateException("Expected JSON object in " + file);
            }
            return obj;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    private static String readString(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file) : "";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, JsonNode node) {
        try {
            write(file, JSON.writeValueAsString(node) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }

    private static void copyIfExists(Path source, Path target) throws IOException {
        if (Files.isRegularFile(source)) {
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path dest = target.resolve(source.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
