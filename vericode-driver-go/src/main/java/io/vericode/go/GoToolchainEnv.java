package io.vericode.go;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

public final class GoToolchainEnv {

    private static final List<Path> WELL_KNOWN_GO_BINS = List.of(
            Path.of("/usr/local/go/bin/go"),
            Path.of("/usr/bin/go")
    );

    private final Map<String, String> baseEnv;

    public GoToolchainEnv() {
        this(System.getenv());
    }

    public GoToolchainEnv(Map<String, String> baseEnv) {
        this.baseEnv = baseEnv == null ? Map.of() : new LinkedHashMap<>(baseEnv);
    }

    public Optional<Path> findGoBinary() {
        String override = baseEnv.get("VERICODE_GO_BIN");
        if (override != null && !override.isBlank()) {
            Path candidate = Path.of(override.trim()).toAbsolutePath().normalize();
            if (isExecutableFile(candidate)) {
                return Optional.of(candidate);
            }
        }

        String goroot = baseEnv.get("GOROOT");
        if (goroot != null && !goroot.isBlank()) {
            Path candidate = Path.of(goroot.trim(), "bin", "go").toAbsolutePath().normalize();
            if (isExecutableFile(candidate)) {
                return Optional.of(candidate);
            }
        }

        String pathVar = baseEnv.get("PATH");
        if (pathVar != null && !pathVar.isBlank()) {
            for (String entry : pathVar.split(File.pathSeparator)) {
                if (entry.isBlank()) {
                    continue;
                }
                Path candidate = Path.of(entry.trim(), "go").toAbsolutePath().normalize();
                if (isExecutableFile(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }

        for (Path known : WELL_KNOWN_GO_BINS) {
            if (isExecutableFile(known)) {
                return Optional.of(known);
            }
        }
        return Optional.empty();
    }

    public Map<String, String> buildGoEnv(Path workspaceRoot) {
        Map<String, String> env = new LinkedHashMap<>(baseEnv);
        Optional<Path> goBin = findGoBinary();
        Map<String, String> queried = queryGoEnv(goBin.orElse(null), env);

        String modCache = firstNonBlank(env.get("GOMODCACHE"), queried.get("GOMODCACHE"));
        if (modCache == null) {
            String baseGopath = firstNonBlank(env.get("GOPATH"), queried.get("GOPATH"));
            if (baseGopath != null) {
                modCache = Path.of(baseGopath, "pkg", "mod").toString();
            } else {
                String home = resolveHome(env);
                if (home != null) {
                    modCache = Path.of(home, "go", "pkg", "mod").toString();
                }
            }
        }
        if (modCache != null && isReadableDirectory(Path.of(modCache))) {
            env.put("GOMODCACHE", Path.of(modCache).toAbsolutePath().normalize().toString());
        }

        String goCache = firstNonBlank(env.get("GOCACHE"), queried.get("GOCACHE"));
        if (goCache == null || !isWritableDirectory(Path.of(goCache))) {
            Path fallback = pickWritableDir(
                    workspaceRoot != null ? workspaceRoot.toAbsolutePath().normalize().resolve(".vericode/cache/go-build") : null,
                    Path.of("/tmp/vericode-gocache")
            );
            if (fallback != null) {
                env.put("GOCACHE", fallback.toString());
            }
        }

        String goPath = firstNonBlank(env.get("GOPATH"), queried.get("GOPATH"));
        if (goPath == null || !isWritableDirectory(Path.of(goPath))) {
            Path fallback = pickWritableDir(
                    workspaceRoot != null ? workspaceRoot.toAbsolutePath().normalize().resolve(".vericode/cache/gopath") : null,
                    Path.of("/tmp/vericode-gopath")
            );
            if (fallback != null) {
                env.put("GOPATH", fallback.toString());
            }
        }

        return Collections.unmodifiableMap(env);
    }

    public String readGoVersion(Path goBin, Path workspaceRoot) {
        ProcessBuilder pb = new ProcessBuilder(goBin.toString(), "version");
        pb.environment().clear();
        pb.environment().putAll(buildGoEnv(workspaceRoot));
        pb.redirectErrorStream(true);
        try {
            Process proc = pb.start();
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            Thread drainer = Thread.ofVirtual().start(() -> drainQuietly(proc.getInputStream(), outBuf));
            if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                drainer.join(2000);
                throw new IllegalStateException("Timed out running 'go version'");
            }
            drainer.join();
            String output = outBuf.toString(StandardCharsets.UTF_8).trim();
            if (proc.exitValue() != 0) {
                throw new IllegalStateException("'go version' exited with " + proc.exitValue() + ": " + output);
            }
            return output;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to execute 'go version'", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while running 'go version'", e);
        }
    }

    static boolean isWritableDirectory(Path dir) {
        if (dir == null) {
            return false;
        }
        try {
            Path abs = dir.toAbsolutePath().normalize();
            if (Files.exists(abs) && !Files.isDirectory(abs)) {
                return false;
            }
            Files.createDirectories(abs);
            Path probe = Files.createTempFile(abs, ".vericode-write-probe-", ".tmp");
            Files.deleteIfExists(probe);
            return true;
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    private static Path pickWritableDir(Path primary, Path secondary) {
        if (primary != null && isWritableDirectory(primary)) {
            return primary.toAbsolutePath().normalize();
        }
        if (secondary != null && isWritableDirectory(secondary)) {
            return secondary.toAbsolutePath().normalize();
        }
        return null;
    }

    private static boolean isReadableDirectory(Path dir) {
        return Files.isDirectory(dir) && Files.isReadable(dir);
    }

    private static boolean isExecutableFile(Path path) {
        return Files.isRegularFile(path) && Files.isExecutable(path);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return null;
    }

    private static String resolveHome(Map<String, String> env) {
        String envHome = env.get("HOME");
        if (envHome != null && !envHome.isBlank()) {
            return envHome.trim();
        }
        String sysHome = System.getProperty("user.home");
        return sysHome != null && !sysHome.isBlank() ? sysHome.trim() : null;
    }

    private Map<String, String> queryGoEnv(Path goBin, Map<String, String> env) {
        if (goBin == null) {
            return Map.of();
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(goBin.toString());
        cmd.add("env");
        cmd.add("GOMODCACHE");
        cmd.add("GOCACHE");
        cmd.add("GOPATH");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        try {
            Process proc = pb.start();
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            Thread drainer = Thread.ofVirtual().start(() -> drainQuietly(proc.getInputStream(), outBuf));
            if (!proc.waitFor(10, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                drainer.join(2000);
                return Map.of();
            }
            drainer.join();
            if (proc.exitValue() != 0) {
                return Map.of();
            }
            String output = outBuf.toString(StandardCharsets.UTF_8);
            String[] lines = output.split("\\R");
            Map<String, String> result = new LinkedHashMap<>();
            if (lines.length >= 1 && !lines[0].isBlank()) {
                result.put("GOMODCACHE", lines[0].trim());
            }
            if (lines.length >= 2 && !lines[1].isBlank()) {
                result.put("GOCACHE", lines[1].trim());
            }
            if (lines.length >= 3 && !lines[2].isBlank()) {
                result.put("GOPATH", lines[2].trim());
            }
            return result;
        } catch (IOException e) {
            return Map.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        }
    }

    private static void drainQuietly(InputStream in, ByteArrayOutputStream out) {
        try {
            in.transferTo(out);
        } catch (IOException ignored) {
        }
    }
}
