package io.vericode.core;

import io.vericode.core.graph.SqliteGraphStore;
import io.vericode.core.workspace.ProjectWorkspaceManager;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.ProjectState.LocksRegistry;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void equalPriorityBreaksTiesByLanguageId() {
        VericodeEngine engineJavaFirst = new VericodeEngine(tmp.resolve("vault1"),
                List.of(new StubDriver("java", 50), new StubDriver("go", 50)));
        assertEquals("go", engineJavaFirst.status(tmp).driverId());

        VericodeEngine engineGoFirst = new VericodeEngine(tmp.resolve("vault2"),
                List.of(new StubDriver("go", 50), new StubDriver("java", 50)));
        assertEquals("go", engineGoFirst.status(tmp).driverId());
    }

    @Test
    void goDirectoryIsSkippedOnlyUnderUserHome() throws IOException {
        Path tempHome = Files.createDirectories(tmp.resolve("home"));
        Path homeGoSvc = Files.createDirectories(tempHome.resolve("go/svc"));
        Files.writeString(homeGoSvc.resolve("go.mod"), "module example.com/home\n");

        Path otherUmbrella = Files.createDirectories(tmp.resolve("repos"));
        Path otherGoSvc = Files.createDirectories(otherUmbrella.resolve("go/svc"));
        Files.writeString(otherGoSvc.resolve("go.mod"), "module example.com/other\n");

        VericodeEngine engine = new VericodeEngine(tmp.resolve("vault"), List.of(new LanguageDriver() {
            @Override public String languageId() { return "go"; }
            @Override public boolean supportsWorkspace(Path root) { return Files.isRegularFile(root.resolve("go.mod")); }
            @Override public List<Path> discoverSourceFiles(Path root, VericodeConfig config) { return List.of(); }
            @Override public GraphDelta indexFiles(Path root, List<Path> changed, List<String> deleted) { return null; }
            @Override public SpecValidationResult validateAndCompileSpec(Path root, VericodeConfig c, PassportSpec s, Path f) { return null; }
            @Override public VerificationReport runVerification(Path root, VericodeConfig c, PassportSpec s, Path f, VerificationConfig v) { return null; }
            @Override public WiringReport runWiringCheck(Path root, VericodeConfig c, PassportSpec s, VerificationConfig v) { return null; }
        }));

        String prevHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toAbsolutePath().normalize().toString());
        try {
            assertFalse(engine.discoverChildWorkspaces(tempHome).contains(homeGoSvc.toAbsolutePath().normalize()));
            assertTrue(engine.discoverChildWorkspaces(otherUmbrella).contains(otherGoSvc.toAbsolutePath().normalize()));
        } finally {
            if (prevHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", prevHome);
            }
        }
    }

    @Test
    void sqliteGraphStoreLinksFilePathWithEntryMethodAndJavaFqnPassports() throws IOException {
        Path workspace = Files.createDirectories(tmp.resolve("store-repo"));
        Path goFile = workspace.resolve("internal/billing/refund_capsule.go");
        Files.createDirectories(goFile.getParent());
        Files.writeString(goFile, "package billing\nfunc Helper() {}\nfunc Execute() {}\n");

        Path javaFile = workspace.resolve("src/main/java/com/acme/OrderCapsule.java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, "package com.acme; class OrderCapsule {}\n");

        Path specsDir = Files.createDirectories(workspace.resolve(".vericode/specs"));
        Files.writeString(specsDir.resolve("GoRefund.yaml"), """
                capsule: GoRefund
                targetClass: internal/billing/refund_capsule.go
                entryMethod: Execute
                intent: Refund in Go
                rules:
                  - id: R1
                    text: Rule 1
                """);
        Files.writeString(specsDir.resolve("JavaOrder.yaml"), """
                capsule: JavaOrder
                targetClass: com.acme.OrderCapsule
                entryMethod: handle
                intent: Order in Java
                rules:
                  - id: R1
                    text: Rule 1
                """);

        LanguageDriver driver = new LanguageDriver() {
            @Override public String languageId() { return "mixed"; }
            @Override public boolean supportsWorkspace(Path root) { return true; }
            @Override public List<Path> discoverSourceFiles(Path root, VericodeConfig config) {
                return List.of(goFile, javaFile);
            }
            @Override public GraphDelta indexFiles(Path root, List<Path> changed, List<String> deleted) {
                return new GraphDelta(List.of(
                        new IndexedFileDelta("internal/billing/refund_capsule.go", "sha-go", List.of(
                                new GraphNode("go:helper", NodeKind.METHOD, "Helper", "internal/billing/refund_capsule.go", 2, 2, "func Helper()", Map.of()),
                                new GraphNode("go:execute", NodeKind.METHOD, "Execute", "internal/billing/refund_capsule.go", 3, 3, "func Execute()", Map.of())
                        ), List.of()),
                        new IndexedFileDelta("src/main/java/com/acme/OrderCapsule.java", "sha-java", List.of(
                                new GraphNode("com.acme.OrderCapsule", NodeKind.CLASS, "OrderCapsule", "src/main/java/com/acme/OrderCapsule.java", 1, 1, "class OrderCapsule", Map.of())
                        ), List.of())
                ), List.of());
            }
            @Override public SpecValidationResult validateAndCompileSpec(Path root, VericodeConfig c, PassportSpec s, Path f) { return null; }
            @Override public VerificationReport runVerification(Path root, VericodeConfig c, PassportSpec s, Path f, VerificationConfig v) { return null; }
            @Override public WiringReport runWiringCheck(Path root, VericodeConfig c, PassportSpec s, VerificationConfig v) { return null; }
        };

        try (SqliteGraphStore store = new SqliteGraphStore(workspace)) {
            store.syncIncremental(workspace, driver, VericodeConfig.defaults(), LocksRegistry.empty());

            var goSlice = store.slice("Execute", 1, 2000);
            assertTrue(goSlice.nodes().stream().anyMatch(n -> n.id().equals("go:execute") && n.kind() == NodeKind.CAPSULE));
            assertFalse(goSlice.nodes().stream().anyMatch(n -> n.id().equals("go:helper") && n.kind() == NodeKind.CAPSULE));
            assertTrue(goSlice.passports().stream().anyMatch(p -> p.capsuleId().equals("GoRefund") && "go:execute".equals(p.nodeId())));

            var javaSlice = store.slice("OrderCapsule", 1, 2000);
            assertTrue(javaSlice.nodes().stream().anyMatch(n -> n.id().equals("com.acme.OrderCapsule") && n.kind() == NodeKind.CAPSULE));
            assertTrue(javaSlice.passports().stream().anyMatch(p -> p.capsuleId().equals("JavaOrder") && "com.acme.OrderCapsule".equals(p.nodeId())));
        }
    }
}
