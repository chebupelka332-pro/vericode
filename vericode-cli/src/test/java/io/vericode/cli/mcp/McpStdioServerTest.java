package io.vericode.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vericode.core.VericodeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpStdioServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private String run(String input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        VericodeEngine engine = new VericodeEngine(tmp.resolve("vault"), List.of());
        new McpStdioServer(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out, engine, tmp).run();
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void initializeEchoesSupportedVersionAndNotificationsProduceNoFrames() throws Exception {
        String output = run("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","method":"notifications/cancelled","params":{}}
                {"jsonrpc":"2.0","id":2,"method":"ping"}
                """);
        String[] lines = output.strip().split("\n");
        assertEquals(2, lines.length);
        JsonNode init = JSON.readTree(lines[0]);
        assertEquals("2025-03-26", init.at("/result/protocolVersion").asText());
        assertEquals("vericode", init.at("/result/serverInfo/name").asText());
        assertTrue(init.at("/result/capabilities/tools").isObject());
        assertTrue(JSON.readTree(lines[1]).at("/result").isObject());
    }

    @Test
    void unknownVersionFallsBack() throws Exception {
        String output = run("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999\"}}\n");
        assertEquals("2024-11-05", JSON.readTree(output.strip()).at("/result/protocolVersion").asText());
    }

    @Test
    void toolsListExposesSevenTools() throws Exception {
        String output = run("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n");
        JsonNode tools = JSON.readTree(output.strip()).at("/result/tools");
        assertEquals(7, tools.size());
        for (JsonNode tool : tools) {
            assertEquals("object", tool.at("/inputSchema/type").asText());
            assertTrue(tool.at("/inputSchema/properties").isObject());
            assertTrue(tool.at("/inputSchema/required").isArray());
        }
        assertEquals("query", tools.get(1).at("/inputSchema/required/0").asText());
    }

    @Test
    void toolErrorDoesNotCrashLoop() throws Exception {
        String output = run("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"vericode_verify","arguments":{}}}
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"nope","arguments":{}}}
                {"jsonrpc":"2.0","id":3,"method":"ping"}
                """);
        String[] lines = output.strip().split("\n");
        assertEquals(3, lines.length);
        assertTrue(JSON.readTree(lines[0]).at("/result/isError").asBoolean());
        assertTrue(JSON.readTree(lines[1]).at("/result/isError").asBoolean());
        assertEquals(3, JSON.readTree(lines[2]).get("id").asInt());
    }

    @Test
    void diffMatrixCallReturnsTextContent() throws Exception {
        String request = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"vericode_diff_matrix\",\"arguments\":"
                + "{\"scenarios\":[{\"id\":\"s1\",\"description\":\"d\",\"input\":{\"x\":1}}],"
                + "\"answersA\":\"[{\\\"scenarioId\\\":\\\"s1\\\",\\\"expectedOutput\\\":{\\\"r\\\":1}}]\","
                + "\"answersB\":[{\"scenarioId\":\"s1\",\"expectedOutput\":{\"r\":1}}]}}}\n";
        JsonNode response = JSON.readTree(run(request).strip());
        assertFalse(response.at("/result/isError").asBoolean(), response.toString());
        JsonNode payload = JSON.readTree(response.at("/result/content/0/text").asText());
        assertEquals(1, payload.get("totalScenarios").asInt());
    }

    @Test
    void contentLengthFramingIsMirrored() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}";
        String input = "Content-Length: " + body.length() + "\r\n\r\n" + body;
        String output = run(input);
        assertTrue(output.startsWith("Content-Length: "));
        String json = output.substring(output.indexOf("\r\n\r\n") + 4);
        assertEquals(7, JSON.readTree(json).get("id").asInt());
    }

    @Test
    void malformedContentLengthYieldsParseErrorAndLoopContinues() throws Exception {
        String output = run("Content-Length: abc\r\n\r\n{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n");
        assertTrue(output.contains("-32700"));
        assertTrue(output.contains("\"id\":1"));
    }
}
