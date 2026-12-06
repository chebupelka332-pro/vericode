package io.vericode.java.classpath;

import io.vericode.java.classpath.BuildClasspathResolver.CommandResult;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class BuildClasspathResolverTest {

    @TempDir
    Path root;

    @Test
    void mavenResultIsCachedAndInvalidatedByPomHash() throws IOException {
        Path jarA = Files.createFile(root.resolve("a.jar"));
        Path jarB = Files.createFile(root.resolve("b.jar"));
        Files.writeString(root.resolve("pom.xml"), "<project>v1</project>");
        AtomicInteger runs = new AtomicInteger();
        List<List<String>> commands = new ArrayList<>();
        BuildClasspathResolver resolver = new BuildClasspathResolver((dir, command) -> {
            runs.incrementAndGet();
            commands.add(command);
            String out = command.stream().filter(a -> a.startsWith("-Dmdep.outputFile=")).findFirst().orElseThrow()
                    .substring("-Dmdep.outputFile=".length());
            Files.writeString(Path.of(out), jarA + File.pathSeparator + jarB);
            return new CommandResult(0, "");
        });

        List<Path> first = resolver.resolveProjectClasspath(root);
        List<Path> second = resolver.resolveProjectClasspath(root);

        assertThat(first).containsExactly(jarA, jarB);
        assertThat(second).isEqualTo(first);
        assertThat(runs).hasValue(1);
        assertThat(commands.get(0)).contains("dependency:build-classpath");

        Files.writeString(root.resolve("pom.xml"), "<project>v2</project>");
        resolver.resolveProjectClasspath(root);
        assertThat(runs).hasValue(2);
    }

    @Test
    void gradleUsesGeneratedInitScriptAndCachesByBuildFileHash() throws IOException {
        Path jarOne = Files.createFile(root.resolve("one.jar"));
        Path jarTwo = Files.createFile(root.resolve("two.jar"));
        Files.writeString(root.resolve("build.gradle"), "plugins {}");
        AtomicInteger runs = new AtomicInteger();
        List<List<String>> commands = new ArrayList<>();
        BuildClasspathResolver resolver = new BuildClasspathResolver((dir, command) -> {
            runs.incrementAndGet();
            commands.add(command);
            return new CommandResult(0, "noise\nVC_CP=" + jarOne + "\nVC_CP=" + jarTwo + "\n");
        });

        List<Path> cp = resolver.resolveProjectClasspath(root);
        resolver.resolveProjectClasspath(root);

        assertThat(cp).containsExactly(jarOne, jarTwo);
        assertThat(runs).hasValue(1);
        assertThat(commands.get(0)).contains("--offline", "--init-script", "vericodePrintClasspath");
        Path initScript = root.resolve(".vericode/cache/extract-cp.init.gradle");
        assertThat(initScript).exists();
        String initContent = Files.readString(initScript);
        assertThat(initContent).contains("testCompileClasspath", "testRuntimeClasspath");

        Files.createDirectories(root.resolve("gradle"));
        Files.writeString(root.resolve("gradle/libs.versions.toml"), "[versions]");
        resolver.resolveProjectClasspath(root);
        assertThat(runs).hasValue(2);
    }

    @Test
    void gradleRetriesWithoutOfflineWhenOfflineFails() throws IOException {
        Path jarOne = Files.createFile(root.resolve("one.jar"));
        Files.writeString(root.resolve("build.gradle.kts"), "");
        AtomicInteger runs = new AtomicInteger();
        BuildClasspathResolver resolver = new BuildClasspathResolver((dir, command) -> {
            int attempt = runs.incrementAndGet();
            if (attempt == 1) {
                assertThat(command).contains("--offline");
                return new CommandResult(1, "");
            }
            assertThat(command).doesNotContain("--offline");
            return new CommandResult(0, "VC_CP=" + jarOne + "\n");
        });

        List<Path> cp = resolver.resolveProjectClasspath(root);
        assertThat(cp).containsExactly(jarOne);
        assertThat(runs).hasValue(2);
    }

    @Test
    void fallsBackToOutputDirectoryAndLibJarScanWhenToolIsMissing() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Files.createDirectories(root.resolve("target/classes"));
        Files.createDirectories(root.resolve("build/classes/java/main"));
        Files.createDirectories(root.resolve("lib"));
        Path libJar = Files.createFile(root.resolve("lib/local.jar"));
        BuildClasspathResolver resolver = new BuildClasspathResolver((dir, command) -> {
            throw new IOException("mvn not found");
        });

        List<Path> cp = resolver.resolveProjectClasspath(root);

        assertThat(cp).containsExactly(
                root.toAbsolutePath().normalize().resolve("target/classes"),
                root.toAbsolutePath().normalize().resolve("build/classes/java/main"),
                libJar.toAbsolutePath().normalize());
    }

    @Test
    void mapsTargetClassAndDiscoversProtectedSupportPaths() throws IOException {
        writeFile("src/main/java/com/acme/billing/Refund.java", "package com.acme.billing; class Refund {}");
        writeFile("src/main/java/com/acme/billing/RefundCmd.java", "package com.acme.billing; record RefundCmd() {}");
        writeFile("src/main/java/com/acme/billing/RefundReceipt.java", "package com.acme.billing; record RefundReceipt() {}");
        writeFile("src/main/java/com/acme/billing/RefundError.java", "package com.acme.billing; enum RefundError {}");
        writeFile("src/main/java/com/acme/billing/Result.java", "package com.acme.billing; interface Result {}");
        writeFile("src/main/java/com/acme/ports/LedgerPort.java", "package com.acme.ports; interface LedgerPort {}");
        writeFile("src/test/java/com/acme/billing/BillingServiceTest.java", "class BillingServiceTest {}");
        writeFile("src/test/java/com/acme/billing/LegacyTests.java", "class LegacyTests {}");
        writeFile("src/test/java/com/acme/billing/RefundCheck.java", "class RefundCheck {}");

        BuildClasspathResolver resolver = new BuildClasspathResolver();
        VericodeConfig config = VericodeConfig.defaults();

        assertThat(resolver.resolveTypeSourceFile(root, config, "com.acme.billing.Refund"))
                .contains(root.toAbsolutePath().normalize().resolve("src/main/java/com/acme/billing/Refund.java"));
        assertThat(resolver.resolveTypeSourceFile(root, config, "com.acme.billing.Refund.Inner"))
                .contains(root.toAbsolutePath().normalize().resolve("src/main/java/com/acme/billing/Refund.java"));
        assertThat(resolver.resolveTypeSourceFile(root, config, "com.acme.billing.Missing")).isEmpty();

        assertThat(resolver.targetClassToRelativeSourcePath(root, config, "com.acme.billing.Refund"))
                .isEqualTo("src/main/java/com/acme/billing/Refund.java");
        assertThat(resolver.targetClassToRelativeSourcePath(root, config, "com.acme.billing.Missing"))
                .isEqualTo("src/main/java/com/acme/billing/Missing.java");

        PassportSpec spec = new PassportSpec(
                "refund",
                "com.acme.billing.Refund",
                "execute",
                "intent",
                new SignatureSpec("RefundCmd", "RefundReceipt", "com.acme.billing.RefundError", "Result<RefundReceipt, RefundError>"),
                List.of(new EffectAllowance("com.acme.ports.LedgerPort", List.of("record"))),
                List.of(),
                List.of());

        assertThat(resolver.discoverProtectedSupportPaths(root, config, spec)).containsExactly(
                "src/main/java/com/acme/billing/RefundCmd.java",
                "src/main/java/com/acme/billing/RefundReceipt.java",
                "src/main/java/com/acme/billing/RefundError.java",
                "src/main/java/com/acme/billing/Result.java",
                "src/main/java/com/acme/ports/LedgerPort.java",
                "src/test/java/com/acme/billing/BillingServiceTest.java",
                "src/test/java/com/acme/billing/LegacyTests.java");
    }

    @Test
    void hungBuildToolKeepingStdoutOpenTimesOutAndFallsBack() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Path mvnw = root.resolve("mvnw");
        Files.writeString(mvnw, "#!/usr/bin/env bash\nsleep 10\n");
        mvnw.toFile().setExecutable(true);
        Files.createDirectories(root.resolve("target/classes"));

        BuildClasspathResolver resolver = new BuildClasspathResolver(1);
        List<Path> cp = resolver.resolveProjectClasspath(root);

        assertThat(cp).containsExactly(root.toAbsolutePath().normalize().resolve("target/classes"));
    }

    private void writeFile(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
