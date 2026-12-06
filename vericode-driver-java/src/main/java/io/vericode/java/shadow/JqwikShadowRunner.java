package io.vericode.java.shadow;

import io.vericode.java.classpath.BuildClasspathResolver;
import io.vericode.spi.ChecksRule;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import net.jqwik.api.Property;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JqwikShadowRunner {

    private static final int DEFAULT_TRIES = 250;
    private static final Pattern TRIES_PATTERN = Pattern.compile("\\btries\\s*=\\s*(\\d+)");

    private final BuildClasspathResolver classpathResolver;

    public JqwikShadowRunner() {
        this(new BuildClasspathResolver());
    }

    public JqwikShadowRunner(BuildClasspathResolver classpathResolver) {
        this.classpathResolver = classpathResolver;
    }

    public record JqwikResult(
            boolean passed,
            int examplesPassed,
            int propertiesPassed,
            int pbtTriesRun,
            List<ViolationItem> violations,
            String checkFqn
    ) {
    }

    public JqwikResult run(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            Path checkSourceFile,
            Path shadowClassesDir,
            List<Path> fullClasspath,
            VerificationConfig verifyConfig
    ) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String checkFqn = StubFailureValidator.extractPrimaryTypeFqn(checkSourceFile);
        String checkRel = ShadowJavaCompiler.toRelativePath(root, checkSourceFile);
        if (checkFqn == null || checkFqn.isBlank()) {
            return new JqwikResult(false, 0, 0, 0, List.of(new ViolationItem(
                    "CONTRACT_PBT",
                    "Unable to determine check class FQN",
                    checkRel,
                    1,
                    Map.of(),
                    "Ensure the harness file declares a top-level class."
            )), null);
        }

        int tries = verifyConfig != null && verifyConfig.pbtTries() > 0 ? verifyConfig.pbtTries() : DEFAULT_TRIES;
        String targetRel = classpathResolver.targetClassToRelativeSourcePath(root, config, spec.targetClass());

        List<URL> urls = new ArrayList<>();
        urls.add(toUrl(shadowClassesDir));
        for (Path entry : fullClasspath) {
            urls.add(toUrl(entry));
        }

        ClassLoader parentLoader = JqwikShadowRunner.class.getClassLoader();
        Path dbPath = root.resolve(".vericode").resolve("cache").resolve("jqwik-database").toAbsolutePath().normalize();

        synchronized (ShadowJavaCompiler.EXECUTION_LOCK) {
            ClassLoader previousTccl = Thread.currentThread().getContextClassLoader();
            PrintStream previousOut = System.out;
            try (URLClassLoader shadowLoader = new URLClassLoader(urls.toArray(URL[]::new), parentLoader)) {
                Thread.currentThread().setContextClassLoader(shadowLoader);
                System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

                Class<?> checkClass = Class.forName(checkFqn, true, shadowLoader);
                ContractCaptureListener listener = new ContractCaptureListener(spec, checkClass, targetRel, tries);

                LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(checkClass))
                        .configurationParameter("jqwik.reporting.usejunitplatform", "true")
                        .configurationParameter("jqwik.tries.default", String.valueOf(tries))
                        .configurationParameter("jqwik.database", dbPath.toString())
                        .build();
                Launcher launcher = LauncherFactory.create();
                launcher.execute(request, listener);

                if (listener.examplesPassed == 0 && listener.propertiesPassed == 0 && listener.violations.isEmpty()) {
                    return new JqwikResult(false, 0, 0, 0, List.of(new ViolationItem(
                            "CONTRACT_PBT",
                            "No contract checks were executed",
                            checkRel,
                            1,
                            Map.of(),
                            "Ensure " + checkFqn + " contains @Property or @Test methods."
                    )), checkFqn);
                }

                boolean passed = listener.violations.isEmpty();
                return new JqwikResult(
                        passed,
                        listener.examplesPassed,
                        listener.propertiesPassed,
                        listener.pbtTriesRun,
                        List.copyOf(listener.violations),
                        checkFqn
                );
            } catch (ClassNotFoundException | LinkageError e) {
                return new JqwikResult(false, 0, 0, 0, List.of(new ViolationItem(
                        "CONTRACT_PBT",
                        "Failed to load check class: " + checkFqn,
                        checkRel,
                        1,
                        Map.of("errorType", e.getClass().getSimpleName()),
                        e.getMessage() != null ? e.getMessage() : e.toString()
                )), checkFqn);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to close shadow classloader", e);
            } finally {
                System.setOut(previousOut);
                Thread.currentThread().setContextClassLoader(previousTccl);
            }
        }
    }

    static Map<String, Object> parseCounterexample(List<Map<String, String>> reportEntries, Throwable throwable) {
        Map<String, Object> sample = new LinkedHashMap<>();
        for (Map<String, String> entry : reportEntries) {
            for (String value : entry.values()) {
                extractShrunkParameters(value, sample);
            }
        }
        if (sample.isEmpty() && throwable != null && throwable.getMessage() != null && !throwable.getMessage().isBlank()) {
            sample.put("failure", throwable.getMessage());
        }
        return sample;
    }

    private static void extractShrunkParameters(String text, Map<String, Object> out) {
        if (text == null || text.isBlank()) {
            return;
        }
        String[] lines = text.split("\\R");
        boolean inShrunk = false;
        boolean inOriginal = false;
        Map<String, Object> shrunk = new LinkedHashMap<>();
        Map<String, Object> original = new LinkedHashMap<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Shrunk Sample")) {
                inShrunk = true;
                inOriginal = false;
                continue;
            }
            if (trimmed.startsWith("Original Sample")) {
                inShrunk = false;
                inOriginal = true;
                continue;
            }
            if (trimmed.startsWith("After Execution") || trimmed.startsWith("org.") || trimmed.startsWith("java.")) {
                inShrunk = false;
                inOriginal = false;
                continue;
            }
            if (!inShrunk && !inOriginal) {
                continue;
            }
            if (trimmed.isEmpty()) {
                inShrunk = false;
                inOriginal = false;
                continue;
            }
            if (trimmed.chars().allMatch(c -> c == '-') || trimmed.startsWith("#")) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon > 0) {
                String key = trimmed.substring(0, colon).trim();
                String val = trimmed.substring(colon + 1).trim();
                if (inShrunk) {
                    shrunk.put(key, val);
                } else {
                    original.put(key, val);
                }
            }
        }
        out.putAll(shrunk.isEmpty() ? original : shrunk);
    }

    private static final class ContractCaptureListener implements TestExecutionListener {
        private final PassportSpec spec;
        private final Class<?> checkClass;
        private final String targetRelPath;
        private final int defaultTries;
        private final Map<String, List<Map<String, String>>> entriesById = new ConcurrentHashMap<>();
        private final List<ViolationItem> violations = new ArrayList<>();
        private int examplesPassed;
        private int propertiesPassed;
        private int pbtTriesRun;

        ContractCaptureListener(PassportSpec spec, Class<?> checkClass, String targetRelPath, int defaultTries) {
            this.spec = spec;
            this.checkClass = checkClass;
            this.targetRelPath = targetRelPath;
            this.defaultTries = defaultTries;
        }

        @Override
        public void reportingEntryPublished(TestIdentifier testIdentifier, ReportEntry entry) {
            entriesById.computeIfAbsent(testIdentifier.getUniqueId(), k -> new ArrayList<>())
                    .add(entry.getKeyValuePairs());
        }

        @Override
        public void executionFinished(TestIdentifier testIdentifier, TestExecutionResult result) {
            if (!testIdentifier.isTest()) {
                return;
            }
            Method method = resolveMethod(testIdentifier).orElse(null);
            boolean isProperty = method != null && method.isAnnotationPresent(Property.class);
            List<Map<String, String>> entries = entriesById.getOrDefault(testIdentifier.getUniqueId(), List.of());

            if (result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                if (isProperty) {
                    propertiesPassed++;
                    pbtTriesRun += resolveTries(method, entries);
                } else {
                    examplesPassed++;
                }
                return;
            }

            if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                if (isProperty) {
                    pbtTriesRun += resolveTries(method, entries);
                }
                Throwable throwable = result.getThrowable().orElse(null);
                violations.add(buildViolation(testIdentifier, method, entries, throwable));
            }
        }

        private int resolveTries(Method method, List<Map<String, String>> entries) {
            for (Map<String, String> entry : entries) {
                for (String val : entry.values()) {
                    Matcher m = TRIES_PATTERN.matcher(val);
                    if (m.find()) {
                        return Integer.parseInt(m.group(1));
                    }
                }
            }
            Property prop = method.getAnnotation(Property.class);
            if (prop != null && prop.tries() > 0) {
                return prop.tries();
            }
            return defaultTries;
        }

        private ViolationItem buildViolation(
                TestIdentifier testIdentifier,
                Method method,
                List<Map<String, String>> entries,
                Throwable throwable
        ) {
            String ruleId = "CONTRACT_PBT";
            if (method != null) {
                ChecksRule checksRule = method.getAnnotation(ChecksRule.class);
                if (checksRule != null && !checksRule.value().isBlank()) {
                    ruleId = checksRule.value().trim();
                } else {
                    ruleId = method.getName();
                }
            }

            String ruleText = findRuleText(ruleId).orElseGet(() ->
                    throwable != null && throwable.getMessage() != null
                            ? throwable.getMessage()
                            : testIdentifier.getDisplayName());

            Map<String, Object> counterexample = parseCounterexample(entries, throwable);
            int line = extractTargetLine(throwable, spec.targetClass());
            String errorDetail = throwable != null && throwable.getMessage() != null
                    ? throwable.getMessage()
                    : (throwable != null ? throwable.getClass().getSimpleName() : "Assertion failed");
            String methodName = method != null ? method.getName() : testIdentifier.getDisplayName();
            String hint = "Check '" + methodName + "' failed for rule " + ruleId + ": " + errorDetail
                    + (counterexample.isEmpty() ? "" : " | counterexample=" + counterexample);

            return new ViolationItem(ruleId, ruleText, targetRelPath, line, counterexample, hint);
        }

        private Optional<String> findRuleText(String ruleId) {
            for (RuleDef rule : spec.rules()) {
                if (rule.id().equals(ruleId)) {
                    return Optional.ofNullable(rule.text());
                }
            }
            return Optional.empty();
        }

        private Optional<Method> resolveMethod(TestIdentifier id) {
            if (id.getSource().isEmpty() || !(id.getSource().get() instanceof MethodSource ms)) {
                return Optional.empty();
            }
            String methodName = ms.getMethodName();
            return Arrays.stream(checkClass.getDeclaredMethods())
                    .filter(m -> m.getName().equals(methodName))
                    .findFirst();
        }

        private static int extractTargetLine(Throwable throwable, String targetClassFqn) {
            Throwable cur = throwable;
            while (cur != null) {
                for (StackTraceElement ste : cur.getStackTrace()) {
                    String cls = ste.getClassName();
                    if ((cls.equals(targetClassFqn) || cls.startsWith(targetClassFqn + "$"))
                            && ste.getLineNumber() > 0) {
                        return ste.getLineNumber();
                    }
                }
                cur = cur.getCause();
            }
            return 1;
        }
    }

    private static URL toUrl(Path path) {
        try {
            return path.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException("Invalid URL for path: " + path, e);
        }
    }
}
