package io.vericode.core;

import io.vericode.core.workspace.ProjectWorkspaceManager;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.WiringReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiLanguageCoreTest {

    @TempDir
    Path tmp;

    private static final class StubDriver implements LanguageDriver {
        private final String id;
        private final int priority;

        StubDriver(String id, int priority) {
            this.id = id;
            this.priority = priority;
        }

        @Override public String languageId() { return id; }
        @Override public boolean supportsWorkspace(Path root) { return true; }
        @Override public int workspacePriority(Path root) { return priority; }
        @Override public String harnessRelativePath(String capsuleId) { return ".vericode/harnesses/" + capsuleId + "_check.go"; }
        @Override public VericodeConfig defaultConfig(ProjectMode mode) {
            return new VericodeConfig(mode, List.of("."), ".", 3, 20, true, true, 0.85, false);
        }
        @Override public List<Path> discoverSourceFiles(Path root, VericodeConfig config) { return List.of(); }
        @Override public GraphDelta indexFiles(Path root, List<Path> changed, List<String> deleted) { return null; }
        @Override public SpecValidationResult validateAndCompileSpec(Path root, VericodeConfig c, PassportSpec s, Path f) { return null; }
        @Override public VerificationReport runVerification(Path root, VericodeConfig c, PassportSpec s, Path f, VerificationConfig v) { return null; }
        @Override public WiringReport runWiringCheck(Path root, VericodeConfig c, PassportSpec s, VerificationConfig v) { return null; }
    }

    @Test
    void initWorkspaceUsesDriverDefaultConfig() {
        VericodeEngine engine = new VericodeEngine(tmp.resolve("vault"), List.of(new StubDriver("go", 50)));
        VericodeConfig config = engine.initWorkspace(tmp, ProjectMode.SOLO);
        assertEquals(List.of("."), config.sourceRoots());
        assertEquals(".", config.testSourceRoot());
    }

    @Test
    void harnessFileUsesDriverPath() {
        Path file = new ProjectWorkspaceManager().harnessFile(tmp, new StubDriver("go", 50), "Refund");
        assertEquals(tmp.resolve(".vericode/harnesses/Refund_check.go"), file);
    }

    @Test
    void highestPriorityDriverWins() {
        VericodeEngine engine = new VericodeEngine(tmp.resolve("vault"),
                List.of(new StubDriver("java", 10), new StubDriver("go", 50)));
        assertEquals("go", engine.status(tmp).driverId());
    }

    @Test
    void goDirectoryUnderUmbrellaIsDiscovered() throws IOException {
        Path svc = tmp.resolve("go/svc");
        Files.createDirectories(svc);
        Files.writeString(svc.resolve("go.mod"), "module x\n");
        VericodeEngine engine = new VericodeEngine(tmp.resolve("vault"), List.of(new LanguageDriver() {
            @Override public String languageId() { return "go"; }
            @Override public boolean supportsWorkspace(Path root) { return Files.isRegularFile(root.resolve("go.mod")); }
            @Override public List<Path> discoverSourceFiles(Path root, VericodeConfig config) { return List.of(); }
            @Override public GraphDelta indexFiles(Path root, List<Path> changed, List<String> deleted) { return null; }
            @Override public SpecValidationResult validateAndCompileSpec(Path root, VericodeConfig c, PassportSpec s, Path f) { return null; }
            @Override public VerificationReport runVerification(Path root, VericodeConfig c, PassportSpec s, Path f, VerificationConfig v) { return null; }
            @Override public WiringReport runWiringCheck(Path root, VericodeConfig c, PassportSpec s, VerificationConfig v) { return null; }
        }));
        assertTrue(engine.discoverChildWorkspaces(tmp).contains(svc.toAbsolutePath().normalize()));
    }
}
