package io.vericode.java.shadow;

import io.vericode.java.classpath.BuildClasspathResolver;
import io.vericode.java.shadow.ShadowJavaCompiler.CompileResult;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import spoon.reflect.CtModel;
import spoon.reflect.code.CtBlock;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class StubFailureValidator {

    private final ShadowJavaCompiler compiler;
    private final BuildClasspathResolver classpathResolver;

    public StubFailureValidator() {
        this(new ShadowJavaCompiler(), new BuildClasspathResolver());
    }

    public StubFailureValidator(ShadowJavaCompiler compiler, BuildClasspathResolver classpathResolver) {
        this.compiler = compiler;
        this.classpathResolver = classpathResolver;
    }

    public List<ViolationItem> validate(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            Path checkSourceFile
    ) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String targetRel = classpathResolver.targetClassToRelativeSourcePath(root, config, spec.targetClass());
        Path targetFile = root.resolve(targetRel).toAbsolutePath().normalize();
        if (!Files.isRegularFile(targetFile)) {
            return List.of(new ViolationItem(
                    "STUB_FAILURE_GATE",
                    "Target class source file does not exist: " + targetRel,
                    targetRel,
                    1,
                    Map.of(),
                    "Create a throwing signature stub for " + spec.targetClass() + " before locking the spec."
            ));
        }

        String checkFqn = extractPrimaryTypeFqn(checkSourceFile);
        if (checkFqn == null || checkFqn.isBlank()) {
            return List.of(new ViolationItem(
                    "STUB_FAILURE_GATE",
                    "Unable to determine check class FQN",
                    ShadowJavaCompiler.toRelativePath(root, checkSourceFile),
                    1,
                    Map.of(),
                    "Ensure the harness file declares a top-level class."
            ));
        }

        List<ViolationItem> throwingResult = testWithStubVariant(
                root, config, spec, targetFile, targetRel, checkSourceFile, checkFqn, true);
        if (!throwingResult.isEmpty()) {
            return throwingResult;
        }

        return testWithStubVariant(
                root, config, spec, targetFile, targetRel, checkSourceFile, checkFqn, false);
    }

    private List<ViolationItem> testWithStubVariant(
            Path root,
            VericodeConfig config,
            PassportSpec spec,
            Path targetFile,
            String targetRel,
            Path checkSourceFile,
            String checkFqn,
            boolean throwingMode
    ) {
        Path cacheDir = root.resolve(".vericode").resolve("cache");
        Path stubSrcRoot = cacheDir.resolve("stub-src");
        Path stubClassesDir = cacheDir.resolve("stub-classes");
        Path stubFile = stubSrcRoot.resolve(targetRel);

        try {
            ShadowJavaCompiler.deleteRecursively(stubSrcRoot);
            Files.createDirectories(stubFile.getParent());
            String stubSource = generateStubSource(targetFile, spec.targetClass(), spec.entryMethod(), throwingMode);
            Files.writeString(stubFile, stubSource, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write synthetic stub source: " + stubFile, e);
        }

        List<Path> projectSources = ShadowJavaCompiler.discoverJavaFiles(
                root, ShadowJavaCompiler.effectiveSourceRoots(config, null));
        List<Path> compileSources = new ArrayList<>();
        for (Path src : projectSources) {
            if (!src.equals(targetFile)) {
                compileSources.add(src);
            }
        }
        compileSources.add(stubFile);
        compileSources.add(checkSourceFile.toAbsolutePath().normalize());

        CompileResult compiled = compiler.compile(root, compileSources, stubClassesDir, List.of(), true);
        if (!compiled.success()) {
            return compiled.violations();
        }

        return executeCheckAgainstStub(root, stubClassesDir, compiled.classpath(), checkSourceFile, checkFqn, throwingMode);
    }

    private List<ViolationItem> executeCheckAgainstStub(
            Path root,
            Path stubClassesDir,
            List<Path> classpath,
            Path checkSourceFile,
            String checkFqn,
            boolean throwingMode
    ) {
        String checkRel = ShadowJavaCompiler.toRelativePath(root, checkSourceFile);
        List<URL> urls = new ArrayList<>();
        urls.add(toUrl(stubClassesDir));
        Path shadowClassesDir = root.resolve(".vericode").resolve("cache").resolve("shadow-classes").toAbsolutePath().normalize();
        if (Files.isDirectory(shadowClassesDir)) {
            urls.add(toUrl(shadowClassesDir));
        }
        for (Path entry : classpath) {
            urls.add(toUrl(entry));
        }

        ClassLoader parentLoader = StubFailureValidator.class.getClassLoader();
        Path dbPath = root.resolve(".vericode").resolve("cache").resolve("jqwik-database-stub").toAbsolutePath().normalize();

        synchronized (ShadowJavaCompiler.EXECUTION_LOCK) {
            ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
            PrintStream previousOut = System.out;
            try (URLClassLoader stubLoader = new URLClassLoader(urls.toArray(URL[]::new), parentLoader)) {
                Thread.currentThread().setContextClassLoader(stubLoader);
                System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

                Class<?> checkClass = Class.forName(checkFqn, true, stubLoader);
                SummaryGeneratingListener summaryListener = new SummaryGeneratingListener();
                LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(checkClass))
                        .configurationParameter("jqwik.tries.default", "10")
                        .configurationParameter("jqwik.reporting.usejunitplatform", "true")
                        .configurationParameter("jqwik.database", dbPath.toString())
                        .build();
                Launcher launcher = LauncherFactory.create();
                launcher.execute(request, summaryListener);

                long found = summaryListener.getSummary().getTestsFoundCount();
                long failed = summaryListener.getSummary().getTotalFailureCount();
                if (found == 0) {
                    return List.of(new ViolationItem(
                            "STUB_FAILURE_GATE",
                            "Harness produced zero executable checks",
                            checkRel,
                            1,
                            Map.of(),
                            "Add @Property or @Test methods annotated with @ChecksRule(\"R...\")."
                    ));
                }
                if (failed == 0) {
                    String modeDesc = throwingMode ? "throwing UnsupportedOperationException stub" : "trivial default-return stub";
                    return List.of(new ViolationItem(
                            "STUB_FAILURE_GATE",
                            "Harness passed against a degenerate " + modeDesc,
                            checkRel,
                            1,
                            Map.of("testsFound", found, "failures", failed, "stubMode", throwingMode ? "throwing" : "default"),
                            "Your Check harness must assert actual contract behavior so it fails when targetClass is unimplemented."
                    ));
                }
                return List.of();
            } catch (ClassNotFoundException | LinkageError e) {
                return List.of(new ViolationItem(
                        "STUB_FAILURE_GATE",
                        "Failed to load compiled check class: " + checkFqn,
                        checkRel,
                        1,
                        Map.of("errorType", e.getClass().getSimpleName()),
                        e.getMessage() != null ? e.getMessage() : e.toString()
                ));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to close stub classloader", e);
            } finally {
                System.setOut(previousOut);
                Thread.currentThread().setContextClassLoader(previousTccl);
            }
        }
    }

    static String generateStubSource(Path targetFile, String targetClassFqn, String entryMethod, boolean throwingMode)
            throws IOException {
        String source = Files.readString(targetFile, StandardCharsets.UTF_8);
        spoon.Launcher launcher = new spoon.Launcher();
        launcher.getEnvironment().setComplianceLevel(21);
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setCommentEnabled(false);
        launcher.getEnvironment().setIgnoreDuplicateDeclarations(true);
        launcher.getEnvironment().setShouldCompile(false);
        launcher.getEnvironment().setLevel("OFF");
        launcher.addInputResource(targetFile.toAbsolutePath().toString());
        CtModel model = launcher.buildModel();

        CtType<?> targetType = findTargetType(model, targetClassFqn);
        if (targetType == null) {
            throw new IllegalStateException("Target type not found in " + targetFile + ": " + targetClassFqn);
        }

        List<BodyReplacement> replacements = new ArrayList<>();
        for (CtMethod<?> method : targetType.getMethods()) {
            if (!method.getSimpleName().equals(entryMethod)) {
                continue;
            }
            CtBlock<?> body = method.getBody();
            if (body == null || !body.getPosition().isValidPosition()) {
                continue;
            }
            int start = body.getPosition().getSourceStart();
            int end = body.getPosition().getSourceEnd();
            if (start < 0 || end < start || end >= source.length()) {
                continue;
            }
            String returnType = method.getType() == null ? "void" : method.getType().getQualifiedName();
            String replacement = throwingMode
                    ? "{\n        throw new UnsupportedOperationException(\"vericode_stub\");\n    }"
                    : defaultBody(returnType);
            replacements.add(new BodyReplacement(start, end, replacement));
        }

        if (replacements.isEmpty()) {
            throw new IllegalStateException("Entry method '" + entryMethod + "' with body not found in " + targetClassFqn);
        }

        replacements.sort(Comparator.comparingInt(BodyReplacement::start).reversed());
        StringBuilder updated = new StringBuilder(source);
        for (BodyReplacement rep : replacements) {
            updated.replace(rep.start(), rep.end() + 1, rep.code());
        }
        return updated.toString();
    }

    static String extractPrimaryTypeFqn(Path javaFile) {
        spoon.Launcher launcher = new spoon.Launcher();
        launcher.getEnvironment().setComplianceLevel(21);
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setCommentEnabled(false);
        launcher.getEnvironment().setIgnoreDuplicateDeclarations(true);
        launcher.getEnvironment().setShouldCompile(false);
        launcher.getEnvironment().setLevel("OFF");
        launcher.addInputResource(javaFile.toAbsolutePath().toString());
        CtModel model = launcher.buildModel();

        String fileName = javaFile.getFileName().toString();
        String expectedSimple = fileName.endsWith(".java") ? fileName.substring(0, fileName.length() - 5) : fileName;
        Optional<CtType<?>> matching = model.getAllTypes().stream()
                .filter(t -> t.isTopLevel() && t.getSimpleName().equals(expectedSimple))
                .findFirst();
        if (matching.isPresent()) {
            return matching.get().getQualifiedName();
        }
        return model.getAllTypes().stream()
                .filter(CtType::isTopLevel)
                .map(CtType::getQualifiedName)
                .findFirst()
                .orElse(null);
    }

    private static CtType<?> findTargetType(CtModel model, String targetClassFqn) {
        for (CtType<?> type : model.getAllTypes()) {
            if (type.getQualifiedName().equals(targetClassFqn)) {
                return type;
            }
        }
        String simple = targetClassFqn.contains(".")
                ? targetClassFqn.substring(targetClassFqn.lastIndexOf('.') + 1)
                : targetClassFqn;
        for (CtType<?> type : model.getAllTypes()) {
            if (type.getSimpleName().equals(simple)) {
                return type;
            }
        }
        return null;
    }

    private static String defaultBody(String returnType) {
        return switch (returnType) {
            case "void" -> "{\n        return;\n    }";
            case "boolean" -> "{\n        return false;\n    }";
            case "byte" -> "{\n        return (byte) 0;\n    }";
            case "short" -> "{\n        return (short) 0;\n    }";
            case "int" -> "{\n        return 0;\n    }";
            case "long" -> "{\n        return 0L;\n    }";
            case "float" -> "{\n        return 0.0f;\n    }";
            case "double" -> "{\n        return 0.0d;\n    }";
            case "char" -> "{\n        return '\\0';\n    }";
            default -> "{\n        return null;\n    }";
        };
    }

    private static URL toUrl(Path path) {
        try {
            return path.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException("Invalid URL for path: " + path, e);
        }
    }

    private record BodyReplacement(int start, int end, String code) {
    }
}
