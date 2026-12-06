package io.vericode.spi.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ProjectState {

    private ProjectState() {
    }

    public enum ProjectMode {
        SOLO,
        TEAM
    }

    public enum TaskPhase {
        IDLE,
        SPEC_DRAFT,
        LOCKED_IMPL,
        WIRING,
        AWAITING_HUMAN,
        CERTIFIED
    }

    public record VericodeConfig(
            ProjectMode mode,
            List<String> sourceRoots,
            String testSourceRoot,
            int maxVerifyAttempts,
            int idleEditMaxLines,
            boolean blockIdleBranching,
            boolean allowBoundaryNullable,
            double mutationThreshold,
            boolean exportJUnitTests
    ) {
        public VericodeConfig {
            sourceRoots = sourceRoots == null ? List.of() : List.copyOf(sourceRoots);
        }

        public static VericodeConfig defaults() {
            return new VericodeConfig(
                    ProjectMode.SOLO,
                    List.of("src/main/java"),
                    "src/test/java",
                    3,
                    20,
                    true,
                    true,
                    0.85,
                    false
            );
        }
    }

    public record TaskState(
            String activeCapsuleId,
            TaskPhase phase,
            TaskPhase previousPhase,
            int attempt,
            int maxAttempts,
            int idleEditedLines,
            boolean continuationActive,
            String targetClassFile,
            List<String> lockedPaths,
            String awaitingReason
    ) {
        public TaskState {
            lockedPaths = lockedPaths == null ? List.of() : List.copyOf(lockedPaths);
        }

        public static TaskState idle() {
            return new TaskState(
                    null,
                    TaskPhase.IDLE,
                    null,
                    0,
                    3,
                    0,
                    false,
                    null,
                    List.of(),
                    null
            );
        }
    }

    public record LockedCapsuleEntry(
            String capsuleId,
            String targetClass,
            String targetClassFile,
            String specPath,
            String harnessPath,
            Map<String, String> fileSha256,
            long certifiedAtEpochMs
    ) {
        public LockedCapsuleEntry {
            fileSha256 = fileSha256 == null || fileSha256.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(fileSha256));
        }
    }

    public record LocksRegistry(Map<String, LockedCapsuleEntry> capsules) {
        public LocksRegistry {
            capsules = capsules == null || capsules.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(capsules));
        }

        public static LocksRegistry empty() {
            return new LocksRegistry(Map.of());
        }
    }
}
