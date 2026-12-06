package io.vericode.cli.setup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostSetupInstallerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    Path bundle;
    Path home;
    HostSetupInstaller installer;

    @BeforeEach
    void setUp() throws Exception {
        bundle = tmp.resolve("bundle");
        home = tmp.resolve("home");
        Files.createDirectories(bundle.resolve("bin"));
        Files.createDirectories(bundle.resolve("skills/vericode-task"));
        Files.writeString(bundle.resolve("bin/vericode"), "#!/bin/sh\n");
        Files.writeString(bundle.resolve("bin/vericode-hook"), "#!/usr/bin/env python3\n");
        Files.writeString(bundle.resolve("skills/vericode-task/SKILL.md"), "skill");
        Files.writeString(bundle.resolve("AGENTS.md"), "agents");
        Files.writeString(bundle.resolve("plugin.json"), "{}");
        installer = new HostSetupInstaller(bundle);
    }

    @Test
    void claudeProjectMergesPreservingKeysAndIsIdempotent() throws Exception {
        Path project = tmp.resolve("proj");
        Files.createDirectories(project);
        Files.writeString(project.resolve(".mcp.json"), "{\"mcpServers\":{\"other\":{\"command\":\"x\"}},\"keep\":1}");
        installer.install("claude", home, project);
        installer.install("claude", home, project);
        JsonNode mcp = JSON.readTree(project.resolve(".mcp.json").toFile());
        assertEquals(1, mcp.get("keep").asInt());
        assertEquals("x", mcp.at("/mcpServers/other/command").asText());
        assertEquals(bundle.resolve("bin/vericode").toString(), mcp.at("/mcpServers/vericode/command").asText());
        assertEquals("mcp", mcp.at("/mcpServers/vericode/args/0").asText());
        JsonNode settings = JSON.readTree(project.resolve(".claude/settings.json").toFile());
        assertEquals(1, settings.at("/hooks/PreToolUse").size());
        assertEquals("Edit|Write|MultiEdit|Bash|NotebookEdit|apply_patch", settings.at("/hooks/PreToolUse/0/matcher").asText());
        assertEquals(1, settings.at("/hooks/Stop").size());
        assertEquals(1, settings.at("/hooks/UserPromptSubmit").size());
        assertTrue(settings.at("/hooks/Stop/0/hooks/0/command").asText().contains("vericode-hook --host claude on-stop"));
    }

    @Test
    void codexTomlIsUpdatedWithoutCorruption() throws Exception {
        Path config = home.resolve(".codex/config.toml");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "model = \"x\"\n\n[mcp_servers.vericode]\ncommand = \"old\"\n\n[mcp_servers.other]\ncommand = \"o\"\n\n[features]\nfoo = true\n");
        installer.install("codex", home, null);
        installer.install("codex", home, null);
        String toml = Files.readString(config);
        assertEquals(1, toml.split("\\[mcp_servers.vericode\\]", -1).length - 1);
        assertTrue(toml.contains("model = \"x\""));
        assertTrue(toml.contains("[mcp_servers.other]\ncommand = \"o\""));
        assertTrue(toml.contains("command = \"" + bundle.resolve("bin/vericode") + "\""));
        assertTrue(!toml.contains("\"old\""));
        assertEquals(1, toml.split("hooks = true", -1).length - 1);
        assertTrue(toml.contains("[features]\nfoo = true\nhooks = true"));
        assertTrue(Files.isRegularFile(home.resolve(".codex/hooks.json")));
        JsonNode codexHooks = JSON.readTree(home.resolve(".codex/hooks.json").toFile());
        assertEquals("Edit|Write|MultiEdit|Bash|NotebookEdit|apply_patch", codexHooks.at("/hooks/PreToolUse/0/matcher").asText());
    }

    @Test
    void codexAddsMissingFeaturesSectionAndAppendsUnderExistingSection() throws Exception {
        installer.install("codex", home, null);
        String freshToml = Files.readString(home.resolve(".codex/config.toml"));
        assertTrue(freshToml.contains("[features]\nhooks = true"));

        Path otherHome = tmp.resolve("codex-other");
        Path config = otherHome.resolve(".codex/config.toml");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "[features]\nfoo = true\n\n[analytics]\nenabled = false\n");
        installer.install("codex", otherHome, null);
        installer.install("codex", otherHome, null);
        String updated = Files.readString(config);
        assertTrue(updated.contains("[features]\nfoo = true\nhooks = true\n\n[analytics]"));
        assertEquals(1, updated.split("hooks = true", -1).length - 1);
    }

    @Test
    void opencodeMergesMcpAndPlugin() throws Exception {
        Path file = home.resolve(".config/opencode/opencode.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"theme\":\"dark\",\"plugin\":[\"a\"]}");
        installer.install("opencode", home, null);
        installer.install("opencode", home, null);
        JsonNode json = JSON.readTree(file.toFile());
        assertEquals("dark", json.get("theme").asText());
        assertEquals("local", json.at("/mcp/vericode/type").asText());
        assertEquals("mcp", json.at("/mcp/vericode/command/1").asText());
        assertTrue(json.at("/mcp/vericode/enabled").asBoolean());
        assertEquals(2, json.get("plugin").size());
    }

    @Test
    void opencodePreservesObjectPluginNodeWithoutClassCast() throws Exception {
        Path file = home.resolve(".config/opencode/opencode.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"plugin\":{\"other\":{\"enabled\":true}}}");
        installer.install("opencode", home, null);
        installer.install("opencode", home, null);
        JsonNode json = JSON.readTree(file.toFile());
        assertTrue(json.get("plugin").isObject());
        assertTrue(json.at("/plugin/other/enabled").asBoolean());
        assertTrue(json.at("/plugin/vericode/enabled").asBoolean());
    }

    @Test
    void agyInstallsPluginDirectory() throws Exception {
        installer.install("agy", home, null);
        Path target = home.resolve(".gemini/config/plugins/vericode");
        assertTrue(Files.isRegularFile(target.resolve("plugin.json")));
        assertTrue(Files.isRegularFile(target.resolve("rules/AGENTS.md")));
        assertTrue(Files.isRegularFile(target.resolve("skills/vericode-task/SKILL.md")));
        JsonNode mcp = JSON.readTree(target.resolve("mcp_config.json").toFile());
        assertEquals(bundle.resolve("bin/vericode").toString(), mcp.at("/mcpServers/vericode/command").asText());
        JsonNode hooks = JSON.readTree(target.resolve("hooks.json").toFile());
        assertTrue(hooks.at("/hooks/Stop/0/command").asText().endsWith("--host agy on-stop"));
        assertTrue(hooks.at("/hooks/PreInvocation/0/command").asText().endsWith("--host agy on-prompt"));
        assertTrue(hooks.at("/hooks/PreToolUse/0/hooks/0/command").asText().startsWith(bundle.resolve("bin/vericode-hook").toString()));
    }

    @Test
    void allInstallsEveryHost() {
        installer.install("all", home, null);
        assertTrue(Files.isRegularFile(home.resolve(".claude.json")));
        assertTrue(Files.isRegularFile(home.resolve(".codex/config.toml")));
        assertTrue(Files.isRegularFile(home.resolve(".config/opencode/opencode.json")));
        assertTrue(Files.isDirectory(home.resolve(".gemini/config/plugins/vericode")));
    }

    @Test
    void hookPathWithSpacesIsQuoted() throws Exception {
        Path spaced = tmp.resolve("my bundle");
        Files.createDirectories(spaced.resolve("bin"));
        Files.writeString(spaced.resolve("bin/vericode"), "#!/bin/sh\n");
        new HostSetupInstaller(spaced).install("claude", home, null);
        JsonNode settings = JSON.readTree(home.resolve(".claude/settings.json").toFile());
        assertTrue(settings.at("/hooks/Stop/0/hooks/0/command").asText().startsWith("'" + spaced.resolve("bin/vericode-hook")));
    }
}
