package io.vericode.cli.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vericode.core.VericodeEngine;
import io.vericode.spi.model.MatrixModels.FormalizerAnswer;
import io.vericode.spi.model.MatrixModels.ScenarioVector;
import io.vericode.spi.model.PassportYamlIO;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

public final class McpStdioServer {

    private static final ObjectMapper JSON = PassportYamlIO.jsonMapper();
    private static final Set<String> SUPPORTED_VERSIONS = Set.of("2024-11-05", "2025-03-26");
    private static final String CONTENT_LENGTH = "content-length:";

    private final InputStream in;
    private final OutputStream out;
    private final VericodeEngine engine;
    private final Path defaultWorkspaceRoot;

    public McpStdioServer(InputStream in, OutputStream mcpOut, VericodeEngine engine, Path defaultWorkspaceRoot) {
        this.in = new BufferedInputStream(in);
        this.out = mcpOut;
        this.engine = engine;
        this.defaultWorkspaceRoot = defaultWorkspaceRoot;
    }

    public void run() throws IOException {
        while (true) {
            byte[] line = readLine();
            if (line == null) {
                return;
            }
            String text = new String(line, StandardCharsets.UTF_8).strip();
            if (text.isEmpty()) {
                continue;
            }
            String body;
            boolean framed = false;
            if (text.toLowerCase().startsWith(CONTENT_LENGTH)) {
                int length;
                try {
                    length = Integer.parseInt(text.substring(CONTENT_LENGTH.length()).strip());
                } catch (NumberFormatException e) {
                    length = -1;
                }
                if (length < 0) {
                    skipHeaders();
                    write(error(null, -32700, "Parse error: invalid Content-Length"), true);
                    continue;
                }
                if (!skipHeaders()) {
                    return;
                }
                byte[] payload = in.readNBytes(length);
                if (payload.length < length) {
                    return;
                }
                body = new String(payload, StandardCharsets.UTF_8);
                framed = true;
            } else {
                body = text;
            }
            JsonNode response = handleMessage(body);
            if (response != null) {
                write(response, framed);
            }
        }
    }

    JsonNode handleMessage(String body) {
        JsonNode request;
        try {
            request = JSON.readTree(body);
        } catch (IOException e) {
            return error(null, -32700, "Parse error: " + e.getMessage());
        }
        if (request == null || !request.isObject()) {
            return error(null, -32600, "Invalid Request");
        }
        JsonNode id = request.get("id");
        boolean notification = id == null || id.isNull();
        String method = request.path("method").asText("");
        JsonNode params = request.path("params");
        try {
            JsonNode result = switch (method) {
                case "initialize" -> initialize(params);
                case "ping" -> JSON.createObjectNode();
                case "tools/list" -> toolsList();
                case "tools/call" -> toolsCall(params);
                default -> null;
            };
            if (notification) {
                return null;
            }
            if (result == null) {
                return error(id, -32601, "Method not found: " + method);
            }
            ObjectNode response = JSON.createObjectNode();
            response.put("jsonrpc", "2.0");
            response.set("id", id);
            response.set("result", result);
            return response;
        } catch (RuntimeException e) {
            return notification ? null : error(id, -32603, String.valueOf(e.getMessage()));
        }
    }

    private JsonNode initialize(JsonNode params) {
        String requested = params.path("protocolVersion").asText("");
        ObjectNode result = JSON.createObjectNode();
        result.put("protocolVersion", SUPPORTED_VERSIONS.contains(requested) ? requested : "2024-11-05");
        result.putObject("capabilities").putObject("tools");
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", "vericode");
        info.put("version", "0.2.0");
        return result;
    }

    private JsonNode toolsList() {
        ArrayNode tools = JSON.createArrayNode();
        tools.add(tool("vericode_status", "Report project mode, task phase, index and capsule counts.",
                schema(List.of(), prop("workspaceRoot", "string", "Workspace root directory"))));
        tools.add(tool("vericode_slice", "Return a token-bounded semantic slice of the code graph for a query.",
                schema(List.of("query"),
                        prop("query", "string", "Class, method or symbol query"),
                        prop("depth", "integer", "Graph traversal depth"),
                        prop("maxTokens", "integer", "Maximum tokens in the slice"),
                        prop("workspaceRoot", "string", "Workspace root directory"))));
        tools.add(tool("vericode_diff_matrix", "Diff two formalizer answer sets over a scenario matrix.",
                schema(List.of("scenarios", "answersA", "answersB"),
                        prop("scenarios", "array", "ScenarioVector list (array or JSON string)"),
                        prop("answersA", "array", "FormalizerAnswer list A (array or JSON string)"),
                        prop("answersB", "array", "FormalizerAnswer list B (array or JSON string)"))));
        tools.add(tool("vericode_lock_spec", "Validate and lock a capsule specification.",
                schema(List.of("capsuleId"),
                        prop("capsuleId", "string", "Capsule identifier"),
                        prop("workspaceRoot", "string", "Workspace root directory"))));
        tools.add(tool("vericode_verify", "Run out-of-band verification gates for a locked capsule.",
                schema(List.of("capsuleId"),
                        prop("capsuleId", "string", "Capsule identifier"),
                        prop("workspaceRoot", "string", "Workspace root directory"))));
        tools.add(tool("vericode_wire_check", "Run wiring checks for a verified capsule.",
                schema(List.of("capsuleId"),
                        prop("capsuleId", "string", "Capsule identifier"),
                        prop("workspaceRoot", "string", "Workspace root directory"))));
        tools.add(tool("vericode_request_unlock", "Request a human unlock of a locked capsule.",
                schema(List.of("capsuleId", "reason"),
                        prop("capsuleId", "string", "Capsule identifier"),
                        prop("reason", "string", "Why the spec or port must change"),
                        prop("workspaceRoot", "string", "Workspace root directory"))));
        ObjectNode result = JSON.createObjectNode();
        result.set("tools", tools);
        return result;
    }

    private JsonNode toolsCall(JsonNode params) {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        if (!args.isObject()) {
            args = JSON.createObjectNode();
        }
        try {
            Object value = invoke(name, args);
            return toolResult(JSON.writeValueAsString(value), false);
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return toolResult(message, true);
        }
    }

    private Object invoke(String name, JsonNode args) throws IOException {
        return switch (name) {
            case "vericode_status" -> engine.status(workspace(args));
            case "vericode_slice" -> engine.slice(
                    workspace(args),
                    required(args, "query"),
                    args.path("depth").asInt(2),
                    args.path("maxTokens").asInt(2500));
            case "vericode_diff_matrix" -> engine.diffMatrix(
                    readList(args, "scenarios", new TypeReference<List<ScenarioVector>>() { }),
                    readList(args, "answersA", new TypeReference<List<FormalizerAnswer>>() { }),
                    readList(args, "answersB", new TypeReference<List<FormalizerAnswer>>() { }));
            case "vericode_lock_spec" -> engine.lockSpec(workspace(args), required(args, "capsuleId"));
            case "vericode_verify" -> engine.verify(workspace(args), required(args, "capsuleId"));
            case "vericode_wire_check" -> engine.wireCheck(workspace(args), required(args, "capsuleId"));
            case "vericode_request_unlock" -> engine.requestUnlock(
                    workspace(args), required(args, "capsuleId"), required(args, "reason"));
            default -> throw new IllegalArgumentException("Unknown tool: " + name);
        };
    }

    private Path workspace(JsonNode args) {
        String root = args.path("workspaceRoot").asText("");
        if (root.isBlank()) {
            return defaultWorkspaceRoot;
        }
        Path candidate = Path.of(root);
        return candidate.isAbsolute() ? candidate.normalize() : defaultWorkspaceRoot.resolve(candidate).normalize();
    }

    private static String required(JsonNode args, String field) {
        String value = args.path(field).asText("");
        if (value.isBlank()) {
            throw new IllegalArgumentException("Missing required argument: " + field);
        }
        return value;
    }

    private static <T> List<T> readList(JsonNode args, String field, TypeReference<List<T>> type) throws IOException {
        JsonNode node = args.get(field);
        if (node == null || node.isNull()) {
            throw new IllegalArgumentException("Missing required argument: " + field);
        }
        if (node.isTextual()) {
            return JSON.readValue(node.asText(), type);
        }
        return JSON.readerFor(type).readValue(node);
    }

    private static ObjectNode toolResult(String text, boolean isError) {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", text);
        result.put("isError", isError);
        return result;
    }

    private static ObjectNode tool(String name, String description, ObjectNode inputSchema) {
        ObjectNode tool = JSON.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        tool.set("inputSchema", inputSchema);
        return tool;
    }

    private record Prop(String name, String type, String description) {
    }

    private static Prop prop(String name, String type, String description) {
        return new Prop(name, type, description);
    }

    private static ObjectNode schema(List<String> required, Prop... props) {
        ObjectNode schema = JSON.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        for (Prop p : props) {
            ObjectNode node = properties.putObject(p.name());
            node.put("type", p.type());
            node.put("description", p.description());
            if (p.type().equals("array")) {
                node.putObject("items").put("type", "object");
            }
        }
        ArrayNode req = schema.putArray("required");
        required.forEach(req::add);
        return schema;
    }

    private static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (id == null) {
            response.putNull("id");
        } else {
            response.set("id", id);
        }
        ObjectNode err = response.putObject("error");
        err.put("code", code);
        err.put("message", message);
        return response;
    }

    private void write(JsonNode response, boolean framed) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(response);
        synchronized (out) {
            if (framed) {
                out.write(("Content-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(payload);
            } else {
                out.write(payload);
                out.write('\n');
            }
            out.flush();
        }
    }

    private boolean skipHeaders() throws IOException {
        while (true) {
            byte[] header = readLine();
            if (header == null) {
                return false;
            }
            if (new String(header, StandardCharsets.UTF_8).strip().isEmpty()) {
                return true;
            }
        }
    }

    private byte[] readLine() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') {
                break;
            }
            buffer.write(b);
        }
        return any ? buffer.toByteArray() : null;
    }
}
