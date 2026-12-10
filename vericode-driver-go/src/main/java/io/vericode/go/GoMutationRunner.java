package io.vericode.go;

import io.vericode.go.GoHelperModels.MutantPlan;
import io.vericode.go.GoHelperModels.MutantSite;
import io.vericode.go.GoOverlayTestRunner.CompileResult;
import io.vericode.go.GoOverlayTestRunner.ProcessOutcome;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class GoMutationRunner {

    private static final double DEFAULT_THRESHOLD = 0.85;
    private static final int MUTATION_PBT_TRIES = 50;
    private static final long MUTANT_TIMEOUT_SECONDS = 5;

    private final GoToolchainEnv toolchainEnv;
    private final GoHelperLauncher helperLauncher;
    private final GoOverlayTestRunner overlayRunner;

    public GoMutationRunner(
            GoToolchainEnv toolchainEnv,
            GoHelperLauncher helperLauncher,
            GoOverlayTestRunner overlayRunner
    ) {
        this.toolchainEnv = Objects.requireNonNull(toolchainEnv, "toolchainEnv must not be null");
        this.helperLauncher = Objects.requireNonNull(helperLauncher, "helperLauncher must not be null");
        this.overlayRunner = Objects.requireNonNull(overlayRunner, "overlayRunner must not be null");
    }

    public record MutationResult(
            boolean passed,
            int mutantsTotal,
            int mutantsKilled,
            List<ViolationItem> violations
    ) {
    }

    public MutationResult run(
            Path workspaceRoot,
            VericodeConfig config,
            PassportSpec spec,
            Path capsuleFile,
            Path checkSourceFile,
            VerificationConfig verifyConfig
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Objects.requireNonNull(checkSourceFile, "checkSourceFile must not be null");

        Path realWorkspace = GoOverlayTestRunner.toRealPathOrNormalized(workspaceRoot);
        Path realCapsuleFile = GoOverlayTestRunner.toRealPathOrNormalized(capsuleFile);
        Path realCheckFile = GoOverlayTestRunner.toRealPathOrNormalized(checkSourceFile);
        Path realPkgDir = GoOverlayTestRunner.toRealPathOrNormalized(realCapsuleFile.getParent());
        String targetRel = GoOverlayTestRunner.toRelativeSlash(realWorkspace, realCapsuleFile);

        MutantPlan plan = helperLauncher.generateSwitchMutants(realWorkspace, realCapsuleFile, spec.entryMethod());
        List<MutantSite> sites = plan.mutants();
        if (sites.isEmpty()) {
            return new MutationResult(false, 0, 0, List.of(new ViolationItem(
                    "NO_MUTATIONS_GENERATED",
                    "No mutations generated for " + targetRel,
                    targetRel,
                    1,
                    Map.of("mutantsTotal", 0),
                    "Ensure target capsule functions contain executable branches or expressions."
            )));
        }

        CompileResult compileResult = overlayRunner.compile(
                realWorkspace,
                spec.capsule(),
                realCapsuleFile,
                realCheckFile,
                plan.instrumentedSource(),
                "mut.test"
        );
        if (!compileResult.success()) {
            return new MutationResult(false, 0, 0, compileResult.violations());
        }

        Map<String, String> baseEnv = new LinkedHashMap<>(toolchainEnv.buildGoEnv(realWorkspace));
        baseEnv.put("VERICODE_PBT_TRIES", String.valueOf(MUTATION_PBT_TRIES));

        int total = sites.size();
        int killed = 0;
        boolean hasErrorReturnSurvivor = false;
        List<ViolationItem> survivingViolations = new ArrayList<>();
        List<String> cmd = List.of(compileResult.binaryPath().toString());

        for (MutantSite site : sites) {
            Map<String, String> env = new LinkedHashMap<>(baseEnv);
            env.put("VERICODE_MUTANT_ID", site.id());

            ProcessOutcome outcome = GoOverlayTestRunner.executeProcess(
                    realPkgDir,
                    cmd,
                    env,
                    MUTANT_TIMEOUT_SECONDS,
                    false
            );

            if (outcome.timedOut() || outcome.exitCode() != 0) {
                killed++;
            } else {
                if (site.isErrorReturn()) {
                    hasErrorReturnSurvivor = true;
                }
                Map<String, Object> counterexample = new LinkedHashMap<>();
                counterexample.put("mutantId", site.id());
                counterexample.put("mutator", site.mutator());
                counterexample.put("description", site.description());
                counterexample.put("isErrorReturn", site.isErrorReturn());

                String hint = "Line " + site.line() + ": " + site.description() + " (" + site.mutator()
                        + ") survived without failing any contract check; add or strengthen a rule check.";
                survivingViolations.add(new ViolationItem(
                        "MUTATION_SURVIVED",
                        "Surviving mutant (" + site.mutator() + "): " + site.description(),
                        targetRel,
                        site.line(),
                        counterexample,
                        hint
                ));
            }
        }

        double threshold = resolveThreshold(config, verifyConfig);
        double killRatio = (double) killed / total;
        boolean passed = killRatio >= threshold && !hasErrorReturnSurvivor;
        if (passed) {
            return new MutationResult(true, total, killed, List.of());
        }
        survivingViolations.sort(Comparator.comparingInt(ViolationItem::line));
        return new MutationResult(false, total, killed, List.copyOf(survivingViolations));
    }

    private static double resolveThreshold(VericodeConfig config, VerificationConfig verifyConfig) {
        if (verifyConfig != null && verifyConfig.mutationThreshold() > 0) {
            return verifyConfig.mutationThreshold();
        }
        if (config != null && config.mutationThreshold() > 0) {
            return config.mutationThreshold();
        }
        return DEFAULT_THRESHOLD;
    }
}
