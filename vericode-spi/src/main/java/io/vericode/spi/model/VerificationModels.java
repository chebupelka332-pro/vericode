package io.vericode.spi.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class VerificationModels {

    private VerificationModels() {
    }

    public enum VerifyStatus {
        PASSED,
        FAILED
    }

    public enum VerifyGate {
        TAMPER_CHECK,
        SPEC_COMPILE,
        STUB_FAILURE_GATE,
        AST_PURITY,
        SHADOW_COMPILE,
        CONTRACT_PBT,
        MUTATION_GATE,
        WIRING_CHECK
    }

    public record ViolationItem(
            String ruleId,
            String ruleText,
            String file,
            int line,
            Map<String, Object> minimalCounterexample,
            String hint
    ) {
        public ViolationItem {
            minimalCounterexample = minimalCounterexample == null || minimalCounterexample.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(minimalCounterexample));
        }
    }

    public record VerificationConfig(
            List<String> sourceRoots,
            String testSourceRoot,
            int pbtTries,
            double mutationThreshold,
            boolean runMutations,
            boolean exportJUnitTests
    ) {
        public VerificationConfig {
            sourceRoots = sourceRoots == null ? List.of() : List.copyOf(sourceRoots);
        }
    }

    public record SpecValidationResult(
            VerifyStatus status,
            VerifyGate failedGate,
            String targetClassRelativePath,
            List<String> resolvedProtectedPaths,
            List<ViolationItem> violations
    ) {
        public SpecValidationResult {
            resolvedProtectedPaths = resolvedProtectedPaths == null ? List.of() : List.copyOf(resolvedProtectedPaths);
            violations = violations == null ? List.of() : List.copyOf(violations);
        }
    }

    public record VerificationReport(
            VerifyStatus status,
            int attempt,
            int maxAttempts,
            VerifyGate failedGate,
            int examplesPassed,
            int propertiesPassed,
            int pbtTriesRun,
            int mutantsTotal,
            int mutantsKilled,
            List<ViolationItem> violations,
            List<String> restoredTamperedFiles
    ) {
        public VerificationReport {
            violations = violations == null ? List.of() : List.copyOf(violations);
            restoredTamperedFiles = restoredTamperedFiles == null ? List.of() : List.copyOf(restoredTamperedFiles);
        }
    }

    public record WiringReport(
            VerifyStatus status,
            VerifyGate failedGate,
            int hostTestsRun,
            List<String> exportedTestFiles,
            List<ViolationItem> violations,
            String evidenceCardMarkdown
    ) {
        public WiringReport {
            exportedTestFiles = exportedTestFiles == null ? List.of() : List.copyOf(exportedTestFiles);
            violations = violations == null ? List.of() : List.copyOf(violations);
        }
    }
}
