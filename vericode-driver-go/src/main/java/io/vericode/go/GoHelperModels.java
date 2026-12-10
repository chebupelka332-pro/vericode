package io.vericode.go;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;

import java.util.List;

public final class GoHelperModels {

    private GoHelperModels() {
    }

    public record StubVariants(
            String packageName,
            String panicStubSource,
            String zeroReturnStubSource,
            String nilErrorStubSource
    ) {
    }

    public record MutantSite(
            String id,
            int line,
            String mutator,
            String description,
            boolean isErrorReturn
    ) {
    }

    public record MutantPlan(
            String packageName,
            String instrumentedSource,
            List<MutantSite> mutants
    ) {
        public MutantPlan {
            mutants = mutants == null ? List.of() : List.copyOf(mutants);
        }
    }

    record IndexRequest(
            String workspaceRoot,
            List<String> changedFiles,
            List<String> deletedRelativePaths
    ) {
    }

    record CheckPurityRequest(
            String workspaceRoot,
            String capsuleFile,
            PassportSpec spec,
            VericodeConfig config
    ) {
    }

    record CheckHarnessRequest(
            String checkFile,
            PassportSpec spec
    ) {
    }

    record CheckWiringRequest(
            String workspaceRoot,
            List<String> goFiles,
            PassportSpec spec
    ) {
    }

    record ResolveProtectedRequest(
            String workspaceRoot,
            String capsuleFile,
            PassportSpec spec
    ) {
    }

    record GenStubRequest(
            String capsuleFile,
            String entryMethod
    ) {
    }

    record GenMutantsRequest(
            String workspaceRoot,
            String capsuleFile,
            String entryMethod
    ) {
    }

    record ViolationsResponse(
            List<ViolationItem> violations
    ) {
        ViolationsResponse {
            violations = violations == null ? List.of() : List.copyOf(violations);
        }
    }

    record PathsResponse(
            List<String> paths
    ) {
        PathsResponse {
            paths = paths == null ? List.of() : List.copyOf(paths);
        }
    }
}
