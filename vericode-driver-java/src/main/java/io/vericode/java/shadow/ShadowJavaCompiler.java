package io.vericode.java.shadow;

import io.vericode.java.classpath.BuildClasspathResolver;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

public class ShadowJavaCompiler {

    static final Object EXECUTION_LOCK = new Object();

    private final BuildClasspathResolver classpathResolver;

    public ShadowJavaCompiler() {
        this(new BuildClasspathResolver());
    }

    public ShadowJavaCompiler(BuildClasspathResolver classpathResolver) {
        this.classpathResolver = classpathResolver;
    }

    public record CompileResult(boolean success, Path outputDir, List<Path> classpath, List<ViolationItem> violations) {
    }

    public CompileResult compileShadow(
            Path workspaceRoot,
            VericodeConfig config,
            Path checkSourceFile,
            Path outputDir
    ) {
        List<Path> sources = new ArrayList<>(discoverJavaFiles(workspaceRoot, effectiveSourceRoots(config, null)));
        if (checkSourceFile != null) {
            sources.add(checkSourceFile.toAbsolutePath().normalize());
        }
        return compile(workspaceRoot, sources, outputDir, List.of(), true);
    }

    public CompileResult compile(
            Path workspaceRoot,
            List<Path> sourceFiles,
            Path outputDir,
            List<Path> extraClasspath,
            boolean cleanOutput
    ) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path targetDir = outputDir.toAbsolutePath().normalize();
        List<Path> uniqueSources = deduplicateExisting(sourceFiles);
        List<Path> fullClasspath = buildFullClasspath(root, extraClasspath);

        if (uniqueSources.isEmpty()) {
            return new CompileResult(false, targetDir, fullClasspath, List.of(
                    new ViolationItem("COMPILE_ERROR", "No Java source files found to compile",
                            ".", 1, Map.of(), "Ensure sourceRoots contains at least one .java file.")
            ));
        }

        try {
            if (cleanOutput) {
                deleteRecursively(targetDir);
            }
            Files.createDirectories(targetDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare compiler output directory: " + targetDir, e);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System JavaCompiler is unavailable; JDK 21+ is required.");
        }

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        String cpString = joinClasspath(fullClasspath);
        List<String> options = new ArrayList<>(List.of(
                "-parameters",
                "-encoding", "UTF-8",
                "--release", "21",
                "-d", targetDir.toString()
        ));
        if (!cpString.isEmpty()) {
            options.add("-classpath");
            options.add(cpString);
        }

        boolean ok;
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
                diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(uniqueSources);
            StringWriter compilerOut = new StringWriter();
            JavaCompiler.CompilationTask task = compiler.getTask(
                    compilerOut, fileManager, diagnostics, options, null, units);
            ok = Boolean.TRUE.equals(task.call());
        } catch (IOException e) {
            throw new UncheckedIOException("Java compilation I/O failure", e);
        }

        List<ViolationItem> violations = toViolations(root, diagnostics.getDiagnostics());
        if (!ok && violations.isEmpty()) {
            violations = List.of(new ViolationItem(
                    "COMPILE_ERROR",
                    "Compilation failed without line diagnostics",
                    ".",
                    1,
                    Map.of(),
                    "Check project classpath and Java syntax."
            ));
        }
        return new CompileResult(ok && violations.isEmpty(), targetDir, fullClasspath, violations);
    }

    public List<Path> buildFullClasspath(Path workspaceRoot, List<Path> extraClasspath) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Set<Path> entries = new LinkedHashSet<>();
        if (extraClasspath != null) {
            for (Path path : extraClasspath) {
                if (path != null && Files.exists(path)) {
                    entries.add(path.toAbsolutePath().normalize());
                }
            }
        }
        for (Path path : classpathResolver.resolveProjectClasspath(root)) {
            if (path != null && Files.exists(path)) {
                entries.add(path.toAbsolutePath().normalize());
            }
        }
        String sysCp = System.getProperty("java.class.path", "");
        for (String entry : sysCp.split(File.pathSeparator)) {
            if (!entry.isBlank()) {
                Path path = Path.of(entry.trim()).toAbsolutePath().normalize();
                if (Files.exists(path)) {
                    entries.add(path);
                }
            }
        }
        return List.copyOf(entries);
    }

    public static List<Path> discoverJavaFiles(Path workspaceRoot, List<String> roots) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Set<Path> files = new LinkedHashSet<>();
        for (String relRoot : roots) {
            if (relRoot == null || relRoot.isBlank()) {
                continue;
            }
            Path dir = root.resolve(relRoot).toAbsolutePath().normalize();
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(dir, 16)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .map(p -> p.toAbsolutePath().normalize())
                        .sorted()
                        .forEach(files::add);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to scan Java files under " + dir, e);
            }
        }
        return List.copyOf(files);
    }

    public static List<String> effectiveSourceRoots(VericodeConfig config, List<String> overrideRoots) {
        if (overrideRoots != null && !overrideRoots.isEmpty()) {
            return overrideRoots;
        }
        if (config != null && !config.sourceRoots().isEmpty()) {
            return config.sourceRoots();
        }
        return List.of("src/main/java");
    }

    public static String toRelativePath(Path workspaceRoot, Path file) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path abs = file.toAbsolutePath().normalize();
        if (abs.startsWith(root)) {
            return root.relativize(abs).toString().replace('\\', '/');
        }
        return abs.toString().replace('\\', '/');
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static List<Path> deduplicateExisting(List<Path> sourceFiles) {
        Set<Path> unique = new LinkedHashSet<>();
        for (Path p : sourceFiles) {
            if (p != null && Files.isRegularFile(p)) {
                unique.add(p.toAbsolutePath().normalize());
            }
        }
        return List.copyOf(unique);
    }

    private static String joinClasspath(List<Path> paths) {
        StringBuilder sb = new StringBuilder();
        for (Path path : paths) {
            if (!sb.isEmpty()) {
                sb.append(File.pathSeparatorChar);
            }
            sb.append(path.toString());
        }
        return sb.toString();
    }

    private static List<ViolationItem> toViolations(Path root, List<Diagnostic<? extends JavaFileObject>> diagnostics) {
        List<ViolationItem> items = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics) {
            if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                continue;
            }
            String file = ".";
            JavaFileObject source = diagnostic.getSource();
            if (source != null) {
                URI uri = source.toUri();
                if ("file".equalsIgnoreCase(uri.getScheme())) {
                    file = toRelativePath(root, Path.of(uri));
                } else {
                    file = source.getName();
                }
            }
            int line = diagnostic.getLineNumber() > 0 ? (int) diagnostic.getLineNumber() : 1;
            String message = diagnostic.getMessage(Locale.ROOT);
            items.add(new ViolationItem("COMPILE_ERROR", "Java compilation error", file, line, Map.of(), message));
        }
        return List.copyOf(items);
    }
}
