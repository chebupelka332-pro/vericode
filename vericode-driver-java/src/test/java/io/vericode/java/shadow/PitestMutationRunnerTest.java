package io.vericode.java.shadow;

import io.vericode.java.classpath.BuildClasspathResolver;
import io.vericode.java.shadow.PitestMutationRunner.MutationResult;
import io.vericode.java.shadow.PitestMutationRunner.ProcessOutcome;
import io.vericode.java.shadow.ShadowJavaCompiler.CompileResult;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PitestMutationRunnerTest {

    @TempDir
    Path root;

    @Test
    void hungSubprocessHonorsTimeoutWithoutDeadlocking() {
        Instant start = Instant.now();
        ProcessOutcome outcome = PitestMutationRunner.executeProcess(
                root, List.of("sh", "-c", "echo starting && sleep 30"), 1);
        Duration elapsed = Duration.between(start, Instant.now());

        assertThat(outcome.exitCode()).isEqualTo(-1);
        assertThat(outcome.output()).contains("timed out");
        assertThat(elapsed).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void zeroMutantsGeneratedFailsMutationGateInsteadOfVacuousPass() throws IOException {
        Path capsule = root.resolve("src/main/java/com/acme/NoOpCapsule.java");
        Files.createDirectories(capsule.getParent());
        Files.writeString(capsule, """
                package com.acme;
                public class NoOpCapsule {
                    public void execute() { }
                }
                """, StandardCharsets.UTF_8);
        Path check = root.resolve(".vericode/harnesses/NoOpCheck.java");
        Files.createDirectories(check.getParent());
        Files.writeString(check, """
                package com.acme;
                import io.vericode.spi.ChecksRule;
                import org.junit.jupiter.api.Test;
                public class NoOpCheck {
                    @Test
                    @ChecksRule("R1")
                    void runs() {
                        new NoOpCapsule().execute();
                    }
                }
                """, StandardCharsets.UTF_8);

        ShadowJavaCompiler compiler = new ShadowJavaCompiler();
        Path shadowClasses = root.resolve(".vericode/cache/shadow-classes");
        CompileResult compiled = compiler.compileShadow(root, VericodeConfig.defaults(), check, shadowClasses);
        assertThat(compiled.success()).isTrue();

        PassportSpec spec = new PassportSpec(
                "NoOp",
                "com.acme.NoOpCapsule",
                "execute",
                "noop",
                new SignatureSpec("void", "void", "void", "void"),
                List.of(),
                List.of(new RuleDef("R1", "runs")),
                List.of()
        );

        PitestMutationRunner runner = new PitestMutationRunner(compiler, new BuildClasspathResolver());
        MutationResult result = runner.run(
                root,
                VericodeConfig.defaults(),
                spec,
                "com.acme.NoOpCheck",
                shadowClasses,
                compiled.classpath(),
                new VerificationConfig(List.of("src/main/java"), "src/test/java", 10, 0.85, true, false)
        );

        assertThat(result.passed()).isFalse();
        assertThat(result.mutantsTotal()).isZero();
        assertThat(result.violations()).extracting(ViolationItem::ruleId).contains("MUTATION_GATE");
    }

    @Test
    void deduplicateClasspathOrdersShadowThenSelfThenTargetClasspath() throws IOException {
        Path shadowDir = Files.createDirectories(root.resolve("shadow-classes"));
        Path selfJar = Files.createFile(root.resolve("vericode-all.jar"));
        Path oldJunitJar = Files.createFile(root.resolve("junit-platform-commons-1.8.2.jar"));
        Path targetClasses = Files.createDirectories(root.resolve("target-classes"));
        String selfCp = selfJar + File.pathSeparator + root.resolve("missing.jar");

        List<Path> ordered = PitestMutationRunner.deduplicateClasspath(
                shadowDir,
                selfCp,
                List.of(oldJunitJar, selfJar, targetClasses, shadowDir)
        );

        assertThat(ordered).containsExactly(
                shadowDir.toAbsolutePath().normalize(),
                selfJar.toAbsolutePath().normalize(),
                oldJunitJar.toAbsolutePath().normalize(),
                targetClasses.toAbsolutePath().normalize()
        );
    }
}
