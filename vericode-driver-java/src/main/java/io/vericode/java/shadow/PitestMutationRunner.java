package io.vericode.java.shadow;

import io.vericode.java.classpath.BuildClasspathResolver;
import io.vericode.java.shadow.ShadowJavaCompiler.CompileResult;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class PitestMutationRunner {

    private static final double DEFAULT_THRESHOLD = 0.85;
    private static final long DEFAULT_PITEST_TIMEOUT_SECONDS = 120;
    private static final Set<String> RETURN_VAL_MUTATORS = Set.of(
            "EmptyObjectReturnValsMutator",
            "NullReturnValsMutator",
            "BooleanTrueReturnValsMutator",
            "BooleanFalseReturnValsMutator"
    );

    private final ShadowJavaCompiler compiler;
    private final BuildClasspathResolver classpathResolver;
    private final long timeoutSeconds;

    public PitestMutationRunner() {
        this(new ShadowJavaCompiler(), new BuildClasspathResolver(), DEFAULT_PITEST_TIMEOUT_SECONDS);
    }

    public PitestMutationRunner(ShadowJavaCompiler compiler, BuildClasspathResolver classpathResolver) {
        this(compiler, classpathResolver, DEFAULT_PITEST_TIMEOUT_SECONDS);
    }

    PitestMutationRunner(ShadowJavaCompiler compiler, BuildClasspathResolver classpathResolver, long timeoutSeconds) {
        this.compiler = compiler;
        this.classpathResolver = classpathResolver;
        this.timeoutSeconds = timeoutSeconds;
    }

    public record MutationResult(
            boolean passed,
            int mutantsTotal,
            int mutantsKilled,
            List<ViolationItem> violations
    ) {
    }

    public MutationResult run(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            String checkFqn,
            Path shadowClassesDir,
            List<Path> fullClasspath,
            VerificationConfig verifyConfig
    ) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String targetRel = classpathResolver.targetClassToRelativeSourcePath(root, config, spec.targetClass());
        Path targetFile = root.resolve(targetRel).toAbsolutePath().normalize();
        Path cacheDir = root.resolve(".vericode").resolve("cache");
        Path pitSrcDir = cacheDir.resolve("pitest-src");
        Path reportDir = cacheDir.resolve("pitest").resolve(sanitizeCapsuleId(spec.capsule()));

        String bridgeFqn = compilePitBridge(root, checkFqn, shadowClassesDir, pitSrcDir, cacheDir);
        if (bridgeFqn == null) {
            return new MutationResult(false, 0, 0, List.of(new ViolationItem(
                    "MUTATION_GATE",
                    "Failed to compile synthetic PITest bridge for " + checkFqn,
                    targetRel,
                    1,
                    Map.of(),
                    "Ensure Check class compiles cleanly in shadow-classes."
            )));
        }

        List<Path> pitClasspath = deduplicateClasspath(shadowClassesDir, fullClasspath);
        Path cpFile = cacheDir.resolve("pitest-cp.txt");
        Path argFile = cacheDir.resolve("pitest-jvm.args");
        Path mutationsXml = reportDir.resolve("mutations.xml");

        try {
            Files.createDirectories(reportDir);
            Files.deleteIfExists(mutationsXml);
            writeClasspathFile(cpFile, pitClasspath);
            writeJvmArgFile(argFile, pitClasspath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to prepare PITest files", e);
        }

        List<String> command = buildCommand(root, config, verifyConfig, spec.targetClass(), bridgeFqn,
                shadowClassesDir, cpFile, argFile, reportDir);

        ProcessOutcome outcome = executeProcess(root, command, timeoutSeconds);
        if (outcome.exitCode != 0) {
            return new MutationResult(false, 0, 0, List.of(new ViolationItem(
                    "MUTATION_GATE",
                    "PITest subprocess exited with code " + outcome.exitCode,
                    targetRel,
                    1,
                    Map.of("exitCode", outcome.exitCode),
                    summarizeOutput(outcome.output)
            )));
        }

        if (!Files.isRegularFile(mutationsXml)) {
            return new MutationResult(false, 0, 0, List.of(new ViolationItem(
                    "MUTATION_GATE",
                    "PITest did not generate mutations.xml report",
                    targetRel,
                    1,
                    Map.of("reportDir", reportDir.toString()),
                    summarizeOutput(outcome.output)
            )));
        }

        return evaluateMutationsXml(mutationsXml, targetFile, targetRel, spec, config, verifyConfig, outcome.output);
    }

    private String compilePitBridge(
            Path root,
            String checkFqn,
            Path shadowClassesDir,
            Path pitSrcDir,
            Path cacheDir
    ) {
        int lastDot = checkFqn.lastIndexOf('.');
        String pkg = lastDot > 0 ? checkFqn.substring(0, lastDot) : "";
        String simpleName = lastDot > 0 ? checkFqn.substring(lastDot + 1) : checkFqn;
        String bridgeSimple = simpleName + "PitBridge";
        String bridgeFqn = pkg.isEmpty() ? bridgeSimple : pkg + "." + bridgeSimple;
        String relFile = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + bridgeSimple + ".java";
        Path bridgeFile = pitSrcDir.resolve(relFile);
        String dbPath = cacheDir.resolve("jqwik-database-pit").toAbsolutePath().normalize()
                .toString().replace("\\", "\\\\");

        StringBuilder code = new StringBuilder();
        if (!pkg.isEmpty()) {
            code.append("package ").append(pkg).append(";\n\n");
        }
        code.append("""
                import org.junit.jupiter.api.Test;
                import org.junit.platform.engine.discovery.DiscoverySelectors;
                import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
                import org.junit.platform.launcher.core.LauncherFactory;
                import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

                public class %s {
                    @Test
                    public void verifyAllContractChecks() {
                        SummaryGeneratingListener listener = new SummaryGeneratingListener();
                        var req = LauncherDiscoveryRequestBuilder.request()
                            .selectors(DiscoverySelectors.selectClass(%s.class))
                            .configurationParameter("jqwik.tries.default", "40")
                            .configurationParameter("jqwik.reporting.usejunitplatform", "true")
                            .configurationParameter("jqwik.database", "%s")
                            .build();
                        LauncherFactory.create().execute(req, listener);
                        if (listener.getSummary().getTestsFoundCount() == 0) {
                            throw new AssertionError("No contract checks found in %s");
                        }
                        if (listener.getSummary().getTotalFailureCount() > 0) {
                            var f = listener.getSummary().getFailures().get(0);
                            throw new AssertionError(f.getTestIdentifier().getDisplayName() + ": " + f.getException());
                        }
                    }
                }
                """.formatted(bridgeSimple, checkFqn, dbPath, checkFqn));

        try {
            ShadowJavaCompiler.deleteRecursively(pitSrcDir);
            Files.createDirectories(bridgeFile.getParent());
            Files.writeString(bridgeFile, code.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write PITest bridge source", e);
        }

        CompileResult result = compiler.compile(
                root, List.of(bridgeFile), shadowClassesDir, List.of(shadowClassesDir), false);
        return result.success() ? bridgeFqn : null;
    }

    private List<String> buildCommand(
            Path root,
            VericodeConfig config,
            VerificationConfig verifyConfig,
            String targetClass,
            String bridgeFqn,
            Path shadowClassesDir,
            Path cpFile,
            Path argFile,
            Path reportDir
    ) {
        String javaBin = ProcessHandle.current().info().command()
                .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());

        List<String> sourceDirs = new ArrayList<>();
        for (String rel : ShadowJavaCompiler.effectiveSourceRoots(
                config, verifyConfig != null ? verifyConfig.sourceRoots() : null)) {
            Path dir = root.resolve(rel).toAbsolutePath().normalize();
            if (Files.isDirectory(dir)) {
                sourceDirs.add(dir.toString());
            }
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("@" + argFile.toAbsolutePath());
        cmd.add("org.pitest.mutationtest.commandline.MutationCoverageReport");
        cmd.add("--classPathFile");
        cmd.add(cpFile.toAbsolutePath().toString());
        cmd.add("--reportDir");
        cmd.add(reportDir.toAbsolutePath().toString());
        cmd.add("--targetClasses");
        cmd.add(targetClass);
        cmd.add("--targetTests");
        cmd.add(bridgeFqn);
        cmd.add("--mutableCodePaths");
        cmd.add(shadowClassesDir.toAbsolutePath().toString());
        if (!sourceDirs.isEmpty()) {
            cmd.add("--sourceDirs");
            cmd.add(String.join(",", sourceDirs));
        }
        cmd.add("--outputFormats");
        cmd.add("XML");
        cmd.add("--timestampedReports=false");
        cmd.add("--threads=2");
        cmd.add("--failWhenNoMutations=false");
        return cmd;
    }

    private MutationResult evaluateMutationsXml(
            Path mutationsXml,
            Path targetFile,
            String targetRel,
            PassportSpec spec,
            VericodeConfig config,
            VerificationConfig verifyConfig,
            String processOutput
    ) {
        List<String> sourceLines = readLinesQuietly(targetFile);
        int total = 0;
        int killed = 0;
        boolean hasForbiddenReturnSurvivor = false;
        List<ViolationItem> survivingViolations = new ArrayList<>();

        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(mutationsXml.toFile());
            NodeList nodes = doc.getElementsByTagName("mutation");

            for (int i = 0; i < nodes.getLength(); i++) {
                Element elem = (Element) nodes.item(i);
                String status = elem.getAttribute("status");
                total++;
                if ("KILLED".equals(status) || "TIMED_OUT".equals(status)) {
                    killed++;
                    continue;
                }
                if ("SURVIVED".equals(status) || "NO_COVERAGE".equals(status)) {
                    int line = parseInt(childText(elem, "lineNumber"), 1);
                    String mutatorFull = childText(elem, "mutator");
                    String mutator = simpleName(mutatorFull);
                    String description = childText(elem, "description");
                    String method = childText(elem, "mutatedMethod");

                    boolean errorReturnSurvivor = RETURN_VAL_MUTATORS.contains(mutator)
                            && isErrorReturnLine(sourceLines, line, spec);
                    if (errorReturnSurvivor) {
                        hasForbiddenReturnSurvivor = true;
                    }

                    Map<String, Object> counterexample = new LinkedHashMap<>();
                    counterexample.put("mutator", mutator);
                    counterexample.put("description", description);
                    counterexample.put("method", method);
                    counterexample.put("status", status);

                    String hint = "Line " + line + ": " + description + " (" + mutator
                            + ") survived without failing any contract check; add or strengthen a @ChecksRule property.";
                    survivingViolations.add(new ViolationItem(
                            "MUTATION_SURVIVED",
                            "Surviving mutant (" + mutator + "): " + description,
                            targetRel,
                            line,
                            counterexample,
                            hint
                    ));
                }
            }
        } catch (Exception e) {
            return new MutationResult(false, 0, 0, List.of(new ViolationItem(
                    "MUTATION_GATE",
                    "Failed to parse PITest mutations.xml",
                    targetRel,
                    1,
                    Map.of(),
                    e.getMessage()
            )));
        }

        if (total == 0) {
            return new MutationResult(false, 0, 0, List.of(new ViolationItem(
                    "MUTATION_GATE",
                    "PITest generated 0 mutants for " + spec.targetClass(),
                    targetRel,
                    1,
                    Map.of("mutantsTotal", 0),
                    "Ensure targetClass contains executable bytecode and PitBridge discovered tests. "
                            + summarizeOutput(processOutput)
            )));
        }

        double threshold = resolveThreshold(config, verifyConfig);
        double killRatio = (double) killed / total;
        boolean passed = killRatio >= threshold && !hasForbiddenReturnSurvivor;
        if (passed) {
            return new MutationResult(true, total, killed, List.of());
        }
        survivingViolations.sort(Comparator.comparingInt(ViolationItem::line));
        return new MutationResult(false, total, killed, List.copyOf(survivingViolations));
    }

    private static boolean isErrorReturnLine(List<String> lines, int lineNumber, PassportSpec spec) {
        if (lineNumber <= 0 || lineNumber > lines.size()) {
            return false;
        }
        String line = lines.get(lineNumber - 1);
        if (!line.contains("return")) {
            return false;
        }
        if (spec != null && spec.signature() != null && spec.signature().errors() != null) {
            String errSimple = simpleName(spec.signature().errors());
            if (!errSimple.isBlank() && line.matches(".*\\b" + java.util.regex.Pattern.quote(errSimple) + "\\b.*")) {
                return true;
            }
        }
        return line.matches(".*\\b(Err|Error|Failure|Reject|Invalid)\\b.*")
                || line.matches(".*\\.(err|fail|failure|reject)\\s*\\(.*")
                || line.matches(".*\\breturn\\s+false\\s*;.*");
    }

    private static double resolveThreshold(VericodeConfig config, VerificationConfig verifyConfig) {
        if (verifyConfig != null && verifyConfig.mutationThreshold() > 0) {
            return verifyConfig.mutationThreshold();
        }
        if (config != null && config.mutationThreshold() > 0) {
            return config.mutationThreshold();
        }
        return DEFAULT_THRESHOLD;
    }

    static List<Path> deduplicateClasspath(Path shadowClassesDir, List<Path> fullClasspath) {
        return deduplicateClasspath(shadowClassesDir, System.getProperty("java.class.path", ""), fullClasspath);
    }

    static List<Path> deduplicateClasspath(Path shadowClassesDir, String selfClassPath, List<Path> fullClasspath) {
        Set<Path> entries = new LinkedHashSet<>();
        entries.add(shadowClassesDir.toAbsolutePath().normalize());
        if (selfClassPath != null && !selfClassPath.isBlank()) {
            for (String raw : selfClassPath.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (!raw.isBlank()) {
                    Path entry = Path.of(raw.trim());
                    if (Files.exists(entry)) {
                        entries.add(entry.toAbsolutePath().normalize());
                    }
                }
            }
        }
        if (fullClasspath != null) {
            for (Path entry : fullClasspath) {
                if (entry != null && Files.exists(entry)) {
                    entries.add(entry.toAbsolutePath().normalize());
                }
            }
        }
        return List.copyOf(entries);
    }

    private static void writeClasspathFile(Path cpFile, List<Path> entries) throws IOException {
        List<String> lines = entries.stream().map(Path::toString).toList();
        Files.write(cpFile, lines, StandardCharsets.UTF_8);
    }

    private static void writeJvmArgFile(Path argFile, List<Path> entries) throws IOException {
        String joined = String.join(File.pathSeparator, entries.stream().map(Path::toString).toList());
        String escaped = joined.replace("\\", "\\\\").replace("\"", "\\\"");
        Files.writeString(argFile, "-cp\n\"" + escaped + "\"\n", StandardCharsets.UTF_8);
    }

    static ProcessOutcome executeProcess(Path root, List<String> command, long timeoutSec) {
        Path logFile = null;
        try {
            logFile = Files.createTempFile("vericode-pitest-", ".log");
            Process process = new ProcessBuilder(command)
                    .directory(root.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(logFile.toFile())
                    .start();
            if (!process.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                String output = Files.readString(logFile, StandardCharsets.UTF_8);
                return new ProcessOutcome(-1, "PITest timed out after " + timeoutSec + "s\n" + output);
            }
            String output = Files.readString(logFile, StandardCharsets.UTF_8);
            return new ProcessOutcome(process.exitValue(), output);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to execute PITest subprocess", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProcessOutcome(-1, "PITest execution interrupted");
        } finally {
            if (logFile != null) {
                try {
                    Files.deleteIfExists(logFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static List<String> readLinesQuietly(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String childText(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() == 0) {
            return "";
        }
        String text = list.item(0).getTextContent();
        return text == null ? "" : text.trim();
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String simpleName(String fqn) {
        if (fqn == null) {
            return "";
        }
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? fqn : fqn.substring(dot + 1);
    }

    private static String sanitizeCapsuleId(String capsule) {
        if (capsule == null || capsule.isBlank()) {
            return "default";
        }
        return capsule.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String summarizeOutput(String output) {
        if (output == null || output.isBlank()) {
            return "No subprocess output.";
        }
        String[] lines = output.split("\\R");
        int start = Math.max(0, lines.length - 12);
        return String.join("\n", List.of(lines).subList(start, lines.length));
    }

    record ProcessOutcome(int exitCode, String output) {
    }
}
