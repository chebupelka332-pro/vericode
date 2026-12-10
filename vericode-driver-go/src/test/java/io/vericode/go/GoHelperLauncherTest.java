package io.vericode.go;

import io.vericode.go.GoHelperModels.MutantPlan;
import io.vericode.go.GoHelperModels.MutantSite;
import io.vericode.go.GoHelperModels.StubVariants;
import io.vericode.spi.model.GraphModels.EdgeKind;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class GoHelperLauncherTest {

    @TempDir
    Path tempDir;

    private GoHelperLauncher newIsolatedLauncher() throws IOException {
        Path vault = Files.createDirectories(tempDir.resolve("vault"));
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.put("VERICODE_VAULT_DIR", vault.toString());
        GoToolchainEnv toolchainEnv = new GoToolchainEnv(env);
        return new GoHelperLauncher(toolchainEnv, env);
    }

    @Test
    void helperSourceFilesListMatchesAllGoResources() throws IOException {
        Path resDir = Path.of("src/main/resources/go-helper");
        try (Stream<Path> files = Files.list(resDir)) {
            List<String> actualGoFiles = files
                    .filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".go"))
                    .toList();
            assertThat(GoHelperLauncher.HELPER_SOURCE_FILES).containsExactlyInAnyOrderElementsOf(actualGoFiles);
        }
    }

    @Test
    void toolchainEnvRedirectsUnwritableGoCacheAndPreservesGoModCache() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-env"));
        Path readOnlyFileAsCache = tempDir.resolve("not-a-dir-gocache");
        Files.writeString(readOnlyFileAsCache, "blocked", StandardCharsets.UTF_8);
        Path fakeModCache = Files.createDirectories(tempDir.resolve("fake-mod-cache"));

        Map<String, String> baseEnv = new LinkedHashMap<>(System.getenv());
        baseEnv.put("GOCACHE", readOnlyFileAsCache.toString());
        baseEnv.put("GOMODCACHE", fakeModCache.toString());
        baseEnv.put("GOPATH", readOnlyFileAsCache.toString());

        GoToolchainEnv envHelper = new GoToolchainEnv(baseEnv);
        assertThat(envHelper.findGoBinary()).isPresent();

        Map<String, String> built = envHelper.buildGoEnv(workspace);
        assertThat(Path.of(built.get("GOCACHE")))
                .isEqualTo(workspace.resolve(".vericode/cache/go-build").toAbsolutePath().normalize());
        assertThat(Path.of(built.get("GOPATH")))
                .isEqualTo(workspace.resolve(".vericode/cache/gopath").toAbsolutePath().normalize());
        assertThat(Path.of(built.get("GOMODCACHE")))
                .isEqualTo(fakeModCache.toAbsolutePath().normalize());
    }

    @Test
    void ensureCompiledHelperIgnoresBrokenGoWorkAndCachesBinary() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-gowork"));
        Files.writeString(workspace.resolve("go.work"), "go 1.22\nuse ./nonexistent-dir\n", StandardCharsets.UTF_8);

        GoHelperLauncher launcher = newIsolatedLauncher();
        Path bin1 = launcher.ensureCompiledHelper(workspace);
        Path bin2 = launcher.ensureCompiledHelper(workspace);

        assertThat(bin1).isRegularFile();
        assertThat(Files.isExecutable(bin1)).isTrue();
        assertThat(bin2).isEqualTo(bin1);
    }

    @Test
    void indexFilesExtractsStructsEntitiesPortsMethodsEndpointsAndEdges() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws-index"));
        Files.writeString(ws.resolve("go.mod"), "module example.com/shop\n\ngo 1.22\n", StandardCharsets.UTF_8);

        Path portsFile = ws.resolve("internal/ports/order_port.go");
        Files.createDirectories(portsFile.getParent());
        Files.writeString(portsFile, """
                package ports

                type OrderEntity struct {
                    ID string `db:"id"`
                }

                type OrderPort interface {
                    FindByID(id string) (OrderEntity, error)
                }
                """, StandardCharsets.UTF_8);

        Path capsuleFile = ws.resolve("internal/billing/refund.go");
        Files.createDirectories(capsuleFile.getParent());
        Files.writeString(capsuleFile, """
                package billing

                import "example.com/shop/internal/ports"

                type RefundCmd struct {
                    OrderID string
                }

                type RefundOut struct {
                    OK bool
                }

                func ExecuteRefund(cmd RefundCmd, port ports.OrderPort) (RefundOut, error) {
                    _, err := port.FindByID(cmd.OrderID)
                    return RefundOut{OK: err == nil}, err
                }
                """, StandardCharsets.UTF_8);

        Path httpFile = ws.resolve("internal/http/handler.go");
        Files.createDirectories(httpFile.getParent());
        Files.writeString(httpFile, """
                package httpapi

                import (
                    "net/http"
                    "example.com/shop/internal/billing"
                    "example.com/shop/internal/ports"
                )

                type Cache interface {
                    Get(key string) string
                }

                func ReadCache(c Cache) string {
                    return c.Get("user:1")
                }

                func RegisterRoutes(mux *http.ServeMux) {
                    mux.HandleFunc("/refund", func(w http.ResponseWriter, r *http.Request) {})
                }

                func HandleRefund(w http.ResponseWriter, r *http.Request, port ports.OrderPort) {
                    _, _ = billing.ExecuteRefund(billing.RefundCmd{OrderID: "1"}, port)
                }
                """, StandardCharsets.UTF_8);

        Path ignoredTest = ws.resolve("internal/billing/refund_test.go");
        Files.writeString(ignoredTest, "package billing\nfunc TestIgnored() {}\n", StandardCharsets.UTF_8);

        GoHelperLauncher launcher = newIsolatedLauncher();
        GraphDelta delta = launcher.indexFiles(
                ws,
                List.of(portsFile, capsuleFile, httpFile, ignoredTest),
                List.of("internal/old.go")
        );

        assertThat(delta.deletedRelativePaths()).containsExactly("internal/old.go");
        assertThat(delta.upsertedFiles()).hasSize(3);

        IndexedFileDelta portsDelta = delta.upsertedFiles().stream()
                .filter(d -> d.relativePath().equals("internal/ports/order_port.go"))
                .findFirst().orElseThrow();
        assertThat(portsDelta.nodes()).anyMatch(n -> n.name().equals("OrderEntity") && n.kind() == NodeKind.ENTITY);
        assertThat(portsDelta.nodes()).anyMatch(n -> n.name().equals("OrderPort") && n.kind() == NodeKind.EFFECT_PORT);

        IndexedFileDelta billingDelta = delta.upsertedFiles().stream()
                .filter(d -> d.relativePath().equals("internal/billing/refund.go"))
                .findFirst().orElseThrow();
        assertThat(billingDelta.nodes()).anyMatch(n -> n.name().equals("RefundCmd") && n.kind() == NodeKind.RECORD_DTO);
        assertThat(billingDelta.nodes()).anyMatch(n -> n.name().equals("ExecuteRefund") && n.kind() == NodeKind.METHOD);
        assertThat(billingDelta.edges()).anyMatch(e -> e.kind() == EdgeKind.ACCEPTS_TYPE && e.toId().equals("internal/billing.RefundCmd"));
        assertThat(billingDelta.edges()).anyMatch(e -> e.kind() == EdgeKind.RETURNS_TYPE && e.toId().equals("internal/billing.RefundOut"));
        assertThat(billingDelta.edges()).anyMatch(e -> e.kind() == EdgeKind.CALLS && e.toId().equals("internal/ports.OrderPort.FindByID"));

        IndexedFileDelta httpDelta = delta.upsertedFiles().stream()
                .filter(d -> d.relativePath().equals("internal/http/handler.go"))
                .findFirst().orElseThrow();
        assertThat(httpDelta.nodes()).anyMatch(n -> n.name().equals("ReadCache") && n.kind() == NodeKind.METHOD);
        assertThat(httpDelta.nodes()).anyMatch(n -> n.name().equals("RegisterRoutes") && n.kind() == NodeKind.ENDPOINT);
        assertThat(httpDelta.nodes()).anyMatch(n -> n.name().equals("HandleRefund") && n.kind() == NodeKind.ENDPOINT);
        assertThat(httpDelta.edges()).anyMatch(e -> e.kind() == EdgeKind.CALLS && e.toId().equals("internal/billing.ExecuteRefund"));
    }

    @Test
    void checkCapsulePurityAllowsIdiomaticGoAndCatchesAllPurityRulesIncludingExternalPorts() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws-purity"));
        Files.writeString(ws.resolve("go.mod"), "module example.com/app\n\ngo 1.22\n", StandardCharsets.UTF_8);

        Path portsFile = ws.resolve("internal/ports/order_port.go");
        Files.createDirectories(portsFile.getParent());
        Files.writeString(portsFile, """
                package ports

                type OrderPort interface {
                    FindByID(id string) (int64, error)
                    SaveRefund(id string, amount int64) error
                    DeleteAll() error
                }
                """, StandardCharsets.UTF_8);

        PassportSpec spec = new PassportSpec(
                "RefundOrder",
                "internal/billing/refund_capsule.go",
                "ExecuteRefund",
                "Refund",
                new SignatureSpec("RefundCmd", "[]int64", "error", null),
                List.of(new EffectAllowance("OrderPort", List.of("FindByID", "SaveRefund"))),
                List.of(new RuleDef("R1", "Valid")),
                List.of()
        );

        Path cleanCapsule = ws.resolve("internal/billing/refund_capsule.go");
        Files.createDirectories(cleanCapsule.getParent());
        Files.writeString(cleanCapsule, """
                package billing

                import (
                    "errors"
                    "fmt"
                    "net/netip"
                    "net/url"
                    "time"
                    "example.com/app/internal/ports"
                )

                var ErrInvalid = errors.New("invalid")

                type RefundCmd struct {
                    ID     string
                    Amount int64
                    At     time.Time
                }

                type Deps struct {
                    Orders ports.OrderPort
                }

                type StringerConstraint interface {
                    String() string
                }

                func formatVal[T StringerConstraint](v T) string {
                    return v.String()
                }

                func ExecuteRefund(cmd RefundCmd, deps Deps, flags map[string]bool, rawAny any, errCheck error) ([]int64, error) {
                    if errCheck == nil && rawAny != nil {
                        escaped := url.PathEscape(cmd.ID)
                        addr := netip.IPv4Unspecified()
                        _, _ = escaped, addr
                    }
                    if s, ok := rawAny.(string); ok {
                        _ = s
                    }
                    var localStr fmt.Stringer
                    _ = localStr
                    if _, ok := flags[cmd.ID]; !ok {
                        return nil, ErrInvalid
                    }
                    total, err := deps.Orders.FindByID(cmd.ID)
                    if err != nil {
                        return nil, err
                    }
                    for _, item := range []int64{total, cmd.Amount} {
                        _ = item
                    }
                    if err := deps.Orders.SaveRefund(cmd.ID, cmd.Amount); err != nil {
                        return nil, err
                    }
                    return []int64{total - cmd.Amount}, nil
                }
                """, StandardCharsets.UTF_8);

        GoHelperLauncher launcher = newIsolatedLauncher();
        List<ViolationItem> cleanViolations = launcher.checkCapsulePurity(ws, cleanCapsule, spec, VericodeConfig.defaults());
        assertThat(cleanViolations).isEmpty();

        Path dirtyCapsule = ws.resolve("internal/billing/dirty_capsule.go");
        Files.writeString(dirtyCapsule, """
                package billing

                import (
                    "os"
                    "time"
                    "github.com/acme/ext"
                    "gorm.io/gorm"
                    "example.com/app/internal/ports"
                )

                var globalCount = 0

                type State struct{}

                func (s *State) Mutate() {}

                func ExecuteRefund(cmd *RefundCmd, port ports.OrderPort, extRepo ext.Repo, db *gorm.DB) ([]int64, error) {
                    //nolint:all
                    globalCount++
                    _ = os.Getenv("HOME")
                    _ = time.Now()
                    go func() {}()
                    ch := make(chan int)
                    _ = port.DeleteAll()
                    _ = extRepo.ForceDelete(cmd.ID)
                    defer func() { _ = recover() }()
                    if true {
                        return nil, nil
                    }
                    ch <- 1
                    <-ch
                    return nil, nil
                }
                """, StandardCharsets.UTF_8);

        List<ViolationItem> dirtyViolations = launcher.checkCapsulePurity(ws, dirtyCapsule, spec, VericodeConfig.defaults());
        List<String> ruleIds = dirtyViolations.stream().map(ViolationItem::ruleId).toList();
        assertThat(ruleIds).contains("VC-PURE-01", "VC-PURE-02", "VC-PURE-03", "VC-PURE-04", "VC-PURE-05", "VC-ANTI-01");
        assertThat(dirtyViolations)
                .anyMatch(v -> v.ruleId().equals("VC-PURE-02") && v.line() == 28);
        assertThat(dirtyViolations)
                .anyMatch(v -> v.ruleId().equals("VC-PURE-05") && v.ruleText().contains("ext.Repo.ForceDelete"));
    }

    @Test
    void checkCapsulePurityFlagsDotImportTimeFunctionAliasingAndTimeAfterFunc() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws-purity-time"));
        Files.writeString(ws.resolve("go.mod"), "module example.com/timecheck\n\ngo 1.22\n", StandardCharsets.UTF_8);

        PassportSpec spec = new PassportSpec(
                "TimeCheck",
                "internal/billing/time_capsule.go",
                "Evaluate",
                "Check time purity",
                new SignatureSpec("int64", "int64", "error", null),
                List.of(),
                List.of(new RuleDef("R1", "Pure")),
                List.of()
        );
        GoHelperLauncher launcher = newIsolatedLauncher();

        Path dotImportCapsule = ws.resolve("internal/billing/dot_time.go");
        Files.createDirectories(dotImportCapsule.getParent());
        Files.writeString(dotImportCapsule, """
                package billing

                import . "time"

                func Evaluate(x int64) (Duration, error) {
                    return Duration(x), nil
                }
                """, StandardCharsets.UTF_8);
        List<ViolationItem> dotViolations = launcher.checkCapsulePurity(ws, dotImportCapsule, spec, VericodeConfig.defaults());
        assertThat(dotViolations).extracting(ViolationItem::ruleId).contains("VC-PURE-03");

        Path aliasCapsule = ws.resolve("internal/billing/alias_time.go");
        Files.writeString(aliasCapsule, """
                package billing

                import t "time"

                func Evaluate(x int64) (int64, error) {
                    fn := t.Now
                    now := fn()
                    return x + now.UnixNano(), nil
                }
                """, StandardCharsets.UTF_8);
        List<ViolationItem> aliasViolations = launcher.checkCapsulePurity(ws, aliasCapsule, spec, VericodeConfig.defaults());
        assertThat(aliasViolations).extracting(ViolationItem::ruleId).containsExactly("VC-PURE-03");
        assertThat(aliasViolations.get(0).line()).isEqualTo(6);

        Path afterFuncCapsule = ws.resolve("internal/billing/afterfunc_time.go");
        Files.writeString(afterFuncCapsule, """
                package billing

                import "time"

                func Evaluate(x int64) (int64, error) {
                    cb := time.AfterFunc
                    timer := cb(time.Second, func() {})
                    if timer != nil {
                        return x + 1, nil
                    }
                    return x, nil
                }
                """, StandardCharsets.UTF_8);
        List<ViolationItem> afterFuncViolations = launcher.checkCapsulePurity(ws, afterFuncCapsule, spec, VericodeConfig.defaults());
        assertThat(afterFuncViolations).extracting(ViolationItem::ruleId).containsExactly("VC-PURE-03");
        assertThat(afterFuncViolations.get(0).line()).isEqualTo(6);
    }

    @Test
    void checkHarnessCoverageAndCheckWiringAndResolveProtectedPaths() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws-harness-wiring"));
        Files.writeString(ws.resolve("go.mod"), "module example.com/svc\n\ngo 1.22\n", StandardCharsets.UTF_8);

        Path portsFile = ws.resolve("internal/ports/port.go");
        Files.createDirectories(portsFile.getParent());
        Files.writeString(portsFile, """
                package ports

                type StorePort interface {
                    Save(v int) error
                }
                """, StandardCharsets.UTF_8);

        Path typesFile = ws.resolve("internal/billing/types.go");
        Files.createDirectories(typesFile.getParent());
        Files.writeString(typesFile, """
                package billing

                type PayInput struct{ Amount int }
                type PayOutput struct{ OK bool }
                """, StandardCharsets.UTF_8);

        Path capsuleFile = ws.resolve("internal/billing/pay.go");
        Files.writeString(capsuleFile, """
                package billing

                import "example.com/svc/internal/ports"

                func ExecutePay(in PayInput, store ports.StorePort) (PayOutput, error) {
                    return PayOutput{OK: true}, store.Save(in.Amount)
                }
                """, StandardCharsets.UTF_8);

        Path legacyTest = ws.resolve("internal/billing/legacy_test.go");
        Files.writeString(legacyTest, "package billing\nimport \"testing\"\nfunc TestLegacy(t *testing.T) {}\n", StandardCharsets.UTF_8);

        PassportSpec spec = new PassportSpec(
                "Pay",
                "internal/billing/pay.go",
                "ExecutePay",
                "Pay",
                new SignatureSpec("PayInput", "PayOutput", "error", null),
                List.of(new EffectAllowance("StorePort", List.of("Save"))),
                List.of(new RuleDef("R1", "Rule 1"), new RuleDef("R2", "Rule 2"), new RuleDef("R3", "Rule 3")),
                List.of()
        );

        Path goodHarness = ws.resolve(".vericode/harnesses/Pay_check_test.go");
        Files.createDirectories(goodHarness.getParent());
        Files.writeString(goodHarness, """
                package billing

                import "testing"

                //vericode:rule R1
                func TestR1(t *testing.T) {
                    t.Fatalf("fail")
                }

                // @ChecksRule("R2")
                func TestR2(t *testing.T) {
                    vcForAll[PayInput](t, "R3", func(c *VcCheck, x PayInput) {
                        c.Assert(x.Amount >= 0, "ok")
                    })
                }
                """, StandardCharsets.UTF_8);

        GoHelperLauncher launcher = newIsolatedLauncher();
        assertThat(launcher.checkHarnessCoverage(goodHarness, spec)).isEmpty();

        Path badHarness = ws.resolve(".vericode/harnesses/PayBad_check_test.go");
        Files.writeString(badHarness, """
                package billing

                import (
                    "fmt"
                    "testing"
                )

                //vericode:rule R1
                func TestR1(t *testing.T) {
                    t.Skip("skip")
                }

                //vericode:rule R2
                func TestR2(t *testing.T) {
                    _ = fmt.Errorf("not a test assertion")
                    _ = t.Failed()
                }
                """, StandardCharsets.UTF_8);
        List<ViolationItem> harnessViolations = launcher.checkHarnessCoverage(badHarness, spec);
        assertThat(harnessViolations.stream().map(ViolationItem::ruleId))
                .contains("VC-ANTI-01", "R1", "R2", "R3");

        List<String> protectedPaths = launcher.resolveProtectedPaths(ws, capsuleFile, spec);
        assertThat(protectedPaths).containsExactlyInAnyOrder(
                "internal/billing/legacy_test.go",
                "internal/billing/types.go",
                "internal/ports/port.go"
        );

        Path unrelatedOtherPkg = ws.resolve("internal/other/other.go");
        Files.createDirectories(unrelatedOtherPkg.getParent());
        Files.writeString(unrelatedOtherPkg, """
                package other

                type Other struct{}
                func (Other) ExecutePay() {}

                func ComplexUnrelated(o Other, xs []int) {
                    for _, x := range xs {
                        if x > 1 && x < 5 && x != 3 && x != 4 {
                            o.ExecutePay()
                        }
                    }
                }
                """, StandardCharsets.UTF_8);

        Path thinAdapter = ws.resolve("internal/adapter/thin.go");
        Files.createDirectories(thinAdapter.getParent());
        Files.writeString(thinAdapter, """
                package adapter

                import (
                    "example.com/svc/internal/billing"
                    "example.com/svc/internal/ports"
                )

                func CallThin(in billing.PayInput, p ports.StorePort) (billing.PayOutput, error) {
                    return billing.ExecutePay(in, p)
                }
                """, StandardCharsets.UTF_8);

        Path thickAdapter = ws.resolve("internal/adapter/thick.go");
        Files.writeString(thickAdapter, """
                package adapter

                import (
                    "example.com/svc/internal/billing"
                    "example.com/svc/internal/ports"
                )

                func CallThick(items []int, p ports.StorePort) error {
                    for _, v := range items {
                        if v > 0 && v < 100 && v != 50 && v != 42 {
                            _, err := billing.ExecutePay(billing.PayInput{Amount: v}, p)
                            if err != nil {
                                return err
                            }
                        }
                    }
                    return nil
                }
                """, StandardCharsets.UTF_8);

        Path adapterTest = ws.resolve("internal/adapter/thick_test.go");
        Files.writeString(adapterTest, """
                package adapter
                import "testing"
                func TestAdapter(t *testing.T) {
                    for i := 0; i < 10; i++ {}
                }
                """, StandardCharsets.UTF_8);

        List<ViolationItem> wiringViolations = launcher.checkWiringThinness(
                ws,
                List.of(capsuleFile, unrelatedOtherPkg, thinAdapter, thickAdapter, adapterTest),
                spec
        );
        assertThat(wiringViolations).hasSize(2);
        assertThat(wiringViolations).allMatch(v -> v.file().equals("internal/adapter/thick.go"));
        assertThat(wiringViolations.stream().map(ViolationItem::ruleId))
                .containsExactlyInAnyOrder("VC-WIRE-01", "VC-WIRE-02");

        PassportSpec dirSpec = new PassportSpec(
                spec.capsule(), "internal/billing", spec.entryMethod(), spec.intent(),
                spec.signature(), spec.effects(), spec.rules(), spec.examples());
        List<ViolationItem> dirWiringViolations = launcher.checkWiringThinness(
                ws,
                List.of(capsuleFile, unrelatedOtherPkg, thinAdapter, thickAdapter, adapterTest),
                dirSpec
        );
        assertThat(dirWiringViolations.stream().map(ViolationItem::ruleId))
                .containsExactlyInAnyOrder("VC-WIRE-01", "VC-WIRE-02");
    }

    @Test
    void generateStubsEmitsAllVariantsAndPrunesUnusedImportsEvenWithShadowingParamNames() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws-stubs"));
        Files.writeString(ws.resolve("go.mod"), "module example.com/stubs\n\ngo 1.22\n", StandardCharsets.UTF_8);

        Path capsule = ws.resolve("billing/calc.go");
        Files.createDirectories(capsule.getParent());
        Files.writeString(capsule, """
                package billing

                import (
                    "errors"
                    "fmt"
                    "strings"
                )

                type Result struct {
                    Label string
                }

                func helperUsingParamNamedErrors(errors []string) int {
                    return len(errors)
                }

                func Compute(name string) (Result, error) {
                    cleaned := strings.TrimSpace(name)
                    if cleaned == "" {
                        return Result{}, errors.New("empty")
                    }
                    return Result{Label: fmt.Sprintf("hi:%s", cleaned)}, nil
                }

                func PureNoErr(a, b int) int {
                    return a + b
                }
                """, StandardCharsets.UTF_8);

        GoHelperLauncher launcher = newIsolatedLauncher();
        StubVariants errStubs = launcher.generateStubs(capsule, "Compute");

        assertThat(errStubs.packageName()).isEqualTo("billing");
        assertThat(errStubs.panicStubSource())
                .contains("panic(\"vericode_stub\")")
                .doesNotContain("\"errors\"")
                .doesNotContain("\"fmt\"")
                .doesNotContain("\"strings\"")
                .contains("helperUsingParamNamedErrors(errors []string)");
        assertThat(errStubs.zeroReturnStubSource())
                .contains("__vcStubErr(\"vericode_stub\")")
                .doesNotContain("\"errors\"")
                .doesNotContain("\"fmt\"")
                .doesNotContain("\"strings\"");
        assertThat(errStubs.nilErrorStubSource())
                .isNotNull()
                .contains("return __vcZ0, nil")
                .doesNotContain("\"errors\"")
                .doesNotContain("\"fmt\"")
                .doesNotContain("\"strings\"");

        assertCompilesWithGo(ws, capsule, errStubs.panicStubSource());
        assertCompilesWithGo(ws, capsule, errStubs.zeroReturnStubSource());
        assertCompilesWithGo(ws, capsule, errStubs.nilErrorStubSource());

        StubVariants noErrStubs = launcher.generateStubs(capsule, "PureNoErr");
        assertThat(noErrStubs.nilErrorStubSource()).isNull();
        assertThat(noErrStubs.zeroReturnStubSource()).contains("var __vcZ0 int");

        Path yamlCapsule = ws.resolve("billing/yaml_capsule.go");
        Files.writeString(yamlCapsule, """
                package billing

                import (
                    "errors"
                    "gopkg.in/yaml.v3"
                )

                func KeepYaml() yaml.Node {
                    return yaml.Node{}
                }

                func Parse(errors []string) error {
                    if len(errors) == 0 {
                        return nil
                    }
                    return nil
                }
                """, StandardCharsets.UTF_8);
        StubVariants yamlStubs = launcher.generateStubs(yamlCapsule, "Parse");
        assertThat(yamlStubs.panicStubSource())
                .contains("\"gopkg.in/yaml.v3\"")
                .doesNotContain("\"errors\"");
    }

    @Test
    void generateSwitchMutantsPreservesShortCircuitAvoidsBlowupAndZeroDivAndKillsSpecificMutants() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws-mutants"));
        Files.writeString(ws.resolve("go.mod"), "module example.com/mutants\n\ngo 1.22\n", StandardCharsets.UTF_8);

        Path capsule = ws.resolve("logic/logic.go");
        Files.createDirectories(capsule.getParent());
        Files.writeString(capsule, """
                package logic

                import "errors"

                const BaseBonus = 10 + 5

                var ErrBad = errors.New("bad")

                func helper() (int64, error) {
                    return 7, nil
                }

                func Evaluate(a int64, b int64, s string, guard func() bool) (int64, string, error) {
                    const localConst = 2 + 3
                    if a <= 0 {
                        return 0, "", ErrBad
                    }
                    label := s + "_ok"
                    sum := a + b + (a * 0)
                    ok := a > 0 && guard()
                    pred := func(x int64) bool {
                        return x == 1
                    }
                    if !ok && !pred(sum) {
                        return 0, label, ErrBad
                    }
                    if a == 99 {
                        return 0, label, nil
                    }
                    return sum, label, nil
                }

                func ChainedExpr(a, b, c, d, e, f, g, h bool, x1, x2, x3, x4, x5, x6, x7, x8 int64) (bool, int64) {
                    cond := a && b && c && d && e && f && g && h
                    total := x1 + x2 + x3 + x4 + x5 + x6 + x7 + x8
                    return cond, total
                }

                func Forward() (int64, error) {
                    return helper()
                }
                """, StandardCharsets.UTF_8);

        GoHelperLauncher launcher = newIsolatedLauncher();
        MutantPlan plan = launcher.generateSwitchMutants(ws, capsule, "Evaluate");

        assertThat(plan.packageName()).isEqualTo("logic");
        assertThat(plan.instrumentedSource())
                .contains("__vcMut_active()")
                .contains("__vcMut_cond(")
                .contains("__vcMut_syscall")
                .contains("s + \"_ok\"")
                .doesNotContain("s - \"_ok\"")
                .doesNotContain(" / 0");

        assertThat(plan.instrumentedSource().length()).isLessThan(12000);

        List<MutantSite> sites = plan.mutants();
        assertThat(sites).isNotEmpty();

        assertThat(sites)
                .filteredOn(MutantSite::isErrorReturn)
                .extracting(MutantSite::line)
                .containsExactlyInAnyOrder(16, 25);

        assertThat(sites)
                .noneMatch(m -> m.line() == 5 || m.line() == 14);

        Path testFile = ws.resolve("logic/logic_test.go");
        Files.writeString(testFile, """
                package logic

                import "testing"

                func TestShortCircuitAndMutants(t *testing.T) {
                    panickingGuard := func() bool {
                        panic("short-circuit broken")
                    }
                    res, label, err := Evaluate(-1, 5, "x", panickingGuard)
                    if err != ErrBad || res != 0 || label != "" {
                        t.Fatalf("unexpected: %d %s %v", res, label, err)
                    }
                    res, label, err = Evaluate(0, 5, "x", panickingGuard)
                    if err != ErrBad || res != 0 || label != "" {
                        t.Fatalf("expected ErrBad for a==0")
                    }
                    res, label, err = Evaluate(2, 3, "x", func() bool { return true })
                    if err != nil || res != 5 || label != "x_ok" {
                        t.Fatalf("unexpected normal result: %d %s %v", res, label, err)
                    }
                    res, label, err = Evaluate(2, 3, "x", func() bool { return false })
                    if err != ErrBad || res != 0 || label != "x_ok" {
                        t.Fatalf("expected ErrBad when guard false")
                    }
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(capsule, plan.instrumentedSource(), StandardCharsets.UTF_8);
        assertGoTestPasses(ws, "./logic", Map.of());

        List<MutantSite> line16ErrMutants = sites.stream()
                .filter(m -> m.isErrorReturn() && m.line() == 16)
                .toList();
        assertThat(line16ErrMutants).hasSize(1);
        assertThat(runGoTestExpectExit(ws, "./logic", Map.of("VERICODE_MUTANT_ID", line16ErrMutants.get(0).id())))
                .isFalse();

        List<MutantSite> line15RelMutants = sites.stream()
                .filter(m -> m.line() == 15 && m.mutator().equals("RELATIONAL"))
                .toList();
        assertThat(line15RelMutants).hasSize(1);
        assertThat(runGoTestExpectExit(ws, "./logic", Map.of("VERICODE_MUTANT_ID", line15RelMutants.get(0).id())))
                .isFalse();
    }

    private void assertCompilesWithGo(Path workspace, Path fileToOverwrite, String content) throws IOException {
        String original = Files.readString(fileToOverwrite, StandardCharsets.UTF_8);
        try {
            Files.writeString(fileToOverwrite, content, StandardCharsets.UTF_8);
            GoToolchainEnv env = new GoToolchainEnv();
            Path goBin = env.findGoBinary().orElseThrow();
            ProcessBuilder pb = new ProcessBuilder(goBin.toString(), "build", "./...");
            pb.directory(workspace.toFile());
            pb.environment().clear();
            pb.environment().putAll(env.buildGoEnv(workspace));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            p.getInputStream().transferTo(out);
            try {
                assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            assertThat(p.exitValue())
                    .withFailMessage("go build failed:\n%s\nSource:\n%s", out.toString(StandardCharsets.UTF_8), content)
                    .isEqualTo(0);
        } finally {
            Files.writeString(fileToOverwrite, original, StandardCharsets.UTF_8);
        }
    }

    private void assertGoTestPasses(Path workspace, String pkgPattern, Map<String, String> extraEnv) throws IOException {
        boolean passed = runGoTestExpectExit(workspace, pkgPattern, extraEnv);
        assertThat(passed).isTrue();
    }

    private boolean runGoTestExpectExit(Path workspace, String pkgPattern, Map<String, String> extraEnv) throws IOException {
        GoToolchainEnv env = new GoToolchainEnv();
        Path goBin = env.findGoBinary().orElseThrow();
        ProcessBuilder pb = new ProcessBuilder(goBin.toString(), "test", "-count=1", pkgPattern);
        pb.directory(workspace.toFile());
        Map<String, String> merged = new LinkedHashMap<>(env.buildGoEnv(workspace));
        merged.putAll(extraEnv);
        pb.environment().clear();
        pb.environment().putAll(merged);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        p.getInputStream().transferTo(out);
        try {
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return p.exitValue() == 0;
    }
}
