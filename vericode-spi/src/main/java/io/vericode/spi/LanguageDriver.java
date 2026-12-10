package io.vericode.spi;

import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.WiringReport;

import java.nio.file.Path;
import java.util.List;

public interface LanguageDriver {
    String languageId();

    boolean supportsWorkspace(Path workspaceRoot);

    List<Path> discoverSourceFiles(Path workspaceRoot, VericodeConfig config);

    GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths);

    SpecValidationResult validateAndCompileSpec(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile);

    VerificationReport runVerification(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile, VerificationConfig verifyConfig);

    WiringReport runWiringCheck(Path workspaceRoot, VericodeConfig config, PassportSpec spec, VerificationConfig verifyConfig);

    default String harnessRelativePath(String capsuleId) {
        return ".vericode/harnesses/" + capsuleId + "Check.java";
    }

    default VericodeConfig defaultConfig(ProjectMode mode) {
        VericodeConfig d = VericodeConfig.defaults();
        return new VericodeConfig(mode != null ? mode : d.mode(), d.sourceRoots(), d.testSourceRoot(),
                d.maxVerifyAttempts(), d.idleEditMaxLines(), d.blockIdleBranching(),
                d.allowBoundaryNullable(), d.mutationThreshold(), d.exportJUnitTests());
    }

    default int workspacePriority(Path workspaceRoot) {
        return supportsWorkspace(workspaceRoot) ? 50 : 0;
    }
}
