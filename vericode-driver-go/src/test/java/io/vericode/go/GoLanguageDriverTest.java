package io.vericode.go;

import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.ExampleDef;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.ProjectState.ProjectMode;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GoLanguageDriverTest {

    @TempDir
    Path root;

    private final GoLanguageDriver driver = new GoLanguageDriver();

    private Path write(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private PassportSpec refundSpec() {
        return new PassportSpec(
                "RefundOrder",
                "internal/billing/refund_capsule.go",
                "ExecuteRefund",
                "Refund order up to cash paid amount",
                new SignatureSpec("RefundCommand", "RefundReceipt", "error", null),
                List.of(new EffectAllowance("OrderPort", List.of("FindCashPaid", "RecordRefund"))),
                List.of(
                        new RuleDef("R1", "Cash refund must not exceed cashPaid"),
                        new RuleDef("R2", "Non-positive refund amount returns ErrInvalidAmount without calling RecordRefund")
                ),
                List.of(new ExampleDef(
                        "EX1",
                        "Rejects refund exceeding cashPaid",
                        Map.of("orderId", "ord-1", "amount", 600, "cashPaid", 500),
                        Map.of("error", "ErrExceedsCashPaid")
                ))
        );
    }

    private void scaffoldModuleBase() throws IOException {
        write("go.mod", """
                module example.com/billing

                go 1.22
                """);
        write("internal/ports/order_port.go", """
                package ports

                type OrderPort interface {
                    FindCashPaid(orderID string) (int64, error)
                    RecordRefund(orderID string, amount int64) error
                }
                """);
        write("internal/billing/legacy_test.go", """
                package billing

                import (
                    "flag"
                    "os"
                    "testing"
                )

                func TestMain(m *testing.M) {
                    flag.Parse()
                    if !testing.Short() {
                        os.Exit(42)
                    }
                    os.Exit(m.Run())
                }

                func TestLegacyBillingRegression(t *testing.T) {}
                """);
    }

    private void writeCapsuleStub() throws IOException {
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "example.com/billing/internal/ports"
                )

                var (
                    ErrInvalidAmount   = errors.New("invalid amount")
                    ErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    panic("stub")
                }
                """);
    }

    private Path writeValidCheck() throws IOException {
        return write(".vericode/harnesses/RefundOrder_check_test.go", """
                package billing

                import (
                    "errors"
                    "testing"
                )

                type stubOrderPort struct {
                    cashPaid  int64
                    recorded  int64
                    findErr   error
                    recordErr error
                }

                func (s *stubOrderPort) FindCashPaid(orderID string) (int64, error) {
                    if s.findErr != nil {
                        return 0, s.findErr
                    }
                    return s.cashPaid, nil
                }

                func (s *stubOrderPort) RecordRefund(orderID string, amount int64) error {
                    if s.recordErr != nil {
                        return s.recordErr
                    }
                    s.recorded += amount
                    return nil
                }

                func TestEX1_RejectsExceedingCashPaid(t *testing.T) {
                    port := &stubOrderPort{cashPaid: 500}
                    _, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: 600}, port)
                    if !errors.Is(err, ErrExceedsCashPaid) {
                        t.Fatalf("expected ErrExceedsCashPaid, got %v", err)
                    }
                    if port.recorded != 0 {
                        t.Fatalf("expected 0 recorded, got %d", port.recorded)
                    }
                }

                func TestEX2_PropagatesPortErrors(t *testing.T) {
                    boom := errors.New("db down")
                    _, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: 100}, &stubOrderPort{findErr: boom})
                    if !errors.Is(err, boom) {
                        t.Fatalf("expected findErr %v, got %v", boom, err)
                    }
                    _, err = ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: 100}, &stubOrderPort{cashPaid: 500, recordErr: boom})
                    if !errors.Is(err, boom) {
                        t.Fatalf("expected recordErr %v, got %v", boom, err)
                    }
                }

                //vericode:rule R1
                func TestRuleR1_CashLimitProperty(t *testing.T) {
                    vcForAll(t, "R1", func(c *VcCheck, in struct {
                        CashPaid int64
                        Amount   int64
                    }) {
                        if in.CashPaid < 1 || in.CashPaid > 1000 || in.Amount < 1 || in.Amount > 1500 {
                            return
                        }
                        port := &stubOrderPort{cashPaid: in.CashPaid}
                        res, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: in.Amount}, port)
                        if in.Amount > in.CashPaid {
                            c.Assert(errors.Is(err, ErrExceedsCashPaid), "expected ErrExceedsCashPaid when amount %d > cashPaid %d", in.Amount, in.CashPaid)
                            c.Assert(port.recorded == 0, "expected no refund recorded")
                        } else {
                            c.Assert(err == nil, "unexpected err: %v", err)
                            c.Assert(res.Refunded == in.Amount && port.recorded == in.Amount, "expected refunded=%d", in.Amount)
                        }
                    })
                }

                //vericode:rule R2
                func TestRuleR2_NonPositiveRejected(t *testing.T) {
                    vcForAll(t, "R2", func(c *VcCheck, in struct {
                        CashPaid int64
                        Amount   int64
                    }) {
                        if in.CashPaid < 0 || in.CashPaid > 500 || in.Amount > 0 {
                            return
                        }
                        port := &stubOrderPort{cashPaid: in.CashPaid}
                        _, err := ExecuteRefund(RefundCommand{OrderID: "ord-1", Amount: in.Amount}, port)
                        c.Assert(errors.Is(err, ErrInvalidAmount), "expected ErrInvalidAmount for amount %d", in.Amount)
                        c.Assert(port.recorded == 0, "expected 0 recorded")
                    })
                }
                """);
    }

    @Test
    void serviceLoaderRegistersGoLanguageDriverAndExposesGoDefaults() throws IOException {
        List<LanguageDriver> loaded = ServiceLoader.load(LanguageDriver.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        assertThat(loaded).anySatisfy(d -> {
            assertThat(d).isInstanceOf(GoLanguageDriver.class);
            assertThat(d.languageId()).isEqualTo("go");
            assertThat(d.harnessRelativePath("RefundOrder"))
                    .isEqualTo(".vericode/harnesses/RefundOrder_check_test.go");
            VericodeConfig cfg = d.defaultConfig(ProjectMode.TEAM);
            assertThat(cfg.mode()).isEqualTo(ProjectMode.TEAM);
            assertThat(cfg.sourceRoots()).containsExactly(".");
            assertThat(cfg.testSourceRoot()).isEqualTo(".");
        });

        Path goModule = Files.createDirectories(root.resolve("svc"));
        Files.writeString(goModule.resolve("go.mod"), "module example.com/svc\n", StandardCharsets.UTF_8);
        assertThat(driver.supportsWorkspace(goModule)).isTrue();
        assertThat(driver.workspacePriority(goModule)).isEqualTo(100);

        Path goWorkOnly = Files.createDirectories(root.resolve("umbrella"));
        Files.writeString(goWorkOnly.resolve("go.work"), "go 1.22\nuse ../svc\n", StandardCharsets.UTF_8);
        assertThat(driver.supportsWorkspace(goWorkOnly)).isFalse();
        assertThat(driver.workspacePriority(goWorkOnly)).isEqualTo(0);

        Path fakeHome = Files.createDirectories(root.resolve("fake-home"));
        Files.writeString(fakeHome.resolve("go.mod"), "module example.com/home\n", StandardCharsets.UTF_8);
        String prevHome = System.getProperty("user.home");
        System.setProperty("user.home", fakeHome.toAbsolutePath().normalize().toString());
        try {
            assertThat(driver.supportsWorkspace(fakeHome)).isFalse();
            assertThat(driver.workspacePriority(fakeHome)).isEqualTo(0);
        } finally {
            if (prevHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", prevHome);
            }
        }
    }

    @Test
    void vacuousHarnessIsRejectedByStubFailureGate() throws IOException {
        scaffoldModuleBase();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrder_check_test.go", """
                package billing

                import "testing"

                //vericode:rule R1
                func TestVacuousR1(t *testing.T) {
                    vcForAll(t, "R1", func(c *VcCheck, in struct{ Amount int64 }) {
                        c.Assert(true, "vacuous")
                    })
                }

                //vericode:rule R2
                func TestVacuousR2(t *testing.T) {
                    if 1+1 != 2 {
                        t.Fatal("unreachable")
                    }
                }
                """);

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(result.failedGate()).isEqualTo(VerifyGate.STUB_FAILURE_GATE);
        assertThat(result.violations()).extracting(ViolationItem::ruleId).contains("STUB_FAILURE_GATE");
    }

    @Test
    void harnessPassingOnNilErrorStubIsRejectedByStubFailureGate() throws IOException {
        scaffoldModuleBase();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrder_check_test.go", """
                package billing

                import "testing"

                type okPort struct{}

                func (okPort) FindCashPaid(string) (int64, error) { return 100, nil }
                func (okPort) RecordRefund(string, int64) error   { return nil }

                //vericode:rule R1
                func TestOnlyChecksNilErrOnPositive(t *testing.T) {
                    _, err := ExecuteRefund(RefundCommand{OrderID: "o1", Amount: 50}, okPort{})
                    if err != nil {
                        t.Fatalf("unexpected err: %v", err)
                    }
                }

                //vericode:rule R2
                func TestOnlyChecksNilErrR2(t *testing.T) {
                    _, err := ExecuteRefund(RefundCommand{OrderID: "o1", Amount: 10}, okPort{})
                    if err != nil {
                        t.Fatalf("unexpected err: %v", err)
                    }
                }
                """);

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(result.failedGate()).isEqualTo(VerifyGate.STUB_FAILURE_GATE);
    }

    @Test
    void missingRuleCoverageFailsSpecCompileGate() throws IOException {
        scaffoldModuleBase();
        writeCapsuleStub();
        Path checkFile = write(".vericode/harnesses/RefundOrder_check_test.go", """
                package billing

                import "testing"

                //vericode:rule R1
                func TestOnlyR1(t *testing.T) {
                    t.Fatalf("missing R2")
                }
                """);

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile);

        assertThat(result.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(result.failedGate()).isEqualTo(VerifyGate.SPEC_COMPILE);
        assertThat(result.violations()).extracting(ViolationItem::ruleId).contains("R2");
    }

    @Test
    void validHarnessPassesSpecValidationAndPopulatesProtectedPaths() throws IOException {
        scaffoldModuleBase();
        writeCapsuleStub();
        Path checkFile = writeValidCheck();

        SpecValidationResult result = driver.validateAndCompileSpec(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile);

        assertThat(result.status())
                .withFailMessage("Expected PASSED at %s but got violations: %s", result.failedGate(), result.violations())
                .isEqualTo(VerifyStatus.PASSED);
        assertThat(result.failedGate()).isNull();
        assertThat(result.targetClassRelativePath()).isEqualTo("internal/billing/refund_capsule.go");
        assertThat(result.resolvedProtectedPaths()).contains(
                "internal/ports/order_port.go",
                "internal/billing/legacy_test.go"
        );
    }

    @Test
    void buggyCapsuleFailsContractPbtWithShrunkCounterexampleAndLeavesZeroPkgArtifacts() throws IOException {
        scaffoldModuleBase();
        Path checkFile = writeValidCheck();
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "example.com/billing/internal/ports"
                )

                var (
                    ErrInvalidAmount   = errors.New("invalid amount")
                    ErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    if cmd.Amount <= 0 {
                        return RefundReceipt{}, ErrInvalidAmount
                    }
                    cashPaid, err := port.FindCashPaid(cmd.OrderID)
                    if err != nil {
                        return RefundReceipt{}, err
                    }
                    if cmd.Amount > cashPaid+10 {
                        return RefundReceipt{}, ErrExceedsCashPaid
                    }
                    if err := port.RecordRefund(cmd.OrderID, cmd.Amount); err != nil {
                        return RefundReceipt{}, err
                    }
                    return RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("."), ".", 250, 0.85, false, false);
        VerificationReport report = driver.runVerification(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate())
                .withFailMessage("violations: %s", report.violations())
                .isEqualTo(VerifyGate.CONTRACT_PBT);
        ViolationItem r1 = report.violations().stream()
                .filter(v -> v.ruleId().equals("R1"))
                .findFirst()
                .orElseThrow();
        assertThat(r1.ruleText()).isEqualTo("Cash refund must not exceed cashPaid");
        assertThat(r1.file()).isEqualTo("internal/billing/refund_capsule.go");
        assertThat(r1.minimalCounterexample()).containsKeys("CashPaid", "Amount");
        long cashPaid = ((Number) r1.minimalCounterexample().get("CashPaid")).longValue();
        long amount = ((Number) r1.minimalCounterexample().get("Amount")).longValue();
        assertThat(amount).isGreaterThan(cashPaid);
        assertThat(amount).isLessThanOrEqualTo(cashPaid + 10);

        try (Stream<Path> pkgFiles = Files.list(root.resolve("internal/billing"))) {
            assertThat(pkgFiles.map(p -> p.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("refund_capsule.go", "legacy_test.go");
        }
    }

    @Test
    void impureCapsuleStopsAtAstPurityGate() throws IOException {
        scaffoldModuleBase();
        Path checkFile = writeValidCheck();
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "time"
                    "example.com/billing/internal/ports"
                )

                var (
                    ErrInvalidAmount   = errors.New("invalid amount")
                    ErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    _ = time.Now()
                    return RefundReceipt{}, ErrInvalidAmount
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("."), ".", 50, 0.85, false, false);
        VerificationReport report = driver.runVerification(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.AST_PURITY);
        assertThat(report.violations()).extracting(ViolationItem::ruleId).contains("VC-PURE-03");
    }

    @Test
    void untestedDeadBranchAndSurvivingErrorReturnFailMutationGateWithExactLine() throws IOException {
        scaffoldModuleBase();
        Path checkFile = writeValidCheck();
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "example.com/billing/internal/ports"
                )

                var (
                    ErrInvalidAmount   = errors.New("invalid amount")
                    ErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    if cmd.Amount <= 0 {
                        return RefundReceipt{}, ErrInvalidAmount
                    }
                    cashPaid, err := port.FindCashPaid(cmd.OrderID)
                    if err != nil {
                        return RefundReceipt{}, err
                    }
                    if cmd.Amount > cashPaid {
                        return RefundReceipt{}, ErrExceedsCashPaid
                    }
                    if cmd.Amount > 50000 {
                        return RefundReceipt{}, ErrExceedsCashPaid
                    }
                    if err := port.RecordRefund(cmd.OrderID, cmd.Amount); err != nil {
                        return RefundReceipt{}, err
                    }
                    return RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """);

        VerificationConfig lowThreshold = new VerificationConfig(
                List.of("."), ".", 120, 0.10, true, false);
        VerificationReport report = driver.runVerification(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile, lowThreshold);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate())
                .withFailMessage("violations: %s", report.violations())
                .isEqualTo(VerifyGate.MUTATION_GATE);
        assertThat(report.mutantsTotal()).isGreaterThan(0);
        assertThat((double) report.mutantsKilled() / report.mutantsTotal()).isGreaterThanOrEqualTo(0.10);
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.ruleId()).isEqualTo("MUTATION_SURVIVED");
            assertThat(v.file()).isEqualTo("internal/billing/refund_capsule.go");
            assertThat(v.line()).isEqualTo(35);
            assertThat(v.minimalCounterexample()).containsEntry("isErrorReturn", true);
        });
    }

    @Test
    void cleanCapsulePassesAllGatesExportsExamplesRunsLegacyTestAndKeepsStdoutPure() throws IOException {
        scaffoldModuleBase();
        Path checkFile = writeValidCheck();
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "example.com/billing/internal/ports"
                )

                var (
                    ErrInvalidAmount   = errors.New("invalid amount")
                    ErrExceedsCashPaid = errors.New("exceeds cash paid")
                )

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    if cmd.Amount <= 0 {
                        return RefundReceipt{}, ErrInvalidAmount
                    }
                    cashPaid, err := port.FindCashPaid(cmd.OrderID)
                    if err != nil {
                        return RefundReceipt{}, err
                    }
                    if cmd.Amount > cashPaid {
                        return RefundReceipt{}, ErrExceedsCashPaid
                    }
                    if err := port.RecordRefund(cmd.OrderID, cmd.Amount); err != nil {
                        return RefundReceipt{}, err
                    }
                    return RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """);
        write("internal/httpapi/handler.go", """
                package httpapi

                import (
                    "example.com/billing/internal/billing"
                    "example.com/billing/internal/ports"
                )

                func HandleRefund(orderID string, amount int64, port ports.OrderPort) (billing.RefundReceipt, error) {
                    return billing.ExecuteRefund(billing.RefundCommand{OrderID: orderID, Amount: amount}, port)
                }
                """);

        ByteArrayOutputStream stdoutCapture = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(stdoutCapture, true, StandardCharsets.UTF_8));
        try {
            SpecValidationResult specRes = driver.validateAndCompileSpec(
                    root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile);
            assertThat(specRes.status())
                    .withFailMessage("specRes failed at %s: %s", specRes.failedGate(), specRes.violations())
                    .isEqualTo(VerifyStatus.PASSED);

            VerificationConfig verifyConfig = new VerificationConfig(
                    List.of("."), ".", 120, 0.85, true, true);
            VerificationReport verifyReport = driver.runVerification(
                    root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile, verifyConfig);

            assertThat(verifyReport.status())
                    .withFailMessage("verifyReport failed at %s: %s", verifyReport.failedGate(), verifyReport.violations())
                    .isEqualTo(VerifyStatus.PASSED);
            assertThat(verifyReport.failedGate()).isNull();
            assertThat(verifyReport.examplesPassed()).isEqualTo(2);
            assertThat(verifyReport.propertiesPassed()).isEqualTo(2);
            assertThat(verifyReport.pbtTriesRun()).isEqualTo(240);
            assertThat(verifyReport.mutantsTotal()).isGreaterThan(0);
            assertThat((double) verifyReport.mutantsKilled() / verifyReport.mutantsTotal()).isGreaterThanOrEqualTo(0.85);

            try (Stream<Path> pkgFiles = Files.list(root.resolve("internal/billing"))) {
                assertThat(pkgFiles.map(p -> p.getFileName().toString()).toList())
                        .containsExactlyInAnyOrder("refund_capsule.go", "legacy_test.go");
            }

            WiringReport wiringReport = driver.runWiringCheck(
                    root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), verifyConfig);

            assertThat(wiringReport.status()).isEqualTo(VerifyStatus.PASSED);
            assertThat(wiringReport.failedGate()).isNull();
            assertThat(wiringReport.exportedTestFiles())
                    .containsExactly("internal/billing/refund_order_examples_test.go");
            assertThat(root.resolve("internal/billing/refund_order_examples_test.go")).isRegularFile();
            assertThat(wiringReport.hostTestsRun()).isEqualTo(2);
        } finally {
            System.setOut(originalOut);
        }

        assertThat(stdoutCapture.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void bloatedAdapterAndFailingHostTestFailWiringCheck() throws IOException {
        scaffoldModuleBase();
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "example.com/billing/internal/ports"
                )

                var ErrInvalidAmount = errors.New("invalid amount")

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    if cmd.Amount <= 0 {
                        return RefundReceipt{}, ErrInvalidAmount
                    }
                    return RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """);
        Path bloated = write("internal/httpapi/bloated.go", """
                package httpapi

                import (
                    "example.com/billing/internal/billing"
                    "example.com/billing/internal/ports"
                )

                func HandleBatch(amounts []int64, port ports.OrderPort) error {
                    for _, a := range amounts {
                        if _, err := billing.ExecuteRefund(billing.RefundCommand{OrderID: "o", Amount: a}, port); err != nil {
                            return err
                        }
                    }
                    return nil
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("."), ".", 50, 0.85, false, false);
        WiringReport bloatedReport = driver.runWiringCheck(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), verifyConfig);

        assertThat(bloatedReport.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(bloatedReport.failedGate()).isEqualTo(VerifyGate.WIRING_CHECK);
        assertThat(bloatedReport.violations()).extracting(ViolationItem::ruleId).contains("VC-WIRE-02");

        Files.deleteIfExists(bloated);
        write("internal/billing/regression_test.go", """
                package billing

                import "testing"

                func TestFailingHostCheck(t *testing.T) {
                    t.Fatalf("host test broke")
                }
                """);

        WiringReport hostFailReport = driver.runWiringCheck(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), verifyConfig);

        assertThat(hostFailReport.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(hostFailReport.failedGate()).isEqualTo(VerifyGate.WIRING_CHECK);
        assertThat(hostFailReport.hostTestsRun()).isGreaterThanOrEqualTo(1);
        assertThat(hostFailReport.violations()).extracting(ViolationItem::ruleId).contains("HOST_TEST_FAILED");
    }

    @Test
    void driverSucceedsWhenDefaultGoCacheIsUnwritable() throws IOException {
        scaffoldModuleBase();
        writeCapsuleStub();
        Path checkFile = writeValidCheck();

        Path blockedCache = Files.writeString(root.resolve("blocked-gocache"), "file", StandardCharsets.UTF_8);
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.put("GOCACHE", blockedCache.toString());
        env.put("GOPATH", blockedCache.toString());
        GoLanguageDriver isolatedDriver = new GoLanguageDriver(new GoToolchainEnv(env));

        SpecValidationResult specRes = isolatedDriver.validateAndCompileSpec(
                root, isolatedDriver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile);
        assertThat(specRes.status())
                .withFailMessage("isolated specRes failed at %s: %s", specRes.failedGate(), specRes.violations())
                .isEqualTo(VerifyStatus.PASSED);
        assertThat(Files.isDirectory(root.resolve(".vericode/cache/go-build"))).isTrue();
    }

    @Test
    void nonFiniteFloatAndNonJsonFieldsCounterexampleEmitsValidVericodeFailJson() throws IOException {
        scaffoldModuleBase();
        write("internal/billing/refund_capsule.go", """
                package billing

                import "example.com/billing/internal/ports"

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    return RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """);
        Path checkFile = write(".vericode/harnesses/RefundOrder_check_test.go", """
                package billing

                import (
                    "math"
                    "testing"
                )

                //vericode:rule R1
                func TestNonFiniteCounterexample(t *testing.T) {
                    bad := struct {
                        NaNVal float64
                        InfVal float64
                        NegInf float64
                        Fn     func()
                        Counts map[int]string
                    }{
                        NaNVal: math.NaN(),
                        InfVal: math.Inf(1),
                        NegInf: math.Inf(-1),
                        Fn:     func() {},
                        Counts: map[int]string{1: "a"},
                    }
                    vcEmitFailAndFatal(t, "R1", bad, "non-finite failure")
                }

                //vericode:rule R2
                func TestR2Pass(t *testing.T) {
                    t.Log("ok")
                }
                """);

        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("."), ".", 20, 0.85, false, false);
        VerificationReport report = driver.runVerification(
                root, driver.defaultConfig(ProjectMode.SOLO), refundSpec(), checkFile, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.CONTRACT_PBT);
        ViolationItem r1 = report.violations().stream()
                .filter(v -> v.ruleId().equals("R1"))
                .findFirst()
                .orElseThrow();
        assertThat(r1.ruleText()).isEqualTo("Cash refund must not exceed cashPaid");
        assertThat(r1.minimalCounterexample())
                .containsEntry("NaNVal", "NaN")
                .containsEntry("InfVal", "+Inf")
                .containsEntry("NegInf", "-Inf")
                .containsKey("Fn")
                .containsKey("Counts");
    }

    @Test
    void directoryFormTargetClassFlagsThickAdapterInWiringCheck() throws IOException {
        scaffoldModuleBase();
        write("internal/billing/refund_capsule.go", """
                package billing

                import (
                    "errors"
                    "example.com/billing/internal/ports"
                )

                var ErrInvalidAmount = errors.New("invalid amount")

                type RefundCommand struct {
                    OrderID string
                    Amount  int64
                }

                type RefundReceipt struct {
                    OrderID  string
                    Refunded int64
                }

                func ExecuteRefund(cmd RefundCommand, port ports.OrderPort) (RefundReceipt, error) {
                    if cmd.Amount <= 0 {
                        return RefundReceipt{}, ErrInvalidAmount
                    }
                    return RefundReceipt{OrderID: cmd.OrderID, Refunded: cmd.Amount}, nil
                }
                """);
        write("internal/httpapi/bloated.go", """
                package httpapi

                import (
                    "example.com/billing/internal/billing"
                    "example.com/billing/internal/ports"
                )

                func HandleBatch(amounts []int64, port ports.OrderPort) error {
                    for _, a := range amounts {
                        if a > 0 && a < 100 && a != 10 && a != 20 {
                            if _, err := billing.ExecuteRefund(billing.RefundCommand{OrderID: "o", Amount: a}, port); err != nil {
                                return err
                            }
                        }
                    }
                    return nil
                }
                """);

        PassportSpec dirTargetSpec = new PassportSpec(
                "RefundOrder",
                "internal/billing",
                "ExecuteRefund",
                refundSpec().intent(),
                refundSpec().signature(),
                refundSpec().effects(),
                refundSpec().rules(),
                refundSpec().examples()
        );
        VerificationConfig verifyConfig = new VerificationConfig(
                List.of("."), ".", 50, 0.85, false, false);

        WiringReport report = driver.runWiringCheck(
                root, driver.defaultConfig(ProjectMode.SOLO), dirTargetSpec, verifyConfig);

        assertThat(report.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(report.failedGate()).isEqualTo(VerifyGate.WIRING_CHECK);
        assertThat(report.violations()).extracting(ViolationItem::ruleId)
                .contains("VC-WIRE-01", "VC-WIRE-02");
    }

    @Test
    void discoverSourceFilesIndexesSymlinkedWorkspaceRootButSkipsNestedSymlinks() throws IOException {
        Path outside = Files.createDirectories(root.resolve("outside"));
        Path outsideFile = Files.writeString(outside.resolve("secret.go"), "package outside\n", StandardCharsets.UTF_8);

        Path realWs = Files.createDirectories(root.resolve("real-ws"));
        Files.writeString(realWs.resolve("go.mod"), "module example.com/sym\n\ngo 1.22\n", StandardCharsets.UTF_8);
        Path pkgDir = Files.createDirectories(realWs.resolve("internal"));
        Files.writeString(pkgDir.resolve("app.go"), "package sym\nfunc Hello() {}\n", StandardCharsets.UTF_8);
        Files.writeString(pkgDir.resolve("app_test.go"), "package sym\n", StandardCharsets.UTF_8);
        Files.createSymbolicLink(pkgDir.resolve("linked_dir"), outside);
        Files.createSymbolicLink(pkgDir.resolve("linked_file.go"), outsideFile);

        Path linkWs = Files.createSymbolicLink(root.resolve("link-ws"), realWs);

        List<Path> discovered = driver.discoverSourceFiles(linkWs, driver.defaultConfig(ProjectMode.SOLO));
        assertThat(discovered).containsExactly(linkWs.resolve("internal/app.go"));
    }

    @Test
    void resolveTargetFileRejectsTraversalAndSymlinkEscapes() throws IOException {
        Path outside = Files.createDirectories(root.resolve("outside"));
        Path outsideGo = Files.writeString(outside.resolve("evil.go"), "package evil\n", StandardCharsets.UTF_8);

        Path ws = Files.createDirectories(root.resolve("ws"));
        Files.createDirectories(ws.resolve("internal"));
        Files.createSymbolicLink(ws.resolve("internal/escape.go"), outsideGo);
        Files.createSymbolicLink(ws.resolve("internal/escape_dir"), outside);

        PassportSpec relTraversal = new PassportSpec(
                "Evil", "../outside/evil.go", "Run", "Evil", null, List.of(), List.of(), List.of());
        PassportSpec nestedTraversal = new PassportSpec(
                "Evil", "internal/../../outside/evil.go", "Run", "Evil", null, List.of(), List.of(), List.of());
        PassportSpec absTraversal = new PassportSpec(
                "Evil", outsideGo.toAbsolutePath().toString(), "Run", "Evil", null, List.of(), List.of(), List.of());
        PassportSpec symlinkFileEscape = new PassportSpec(
                "Evil", "internal/escape.go", "Run", "Evil", null, List.of(), List.of(), List.of());
        PassportSpec symlinkDirEscape = new PassportSpec(
                "Evil", "internal/escape_dir", "Run", "Evil", null, List.of(), List.of(), List.of());

        assertThatThrownBy(() -> GoLanguageDriver.resolveTargetFile(ws, relTraversal))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GoLanguageDriver.resolveTargetFile(ws, nestedTraversal))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GoLanguageDriver.resolveTargetFile(ws, absTraversal))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GoLanguageDriver.resolveTargetFile(ws, symlinkFileEscape))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GoLanguageDriver.resolveTargetFile(ws, symlinkDirEscape))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
