package io.vericode.go;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vericode.go.GoHelperModels.StubVariants;
import io.vericode.go.GoMutationRunner.MutationResult;
import io.vericode.go.GoOverlayTestRunner.CompileResult;
import io.vericode.go.GoOverlayTestRunner.OverlayTestResult;
import io.vericode.go.GoOverlayTestRunner.ProcessOutcome;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import io.vericode.spi.model.VerificationModels.WiringReport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class GoLanguageDriver implements LanguageDriver {

    private static final int DEFAULT_PBT_TRIES = 250;
    private static final int STUB_CHECK_PBT_TRIES = 10;
    private static final long WIRING_CMD_TIMEOUT_SECONDS = 120;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SKIPPED_DIRS = Set.of(
            ".git", ".vericode", ".agents", "vendor", "testdata",
            "node_modules", "target", "build", ".gradle", ".idea", ".cache");
    private static final Pattern TEST_LINE_REF = Pattern.compile("([^\\s:]+_test\\.go):(\\d+)");

    private final GoToolchainEnv toolchainEnv;
    private final GoHelperLauncher helperLauncher;
    private final GoOverlayTestRunner overlayRunner;
    private final GoMutationRunner mutationRunner;
    private final GoExampleExporter exampleExporter;

    public GoLanguageDriver() {
        this(new GoToolchainEnv());
    }

    GoLanguageDriver(GoToolchainEnv toolchainEnv) {
        this.toolchainEnv = Objects.requireNonNull(toolchainEnv, "toolchainEnv must not be null");
        this.helperLauncher = new GoHelperLauncher(this.toolchainEnv);
        this.overlayRunner = new GoOverlayTestRunner(this.toolchainEnv);
        this.mutationRunner = new GoMutationRunner(this.toolchainEnv, this.helperLauncher, this.overlayRunner);
        this.exampleExporter = new GoExampleExporter();
    }

    @Override
    public String languageId() {
        return "go";
    }

    @Override
    public boolean supportsWorkspace(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return false;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()
                && root.equals(Path.of(userHome).toAbsolutePath().normalize())) {
            return false;
        }
        return Files.isRegularFile(root.resolve("go.mod"));
    }

    @Override
    public int workspacePriority(Path workspaceRoot) {
        return supportsWorkspace(workspaceRoot) ? 100 : 0;
    }

    @Override
    public String harnessRelativePath(String capsuleId) {
        return ".vericode/harnesses/" + capsuleId + "_check_test.go";
    }

    @Override
    public VericodeConfig defaultConfig(ProjectMode mode) {
        VericodeConfig d = VericodeConfig.defaults();
        return new VericodeConfig(
                mode != null ? mode : d.mode(),
                List.of("."),
                ".",
                d.maxVerifyAttempts(),
                d.idleEditMaxLines(),
                d.blockIdleBranching(),
                d.allowBoundaryNullable(),
                d.mutationThreshold(),
                d.exportJUnitTests()
        );
    }

    @Override
    public List<Path> discoverSourceFiles(Path workspaceRoot, VericodeConfig config) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        Path realRoot = GoOverlayTestRunner.toRealPathOrNormalized(root);

        List<Path> scanRoots = resolveScanRoots(root, config);
        Set<Path> found = new LinkedHashSet<>();

        for (Path scanRoot : scanRoots) {
            Path walkRoot = GoOverlayTestRunner.toRealPathOrNormalized(scanRoot);
            try {
                Files.walkFileTree(walkRoot, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (!dir.equals(walkRoot) && Files.isSymbolicLink(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!dir.equals(realRoot)) {
                            String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                            if (name.startsWith(".") || SKIPPED_DIRS.contains(name)) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            if (Files.isRegularFile(dir.resolve("go.mod"), LinkOption.NOFOLLOW_LINKS)) {
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (!Files.isSymbolicLink(file) && attrs.isRegularFile()) {
                            String name = file.getFileName().toString();
                            if (name.endsWith(".go") && !name.endsWith("_test.go")) {
                                found.add(scanRoot.resolve(walkRoot.relativize(file)).normalize());
                            }
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                throw new UncheckedIOException("Failed discovering Go source files under " + scanRoot, e);
            }
        }

        List<Path> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparing(Path::toString));
        return List.copyOf(sorted);
    }

    @Override
    public GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        return helperLauncher.indexFiles(
                workspaceRoot,
                changedFiles == null ? List.of() : changedFiles,
                deletedRelativePaths == null ? List.of() : deletedRelativePaths
        );
    }

    @Override
    public SpecValidationResult validateAndCompileSpec(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            Path checkSourceFile
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(checkSourceFile, "checkSourceFile must not be null");

        Path realWorkspace = GoOverlayTestRunner.toRealPathOrNormalized(workspaceRoot);
        Path realCheckFile = GoOverlayTestRunner.toRealPathOrNormalized(checkSourceFile);
        Path targetFile = resolveTargetFile(realWorkspace, spec);
        String targetRel = GoOverlayTestRunner.toRelativeSlash(realWorkspace, targetFile);
        String checkRel = GoOverlayTestRunner.toRelativeSlash(realWorkspace, realCheckFile);

        if (!Files.isRegularFile(targetFile)) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    targetRel,
                    List.of(),
                    List.of(new ViolationItem(
                            "TARGET_CLASS_MISSING",
                            "Target Go capsule file does not exist: " + targetRel,
                            targetRel,
                            1,
                            Map.of(),
                            "Create a signature stub for " + targetRel + " before calling lockSpec."
                    ))
            );
        }

        List<String> protectedPaths = helperLauncher.resolveProtectedPaths(realWorkspace, targetFile, spec);

        List<ViolationItem> coverageViolations = helperLauncher.checkHarnessCoverage(realCheckFile, spec);
        if (!coverageViolations.isEmpty()) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    targetRel,
                    protectedPaths,
                    coverageViolations
            );
        }

        CompileResult specCompile = overlayRunner.compile(
                realWorkspace, spec.capsule(), targetFile, realCheckFile, null, "spec-check.test");
        if (!specCompile.success()) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    targetRel,
                    protectedPaths,
                    specCompile.violations()
            );
        }

        StubVariants stubs = helperLauncher.generateStubs(targetFile, spec.entryMethod());
        List<StubCase> stubCases = new ArrayList<>();
        stubCases.add(new StubCase("panic", "panic stub", stubs.panicStubSource()));
        stubCases.add(new StubCase("zero", "zero-value error stub", stubs.zeroReturnStubSource()));
        if (stubs.nilErrorStubSource() != null && !stubs.nilErrorStubSource().isBlank()) {
            stubCases.add(new StubCase("nilError", "nil-error zero-return stub", stubs.nilErrorStubSource()));
        }

        for (StubCase stubCase : stubCases) {
            CompileResult stubCompile = overlayRunner.compile(
                    realWorkspace,
                    spec.capsule(),
                    targetFile,
                    realCheckFile,
                    stubCase.source(),
                    "stub-" + stubCase.key() + ".test"
            );
            if (!stubCompile.success()) {
                return new SpecValidationResult(
                        VerifyStatus.FAILED,
                        VerifyGate.STUB_FAILURE_GATE,
                        targetRel,
                        protectedPaths,
                        stubCompile.violations()
                );
            }

            OverlayTestResult stubRun = overlayRunner.executeCompiled(
                    realWorkspace,
                    spec,
                    targetFile,
                    realCheckFile,
                    stubCompile.binaryPath(),
                    STUB_CHECK_PBT_TRIES,
                    Map.of()
            );
            if (stubRun.exitCode() == 0) {
                return new SpecValidationResult(
                        VerifyStatus.FAILED,
                        VerifyGate.STUB_FAILURE_GATE,
                        targetRel,
                        protectedPaths,
                        List.of(new ViolationItem(
                                "STUB_FAILURE_GATE",
                                "Harness passed against a degenerate " + stubCase.label(),
                                checkRel,
                                1,
                                Map.of("stubMode", stubCase.key(), "exitCode", stubRun.exitCode()),
                                "Your Check harness must assert actual contract behavior so it fails when "
                                        + spec.entryMethod() + " is a degenerate stub."
                        ))
                );
            }
        }

        return new SpecValidationResult(
                VerifyStatus.PASSED,
                null,
                targetRel,
                protectedPaths,
                List.of()
        );
    }

    @Override
    public VerificationReport runVerification(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            Path checkSourceFile,
            VerificationConfig verifyConfig
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(checkSourceFile, "checkSourceFile must not be null");

        Path realWorkspace = GoOverlayTestRunner.toRealPathOrNormalized(workspaceRoot);
        Path realCheckFile = GoOverlayTestRunner.toRealPathOrNormalized(checkSourceFile);
        VericodeConfig effectiveConfig = mergeConfig(config, verifyConfig);
        Path targetFile = resolveTargetFile(realWorkspace, spec);
        String targetRel = GoOverlayTestRunner.toRelativeSlash(realWorkspace, targetFile);

        if (!Files.isRegularFile(targetFile)) {
            return failedReport(VerifyGate.AST_PURITY, 0, 0, 0, 0, 0, List.of(
                    new ViolationItem("TARGET_CLASS_MISSING", "Target Go capsule file does not exist: " + targetRel,
                            targetRel, 1, Map.of(), "Create or restore " + targetRel)
            ));
        }

        List<ViolationItem> purityViolations = helperLauncher.checkCapsulePurity(
                realWorkspace, targetFile, spec, effectiveConfig);
        if (!purityViolations.isEmpty()) {
            return failedReport(VerifyGate.AST_PURITY, 0, 0, 0, 0, 0, purityViolations);
        }

        CompileResult compileResult = overlayRunner.compile(
                realWorkspace, spec.capsule(), targetFile, realCheckFile, null, "check.test");
        if (!compileResult.success()) {
            return failedReport(VerifyGate.SHADOW_COMPILE, 0, 0, 0, 0, 0, compileResult.violations());
        }

        int pbtTries = verifyConfig != null && verifyConfig.pbtTries() > 0
                ? verifyConfig.pbtTries()
                : DEFAULT_PBT_TRIES;
        OverlayTestResult pbtResult = overlayRunner.executeCompiled(
                realWorkspace,
                spec,
                targetFile,
                realCheckFile,
                compileResult.binaryPath(),
                pbtTries,
                Map.of()
        );
        if (!pbtResult.passed()) {
            return failedReport(
                    VerifyGate.CONTRACT_PBT,
                    pbtResult.examplesPassed(),
                    pbtResult.propertiesPassed(),
                    pbtResult.pbtTriesRun(),
                    0,
                    0,
                    pbtResult.violations()
            );
        }

        int mutantsTotal = 0;
        int mutantsKilled = 0;
        boolean runMutations = verifyConfig == null || verifyConfig.runMutations();
        if (runMutations) {
            MutationResult mutationResult = mutationRunner.run(
                    realWorkspace, effectiveConfig, spec, targetFile, realCheckFile, verifyConfig);
            mutantsTotal = mutationResult.mutantsTotal();
            mutantsKilled = mutationResult.mutantsKilled();
            if (!mutationResult.passed()) {
                return failedReport(
                        VerifyGate.MUTATION_GATE,
                        pbtResult.examplesPassed(),
                        pbtResult.propertiesPassed(),
                        pbtResult.pbtTriesRun(),
                        mutantsTotal,
                        mutantsKilled,
                        mutationResult.violations()
                );
            }
        }

        return new VerificationReport(
                VerifyStatus.PASSED,
                0,
                0,
                null,
                pbtResult.examplesPassed(),
                pbtResult.propertiesPassed(),
                pbtResult.pbtTriesRun(),
                mutantsTotal,
                mutantsKilled,
                List.of(),
                List.of()
        );
    }

    @Override
    public WiringReport runWiringCheck(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            VerificationConfig verifyConfig
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(spec, "spec must not be null");

        Path realWorkspace = GoOverlayTestRunner.toRealPathOrNormalized(workspaceRoot);
        VericodeConfig effectiveConfig = mergeConfig(config, verifyConfig);
        Path targetFile = resolveTargetFile(realWorkspace, spec);
        String targetRel = GoOverlayTestRunner.toRelativeSlash(realWorkspace, targetFile);
        PassportSpec resolvedSpec = withTargetClass(spec, targetRel);

        List<Path> goFiles = discoverSourceFiles(realWorkspace, effectiveConfig);
        List<ViolationItem> wiringViolations = helperLauncher.checkWiringThinness(realWorkspace, goFiles, resolvedSpec);
        if (!wiringViolations.isEmpty()) {
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    0,
                    List.of(),
                    wiringViolations,
                    null
            );
        }

        List<String> exportedFiles = new ArrayList<>();
        boolean shouldExport = verifyConfig != null
                ? verifyConfig.exportJUnitTests()
                : effectiveConfig.exportJUnitTests();
        if (shouldExport && Files.isRegularFile(targetFile)) {
            Path exported = exampleExporter.export(targetFile, spec);
            exportedFiles.add(GoOverlayTestRunner.toRelativeSlash(realWorkspace, exported));
        }

        Path goBin = overlayRunner.requireGoBinary();
        Map<String, String> goEnv = toolchainEnv.buildGoEnv(realWorkspace);

        ProcessOutcome buildOutcome = GoOverlayTestRunner.executeProcess(
                realWorkspace,
                List.of(goBin.toString(), "build", "./..."),
                goEnv,
                WIRING_CMD_TIMEOUT_SECONDS,
                true
        );
        if (buildOutcome.timedOut() || buildOutcome.exitCode() != 0) {
            List<ViolationItem> buildViolations = GoOverlayTestRunner.parseCompileDiagnostics(
                    realWorkspace, targetFile, targetFile, "", null, buildOutcome);
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    0,
                    List.copyOf(exportedFiles),
                    buildViolations,
                    null
            );
        }

        Path realPkgDir = GoOverlayTestRunner.toRealPathOrNormalized(targetFile.getParent());
        String relPkg = GoOverlayTestRunner.toRelativeSlash(realWorkspace, realPkgDir);
        String pkgPattern = relPkg.isEmpty() || ".".equals(relPkg) ? "." : "./" + relPkg;

        ProcessOutcome testOutcome = GoOverlayTestRunner.executeProcess(
                realWorkspace,
                List.of(goBin.toString(), "test", "-short", "-json", pkgPattern),
                goEnv,
                WIRING_CMD_TIMEOUT_SECONDS,
                true
        );

        return parseHostGoTestResult(realWorkspace, relPkg, targetRel, exportedFiles, testOutcome);
    }

    private static WiringReport parseHostGoTestResult(
            Path realWorkspace,
            String relPkg,
            String targetRel,
            List<String> exportedFiles,
            ProcessOutcome outcome
    ) {
        if (outcome.timedOut()) {
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    0,
                    List.copyOf(exportedFiles),
                    List.of(new ViolationItem(
                            "HOST_TEST_FAILED",
                            "go test -short timed out",
                            targetRel,
                            1,
                            Map.of(),
                            GoOverlayTestRunner.summarizeOutput(outcome.output())
                    )),
                    null
            );
        }

        Set<String> passedTests = new LinkedHashSet<>();
        Set<String> failedTests = new LinkedHashSet<>();
        Map<String, List<String>> outputByTest = new LinkedHashMap<>();
        List<String> nonJsonLines = new ArrayList<>();
        List<String> pkgOutputs = new ArrayList<>();

        String raw = outcome.output() == null ? "" : outcome.output();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("{")) {
                try {
                    JsonNode node = JSON.readTree(trimmed);
                    String action = node.path("Action").asText("");
                    String testName = node.path("Test").asText("");
                    String textOut = node.path("Output").asText("");

                    if (!testName.isEmpty() && !testName.contains("/")) {
                        if ("output".equals(action) && !textOut.isEmpty()) {
                            outputByTest.computeIfAbsent(testName, k -> new ArrayList<>()).add(textOut.stripTrailing());
                        } else if ("pass".equals(action)) {
                            passedTests.add(testName);
                        } else if ("fail".equals(action)) {
                            failedTests.add(testName);
                        }
                    } else if (testName.isEmpty() && "output".equals(action) && !textOut.isEmpty()) {
                        pkgOutputs.add(textOut.stripTrailing());
                    }
                    continue;
                } catch (Exception ignored) {
                }
            }
            nonJsonLines.add(trimmed);
        }

        int testsRun = passedTests.size() + failedTests.size();
        if (!failedTests.isEmpty()) {
            List<ViolationItem> violations = new ArrayList<>();
            for (String failedTest : failedTests) {
                List<String> logs = outputByTest.getOrDefault(failedTest, List.of());
                String file = targetRel;
                int line = 1;
                for (String l : logs) {
                    Matcher m = TEST_LINE_REF.matcher(l);
                    if (m.find()) {
                        String refFile = m.group(1).replace('\\', '/');
                        if (!refFile.contains("/") && relPkg != null && !relPkg.isEmpty()) {
                            file = relPkg + "/" + refFile;
                        } else {
                            file = refFile;
                        }
                        line = Integer.parseInt(m.group(2));
                        break;
                    }
                }
                String detail = logs.isEmpty() ? failedTest + " failed" : String.join(" | ", logs);
                violations.add(new ViolationItem(
                        "HOST_TEST_FAILED",
                        failedTest + " failed",
                        file,
                        line,
                        Map.of("test", failedTest),
                        detail
                ));
            }
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    testsRun,
                    List.copyOf(exportedFiles),
                    List.copyOf(violations),
                    null
            );
        }

        if (outcome.exitCode() != 0) {
            List<String> combined = new ArrayList<>(pkgOutputs);
            combined.addAll(nonJsonLines);
            String detail = combined.isEmpty()
                    ? GoOverlayTestRunner.summarizeOutput(raw)
                    : String.join("\n", combined);
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    testsRun,
                    List.copyOf(exportedFiles),
                    List.of(new ViolationItem(
                            "HOST_TEST_FAILED",
                            "Host Go tests failed (exit " + outcome.exitCode() + ")",
                            targetRel,
                            1,
                            Map.of("exitCode", outcome.exitCode()),
                            detail
                    )),
                    null
            );
        }

        return new WiringReport(
                VerifyStatus.PASSED,
                null,
                testsRun,
                List.copyOf(exportedFiles),
                List.of(),
                null
        );
    }

    static Path resolveTargetFile(Path workspaceRoot, PassportSpec spec) {
        Path realWorkspace = GoOverlayTestRunner.toRealPathOrNormalized(workspaceRoot);
        String rawTarget = spec.targetClass() == null ? "" : spec.targetClass().trim().replace('\\', '/');
        while (rawTarget.startsWith("./")) {
            rawTarget = rawTarget.substring(2);
        }
        Path candidate = ensureContained(realWorkspace, realWorkspace.resolve(rawTarget), rawTarget);
        if (rawTarget.endsWith(".go") || Files.isRegularFile(candidate)) {
            return candidate;
        }
        if (Files.isDirectory(candidate)) {
            String snake = GoExampleExporter.toSnakeCase(spec.capsule());
            List<Path> candidates = List.of(
                    candidate.resolve(snake + "_capsule.go"),
                    candidate.resolve(snake + ".go")
            );
            for (Path p : candidates) {
                if (Files.isRegularFile(p)) {
                    return ensureContained(realWorkspace, p, rawTarget);
                }
            }
            try (Stream<Path> files = Files.list(candidate)) {
                Path firstMatch = files
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return name.endsWith(".go") && !name.endsWith("_test.go");
                        })
                        .sorted()
                        .findFirst()
                        .orElse(null);
                if (firstMatch != null) {
                    return ensureContained(realWorkspace, firstMatch, rawTarget);
                }
            } catch (IOException ignored) {
            }
        }
        return candidate;
    }

    private static Path ensureContained(Path realWorkspace, Path resolved, String rawTarget) {
        Path normalized = resolved.normalize();
        if (!normalized.startsWith(realWorkspace)) {
            throw new IllegalArgumentException("targetClass escapes workspaceRoot: " + rawTarget);
        }
        if (Files.exists(normalized)) {
            try {
                Path canonical = normalized.toRealPath();
                if (!canonical.startsWith(realWorkspace)) {
                    throw new IllegalArgumentException("targetClass resolves outside workspaceRoot: " + rawTarget);
                }
            } catch (IOException e) {
                throw new IllegalArgumentException("Failed to resolve canonical path for targetClass: " + rawTarget, e);
            }
        }
        return normalized;
    }

    private static PassportSpec withTargetClass(PassportSpec spec, String targetClass) {
        return new PassportSpec(
                spec.capsule(),
                targetClass,
                spec.entryMethod(),
                spec.intent(),
                spec.signature(),
                spec.effects(),
                spec.rules(),
                spec.examples()
        );
    }

    private static List<Path> resolveScanRoots(Path root, VericodeConfig config) {
        if (config == null || config.sourceRoots().isEmpty()) {
            return List.of(root);
        }
        List<Path> existing = new ArrayList<>();
        for (String rel : config.sourceRoots()) {
            if (rel == null || rel.isBlank()) {
                continue;
            }
            Path resolved = ".".equals(rel.trim()) ? root : root.resolve(rel.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(resolved)) {
                existing.add(resolved);
            }
        }
        return existing.isEmpty() ? List.of(root) : existing;
    }

    private static VericodeConfig mergeConfig(VericodeConfig config, VerificationConfig verifyConfig) {
        VericodeConfig base = config == null ? VericodeConfig.defaults() : config;
        if (verifyConfig == null) {
            return base;
        }
        List<String> sourceRoots = verifyConfig.sourceRoots().isEmpty()
                ? base.sourceRoots()
                : verifyConfig.sourceRoots();
        String testRoot = verifyConfig.testSourceRoot() != null && !verifyConfig.testSourceRoot().isBlank()
                ? verifyConfig.testSourceRoot()
                : base.testSourceRoot();
        double threshold = verifyConfig.mutationThreshold() > 0
                ? verifyConfig.mutationThreshold()
                : base.mutationThreshold();
        return new VericodeConfig(
                base.mode(),
                sourceRoots,
                testRoot,
                base.maxVerifyAttempts(),
                base.idleEditMaxLines(),
                base.blockIdleBranching(),
                base.allowBoundaryNullable(),
                threshold,
                verifyConfig.exportJUnitTests()
        );
    }

    private static VerificationReport failedReport(
            VerifyGate gate,
            int examplesPassed,
            int propertiesPassed,
            int pbtTriesRun,
            int mutantsTotal,
            int mutantsKilled,
            List<ViolationItem> violations
    ) {
        return new VerificationReport(
                VerifyStatus.FAILED,
                0,
                0,
                gate,
                examplesPassed,
                propertiesPassed,
                pbtTriesRun,
                mutantsTotal,
                mutantsKilled,
                violations,
                List.of()
        );
    }

    private record StubCase(String key, String label, String source) {
    }
}
