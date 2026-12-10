package io.vericode.go;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.VerificationModels.ViolationItem;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class GoOverlayTestRunner {

    private static final String RUNTIME_TEMPLATE_RESOURCE = "/go-helper/runtime_test.go.tmpl";
    private static final long COMPILE_TIMEOUT_SECONDS = 60;
    private static final long RUN_TIMEOUT_SECONDS = 60;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final Pattern PACKAGE_DECL_PATTERN =
            Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern GO_DIAG_PATTERN =
            Pattern.compile("^(.+?\\.go):(\\d+):(?:\\d+:)?\\s*(.+)$");
    private static final Pattern RUN_HEADER_PATTERN =
            Pattern.compile("^===\\s+RUN\\s+(\\S+)");
    private static final Pattern PASS_LINE_PATTERN =
            Pattern.compile("^---\\s+PASS:\\s+(\\S+)\\s+\\(");
    private static final Pattern FAIL_LINE_PATTERN =
            Pattern.compile("^---\\s+FAIL:\\s+(\\S+)\\s+\\(");
    private static final Pattern RULE_DIRECTIVE_PATTERN =
            Pattern.compile("(?://\\s*vericode:rule\\s+([A-Za-z0-9_-]+)|@ChecksRule\\(\\s*\"([^\"]+)\"\\s*\\))");
    private static final Pattern FUNC_TEST_PATTERN =
            Pattern.compile("^\\s*func\\s+(Test[A-Za-z0-9_]*)\\s*\\(");
    private static final Pattern VCFALL_CALL_PATTERN =
            Pattern.compile("\\b(?:vcForAll|vcCheckRule)(?:\\[[^\\]]+\\])?\\(\\s*[A-Za-z_][A-Za-z0-9_]*\\s*,\\s*\"([^\"]+)\"");

    private final GoToolchainEnv toolchainEnv;

    public GoOverlayTestRunner() {
        this(new GoToolchainEnv());
    }

    public GoOverlayTestRunner(GoToolchainEnv toolchainEnv) {
        this.toolchainEnv = Objects.requireNonNull(toolchainEnv, "toolchainEnv must not be null");
    }

    public record CompileResult(
            boolean success,
            Path binaryPath,
            Path cacheDir,
            List<ViolationItem> violations
    ) {
    }

    public record OverlayTestResult(
            boolean passed,
            int exitCode,
            int examplesPassed,
            int propertiesPassed,
            int pbtTriesRun,
            List<ViolationItem> violations,
            String rawOutput
    ) {
    }

    public record ProcessOutcome(
            int exitCode,
            boolean timedOut,
            String output
    ) {
    }

    public CompileResult compile(
            Path workspaceRoot,
            String capsuleId,
            Path capsuleFile,
            Path checkSourceFile,
            String capsuleOverrideSource,
            String binaryFileName
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Objects.requireNonNull(checkSourceFile, "checkSourceFile must not be null");

        Path realWorkspace = toRealPathOrNormalized(workspaceRoot);
        Path realCapsuleFile = toRealPathOrNormalized(capsuleFile);
        Path realCheckFile = toRealPathOrNormalized(checkSourceFile);
        Path realPkgDir = toRealPathOrNormalized(realCapsuleFile.getParent());

        String sanitizedId = sanitizeId(capsuleId);
        Path cacheDir = realWorkspace.resolve(".vericode").resolve("cache").resolve("go").resolve(sanitizedId);
        Path binaryPath = cacheDir.resolve(binaryFileName == null || binaryFileName.isBlank() ? "check.test" : binaryFileName);

        try {
            Files.createDirectories(cacheDir);
            Files.deleteIfExists(binaryPath);

            String pkgName = extractPackageName(realCheckFile);
            if (pkgName == null || pkgName.isBlank()) {
                pkgName = extractPackageName(realCapsuleFile);
            }
            if (pkgName == null || pkgName.isBlank()) {
                pkgName = "main";
            }

            Path runtimeFile = cacheDir.resolve("vc_vericode_runtime_test.go");
            Files.writeString(runtimeFile, renderRuntimeTemplate(pkgName), StandardCharsets.UTF_8);

            Map<String, String> replaceMap = new LinkedHashMap<>();
            maskExistingPackageTests(realPkgDir, realCheckFile, replaceMap);

            String virtualCheckName = "vc_" + sanitizedId + "_check_test.go";
            String virtualRuntimeName = "vc_vericode_runtime_test.go";
            replaceMap.put(realPkgDir.resolve(virtualCheckName).toString(), realCheckFile.toString());
            replaceMap.put(realPkgDir.resolve(virtualRuntimeName).toString(), toRealPathOrNormalized(runtimeFile).toString());

            Path overrideFile = null;
            if (capsuleOverrideSource != null) {
                overrideFile = cacheDir.resolve("override_capsule.go");
                Files.writeString(overrideFile, capsuleOverrideSource, StandardCharsets.UTF_8);
                replaceMap.put(realCapsuleFile.toString(), toRealPathOrNormalized(overrideFile).toString());
            }

            Path overlayFile = cacheDir.resolve("overlay.json");
            JSON.writerWithDefaultPrettyPrinter().writeValue(overlayFile.toFile(), Map.of("Replace", replaceMap));

            Path goBin = requireGoBinary();
            String relPkg = toRelativeSlash(realWorkspace, realPkgDir);
            String pkgPattern = relPkg.isEmpty() || ".".equals(relPkg) ? "." : "./" + relPkg;

            List<String> cmd = List.of(
                    goBin.toString(),
                    "test",
                    "-c",
                    "-vet=off",
                    "-overlay",
                    toRealPathOrNormalized(overlayFile).toString(),
                    "-o",
                    binaryPath.toString(),
                    pkgPattern
            );

            ProcessOutcome outcome = executeProcess(
                    realWorkspace,
                    cmd,
                    toolchainEnv.buildGoEnv(realWorkspace),
                    COMPILE_TIMEOUT_SECONDS,
                    true
            );

            if (outcome.timedOut() || outcome.exitCode() != 0 || !Files.isRegularFile(binaryPath)) {
                List<ViolationItem> violations = parseCompileDiagnostics(
                        realWorkspace,
                        realCapsuleFile,
                        realCheckFile,
                        virtualCheckName,
                        overrideFile,
                        outcome
                );
                return new CompileResult(false, binaryPath, cacheDir, violations);
            }

            return new CompileResult(true, binaryPath, cacheDir, List.of());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed compiling Go test overlay binary", e);
        }
    }

    public OverlayTestResult executeCompiled(
            Path workspaceRoot,
            PassportSpec spec,
            Path capsuleFile,
            Path checkSourceFile,
            Path binaryPath,
            int pbtTries,
            Map<String, String> extraEnv
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Objects.requireNonNull(checkSourceFile, "checkSourceFile must not be null");
        Objects.requireNonNull(binaryPath, "binaryPath must not be null");

        Path realWorkspace = toRealPathOrNormalized(workspaceRoot);
        Path realCapsuleFile = toRealPathOrNormalized(capsuleFile);
        Path realCheckFile = toRealPathOrNormalized(checkSourceFile);
        Path realPkgDir = toRealPathOrNormalized(realCapsuleFile.getParent());
        String capsuleRel = toRelativeSlash(realWorkspace, realCapsuleFile);

        String checkRel = toRelativeSlash(realWorkspace, realCheckFile);

        Map<String, String> env = new LinkedHashMap<>(toolchainEnv.buildGoEnv(realWorkspace));
        env.put("VERICODE_PBT_TRIES", String.valueOf(pbtTries > 0 ? pbtTries : 250));
        if (extraEnv != null) {
            env.putAll(extraEnv);
        }

        ProcessOutcome outcome = executeProcess(
                realPkgDir,
                List.of(binaryPath.toString(), "-test.v"),
                env,
                RUN_TIMEOUT_SECONDS,
                true
        );

        return parseTestExecutionOutput(spec, realCheckFile, checkRel, realCapsuleFile, capsuleRel, outcome);
    }

    public Path requireGoBinary() {
        return toolchainEnv.findGoBinary()
                .orElseThrow(() -> new IllegalStateException(
                        "Go toolchain not found. Install Go 1.20+ or set VERICODE_GO_BIN / GOROOT / PATH."));
    }

    public static ProcessOutcome executeProcess(
            Path workingDir,
            List<String> command,
            Map<String, String> env,
            long timeoutSeconds,
            boolean captureOutput
    ) {
        Path logFile = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDir != null) {
                pb.directory(toRealPathOrNormalized(workingDir).toFile());
            }
            if (env != null) {
                pb.environment().clear();
                pb.environment().putAll(env);
            }
            pb.redirectErrorStream(true);
            if (captureOutput) {
                logFile = Files.createTempFile("vericode-go-", ".log");
                pb.redirectOutput(logFile.toFile());
            } else {
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            }

            Process proc = pb.start();
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
                proc.waitFor(5, TimeUnit.SECONDS);
                String out = captureOutput ? readFileQuietly(logFile) : "";
                return new ProcessOutcome(-1, true, out);
            }
            String out = captureOutput ? readFileQuietly(logFile) : "";
            return new ProcessOutcome(proc.exitValue(), false, out);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed running Go subprocess: " + String.join(" ", command), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProcessOutcome(-1, false, "Interrupted running Go subprocess");
        } finally {
            if (logFile != null) {
                try {
                    Files.deleteIfExists(logFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static Path toRealPathOrNormalized(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        if (!Files.exists(abs)) {
            return abs;
        }
        try {
            return abs.toRealPath();
        } catch (IOException e) {
            return abs;
        }
    }

    public static String toRelativeSlash(Path root, Path target) {
        Path normRoot = toRealPathOrNormalized(root);
        Path normTarget = toRealPathOrNormalized(target);
        if (normTarget.equals(normRoot)) {
            return "";
        }
        if (normTarget.startsWith(normRoot)) {
            return normRoot.relativize(normTarget).toString().replace('\\', '/');
        }
        return normTarget.toString().replace('\\', '/');
    }

    public static String extractPackageName(Path goFile) throws IOException {
        if (!Files.isRegularFile(goFile)) {
            return null;
        }
        String src = Files.readString(goFile, StandardCharsets.UTF_8);
        String stripped = stripGoComments(src);
        Matcher m = PACKAGE_DECL_PATTERN.matcher(stripped);
        return m.find() ? m.group(1) : null;
    }

    static List<ViolationItem> parseCompileDiagnostics(
            Path realWorkspace,
            Path realCapsuleFile,
            Path realCheckFile,
            String virtualCheckName,
            Path overrideFile,
            ProcessOutcome outcome
    ) {
        String capsuleRel = toRelativeSlash(realWorkspace, realCapsuleFile);
        String checkRel = toRelativeSlash(realWorkspace, realCheckFile);
        String overrideName = overrideFile != null ? overrideFile.getFileName().toString() : "";
        String capsuleFileName = realCapsuleFile.getFileName().toString();

        if (outcome.timedOut()) {
            return List.of(new ViolationItem(
                    "COMPILE_ERROR",
                    "Go compilation timed out",
                    capsuleRel,
                    1,
                    Map.of(),
                    summarizeOutput(outcome.output())
            ));
        }

        List<ViolationItem> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String rawLine : outcome.output().split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Matcher m = GO_DIAG_PATTERN.matcher(line);
            if (!m.matches()) {
                continue;
            }
            String rawFile = m.group(1).replace('\\', '/');
            int lineNum = parsePositiveInt(m.group(2), 1);
            String msg = m.group(3).trim();

            String mappedFile = mapDiagnosticFile(
                    realWorkspace, rawFile, capsuleRel, capsuleFileName, checkRel, virtualCheckName, overrideName);
            String key = mappedFile + ":" + lineNum + ":" + msg;
            if (seen.add(key)) {
                items.add(new ViolationItem(
                        "COMPILE_ERROR",
                        msg,
                        mappedFile,
                        lineNum,
                        Map.of(),
                        "Fix Go compile error in " + mappedFile + ":" + lineNum
                ));
            }
        }

        if (items.isEmpty()) {
            items.add(new ViolationItem(
                    "COMPILE_ERROR",
                    "Go compilation failed (exit " + outcome.exitCode() + ")",
                    capsuleRel,
                    1,
                    Map.of("exitCode", outcome.exitCode()),
                    summarizeOutput(outcome.output())
            ));
        }
        return List.copyOf(items);
    }

    private static String mapDiagnosticFile(
            Path realWorkspace,
            String rawFile,
            String capsuleRel,
            String capsuleFileName,
            String checkRel,
            String virtualCheckName,
            String overrideName
    ) {
        if (virtualCheckName != null && !virtualCheckName.isEmpty() && rawFile.endsWith(virtualCheckName)) {
            return checkRel;
        }
        if (overrideName != null && !overrideName.isEmpty() && rawFile.endsWith(overrideName)) {
            return capsuleRel;
        }
        if (rawFile.endsWith("/" + capsuleFileName) || rawFile.equals(capsuleFileName)) {
            return capsuleRel;
        }
        Path p = Path.of(rawFile);
        Path resolved = p.isAbsolute() ? p.normalize() : realWorkspace.resolve(p).normalize();
        if (resolved.startsWith(realWorkspace)) {
            return realWorkspace.relativize(resolved).toString().replace('\\', '/');
        }
        return rawFile;
    }

    private static OverlayTestResult parseTestExecutionOutput(
            PassportSpec spec,
            Path realCheckFile,
            String checkRel,
            Path realCapsuleFile,
            String capsuleRel,
            ProcessOutcome outcome
    ) {
        String output = outcome.output() == null ? "" : outcome.output();
        if (outcome.timedOut()) {
            return new OverlayTestResult(
                    false,
                    outcome.exitCode(),
                    0,
                    0,
                    0,
                    List.of(new ViolationItem(
                            "CONTRACT_PBT",
                            "Go test execution timed out",
                            capsuleRel,
                            1,
                            Map.of(),
                            summarizeOutput(output)
                    )),
                    output
            );
        }

        Map<String, String> testFuncToRule = parseHarnessRuleMapping(realCheckFile);
        Set<String> pbtTestNames = new HashSet<>();
        Set<String> reportedFailedTests = new HashSet<>();
        Map<String, List<String>> logsByTest = new LinkedHashMap<>();
        List<ViolationItem> violations = new ArrayList<>();

        int examplesPassed = 0;
        int propertiesPassed = 0;
        int pbtTriesRun = 0;
        String currentTest = null;
        String capsuleFileName = realCapsuleFile.getFileName().toString();

        for (String rawLine : output.split("\\R")) {
            String trimmed = rawLine.trim();

            int doneIdx = rawLine.indexOf("VERICODE_PBT_DONE:");
            if (doneIdx >= 0) {
                String jsonPart = rawLine.substring(doneIdx + "VERICODE_PBT_DONE:".length()).trim();
                try {
                    JsonNode node = JSON.readTree(jsonPart);
                    int tries = node.path("tries").asInt(0);
                    String testName = node.path("testName").asText("");
                    propertiesPassed++;
                    pbtTriesRun += Math.max(0, tries);
                    if (!testName.isBlank()) {
                        pbtTestNames.add(baseTestName(testName));
                    }
                } catch (Exception ignored) {
                }
                continue;
            }

            int failIdx = rawLine.indexOf("VERICODE_FAIL_JSON:");
            if (failIdx >= 0) {
                String jsonPart = rawLine.substring(failIdx + "VERICODE_FAIL_JSON:".length()).trim();
                try {
                    JsonNode node = JSON.readTree(jsonPart);
                    String ruleId = node.path("ruleId").asText("CONTRACT_PBT");
                    String message = node.path("message").asText("Property check failed");
                    String testName = node.path("testName").asText("");
                    Map<String, Object> counterexample = extractCounterexampleMap(node.get("counterexample"));

                    if (!testName.isBlank()) {
                        reportedFailedTests.add(baseTestName(testName));
                        pbtTestNames.add(baseTestName(testName));
                    }

                    String ruleText = findRuleText(spec, ruleId, message);
                    List<String> testLogs = !testName.isBlank()
                            ? logsByTest.getOrDefault(baseTestName(testName), List.of())
                            : List.of();
                    int line = extractLineFromLogs(testLogs, capsuleRel, capsuleFileName);
                    String hint = "Check '" + (testName.isBlank() ? ruleId : testName)
                            + "' failed for rule " + ruleId + ": " + message
                            + (counterexample.isEmpty() ? "" : " | counterexample=" + counterexample);
                    violations.add(new ViolationItem(ruleId, ruleText, capsuleRel, line, counterexample, hint));
                } catch (Exception ignored) {
                }
                continue;
            }

            Matcher runM = RUN_HEADER_PATTERN.matcher(trimmed);
            if (runM.find()) {
                currentTest = baseTestName(runM.group(1));
                logsByTest.computeIfAbsent(currentTest, k -> new ArrayList<>());
                continue;
            }

            Matcher passM = PASS_LINE_PATTERN.matcher(trimmed);
            if (passM.find()) {
                String rawTest = passM.group(1);
                if (!rawTest.contains("/")) {
                    String base = baseTestName(rawTest);
                    if (!pbtTestNames.contains(base)) {
                        examplesPassed++;
                    }
                }
                currentTest = null;
                continue;
            }

            Matcher failM = FAIL_LINE_PATTERN.matcher(trimmed);
            if (failM.find()) {
                String rawTest = failM.group(1);
                if (!rawTest.contains("/")) {
                    String base = baseTestName(rawTest);
                    if (reportedFailedTests.add(base)) {
                        String ruleId = testFuncToRule.getOrDefault(base, base);
                        String ruleText = findRuleText(spec, ruleId, base + " failed");
                        List<String> testLogs = logsByTest.getOrDefault(base, List.of());
                        int line = extractLineFromLogs(testLogs, capsuleRel, capsuleFileName);
                        String detail = testLogs.isEmpty() ? base + " failed" : String.join(" | ", testLogs);
                        violations.add(new ViolationItem(
                                ruleId,
                                ruleText,
                                capsuleRel,
                                line,
                                Map.of("test", base),
                                "Check '" + base + "' failed for rule " + ruleId + ": " + detail
                        ));
                    }
                }
                currentTest = null;
                continue;
            }

            if (currentTest != null && !trimmed.isEmpty() && !"FAIL".equals(trimmed) && !"PASS".equals(trimmed)) {
                logsByTest.computeIfAbsent(currentTest, k -> new ArrayList<>()).add(trimmed);
            }
        }

        if (violations.isEmpty() && outcome.exitCode() != 0) {
            int line = extractLineFromLogs(List.of(output.split("\\R")), capsuleRel, capsuleFileName);
            violations.add(new ViolationItem(
                    "CONTRACT_PBT",
                    "Go test binary exited with code " + outcome.exitCode(),
                    capsuleRel,
                    line,
                    Map.of("exitCode", outcome.exitCode()),
                    summarizeOutput(output)
            ));
        }

        if (violations.isEmpty() && examplesPassed == 0 && propertiesPassed == 0) {
            violations.add(new ViolationItem(
                    "CONTRACT_PBT",
                    "No contract checks were executed",
                    checkRel,
                    1,
                    Map.of(),
                    "Ensure harness contains Test* functions using vcForAll or testing.T assertions."
            ));
        }

        boolean passed = violations.isEmpty() && outcome.exitCode() == 0;
        return new OverlayTestResult(
                passed,
                outcome.exitCode(),
                examplesPassed,
                propertiesPassed,
                pbtTriesRun,
                List.copyOf(violations),
                output
        );
    }

    private static Map<String, Object> extractCounterexampleMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        if (node.isObject()) {
            return JSON.convertValue(node, MAP_TYPE);
        }
        Object scalar = JSON.convertValue(node, Object.class);
        return scalar == null ? Map.of() : Map.of("value", scalar);
    }

    private static Map<String, String> parseHarnessRuleMapping(Path checkFile) {
        Map<String, String> mapping = new LinkedHashMap<>();
        if (!Files.isRegularFile(checkFile)) {
            return mapping;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(checkFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return mapping;
        }
        String pendingRule = null;
        String currentTestFunc = null;
        for (String line : lines) {
            Matcher dirM = RULE_DIRECTIVE_PATTERN.matcher(line);
            if (dirM.find()) {
                String r = dirM.group(1) != null ? dirM.group(1) : dirM.group(2);
                if (r != null && !r.isBlank()) {
                    pendingRule = r.trim();
                }
            }
            Matcher fnM = FUNC_TEST_PATTERN.matcher(line);
            if (fnM.find()) {
                currentTestFunc = fnM.group(1);
                if (pendingRule != null) {
                    mapping.putIfAbsent(currentTestFunc, pendingRule);
                    pendingRule = null;
                }
                continue;
            }
            if (currentTestFunc != null) {
                Matcher callM = VCFALL_CALL_PATTERN.matcher(line);
                if (callM.find()) {
                    mapping.putIfAbsent(currentTestFunc, callM.group(1).trim());
                }
                if (line.startsWith("}")) {
                    currentTestFunc = null;
                    pendingRule = null;
                }
            } else if (!line.isBlank() && !line.trim().startsWith("//")) {
                pendingRule = null;
            }
        }
        return mapping;
    }

    private static int extractLineFromLogs(List<String> lines, String capsuleRel, String capsuleFileName) {
        Pattern linePattern = Pattern.compile("([^\\s:]+\\.go):(\\d+)");
        for (String line : lines) {
            Matcher m = linePattern.matcher(line);
            while (m.find()) {
                String f = m.group(1).replace('\\', '/');
                if (f.equals(capsuleRel)
                        || f.equals(capsuleFileName)
                        || f.endsWith("/" + capsuleFileName)
                        || f.equals("override_capsule.go")
                        || f.endsWith("/override_capsule.go")) {
                    int n = parsePositiveInt(m.group(2), 1);
                    if (n > 0) {
                        return n;
                    }
                }
            }
        }
        return 1;
    }

    private static String findRuleText(PassportSpec spec, String ruleId, String fallback) {
        if (spec != null && spec.rules() != null) {
            for (RuleDef r : spec.rules()) {
                if (r.id().equals(ruleId)) {
                    return r.text();
                }
            }
        }
        return fallback;
    }

    private static String baseTestName(String rawName) {
        int slash = rawName.indexOf('/');
        return slash >= 0 ? rawName.substring(0, slash) : rawName;
    }

    private static void maskExistingPackageTests(Path realPkgDir, Path realCheckFile, Map<String, String> replaceMap)
            throws IOException {
        if (!Files.isDirectory(realPkgDir)) {
            return;
        }
        List<Path> existingTests;
        try (Stream<Path> entries = Files.list(realPkgDir)) {
            existingTests = entries
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith("_test.go"))
                    .sorted()
                    .toList();
        }
        for (Path testFile : existingTests) {
            Path realTest = toRealPathOrNormalized(testFile);
            if (!realTest.equals(realCheckFile)) {
                replaceMap.put(realTest.toString(), "");
            }
        }
    }

    private static String renderRuntimeTemplate(String packageName) throws IOException {
        try (InputStream in = GoOverlayTestRunner.class.getResourceAsStream(RUNTIME_TEMPLATE_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing embedded runtime template: " + RUNTIME_TEMPLATE_RESOURCE);
            }
            String template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return template.replace("{{PACKAGE_NAME}}", packageName);
        }
    }

    static String stripGoComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        boolean inLine = false;
        boolean inBlock = false;
        boolean inDouble = false;
        boolean inRaw = false;
        for (int i = 0; i < n; i++) {
            char c = src.charAt(i);
            char next = i + 1 < n ? src.charAt(i + 1) : '\0';
            if (inLine) {
                if (c == '\n') {
                    inLine = false;
                    out.append(c);
                }
                continue;
            }
            if (inBlock) {
                if (c == '*' && next == '/') {
                    inBlock = false;
                    i++;
                } else if (c == '\n') {
                    out.append(c);
                }
                continue;
            }
            if (inDouble) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(src.charAt(++i));
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (inRaw) {
                out.append(c);
                if (c == '`') {
                    inRaw = false;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLine = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlock = true;
                i++;
                continue;
            }
            if (c == '"') {
                inDouble = true;
            } else if (c == '`') {
                inRaw = true;
            }
            out.append(c);
        }
        return out.toString();
    }

    static String sanitizeId(String id) {
        if (id == null || id.isBlank()) {
            return "default";
        }
        return id.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static String summarizeOutput(String output) {
        if (output == null || output.isBlank()) {
            return "No subprocess output.";
        }
        String[] lines = output.split("\\R");
        int start = Math.max(0, lines.length - 15);
        return String.join("\n", List.of(lines).subList(start, lines.length));
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try {
            int val = Integer.parseInt(raw.trim());
            return val > 0 ? val : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String readFileQuietly(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}
