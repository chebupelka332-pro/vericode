package io.vericode.java.shadow;

import io.vericode.java.ast.SpoonPurityGuard;
import io.vericode.java.shadow.ShadowJavaCompiler.CompileResult;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import io.vericode.spi.model.VerificationModels.WiringReport;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary.Failure;
import spoon.reflect.CtModel;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

public class FastHostTestRunner {

    private static final Set<String> HEAVY_INTEGRATION_ANNOTATIONS = Set.of(
            "SpringBootTest",
            "DataJpaTest",
            "Testcontainers"
    );

    private final SpoonPurityGuard purityGuard;
    private final ShadowJavaCompiler compiler;
    private final JUnit5ExampleExporter exporter;

    public FastHostTestRunner() {
        this(new SpoonPurityGuard(), new ShadowJavaCompiler(), new JUnit5ExampleExporter());
    }

    public FastHostTestRunner(
            SpoonPurityGuard purityGuard,
            ShadowJavaCompiler compiler,
            JUnit5ExampleExporter exporter
    ) {
        this.purityGuard = purityGuard;
        this.compiler = compiler;
        this.exporter = exporter;
    }

    public WiringReport run(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            VerificationConfig verifyConfig
    ) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        List<String> sourceRoots = ShadowJavaCompiler.effectiveSourceRoots(
                config, verifyConfig != null ? verifyConfig.sourceRoots() : null);
        String testRoot = effectiveTestRoot(config, verifyConfig);

        List<Path> mainSources = ShadowJavaCompiler.discoverJavaFiles(root, sourceRoots);
        List<ViolationItem> wiringViolations = purityGuard.checkAdapterWiringThinness(root, mainSources, spec);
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

        Path hostClassesDir = root.resolve(".vericode").resolve("cache").resolve("host-classes");
        List<Path> testSources = ShadowJavaCompiler.discoverJavaFiles(root, List.of(testRoot));
        List<Path> allSources = new ArrayList<>(mainSources);
        allSources.addAll(testSources);

        CompileResult compileResult = compiler.compile(root, allSources, hostClassesDir, List.of(), true);
        if (!compileResult.success()) {
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    0,
                    List.of(),
                    compileResult.violations(),
                    null
            );
        }

        List<String> exportedFiles = new ArrayList<>();
        boolean shouldExport = verifyConfig != null
                ? verifyConfig.exportJUnitTests()
                : (config != null && config.exportJUnitTests());
        if (shouldExport) {
            Path exported = exporter.export(root, testRoot, spec);
            exportedFiles.add(ShadowJavaCompiler.toRelativePath(root, exported));
            if (!allSources.contains(exported)) {
                allSources.add(exported);
            }
            compileResult = compiler.compile(root, allSources, hostClassesDir, List.of(), true);
            if (!compileResult.success()) {
                return new WiringReport(
                        VerifyStatus.FAILED,
                        VerifyGate.WIRING_CHECK,
                        0,
                        List.copyOf(exportedFiles),
                        compileResult.violations(),
                        null
                );
            }
        }

        List<TestCandidate> candidates = discoverTargetPackageTests(root, testRoot, spec.targetClass());
        if (candidates.isEmpty()) {
            return new WiringReport(
                    VerifyStatus.PASSED,
                    null,
                    0,
                    List.copyOf(exportedFiles),
                    List.of(),
                    null
            );
        }

        return executeUnitTests(root, hostClassesDir, compileResult.classpath(), candidates, exportedFiles);
    }

    private WiringReport executeUnitTests(
            Path root,
            Path hostClassesDir,
            List<Path> classpath,
            List<TestCandidate> candidates,
            List<String> exportedFiles
    ) {
        List<URL> urls = new ArrayList<>();
        urls.add(toUrl(hostClassesDir));
        for (Path entry : classpath) {
            urls.add(toUrl(entry));
        }

        ClassLoader parentLoader = FastHostTestRunner.class.getClassLoader();
        Path dbPath = root.resolve(".vericode").resolve("cache").resolve("jqwik-database-host").toAbsolutePath().normalize();

        synchronized (ShadowJavaCompiler.EXECUTION_LOCK) {
            ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
            PrintStream previousOut = System.out;
            try (URLClassLoader hostLoader = new URLClassLoader(urls.toArray(URL[]::new), parentLoader)) {
                Thread.currentThread().setContextClassLoader(hostLoader);
                System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

                List<DiscoverySelector> selectors = new ArrayList<>();
                for (TestCandidate candidate : candidates) {
                    Class<?> testClass = Class.forName(candidate.fqn(), true, hostLoader);
                    if (hasHeavyRuntimeAnnotation(testClass)) {
                        continue;
                    }
                    selectors.add(DiscoverySelectors.selectClass(testClass));
                }

                if (selectors.isEmpty()) {
                    return new WiringReport(VerifyStatus.PASSED, null, 0, List.copyOf(exportedFiles), List.of(), null);
                }

                SummaryGeneratingListener listener = new SummaryGeneratingListener();
                LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                        .selectors(selectors)
                        .configurationParameter("jqwik.database", dbPath.toString())
                        .build();
                Launcher launcher = LauncherFactory.create();
                launcher.execute(request, listener);

                var summary = listener.getSummary();
                int testsRun = (int) (summary.getTestsSucceededCount() + summary.getTestsFailedCount());
                if (summary.getTotalFailureCount() > 0) {
                    List<ViolationItem> violations = toFailureViolations(root, summary.getFailures());
                    return new WiringReport(
                            VerifyStatus.FAILED,
                            VerifyGate.WIRING_CHECK,
                            testsRun,
                            List.copyOf(exportedFiles),
                            violations,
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
            } catch (ClassNotFoundException | LinkageError e) {
                return new WiringReport(
                        VerifyStatus.FAILED,
                        VerifyGate.WIRING_CHECK,
                        0,
                        List.copyOf(exportedFiles),
                        List.of(new ViolationItem("HOST_TEST_FAILED", "Failed to load host test class", ".", 1,
                                Map.of("errorType", e.getClass().getSimpleName()),
                                e.getMessage() != null ? e.getMessage() : e.toString())),
                        null
                );
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to close host classloader", e);
            } finally {
                System.setOut(previousOut);
                Thread.currentThread().setContextClassLoader(previousTccl);
            }
        }
    }

    private static List<TestCandidate> discoverTargetPackageTests(Path root, String testRoot, String targetClassFqn) {
        String targetPkg = packageOf(targetClassFqn);
        Path baseTestDir = trimSlashes(testRoot).isEmpty()
                ? root.resolve("src/test/java")
                : root.resolve(trimSlashes(testRoot));
        Path pkgDir = targetPkg.isEmpty() ? baseTestDir : baseTestDir.resolve(targetPkg.replace('.', '/'));
        if (!Files.isDirectory(pkgDir)) {
            return List.of();
        }

        Set<Path> javaFiles = new LinkedHashSet<>();
        try (Stream<Path> walk = Files.walk(pkgDir, 8)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted()
                    .forEach(javaFiles::add);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to scan host tests in " + pkgDir, e);
        }

        List<TestCandidate> candidates = new ArrayList<>();
        for (Path javaFile : javaFiles) {
            String fileName = javaFile.getFileName().toString();
            String simple = fileName.substring(0, fileName.length() - 5);
            if (simple.endsWith("IT") || simple.endsWith("IntegrationTest")) {
                continue;
            }
            if (hasHeavySourceAnnotation(javaFile)) {
                continue;
            }
            String fqn = StubFailureValidator.extractPrimaryTypeFqn(javaFile);
            if (fqn != null && !fqn.isBlank()) {
                candidates.add(new TestCandidate(javaFile, fqn));
            }
        }
        return candidates;
    }

    private static boolean hasHeavySourceAnnotation(Path javaFile) {
        spoon.Launcher launcher = new spoon.Launcher();
        launcher.getEnvironment().setComplianceLevel(21);
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setCommentEnabled(false);
        launcher.getEnvironment().setIgnoreDuplicateDeclarations(true);
        launcher.getEnvironment().setShouldCompile(false);
        launcher.getEnvironment().setLevel("OFF");
        launcher.addInputResource(javaFile.toAbsolutePath().toString());
        CtModel model = launcher.buildModel();
        for (CtType<?> type : model.getAllTypes()) {
            for (CtAnnotation<?> annotation : type.getAnnotations()) {
                String name = annotation.getAnnotationType() == null ? "" : annotation.getAnnotationType().getSimpleName();
                if (HEAVY_INTEGRATION_ANNOTATIONS.contains(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasHeavyRuntimeAnnotation(Class<?> testClass) {
        for (Annotation annotation : testClass.getAnnotations()) {
            if (HEAVY_INTEGRATION_ANNOTATIONS.contains(annotation.annotationType().getSimpleName())) {
                return true;
            }
        }
        return false;
    }

    private static List<ViolationItem> toFailureViolations(Path root, List<Failure> failures) {
        List<ViolationItem> violations = new ArrayList<>();
        for (Failure failure : failures) {
            Throwable ex = failure.getException();
            String file = ".";
            int line = 1;
            if (failure.getTestIdentifier().getSource().isPresent()
                    && failure.getTestIdentifier().getSource().get() instanceof MethodSource ms) {
                file = ms.getClassName().replace('.', '/') + ".java";
                if (ex != null) {
                    for (StackTraceElement ste : ex.getStackTrace()) {
                        if (ste.getClassName().equals(ms.getClassName()) && ste.getLineNumber() > 0) {
                            line = ste.getLineNumber();
                            break;
                        }
                    }
                }
            }
            String message = ex != null && ex.getMessage() != null ? ex.getMessage() : "Host unit test failed";
            violations.add(new ViolationItem(
                    "HOST_TEST_FAILED",
                    failure.getTestIdentifier().getDisplayName() + " failed",
                    file,
                    line,
                    Map.of("test", failure.getTestIdentifier().getDisplayName()),
                    message
            ));
        }
        return List.copyOf(violations);
    }

    private static String effectiveTestRoot(VericodeConfig config, VerificationConfig verifyConfig) {
        if (verifyConfig != null && verifyConfig.testSourceRoot() != null && !verifyConfig.testSourceRoot().isBlank()) {
            return verifyConfig.testSourceRoot();
        }
        if (config != null && config.testSourceRoot() != null && !config.testSourceRoot().isBlank()) {
            return config.testSourceRoot();
        }
        return "src/test/java";
    }

    private static String packageOf(String fqn) {
        int dot = fqn == null ? -1 : fqn.lastIndexOf('.');
        return dot > 0 ? fqn.substring(0, dot) : "";
    }

    private static String trimSlashes(String value) {
        String s = value.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static URL toUrl(Path path) {
        try {
            return path.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException("Invalid URL for path: " + path, e);
        }
    }

    private record TestCandidate(Path file, String fqn) {
    }
}
