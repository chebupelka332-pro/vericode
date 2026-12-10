package io.vericode.java;

import io.vericode.java.ast.SpoonGraphIndexer;
import io.vericode.java.ast.SpoonPurityGuard;
import io.vericode.java.classpath.BuildClasspathResolver;
import io.vericode.java.shadow.FastHostTestRunner;
import io.vericode.java.shadow.JqwikShadowRunner;
import io.vericode.java.shadow.JqwikShadowRunner.JqwikResult;
import io.vericode.java.shadow.PitestMutationRunner;
import io.vericode.java.shadow.PitestMutationRunner.MutationResult;
import io.vericode.java.shadow.ShadowJavaCompiler;
import io.vericode.java.shadow.ShadowJavaCompiler.CompileResult;
import io.vericode.java.shadow.StubFailureValidator;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import io.vericode.spi.model.VerificationModels.WiringReport;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class JavaLanguageDriver implements LanguageDriver {

    private static final int FALLBACK_MAX_DIRS = 250;
    private static final int FALLBACK_SRC_MAX_DEPTH = 3;
    private static final int NESTED_MARKER_MAX_DEPTH = 4;
    private static final Set<String> SKIPPED_DIRS = Set.of(
            ".git", ".vericode", ".agents", "target", "build", "node_modules",
            ".gradle", ".idea", ".cache", ".local", ".nvm", ".cargo", ".npm", ".m2", "Apps");
    private static final List<String> PROJECT_MARKER_FILES = List.of(
            "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts");

    private final BuildClasspathResolver classpathResolver;
    private final SpoonGraphIndexer graphIndexer;
    private final SpoonPurityGuard purityGuard;
    private final ShadowJavaCompiler shadowCompiler;
    private final StubFailureValidator stubValidator;
    private final JqwikShadowRunner jqwikRunner;
    private final PitestMutationRunner mutationRunner;
    private final FastHostTestRunner fastHostTestRunner;

    public JavaLanguageDriver() {
        this.classpathResolver = new BuildClasspathResolver();
        this.graphIndexer = new SpoonGraphIndexer();
        this.purityGuard = new SpoonPurityGuard();
        this.shadowCompiler = new ShadowJavaCompiler(this.classpathResolver);
        this.stubValidator = new StubFailureValidator(this.shadowCompiler, this.classpathResolver);
        this.jqwikRunner = new JqwikShadowRunner(this.classpathResolver);
        this.mutationRunner = new PitestMutationRunner(this.shadowCompiler, this.classpathResolver);
        this.fastHostTestRunner = new FastHostTestRunner(this.purityGuard, this.shadowCompiler,
                new io.vericode.java.shadow.JUnit5ExampleExporter());
    }

    @Override
    public String languageId() {
        return "java";
    }

    @Override
    public int workspacePriority(Path workspaceRoot) {
        if (!supportsWorkspace(workspaceRoot)) {
            return 0;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        for (String marker : PROJECT_MARKER_FILES) {
            if (Files.isRegularFile(root.resolve(marker))) {
                return 100;
            }
        }
        return 10;
    }

    @Override
    public boolean supportsWorkspace(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return false;
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        for (String marker : PROJECT_MARKER_FILES) {
            if (Files.isRegularFile(root.resolve(marker))) {
                return true;
            }
        }
        if (Files.isDirectory(root.resolve("src/main/java"))) {
            return true;
        }
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank() && root.equals(Path.of(userHome).toAbsolutePath().normalize())) {
            return false;
        }
        if (!hasJavaDirectlyOrUnderSrc(root)) {
            return false;
        }
        return !hasNestedSubprojectMarkers(root);
    }

    @Override
    public List<Path> discoverSourceFiles(Path workspaceRoot, VericodeConfig config) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        return ShadowJavaCompiler.discoverJavaFiles(
                workspaceRoot, ShadowJavaCompiler.effectiveSourceRoots(config, null));
    }

    @Override
    public GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        return graphIndexer.index(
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

        Path root = workspaceRoot.toAbsolutePath().normalize();
        VericodeConfig effectiveConfig = config == null ? VericodeConfig.defaults() : config;
        String targetRel = classpathResolver.targetClassToRelativeSourcePath(root, effectiveConfig, spec.targetClass());
        List<String> protectedPaths = classpathResolver.discoverProtectedSupportPaths(root, effectiveConfig, spec);

        List<ViolationItem> coverageViolations = purityGuard.checkSpecHarnessCoverage(checkSourceFile, spec);
        if (!coverageViolations.isEmpty()) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    targetRel,
                    protectedPaths,
                    coverageViolations
            );
        }

        Path shadowClassesDir = root.resolve(".vericode").resolve("cache").resolve("shadow-classes");
        CompileResult compileResult = shadowCompiler.compileShadow(root, effectiveConfig, checkSourceFile, shadowClassesDir);
        if (!compileResult.success()) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    targetRel,
                    protectedPaths,
                    compileResult.violations()
            );
        }

        List<ViolationItem> stubViolations = stubValidator.validate(root, effectiveConfig, spec, checkSourceFile);
        if (!stubViolations.isEmpty()) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.STUB_FAILURE_GATE,
                    targetRel,
                    protectedPaths,
                    stubViolations
            );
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

        Path root = workspaceRoot.toAbsolutePath().normalize();
        VericodeConfig effectiveConfig = mergeConfig(config, verifyConfig);
        String targetRel = classpathResolver.targetClassToRelativeSourcePath(root, effectiveConfig, spec.targetClass());
        Path targetFile = root.resolve(targetRel).toAbsolutePath().normalize();

        if (!Files.isRegularFile(targetFile)) {
            return failedReport(VerifyGate.AST_PURITY, 0, 0, 0, 0, 0, List.of(
                    new ViolationItem("TARGET_CLASS_MISSING", "Target class file does not exist: " + targetRel,
                            targetRel, 1, Map.of(), "Create or restore " + targetRel)
            ));
        }

        List<ViolationItem> purityViolations = purityGuard.checkCapsulePurity(root, targetFile, spec, effectiveConfig);
        if (!purityViolations.isEmpty()) {
            return failedReport(VerifyGate.AST_PURITY, 0, 0, 0, 0, 0, purityViolations);
        }

        Path shadowClassesDir = root.resolve(".vericode").resolve("cache").resolve("shadow-classes");
        CompileResult compileResult = shadowCompiler.compileShadow(root, effectiveConfig, checkSourceFile, shadowClassesDir);
        if (!compileResult.success()) {
            return failedReport(VerifyGate.SHADOW_COMPILE, 0, 0, 0, 0, 0, compileResult.violations());
        }

        JqwikResult jqwikResult = jqwikRunner.run(
                root, effectiveConfig, spec, checkSourceFile, shadowClassesDir, compileResult.classpath(), verifyConfig);
        if (!jqwikResult.passed()) {
            return failedReport(
                    VerifyGate.CONTRACT_PBT,
                    jqwikResult.examplesPassed(),
                    jqwikResult.propertiesPassed(),
                    jqwikResult.pbtTriesRun(),
                    0,
                    0,
                    jqwikResult.violations()
            );
        }

        int mutantsTotal = 0;
        int mutantsKilled = 0;
        boolean runMutations = verifyConfig == null || verifyConfig.runMutations();
        if (runMutations) {
            MutationResult mutationResult = mutationRunner.run(
                    root,
                    effectiveConfig,
                    spec,
                    jqwikResult.checkFqn(),
                    shadowClassesDir,
                    compileResult.classpath(),
                    verifyConfig
            );
            mutantsTotal = mutationResult.mutantsTotal();
            mutantsKilled = mutationResult.mutantsKilled();
            if (!mutationResult.passed()) {
                return failedReport(
                        VerifyGate.MUTATION_GATE,
                        jqwikResult.examplesPassed(),
                        jqwikResult.propertiesPassed(),
                        jqwikResult.pbtTriesRun(),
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
                jqwikResult.examplesPassed(),
                jqwikResult.propertiesPassed(),
                jqwikResult.pbtTriesRun(),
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
        VericodeConfig effectiveConfig = mergeConfig(config, verifyConfig);
        return fastHostTestRunner.run(workspaceRoot, effectiveConfig, spec, verifyConfig);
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

    private static boolean hasJavaDirectlyOrUnderSrc(Path root) {
        try (DirectoryStream<Path> direct = Files.newDirectoryStream(root)) {
            for (Path entry : direct) {
                if (!Files.isSymbolicLink(entry)
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                        && entry.getFileName().toString().endsWith(".java")) {
                    return true;
                }
            }
        } catch (IOException | SecurityException e) {
            return false;
        }
        Path srcDir = root.resolve("src");
        if (!Files.isDirectory(srcDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(srcDir)) {
            return false;
        }
        record DirDepth(Path dir, int depth) {}
        ArrayDeque<DirDepth> queue = new ArrayDeque<>();
        queue.add(new DirDepth(srcDir, 0));
        int visited = 0;
        while (!queue.isEmpty() && visited < FALLBACK_MAX_DIRS) {
            DirDepth current = queue.poll();
            if (current.depth() >= FALLBACK_SRC_MAX_DEPTH) {
                continue;
            }
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(current.dir())) {
                for (Path entry : entries) {
                    if (Files.isSymbolicLink(entry)) {
                        continue;
                    }
                    if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        if (entry.getFileName().toString().endsWith(".java")) {
                            return true;
                        }
                    } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                        String name = entry.getFileName().toString();
                        if (!name.startsWith(".") && !SKIPPED_DIRS.contains(name)) {
                            visited++;
                            if (visited >= FALLBACK_MAX_DIRS) {
                                break;
                            }
                            queue.add(new DirDepth(entry, current.depth() + 1));
                        }
                    }
                }
            } catch (IOException | SecurityException ignored) {
            }
        }
        return false;
    }

    private static boolean hasNestedSubprojectMarkers(Path root) {
        record DirDepth(Path dir, int depth) {}
        ArrayDeque<DirDepth> queue = new ArrayDeque<>();
        queue.add(new DirDepth(root, 0));
        int visited = 0;
        while (!queue.isEmpty() && visited < FALLBACK_MAX_DIRS) {
            DirDepth current = queue.poll();
            if (current.depth() >= NESTED_MARKER_MAX_DEPTH) {
                continue;
            }
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(current.dir())) {
                for (Path entry : entries) {
                    if (Files.isSymbolicLink(entry) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    String name = entry.getFileName().toString();
                    if (name.startsWith(".") || SKIPPED_DIRS.contains(name)) {
                        continue;
                    }
                    visited++;
                    if (hasChildProjectMarker(entry)) {
                        return true;
                    }
                    if (visited >= FALLBACK_MAX_DIRS) {
                        break;
                    }
                    if (current.depth() + 1 < NESTED_MARKER_MAX_DEPTH) {
                        queue.add(new DirDepth(entry, current.depth() + 1));
                    }
                }
            } catch (IOException | SecurityException ignored) {
            }
        }
        return false;
    }

    private static boolean hasChildProjectMarker(Path dir) {
        if (Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        for (String marker : PROJECT_MARKER_FILES) {
            if (Files.isRegularFile(dir.resolve(marker))) {
                return true;
            }
        }
        return Files.isRegularFile(dir.resolve("go.mod")) || Files.isRegularFile(dir.resolve("go.work"));
    }
}
