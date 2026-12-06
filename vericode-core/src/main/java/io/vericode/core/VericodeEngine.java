package io.vericode.core;

import io.vericode.core.evidence.EvidenceCardRenderer;
import io.vericode.core.graph.SqliteGraphStore;
import io.vericode.core.matrix.MatrixDiffer;
import io.vericode.core.vault.SnapshotVault;
import io.vericode.core.workspace.ProjectWorkspaceManager;
import io.vericode.spi.LanguageDriver;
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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
        return workspaceManager.initWorkspace(workspaceRoot, mode);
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
        return new EngineStatus(config.mode(), state, indexedFiles, totalNodes, locks.capsules().size(), driverId);
    }

    public SliceResult slice(Path workspaceRoot, String query, int depth, int maxTokens) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        VericodeConfig config = workspaceManager.initIfMissing(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);
        LanguageDriver driver = requireDriver(workspaceRoot);

        try (SqliteGraphStore store = new SqliteGraphStore(workspaceRoot)) {
            store.syncIncremental(workspaceRoot, driver, config, locks);
            return store.slice(query, depth, maxTokens);
        }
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
        VericodeConfig config = workspaceManager.initIfMissing(workspaceRoot);
        TaskState state = workspaceManager.readState(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);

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
        LanguageDriver driver = requireDriver(workspaceRoot);

        Path specFile = workspaceManager.specFile(workspaceRoot, capsuleId);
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
        Path checkFile = workspaceManager.harnessFile(workspaceRoot, capsuleId);
        if (!Files.isRegularFile(checkFile)) {
            return new SpecValidationResult(
                    VerifyStatus.FAILED,
                    VerifyGate.SPEC_COMPILE,
                    null,
                    List.of(),
                    List.of(new ViolationItem(
                            "HARNESS_MISSING",
                            "Harness Check file not found: " + ProjectWorkspaceManager.harnessRelativePath(capsuleId),
                            ProjectWorkspaceManager.harnessRelativePath(capsuleId),
                            0,
                            Map.of(),
                            "Create " + ProjectWorkspaceManager.harnessRelativePath(capsuleId) + " before calling lockSpec."
                    ))
            );
        }

        PassportSpec spec = PassportYamlIO.read(specFile);
        SpecValidationResult validation = driver.validateAndCompileSpec(workspaceRoot, config, spec, checkFile);
        if (validation.status() == VerifyStatus.FAILED) {
            return validation;
        }

        String normTargetClassFile = normalizeOptionalPath(workspaceRoot, validation.targetClassRelativePath());
        Set<String> protectedPaths = collectProtectedPaths(workspaceRoot, config, spec, capsuleId, validation, normTargetClassFile);

        vault.snapshotFiles(workspaceRoot, capsuleId, protectedPaths);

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
        workspaceManager.writeState(workspaceRoot, lockedState);
        return validation;
    }

    public VerificationReport verify(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        VericodeConfig config = workspaceManager.initIfMissing(workspaceRoot);
        TaskState state = workspaceManager.readState(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);
        LanguageDriver driver = requireDriver(workspaceRoot);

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

        List<String> restored = checkTamper(workspaceRoot, capsuleId, state, locks);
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
            workspaceManager.writeState(workspaceRoot, updated);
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

        PassportSpec spec = PassportYamlIO.read(workspaceManager.specFile(workspaceRoot, capsuleId));
        Path checkFile = workspaceManager.harnessFile(workspaceRoot, capsuleId);
        VerificationConfig verifyConfig = toVerificationConfig(config);
        VerificationReport driverReport = driver.runVerification(workspaceRoot, config, spec, checkFile, verifyConfig);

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
            workspaceManager.writeState(workspaceRoot, updated);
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
            vault.addFilesToSnapshot(workspaceRoot, capsuleId, List.of(state.targetClassFile()));
            updatedLockedPaths.add(SnapshotVault.normalizeRelativePath(workspaceRoot, state.targetClassFile()));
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
        workspaceManager.writeState(workspaceRoot, wiringState);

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
        workspaceManager.writeLastVerifyReport(workspaceRoot, capsuleId, passedReport);
        return passedReport;
    }

    public Map<String, VerificationReport> verifyAll(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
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
            Path harnessPath = workspaceRoot.resolve(entry.harnessPath());
            PassportSpec spec = PassportYamlIO.read(specPath);
            VerificationReport report = driver.runVerification(workspaceRoot, config, spec, harnessPath, verifyConfig);
            results.put(capsuleId, report);
        }
        return Collections.unmodifiableMap(results);
    }

    public WiringReport wireCheck(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        VericodeConfig config = workspaceManager.initIfMissing(workspaceRoot);
        TaskState state = workspaceManager.readState(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);
        LanguageDriver driver = requireDriver(workspaceRoot);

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

        List<String> restored = checkTamper(workspaceRoot, capsuleId, state, locks);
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

        PassportSpec spec = PassportYamlIO.read(workspaceManager.specFile(workspaceRoot, capsuleId));
        VerificationConfig verifyConfig = toVerificationConfig(config);
        WiringReport driverWiring = driver.runWiringCheck(workspaceRoot, config, spec, verifyConfig);
        if (driverWiring.status() == VerifyStatus.FAILED) {
            return driverWiring;
        }

        VerificationReport lastVerify = workspaceManager.readLastVerifyReport(workspaceRoot, capsuleId)
                .orElse(new VerificationReport(
                        VerifyStatus.PASSED, state.attempt(), resolveMaxAttempts(state, config),
                        null, spec.examples().size(), 0, 0, 0, 0, List.of(), List.of()
                ));

        Map<String, String> shaMap = new LinkedHashMap<>(vault.loadManifest(workspaceRoot, capsuleId));
        if (shaMap.isEmpty()) {
            Set<String> fallbackPaths = new LinkedHashSet<>(state.lockedPaths());
            fallbackPaths.add(ProjectWorkspaceManager.specRelativePath(capsuleId));
            fallbackPaths.add(ProjectWorkspaceManager.harnessRelativePath(capsuleId));
            if (state.targetClassFile() != null && !state.targetClassFile().isBlank()) {
                fallbackPaths.add(state.targetClassFile());
            }
            shaMap.putAll(vault.snapshotFiles(workspaceRoot, capsuleId, fallbackPaths));
        }

        String specRel = ProjectWorkspaceManager.specRelativePath(capsuleId);
        String harnessRel = ProjectWorkspaceManager.harnessRelativePath(capsuleId);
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
        workspaceManager.writeLocks(workspaceRoot, new LocksRegistry(updatedCapsules));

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
        workspaceManager.writeState(workspaceRoot, certifiedState);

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
        workspaceManager.initIfMissing(workspaceRoot);
        TaskState state = workspaceManager.readState(workspaceRoot);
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
        workspaceManager.writeState(workspaceRoot, updated);
        return updated;
    }

    public TaskState unlock(Path workspaceRoot, String capsuleId) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        ProjectWorkspaceManager.validateCapsuleId(capsuleId);
        VericodeConfig config = workspaceManager.initIfMissing(workspaceRoot);
        TaskState state = workspaceManager.readState(workspaceRoot);
        LocksRegistry locks = workspaceManager.readLocks(workspaceRoot);

        if (locks.capsules().containsKey(capsuleId)) {
            Map<String, LockedCapsuleEntry> remaining = new LinkedHashMap<>(locks.capsules());
            remaining.remove(capsuleId);
            workspaceManager.writeLocks(workspaceRoot, new LocksRegistry(remaining));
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
        workspaceManager.writeState(workspaceRoot, unlocked);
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
            VericodeConfig config,
            PassportSpec spec,
            String capsuleId,
            SpecValidationResult validation,
            String normTargetClassFile
    ) {
        Set<String> protectedPaths = new LinkedHashSet<>();
        protectedPaths.add(ProjectWorkspaceManager.specRelativePath(capsuleId));
        protectedPaths.add(ProjectWorkspaceManager.harnessRelativePath(capsuleId));

        for (String path : validation.resolvedProtectedPaths()) {
            String norm = normalizeOptionalPath(workspaceRoot, path);
            if (norm != null) {
                protectedPaths.add(norm);
            }
        }

        protectedPaths.addAll(discoverPackageTestFiles(workspaceRoot, config, spec));

        if (normTargetClassFile != null) {
            protectedPaths.remove(normTargetClassFile);
        }
        return protectedPaths;
    }

    private List<String> discoverPackageTestFiles(Path workspaceRoot, VericodeConfig config, PassportSpec spec) {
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

    private Optional<LanguageDriver> findSupportingDriver(Path workspaceRoot) {
        for (LanguageDriver driver : drivers) {
            if (driver.supportsWorkspace(workspaceRoot)) {
                return Optional.of(driver);
            }
        }
        return Optional.empty();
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
            String driverId
    ) {
    }
}
