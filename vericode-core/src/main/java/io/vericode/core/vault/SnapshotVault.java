package io.vericode.core.vault;

import com.fasterxml.jackson.core.type.TypeReference;
import io.vericode.core.workspace.ProjectWorkspaceManager;
import io.vericode.spi.model.PassportYamlIO;
import io.vericode.spi.model.ProjectState.TaskPhase;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Out-of-workspace SHA-256 snapshot vault that backs up locked files and restores tampered bytes.
 */
public final class SnapshotVault {

    private static final String FILES_DIR = "files";
    private static final String MANIFEST_FILE = "manifest.json";
    private static final String ACTIVE_WORKSPACES_FILE = "active-workspaces.json";
    private static final TypeReference<LinkedHashMap<String, String>> MANIFEST_TYPE = new TypeReference<>() {};

    private final Path vaultBaseDir;

    public SnapshotVault() {
        this(defaultVaultBaseDir());
    }

    public SnapshotVault(Path vaultBaseDir) {
        this.vaultBaseDir = Objects.requireNonNull(vaultBaseDir, "vaultBaseDir must not be null")
                .toAbsolutePath()
                .normalize();
    }

    public Path vaultBaseDir() {
        return vaultBaseDir;
    }

    public synchronized List<Path> activeWorkspacePaths() {
        Path registryPath = vaultBaseDir.resolve(ACTIVE_WORKSPACES_FILE);
        Map<String, String> registry = readActiveWorkspacesMap(registryPath);
        if (registry.isEmpty()) {
            return List.of();
        }
        List<Path> paths = new ArrayList<>(registry.size());
        for (String key : registry.keySet()) {
            if (key != null && !key.isBlank()) {
                paths.add(Path.of(key).toAbsolutePath().normalize());
            }
        }
        return List.copyOf(paths);
    }

    public synchronized void updateActiveWorkspace(Path workspaceRoot, TaskPhase phase) {
        if (workspaceRoot == null || phase == null) {
            return;
        }
        try {
            String key = realWorkspaceRoot(workspaceRoot).toString();
            Path registryPath = vaultBaseDir.resolve(ACTIVE_WORKSPACES_FILE);
            Map<String, String> registry = readActiveWorkspacesMap(registryPath);
            boolean changed;
            if (phase == TaskPhase.IDLE || phase == TaskPhase.CERTIFIED) {
                changed = registry.remove(key) != null;
            } else {
                String nextPhase = phase.name();
                changed = !nextPhase.equals(registry.get(key));
                if (changed) {
                    registry.put(key, nextPhase);
                }
            }
            if (changed) {
                writeActiveWorkspacesMapAtomically(registryPath, registry);
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    public static Path defaultVaultBaseDir() {
        String envOverride = System.getenv("VERICODE_VAULT_DIR");
        if (envOverride != null && !envOverride.isBlank()) {
            return Path.of(envOverride);
        }
        String xdgDataHome = System.getenv("XDG_DATA_HOME");
        if (xdgDataHome != null && !xdgDataHome.isBlank()) {
            return Path.of(xdgDataHome, "vericode", "vault");
        }
        return Path.of(System.getProperty("user.home"), ".local", "share", "vericode", "vault");
    }

    public Map<String, String> snapshotFiles(Path workspaceRoot, String capsuleId, Collection<String> relativePaths) {
        Path realRoot = realWorkspaceRoot(workspaceRoot);
        Path capsuleDir = capsuleVaultDir(realRoot, capsuleId);
        Path filesDir = capsuleDir.resolve(FILES_DIR);

        try {
            deleteRecursivelyIfExists(filesDir);
            Files.createDirectories(filesDir);

            Map<String, String> hashes = new LinkedHashMap<>();
            if (relativePaths != null) {
                for (String rawPath : relativePaths) {
                    String normRel = normalizeAndValidatePath(realRoot, rawPath);
                    Path sourceFile = realRoot.resolve(normRel);
                    if (!Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IllegalStateException("Cannot snapshot missing or non-regular file: " + normRel);
                    }
                    byte[] bytes = Files.readAllBytes(sourceFile);
                    String sha = sha256Hex(bytes);
                    Path backupFile = filesDir.resolve(normRel);
                    Files.createDirectories(backupFile.getParent());
                    Files.write(backupFile, bytes);
                    hashes.put(normRel, sha);
                }
            }

            writeManifest(capsuleDir, hashes);
            return Collections.unmodifiableMap(hashes);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to snapshot files for capsule " + capsuleId, e);
        }
    }

    public Map<String, String> addFilesToSnapshot(Path workspaceRoot, String capsuleId, Collection<String> relativePaths) {
        Path realRoot = realWorkspaceRoot(workspaceRoot);
        Path capsuleDir = capsuleVaultDir(realRoot, capsuleId);
        Path filesDir = capsuleDir.resolve(FILES_DIR);

        try {
            Files.createDirectories(filesDir);
            Map<String, String> hashes = new LinkedHashMap<>(loadManifest(workspaceRoot, capsuleId));

            if (relativePaths != null) {
                for (String rawPath : relativePaths) {
                    String normRel = normalizeAndValidatePath(realRoot, rawPath);
                    Path sourceFile = realRoot.resolve(normRel);
                    if (!Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IllegalStateException("Cannot snapshot missing or non-regular file: " + normRel);
                    }
                    byte[] bytes = Files.readAllBytes(sourceFile);
                    String sha = sha256Hex(bytes);
                    Path backupFile = filesDir.resolve(normRel);
                    Files.createDirectories(backupFile.getParent());
                    Files.write(backupFile, bytes);
                    hashes.put(normRel, sha);
                }
            }

            writeManifest(capsuleDir, hashes);
            return Collections.unmodifiableMap(hashes);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to update snapshot for capsule " + capsuleId, e);
        }
    }

    public Map<String, String> loadManifest(Path workspaceRoot, String capsuleId) {
        Path realRoot = realWorkspaceRoot(workspaceRoot);
        Path manifestFile = capsuleVaultDir(realRoot, capsuleId).resolve(MANIFEST_FILE);
        if (!Files.exists(manifestFile)) {
            return Map.of();
        }
        try {
            Map<String, String> loaded = PassportYamlIO.jsonMapper().readValue(manifestFile.toFile(), MANIFEST_TYPE);
            return loaded == null ? Map.of() : Collections.unmodifiableMap(loaded);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read vault manifest: " + manifestFile, e);
        }
    }

    public boolean hasSnapshot(Path workspaceRoot, String capsuleId) {
        Path realRoot = realWorkspaceRoot(workspaceRoot);
        return Files.isRegularFile(capsuleVaultDir(realRoot, capsuleId).resolve(MANIFEST_FILE));
    }

    public List<String> verifyAndRestore(Path workspaceRoot, String capsuleId, Map<String, String> expectedSha256) {
        if (expectedSha256 == null || expectedSha256.isEmpty()) {
            return List.of();
        }
        Path realRoot = realWorkspaceRoot(workspaceRoot);
        Path filesDir = capsuleVaultDir(realRoot, capsuleId).resolve(FILES_DIR);
        List<String> restored = new ArrayList<>();

        for (Map.Entry<String, String> entry : expectedSha256.entrySet()) {
            String normRel = normalizeRelativeStructure(realRoot, entry.getKey());
            String expectedHash = entry.getValue();
            Path diskFile = realRoot.resolve(normRel);

            boolean matches = false;
            boolean isSymlink = Files.isSymbolicLink(diskFile);
            boolean isDir = Files.isDirectory(diskFile, LinkOption.NOFOLLOW_LINKS);
            if (!isSymlink && !isDir) {
                try {
                    if (Files.isRegularFile(diskFile, LinkOption.NOFOLLOW_LINKS)) {
                        String actualHash = sha256Hex(Files.readAllBytes(diskFile));
                        matches = actualHash.equalsIgnoreCase(expectedHash);
                    }
                } catch (IOException e) {
                    matches = false;
                }
            }

            if (!matches) {
                Path backupFile = filesDir.resolve(normRel);
                if (!Files.isRegularFile(backupFile)) {
                    throw new IllegalStateException(
                            "Tampered file detected (" + normRel + ") but vault backup is missing at " + backupFile);
                }
                if (isSymlink) {
                    try {
                        Files.deleteIfExists(diskFile);
                    } catch (IOException e) {
                        throw new UncheckedIOException("Failed to remove tampered symlink: " + diskFile, e);
                    }
                } else if (isDir) {
                    try {
                        deleteRecursivelyIfExists(diskFile);
                    } catch (IOException e) {
                        throw new UncheckedIOException("Failed to remove tampered directory: " + diskFile, e);
                    }
                }
                restoreFileAtomically(backupFile, diskFile);
                restored.add(normRel);
            }
        }
        return List.copyOf(restored);
    }

    public static String normalizeRelativePath(Path workspaceRoot, String relativePath) {
        return normalizeAndValidatePath(realWorkspaceRoot(workspaceRoot), relativePath);
    }

    public static String sha256Hex(Path file) {
        try {
            return sha256Hex(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read file for hashing: " + file, e);
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private Path capsuleVaultDir(Path realRoot, String capsuleId) {
        String validId = ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        String workspaceHash = sha256Hex(realRoot.toString().getBytes(StandardCharsets.UTF_8));
        return vaultBaseDir.resolve(workspaceHash).resolve(validId);
    }

    private static Path realWorkspaceRoot(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        try {
            return Files.exists(workspaceRoot)
                    ? workspaceRoot.toRealPath()
                    : workspaceRoot.toAbsolutePath().normalize();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to resolve workspace root: " + workspaceRoot, e);
        }
    }

    private static String normalizeRelativeStructure(Path realRoot, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Relative path must not be null or blank");
        }
        Path candidateInput = Path.of(rawPath);
        if (candidateInput.isAbsolute()) {
            throw new IllegalArgumentException("Path must be relative to workspace root: " + rawPath);
        }
        Path normalized = realRoot.resolve(candidateInput).normalize();
        if (!normalized.startsWith(realRoot) || normalized.equals(realRoot)) {
            throw new IllegalArgumentException("Path escapes workspace root: " + rawPath);
        }
        Path parent = normalized.getParent();
        if (parent != null && !parent.equals(realRoot)) {
            validateNoSymlinkEscape(realRoot, parent);
        }
        return realRoot.relativize(normalized).toString().replace('\\', '/');
    }

    private static String normalizeAndValidatePath(Path realRoot, String rawPath) {
        String rel = normalizeRelativeStructure(realRoot, rawPath);
        validateNoSymlinkEscape(realRoot, realRoot.resolve(rel));
        return rel;
    }

    private static void validateNoSymlinkEscape(Path realRoot, Path normalizedTarget) {
        Path rel = realRoot.relativize(normalizedTarget);
        Path current = realRoot;
        for (Path segment : rel) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                try {
                    Path resolved = current.toRealPath();
                    if (!resolved.startsWith(realRoot)) {
                        throw new IllegalArgumentException("Symlink escapes workspace root: " + rel);
                    }
                } catch (IOException e) {
                    throw new IllegalArgumentException("Unresolvable symlink inside workspace: " + rel, e);
                }
            }
        }
    }

    private static void restoreFileAtomically(Path backupFile, Path targetFile) {
        try {
            Files.createDirectories(targetFile.getParent());
            if (Files.isSymbolicLink(targetFile)) {
                Files.deleteIfExists(targetFile);
            }
            Path tempFile = Files.createTempFile(targetFile.getParent(), ".vericode-restore-", ".tmp");
            try {
                byte[] backupBytes = Files.readAllBytes(backupFile);
                Files.write(tempFile, backupBytes);
                try {
                    Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tempFile);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to restore file from vault: " + targetFile, e);
        }
    }

    private Map<String, String> readActiveWorkspacesMap(Path registryPath) {
        if (!Files.isRegularFile(registryPath)) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> loaded = PassportYamlIO.jsonMapper().readValue(registryPath.toFile(), MANIFEST_TYPE);
            return loaded == null ? new LinkedHashMap<>() : new LinkedHashMap<>(loaded);
        } catch (IOException | RuntimeException ignored) {
            return new LinkedHashMap<>();
        }
    }

    private void writeActiveWorkspacesMapAtomically(Path registryPath, Map<String, String> registry) throws IOException {
        Files.createDirectories(vaultBaseDir);
        Path tempFile = Files.createTempFile(vaultBaseDir, ".active-workspaces-", ".tmp");
        try {
            PassportYamlIO.jsonMapper()
                    .writerWithDefaultPrettyPrinter()
                    .writeValue(tempFile.toFile(), registry);
            try {
                Files.move(tempFile, registryPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tempFile, registryPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    private static void writeManifest(Path capsuleDir, Map<String, String> hashes) throws IOException {
        Files.createDirectories(capsuleDir);
        PassportYamlIO.jsonMapper()
                .writerWithDefaultPrettyPrinter()
                .writeValue(capsuleDir.resolve(MANIFEST_FILE).toFile(), hashes);
    }

    private static void deleteRecursivelyIfExists(Path dir) throws IOException {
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
}
