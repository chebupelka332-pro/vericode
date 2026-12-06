package io.vericode.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.WiringReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VericodeCliTest {

    private static VerificationReport report(VerifyStatus status) {
        return new VerificationReport(status, 1, 3,
                status == VerifyStatus.FAILED ? VerifyGate.TAMPER_CHECK : null,
                0, 0, 0, 0, 0, List.of(), List.of());
    }

    @Test
    void verifyExitCodeIsOneWhenAnyReportFailed() {
        assertEquals(0, VericodeCli.verifyExitCode(Map.of("a", report(VerifyStatus.PASSED))));
        assertEquals(1, VericodeCli.verifyExitCode(Map.of(
                "a", report(VerifyStatus.PASSED), "b", report(VerifyStatus.FAILED))));
    }

    @Test
    void wireExitCodeIsOneWhenFailed() {
        assertEquals(1, VericodeCli.wireExitCode(new WiringReport(VerifyStatus.FAILED, null, 0, List.of(), List.of(), "")));
        assertEquals(0, VericodeCli.wireExitCode(new WiringReport(VerifyStatus.PASSED, null, 0, List.of(), List.of(), "")));
    }

    @Test
    void mcpCommandKeepsProtocolStreamFreeOfStrayOutput(@TempDir Path tmp) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        InputStream originalIn = System.in;
        ByteArrayOutputStream protocol = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        String requests = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n";
        InputStream noisyIn = new ByteArrayInputStream(requests.getBytes(StandardCharsets.UTF_8)) {
            private boolean noisy;

            @Override
            public synchronized int read(byte[] b, int off, int len) {
                if (!noisy) {
                    noisy = true;
                    System.out.println("BANNER from third-party library");
                }
                return super.read(b, off, len);
            }
        };
        try {
            System.setOut(new PrintStream(protocol, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
            System.setIn(noisyIn);
            int code = new CommandLine(new VericodeCli()).execute("mcp", "--workspace", tmp.toString());
            assertEquals(0, code);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            System.setIn(originalIn);
        }
        String[] lines = protocol.toString(StandardCharsets.UTF_8).strip().split("\n");
        assertEquals(2, lines.length);
        ObjectMapper json = new ObjectMapper();
        for (String line : lines) {
            JsonNode node = json.readTree(line);
            assertEquals("2.0", node.get("jsonrpc").asText());
        }
        assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("BANNER"));
    }
}
