package io.vericode.core.workspace;

import com.fasterxml.jackson.databind.ObjectWriter;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.PassportYamlIO;
import io.vericode.spi.model.ProjectState.LocksRegistry;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.ProjectState.TaskState;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Manages the `.vericode/` directory layout, JSON state files, and Solo/Team VCS ignore files.
 */
public final class ProjectWorkspaceManager {

    private static final String VERICODE_DIR = ".vericode";
    private static final String CONFIG_FILE = "config.json";
    private static final String STATE_FILE = "state.json";
    private static final String LOCKS_FILE = "locks.json";
    private static final String SPECS_DIR = "specs";
    private static final String HARNESSES_DIR = "harnesses";
    private static final String CACHE_DIR = "cache";
    private static final String TEAM_GITIGNORE_CONTENT = """
            /index.db
            /index.db-*
            /cache/
            /state.json
            """;

    private static final ObjectWriter PRETTY_JSON =
            PassportYamlIO.jsonMapper().writerWithDefaultPrettyPrinter();

    public VericodeConfig initWorkspace(Path workspaceRoot, ProjectMode mode) {
        return initWorkspace(workspaceRoot, mode, null);
    }

    public VericodeConfig initWorkspace(Path workspaceRoot, ProjectMode mode, LanguageDriver driver) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        try {
            Path vericodeDir = workspaceRoot.resolve(VERICODE_DIR);
            Files.createDirectories(vericodeDir);
            Files.createDirectories(vericodeDir.resolve(SPECS_DIR));
            Files.createDirectories(vericodeDir.resolve(HARNESSES_DIR));
            Files.createDirectories(vericodeDir.resolve(CACHE_DIR));

            Path configPath = vericodeDir.resolve(CONFIG_FILE);
            VericodeConfig config;
            if (Files.exists(configPath)) {
                VericodeConfig existing = readJson(configPath, VericodeConfig.class);
                ProjectMode effectiveMode = mode != null ? mode
                        : (existing.mode() != null ? existing.mode() : ProjectMode.SOLO);
                VericodeConfig defaults = driver != null ? driver.defaultConfig(effectiveMode) : VericodeConfig.defaults();
                config = new VericodeConfig(
                        effectiveMode,
                        existing.sourceRoots().isEmpty() ? defaults.sourceRoots() : existing.sourceRoots(),
                        existing.testSourceRoot() != null ? existing.testSourceRoot() : defaults.testSourceRoot(),
                        existing.maxVerifyAttempts() > 0 ? existing.maxVerifyAttempts() : defaults.maxVerifyAttempts(),
                        existing.idleEditMaxLines(),
                        existing.blockIdleBranching(),
                        existing.allowBoundaryNullable(),
                        existing.mutationThreshold() > 0 ? existing.mutationThreshold() : defaults.mutationThreshold(),
                        existing.exportJUnitTests()
                );
                if (!config.equals(existing)) {
                    writeJson(configPath, config);
                }
            } else {
                ProjectMode effectiveMode = mode != null ? mode : ProjectMode.SOLO;
                VericodeConfig defaults = driver != null ? driver.defaultConfig(effectiveMode) : VericodeConfig.defaults();
                config = new VericodeConfig(
                        effectiveMode,
                        defaults.sourceRoots(),
                        defaults.testSourceRoot(),
                        defaults.maxVerifyAttempts(),
                        defaults.idleEditMaxLines(),
                        defaults.blockIdleBranching(),
                        defaults.allowBoundaryNullable(),
                        defaults.mutationThreshold(),
                        defaults.exportJUnitTests()
                );
                writeJson(configPath, config);
            }

            Path statePath = vericodeDir.resolve(STATE_FILE);
            if (!Files.exists(statePath)) {
                writeJson(statePath, TaskState.idle());
            }

            Path locksPath = vericodeDir.resolve(LOCKS_FILE);
            if (!Files.exists(locksPath)) {
                writeJson(locksPath, LocksRegistry.empty());
            }

            if (config.mode() == ProjectMode.SOLO) {
                ensureGitInfoExclude(workspaceRoot);
            } else {
                Files.writeString(vericodeDir.resolve(".gitignore"), TEAM_GITIGNORE_CONTENT, StandardCharsets.UTF_8);
            }

            return config;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to initialize vericode workspace at " + workspaceRoot, e);
        }
    }

    public VericodeConfig initIfMissing(Path workspaceRoot) {
        return initIfMissing(workspaceRoot, null);
    }

    public VericodeConfig initIfMissing(Path workspaceRoot, LanguageDriver driver) {
        Path configPath = workspaceRoot.resolve(VERICODE_DIR).resolve(CONFIG_FILE);
        if (Files.exists(configPath)) {
            return readConfig(workspaceRoot);
        }
        return initWorkspace(workspaceRoot, ProjectMode.SOLO, driver);
    }

    public boolean isInitialized(Path workspaceRoot) {
        return Files.isDirectory(workspaceRoot.resolve(VERICODE_DIR));
    }

    public VericodeConfig readConfig(Path workspaceRoot) {
        Path path = workspaceRoot.resolve(VERICODE_DIR).resolve(CONFIG_FILE);
        if (!Files.exists(path)) {
            return VericodeConfig.defaults();
        }
        return readJson(path, VericodeConfig.class);
    }

    public TaskState readState(Path workspaceRoot) {
        Path path = workspaceRoot.resolve(VERICODE_DIR).resolve(STATE_FILE);
        if (!Files.exists(path)) {
            return TaskState.idle();
        }
        return readJson(path, TaskState.class);
    }

    public void writeState(Path workspaceRoot, TaskState state) {
        writeJson(workspaceRoot.resolve(VERICODE_DIR).resolve(STATE_FILE), state);
    }

    public LocksRegistry readLocks(Path workspaceRoot) {
        Path path = workspaceRoot.resolve(VERICODE_DIR).resolve(LOCKS_FILE);
        if (!Files.exists(path)) {
            return LocksRegistry.empty();
        }
        return readJson(path, LocksRegistry.class);
    }

    public void writeLocks(Path workspaceRoot, LocksRegistry locks) {
        writeJson(workspaceRoot.resolve(VERICODE_DIR).resolve(LOCKS_FILE), locks);
    }

    public void writeLastVerifyReport(Path workspaceRoot, String capsuleId, VerificationReport report) {
        writeJson(lastVerifyCachePath(workspaceRoot, capsuleId), report);
    }

    public Optional<VerificationReport> readLastVerifyReport(Path workspaceRoot, String capsuleId) {
        Path cacheFile = lastVerifyCachePath(workspaceRoot, capsuleId);
        if (!Files.exists(cacheFile)) {
            return Optional.empty();
        }
        return Optional.of(readJson(cacheFile, VerificationReport.class));
    }

    public Path indexDbPath(Path workspaceRoot) {
        return workspaceRoot.resolve(VERICODE_DIR).resolve("index.db");
    }

    public Path specsDir(Path workspaceRoot) {
        return workspaceRoot.resolve(VERICODE_DIR).resolve(SPECS_DIR);
    }

    public Path specFile(Path workspaceRoot, String capsuleId) {
        return workspaceRoot.resolve(specRelativePath(capsuleId));
    }

    public Path harnessFile(Path workspaceRoot, String capsuleId) {
        return workspaceRoot.resolve(harnessRelativePath(capsuleId));
    }

    public Path harnessFile(Path workspaceRoot, LanguageDriver driver, String capsuleId) {
        return workspaceRoot.resolve(driver.harnessRelativePath(validateCapsuleId(capsuleId)));
    }

    public static String specRelativePath(String capsuleId) {
        return VERICODE_DIR + "/" + SPECS_DIR + "/" + validateCapsuleId(capsuleId) + ".yaml";
    }

    public static String harnessRelativePath(String capsuleId) {
        return VERICODE_DIR + "/" + HARNESSES_DIR + "/" + validateCapsuleId(capsuleId) + "Check.java";
    }

    public static String validateCapsuleId(String capsuleId) {
        if (capsuleId == null || capsuleId.isBlank()) {
            throw new IllegalArgumentException("capsuleId must not be null or blank");
        }
        if (capsuleId.contains("/") || capsuleId.contains("\\") || capsuleId.contains("..")) {
            throw new IllegalArgumentException("Invalid capsuleId: " + capsuleId);
        }
        return capsuleId;
    }

    private Path lastVerifyCachePath(Path workspaceRoot, String capsuleId) {
        return workspaceRoot.resolve(VERICODE_DIR)
                .resolve(CACHE_DIR)
                .resolve("last-verify-" + validateCapsuleId(capsuleId) + ".json");
    }

    private static void ensureGitInfoExclude(Path workspaceRoot) throws IOException {
        Optional<Path> gitDir = resolveGitCommonDir(workspaceRoot);
        if (gitDir.isEmpty()) {
            return;
        }
        Path excludeFile = gitDir.get().resolve("info").resolve("exclude");
        Files.createDirectories(excludeFile.getParent());

        String existing = Files.exists(excludeFile)
                ? Files.readString(excludeFile, StandardCharsets.UTF_8)
                : "";
        List<String> lines = existing.lines().map(String::trim).toList();
        if (lines.contains("/.vericode/") || lines.contains(".vericode/")) {
            return;
        }

        StringBuilder updated = new StringBuilder(existing);
        if (!existing.isEmpty() && !existing.endsWith("\n")) {
            updated.append('\n');
        }
        updated.append("/.vericode/\n");
        Files.writeString(excludeFile, updated.toString(), StandardCharsets.UTF_8);
    }

    private static Optional<Path> resolveGitCommonDir(Path workspaceRoot) throws IOException {
        Path dotGit = workspaceRoot.resolve(".git");
        if (Files.isDirectory(dotGit)) {
            return Optional.of(dotGit);
        }
        if (!Files.isRegularFile(dotGit)) {
            return Optional.empty();
        }
        for (String line : Files.readAllLines(dotGit, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("gitdir:")) {
                String target = trimmed.substring("gitdir:".length()).trim();
                Path gitDir = workspaceRoot.resolve(target).normalize();
                Path commonDirFile = gitDir.resolve("commondir");
                if (Files.isRegularFile(commonDirFile)) {
                    String commonRel = Files.readString(commonDirFile, StandardCharsets.UTF_8).trim();
                    if (!commonRel.isEmpty()) {
                        return Optional.of(gitDir.resolve(commonRel).normalize());
                    }
                }
                return Optional.of(gitDir);
            }
        }
        return Optional.empty();
    }

    private static <T> T readJson(Path path, Class<T> type) {
        try {
            return PassportYamlIO.jsonMapper().readValue(path.toFile(), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read JSON file: " + path, e);
        }
    }

    private static void writeJson(Path path, Object value) {
        try {
            Files.createDirectories(path.getParent());
            PRETTY_JSON.writeValue(path.toFile(), value);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write JSON file: " + path, e);
        }
    }
}
