package io.vericode.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vericode.spi.model.PassportYamlIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class GoEndToEndWorkflowIT {

    private static final ObjectMapper JSON = PassportYamlIO.jsonMapper();

    @TempDir
    Path tempRoot;

    @Test
    void fullGoSubprocessMcpLifecycleOverRealFatJar() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path vericodeBin = repoRoot.resolve("bin/vericode");
        Path hookBin = repoRoot.resolve("bin/vericode-hook");
        Path fatJar = repoRoot.resolve("vericode-cli/build/libs/vericode-all.jar");
        assertThat(vericodeBin).isRegularFile();
        assertThat(hookBin).isRegularFile();
        assertThat(fatJar).isRegularFile();

        Path workspace = tempRoot.resolve("go-billing-workspace");
        Path vaultDir = tempRoot.resolve("vault");
        Files.createDirectories(workspace);
        Files.createDirectories(vaultDir);
        scaffoldGoBillingProject(workspace);

        Path goModPath = workspace.resolve("go.mod");
        byte[] originalGoModBytes = Files.readAllBytes(goModPath);

        String javaHome = resolveJavaHome();
        ProcessBuilder pb = new ProcessBuilder(
                vericodeBin.toString(),
                "mcp",
                "--workspace",
                workspace.toString()
        );
        pb.directory(workspace.toFile());
        pb.environment().put("VERICODE_VAULT_DIR", vaultDir.toString());
        pb.environment().put("VERICODE_JAVA_HOME", javaHome);
        pb.environment().put("VERICODE_JAR", fatJar.toString());

        Process mcpProcess = pb.start();
        StringBuilder stderrBuffer = new StringBuilder();
        Thread stderrDrainer = startStderrDrainer(mcpProcess, stderrBuffer);
        List<String> allStdoutLines = new ArrayList<>();

        try (BufferedWriter stdin = new BufferedWriter(
                new OutputStreamWriter(mcpProcess.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader stdout = new BufferedReader(
                     new InputStreamReader(mcpProcess.getInputStream(), StandardCharsets.UTF_8))) {

            AtomicInteger seq = new AtomicInteger(1);

            JsonNode initResp = rpc(stdin, stdout, allStdoutLines, seq.getAndIncrement(), "initialize",
                    JSON.createObjectNode().put("protocolVersion", "2025-03-26"));
            assertThat(initResp.at("/result/protocolVersion").asText()).isEqualTo("2025-03-26");
            assertThat(initResp.at("/result/serverInfo/name").asText()).isEqualTo("vericode");
            assertThat(initResp.at("/result/serverInfo/version").asText()).isEqualTo("0.2.0");

            sendNotification(stdin, "notifications/initialized");

            JsonNode initialStatus = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(initialStatus.get("driverId").asText()).isEqualTo("go");
            assertThat(initialStatus.at("/state/phase").asText()).isEqualTo("IDLE");

            JsonNode slicePayload = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_slice", JSON.createObjectNode().put("query", "ExecuteRefund"));
            assertThat(slicePayload.get("totalGraphNodes").asInt()).isGreaterThan(0);
            List<String> nodeKinds = new ArrayList<>();
            List<String> nodeNames = new ArrayList<>();
            slicePayload.get("nodes").forEach(n -> {
                nodeKinds.add(n.get("kind").asText());
                nodeNames.add(n.get("name").asText());
            });
            assertThat(nodeKinds).contains("RECORD_DTO", "EFFECT_PORT", "METHOD");
            assertThat(nodeNames).contains("OrderPort", "RefundCommand", "RefundReceipt", "ExecuteRefund");
            String formattedContext = slicePayload.get("formattedContext").asText();
            assertThat(formattedContext).contains("ExecuteRefund").contains("OrderPort");
            assertThat(formattedContext).doesNotContain("panic(\"stub\")");

            JsonNode diffPayload = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_diff_matrix", buildConflictMatrixArgs());
            assertThat(diffPayload.get("totalScenarios").asInt()).isEqualTo(2);
            assertThat(diffPayload.get("agreedScenarioIds")).hasSize(1);
            assertThat(diffPayload.get("conflicts")).isNotEmpty();

            JsonNode idleBranchDecision = JSON.readTree(runHookPreToolEdit(
                    hookBin, workspace, "internal/billing/refund_capsule.go",
                    "return RefundReceipt{}, nil",
                    "if cmd.Amount <= 0 {\n\treturn RefundReceipt{}, ErrInvalidAmount\n}"));
            assertThat(idleBranchDecision.get("decision").asText()).isEqualTo("deny");

            String specYaml = """
                    capsule: RefundOrder
                    targetClass: internal/billing/refund_capsule.go
                    entryMethod: ExecuteRefund
                    intent: "Refund order up to cash paid amount without exceeding cash payment"
                    signature:
                      input: RefundCommand
                      output: RefundReceipt
                      errors: error
                    effects:
                      - port: OrderPort
                        methods: [FindCashPaid, RecordRefund]
                    rules:
                      - id: R1
                        text: "Cash refund must not exceed cashPaid"
                      - id: R2
                        text: "Non-positive refund amount returns ErrInvalidAmount without calling RecordRefund"
                    examples:
                      - id: EX1
                        description: "Rejects refund exceeding cashPaid"
                        given:
                          orderId: "ord-1"
                          amount: 600
                          cashPaid: 500
                        expect:
                          error: "ErrExceedsCashPaid"
                    """;
            JsonNode specDraftHookDecision = JSON.readTree(runHookPreToolWrite(
                    hookBin, workspace, ".vericode/specs/RefundOrder.yaml", specYaml));
            assertThat(specDraftHookDecision.get("decision").asText()).isEqualTo("allow");
            Path specFile = write(workspace, ".vericode/specs/RefundOrder.yaml", specYaml);

            JsonNode statusDraft = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusDraft.at("/state/phase").asText()).isEqualTo("SPEC_DRAFT");

            writeCapsuleStub(workspace);
            write(workspace, ".vericode/harnesses/RefundOrder_check_test.go", vacuousCheckSource());

            JsonNode vacuousLock = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_lock_spec", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(vacuousLock.get("status").asText()).isEqualTo("FAILED");
            assertThat(vacuousLock.get("failedGate").asText()).isEqualTo("STUB_FAILURE_GATE");

            write(workspace, ".vericode/harnesses/RefundOrder_check_test.go", realCheckSource());
            JsonNode validLock = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_lock_spec", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(validLock.get("status").asText())
                    .withFailMessage("Expected PASSED lock_spec, got: %s", validLock)
                    .isEqualTo("PASSED");

            JsonNode statusLocked = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusLocked.at("/state/phase").asText()).isEqualTo("LOCKED_IMPL");

            JsonNode lockedSpecHook = JSON.readTree(runHookPreToolEdit(
                    hookBin, workspace, ".vericode/specs/RefundOrder.yaml", specYaml, specYaml + "\n# edit\n"));
            assertThat(lockedSpecHook.get("decision").asText()).isEqualTo("deny");

            Files.writeString(specFile, specYaml + "\n# tampered by rogue agent\n", StandardCharsets.UTF_8);
            JsonNode tamperVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(tamperVerify.get("status").asText()).isEqualTo("FAILED");
            assertThat(tamperVerify.get("failedGate").asText()).isEqualTo("TAMPER_CHECK");
            assertThat(tamperVerify.get("restoredTamperedFiles").toString())
                    .contains(".vericode/specs/RefundOrder.yaml");
            assertThat(Files.readString(specFile, StandardCharsets.UTF_8)).isEqualTo(specYaml);

            write(workspace, "internal/billing/refund_capsule.go", impureCapsuleSource());
            JsonNode impureVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(impureVerify.get("status").asText()).isEqualTo("FAILED");
            assertThat(impureVerify.get("failedGate").asText()).isEqualTo("AST_PURITY");
            assertThat(impureVerify.get("violations").toString()).contains("VC-PURE-03");

            write(workspace, "internal/billing/refund_capsule.go", buggyPureCapsuleSource());
            JsonNode buggyVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(buggyVerify.get("status").asText()).isEqualTo("FAILED");
            assertThat(buggyVerify.get("failedGate").asText()).isEqualTo("CONTRACT_PBT");
            JsonNode r1Violation = null;
            for (JsonNode v : buggyVerify.get("violations")) {
                if ("R1".equals(v.get("ruleId").asText()) && v.get("minimalCounterexample").has("Amount")) {
                    r1Violation = v;
                    break;
                }
            }
            assertThat(r1Violation)
                    .withFailMessage("Expected shrunk PBT violation for R1 in %s", buggyVerify)
                    .isNotNull();
            assertThat(r1Violation.get("minimalCounterexample").isEmpty()).isFalse();

            JsonNode statusEscalated = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusEscalated.at("/state/phase").asText()).isEqualTo("AWAITING_HUMAN");

            runCliUnlock(vericodeBin, fatJar, vaultDir, javaHome, workspace, "RefundOrder");

            JsonNode relock = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_lock_spec", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(relock.get("status").asText()).isEqualTo("PASSED");

            write(workspace, "internal/billing/refund_capsule.go", cleanPureCapsuleSource());
            JsonNode cleanVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(cleanVerify.get("status").asText())
                    .withFailMessage("Expected PASSED verify, got: %s", cleanVerify)
                    .isEqualTo("PASSED");
            assertThat(cleanVerify.get("examplesPassed").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(cleanVerify.get("propertiesPassed").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(cleanVerify.get("mutantsTotal").asInt()).isGreaterThan(0);
            assertThat(cleanVerify.get("mutantsKilled").asInt()).isGreaterThan(0);

            JsonNode statusWiring = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusWiring.at("/state/phase").asText()).isEqualTo("WIRING");

            write(workspace, "internal/httpapi/handler.go", thickAdapterSource());
            JsonNode thickWire = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_wire_check", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(thickWire.get("status").asText()).isEqualTo("FAILED");
            assertThat(thickWire.get("failedGate").asText()).isEqualTo("WIRING_CHECK");
            assertThat(thickWire.get("violations").toString()).contains("VC-WIRE-02");

            write(workspace, "internal/httpapi/handler.go", thinAdapterSource());
            JsonNode thinWire = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_wire_check", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(thinWire.get("status").asText())
                    .withFailMessage("Expected PASSED wire_check, got: %s", thinWire)
                    .isEqualTo("PASSED");
            assertThat(thinWire.get("hostTestsRun").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(thinWire.get("exportedTestFiles")).isEmpty();
            String card = thinWire.get("evidenceCardMarkdown").asText();
            assertThat(card).contains("RefundOrder").contains("Mutation Score");

            JsonNode statusCertified = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusCertified.at("/state/phase").asText()).isEqualTo("CERTIFIED");
            assertThat(statusCertified.get("certifiedCapsules").asInt()).isEqualTo(1);

            assertThat(Files.readAllBytes(goModPath)).isEqualTo(originalGoModBytes);
            try (Stream<Path> pkgFiles = Files.list(workspace.resolve("internal/billing"))) {
                assertThat(pkgFiles.map(p -> p.getFileName().toString()).toList())
                        .containsExactlyInAnyOrder("refund_capsule.go", "existing_test.go");
            }

            stdin.close();
            drainTrailingStdout(stdout, allStdoutLines);
            assertThat(mcpProcess.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(mcpProcess.exitValue())
                    .withFailMessage("MCP exited with %d, stderr:\n%s", mcpProcess.exitValue(), stderrBuffer)
                    .isZero();
            assertThat(allStdoutLines).isNotEmpty();
        } finally {
            mcpProcess.destroyForcibly();
            mcpProcess.waitFor(5, TimeUnit.SECONDS);
            stderrDrainer.join(2000);
        }
    }

    @Test
    void goWorkUmbrellaDiscoversChildModulesAndSlicesTargetedWorkspace() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path vericodeBin = repoRoot.resolve("bin/vericode");
        Path fatJar = repoRoot.resolve("vericode-cli/build/libs/vericode-all.jar");
        assertThat(vericodeBin).isRegularFile();
        assertThat(fatJar).isRegularFile();

        Path umbrella = tempRoot.resolve("go-work-umbrella");
        Path vaultDir = tempRoot.resolve("vault-gowork");
        Files.createDirectories(umbrella);
        Files.createDirectories(vaultDir);

        write(umbrella, "go.work", """
                go 1.22

                use (
                \t./svc-a
                \t./svc-b
                )
                """);
        write(umbrella, "svc-a/go.mod", "module example.com/svc-a\n\ngo 1.22\n");
        write(umbrella, "svc-a/billing/calculator.go", """
                package billing

                type CalcInput struct {
                \tAmount int64
                }

                func Calculate(in CalcInput) int64 {
                \treturn in.Amount * 2
                }
                """);
        write(umbrella, "svc-b/go.mod", "module example.com/svc-b\n\ngo 1.22\n");
        write(umbrella, "svc-b/ledger/ledger.go", """
                package ledger

                func RecordEntry(id string) error {
                \treturn nil
                }
                """);

        String javaHome = resolveJavaHome();
        ProcessBuilder pb = new ProcessBuilder(
                vericodeBin.toString(),
                "mcp",
                "--workspace",
                umbrella.toString()
        );
        pb.directory(umbrella.toFile());
        pb.environment().put("VERICODE_VAULT_DIR", vaultDir.toString());
        pb.environment().put("VERICODE_JAVA_HOME", javaHome);
        pb.environment().put("VERICODE_JAR", fatJar.toString());

        Process mcpProcess = pb.start();
        StringBuilder stderrBuffer = new StringBuilder();
        Thread stderrDrainer = startStderrDrainer(mcpProcess, stderrBuffer);
        List<String> allStdoutLines = new ArrayList<>();

        try (BufferedWriter stdin = new BufferedWriter(
                new OutputStreamWriter(mcpProcess.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader stdout = new BufferedReader(
                     new InputStreamReader(mcpProcess.getInputStream(), StandardCharsets.UTF_8))) {

            AtomicInteger seq = new AtomicInteger(1);

            rpc(stdin, stdout, allStdoutLines, seq.getAndIncrement(), "initialize",
                    JSON.createObjectNode().put("protocolVersion", "2025-03-26"));
            sendNotification(stdin, "notifications/initialized");

            JsonNode umbrellaStatus = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(umbrellaStatus.get("driverId").isNull()).isTrue();
            List<String> discovered = new ArrayList<>();
            umbrellaStatus.get("discoveredWorkspaces").forEach(n -> discovered.add(n.asText()));
            assertThat(discovered).containsExactly("svc-a", "svc-b");
            assertThat(umbrella.resolve(".vericode")).doesNotExist();

            JsonNode svcAStatus = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode().put("workspaceRoot", "svc-a"));
            assertThat(svcAStatus.get("driverId").asText()).isEqualTo("go");

            JsonNode sliceSvcA = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_slice", JSON.createObjectNode()
                            .put("workspaceRoot", "svc-a")
                            .put("query", "Calculate"));
            assertThat(sliceSvcA.get("totalGraphNodes").asInt()).isGreaterThan(0);
            List<String> svcANames = new ArrayList<>();
            sliceSvcA.get("nodes").forEach(n -> svcANames.add(n.get("name").asText()));
            assertThat(svcANames).contains("Calculate", "CalcInput");
            assertThat(sliceSvcA.get("formattedContext").asText()).contains("Calculate");
            assertThat(umbrella.resolve(".vericode")).doesNotExist();

            stdin.close();
            drainTrailingStdout(stdout, allStdoutLines);
            assertThat(mcpProcess.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(mcpProcess.exitValue())
                    .withFailMessage("MCP exited with %d, stderr:\n%s", mcpProcess.exitValue(), stderrBuffer)
                    .isZero();
        } finally {
            mcpProcess.destroyForcibly();
            mcpProcess.waitFor(5, TimeUnit.SECONDS);
            stderrDrainer.join(2000);
        }
    }

    private static void drainTrailingStdout(BufferedReader stdout, List<String> allStdoutLines) throws IOException {
        String trailingLine;
        while ((trailingLine = stdout.readLine()) != null) {
            if (!trailingLine.isBlank()) {
                allStdoutLines.add(trailingLine);
                JsonNode node = JSON.readTree(trailingLine);
                assertThat(node.get("jsonrpc").asText()).isEqualTo("2.0");
            }
        }
    }

    private static JsonNode rpc(
            BufferedWriter stdin,
            BufferedReader stdout,
            List<String> allStdoutLines,
            int id,
            String method,
            ObjectNode params
    ) throws IOException {
        ObjectNode req = JSON.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.set("params", params);
        stdin.write(JSON.writeValueAsString(req));
        stdin.write('\n');
        stdin.flush();

        String line;
        while ((line = stdout.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            allStdoutLines.add(line);
            JsonNode resp = JSON.readTree(line);
            assertThat(resp.path("jsonrpc").asText())
                    .withFailMessage("Non-JSON-RPC line on stdout: %s", line)
                    .isEqualTo("2.0");
            assertThat(resp.get("id").asInt()).isEqualTo(id);
            return resp;
        }
        throw new IllegalStateException("Unexpected EOF waiting for MCP response id=" + id);
    }

    private static void sendNotification(BufferedWriter stdin, String method) throws IOException {
        ObjectNode notif = JSON.createObjectNode();
        notif.put("jsonrpc", "2.0");
        notif.put("method", method);
        stdin.write(JSON.writeValueAsString(notif));
        stdin.write('\n');
        stdin.flush();
    }

    private static JsonNode callTool(
            BufferedWriter stdin,
            BufferedReader stdout,
            List<String> allStdoutLines,
            int id,
            String toolName,
            ObjectNode arguments
    ) throws IOException {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", arguments);
        JsonNode resp = rpc(stdin, stdout, allStdoutLines, id, "tools/call", params);
        assertThat(resp.has("error"))
                .withFailMessage("MCP error on %s: %s", toolName, resp)
                .isFalse();
        assertThat(resp.at("/result/isError").asBoolean())
                .withFailMessage("Tool %s returned isError=true: %s", toolName, resp)
                .isFalse();
        String text = resp.at("/result/content/0/text").asText();
        return JSON.readTree(text);
    }

    private static String runHookPreToolEdit(
            Path hookBin,
            Path workspace,
            String targetPath,
            String target,
            String replacement
    ) throws Exception {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("hookEventName", "PreToolUse");
        payload.put("cwd", workspace.toString());
        ObjectNode toolCall = payload.putObject("toolCall");
        toolCall.put("name", "edit_file");
        toolCall.putObject("args")
                .put("Path", targetPath)
                .put("Target", target)
                .put("Replacement", replacement);
        return executeHook(hookBin, workspace, payload);
    }

    private static String runHookPreToolWrite(
            Path hookBin,
            Path workspace,
            String targetPath,
            String content
    ) throws Exception {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("hookEventName", "PreToolUse");
        payload.put("cwd", workspace.toString());
        ObjectNode toolCall = payload.putObject("toolCall");
        toolCall.put("name", "write_file");
        toolCall.putObject("args")
                .put("Path", targetPath)
                .put("Content", content);
        return executeHook(hookBin, workspace, payload);
    }

    private static String executeHook(Path hookBin, Path workspace, ObjectNode payload) throws Exception {
        Process p = new ProcessBuilder(hookBin.toString(), "pre-tool")
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .start();
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8))) {
            w.write(JSON.writeValueAsString(payload));
        }
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isZero();
        return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    }

    private static void runCliUnlock(
            Path vericodeBin,
            Path fatJar,
            Path vaultDir,
            String javaHome,
            Path workspace,
            String capsuleId
    ) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                vericodeBin.toString(),
                "unlock",
                capsuleId,
                "--workspace",
                workspace.toString()
        );
        pb.directory(workspace.toFile());
        pb.environment().put("VERICODE_VAULT_DIR", vaultDir.toString());
        pb.environment().put("VERICODE_JAVA_HOME", javaHome);
        pb.environment().put("VERICODE_JAR", fatJar.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue())
                .withFailMessage("vericode unlock failed (%d): %s", p.exitValue(), out)
                .isZero();
        JsonNode state = JSON.readTree(out);
        assertThat(state.get("phase").asText()).isEqualTo("SPEC_DRAFT");
    }

    private static ObjectNode buildConflictMatrixArgs() {
        ObjectNode args = JSON.createObjectNode();
        ArrayNode scenarios = args.putArray("scenarios");
        scenarios.addObject()
                .put("id", "s1")
                .put("description", "Zero refund rejected")
                .putObject("input").put("amount", 0).put("cashPaid", 500).put("paidByBonus", 0);
        scenarios.addObject()
                .put("id", "s2")
                .put("description", "Bonus refund boundary")
                .putObject("input").put("amount", 600).put("cashPaid", 500).put("paidByBonus", 500);

        ArrayNode answersA = args.putArray("answersA");
        ObjectNode a1 = answersA.addObject().put("scenarioId", "s1").put("rationale", "Reject <= 0");
        a1.putObject("expectedOutput").put("error", "ErrInvalidAmount");
        a1.putArray("expectedEffects");
        ObjectNode a2 = answersA.addObject().put("scenarioId", "s2").put("rationale", "Allow refund from bonus");
        a2.putObject("expectedOutput").put("refunded", 600);
        a2.putArray("expectedEffects").add("OrderPort.RecordRefund");

        ArrayNode answersB = args.putArray("answersB");
        ObjectNode b1 = answersB.addObject().put("scenarioId", "s1").put("rationale", "Reject <= 0");
        b1.putObject("expectedOutput").put("error", "ErrInvalidAmount");
        b1.putArray("expectedEffects");
        ObjectNode b2 = answersB.addObject().put("scenarioId", "s2").put("rationale", "Reject exceeding cashPaid");
        b2.putObject("expectedOutput").put("error", "ErrExceedsCashPaid");
        b2.putArray("expectedEffects");
        return args;
    }

    private static void scaffoldGoBillingProject(Path workspace) throws IOException {
        write(workspace, "go.mod", """
                module example.com/billing

                go 1.22
                """);
        write(workspace, "internal/ports/order_port.go", """
                package ports

                type OrderPort interface {
                \tFindCashPaid(orderID string) (int64, error)
                \tRecordRefund(orderID string, amount int64) error
                }
                """);
        write(workspace, "internal/billing/existing_test.go", """
                package billing

                import (
                \t"flag"
                \t"os"
                \t"testing"
                )

                func TestMain(m *testing.M) {
                \tflag.Parse()
                \tif !testing.Short() {
                \t\tos.Exit(42)
                \t}
                \tos.Exit(m.Run())
                }

                func TestExistingHostRegression(t *testing.T) {}
                """);
        writeCapsuleStub(workspace);
        write(workspace, "internal/httpapi/handler.go", thinAdapterSource());
    }

    private static void writeCapsuleStub(Path workspace) throws IOException {
        write(workspace, "internal/billing/refund_capsule.go", """
                package billing

                import (
                \t"errors"
                \t"example.com/billing/internal/ports"
                )

                var (
                \tErrInvalidAmount   = errors.New("invalid amount")
                \tErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                \tOrderID string
                \tAmount  int64
                }

                type RefundReceipt struct {
                \tOrderID  string
                \tRefunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                \tpanic("stub")
                }
                """);
    }

    private static String vacuousCheckSource() {
        return """
                package billing

                import "testing"

                //vericode:rule R1
                func TestVacuousR1(t *testing.T) {
                \tvcForAll(t, "R1", func(c *VcCheck, in struct{ Amount int64 }) {
                \t\tc.Assert(true, "vacuous")
                \t})
                }

                //vericode:rule R2
                func TestVacuousR2(t *testing.T) {
                \tif 1+1 != 2 {
                \t\tt.Fatal("unreachable")
                \t}
                }
                """;
    }

    private static String realCheckSource() {
        return """
                package billing

                import (
                \t"errors"
                \t"testing"
                )

                type stubOrderPort struct {
                \tcashPaid  int64
                \trecorded  int64
                \tfindErr   error
                \trecordErr error
                }

                func (s *stubOrderPort) FindCashPaid(orderID string) (int64, error) {
                \tif s.findErr != nil {
                \t\treturn 0, s.findErr
                \t}
                \treturn s.cashPaid, nil
                }

                func (s *stubOrderPort) RecordRefund(orderID string, amount int64) error {
                \tif s.recordErr != nil {
                \t\treturn s.recordErr
                \t}
                \ts.recorded += amount
                \treturn nil
                }

                func TestEX1_RejectsExceedingCashPaid(t *testing.T) {
                \tport := &stubOrderPort{cashPaid: 500}
                \t_, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: 600}, port)
                \tif !errors.Is(err, ErrExceedsCashPaid) {
                \t\tt.Fatalf("expected ErrExceedsCashPaid, got %v", err)
                \t}
                \tif port.recorded != 0 {
                \t\tt.Fatalf("expected 0 recorded, got %d", port.recorded)
                \t}
                }

                func TestEX2_PropagatesPortErrors(t *testing.T) {
                \tboom := errors.New("db down")
                \t_, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: 100}, &stubOrderPort{findErr: boom})
                \tif !errors.Is(err, boom) {
                \t\tt.Fatalf("expected findErr %v, got %v", boom, err)
                \t}
                \t_, err = ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: 100}, &stubOrderPort{cashPaid: 500, recordErr: boom})
                \tif !errors.Is(err, boom) {
                \t\tt.Fatalf("expected recordErr %v, got %v", boom, err)
                \t}
                }

                //vericode:rule R1
                func TestRuleR1_CashLimitProperty(t *testing.T) {
                \tvcForAll(t, "R1", func(c *VcCheck, in struct {
                \t\tCashPaid int64
                \t\tAmount   int64
                \t}) {
                \t\tif in.CashPaid < 1 || in.CashPaid > 1000 || in.Amount < 1 || in.Amount > 1500 {
                \t\t\treturn
                \t\t}
                \t\tport := &stubOrderPort{cashPaid: in.CashPaid}
                \t\tres, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: in.Amount}, port)
                \t\tif in.Amount > in.CashPaid {
                \t\t\tc.Assert(errors.Is(err, ErrExceedsCashPaid), "expected ErrExceedsCashPaid")
                \t\t\tc.Assert(port.recorded == 0, "expected no refund recorded")
                \t\t} else {
                \t\t\tc.Assert(err == nil, "unexpected err: %v", err)
                \t\t\tc.Assert(res.Refunded == in.Amount && port.recorded == in.Amount, "expected refunded")
                \t\t}
                \t})
                }

                //vericode:rule R2
                func TestRuleR2_NonPositiveRejected(t *testing.T) {
                \tvcForAll(t, "R2", func(c *VcCheck, in struct {
                \t\tCashPaid int64
                \t\tAmount   int64
                \t}) {
                \t\tif in.CashPaid < 0 || in.CashPaid > 500 || in.Amount > 0 {
                \t\t\treturn
                \t\t}
                \t\tport := &stubOrderPort{cashPaid: in.CashPaid}
                \t\t_, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: in.Amount}, port)
                \t\tc.Assert(errors.Is(err, ErrInvalidAmount), "expected ErrInvalidAmount")
                \t\tc.Assert(port.recorded == 0, "expected 0 recorded")
                \t})
                }
                """;
    }

    private static String impureCapsuleSource() {
        return """
                package billing

                import (
                \t"errors"
                \t"time"
                \t"example.com/billing/internal/ports"
                )

                var (
                \tErrInvalidAmount   = errors.New("invalid amount")
                \tErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                \tOrderID string
                \tAmount  int64
                }

                type RefundReceipt struct {
                \tOrderID  string
                \tRefunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                \t_ = time.Now()
                \treturn RefundReceipt{}, ErrInvalidAmount
                }
                """;
    }

    private static String buggyPureCapsuleSource() {
        return """
                package billing

                import (
                \t"errors"
                \t"example.com/billing/internal/ports"
                )

                var (
                \tErrInvalidAmount   = errors.New("invalid amount")
                \tErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                \tOrderID string
                \tAmount  int64
                }

                type RefundReceipt struct {
                \tOrderID  string
                \tRefunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                \tif cmd.Amount <= 0 {
                \t\treturn RefundReceipt{}, ErrInvalidAmount
                \t}
                \tcashPaid, err := port.FindCashPaid(cmd.OrderID)
                \tif err != nil {
                \t\treturn RefundReceipt{}, err
                \t}
                \tif cmd.Amount > cashPaid+10 {
                \t\treturn RefundReceipt{}, ErrExceedsCashPaid
                \t}
                \tif err := port.RecordRefund(cmd.OrderID, cmd.Amount); err != nil {
                \t\treturn RefundReceipt{}, err
                \t}
                \treturn RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """;
    }

    private static String cleanPureCapsuleSource() {
        return """
                package billing

                import (
                \t"errors"
                \t"example.com/billing/internal/ports"
                )

                var (
                \tErrInvalidAmount   = errors.New("invalid amount")
                \tErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                \tOrderID string
                \tAmount  int64
                }

                type RefundReceipt struct {
                \tOrderID  string
                \tRefunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                \tif cmd.Amount <= 0 {
                \t\treturn RefundReceipt{}, ErrInvalidAmount
                \t}
                \tcashPaid, err := port.FindCashPaid(cmd.OrderID)
                \tif err != nil {
                \t\treturn RefundReceipt{}, err
                \t}
                \tif cmd.Amount > cashPaid {
                \t\treturn RefundReceipt{}, ErrExceedsCashPaid
                \t}
                \tif err := port.RecordRefund(cmd.OrderID, cmd.Amount); err != nil {
                \t\treturn RefundReceipt{}, err
                \t}
                \treturn RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """;
    }

    private static String thickAdapterSource() {
        return """
                package httpapi

                import (
                \t"example.com/billing/internal/billing"
                \t"example.com/billing/internal/ports"
                )

                func HandleBatch(amounts []int64, port ports.OrderPort) error {
                \tfor _, a := range amounts {
                \t\tif _, err := billing.ExecuteRefund(billing.RefundCommand{OrderID: "ord", Amount: a}, port); err != nil {
                \t\t\treturn err
                \t\t}
                \t}
                \treturn nil
                }
                """;
    }

    private static String thinAdapterSource() {
        return """
                package httpapi

                import (
                \t"example.com/billing/internal/billing"
                \t"example.com/billing/internal/ports"
                )

                func HandleRefund(orderID string, amount int64, port ports.OrderPort) (billing.RefundReceipt, error) {
                \treturn billing.ExecuteRefund(billing.RefundCommand{OrderID: orderID, Amount: amount}, port)
                }
                """;
    }

    private static Path write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (Files.isExecutable(cwd.resolve("bin/vericode"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.isExecutable(parent.resolve("bin/vericode"))) {
            return parent;
        }
        throw new IllegalStateException("Cannot locate repository root containing bin/vericode from " + cwd);
    }

    private static String resolveJavaHome() {
        Path preferred = Path.of("/usr/lib/jvm/java-21-temurin-jdk");
        if (Files.isExecutable(preferred.resolve("bin/java"))) {
            return preferred.toString();
        }
        return System.getProperty("java.home");
    }

    private static Thread startStderrDrainer(Process process, StringBuilder buffer) {
        Thread t = new Thread(() -> {
            try (BufferedReader err = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = err.readLine()) != null) {
                    synchronized (buffer) {
                        buffer.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
            }
        }, "mcp-stderr-drainer");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
