package io.vericode.java.classpath;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.ProjectState.VericodeConfig;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public class BuildClasspathResolver {

    private static final String CP_PREFIX = "VC_CP=";
    private static final long COMMAND_TIMEOUT_SECONDS = 60;
    private static final Set<String> SKIPPED_DIRS = Set.of(
            ".git", ".vericode", "target", "build", "node_modules", ".gradle", ".idea", ".agents");
    private static final List<String> OUTPUT_DIRS = List.of(
            "target/classes", "target/test-classes", "build/classes/java/main", "build/classes/java/test");
    private static final String INIT_SCRIPT = """
            allprojects {
                tasks.register("vericodePrintClasspath") {
                    doLast {
                        ["testCompileClasspath", "testRuntimeClasspath"].each { cfgName ->
                            configurations.findByName(cfgName)?.files?.each {
                                println("VC_CP=" + it.absolutePath)
                            }
                        }
                    }
                }
            }
            """;

    public record CommandResult(int exitCode, String stdout) {
    }

    @FunctionalInterface
    public interface CommandRunner {
        CommandResult run(Path workingDir, List<String> command) throws IOException;
    }

    private final CommandRunner runner;

    public BuildClasspathResolver() {
        this(COMMAND_TIMEOUT_SECONDS);
    }

    BuildClasspathResolver(long timeoutSeconds) {
        this((workingDir, command) -> runProcess(workingDir, command, timeoutSeconds));
    }

    public BuildClasspathResolver(CommandRunner runner) {
        this.runner = runner;
    }

    public List<Path> resolveProjectClasspath(Path workspaceRoot) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path cacheDir = root.resolve(".vericode").resolve("cache");
        String hash = hashBuildFiles(root);
        Path cpFile = cacheDir.resolve("cp-" + hash + ".txt");

        boolean maven = Files.isRegularFile(root.resolve("pom.xml"));
        boolean gradle = hasGradleBuild(root);
        if (!maven && !gradle) {
            return withOutputDirsAndLibJars(root, List.of());
        }

        try {
            if (Files.isRegularFile(cpFile)) {
                List<Path> cached = parseEntries(Files.readString(cpFile, StandardCharsets.UTF_8));
                if (cached.stream().allMatch(Files::exists)) {
                    return withOutputDirsAndLibJars(root, cached);
                }
            }
            Files.createDirectories(cacheDir);
            String resolved = maven ? resolveMaven(root, cacheDir) : resolveGradle(root, cacheDir);
            if (resolved == null) {
                return withOutputDirsAndLibJars(root, List.of());
            }
            Files.writeString(cpFile, resolved, StandardCharsets.UTF_8);
            return withOutputDirsAndLibJars(root, parseEntries(resolved));
        } catch (IOException e) {
            return withOutputDirsAndLibJars(root, List.of());
        }
    }

    public Optional<Path> resolveTypeSourceFile(Path workspaceRoot, VericodeConfig config, String fqn) {
        if (fqn == null || fqn.isBlank()) {
            return Optional.empty();
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        List<String> roots = new ArrayList<>();
        if (config != null && !config.sourceRoots().isEmpty()) {
            roots.addAll(config.sourceRoots());
        } else {
            roots.add("src/main/java");
        }
        if (config != null && config.testSourceRoot() != null && !config.testSourceRoot().isBlank()) {
            roots.add(config.testSourceRoot());
        }
        String candidate = fqn.trim();
        while (!candidate.isEmpty()) {
            String relative = candidate.replace('.', '/') + ".java";
            for (String sourceRoot : roots) {
                Path path = root.resolve(trimSlashes(sourceRoot) + "/" + relative).normalize();
                if (Files.isRegularFile(path)) {
                    return Optional.of(path);
                }
            }
            int dot = candidate.lastIndexOf('.');
            if (dot < 0) {
                break;
            }
            candidate = candidate.substring(0, dot);
        }
        return Optional.empty();
    }

    public String targetClassToRelativeSourcePath(Path workspaceRoot, VericodeConfig config, String targetClassFqn) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Optional<Path> resolved = resolveTypeSourceFile(root, config, targetClassFqn);
        if (resolved.isPresent() && resolved.get().startsWith(root)) {
            return root.relativize(resolved.get()).toString().replace('\\', '/');
        }
        List<String> sourceRoots = config != null && !config.sourceRoots().isEmpty()
                ? config.sourceRoots()
                : List.of("src/main/java");
        return trimSlashes(sourceRoots.get(0)) + "/" + targetClassFqn.replace('.', '/') + ".java";
    }

    public List<String> discoverProtectedSupportPaths(Path workspaceRoot, VericodeConfig config, PassportSpec spec) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        VericodeConfig effective = config == null ? VericodeConfig.defaults() : config;
        Set<String> paths = new LinkedHashSet<>();
        String targetPackage = packageOf(spec.targetClass());

        if (spec.signature() != null) {
            addTypePaths(root, effective, targetPackage, spec.signature().input(), paths);
            addTypePaths(root, effective, targetPackage, spec.signature().output(), paths);
            addTypePaths(root, effective, targetPackage, spec.signature().errors(), paths);
            addTypePaths(root, effective, targetPackage, spec.signature().resultWrapper(), paths);
        }
        for (EffectAllowance effect : spec.effects()) {
            addTypePaths(root, effective, targetPackage, effect.port(), paths);
        }

        String testRoot = effective.testSourceRoot() == null || effective.testSourceRoot().isBlank()
                ? "src/test/java"
                : trimSlashes(effective.testSourceRoot());
        Path testPackageDir = targetPackage.isEmpty()
                ? root.resolve(testRoot)
                : root.resolve(testRoot).resolve(targetPackage.replace('.', '/'));
        if (Files.isDirectory(testPackageDir)) {
            try (Stream<Path> walk = Files.list(testPackageDir)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return name.endsWith("Test.java") || name.endsWith("Tests.java");
                        })
                        .sorted()
                        .forEach(p -> addRelative(root, p, paths));
            } catch (IOException ignored) {
            }
        }
        return List.copyOf(paths);
    }

    private void addTypePaths(Path root, VericodeConfig config, String targetPackage, String rawType, Set<String> paths) {
        if (rawType == null || rawType.isBlank()) {
            return;
        }
        String cleaned = rawType.replaceAll("<[^>]*>", "").trim();
        for (String token : cleaned.split("[,|&]")) {
            String typeName = token.trim();
            if (typeName.isEmpty()) {
                continue;
            }
            Optional<Path> found = resolveTypeSourceFile(root, config, typeName);
            if (found.isEmpty() && !typeName.contains(".") && !targetPackage.isEmpty()) {
                found = resolveTypeSourceFile(root, config, targetPackage + "." + typeName);
            }
            found.ifPresent(p -> addRelative(root, p, paths));
        }
    }

    private void addRelative(Path root, Path file, Set<String> paths) {
        Path normalized = file.toAbsolutePath().normalize();
        if (normalized.startsWith(root)) {
            paths.add(root.relativize(normalized).toString().replace('\\', '/'));
        }
    }

    private String resolveMaven(Path root, Path cacheDir) throws IOException {
        Path mvnw = root.resolve("mvnw");
        String mvn = Files.isExecutable(mvnw) ? mvnw.toString() : "mvn";
        Path rawOut = cacheDir.resolve("mvn-cp.tmp");
        Files.deleteIfExists(rawOut);
        CommandResult result = tryRun(root, List.of(
                mvn, "-q", "test-compile", "dependency:build-classpath", "-Dmdep.outputFile=" + rawOut));
        if (result == null || result.exitCode() != 0 || !Files.isRegularFile(rawOut)) {
            return null;
        }
        String content = Files.readString(rawOut, StandardCharsets.UTF_8);
        Files.deleteIfExists(rawOut);
        return content;
    }

    private String resolveGradle(Path root, Path cacheDir) throws IOException {
        Path init = cacheDir.resolve("extract-cp.init.gradle");
        Files.writeString(init, INIT_SCRIPT, StandardCharsets.UTF_8);
        Path gradlew = root.resolve("gradlew");
        String gradle = Files.isExecutable(gradlew) ? gradlew.toString() : "gradle";

        CommandResult result = tryRun(root, List.of(
                gradle, "-q", "--no-daemon", "--offline", "--init-script", init.toString(), "vericodePrintClasspath"));
        if (result == null) {
            return null;
        }
        if (result.exitCode() != 0) {
            result = tryRun(root, List.of(
                    gradle, "-q", "--no-daemon", "--init-script", init.toString(), "vericodePrintClasspath"));
        }
        if (result == null || result.exitCode() != 0) {
            return null;
        }
        Set<String> entries = new LinkedHashSet<>();
        for (String line : result.stdout().split("\\R")) {
            if (line.startsWith(CP_PREFIX)) {
                entries.addAll(parseEntryStrings(line.substring(CP_PREFIX.length())));
            }
        }
        return entries.isEmpty() ? null : String.join(File.pathSeparator, entries);
    }

    private CommandResult tryRun(Path root, List<String> command) {
        try {
            return runner.run(root, command);
        } catch (IOException e) {
            return null;
        }
    }

    private static List<Path> withOutputDirsAndLibJars(Path root, List<Path> entries) {
        Set<Path> all = new LinkedHashSet<>();
        for (String dir : OUTPUT_DIRS) {
            Path path = root.resolve(dir);
            if (Files.isDirectory(path)) {
                all.add(path);
            }
        }
        Path libDir = root.resolve("lib");
        if (Files.isDirectory(libDir)) {
            try (Stream<Path> jars = Files.list(libDir)) {
                jars.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".jar"))
                        .sorted()
                        .forEach(all::add);
            } catch (IOException ignored) {
            }
        }
        all.addAll(entries);
        return List.copyOf(all);
    }

    private static List<Path> parseEntries(String raw) {
        List<Path> entries = new ArrayList<>();
        for (String entry : parseEntryStrings(raw)) {
            entries.add(Path.of(entry));
        }
        return entries;
    }

    private static List<String> parseEntryStrings(String raw) {
        List<String> entries = new ArrayList<>();
        for (String entry : raw.trim().split(File.pathSeparator)) {
            if (!entry.isBlank()) {
                entries.add(entry.trim());
            }
        }
        return entries;
    }

    private static boolean hasGradleBuild(Path root) {
        try (Stream<Path> files = Files.list(root)) {
            return files.anyMatch(p -> p.getFileName().toString().startsWith("build.gradle"));
        } catch (IOException e) {
            return false;
        }
    }

    private static String hashBuildFiles(Path root) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 6)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> !isSkipped(root, p))
                    .filter(BuildClasspathResolver::isBuildFile)
                    .sorted()
                    .forEach(files::add);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Path file : files) {
                digest.update(root.relativize(file).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Files.readAllBytes(file));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isSkipped(Path root, Path file) {
        Path relative = root.relativize(file);
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            if (SKIPPED_DIRS.contains(relative.getName(i).toString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBuildFile(Path file) {
        String name = file.getFileName().toString();
        if (name.equals("pom.xml") || name.startsWith("build.gradle") || name.startsWith("settings.gradle")) {
            return true;
        }
        return name.equals("libs.versions.toml") && file.getParent() != null
                && file.getParent().getFileName().toString().equals("gradle");
    }

    private static String packageOf(String fqn) {
        if (fqn == null) {
            return "";
        }
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? "" : fqn.substring(0, dot);
    }

    private static String trimSlashes(String value) {
        String result = value.replace('\\', '/');
        while (result.startsWith("/")) {
            result = result.substring(1);
        }
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static CommandResult runProcess(Path workingDir, List<String> command, long timeoutSeconds)
            throws IOException {
        Path stdoutFile = Files.createTempFile("vericode-cp-", ".out");
        try {
            Process process = new ProcessBuilder(command)
                    .directory(workingDir.toFile())
                    .redirectOutput(stdoutFile.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try {
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                    return new CommandResult(-1, "");
                }
                String stdout = Files.readString(stdoutFile, StandardCharsets.UTF_8);
                return new CommandResult(process.exitValue(), stdout);
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                return new CommandResult(-1, "");
            }
        } finally {
            Files.deleteIfExists(stdoutFile);
        }
    }
}
