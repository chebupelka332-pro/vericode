package io.vericode.core;

import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import io.vericode.spi.model.GraphModels.SliceResult;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class VericodeEngineLifecycleTest {

    @TempDir
    Path tempDir;

    @Test
    void runsFullLifecycleWithTamperAutoRestoreEscalationUnlockAndVerifyAll() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("project"));
        Path vaultDir = Files.createDirectories(tempDir.resolve("vault"));

        Files.createDirectories(workspace.resolve(".git/info"));
        Files.writeString(workspace.resolve(".git/info/exclude"), "*.log\n");

        Path capsuleFile = workspace.resolve("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        Path portFile = workspace.resolve("src/main/java/com/acme/billing/OrderPort.java");
        Path pkgTestFile = workspace.resolve("src/test/java/com/acme/billing/ExistingBillingTest.java");
        Files.createDirectories(capsuleFile.getParent());
        Files.createDirectories(pkgTestFile.getParent());
        Files.writeString(capsuleFile, "package com.acme.billing; class RefundOrderCapsule {}");
        Files.writeString(portFile, "package com.acme.billing; interface OrderPort {}");
        String originalTestContent = "package com.acme.billing; class ExistingBillingTest {}";
        Files.writeString(pkgTestFile, originalTestContent);

        FakeDriver driver = new FakeDriver();
        VericodeEngine engine = new VericodeEngine(vaultDir, List.of(driver));

        VericodeConfig config = engine.initWorkspace(workspace, ProjectMode.SOLO);
        assertThat(config.mode()).isEqualTo(ProjectMode.SOLO);
        assertThat(Files.readString(workspace.resolve(".git/info/exclude"))).contains("/.vericode/");
        assertThat(Files.exists(workspace.resolve(".gitignore"))).isFalse();

        VericodeConfig idempotent = engine.initWorkspace(workspace, ProjectMode.SOLO);
        assertThat(idempotent).isEqualTo(config);
        long excludeOccurrences = Files.readAllLines(workspace.resolve(".git/info/exclude")).stream()
                .filter(l -> l.trim().equals("/.vericode/"))
                .count();
        assertThat(excludeOccurrences).isEqualTo(1);

        Path specFile = workspace.resolve(".vericode/specs/RefundOrder.yaml");
        Path checkFile = workspace.resolve(".vericode/harnesses/RefundOrderCheck.java");
        String originalSpecYaml = """
                capsule: RefundOrder
                targetClass: com.acme.billing.RefundOrderCapsule
                entryMethod: execute
                intent: Refund paid order safely
                effects:
                  - port: com.acme.billing.OrderPort
                    methods: [findById]
                rules:
                  - id: R1
                    text: Cash refund cannot exceed cash paid
                examples:
                  - id: EX1
                    description: Excess refund fails
                    given:
                      amount: 600
                    expect:
                      error: EXCEEDS_CASH
                """;
        Files.writeString(specFile, originalSpecYaml);
        Files.writeString(checkFile, "class RefundOrderCheck {}");

        SpecValidationResult lockResult = engine.lockSpec(workspace, "RefundOrder");
        assertThat(lockResult.status()).isEqualTo(VerifyStatus.PASSED);

        VericodeEngine.EngineStatus afterLock = engine.status(workspace);
        assertThat(afterLock.state().phase()).isEqualTo(TaskPhase.LOCKED_IMPL);
        assertThat(afterLock.state().previousPhase()).isEqualTo(TaskPhase.SPEC_DRAFT);
        assertThat(afterLock.state().targetClassFile())
                .isEqualTo("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        assertThat(afterLock.state().lockedPaths()).containsExactlyInAnyOrder(
                ".vericode/specs/RefundOrder.yaml",
                ".vericode/harnesses/RefundOrderCheck.java",
                "src/main/java/com/acme/billing/OrderPort.java",
                "src/test/java/com/acme/billing/ExistingBillingTest.java"
        );

        Files.writeString(pkgTestFile, "// agent tried to weaken existing test");
        VerificationReport tamperFail = engine.verify(workspace, "RefundOrder");
        assertThat(tamperFail.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(tamperFail.failedGate()).isEqualTo(VerifyGate.TAMPER_CHECK);
        assertThat(tamperFail.attempt()).isEqualTo(1);
        assertThat(tamperFail.restoredTamperedFiles())
                .containsExactly("src/test/java/com/acme/billing/ExistingBillingTest.java");
        assertThat(tamperFail.violations()).extracting(ViolationItem::ruleId)
                .contains("SPEC_TAMPERING_REVERTED");
        assertThat(Files.readString(pkgTestFile)).isEqualTo(originalTestContent);

        driver.failVerify = true;
        VerificationReport fail2 = engine.verify(workspace, "RefundOrder");
        assertThat(fail2.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(fail2.attempt()).isEqualTo(2);
        assertThat(engine.status(workspace).state().phase()).isEqualTo(TaskPhase.LOCKED_IMPL);

        VerificationReport fail3 = engine.verify(workspace, "RefundOrder");
        assertThat(fail3.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(fail3.attempt()).isEqualTo(3);
        TaskState escalated = engine.status(workspace).state();
        assertThat(escalated.phase()).isEqualTo(TaskPhase.AWAITING_HUMAN);
        assertThat(escalated.previousPhase()).isEqualTo(TaskPhase.LOCKED_IMPL);
        assertThat(escalated.awaitingReason()).isEqualTo("ESCALATED_MAX_ATTEMPTS");

        TaskState unlocked = engine.unlock(workspace, "RefundOrder");
        assertThat(unlocked.phase()).isEqualTo(TaskPhase.SPEC_DRAFT);
        assertThat(unlocked.attempt()).isZero();
        assertThat(unlocked.awaitingReason()).isNull();

        assertThat(engine.lockSpec(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        driver.failVerify = false;
        Files.writeString(capsuleFile, "package com.acme.billing; class RefundOrderCapsule { int ok = 1; }");
        VerificationReport passedVerify = engine.verify(workspace, "RefundOrder");
        assertThat(passedVerify.status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(engine.status(workspace).state().phase()).isEqualTo(TaskPhase.WIRING);

        Files.writeString(capsuleFile, "package com.acme.billing; class RefundOrderCapsule { int hacked = 1; }");
        WiringReport tamperedWiring = engine.wireCheck(workspace, "RefundOrder");
        assertThat(tamperedWiring.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(tamperedWiring.failedGate()).isEqualTo(VerifyGate.TAMPER_CHECK);
        assertThat(Files.readString(capsuleFile)).contains("int ok = 1;");

        WiringReport passedWiring = engine.wireCheck(workspace, "RefundOrder");
        assertThat(passedWiring.status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(passedWiring.evidenceCardMarkdown())
                .contains("RefundOrder")
                .contains("com.acme.billing.RefundOrderCapsule")
                .contains("Refund paid order safely")
                .contains("R1")
                .contains("1 / 1")
                .contains("500 tries")
                .contains("18 / 20")
                .contains("Host Unit Tests Run:** 4")
                .contains("OrderPort")
                .contains("Locked SHA-256 Digest");

        VericodeEngine.EngineStatus certifiedStatus = engine.status(workspace);
        assertThat(certifiedStatus.state().phase()).isEqualTo(TaskPhase.CERTIFIED);
        assertThat(certifiedStatus.certifiedCapsules()).isEqualTo(1);

        LocksRegistry locks = PassportYamlIO.jsonMapper().readValue(
                workspace.resolve(".vericode/locks.json").toFile(),
                LocksRegistry.class
        );
        LockedCapsuleEntry entry = locks.capsules().get("RefundOrder");
        assertThat(entry).isNotNull();
        assertThat(entry.targetClassFile()).isEqualTo("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        assertThat(entry.fileSha256()).containsKey("src/main/java/com/acme/billing/RefundOrderCapsule.java");

        Map<String, VerificationReport> allReports = engine.verifyAll(workspace);
        assertThat(allReports).containsKey("RefundOrder");
        assertThat(allReports.get("RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);

        TaskState reqUnlock = engine.requestUnlock(workspace, "RefundOrder", "Need new rule R2");
        assertThat(reqUnlock.phase()).isEqualTo(TaskPhase.AWAITING_HUMAN);
        assertThat(reqUnlock.previousPhase()).isEqualTo(TaskPhase.CERTIFIED);
        assertThat(reqUnlock.awaitingReason()).isEqualTo("Need new rule R2");

        VerificationReport blockedVerify = engine.verify(workspace, "RefundOrder");
        assertThat(blockedVerify.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(blockedVerify.violations()).extracting(ViolationItem::ruleId).contains("AWAITING_HUMAN");
    }

    @Test
    void protectsPreviouslyCertifiedCapsulesAndRejectsInvalidSpecWithoutLocking() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("multi-cap"));
        Path vaultDir = Files.createDirectories(tempDir.resolve("vault-multi"));
        FakeDriver driver = new FakeDriver();
        VericodeEngine engine = new VericodeEngine(vaultDir, List.of(driver));
        engine.initWorkspace(workspace, ProjectMode.SOLO);

        Path cap1File = workspace.resolve("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        Path portFile = workspace.resolve("src/main/java/com/acme/billing/OrderPort.java");
        Files.createDirectories(cap1File.getParent());
        Files.writeString(cap1File, "package com.acme.billing; class RefundOrderCapsule {}");
        Files.writeString(portFile, "package com.acme.billing; interface OrderPort {}");
        Files.writeString(workspace.resolve(".vericode/specs/RefundOrder.yaml"), """
                capsule: RefundOrder
                targetClass: com.acme.billing.RefundOrderCapsule
                entryMethod: execute
                rules:
                  - id: R1
                    text: Rule 1
                """);
        Files.writeString(workspace.resolve(".vericode/harnesses/RefundOrderCheck.java"), "class RefundOrderCheck {}");

        assertThat(engine.lockSpec(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(engine.verify(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(engine.wireCheck(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);

        Path cap2Spec = workspace.resolve(".vericode/specs/SecondCap.yaml");
        Path cap2Check = workspace.resolve(".vericode/harnesses/SecondCapCheck.java");
        Files.writeString(cap2Spec, """
                capsule: SecondCap
                targetClass: com.acme.billing.SecondCapCapsule
                entryMethod: execute
                rules:
                  - id: R1
                    text: Rule 1
                """);
        Files.writeString(cap2Check, "class SecondCapCheck {}");

        driver.failLock = true;
        SpecValidationResult failedLock = engine.lockSpec(workspace, "SecondCap");
        assertThat(failedLock.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(engine.status(workspace).state().phase()).isEqualTo(TaskPhase.CERTIFIED);

        driver.failLock = false;
        Path cap2File = workspace.resolve("src/main/java/com/acme/billing/SecondCapCapsule.java");
        Files.writeString(cap2File, "package com.acme.billing; class SecondCapCapsule {}");
        driver.overrideTargetFile = "src/main/java/com/acme/billing/SecondCapCapsule.java";
        assertThat(engine.lockSpec(workspace, "SecondCap").status()).isEqualTo(VerifyStatus.PASSED);

        Files.writeString(cap1File, "package com.acme.billing; class RefundOrderCapsule { int tampered = 1; }");
        VerificationReport crossTamper = engine.verify(workspace, "SecondCap");
        assertThat(crossTamper.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(crossTamper.failedGate()).isEqualTo(VerifyGate.TAMPER_CHECK);
        assertThat(crossTamper.restoredTamperedFiles())
                .containsExactly("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        assertThat(Files.readString(cap1File)).isEqualTo("package com.acme.billing; class RefundOrderCapsule {}");
    }

    @Test
    void enforcesPhaseAndCapsuleGuardsAndVerifiesCiCheckoutWithoutLocalVault() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("guards-repo"));
        Path vaultDir = Files.createDirectories(tempDir.resolve("vault-guards"));
        FakeDriver driver = new FakeDriver();
        VericodeEngine engine = new VericodeEngine(vaultDir, List.of(driver));
        engine.initWorkspace(workspace, ProjectMode.TEAM);

        Path capFile = workspace.resolve("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        Path portFile = workspace.resolve("src/main/java/com/acme/billing/OrderPort.java");
        Files.createDirectories(capFile.getParent());
        Files.writeString(capFile, "package com.acme.billing; class RefundOrderCapsule {}");
        Files.writeString(portFile, "package com.acme.billing; interface OrderPort {}");
        Files.writeString(workspace.resolve(".vericode/specs/RefundOrder.yaml"), """
                capsule: RefundOrder
                targetClass: com.acme.billing.RefundOrderCapsule
                entryMethod: execute
                rules:
                  - id: R1
                    text: Rule 1
                """);
        Files.writeString(workspace.resolve(".vericode/harnesses/RefundOrderCheck.java"), "class RefundOrderCheck {}");

        assertThat(engine.verify(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(engine.wireCheck(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(engine.status(workspace).state().phase()).isEqualTo(TaskPhase.IDLE);

        VericodeEngine noDriverEngine = new VericodeEngine(vaultDir, List.of());
        assertThat(noDriverEngine.verifyAll(workspace)).isEmpty();

        assertThat(engine.lockSpec(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        SpecValidationResult relockWhileLocked = engine.lockSpec(workspace, "RefundOrder");
        assertThat(relockWhileLocked.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(relockWhileLocked.failedGate()).isEqualTo(VerifyGate.TAMPER_CHECK);
        assertThat(relockWhileLocked.violations()).extracting(ViolationItem::ruleId).contains("ALREADY_LOCKED");

        assertThat(engine.verify(workspace, "WrongCapsule").status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(engine.wireCheck(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(engine.status(workspace).state().phase()).isEqualTo(TaskPhase.LOCKED_IMPL);

        assertThat(engine.verify(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(engine.wireCheck(workspace, "WrongCapsule").status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(engine.status(workspace).state().phase()).isEqualTo(TaskPhase.WIRING);
        assertThat(engine.wireCheck(workspace, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        SpecValidationResult relockCertified = engine.lockSpec(workspace, "RefundOrder");
        assertThat(relockCertified.status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(relockCertified.failedGate()).isEqualTo(VerifyGate.TAMPER_CHECK);
        assertThat(relockCertified.violations()).extracting(ViolationItem::ruleId).contains("ALREADY_LOCKED");

        Path freshCiVault = Files.createDirectories(tempDir.resolve("ci-empty-vault"));
        VericodeEngine ciEngine = new VericodeEngine(freshCiVault, List.of(driver));
        Map<String, VerificationReport> cleanCi = ciEngine.verifyAll(workspace);
        assertThat(cleanCi.get("RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);

        Files.writeString(capFile, "package com.acme.billing; class RefundOrderCapsule { int drift = 1; }");
        Map<String, VerificationReport> tamperedCi = ciEngine.verifyAll(workspace);
        assertThat(tamperedCi.get("RefundOrder").status()).isEqualTo(VerifyStatus.FAILED);
        assertThat(tamperedCi.get("RefundOrder").failedGate()).isEqualTo(VerifyGate.TAMPER_CHECK);
        assertThat(tamperedCi.get("RefundOrder").restoredTamperedFiles()).isEmpty();
    }

    @Test
    void supportsTeamModeGitignoreAndGitWorktreeExclude() throws IOException {
        Path vaultDir = Files.createDirectories(tempDir.resolve("vault"));
        VericodeEngine engine = new VericodeEngine(vaultDir, List.of(new FakeDriver()));

        Path mainRepoGit = Files.createDirectories(tempDir.resolve("main-repo/.git/info"));
        Path worktreeGitDir = Files.createDirectories(tempDir.resolve("main-repo/.git/worktrees/wt1"));
        Files.writeString(worktreeGitDir.resolve("commondir"), "../..\n");
        Path worktreeRoot = Files.createDirectories(tempDir.resolve("wt1"));
        Files.writeString(worktreeRoot.resolve(".git"), "gitdir: " + worktreeGitDir.toAbsolutePath() + "\n");

        engine.initWorkspace(worktreeRoot, ProjectMode.SOLO);
        assertThat(Files.readString(mainRepoGit.resolve("exclude"))).contains("/.vericode/");

        Path teamWorkspace = Files.createDirectories(tempDir.resolve("team-repo"));
        engine.initWorkspace(teamWorkspace, ProjectMode.TEAM);
        String vericodeGitignore = Files.readString(teamWorkspace.resolve(".vericode/.gitignore"));
        assertThat(vericodeGitignore).contains("/index.db", "/index.db-*", "/cache/", "/state.json");
        assertThat(vericodeGitignore).doesNotContain("config.json", "locks.json", "specs", "harnesses");
    }

    @Test
    void umbrellaStatusSliceLifecycleAutoRoutingAndActiveWorkspacesRegistry() throws IOException {
        Path umbrella = Files.createDirectories(tempDir.resolve("shift-app"));
        Path profileService = Files.createDirectories(umbrella.resolve("shift-profile/service"));
        Path authRepo = Files.createDirectories(umbrella.resolve("shift-auth"));
        Files.writeString(profileService.resolve("build.gradle"), "plugins { id 'java' }\n");
        Files.writeString(authRepo.resolve("pom.xml"), "<project/>\n");

        Path capsuleFile = profileService.resolve("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        Path portFile = profileService.resolve("src/main/java/com/acme/billing/OrderPort.java");
        Files.createDirectories(capsuleFile.getParent());
        Files.writeString(capsuleFile, "package com.acme.billing; class RefundOrderCapsule {}");
        Files.writeString(portFile, "package com.acme.billing; interface OrderPort {}");

        Path authFile = authRepo.resolve("src/main/java/com/acme/auth/AuthService.java");
        Files.createDirectories(authFile.getParent());
        Files.writeString(authFile, "package com.acme.auth; class AuthService {}");

        Path vaultDir = Files.createDirectories(tempDir.resolve("vault-umbrella"));
        FakeDriver driver = new FakeDriver();
        driver.markerSupportedOnly = true;
        VericodeEngine engine = new VericodeEngine(vaultDir, List.of(driver));

        VericodeEngine.EngineStatus umbrellaStatus = engine.status(umbrella);
        assertThat(umbrellaStatus.driverId()).isNull();
        assertThat(umbrellaStatus.discoveredWorkspaces())
                .containsExactly("shift-auth", "shift-profile/service");
        assertThat(Files.exists(umbrella.resolve(".vericode"))).isFalse();

        SliceResult multiSlice = engine.slice(umbrella, "Capsule", 2, 2500);
        assertThat(Files.exists(umbrella.resolve(".vericode"))).isFalse();
        assertThat(Files.exists(profileService.resolve(".vericode/index.db"))).isTrue();
        assertThat(Files.exists(authRepo.resolve(".vericode/index.db"))).isTrue();
        assertThat(multiSlice.formattedContext())
                .contains("[workspace: shift-auth]")
                .contains("[workspace: shift-profile/service]")
                .contains("workspaceRoot");

        SliceResult targetedByQuery = engine.slice(umbrella, "shift-auth", 2, 2500);
        assertThat(targetedByQuery.formattedContext())
                .contains("[workspace: shift-auth]")
                .doesNotContain("[workspace: shift-profile/service]");

        Path emptyDir = Files.createDirectories(tempDir.resolve("empty-home"));
        SliceResult emptySlice = engine.slice(emptyDir, "Anything", 2, 2500);
        assertThat(Files.exists(emptyDir.resolve(".vericode"))).isFalse();
        assertThat(emptySlice.totalGraphNodes()).isZero();
        assertThat(emptySlice.formattedContext()).contains("No supported workspace found under");

        Files.createDirectories(profileService.resolve(".vericode/specs"));
        Files.createDirectories(profileService.resolve(".vericode/harnesses"));
        Files.writeString(profileService.resolve(".vericode/specs/RefundOrder.yaml"), """
                capsule: RefundOrder
                targetClass: com.acme.billing.RefundOrderCapsule
                entryMethod: execute
                rules:
                  - id: R1
                    text: Rule 1
                """);
        Files.writeString(profileService.resolve(".vericode/harnesses/RefundOrderCheck.java"),
                "class RefundOrderCheck {}");

        SpecValidationResult lockResult = engine.lockSpec(umbrella, "RefundOrder");
        assertThat(lockResult.status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(Files.exists(umbrella.resolve(".vericode"))).isFalse();
        assertThat(engine.status(profileService).state().phase()).isEqualTo(TaskPhase.LOCKED_IMPL);

        Path registryPath = vaultDir.resolve("active-workspaces.json");
        String realProfilePath = profileService.toRealPath().toString();
        assertThat(readRegistry(registryPath)).containsEntry(realProfilePath, "LOCKED_IMPL");

        VerificationReport verifyResult = engine.verify(umbrella, "RefundOrder");
        assertThat(verifyResult.status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(readRegistry(registryPath)).containsEntry(realProfilePath, "WIRING");

        WiringReport wireResult = engine.wireCheck(umbrella, "RefundOrder");
        assertThat(wireResult.status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(readRegistry(registryPath)).doesNotContainKey(realProfilePath);

        TaskState reqUnlock = engine.requestUnlock(umbrella, "RefundOrder", "Update rule");
        assertThat(reqUnlock.phase()).isEqualTo(TaskPhase.AWAITING_HUMAN);
        assertThat(readRegistry(registryPath)).containsEntry(realProfilePath, "AWAITING_HUMAN");

        TaskState unlocked = engine.unlock(umbrella, "RefundOrder");
        assertThat(unlocked.phase()).isEqualTo(TaskPhase.SPEC_DRAFT);
        assertThat(readRegistry(registryPath)).containsEntry(realProfilePath, "SPEC_DRAFT");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.lockSpec(umbrella, "MissingCapsule"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(profileService.toString())
                .hasMessageContaining(authRepo.toString());

        Path singleUmbrella = Files.createDirectories(tempDir.resolve("single-umbrella"));
        Path onlyChild = Files.createDirectories(singleUmbrella.resolve("only-service"));
        Files.writeString(onlyChild.resolve("pom.xml"), "<project/>\n");
        Path onlyFile = onlyChild.resolve("src/main/java/com/acme/OnlyService.java");
        Files.createDirectories(onlyFile.getParent());
        Files.writeString(onlyFile, "package com.acme; class OnlyService {}");

        SliceResult singleAutoSlice = engine.slice(singleUmbrella, "OnlyService", 2, 2500);
        assertThat(Files.exists(singleUmbrella.resolve(".vericode"))).isFalse();
        assertThat(Files.exists(onlyChild.resolve(".vericode/index.db"))).isTrue();
        assertThat(singleAutoSlice.formattedContext()).contains("OnlyService");
    }

    @Test
    void discoversDepth4HomeProjectsAndRoutesDeepWorkspacesViaActiveRegistry() throws IOException {
        Path fakeHome = Files.createDirectories(tempDir.resolve("home"));
        Path downloadsNoise = Files.createDirectories(fakeHome.resolve("Downloads/archive/pom-fake"));
        Files.writeString(downloadsNoise.resolve("pom.xml"), "<project/>\n");
        Files.createDirectories(fakeHome.resolve("Documents/notes"));
        Files.createDirectories(fakeHome.resolve("Desktop/tmp"));

        Path depth4Service = Files.createDirectories(fakeHome.resolve("Source/shift-app/shift-profile/service"));
        Files.writeString(depth4Service.resolve("build.gradle"), "plugins { id 'java' }\n");

        Path vaultDir = Files.createDirectories(tempDir.resolve("vault-depth"));
        FakeDriver driver = new FakeDriver();
        driver.markerSupportedOnly = true;
        VericodeEngine engine = new VericodeEngine(vaultDir, List.of(driver));

        VericodeEngine.EngineStatus homeStatus = engine.status(fakeHome);
        assertThat(homeStatus.driverId()).isNull();
        assertThat(homeStatus.discoveredWorkspaces())
                .containsExactly("Source/shift-app/shift-profile/service");

        Path deepService = Files.createDirectories(fakeHome.resolve("org/team/group/area/sub/deep-service"));
        Files.writeString(deepService.resolve("pom.xml"), "<project/>\n");
        Path deepCap = deepService.resolve("src/main/java/com/acme/billing/RefundOrderCapsule.java");
        Path deepPort = deepService.resolve("src/main/java/com/acme/billing/OrderPort.java");
        Files.createDirectories(deepCap.getParent());
        Files.writeString(deepCap, "package com.acme.billing; class RefundOrderCapsule {}");
        Files.writeString(deepPort, "package com.acme.billing; interface OrderPort {}");
        Files.createDirectories(deepService.resolve(".vericode/specs"));
        Files.createDirectories(deepService.resolve(".vericode/harnesses"));
        Files.writeString(deepService.resolve(".vericode/specs/RefundOrder.yaml"), """
                capsule: RefundOrder
                targetClass: com.acme.billing.RefundOrderCapsule
                entryMethod: execute
                rules:
                  - id: R1
                    text: Rule 1
                """);
        Files.writeString(deepService.resolve(".vericode/harnesses/RefundOrderCheck.java"),
                "class RefundOrderCheck {}");

        assertThat(engine.discoverChildWorkspaces(fakeHome)).doesNotContain(deepService);
        assertThat(engine.lockSpec(deepService, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(engine.verify(fakeHome, "RefundOrder").status()).isEqualTo(VerifyStatus.PASSED);
        assertThat(engine.status(deepService).state().phase()).isEqualTo(TaskPhase.WIRING);
        assertThat(engine.requestUnlock(fakeHome, "RefundOrder", "Update rule").phase())
                .isEqualTo(TaskPhase.AWAITING_HUMAN);
        assertThat(engine.unlock(fakeHome, "RefundOrder").phase()).isEqualTo(TaskPhase.SPEC_DRAFT);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> readRegistry(Path registryPath) throws IOException {
        return PassportYamlIO.jsonMapper().readValue(registryPath.toFile(), Map.class);
    }

    private static final class FakeDriver implements LanguageDriver {
        boolean failVerify;
        boolean failLock;
        boolean markerSupportedOnly;
        String overrideTargetFile;

        @Override
        public String languageId() {
            return "java";
        }

        @Override
        public boolean supportsWorkspace(Path workspaceRoot) {
            if (!markerSupportedOnly) {
                return true;
            }
            return workspaceRoot != null && (Files.isRegularFile(workspaceRoot.resolve("pom.xml"))
                    || Files.isRegularFile(workspaceRoot.resolve("build.gradle")));
        }

        @Override
        public List<Path> discoverSourceFiles(Path workspaceRoot, VericodeConfig config) {
            if (!markerSupportedOnly) {
                return List.of();
            }
            Path srcRoot = workspaceRoot.resolve("src/main/java");
            if (!Files.isDirectory(srcRoot)) {
                return List.of();
            }
            try (var walk = Files.walk(srcRoot)) {
                return walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .toList();
            } catch (IOException e) {
                return List.of();
            }
        }

        @Override
        public GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths) {
            if (!markerSupportedOnly) {
                return new GraphDelta(List.of(), List.of());
            }
            List<IndexedFileDelta> deltas = new java.util.ArrayList<>();
            for (Path file : changedFiles) {
                String rel = workspaceRoot.toAbsolutePath().normalize()
                        .relativize(file.toAbsolutePath().normalize())
                        .toString()
                        .replace('\\', '/');
                String simple = file.getFileName().toString().replace(".java", "");
                deltas.add(new IndexedFileDelta(
                        rel,
                        "sha-" + simple,
                        List.of(new GraphNode(simple, NodeKind.CLASS, simple, rel, 1, 1, "class " + simple, Map.of())),
                        List.of()
                ));
            }
            return new GraphDelta(deltas, deletedRelativePaths == null ? List.of() : deletedRelativePaths);
        }

        @Override
        public SpecValidationResult validateAndCompileSpec(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile) {
            if (failLock) {
                return new SpecValidationResult(
                        VerifyStatus.FAILED,
                        VerifyGate.STUB_FAILURE_GATE,
                        null,
                        List.of(),
                        List.of(new ViolationItem("STUB_PASS", "Vacuous harness", checkSourceFile.toString(), 1, Map.of(), "Add assertion"))
                );
            }
            String targetFile = overrideTargetFile != null
                    ? overrideTargetFile
                    : "src/main/java/com/acme/billing/RefundOrderCapsule.java";
            return new SpecValidationResult(
                    VerifyStatus.PASSED,
                    null,
                    targetFile,
                    List.of(
                            "src/main/java/com/acme/billing/OrderPort.java",
                            targetFile
                    ),
                    List.of()
            );
        }

        @Override
        public VerificationReport runVerification(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile, VerificationConfig verifyConfig) {
            if (failVerify) {
                return new VerificationReport(
                        VerifyStatus.FAILED, 0, config.maxVerifyAttempts(), VerifyGate.CONTRACT_PBT,
                        0, 0, 100, 0, 0,
                        List.of(new ViolationItem("R1", "Failed rule", "RefundOrderCapsule.java", 10, Map.of(), "fix")),
                        List.of()
                );
            }
            return new VerificationReport(
                    VerifyStatus.PASSED, 0, config.maxVerifyAttempts(), null,
                    1, 1, 500, 20, 18,
                    List.of(), List.of()
            );
        }

        @Override
        public WiringReport runWiringCheck(Path workspaceRoot, VericodeConfig config, PassportSpec spec, VerificationConfig verifyConfig) {
            return new WiringReport(VerifyStatus.PASSED, null, 4, List.of(), List.of(), null);
        }
    }
}
