package io.vericode.java;

import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.ExampleDef;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import io.vericode.spi.model.VerificationModels.WiringReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import static org.assertj.core.api.Assertions.assertThat;

class JavaLanguageDriverTest {

    @TempDir
    Path root;

    private final JavaLanguageDriver driver = new JavaLanguageDriver();

    private Path write(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private PassportSpec refundSpec() {
        return new PassportSpec(
                "RefundOrder",
                "com.acme.billing.RefundOrderCapsule",
                "execute",
                "Refund order up to cash paid amount",
                new SignatureSpec(
                        "com.acme.billing.RefundCommand",
                        "com.acme.billing.RefundReceipt",
                        "com.acme.billing.RefundError",
                        "com.acme.billing.Result"
                ),
                List.of(new EffectAllowance("com.acme.billing.OrderPort", List.of("findCashPaid", "recordRefund"))),
                List.of(
                        new RuleDef("R1", "Cash refund must not exceed cashPaid"),
                        new RuleDef("R2", "Non-positive refund amount returns INVALID_AMOUNT without calling recordRefund")
                ),
                List.of(new ExampleDef(
                        "EX1",
                        "Rejects refund exceeding cashPaid",
                        Map.of("orderId", "ord-1", "amount", 600, "cashPaid", 500),
                        Map.of("error", "EXCEEDS_CASH_PAID")
                ))
        );
    }

    private void scaffoldDomainTypes() throws IOException {
        write("src/main/java/com/acme/billing/EffectPort.java", """
                package com.acme.billing;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface EffectPort { }
                """);
        write("src/main/java/com/acme/billing/OrderPort.java", """
                package com.acme.billing;
                @EffectPort
                public interface OrderPort {
                    int findCashPaid(String orderId);
                    void recordRefund(String orderId, int amount);
                }
                """);
        write("src/main/java/com/acme/billing/RefundCommand.java", """
                package com.acme.billing;
                public record RefundCommand(String orderId, int amount) { }
                """);
        write("src/main/java/com/acme/billing/RefundReceipt.java", """
                package com.acme.billing;
                public record RefundReceipt(String orderId, int refunded) { }
                """);
        write("src/main/java/com/acme/billing/RefundError.java", """
                package com.acme.billing;
                public enum RefundError {
                    INVALID_AMOUNT,
                    EXCEEDS_CASH_PAID
                }
                """);
        write("src/main/java/com/acme/billing/Result.java", """
                package com.acme.billing;
                public sealed interface Result permits Result.Ok, Result.Err {
                    record Ok(RefundReceipt value) implements Result { }
                    record Err(RefundError error) implements Result { }
                }
                """);
    }

    private void writeCapsuleStub() throws IOException {
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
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

    private Path writeValidCheck() throws IOException {
        return write(".vericode/harnesses/RefundOrderCheck.java", """
                package com.acme.billing;

                import io.vericode.spi.ChecksRule;
                import net.jqwik.api.ForAll;
                import net.jqwik.api.Property;
                import net.jqwik.api.constraints.IntRange;
                import org.junit.jupiter.api.Test;

                import java.util.concurrent.atomic.AtomicInteger;

                import static org.junit.jupiter.api.Assertions.*;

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
                    void ex1RejectsExceedingCashPaid() {
                        StubOrderPort port = new StubOrderPort(500);
                        RefundOrderCapsule capsule = new RefundOrderCapsule(port);
                        Result res = capsule.execute(new RefundCommand("ord-1", 600));
                        assertEquals(new Result.Err(RefundError.EXCEEDS_CASH_PAID), res);
                        assertEquals(0, port.recorded.get());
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
                """);
    }

    @Test
    void serviceLoaderRegistersJavaLanguageDriver() {
        List<LanguageDriver> loaded = ServiceLoader.load(LanguageDriver.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        assertThat(loaded).anySatisfy(d -> {
            assertThat(d).isInstanceOf(JavaLanguageDriver.class);
            assertThat(d.languageId()).isEqualTo("java");
        });
    }

    @Test
    void vacuousHarnessSwallowingStubExceptionIsRejectedByStubFailureGate() throws IOException {
        scaffoldDomainTypes();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrderCheck.java", """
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
                """);

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, VericodeConfig.defaults(), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(result.failedGate()).isEqualTo(VerifyGate.STUB_FAILURE_GATE);
        assertThat(result.violations()).extracting(ViolationItem::ruleId).contains("STUB_FAILURE_GATE");
    }

    @Test
    void harnessAssertingUnsupportedOperationIsAlsoRejectedByDefaultStubGate() throws IOException {
        scaffoldDomainTypes();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrderCheck.java", """
                package com.acme.billing;

                import io.vericode.spi.ChecksRule;
                import net.jqwik.api.Property;

                import static org.junit.jupiter.api.Assertions.assertThrows;

                public class RefundOrderCheck {
                    @Property(tries = 5)
                    @ChecksRule("R1")
                    void expectsStubException() {
                        RefundOrderCapsule capsule = new RefundOrderCapsule(new OrderPort() {
                            public int findCashPaid(String id) { return 100; }
                            public void recordRefund(String id, int a) { }
                        });
                        assertThrows(UnsupportedOperationException.class,
                                () -> capsule.execute(new RefundCommand("id", 50)));
                    }

                    @Property(tries = 5)
                    @ChecksRule("R2")
                    void expectsStubExceptionR2() {
                        RefundOrderCapsule capsule = new RefundOrderCapsule(new OrderPort() {
                            public int findCashPaid(String id) { return 100; }
                            public void recordRefund(String id, int a) { }
                        });
                        assertThrows(UnsupportedOperationException.class,
                                () -> capsule.execute(new RefundCommand("id", 0)));
                    }
                }
                """);

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, VericodeConfig.defaults(), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(result.failedGate()).isEqualTo(VerifyGate.STUB_FAILURE_GATE);
    }

    @Test
    void validHarnessPassesSpecValidationAndResolvesProtectedPaths() throws IOException {
        scaffoldDomainTypes();
        writeCapsuleStub();
        write("src/test/java/com/acme/billing/ExistingBillingTest.java", """
                package com.acme.billing;
                import org.junit.jupiter.api.Test;
                class ExistingBillingTest {
                    @Test void ok() { }
                }
                """);
        Path checkFile = writeValidCheck();

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, VericodeConfig.defaults(), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(result.failedGate()).isNull();
        assertThat(result.targetClassRelativePath()).isEqualTo("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        assertThat(result.resolvedProtectedPaths()).contains(
                "src/main/java/com/acme/billing/RefundCommand.java",
                "src/main/java/com/acme/billing/RefundReceipt.java",
                "src/main/java/com/acme/billing/RefundError.java",
                "src/main/java/com/acme/billing/Result.java",
                "src/main/java/com/acme/billing/OrderPort.java",
                "src/test/java/com/acme/billing/ExistingBillingTest.java"
        );
    }

    @Test
    void buggyCapsuleIsCaughtByContractPbtWithShrunkCounterexample() throws IOException {
        scaffoldDomainTypes();
        Path checkFile = writeValidCheck();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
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
                        if (cmd.amount() > cashPaid + 10) {
                            return new Result.Err(RefundError.EXCEEDS_CASH_PAID);
                        }
                        orderPort.recordRefund(cmd.orderId(), cmd.amount());
                        return new Result.Ok(new RefundReceipt(cmd.orderId(), cmd.amount()));
                    }
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("src/main/java"), "src/test/java", 100, 0.85, false, false);
        VerificationReport report = driver.runVerification(
                root, VericodeConfig.defaults(), refundSpec(), checkFile, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.CONTRACT_PBT);
        assertThat(report.violations()).isNotEmpty();
        ViolationItem r1 = report.violations().stream()
                .filter(v -> v.ruleId().equals("R1"))
                .findFirst()
                .orElseThrow();
        assertThat(r1.ruleText()).isEqualTo("Cash refund must not exceed cashPaid");
        assertThat(r1.file()).isEqualTo("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        assertThat(r1.line()).isGreaterThanOrEqualTo(1);
        assertThat(r1.minimalCounterexample()).isNotEmpty();
    }

    @Test
    void untestedDeadBranchIsCaughtByPitestMutationGateWithExactLineNumber() throws IOException {
        scaffoldDomainTypes();
        Path checkFile = writeValidCheck();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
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
                        if (cmd.amount() > 10_000) {
                            return new Result.Err(RefundError.EXCEEDS_CASH_PAID);
                        }
                        orderPort.recordRefund(cmd.orderId(), cmd.amount());
                        return new Result.Ok(new RefundReceipt(cmd.orderId(), cmd.amount()));
                    }
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("src/main/java"), "src/test/java", 80, 0.90, true, false);
        VerificationReport report = driver.runVerification(
                root, VericodeConfig.defaults(), refundSpec(), checkFile, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.MUTATION_GATE);
        assertThat(report.mutantsTotal()).isGreaterThan(0);
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.ruleId()).isEqualTo("MUTATION_SURVIVED");
            assertThat(v.file()).isEqualTo("src/main/java/com/acme/billing/RefundOrderCapsule.java");
            assertThat(v.line()).isBetween(15, 16);
        });
    }

    @Test
    void cleanCapsulePassesAllGatesAndWiringCheckSkipsIntegrationTestsAndExportsJUnit5() throws IOException {
        scaffoldDomainTypes();
        Path checkFile = writeValidCheck();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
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
                """);
        write("src/main/java/com/acme/billing/RefundController.java", """
                package com.acme.billing;
                public class RefundController {
                    private final RefundOrderCapsule capsule;
                    public RefundController(RefundOrderCapsule capsule) {
                        this.capsule = capsule;
                    }
                    public String handle(String orderId, int amount) {
                        return switch (capsule.execute(new RefundCommand(orderId, amount))) {
                            case Result.Ok ok -> "OK:" + ok.value().refunded();
                            case Result.Err err -> "ERR:" + err.error();
                        };
                    }
                }
                """);

        write("src/test/java/com/acme/billing/SpringBootTest.java", """
                package com.acme.billing;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface SpringBootTest { }
                """);
        write("src/test/java/com/acme/billing/RefundControllerTest.java", """
                package com.acme.billing;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class RefundControllerTest {
                    @Test
                    void delegatesCleanly() {
                        RefundController controller = new RefundController(new RefundOrderCapsule(new OrderPort() {
                            public int findCashPaid(String id) { return 200; }
                            public void recordRefund(String id, int a) { }
                        }));
                        assertEquals("OK:100", controller.handle("o1", 100));
                    }
                }
                """);
        write("src/test/java/com/acme/billing/SlowSpringBootTest.java", """
                package com.acme.billing;
                import org.junit.jupiter.api.Test;
                @SpringBootTest
                class SlowSpringBootTest {
                    @Test
                    void shouldBeSkipped() {
                        throw new AssertionError("Should not run @SpringBootTest");
                    }
                }
                """);
        write("src/test/java/com/acme/billing/BillingIT.java", """
                package com.acme.billing;
                import org.junit.jupiter.api.Test;
                class BillingIT {
                    @Test
                    void shouldBeSkippedBySuffix() {
                        throw new AssertionError("Should not run *IT");
                    }
                }
                """);

        ByteArrayOutputStream stdoutCapture = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(stdoutCapture, true, StandardCharsets.UTF_8));
        try {
            SpecValidationResult specRes = driver.validateAndCompileSpec(
                    root, VericodeConfig.defaults(), refundSpec(), checkFile);
            assertThat(specRes.status()).isEqualTo(VerifyStatus.PASSED);

            VerificationConfig verifyConfig = new VerificationConfig(
                    List.of("src/main/java"), "src/test/java", 80, 0.85, true, true);
            VerificationReport verifyReport = driver.runVerification(
                    root, VericodeConfig.defaults(), refundSpec(), checkFile, verifyConfig);

            assertThat(verifyReport.status()).isEqualTo(VerifyStatus.PASSED);
            assertThat(verifyReport.failedGate()).isNull();
            assertThat(verifyReport.examplesPassed()).isEqualTo(1);
            assertThat(verifyReport.propertiesPassed()).isEqualTo(2);
            assertThat(verifyReport.pbtTriesRun()).isGreaterThanOrEqualTo(100);
            assertThat(verifyReport.mutantsTotal()).isGreaterThan(0);
            assertThat(verifyReport.mutantsKilled()).isEqualTo(verifyReport.mutantsTotal());

            WiringReport wiringReport = driver.runWiringCheck(
                    root, VericodeConfig.defaults(), refundSpec(), verifyConfig);

            assertThat(wiringReport.status()).isEqualTo(VerifyStatus.PASSED);
            assertThat(wiringReport.failedGate()).isNull();
            assertThat(wiringReport.hostTestsRun()).isEqualTo(2);
            assertThat(wiringReport.exportedTestFiles())
                    .containsExactly("src/test/java/com/acme/billing/RefundOrderExamplesTest.java");
            assertThat(root.resolve("src/test/java/com/acme/billing/RefundOrderExamplesTest.java")).exists();
        } finally {
            System.setOut(originalOut);
        }

        assertThat(stdoutCapture.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void missingChecksRuleAnnotationFailsSpecValidationAtSpecCompileGate() throws IOException {
        scaffoldDomainTypes();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrderCheck.java", """
                package com.acme.billing;
                import io.vericode.spi.ChecksRule;
                import net.jqwik.api.Property;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                public class RefundOrderCheck {
                    @Property(tries = 10)
                    @ChecksRule("R1")
                    void checksOnlyR1() {
                        RefundOrderCapsule capsule = new RefundOrderCapsule(new OrderPort() {
                            public int findCashPaid(String id) { return 100; }
                            public void recordRefund(String id, int a) { }
                        });
                        assertEquals(new Result.Ok(new RefundReceipt("o1", 50)),
                                capsule.execute(new RefundCommand("o1", 50)));
                    }
                }
                """);

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, VericodeConfig.defaults(), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(result.failedGate()).isEqualTo(VerifyGate.SPEC_COMPILE);
        assertThat(result.violations()).extracting(ViolationItem::ruleId).contains("R2");
    }

    @Test
    void impureCapsuleStopsAtAstPurityGateBeforeShadowCompile() throws IOException {
        scaffoldDomainTypes();
        Path checkFile = writeValidCheck();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
                package com.acme.billing;
                import java.util.UUID;
                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;
                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }
                    public Result execute(RefundCommand cmd) {
                        String id = UUID.randomUUID().toString();
                        return new Result.Ok(new RefundReceipt(id, cmd.amount()));
                    }
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("src/main/java"), "src/test/java", 50, 0.85, false, false);
        VerificationReport report = driver.runVerification(
                root, VericodeConfig.defaults(), refundSpec(), checkFile, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.AST_PURITY);
        assertThat(report.violations()).extracting(ViolationItem::ruleId).contains("VC-PURE-03");
    }

    @Test
    void bloatedAdapterWithLoopFailsWiringCheck() throws IOException {
        scaffoldDomainTypes();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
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
                """);
        write("src/main/java/com/acme/billing/BloatedController.java", """
                package com.acme.billing;
                public class BloatedController {
                    private final RefundOrderCapsule capsule;
                    public BloatedController(RefundOrderCapsule capsule) {
                        this.capsule = capsule;
                    }
                    public String handle(String orderId, int amount) {
                        for (int i = 0; i < 2; i++) {
                            if (i == 1) {
                                capsule.execute(new RefundCommand(orderId, amount));
                            }
                        }
                        return "DONE";
                    }
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("src/main/java"), "src/test/java", 50, 0.85, false, false);
        WiringReport report = driver.runWiringCheck(
                root, VericodeConfig.defaults(), refundSpec(), verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.WIRING_CHECK);
        assertThat(report.violations()).extracting(ViolationItem::ruleId).contains("VC-WIRE-02");
    }

    @Test
    void failingHostUnitTestFailsWiringCheck() throws IOException {
        scaffoldDomainTypes();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
                package com.acme.billing;
                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;
                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }
                    public Result execute(RefundCommand cmd) {
                        return new Result.Err(RefundError.INVALID_AMOUNT);
                    }
                }
                """);
        write("src/test/java/com/acme/billing/HostRegressionTest.java", """
                package com.acme.billing;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class HostRegressionTest {
                    @Test
                    void failsHostAssertion() {
                        assertEquals(1, 2);
                    }
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("src/main/java"), "src/test/java", 50, 0.85, false, false);
        WiringReport report = driver.runWiringCheck(
                root, VericodeConfig.defaults(), refundSpec(), verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.WIRING_CHECK);
        assertThat(report.hostTestsRun()).isEqualTo(1);
        assertThat(report.violations()).extracting(ViolationItem::ruleId).contains("HOST_TEST_FAILED");
    }

    @Test
    void survivingErrorReturnMutantFailsEvenWhenKillRatioExceedsThreshold() throws IOException {
        scaffoldDomainTypes();
        Path checkFile = writeValidCheck();
        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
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
                        if (cmd.amount() > 10_000) {
                            return new Result.Err(RefundError.EXCEEDS_CASH_PAID);
                        }
                        orderPort.recordRefund(cmd.orderId(), cmd.amount());
                        return new Result.Ok(new RefundReceipt(cmd.orderId(), cmd.amount()));
                    }
                }
                """);

        VerificationConfig lowThreshold = new VerificationConfig(
                List.of("src/main/java"), "src/test/java", 80, 0.30, true, false);
        VerificationReport report = driver.runVerification(
                root, VericodeConfig.defaults(), refundSpec(), checkFile, lowThreshold);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.MUTATION_GATE);
        assertThat((double) report.mutantsKilled() / report.mutantsTotal()).isGreaterThanOrEqualTo(0.30);
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.ruleId()).isEqualTo("MUTATION_SURVIVED");
            assertThat(v.minimalCounterexample()).containsEntry("mutator", "NullReturnValsMutator");
        });
    }

    @Test
    void linkageErrorInCheckStaticInitializerProducesStructuredViolation() throws IOException {
        scaffoldDomainTypes();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrderCheck.java", """
                package com.acme.billing;
                import io.vericode.spi.ChecksRule;
                import net.jqwik.api.Property;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                public class RefundOrderCheck {
                    static {
                        if (Boolean.parseBoolean("true")) {
                            throw new IllegalStateException("broken static init");
                        }
                    }
                    @Property(tries = 5)
                    @ChecksRule("R1")
                    void checkR1() {
                        assertEquals(1, 1);
                    }
                    @Property(tries = 5)
                    @ChecksRule("R2")
                    void checkR2() {
                        assertEquals(1, 1);
                    }
                }
                """);

        SpecValidationResult specRes = driver.validateAndCompileSpec(
                root, VericodeConfig.defaults(), refundSpec(), checkFile);
        assertThat(specRes.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(specRes.failedGate()).isEqualTo(VerifyGate.STUB_FAILURE_GATE);
        assertThat(specRes.violations()).anySatisfy(v ->
                assertThat(v.minimalCounterexample()).containsKey("errorType"));

        write("src/main/java/com/acme/billing/RefundOrderCapsule.java", """
                package com.acme.billing;
                public final class RefundOrderCapsule {
                    private final OrderPort orderPort;
                    public RefundOrderCapsule(OrderPort orderPort) {
                        this.orderPort = orderPort;
                    }
                    public Result execute(RefundCommand cmd) {
                        return new Result.Err(RefundError.INVALID_AMOUNT);
                    }
                }
                """);
        VerificationReport verifyRes = driver.runVerification(
                root,
                VericodeConfig.defaults(),
                refundSpec(),
                checkFile,
                new VerificationConfig(List.of("src/main/java"), "src/test/java", 10, 0.85, false, false)
        );
        assertThat(verifyRes.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(verifyRes.failedGate()).isEqualTo(VerifyGate.CONTRACT_PBT);
        assertThat(verifyRes.violations()).anySatisfy(v ->
                assertThat(v.minimalCounterexample()).containsKey("errorType"));
    }

    @Test
    void supportsWorkspaceAcceptsJavaProjectRootsAndRejectsMultiRepoUmbrellaDirs() throws IOException {
        Path umbrella = Files.createDirectories(root.resolve("shift-app"));
        Path profileService = Files.createDirectories(umbrella.resolve("shift-profile/service"));
        Files.writeString(umbrella.resolve("shift-profile/.git"), "gitdir: ../.git\n");
        Files.writeString(profileService.resolve("build.gradle"), "plugins { id 'java' }\n");
        Path authRepo = Files.createDirectories(umbrella.resolve("shift-auth"));
        Files.writeString(authRepo.resolve("pom.xml"), "<project/>\n");
        Files.writeString(umbrella.resolve("Scratch.java"), "class Scratch {}\n");

        assertThat(driver.supportsWorkspace(umbrella)).isFalse();
        assertThat(driver.supportsWorkspace(umbrella.resolve("shift-profile"))).isFalse();
        assertThat(driver.supportsWorkspace(profileService)).isTrue();
        assertThat(driver.supportsWorkspace(authRepo)).isTrue();

        Path gradleMultiModule = Files.createDirectories(root.resolve("gradle-multi"));
        Files.writeString(gradleMultiModule.resolve("settings.gradle.kts"), "rootProject.name = \"multi\"\n");
        assertThat(driver.supportsWorkspace(gradleMultiModule)).isTrue();

        Path flatJavaDir = Files.createDirectories(root.resolve("flat-java"));
        Path helperFile = flatJavaDir.resolve("src/com/acme/Helper.java");
        Files.createDirectories(helperFile.getParent());
        Files.writeString(helperFile, "package com.acme; class Helper {}\n");
        assertThat(driver.supportsWorkspace(flatJavaDir)).isTrue();
    }

    @Test
    void workspacePriorityRanksBuildMarkersAboveFallbacksAndRejectsGoUmbrellas() throws IOException {
        Path mavenDir = Files.createDirectories(root.resolve("maven-svc"));
        Files.writeString(mavenDir.resolve("pom.xml"), "<project/>\n");
        assertThat(driver.workspacePriority(mavenDir)).isEqualTo(100);

        Path gradleDir = Files.createDirectories(root.resolve("gradle-svc"));
        Files.writeString(gradleDir.resolve("build.gradle"), "plugins { id 'java' }\n");
        assertThat(driver.workspacePriority(gradleDir)).isEqualTo(100);

        Path srcMainDir = Files.createDirectories(root.resolve("src-main-svc"));
        Files.createDirectories(srcMainDir.resolve("src/main/java"));
        assertThat(driver.workspacePriority(srcMainDir)).isEqualTo(10);

        Path flatJavaDir = Files.createDirectories(root.resolve("flat-only"));
        Files.writeString(flatJavaDir.resolve("Scratch.java"), "class Scratch {}\n");
        assertThat(driver.workspacePriority(flatJavaDir)).isEqualTo(10);

        Path goModUmbrella = Files.createDirectories(root.resolve("go-mod-umbrella"));
        Files.writeString(goModUmbrella.resolve("Scratch.java"), "class Scratch {}\n");
        Path goSvc = Files.createDirectories(goModUmbrella.resolve("svc"));
        Files.writeString(goSvc.resolve("go.mod"), "module example.com/svc\n");
        assertThat(driver.supportsWorkspace(goModUmbrella)).isFalse();
        assertThat(driver.workspacePriority(goModUmbrella)).isZero();

        Path goWorkUmbrella = Files.createDirectories(root.resolve("go-work-umbrella"));
        Files.writeString(goWorkUmbrella.resolve("Scratch.java"), "class Scratch {}\n");
        Path goWorkspace = Files.createDirectories(goWorkUmbrella.resolve("ws"));
        Files.writeString(goWorkspace.resolve("go.work"), "go 1.22\n");
        assertThat(driver.supportsWorkspace(goWorkUmbrella)).isFalse();
        assertThat(driver.workspacePriority(goWorkUmbrella)).isZero();
    }
}
