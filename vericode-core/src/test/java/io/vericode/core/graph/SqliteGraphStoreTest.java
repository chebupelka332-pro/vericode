package io.vericode.core.graph;

import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.EdgeKind;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.GraphEdge;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import io.vericode.spi.model.GraphModels.SliceResult;
import io.vericode.spi.model.ProjectState.LocksRegistry;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.SpecValidationResult;
import io.vericode.spi.model.VerificationModels.VerificationConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.WiringReport;
import io.vericode.spi.model.PassportSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SqliteGraphStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void performsIncrementalDiffLinksPassportsAndSlicesWithinTokenBudget() throws IOException {
        Path workspace = Files.createDirectories(tempDir.resolve("repo"));
        Path domainDir = Files.createDirectories(workspace.resolve("src/main/java/com/acme/domain"));
        Path controllerFile = domainDir.resolve("BillingController.java");
        Path capsuleFile = domainDir.resolve("RefundOrderCapsule.java");
        Path portFile = domainDir.resolve("OrderPort.java");
        Path unusedFile = domainDir.resolve("UnusedHelper.java");

        Files.writeString(controllerFile, "class BillingController {}");
        Files.writeString(capsuleFile, "class RefundOrderCapsule {}");
        Files.writeString(portFile, "interface OrderPort {}");
        Files.writeString(unusedFile, "class UnusedHelper {}");

        Path specsDir = Files.createDirectories(workspace.resolve(".vericode/specs"));
        Files.writeString(specsDir.resolve("RefundOrder.yaml"), """
                capsule: RefundOrder
                targetClass: com.acme.domain.RefundOrderCapsule
                entryMethod: execute
                intent: Refund paid order
                effects:
                  - port: com.acme.domain.OrderPort
                    methods: [findById]
                rules:
                  - id: R1
                    text: Never exceed paid amount
                """);

        RecordingDriver driver = new RecordingDriver();
        try (SqliteGraphStore store = new SqliteGraphStore(workspace)) {
            store.syncIncremental(workspace, driver, VericodeConfig.defaults(), LocksRegistry.empty());
            assertThat(driver.indexInvocations).hasSize(1);
            assertThat(driver.indexInvocations.get(0).changedCount()).isEqualTo(4);
            assertThat(driver.indexInvocations.get(0).deletedCount()).isZero();

            store.syncIncremental(workspace, driver, VericodeConfig.defaults(), LocksRegistry.empty());
            assertThat(driver.indexInvocations).hasSize(1);

            Files.writeString(capsuleFile, "class RefundOrderCapsule { int v = 2; }");
            Files.delete(unusedFile);
            store.syncIncremental(workspace, driver, VericodeConfig.defaults(), LocksRegistry.empty());
            assertThat(driver.indexInvocations).hasSize(2);
            assertThat(driver.indexInvocations.get(1).changedCount()).isEqualTo(1);
            assertThat(driver.indexInvocations.get(1).deletedCount()).isEqualTo(1);

            SliceResult slice = store.slice("RefundOrder", 2, 2000);
            assertThat(slice.totalGraphNodes()).isEqualTo(3);
            assertThat(slice.nodes()).extracting(GraphNode::id).containsExactlyInAnyOrder(
                    "com.acme.domain.RefundOrderCapsule",
                    "com.acme.domain.BillingController",
                    "com.acme.domain.OrderPort"
            );
            assertThat(slice.nodes()).filteredOn(n -> n.id().equals("com.acme.domain.RefundOrderCapsule"))
                    .singleElement()
                    .extracting(GraphNode::kind)
                    .isEqualTo(NodeKind.CAPSULE);
            assertThat(slice.nodes()).filteredOn(n -> n.id().equals("com.acme.domain.OrderPort"))
                    .singleElement()
                    .extracting(GraphNode::kind)
                    .isEqualTo(NodeKind.EFFECT_PORT);
            assertThat(slice.passports()).hasSize(1);
            assertThat(slice.passports().get(0).capsuleId()).isEqualTo("RefundOrder");
            assertThat(slice.formattedContext()).contains("RefundOrder");

            SliceResult tightSlice = store.slice("RefundOrder", 2, 30);
            assertThat(tightSlice.formattedContext().length()).isLessThanOrEqualTo(30 * 4);
        }
    }

    private static final class RecordingDriver implements LanguageDriver {
        record Invocation(int changedCount, int deletedCount) {}

        final List<Invocation> indexInvocations = new ArrayList<>();

        @Override
        public String languageId() {
            return "java";
        }

        @Override
        public boolean supportsWorkspace(Path workspaceRoot) {
            return true;
        }

        @Override
        public List<Path> discoverSourceFiles(Path workspaceRoot, VericodeConfig config) {
            List<Path> files = new ArrayList<>();
            Path root = workspaceRoot.resolve("src/main/java/com/acme/domain");
            for (String name : List.of("BillingController.java", "RefundOrderCapsule.java", "OrderPort.java", "UnusedHelper.java")) {
                Path p = root.resolve(name);
                if (Files.exists(p)) {
                    files.add(p);
                }
            }
            return files;
        }

        @Override
        public GraphDelta indexFiles(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths) {
            indexInvocations.add(new Invocation(changedFiles.size(), deletedRelativePaths.size()));
            List<IndexedFileDelta> upserts = new ArrayList<>();
            for (Path file : changedFiles) {
                String rel = workspaceRoot.relativize(file).toString().replace('\\', '/');
                String sha = SqliteGraphStore.sha256Hex(file);
                if (rel.endsWith("BillingController.java")) {
                    upserts.add(new IndexedFileDelta(rel, sha,
                            List.of(new GraphNode("com.acme.domain.BillingController", NodeKind.ENDPOINT, "BillingController",
                                    rel, 1, 20, "POST /refund", Map.of("httpPath", "/refund"))),
                            List.of(new GraphEdge("com.acme.domain.BillingController", "com.acme.domain.RefundOrderCapsule", EdgeKind.CALLS))));
                } else if (rel.endsWith("RefundOrderCapsule.java")) {
                    upserts.add(new IndexedFileDelta(rel, sha,
                            List.of(new GraphNode("com.acme.domain.RefundOrderCapsule", NodeKind.CLASS, "RefundOrderCapsule",
                                    rel, 1, 30, "Result<Receipt, Error> execute(Cmd, OrderPort)", Map.of())),
                            List.of(new GraphEdge("com.acme.domain.RefundOrderCapsule", "com.acme.domain.OrderPort", EdgeKind.USES_PORT))));
                } else if (rel.endsWith("OrderPort.java")) {
                    upserts.add(new IndexedFileDelta(rel, sha,
                            List.of(new GraphNode("com.acme.domain.OrderPort", NodeKind.CLASS, "OrderPort",
                                    rel, 1, 10, "Order findById(String)", Map.of())),
                            List.of()));
                } else if (rel.endsWith("UnusedHelper.java")) {
                    upserts.add(new IndexedFileDelta(rel, sha,
                            List.of(new GraphNode("com.acme.domain.UnusedHelper", NodeKind.CLASS, "UnusedHelper",
                                    rel, 1, 5, "void help()", Map.of())),
                            List.of()));
                }
            }
            return new GraphDelta(upserts, deletedRelativePaths);
        }

        @Override
        public SpecValidationResult validateAndCompileSpec(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VerificationReport runVerification(Path workspaceRoot, VericodeConfig config, PassportSpec spec, Path checkSourceFile, VerificationConfig verifyConfig) {
            throw new UnsupportedOperationException();
        }

        @Override
        public WiringReport runWiringCheck(Path workspaceRoot, VericodeConfig config, PassportSpec spec, VerificationConfig verifyConfig) {
            throw new UnsupportedOperationException();
        }
    }
}
