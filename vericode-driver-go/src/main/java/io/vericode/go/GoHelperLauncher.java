package io.vericode.go;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vericode.go.GoHelperModels.CheckHarnessRequest;
import io.vericode.go.GoHelperModels.CheckPurityRequest;
import io.vericode.go.GoHelperModels.CheckWiringRequest;
import io.vericode.go.GoHelperModels.GenMutantsRequest;
import io.vericode.go.GoHelperModels.GenStubRequest;
import io.vericode.go.GoHelperModels.IndexRequest;
import io.vericode.go.GoHelperModels.MutantPlan;
import io.vericode.go.GoHelperModels.PathsResponse;
import io.vericode.go.GoHelperModels.ResolveProtectedRequest;
import io.vericode.go.GoHelperModels.StubVariants;
import io.vericode.go.GoHelperModels.ViolationsResponse;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class GoHelperLauncher {

    static final List<String> HELPER_SOURCE_FILES = List.of(
            "main.go",
            "indexer.go",
            "purity.go",
            "harness_wiring.go",
            "stubs.go",
            "mutants.go"
    );

    private static final String HELPER_GO_MOD = "module vericode.io/gohelper\n\ngo 1.22\n";
    private static final long PROCESS_TIMEOUT_SECONDS = 60;

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final GoToolchainEnv toolchainEnv;
    private final Map<String, String> envView;
    private final ConcurrentHashMap<Path, String> goVersionCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Path> compiledHelperCache = new ConcurrentHashMap<>();
    private final Object compileLock = new Object();

    public GoHelperLauncher() {
        this(new GoToolchainEnv(), System.getenv());
    }

    public GoHelperLauncher(GoToolchainEnv toolchainEnv) {
        this(toolchainEnv, System.getenv());
    }

    GoHelperLauncher(GoToolchainEnv toolchainEnv, Map<String, String> envView) {
        this.toolchainEnv = Objects.requireNonNull(toolchainEnv, "toolchainEnv must not be null");
        this.envView = envView == null ? Map.of() : envView;
    }

    public Path ensureCompiledHelper(Path workspaceRoot) {
        Path goBin = toolchainEnv.findGoBinary()
                .orElseThrow(() -> new IllegalStateException(
                        "Go toolchain not found. Install Go 1.20+ or set VERICODE_GO_BIN / GOROOT / PATH."));
        Path cacheBinDir = resolveWritableBinCacheDir(workspaceRoot);
        String cacheKey = goBin + "|" + cacheBinDir;
        Path cached = compiledHelperCache.get(cacheKey);
        if (cached != null && Files.isRegularFile(cached) && Files.isExecutable(cached)) {
            return cached;
        }

        synchronized (compileLock) {
            cached = compiledHelperCache.get(cacheKey);
            if (cached != null && Files.isRegularFile(cached) && Files.isExecutable(cached)) {
                return cached;
            }
            String goVersion = goVersionCache.computeIfAbsent(goBin, bin -> toolchainEnv.readGoVersion(bin, workspaceRoot));
            Map<String, byte[]> sources = loadEmbeddedHelperSources();
            String hash12 = computeSourceAndVersionHash(sources, goVersion);
            Path targetBinary = cacheBinDir.resolve("vericode-go-helper-" + hash12);
            if (!Files.isRegularFile(targetBinary) || !Files.isExecutable(targetBinary)) {
                compileHelperBinary(goBin, workspaceRoot, sources, cacheBinDir, targetBinary);
            }
            compiledHelperCache.put(cacheKey, targetBinary);
            return targetBinary;
        }
    }

    public GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        List<String> resolvedChanged = new ArrayList<>();
        if (changedFiles != null) {
            for (Path file : changedFiles) {
                resolvedChanged.add(resolvePath(root, file).toString());
            }
        }
        List<String> deleted = deletedRelativePaths == null ? List.of() : deletedRelativePaths;
        return invoke(root, "index", new IndexRequest(root.toString(), resolvedChanged, deleted), GraphDelta.class);
    }

    public List<ViolationItem> checkCapsulePurity(
            Path workspaceRoot,
            Path capsuleFile,
            PassportSpec spec,
            VericodeConfig config
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path resolvedCapsule = resolvePath(root, capsuleFile);
        VericodeConfig effectiveConfig = config != null ? config : VericodeConfig.defaults();
        ViolationsResponse resp = invoke(
                root,
                "check-purity",
                new CheckPurityRequest(root.toString(), resolvedCapsule.toString(), spec, effectiveConfig),
                ViolationsResponse.class
        );
        return resp.violations();
    }

    public List<ViolationItem> checkHarnessCoverage(Path checkFile, PassportSpec spec) {
        Objects.requireNonNull(checkFile, "checkFile must not be null");
        Path resolvedCheck = checkFile.toAbsolutePath().normalize();
        ViolationsResponse resp = invoke(
                null,
                "check-harness",
                new CheckHarnessRequest(resolvedCheck.toString(), spec),
                ViolationsResponse.class
        );
        return resp.violations();
    }

    public List<ViolationItem> checkWiringThinness(Path workspaceRoot, List<Path> goFiles, PassportSpec spec) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        List<String> resolvedFiles = new ArrayList<>();
        if (goFiles != null) {
            for (Path file : goFiles) {
                resolvedFiles.add(resolvePath(root, file).toString());
            }
        }
        ViolationsResponse resp = invoke(
                root,
                "check-wiring",
                new CheckWiringRequest(root.toString(), resolvedFiles, spec),
                ViolationsResponse.class
        );
        return resp.violations();
    }

    public List<String> resolveProtectedPaths(Path workspaceRoot, Path capsuleFile, PassportSpec spec) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path resolvedCapsule = resolvePath(root, capsuleFile);
        PathsResponse resp = invoke(
                root,
                "resolve-protected",
                new ResolveProtectedRequest(root.toString(), resolvedCapsule.toString(), spec),
                PathsResponse.class
        );
        return resp.paths();
    }

    public StubVariants generateStubs(Path capsuleFile, String entryMethod) {
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Objects.requireNonNull(entryMethod, "entryMethod must not be null");
        Path resolvedCapsule = capsuleFile.toAbsolutePath().normalize();
        return invoke(
                null,
                "gen-stub",
                new GenStubRequest(resolvedCapsule.toString(), entryMethod),
                StubVariants.class
        );
    }

    public MutantPlan generateSwitchMutants(Path workspaceRoot, Path capsuleFile, String entryMethod) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Objects.requireNonNull(entryMethod, "entryMethod must not be null");
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path resolvedCapsule = resolvePath(root, capsuleFile);
        return invoke(
                root,
                "gen-mutants",
                new GenMutantsRequest(root.toString(), resolvedCapsule.toString(), entryMethod),
                MutantPlan.class
        );
    }

    private <T> T invoke(Path workspaceRoot, String subcommand, Object request, Class<T> responseType) {
        Path helperBin = ensureCompiledHelper(workspaceRoot);
        ProcessBuilder pb = new ProcessBuilder(helperBin.toString(), subcommand);
        pb.redirectErrorStream(false);
        try {
            byte[] inputJson = JSON.writeValueAsBytes(request);
            Process proc = pb.start();
            try (OutputStream stdin = proc.getOutputStream()) {
                stdin.write(inputJson);
            }

            ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread outDrainer = Thread.ofVirtual().start(() -> drainStream(proc.getInputStream(), stdoutBuf));
            Thread errDrainer = Thread.ofVirtual().start(() -> drainStream(proc.getErrorStream(), stderrBuf));

            if (!proc.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                outDrainer.join(2000);
                errDrainer.join(2000);
                throw new IllegalStateException("vericode-go-helper " + subcommand + " timed out");
            }
            outDrainer.join();
            errDrainer.join();

            if (proc.exitValue() != 0) {
                String errMsg = stderrBuf.toString(StandardCharsets.UTF_8).trim();
                throw new IllegalStateException("vericode-go-helper " + subcommand + " failed (exit "
                        + proc.exitValue() + "): " + errMsg);
            }
            return JSON.readValue(stdoutBuf.toByteArray(), responseType);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed running vericode-go-helper " + subcommand, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted running vericode-go-helper " + subcommand, e);
        }
    }

    private static void drainStream(InputStream in, ByteArrayOutputStream out) {
        try {
            in.transferTo(out);
        } catch (IOException ignored) {
        }
    }

    private Map<String, byte[]> loadEmbeddedHelperSources() {
        Map<String, byte[]> sources = new LinkedHashMap<>();
        for (String name : HELPER_SOURCE_FILES) {
            String resourcePath = "/go-helper/" + name;
            try (InputStream in = GoHelperLauncher.class.getResourceAsStream(resourcePath)) {
                if (in == null) {
                    throw new IllegalStateException("Missing embedded Go helper resource: " + resourcePath);
                }
                sources.put(name, in.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException("Failed reading embedded resource: " + resourcePath, e);
            }
        }
        return sources;
    }

    private static String computeSourceAndVersionHash(Map<String, byte[]> sources, String goVersion) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(goVersion.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            for (Map.Entry<String, byte[]> entry : sources.entrySet()) {
                md.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(entry.getValue());
                md.update((byte) 0);
            }
            return HexFormat.of().formatHex(md.digest()).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private Path resolveWritableBinCacheDir(Path workspaceRoot) {
        List<Path> candidates = new ArrayList<>();
        String vaultDir = envView.get("VERICODE_VAULT_DIR");
        if (vaultDir != null && !vaultDir.isBlank()) {
            candidates.add(Path.of(vaultDir.trim()).resolve("bin"));
        }
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            candidates.add(Path.of(userHome.trim(), ".local", "share", "vericode", "bin"));
        }
        if (workspaceRoot != null) {
            candidates.add(workspaceRoot.toAbsolutePath().normalize().resolve(".vericode/cache/bin"));
        }
        candidates.add(Path.of("/tmp/vericode-go-bin"));

        for (Path candidate : candidates) {
            if (GoToolchainEnv.isWritableDirectory(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException("No writable cache directory found for vericode-go-helper binary");
    }

    private void compileHelperBinary(
            Path goBin,
            Path workspaceRoot,
            Map<String, byte[]> sources,
            Path cacheBinDir,
            Path targetBinary
    ) {
        Path tempBuildDir = null;
        Path tempOut = null;
        try {
            tempBuildDir = Files.createTempDirectory("vericode-go-helper-build-");
            tempOut = Files.createTempFile(cacheBinDir, targetBinary.getFileName() + ".tmp.", "");
            Files.writeString(tempBuildDir.resolve("go.mod"), HELPER_GO_MOD, StandardCharsets.UTF_8);
            for (Map.Entry<String, byte[]> entry : sources.entrySet()) {
                Files.write(tempBuildDir.resolve(entry.getKey()), entry.getValue());
            }

            ProcessBuilder pb = new ProcessBuilder(goBin.toString(), "build", "-o", tempOut.toString(), ".");
            pb.directory(tempBuildDir.toFile());
            Map<String, String> env = new LinkedHashMap<>(toolchainEnv.buildGoEnv(workspaceRoot));
            env.put("GOWORK", "off");
            env.remove("GOFLAGS");
            pb.environment().clear();
            pb.environment().putAll(env);
            pb.redirectErrorStream(true);

            Process proc = pb.start();
            ByteArrayOutputStream buildOutput = new ByteArrayOutputStream();
            Thread drainer = Thread.ofVirtual().start(() -> drainStream(proc.getInputStream(), buildOutput));
            if (!proc.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                drainer.join(2000);
                throw new IllegalStateException("Timed out building vericode-go-helper");
            }
            drainer.join();
            if (proc.exitValue() != 0) {
                throw new IllegalStateException("Failed building vericode-go-helper (exit "
                        + proc.exitValue() + "): " + buildOutput.toString(StandardCharsets.UTF_8));
            }

            moveAtomic(tempOut, targetBinary);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed compiling vericode-go-helper", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted compiling vericode-go-helper", e);
        } finally {
            if (tempOut != null) {
                try {
                    Files.deleteIfExists(tempOut);
                } catch (IOException ignored) {
                }
            }
            deleteRecursivelyQuietly(tempBuildDir);
        }
    }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static Path resolvePath(Path root, Path path) {
        return (path.isAbsolute() ? path : root.resolve(path)).toAbsolutePath().normalize();
    }
}
