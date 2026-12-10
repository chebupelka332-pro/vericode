package io.vericode.core;

import io.vericode.core.evidence.EvidenceCardRenderer;
import io.vericode.core.graph.SqliteGraphStore;
import io.vericode.core.matrix.MatrixDiffer;
import io.vericode.core.vault.SnapshotVault;
import io.vericode.core.workspace.ProjectWorkspaceManager;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.GraphEdge;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.PassportNodeSummary;
import io.vericode.spi.model.GraphModels.SliceResult;
import io.vericode.spi.model.MatrixModels.FormalizerAnswer;
import io.vericode.spi.model.MatrixModels.MatrixDiffResult;
import io.vericode.spi.model.MatrixModels.ScenarioVector;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportYamlIO;
import io.vericode.spi.model.ProjectState.LockedCapsuleEntry;
import io.vericode.spi.model.ProjectState.LocksRegistry;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.ProjectState.TaskPhase;
import io.vericode.spi.model.ProjectState.TaskState;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import io.vericode.spi.model.VerificationModels.WiringReport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Orchestrates Vericode workspace initialization, graph slicing, zero-trust locking, verification, and wiring checks.
 */
public final class VericodeEngine {

    private static final int DEFAULT_PBT_TRIES = 500;
    private static final int DISCOVER_MAX_DEPTH = 4;
    private static final int DISCOVER_MAX_DIRS = 300;
    private static final int MAX_MULTI_SLICE_WORKSPACES = 10;
    private static final int CHARS_PER_TOKEN = 4;
    private static final Set<String> DISCOVER_SKIPPED_DIRS = Set.of(
            ".git", ".vericode", ".agents", "build", "target", "node_modules",
            ".gradle", ".idea", ".cache", ".local", ".nvm", ".cargo", ".npm", ".m2", "Apps",
            "Desktop", "Downloads", "Documents", "Pictures", "Videos", "Music",
            "Public", "Templates", "snap", "Library", "Applications"
    );

    private final List<LanguageDriver> drivers;
    private final ProjectWorkspaceManager workspaceManager;
    private final SnapshotVault vault;
    private final MatrixDiffer matrixDiffer;
    private final EvidenceCardRenderer evidenceCardRenderer;

    public VericodeEngine(List<LanguageDriver> drivers) {
        this(SnapshotVault.defaultVaultBaseDir(), drivers);
    }

    public VericodeEngine(Path vaultBaseDir, List<LanguageDriver> drivers) {
        this.drivers = drivers == null ? List.of() : List.copyOf(drivers);
        this.workspaceManager = new ProjectWorkspaceManager();
        this.vault = new SnapshotVault(vaultBaseDir);
        this.matrixDiffer = new MatrixDiffer();
        this.evidenceCardRenderer = new EvidenceCardRenderer();
    }

    public VericodeConfig initWorkspace(Path workspaceRoot, ProjectMode mode) {
        return workspaceManager.initWorkspace(workspaceRoot, mode, findSupportingDriver(workspaceRoot).orElse(null));
    }

    public EngineStatus status(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        VericodeConfig config = workspaceManager.readConfig(workspaceRoot);
        TaskState state = workspaceManager.readState(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);
        String driverId = findSupportingDriver(workspaceRoot).map(LanguageDriver::languageId).orElse(null);

        int indexedFiles = 0;
        int totalNodes = 0;
        if (Files.exists(workspaceManager.indexDbPath(workspaceRoot))) {
            try (SqliteGraphStore store = new SqliteGraphStore(workspaceRoot)) {
                indexedFiles = store.countFiles();
                totalNodes = store.countNodes();
            }
        }
        List<String> discoveredWorkspaces = List.of();
        if (driverId == null) {
            Path absRoot = workspaceRoot.toAbsolutePath().normalize();
            discoveredWorkspaces = discoverChildWorkspaces(absRoot).stream()
                    .map(child -> toSlashRelative(absRoot, child))
                    .sorted()
                    .toList();
        }
        return new EngineStatus(
                config.mode(),
                state,
                indexedFiles,
                totalNodes,
                locks.capsules().size(),
                driverId,
                discoveredWorkspaces
        );
    }

    public List<Path> discoverChildWorkspaces(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        Path absRoot = root.toAbsolutePath().normalize();
        record DirDepth(Path dir, int depth) {}
        List<Path> discovered = new ArrayList<>();
        ArrayDeque<DirDepth> queue = new ArrayDeque<>();
        queue.add(new DirDepth(absRoot, 0));
        int visitedDirs = 0;

        while (!queue.isEmpty() && visitedDirs < DISCOVER_MAX_DIRS) {
            DirDepth current = queue.poll();
            if (current.depth() >= DISCOVER_MAX_DEPTH) {
                continue;
            }
            for (Path child : listSortedSubdirectories(current.dir())) {
                if (visitedDirs >= DISCOVER_MAX_DIRS) {
                    break;
                }
                visitedDirs++;
                if (findSupportingDriver(child).isPresent()) {
                    discovered.add(child);
                } else if (current.depth() + 1 < DISCOVER_MAX_DEPTH) {
                    queue.add(new DirDepth(child, current.depth() + 1));
                }
            }
        }
        discovered.sort(Comparator.comparing(child -> toSlashRelative(absRoot, child)));
        return List.copyOf(discovered);
    }

    public SliceResult slice(Path workspaceRoot, String query, int depth, int maxTokens) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Optional<LanguageDriver> directDriver = findSupportingDriver(workspaceRoot);
        if (directDriver.isPresent()) {
            return sliceSingleWorkspace(workspaceRoot, directDriver.get(), query, depth, maxTokens);
        }

        List<Path> children = discoverChildWorkspaces(workspaceRoot);
        if (children.isEmpty()) {
            return new SliceResult(
                    query,
                    0,
                    List.of(),
                    List.of(),
                    List.of(),
                    "No supported workspace found under " + workspaceRoot
                            + ". Pass workspaceRoot pointing directly to a Java project directory (with pom.xml, build.gradle, or src/main/java) or a Go module directory (with go.mod)."
            );
        }
        if (children.size() == 1) {
            Path onlyChild = children.get(0);
            return sliceSingleWorkspace(onlyChild, requireDriver(onlyChild), query, depth, maxTokens);
        }
        return sliceMultipleWorkspaces(workspaceRoot, children, query, depth, maxTokens);
    }

    public MatrixDiffResult diffMatrix(
            List<ScenarioVector> scenarios,
            List<FormalizerAnswer> answersA,
            List<FormalizerAnswer> answersB
    ) {
        return matrixDiffer.diff(scenarios, answersA, answersB);
    }

    public SpecValidationResult lockSpec(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        Path effectiveRoot = resolveWorkspaceForCapsule(workspaceRoot, capsuleId);
        LanguageDriver driver = requireDriver(effectiveRoot);
        VericodeConfig config = workspaceManager.initIfMissing(effectiveRoot, driver);
        TaskState state = workspaceManager.readState(effectiveRoot);
        LocksRegistry locks = workspaceManager.readLocks(effectiveRoot);

        if (state.phase() == TaskPhase.LOCKED_IMPL
                || state.phase() == TaskPhase.WIRING
                || state.phase() == TaskPhase.AWAITING_HUMAN) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.TAMPER_CHECK,
                    null,
                    List.of(),
                    List.of(new ViolationItem(
                            "ALREADY_LOCKED",
                            "Cannot lock spec while task is in phase " + state.phase() + ".",
                            ProjectWorkspaceManager.specRelativePath(capsuleId),
                            0,
                            Map.of(),
                            "Finish or unlock the active capsule before locking a spec."
                    ))
            );
        }
        if (locks.capsules().containsKey(capsuleId)) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.TAMPER_CHECK,
                    null,
                    List.of(),
                    List.of(new ViolationItem(
                            "ALREADY_LOCKED",
                            "Capsule '" + capsuleId + "' is already certified in locks.json.",
                            ProjectWorkspaceManager.specRelativePath(capsuleId),
                            0,
                            Map.of(),
                            "Call requestUnlock and unlock before modifying and re-locking a certified capsule."
                    ))
            );
        }
        Path specFile = workspaceManager.specFile(effectiveRoot, capsuleId);
        if (!Files.isRegularFile(specFile)) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    null,
                    List.of(),
                    List.of(new ViolationItem(
                            "SPEC_MISSING",
                            "Passport YAML file not found: " + ProjectWorkspaceManager.specRelativePath(capsuleId),
                            ProjectWorkspaceManager.specRelativePath(capsuleId),
                            0,
                            Map.of(),
                            "Create the passport YAML file before calling lockSpec."
                    ))
            );
        }
        Path checkFile = workspaceManager.harnessFile(effectiveRoot, driver, capsuleId);
        if (!Files.isRegularFile(checkFile)) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    null,
                    List.of(),
                    List.of(new ViolationItem(
                            "HARNESS_MISSING",
                            "Harness Check file not found: " + driver.harnessRelativePath(capsuleId),
                            driver.harnessRelativePath(capsuleId),
                            0,
                            Map.of(),
                            "Create " + driver.harnessRelativePath(capsuleId) + " before calling lockSpec."
                    ))
            );
        }

        PassportSpec spec = PassportYamlIO.read(specFile);
        SpecValidationResult validation = driver.validateAndCompileSpec(effectiveRoot, config, spec, checkFile);
        if (validation.status() == VerifyStatus.FAILED) {
            return validation;
        }

        String normTargetClassFile = normalizeOptionalPath(effectiveRoot, validation.targetClassRelativePath());
        Set<String> protectedPaths = collectProtectedPaths(effectiveRoot, driver, config, spec, capsuleId, validation, normTargetClassFile);

        vault.snapshotFiles(effectiveRoot, capsuleId, protectedPaths);

        int maxAttempts = config.maxVerifyAttempts() > 0 ? config.maxVerifyAttempts() : 3;
        TaskState lockedState = new TaskState(
                capsuleId,
                TaskPhase.LOCKED_IMPL,
                TaskPhase.SPEC_DRAFT,
                0,
                maxAttempts,
                0,
                false,
                normTargetClassFile,
                List.copyOf(protectedPaths),
                null
        );
        persistState(effectiveRoot, lockedState);
        return validation;
    }

    public VerificationReport verify(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        Path effectiveRoot = resolveWorkspaceForCapsule(workspaceRoot, capsuleId);
        LanguageDriver driver = requireDriver(effectiveRoot);
        VericodeConfig config = workspaceManager.initIfMissing(effectiveRoot, driver);
        TaskState state = workspaceManager.readState(effectiveRoot);
        LocksRegistry locks = workspaceManager.readLocks(effectiveRoot);

        int maxAttempts = resolveMaxAttempts(state, config);
        if (state.phase() != TaskPhase.LOCKED_IMPL || !capsuleId.equals(state.activeCapsuleId())) {
            String ruleId = state.phase() == TaskPhase.AWAITING_HUMAN ? "AWAITING_HUMAN" : "INVALID_PHASE";
            return new VerificationReport(
                    VerifyStatus.FAILED,
                    state.attempt(),
                    maxAttempts,
                    VerifyGate.TAMPER_CHECK,
                    0, 0, 0, 0, 0,
                    List.of(new ViolationItem(
                            ruleId,
                            "verify requires phase LOCKED_IMPL for active capsule '" + capsuleId
                                    + "', but state is " + state.phase() + " (active=" + state.activeCapsuleId() + ").",
                            ProjectWorkspaceManager.specRelativePath(capsuleId),
                            0,
                            Map.of(),
                            state.phase() == TaskPhase.AWAITING_HUMAN
                                    ? "Ask the user to unlock via `vericode unlock` or prompt confirmation."
                                    : "Call lockSpec('" + capsuleId + "') before running verify."
                    )),
                    List.of()
            );
        }

        List<String> restored = checkTamper(effectiveRoot, capsuleId, state, locks);
        if (!restored.isEmpty()) {
            int nextAttempt = state.attempt() + 1;
            boolean escalate = nextAttempt >= maxAttempts;
            TaskState updated = new TaskState(
                    state.activeCapsuleId() != null ? state.activeCapsuleId() : capsuleId,
                    escalate ? TaskPhase.AWAITING_HUMAN : state.phase(),
                    escalate ? TaskPhase.LOCKED_IMPL : state.previousPhase(),
                    nextAttempt,
                    maxAttempts,
                    state.idleEditedLines(),
                    state.continuationActive(),
                    state.targetClassFile(),
                    state.lockedPaths(),
                    escalate ? "ESCALATED_MAX_ATTEMPTS" : state.awaitingReason()
            );
            persistState(effectiveRoot, updated);
            return new VerificationReport(
                    VerifyStatus.FAILED,
                    nextAttempt,
                    maxAttempts,
                    VerifyGate.TAMPER_CHECK,
                    0, 0, 0, 0, 0,
                    List.of(tamperViolation(restored, "Locked specification, harness, or test files were tampered with and reverted.")),
                    restored
            );
        }

        PassportSpec spec = PassportYamlIO.read(workspaceManager.specFile(effectiveRoot, capsuleId));
        Path checkFile = workspaceManager.harnessFile(effectiveRoot, driver, capsuleId);
        VerificationConfig verifyConfig = toVerificationConfig(config);
        VerificationReport driverReport = driver.runVerification(effectiveRoot, config, spec, checkFile, verifyConfig);

        if (driverReport.status() == VerifyStatus.FAILED) {
            int nextAttempt = state.attempt() + 1;
            boolean escalate = nextAttempt >= maxAttempts;
            TaskState updated = new TaskState(
                    state.activeCapsuleId() != null ? state.activeCapsuleId() : capsuleId,
                    escalate ? TaskPhase.AWAITING_HUMAN : state.phase(),
                    escalate ? TaskPhase.LOCKED_IMPL : state.previousPhase(),
                    nextAttempt,
                    maxAttempts,
                    state.idleEditedLines(),
                    state.continuationActive(),
                    state.targetClassFile(),
                    state.lockedPaths(),
                    escalate ? "ESCALATED_MAX_ATTEMPTS" : state.awaitingReason()
            );
            persistState(effectiveRoot, updated);
            return new VerificationReport(
                    VerifyStatus.FAILED,
                    nextAttempt,
                    maxAttempts,
                    driverReport.failedGate(),
                    driverReport.examplesPassed(),
                    driverReport.propertiesPassed(),
                    driverReport.pbtTriesRun(),
                    driverReport.mutantsTotal(),
                    driverReport.mutantsKilled(),
                    driverReport.violations(),
                    driverReport.restoredTamperedFiles()
            );
        }

        Set<String> updatedLockedPaths = new LinkedHashSet<>(state.lockedPaths());
        if (state.targetClassFile() != null && !state.targetClassFile().isBlank()) {
            vault.addFilesToSnapshot(effectiveRoot, capsuleId, List.of(state.targetClassFile()));
            updatedLockedPaths.add(SnapshotVault.normalizeRelativePath(effectiveRoot, state.targetClassFile()));
        }

        TaskState wiringState = new TaskState(
                capsuleId,
                TaskPhase.WIRING,
                TaskPhase.LOCKED_IMPL,
                state.attempt(),
                maxAttempts,
                state.idleEditedLines(),
                state.continuationActive(),
                state.targetClassFile(),
                List.copyOf(updatedLockedPaths),
                null
        );
        persistState(effectiveRoot, wiringState);

        VerificationReport passedReport = new VerificationReport(
                VerifyStatus.PASSED,
                state.attempt(),
                maxAttempts,
                null,
                driverReport.examplesPassed(),
                driverReport.propertiesPassed(),
                driverReport.pbtTriesRun(),
                driverReport.mutantsTotal(),
                driverReport.mutantsKilled(),
                driverReport.violations(),
                List.of()
        );
        workspaceManager.writeLastVerifyReport(effectiveRoot, capsuleId, passedReport);
        return passedReport;
    }

    public Map<String, VerificationReport> verifyAll(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        if (findSupportingDriver(workspaceRoot).isPresent()) {
            return verifyAllInWorkspace(workspaceRoot);
        }
        LocksRegistry rootLocks = workspaceManager.readLocks(workspaceRoot);
        List<Path> children = discoverChildWorkspaces(workspaceRoot);
        if (children.isEmpty()) {
            if (rootLocks.capsules().isEmpty()) {
                return Map.of();
            }
            throw new IllegalStateException("No LanguageDriver supports workspace: " + workspaceRoot);
        }
        Path absRoot = workspaceRoot.toAbsolutePath().normalize();
        Map<String, VerificationReport> combined = new LinkedHashMap<>();
        for (Path child : children) {
            Map<String, VerificationReport> childReports = verifyAllInWorkspace(child);
            String rel = toSlashRelative(absRoot, child);
            for (Map.Entry<String, VerificationReport> entry : childReports.entrySet()) {
                String key = combined.containsKey(entry.getKey())
                        ? rel + ":" + entry.getKey()
                        : entry.getKey();
                combined.put(key, entry.getValue());
            }
        }
        return Collections.unmodifiableMap(combined);
    }

    private Map<String, VerificationReport> verifyAllInWorkspace(Path workspaceRoot) {
        VericodeConfig config = workspaceManager.readConfig(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);
        if (locks.capsules().isEmpty()) {
            return Map.of();
        }
        LanguageDriver driver = requireDriver(workspaceRoot);
        VerificationConfig verifyConfig = toVerificationConfig(config);

        Map<String, VerificationReport> results = new LinkedHashMap<>();
        for (LockedCapsuleEntry entry : locks.capsules().values()) {
            String capsuleId = entry.capsuleId();
            List<String> tampered = verifyLockedEntryIntegrity(workspaceRoot, entry);
            if (!tampered.isEmpty()) {
                results.put(capsuleId, new VerificationReport(
                        VerifyStatus.FAILED,
                        1,
                        resolveMaxAttempts(TaskState.idle(), config),
                        VerifyGate.TAMPER_CHECK,
                        0, 0, 0, 0, 0,
                        List.of(tamperViolation(tampered, "Locked capsule artifacts failed SHA-256 integrity verification.")),
                        vault.hasSnapshot(workspaceRoot, capsuleId) ? tampered : List.of()
                ));
                continue;
            }

            Path specPath = workspaceRoot.resolve(entry.specPath());
            String harnessRel = entry.harnessPath() != null && !entry.harnessPath().isBlank()
                    ? entry.harnessPath()
                    : driver.harnessRelativePath(capsuleId);
            Path harnessPath = workspaceRoot.resolve(harnessRel);
            PassportSpec spec = PassportYamlIO.read(specPath);
            VerificationReport report = driver.runVerification(workspaceRoot, config, spec, harnessPath, verifyConfig);
            results.put(capsuleId, report);
        }
        return Collections.unmodifiableMap(results);
    }

    public WiringReport wireCheck(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        Path effectiveRoot = resolveWorkspaceForCapsule(workspaceRoot, capsuleId);
        LanguageDriver driver = requireDriver(effectiveRoot);
        VericodeConfig config = workspaceManager.initIfMissing(effectiveRoot, driver);
        TaskState state = workspaceManager.readState(effectiveRoot);
        LocksRegistry locks = workspaceManager.readLocks(effectiveRoot);

        if (state.phase() != TaskPhase.WIRING || !capsuleId.equals(state.activeCapsuleId())) {
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.WIRING_CHECK,
                    0,
                    List.of(),
                    List.of(new ViolationItem(
                            "INVALID_PHASE",
                            "wireCheck requires phase WIRING for active capsule '" + capsuleId
                                    + "', but state is " + state.phase() + " (active=" + state.activeCapsuleId() + ").",
                            ProjectWorkspaceManager.specRelativePath(capsuleId),
                            0,
                            Map.of(),
                            "Complete lockSpec and verify before running wireCheck."
                    )),
                    null
            );
        }

        List<String> restored = checkTamper(effectiveRoot, capsuleId, state, locks);
        if (!restored.isEmpty()) {
            return new WiringReport(
                    VerifyStatus.FAILED,
                    VerifyGate.TAMPER_CHECK,
                    0,
                    List.of(),
                    List.of(tamperViolation(restored, "Locked artifacts including capsule implementation were modified during WIRING and reverted.")),
                    null
            );
        }

        PassportSpec spec = PassportYamlIO.read(workspaceManager.specFile(effectiveRoot, capsuleId));
        VerificationConfig verifyConfig = toVerificationConfig(config);
        WiringReport driverWiring = driver.runWiringCheck(effectiveRoot, config, spec, verifyConfig);
        if (driverWiring.status() == VerifyStatus.FAILED) {
            return driverWiring;
        }

        VerificationReport lastVerify = workspaceManager.readLastVerifyReport(effectiveRoot, capsuleId)
                .orElse(new VerificationReport(
                        VerifyStatus.PASSED, state.attempt(), resolveMaxAttempts(state, config),
                        null, spec.examples().size(), 0, 0, 0, 0, List.of(), List.of()
                ));

        Map<String, String> shaMap = new LinkedHashMap<>(vault.loadManifest(effectiveRoot, capsuleId));
        if (shaMap.isEmpty()) {
            Set<String> fallbackPaths = new LinkedHashSet<>(state.lockedPaths());
            fallbackPaths.add(ProjectWorkspaceManager.specRelativePath(capsuleId));
            fallbackPaths.add(driver.harnessRelativePath(capsuleId));
            if (state.targetClassFile() != null && !state.targetClassFile().isBlank()) {
                fallbackPaths.add(state.targetClassFile());
            }
            shaMap.putAll(vault.snapshotFiles(effectiveRoot, capsuleId, fallbackPaths));
        }

        String specRel = ProjectWorkspaceManager.specRelativePath(capsuleId);
        String harnessRel = driver.harnessRelativePath(capsuleId);
        LockedCapsuleEntry entry = new LockedCapsuleEntry(
                capsuleId,
                spec.targetClass(),
                state.targetClassFile(),
                specRel,
                harnessRel,
                shaMap,
                System.currentTimeMillis()
        );

        Map<String, LockedCapsuleEntry> updatedCapsules = new LinkedHashMap<>(locks.capsules());
        updatedCapsules.put(capsuleId, entry);
        workspaceManager.writeLocks(effectiveRoot, new LocksRegistry(updatedCapsules));

        TaskState certifiedState = new TaskState(
                capsuleId,
                TaskPhase.CERTIFIED,
                TaskPhase.WIRING,
                state.attempt(),
                resolveMaxAttempts(state, config),
                state.idleEditedLines(),
                false,
                state.targetClassFile(),
                List.copyOf(shaMap.keySet()),
                null
        );
        persistState(effectiveRoot, certifiedState);

        String card = evidenceCardRenderer.render(spec, lastVerify, driverWiring.hostTestsRun(), shaMap);
        return new WiringReport(
                VerifyStatus.PASSED,
                null,
                driverWiring.hostTestsRun(),
                driverWiring.exportedTestFiles(),
                driverWiring.violations(),
                card
        );
    }

    public TaskState requestUnlock(Path workspaceRoot, String capsuleId, String reason) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Path effectiveRoot = resolveWorkspaceForCapsule(workspaceRoot, capsuleId);
        workspaceManager.initIfMissing(effectiveRoot, findSupportingDriver(effectiveRoot).orElse(null));
        TaskState state = workspaceManager.readState(effectiveRoot);
        String activeId = capsuleId != null && !capsuleId.isBlank() ? capsuleId : state.activeCapsuleId();
        TaskState updated = new TaskState(
                activeId,
                TaskPhase.AWAITING_HUMAN,
                state.phase(),
                state.attempt(),
                state.maxAttempts(),
                state.idleEditedLines(),
                state.continuationActive(),
                state.targetClassFile(),
                state.lockedPaths(),
                reason
        );
        persistState(effectiveRoot, updated);
        return updated;
    }

    public TaskState unlock(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        Path effectiveRoot = resolveWorkspaceForCapsule(workspaceRoot, capsuleId);
        VericodeConfig config = workspaceManager.initIfMissing(effectiveRoot, findSupportingDriver(effectiveRoot).orElse(null));
        TaskState state = workspaceManager.readState(effectiveRoot);
        LocksRegistry locks = workspaceManager.readLocks(effectiveRoot);

        if (locks.capsules().containsKey(capsuleId)) {
            Map<String, LockedCapsuleEntry> remaining = new LinkedHashMap<>(locks.capsules());
            remaining.remove(capsuleId);
            workspaceManager.writeLocks(effectiveRoot, new LocksRegistry(remaining));
        }

        String keptTargetFile = capsuleId.equals(state.activeCapsuleId()) ? state.targetClassFile() : null;
        TaskState unlocked = new TaskState(
                capsuleId,
                TaskPhase.SPEC_DRAFT,
                state.phase(),
                0,
                config.maxVerifyAttempts() > 0 ? config.maxVerifyAttempts() : 3,
                0,
                false,
                keptTargetFile,
                List.of(),
                null
        );
        persistState(effectiveRoot, unlocked);
        return unlocked;
    }

    private List<String> checkTamper(
            Path workspaceRoot,
            String capsuleId,
            TaskState state,
            LocksRegistry locks
    ) {
        Set<String> restored = new LinkedHashSet<>();

        if (capsuleId.equals(state.activeCapsuleId()) && !state.lockedPaths().isEmpty()) {
            Map<String, String> manifest = vault.loadManifest(workspaceRoot, capsuleId);
            Map<String, String> expectedActive = new LinkedHashMap<>();
            for (String lockedPath : state.lockedPaths()) {
                String norm = SnapshotVault.normalizeRelativePath(workspaceRoot, lockedPath);
                String sha = manifest.get(norm);
                if (sha != null) {
                    expectedActive.put(norm, sha);
                }
            }
            restored.addAll(vault.verifyAndRestore(workspaceRoot, capsuleId, expectedActive));
        }

        for (LockedCapsuleEntry entry : locks.capsules().values()) {
            if (!entry.capsuleId().equals(capsuleId)) {
                restored.addAll(verifyLockedEntryIntegrity(workspaceRoot, entry));
            }
        }

        return List.copyOf(restored);
    }

    private List<String> verifyLockedEntryIntegrity(Path workspaceRoot, LockedCapsuleEntry entry) {
        if (vault.hasSnapshot(workspaceRoot, entry.capsuleId())) {
            return vault.verifyAndRestore(workspaceRoot, entry.capsuleId(), entry.fileSha256());
        }
        List<String> mismatched = new ArrayList<>();
        for (Map.Entry<String, String> fileEntry : entry.fileSha256().entrySet()) {
            String norm = SnapshotVault.normalizeRelativePath(workspaceRoot, fileEntry.getKey());
            Path diskFile = workspaceRoot.resolve(norm);
            boolean matches = false;
            if (Files.isRegularFile(diskFile, LinkOption.NOFOLLOW_LINKS)) {
                matches = SnapshotVault.sha256Hex(diskFile).equalsIgnoreCase(fileEntry.getValue());
            }
            if (!matches) {
                mismatched.add(norm);
            }
        }
        return List.copyOf(mismatched);
    }

    private Set<String> collectProtectedPaths(
            Path workspaceRoot,
            LanguageDriver driver,
            VericodeConfig config,
            PassportSpec spec,
            String capsuleId,
            SpecValidationResult validation,
            String normTargetClassFile
    ) {
        Set<String> protectedPaths = new LinkedHashSet<>();
        protectedPaths.add(ProjectWorkspaceManager.specRelativePath(capsuleId));
        protectedPaths.add(driver.harnessRelativePath(capsuleId));

        for (String path : validation.resolvedProtectedPaths()) {
            String norm = normalizeOptionalPath(workspaceRoot, path);
            if (norm != null) {
                protectedPaths.add(norm);
            }
        }

        protectedPaths.addAll(discoverPackageTestFiles(workspaceRoot, config, spec, normTargetClassFile));

        if (normTargetClassFile != null) {
            protectedPaths.remove(normTargetClassFile);
        }
        return protectedPaths;
    }

    private List<String> discoverPackageTestFiles(
            Path workspaceRoot, VericodeConfig config, PassportSpec spec, String targetClassRelativePath) {
        if (targetClassRelativePath == null || !targetClassRelativePath.endsWith(".java")) {
            return List.of();
        }
        String testRoot = config.testSourceRoot();
        if (testRoot == null || testRoot.isBlank()) {
            return List.of();
        }
        String targetClass = spec.targetClass();
        int lastDot = targetClass != null ? targetClass.lastIndexOf('.') : -1;
        String pkgRel = lastDot > 0 ? targetClass.substring(0, lastDot).replace('.', '/') : "";
        Path packageTestDir = pkgRel.isEmpty()
                ? workspaceRoot.resolve(testRoot)
                : workspaceRoot.resolve(testRoot).resolve(pkgRel);
        if (!Files.isDirectory(packageTestDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(packageTestDir)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith("Test.java") || name.endsWith("Tests.java");
                    })
                    .sorted()
                    .map(p -> SnapshotVault.normalizeRelativePath(
                            workspaceRoot,
                            workspaceRoot.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize()).toString()
                    ))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to scan package test files in " + packageTestDir, e);
        }
    }

    private void persistState(Path workspaceRoot, TaskState state) {
        workspaceManager.writeState(workspaceRoot, state);
        vault.updateActiveWorkspace(workspaceRoot, state.phase());
    }

    private SliceResult sliceSingleWorkspace(
            Path workspaceRoot,
            LanguageDriver driver,
            String query,
            int depth,
            int maxTokens
    ) {
        VericodeConfig config = workspaceManager.initIfMissing(workspaceRoot, driver);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);
        try (SqliteGraphStore store = new SqliteGraphStore(workspaceRoot)) {
            store.syncIncremental(workspaceRoot, driver, config, locks);
            return store.slice(query, depth, maxTokens);
        }
    }

    private SliceResult sliceMultipleWorkspaces(
            Path umbrellaRoot,
            List<Path> children,
            String query,
            int depth,
            int maxTokens
    ) {
        Path absRoot = umbrellaRoot.toAbsolutePath().normalize();
        List<Path> matched = filterMatchingWorkspaces(absRoot, children, query);
        List<Path> targets = matched.isEmpty() ? children : matched;
        if (targets.size() > MAX_MULTI_SLICE_WORKSPACES) {
            targets = targets.subList(0, MAX_MULTI_SLICE_WORKSPACES);
        }

        int perChildTokens = Math.max(250, maxTokens / Math.max(1, targets.size()));
        int totalNodes = 0;
        List<GraphNode> allNodes = new ArrayList<>();
        List<GraphEdge> allEdges = new ArrayList<>();
        List<PassportNodeSummary> allPassports = new ArrayList<>();
        List<String> targetRels = new ArrayList<>();
        List<String> childSections = new ArrayList<>();

        for (Path child : targets) {
            Optional<LanguageDriver> driver = findSupportingDriver(child);
            if (driver.isEmpty()) {
                continue;
            }
            String relPath = toSlashRelative(absRoot, child);
            targetRels.add(relPath);
            SliceResult childSlice = sliceSingleWorkspace(child, driver.get(), query, depth, perChildTokens);
            totalNodes += childSlice.totalGraphNodes();
            allNodes.addAll(childSlice.nodes());
            allEdges.addAll(childSlice.edges());
            allPassports.addAll(childSlice.passports());
            childSections.add("[workspace: " + relPath + "]\n"
                    + (childSlice.formattedContext() == null ? "" : childSlice.formattedContext()));
        }

        int maxChars = Math.max(0, maxTokens) * CHARS_PER_TOKEN;
        String formatted = formatMultiWorkspaceContext(absRoot, query, totalNodes, targetRels, childSections, maxChars);
        return new SliceResult(query, totalNodes, allNodes, allEdges, allPassports, formatted);
    }

    private static List<Path> filterMatchingWorkspaces(Path absRoot, List<Path> children, String query) {
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<Path> exactOrSub = new ArrayList<>();
        for (Path child : children) {
            String relLower = toSlashRelative(absRoot, child).toLowerCase(Locale.ROOT);
            if (relLower.contains(normalized)) {
                exactOrSub.add(child);
            }
        }
        if (!exactOrSub.isEmpty()) {
            return exactOrSub;
        }
        List<String> tokens = Arrays.stream(normalized.split("\\s+"))
                .filter(t -> t.length() >= 2)
                .toList();
        if (tokens.size() <= 1) {
            return List.of();
        }
        List<Path> tokenMatches = new ArrayList<>();
        for (Path child : children) {
            List<String> segments = Arrays.asList(toSlashRelative(absRoot, child).toLowerCase(Locale.ROOT).split("/"));
            if (tokens.stream().anyMatch(segments::contains)) {
                tokenMatches.add(child);
            }
        }
        return tokenMatches;
    }

    private static String formatMultiWorkspaceContext(
            Path absRoot,
            String query,
            int totalNodes,
            List<String> targetRels,
            List<String> childSections,
            int maxChars
    ) {
        if (maxChars <= 0) {
            return "";
        }
        String exampleRoot = targetRels.isEmpty() ? absRoot.toString() : absRoot.resolve(targetRels.get(0)).toString();
        String header = "# Multi-workspace Slice `" + (query == null ? "" : query) + "` ("
                + totalNodes + " nodes across " + targetRels.size() + " workspaces)\n"
                + "Pass `workspaceRoot` (e.g. `" + exampleRoot + "`) for targeted operations.\n";
        StringBuilder sb = new StringBuilder();
        if (!appendBounded(sb, header, maxChars)) {
            return sb.toString();
        }
        for (String section : childSections) {
            if (!appendBounded(sb, "\n" + section + "\n", maxChars)) {
                return sb.toString();
            }
        }
        return sb.toString();
    }

    private static boolean appendBounded(StringBuilder sb, String text, int maxChars) {
        if (sb.length() + text.length() <= maxChars) {
            sb.append(text);
            return true;
        }
        int remaining = maxChars - sb.length();
        if (remaining > 4) {
            sb.append(text, 0, remaining - 4).append("...\n");
        }
        return false;
    }

    private Path resolveWorkspaceForCapsule(Path workspaceRoot, String capsuleId) {
        if (findSupportingDriver(workspaceRoot).isPresent()) {
            return workspaceRoot;
        }
        Path canonicalRoot = canonicalPath(workspaceRoot);
        List<Path> activeMatches = new ArrayList<>();
        for (Path activeChild : vault.activeWorkspacePaths()) {
            Path canonicalChild = canonicalPath(activeChild);
            if (!canonicalChild.equals(canonicalRoot)
                    && canonicalChild.startsWith(canonicalRoot)
                    && Files.isDirectory(canonicalChild)
                    && findSupportingDriver(canonicalChild).isPresent()
                    && matchesCapsuleWorkspace(canonicalChild, capsuleId)) {
                activeMatches.add(canonicalChild);
            }
        }
        if (activeMatches.size() == 1) {
            return activeMatches.get(0);
        }
        if (activeMatches.size() > 1) {
            List<String> matchingList = activeMatches.stream().map(Path::toString).toList();
            throw new IllegalStateException(
                    "Capsule '" + capsuleId + "' matched multiple active workspaces: " + matchingList
                            + ". Pass workspaceRoot pointing directly to the target project.");
        }

        Path absRoot = workspaceRoot.toAbsolutePath().normalize();
        List<Path> children = discoverChildWorkspaces(absRoot);
        if (children.isEmpty()) {
            throw new IllegalStateException(
                    "No LanguageDriver supports workspace: " + workspaceRoot
                            + " and no supported child workspaces were discovered.");
        }
        List<Path> matching = new ArrayList<>();
        for (Path child : children) {
            if (matchesCapsuleWorkspace(child, capsuleId)) {
                matching.add(child);
            }
        }
        if (matching.size() == 1) {
            return matching.get(0);
        }
        List<String> discoveredList = children.stream().map(Path::toString).toList();
        if (matching.isEmpty()) {
            throw new IllegalStateException(
                    "Capsule '" + capsuleId + "' was not found in any discovered workspace under " + workspaceRoot
                            + ". Discovered workspaces: " + discoveredList
                            + ". Pass workspaceRoot pointing directly to the target project.");
        }
        List<String> matchingList = matching.stream().map(Path::toString).toList();
        throw new IllegalStateException(
                "Capsule '" + capsuleId + "' matched multiple workspaces: " + matchingList
                        + ". Discovered workspaces: " + discoveredList
                        + ". Pass workspaceRoot pointing directly to the target project.");
    }

    private boolean matchesCapsuleWorkspace(Path workspace, String capsuleId) {
        if (capsuleId != null && !capsuleId.isBlank()) {
            boolean hasSpec = Files.isRegularFile(workspaceManager.specFile(workspace, capsuleId));
            TaskState childState = workspaceManager.readState(workspace);
            return hasSpec || capsuleId.equals(childState.activeCapsuleId());
        }
        TaskState childState = workspaceManager.readState(workspace);
        return childState.phase() != TaskPhase.IDLE && childState.phase() != TaskPhase.CERTIFIED;
    }

    private static Path canonicalPath(Path path) {
        try {
            return Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static List<Path> listSortedSubdirectories(Path dir) {
        List<Path> subdirs = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                if (Files.isSymbolicLink(entry) || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || DISCOVER_SKIPPED_DIRS.contains(name)) {
                    continue;
                }
                if ("go".equals(name) && isUserHome(dir)) {
                    continue;
                }
                subdirs.add(entry.toAbsolutePath().normalize());
            }
        } catch (IOException | SecurityException ignored) {
            return List.of();
        }
        subdirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return subdirs;
    }

    private static boolean isUserHome(Path dir) {
        String userHome = System.getProperty("user.home");
        return userHome != null && !userHome.isBlank()
                && dir.toAbsolutePath().normalize().equals(Path.of(userHome).toAbsolutePath().normalize());
    }

    private static String toSlashRelative(Path root, Path child) {
        return root.relativize(child.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private Optional<LanguageDriver> findSupportingDriver(Path workspaceRoot) {
        return drivers.stream()
                .filter(driver -> driver.supportsWorkspace(workspaceRoot))
                .filter(driver -> driver.workspacePriority(workspaceRoot) > 0)
                .max(Comparator.<LanguageDriver>comparingInt(driver -> driver.workspacePriority(workspaceRoot))
                        .thenComparing(Comparator.comparing(LanguageDriver::languageId).reversed()));
    }

    private LanguageDriver requireDriver(Path workspaceRoot) {
        return findSupportingDriver(workspaceRoot)
                .orElseThrow(() -> new IllegalStateException("No LanguageDriver supports workspace: " + workspaceRoot));
    }

    private static String normalizeOptionalPath(Path workspaceRoot, String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        return SnapshotVault.normalizeRelativePath(workspaceRoot, path);
    }

    private static int resolveMaxAttempts(TaskState state, VericodeConfig config) {
        if (state.maxAttempts() > 0) {
            return state.maxAttempts();
        }
        return config.maxVerifyAttempts() > 0 ? config.maxVerifyAttempts() : 3;
    }

    private static VerificationConfig toVerificationConfig(VericodeConfig config) {
        return new VerificationConfig(
                config.sourceRoots(),
                config.testSourceRoot(),
                DEFAULT_PBT_TRIES,
                config.mutationThreshold() > 0 ? config.mutationThreshold() : 0.85,
                true,
                config.exportJUnitTests()
        );
    }

    private static ViolationItem tamperViolation(List<String> files, String message) {
        return new ViolationItem(
                "SPEC_TAMPERING_REVERTED",
                message,
                files.get(0),
                0,
                Map.of("restoredFiles", files),
                "Do not edit locked specification, harness, or test files. Request unlock via vericode_request_unlock if needed."
        );
    }

    public record EngineStatus(
            ProjectMode mode,
            TaskState state,
            int indexedFiles,
            int totalNodes,
            int certifiedCapsules,
            String driverId,
            List<String> discoveredWorkspaces
    ) {
        public EngineStatus {
            discoveredWorkspaces = discoveredWorkspaces == null ? List.of() : List.copyOf(discoveredWorkspaces);
        }
    }
}
