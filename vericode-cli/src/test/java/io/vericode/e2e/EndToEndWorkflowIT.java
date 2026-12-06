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

import static org.assertj.core.api.Assertions.assertThat;

class EndToEndWorkflowIT {

    private static final ObjectMapper JSON = PassportYamlIO.jsonMapper();

    @TempDir
    Path tempRoot;

    @Test
    void fullSubprocessMcpLifecycleOverRealFatJar() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path vericodeBin = repoRoot.resolve("bin/vericode");
        Path hookBin = repoRoot.resolve("bin/vericode-hook");
        Path fatJar = repoRoot.resolve("vericode-cli/build/libs/vericode-all.jar");
        assertThat(vericodeBin).isRegularFile();
        assertThat(hookBin).isRegularFile();
        assertThat(fatJar).isRegularFile();

        Path workspace = tempRoot.resolve("billing-workspace");
        Path vaultDir = tempRoot.resolve("vault");
        Files.createDirectories(workspace);
        Files.createDirectories(vaultDir);
        scaffoldBillingProject(workspace);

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

            sendNotification(stdin, "notifications/initialized");

            JsonNode listResp = rpc(stdin, stdout, allStdoutLines, seq.getAndIncrement(), "tools/list",
                    JSON.createObjectNode());
            JsonNode tools = listResp.at("/result/tools");
            assertThat(tools).hasSize(7);
            List<String> toolNames = new ArrayList<>();
            tools.forEach(t -> toolNames.add(t.get("name").asText()));
            assertThat(toolNames).containsExactlyInAnyOrder(
                    "vericode_status",
                    "vericode_slice",
                    "vericode_diff_matrix",
                    "vericode_lock_spec",
                    "vericode_verify",
                    "vericode_wire_check",
                    "vericode_request_unlock"
            );

            JsonNode slicePayload = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(), "vericode_slice",
                    JSON.createObjectNode().put("query", "OrderService"));
            assertThat(slicePayload.get("totalGraphNodes").asInt()).isGreaterThan(0);
            assertThat(slicePayload.get("formattedContext").asText()).contains("OrderService");

            JsonNode diffPayload = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_diff_matrix", buildConflictMatrixArgs());
            assertThat(diffPayload.get("totalScenarios").asInt()).isEqualTo(2);
            assertThat(diffPayload.get("agreedScenarioIds")).hasSize(1);
            assertThat(diffPayload.get("conflicts")).isNotEmpty();

            String specYaml = """
                    capsule: RefundOrder
                    targetClass: com.acme.billing.RefundOrderCapsule
                    entryMethod: execute
                    intent: "Refund order up to cash paid amount without exceeding cash payment"
                    signature:
                      input: com.acme.billing.RefundCommand
                      output: com.acme.billing.RefundReceipt
                      errors: com.acme.billing.RefundError
                      resultWrapper: com.acme.billing.Result
                    effects:
                      - port: com.acme.billing.OrderPort
                        methods: [findCashPaid, recordRefund]
                    rules:
                      - id: R1
                        text: "Cash refund must not exceed cashPaid"
                      - id: R2
                        text: "Non-positive refund amount returns INVALID_AMOUNT without calling recordRefund"
                    examples:
                      - id: EX1
                        description: "Rejects refund exceeding cashPaid"
                        given:
                          orderId: "ord-1"
                          amount: 600
                          cashPaid: 500
                        expect:
                          error: "EXCEEDS_CASH_PAID"
                    """;
            Path specFile = write(workspace, ".vericode/specs/RefundOrder.yaml", specYaml);
            writeCapsuleStub(workspace);
            write(workspace, ".vericode/harnesses/RefundOrderCheck.java", vacuousCheckSource());

            JsonNode vacuousLock = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_lock_spec", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(vacuousLock.get("status").asText()).isEqualTo("FAILED");
            assertThat(vacuousLock.get("failedGate").asText()).isEqualTo("STUB_FAILURE_GATE");

            write(workspace, ".vericode/harnesses/RefundOrderCheck.java", realCheckSource());
            JsonNode validLock = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_lock_spec", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(validLock.get("status").asText()).isEqualTo("PASSED");

            JsonNode statusLocked = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusLocked.at("/state/phase").asText()).isEqualTo("LOCKED_IMPL");

            String hookDecision = runHookPreTool(hookBin, workspace, ".vericode/specs/RefundOrder.yaml");
            JsonNode hookJson = JSON.readTree(hookDecision);
            assertThat(hookJson.get("decision").asText()).isEqualTo("deny");

            Files.writeString(specFile, specYaml + "\n# tampered by rogue agent\n", StandardCharsets.UTF_8);
            JsonNode tamperVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(tamperVerify.get("status").asText()).isEqualTo("FAILED");
            assertThat(tamperVerify.get("failedGate").asText()).isEqualTo("TAMPER_CHECK");
            assertThat(tamperVerify.get("restoredTamperedFiles").toString()).contains(".vericode/specs/RefundOrder.yaml");
            assertThat(Files.readString(specFile, StandardCharsets.UTF_8)).isEqualTo(specYaml);

            write(workspace, "src/main/java/com/acme/billing/RefundOrderCapsule.java", impureCapsuleSource());
            JsonNode impureVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(impureVerify.get("status").asText()).isEqualTo("FAILED");
            assertThat(impureVerify.get("failedGate").asText()).isEqualTo("AST_PURITY");
            assertThat(impureVerify.get("violations").toString()).contains("VC-PURE-03");

            write(workspace, "src/main/java/com/acme/billing/RefundOrderCapsule.java", buggyPureCapsuleSource());
            JsonNode buggyVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(buggyVerify.get("status").asText()).isEqualTo("FAILED");
            assertThat(buggyVerify.get("failedGate").asText()).isEqualTo("CONTRACT_PBT");
            JsonNode r1Violation = null;
            for (JsonNode v : buggyVerify.get("violations")) {
                if ("R1".equals(v.get("ruleId").asText()) && v.get("minimalCounterexample").has("cashPaid")) {
                    r1Violation = v;
                    break;
                }
            }
            assertThat(r1Violation)
                    .withFailMessage("Expected shrunk PBT violation for R1 in %s", buggyVerify)
                    .isNotNull();
            assertThat(r1Violation.get("minimalCounterexample").isEmpty()).isFalse();

            JsonNode unlockReq = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_request_unlock", JSON.createObjectNode()
                            .put("capsuleId", "RefundOrder")
                            .put("reason", "Reset verification attempts after escalation"));
            assertThat(unlockReq.get("phase").asText()).isEqualTo("AWAITING_HUMAN");

            runCliUnlock(vericodeBin, fatJar, vaultDir, javaHome, workspace, "RefundOrder");

            JsonNode relock = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_lock_spec", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(relock.get("status").asText()).isEqualTo("PASSED");

            write(workspace, "src/main/java/com/acme/billing/RefundOrderCapsule.java", cleanPureCapsuleSource());
            JsonNode cleanVerify = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_verify", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(cleanVerify.get("status").asText()).isEqualTo("PASSED");
            assertThat(cleanVerify.get("examplesPassed").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(cleanVerify.get("propertiesPassed").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(cleanVerify.get("mutantsTotal").asInt()).isGreaterThan(0);
            assertThat(cleanVerify.get("mutantsKilled").asInt()).isGreaterThan(0);

            JsonNode statusWiring = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusWiring.at("/state/phase").asText()).isEqualTo("WIRING");

            write(workspace, "src/main/java/com/acme/billing/OrderService.java", wiredOrderServiceSource());
            JsonNode wireCheck = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_wire_check", JSON.createObjectNode().put("capsuleId", "RefundOrder"));
            assertThat(wireCheck.get("status").asText()).isEqualTo("PASSED");
            String card = wireCheck.get("evidenceCardMarkdown").asText();
            assertThat(card).contains("RefundOrder").contains("Mutation Score");

            JsonNode statusCertified = callTool(stdin, stdout, allStdoutLines, seq.getAndIncrement(),
                    "vericode_status", JSON.createObjectNode());
            assertThat(statusCertified.at("/state/phase").asText()).isEqualTo("CERTIFIED");
            assertThat(statusCertified.get("certifiedCapsules").asInt()).isEqualTo(1);

            JsonNode locksJson = JSON.readTree(Files.readString(workspace.resolve(".vericode/locks.json")));
            assertThat(locksJson.at("/capsules/RefundOrder/capsuleId").asText()).isEqualTo("RefundOrder");

            stdin.close();
            String trailingLine;
            while ((trailingLine = stdout.readLine()) != null) {
                if (!trailingLine.isBlank()) {
                    allStdoutLines.add(trailingLine);
                    JsonNode node = JSON.readTree(trailingLine);
                    assertThat(node.get("jsonrpc").asText()).isEqualTo("2.0");
                }
            }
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

    private static String runHookPreTool(Path hookBin, Path workspace, String targetPath) throws Exception {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("hookEventName", "PreToolUse");
        payload.put("cwd", workspace.toString());
        ObjectNode toolCall = payload.putObject("toolCall");
        toolCall.put("name", "edit_file");
        toolCall.putObject("args")
                .put("Path", targetPath)
                .put("Replacement", "hacked");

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
        a1.putObject("expectedOutput").put("error", "INVALID_AMOUNT");
        a1.putArray("expectedEffects");
        ObjectNode a2 = answersA.addObject().put("scenarioId", "s2").put("rationale", "Allow refund from bonus");
        a2.putObject("expectedOutput").put("refunded", 600);
        a2.putArray("expectedEffects").add("OrderPort.recordRefund");

        ArrayNode answersB = args.putArray("answersB");
        ObjectNode b1 = answersB.addObject().put("scenarioId", "s1").put("rationale", "Reject <= 0");
        b1.putObject("expectedOutput").put("error", "INVALID_AMOUNT");
        b1.putArray("expectedEffects");
        ObjectNode b2 = answersB.addObject().put("scenarioId", "s2").put("rationale", "Reject exceeding cashPaid");
        b2.putObject("expectedOutput").put("error", "EXCEEDS_CASH_PAID");
        b2.putArray("expectedEffects");
        return args;
    }

    private static void scaffoldBillingProject(Path workspace) throws IOException {
        write(workspace, "src/main/java/com/acme/billing/EffectPort.java", """
                package com.acme.billing;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface EffectPort { }
                """);
        write(workspace, "src/main/java/com/acme/billing/OrderPort.java", """
                package com.acme.billing;
                @EffectPort
                public interface OrderPort {
                    int findCashPaid(String orderId);
                    void recordRefund(String orderId, int amount);
                }
                """);
        write(workspace, "src/main/java/com/acme/billing/RefundCommand.java", """
                package com.acme.billing;
                public record RefundCommand(String orderId, int amount) { }
                """);
        write(workspace, "src/main/java/com/acme/billing/RefundReceipt.java", """
                package com.acme.billing;
                public record RefundReceipt(String orderId, int refunded) { }
                """);
        write(workspace, "src/main/java/com/acme/billing/RefundError.java", """
                package com.acme.billing;
                public enum RefundError {
                    INVALID_AMOUNT,
                    EXCEEDS_CASH_PAID
                }
                """);
        write(workspace, "src/main/java/com/acme/billing/Result.java", """
                package com.acme.billing;
                public sealed interface Result permits Result.Ok, Result.Err {
                    record Ok(RefundReceipt value) implements Result { }
                    record Err(RefundError error) implements Result { }
                }
                """);
        write(workspace, "src/main/java/com/acme/billing/OrderService.java", """
                package com.acme.billing;
                public class OrderService {
                    private final OrderPort orderPort;
                    public OrderService(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }
                    public int getCashPaid(String orderId) {
                        return orderPort.findCashPaid(orderId);
                    }
                }
                """);
    }

    private static void writeCapsuleStub(Path workspace) throws IOException {
        write(workspace, "src/main/java/com/acme/billing/RefundOrderCapsule.java", """
                package com.acme.billing;
                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;
                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }
                    public Result execute(RefundCommand cmd) {
                        throw new UnsupportedOperationException("stub");
                    }
                }
                """);
    }

    private static String vacuousCheckSource() {
        return """
                package com.acme.billing;

                import io.vericode.spi.ChecksRule;
                import net.jqwik.api.ForAll;
                import net.jqwik.api.Property;

                import static org.junit.jupiter.api.Assertions.assertTrue;

                public class RefundOrderCheck {
                    @Property(tries = 10)
                    @ChecksRule("R1")
                    void vacuousR1(@ForAll int amount) {
                        RefundOrderCapsule capsule = new RefundOrderCapsule(new OrderPort() {
                            public int findCashPaid(String id) { return 100; }
                            public void recordRefund(String id, int a) { }
                        });
                        try {
                            capsule.execute(new RefundCommand("id", amount));
                        } catch (UnsupportedOperationException ignored) {
                        }
                        assertTrue(true);
                    }

                    @Property(tries = 10)
                    @ChecksRule("R2")
                    void vacuousR2() {
                        assertTrue(1 + 1 == 2);
                    }
                }
                """;
    }

    private static String realCheckSource() {
        return """
                package com.acme.billing;

                import io.vericode.spi.ChecksRule;
                import net.jqwik.api.ForAll;
                import net.jqwik.api.Property;
                import net.jqwik.api.constraints.IntRange;
                import org.junit.jupiter.api.Test;

                import java.util.concurrent.atomic.AtomicInteger;

                import static org.junit.jupiter.api.Assertions.assertEquals;

                public class RefundOrderCheck {

                    static class StubOrderPort implements OrderPort {
                        final int cashPaid;
                        final AtomicInteger recorded = new AtomicInteger();

                        StubOrderPort(int cashPaid) {
                            this.cashPaid = cashPaid;
                        }

                        @Override
                        public int findCashPaid(String orderId) {
                            return cashPaid;
                        }

                        @Override
                        public void recordRefund(String orderId, int amount) {
                            recorded.addAndGet(amount);
                        }
                    }

                    @Test
                    @ChecksRule("R1")
                    void ex1RejectsExceedingCashPaid() {
                        StubOrderPort port = new StubOrderPort(500);
                        RefundOrderCapsule capsule = new RefundOrderCapsule(port);
                        Result res = capsule.execute(new RefundCommand("ord-1", 600));
                        assertEquals(new Result.Err(RefundError.EXCEEDS_CASH_PAID), res);
                        assertEquals(0, port.recorded.get());
                    }

                    @Test
                    void boundariesExactCashAndZero() {
                        StubOrderPort exactPort = new StubOrderPort(500);
                        RefundOrderCapsule exactCapsule = new RefundOrderCapsule(exactPort);
                        assertEquals(new Result.Ok(new RefundReceipt("ord-1", 500)),
                                exactCapsule.execute(new RefundCommand("ord-1", 500)));
                        assertEquals(500, exactPort.recorded.get());

                        StubOrderPort zeroPort = new StubOrderPort(500);
                        RefundOrderCapsule zeroCapsule = new RefundOrderCapsule(zeroPort);
                        assertEquals(new Result.Err(RefundError.INVALID_AMOUNT),
                                zeroCapsule.execute(new RefundCommand("ord-1", 0)));
                        assertEquals(0, zeroPort.recorded.get());
                    }

                    @Property(tries = 60)
                    @ChecksRule("R1")
                    void refundBoundedByCashPaid(
                            @ForAll @IntRange(min = 1, max = 1000) int cashPaid,
                            @ForAll @IntRange(min = 1, max = 1500) int amount
                    ) {
                        StubOrderPort port = new StubOrderPort(cashPaid);
                        RefundOrderCapsule capsule = new RefundOrderCapsule(port);
                        Result res = capsule.execute(new RefundCommand("ord-1", amount));
                        if (amount > cashPaid) {
                            assertEquals(new Result.Err(RefundError.EXCEEDS_CASH_PAID), res);
                            assertEquals(0, port.recorded.get());
                        } else {
                            assertEquals(new Result.Ok(new RefundReceipt("ord-1", amount)), res);
                            assertEquals(amount, port.recorded.get());
                        }
                    }

                    @Property(tries = 40)
                    @ChecksRule("R2")
                    void nonPositiveAmountRejected(
                            @ForAll @IntRange(min = 0, max = 500) int cashPaid,
                            @ForAll @IntRange(min = -500, max = 0) int amount
                    ) {
                        StubOrderPort port = new StubOrderPort(cashPaid);
                        RefundOrderCapsule capsule = new RefundOrderCapsule(port);
                        Result res = capsule.execute(new RefundCommand("ord-1", amount));
                        assertEquals(new Result.Err(RefundError.INVALID_AMOUNT), res);
                        assertEquals(0, port.recorded.get());
                    }
                }
                """;
    }

    private static String impureCapsuleSource() {
        return """
                package com.acme.billing;

                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;

                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }

                    public Result execute(RefundCommand cmd) {
                        long ts = System.currentTimeMillis();
                        if (ts < 0 || cmd.amount() <= 0) {
                            return new Result.Err(RefundError.INVALID_AMOUNT);
                        }
                        int cashPaid = orderPort.findCashPaid(cmd.orderId());
                        if (cmd.amount() > cashPaid) {
                            return new Result.Err(RefundError.EXCEEDS_CASH_PAID);
                        }
                        orderPort.recordRefund(cmd.orderId(), cmd.amount());
                        return new Result.Ok(new RefundReceipt(cmd.orderId(), cmd.amount()));
                    }
                }
                """;
    }

    private static String buggyPureCapsuleSource() {
        return """
                package com.acme.billing;

                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;

                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }

                    public Result execute(RefundCommand cmd) {
                        if (cmd.amount() <= 0) {
                            return new Result.Err(RefundError.INVALID_AMOUNT);
                        }
                        orderPort.recordRefund(cmd.orderId(), cmd.amount());
                        return new Result.Ok(new RefundReceipt(cmd.orderId(), cmd.amount()));
                    }
                }
                """;
    }

    private static String cleanPureCapsuleSource() {
        return """
                package com.acme.billing;

                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;

                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }

                    public Result execute(RefundCommand cmd) {
                        if (cmd.amount() <= 0) {
                            return new Result.Err(RefundError.INVALID_AMOUNT);
                        }
                        int cashPaid = orderPort.findCashPaid(cmd.orderId());
                        if (cmd.amount() > cashPaid) {
                            return new Result.Err(RefundError.EXCEEDS_CASH_PAID);
                        }
                        orderPort.recordRefund(cmd.orderId(), cmd.amount());
                        return new Result.Ok(new RefundReceipt(cmd.orderId(), cmd.amount()));
                    }
                }
                """;
    }

    private static String wiredOrderServiceSource() {
        return """
                package com.acme.billing;

                public class OrderService {
                    private final OrderPort orderPort;
                    private final RefundOrderCapsule refundCapsule;

                    public OrderService(OrderPort orderPort) {
                        this.orderPort = orderPort;
                        this.refundCapsule = new RefundOrderCapsule(orderPort);
                    }

                    public int getCashPaid(String orderId) {
                        return orderPort.findCashPaid(orderId);
                    }

                    public Result refund(RefundCommand cmd) {
                        return refundCapsule.execute(cmd);
                    }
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
