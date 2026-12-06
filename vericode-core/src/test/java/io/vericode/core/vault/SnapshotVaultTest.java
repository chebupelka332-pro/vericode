package io.vericode.core.vault;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotVaultTest {

    @TempDir
    Path tempDir;

    @Test
    void snapshotsVerifiesAndAutoRestoresTamperedAndDeletedFiles() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
        Path vaultDir = Files.createDirectories(tempDir.resolve("vault"));
        SnapshotVault vault = new SnapshotVault(vaultDir);

        Path specFile = workspace.resolve(".vericode/specs/RefundOrder.yaml");
        Path harnessFile = workspace.resolve(".vericode/harnesses/RefundOrderCheck.java");
        Files.createDirectories(specFile.getParent());
        Files.createDirectories(harnessFile.getParent());

        byte[] originalSpec = "capsule: RefundOrder\nrules:\n  - id: R1\n    text: valid\n".getBytes(StandardCharsets.UTF_8);
        byte[] originalHarness = "class RefundOrderCheck {}\n".getBytes(StandardCharsets.UTF_8);
        Files.write(specFile, originalSpec);
        Files.write(harnessFile, originalHarness);

        Map<String, String> hashes = vault.snapshotFiles(
                workspace,
                "RefundOrder",
                List.of(".vericode/specs/RefundOrder.yaml", "./.vericode/harnesses/RefundOrderCheck.java")
        );

        assertThat(hashes).containsOnlyKeys(
                ".vericode/specs/RefundOrder.yaml",
                ".vericode/harnesses/RefundOrderCheck.java"
        );
        assertThat(vault.verifyAndRestore(workspace, "RefundOrder", hashes)).isEmpty();

        Files.writeString(specFile, "capsule: RefundOrder\n# tampered\n");
        Files.delete(harnessFile);

        List<String> restored = vault.verifyAndRestore(workspace, "RefundOrder", hashes);
        assertThat(restored).containsExactlyInAnyOrder(
                ".vericode/specs/RefundOrder.yaml",
                ".vericode/harnesses/RefundOrderCheck.java"
        );
        assertThat(Files.readAllBytes(specFile)).isEqualTo(originalSpec);
        assertThat(Files.readAllBytes(harnessFile)).isEqualTo(originalHarness);
        assertThat(vault.verifyAndRestore(workspace, "RefundOrder", hashes)).isEmpty();
    }

    @Test
    void rejectsPathTraversalAndSymlinkEscapesOutsideWorkspace() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "secret");
        Path vaultDir = Files.createDirectories(tempDir.resolve("vault"));
        SnapshotVault vault = new SnapshotVault(vaultDir);

        assertThatThrownBy(() -> vault.snapshotFiles(workspace, "Cap", List.of("../outside/secret.txt")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> vault.snapshotFiles(workspace, "Cap", List.of("src/../../outside/secret.txt")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> vault.snapshotFiles(workspace, "Cap", List.of(secret.toAbsolutePath().toString())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> vault.snapshotFiles(workspace, "../bad", List.of("a.txt")))
                .isInstanceOf(IllegalArgumentException.class);

        Path symlink = workspace.resolve("escape.txt");
        Files.createSymbolicLink(symlink, secret);
        assertThatThrownBy(() -> vault.snapshotFiles(workspace, "Cap", List.of("escape.txt")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void replacesTamperedSymlinkAndDirectoryWithOriginalVaultBytes() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("ws-tamper"));
        Path outside = Files.createDirectories(tempDir.resolve("outside-tamper"));
        Path outsideTarget = outside.resolve("outside.txt");
        Files.writeString(outsideTarget, "DO_NOT_OVERWRITE");

        Path vaultDir = Files.createDirectories(tempDir.resolve("vault-tamper"));
        SnapshotVault vault = new SnapshotVault(vaultDir);

        Path specFile = workspace.resolve(".vericode/specs/Cap.yaml");
        Path harnessFile = workspace.resolve(".vericode/harnesses/CapCheck.java");
        Files.createDirectories(specFile.getParent());
        Files.createDirectories(harnessFile.getParent());
        byte[] specBytes = "capsule: Cap\n".getBytes(StandardCharsets.UTF_8);
        byte[] harnessBytes = "class CapCheck {}\n".getBytes(StandardCharsets.UTF_8);
        Files.write(specFile, specBytes);
        Files.write(harnessFile, harnessBytes);

        Map<String, String> hashes = vault.snapshotFiles(
                workspace,
                "Cap",
                List.of(".vericode/specs/Cap.yaml", ".vericode/harnesses/CapCheck.java")
        );

        Files.delete(specFile);
        Files.createSymbolicLink(specFile, outsideTarget);
        Files.delete(harnessFile);
        Files.createDirectories(harnessFile.resolve("nested"));
        Files.writeString(harnessFile.resolve("nested/junk.txt"), "junk");

        List<String> restored = vault.verifyAndRestore(workspace, "Cap", hashes);
        assertThat(restored).containsExactlyInAnyOrder(
                ".vericode/specs/Cap.yaml",
                ".vericode/harnesses/CapCheck.java"
        );
        assertThat(Files.isSymbolicLink(specFile)).isFalse();
        assertThat(Files.isRegularFile(harnessFile)).isTrue();
        assertThat(Files.readAllBytes(specFile)).isEqualTo(specBytes);
        assertThat(Files.readAllBytes(harnessFile)).isEqualTo(harnessBytes);
        assertThat(Files.readString(outsideTarget)).isEqualTo("DO_NOT_OVERWRITE");
    }
}
