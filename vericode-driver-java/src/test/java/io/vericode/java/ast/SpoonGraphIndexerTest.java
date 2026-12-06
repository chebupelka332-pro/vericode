package io.vericode.java.ast;

import io.vericode.spi.model.GraphModels.EdgeKind;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.GraphEdge;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SpoonGraphIndexerTest {

    @TempDir
    Path root;

    private Path write(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    private IndexedFileDelta indexOne(Path file) {
        GraphDelta delta = new SpoonGraphIndexer().index(root, List.of(file), List.of());
        assertThat(delta.upsertedFiles()).hasSize(1);
        return delta.upsertedFiles().get(0);
    }

    private GraphNode node(IndexedFileDelta delta, String id) {
        return delta.nodes().stream().filter(n -> n.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("no node " + id + " in " + delta.nodes()));
    }

    @Test
    void indexesRestControllerEndpointsAndCallEdges() throws IOException {
        Path file = write("src/main/java/com/acme/OrderController.java", """
                package com.acme;

                import org.springframework.web.bind.annotation.*;

                @RestController
                @RequestMapping("/orders")
                public class OrderController {
                    private final OrderService service;

                    public OrderController(OrderService service) {
                        this.service = service;
                    }

                    @GetMapping("/{id}")
                    public String get(String id) {
                        return service.find(id);
                    }

                    private void helper() { }
                }
                """);

        IndexedFileDelta delta = indexOne(file);

        assertThat(delta.relativePath()).isEqualTo("src/main/java/com/acme/OrderController.java");
        assertThat(delta.sha256()).hasSize(64);
        GraphNode controller = node(delta, "com.acme.OrderController");
        assertThat(controller.kind()).isEqualTo(NodeKind.ENDPOINT);
        assertThat(controller.metadata()).containsEntry("httpPath", "/orders");
        assertThat(controller.startLine()).isEqualTo(7);
        GraphNode endpoint = node(delta, "com.acme.OrderController#get(java.lang.String)");
        assertThat(endpoint.kind()).isEqualTo(NodeKind.ENDPOINT);
        assertThat(endpoint.metadata()).containsEntry("httpMethod", "GET").containsEntry("httpPath", "/orders/{id}");
        assertThat(delta.nodes()).noneMatch(n -> n.name().equals("helper"));
        assertThat(delta.edges()).contains(
                new GraphEdge("com.acme.OrderController", endpoint.id(), EdgeKind.EXPOSES_HTTP),
                new GraphEdge(endpoint.id(), "java.lang.String", EdgeKind.RETURNS_TYPE),
                new GraphEdge(endpoint.id(), "java.lang.String", EdgeKind.ACCEPTS_TYPE));
        assertThat(delta.edges()).anyMatch(e -> e.kind() == EdgeKind.CALLS && e.fromId().equals(endpoint.id())
                && e.toId().startsWith("com.acme.OrderService#find("));
    }

    @Test
    void indexesServiceEntityRepositoryRecordAndSealedInterface() throws IOException {
        Path service = write("src/main/java/com/acme/OrderService.java", """
                package com.acme;
                @Service
                public class OrderService implements Finder {
                    public String find(String id) { return id; }
                }
                """);
        Path entity = write("src/main/java/com/acme/OrderEntity.java", """
                package com.acme;
                @Entity
                @Table(name = "orders")
                public class OrderEntity { }
                """);
        Path repo = write("src/main/java/com/acme/OrderRepo.java", """
                package com.acme;
                public interface OrderRepo extends JpaRepository<OrderEntity, Long> { }
                """);
        Path dto = write("src/main/java/com/acme/Receipt.java", """
                package com.acme;
                public record Receipt(String id, long amount) { }
                """);
        Path sealed = write("src/main/java/com/acme/Result.java", """
                package com.acme;
                public sealed interface Result permits Ok, Err {
                    record Ok() implements Result { }
                    record Err() implements Result { }
                }
                """);
        Path port = write("src/main/java/com/acme/PayPort.java", """
                package com.acme;
                @EffectPort
                public interface PayPort { void pay(); }
                """);

        GraphDelta delta = new SpoonGraphIndexer().index(root, List.of(service, entity, repo, dto, sealed, port), List.of("gone/Old.java"));

        assertThat(delta.deletedRelativePaths()).containsExactly("gone/Old.java");
        assertThat(delta.upsertedFiles()).hasSize(6);
        IndexedFileDelta s = delta.upsertedFiles().get(0);
        assertThat(node(s, "com.acme.OrderService").kind()).isEqualTo(NodeKind.SERVICE);
        assertThat(s.edges()).contains(new GraphEdge("com.acme.OrderService", "com.acme.Finder", EdgeKind.IMPLEMENTS));
        IndexedFileDelta entDelta = delta.upsertedFiles().get(1);
        GraphNode ent = node(entDelta, "com.acme.OrderEntity");
        assertThat(ent.kind()).isEqualTo(NodeKind.ENTITY);
        assertThat(ent.metadata()).containsEntry("tableName", "orders");
        assertThat(entDelta.edges()).contains(new GraphEdge("com.acme.OrderEntity", "table:orders", EdgeKind.TOUCHES_TABLE));
        IndexedFileDelta repoDelta = delta.upsertedFiles().get(2);
        assertThat(node(repoDelta, "com.acme.OrderRepo").kind()).isEqualTo(NodeKind.REPOSITORY);
        assertThat(repoDelta.edges()).contains(new GraphEdge("com.acme.OrderRepo", "com.acme.OrderEntity", EdgeKind.TOUCHES_TABLE));
        assertThat(node(delta.upsertedFiles().get(3), "com.acme.Receipt").kind()).isEqualTo(NodeKind.RECORD_DTO);
        IndexedFileDelta sealedDelta = delta.upsertedFiles().get(4);
        GraphNode result = node(sealedDelta, "com.acme.Result");
        assertThat(result.metadata()).containsEntry("sealed", "true");
        assertThat(node(sealedDelta, "com.acme.Result$Ok").kind()).isEqualTo(NodeKind.RECORD_DTO);
        assertThat(node(delta.upsertedFiles().get(5), "com.acme.PayPort").kind()).isEqualTo(NodeKind.EFFECT_PORT);
    }

    @Test
    void emitsUsesPortEdgeAcrossFilesInSameBatch() throws IOException {
        Path port = write("src/main/java/com/acme/PayPort.java", """
                package com.acme;
                @EffectPort
                public interface PayPort { void pay(); }
                """);
        Path user = write("src/main/java/com/acme/Payer.java", """
                package com.acme;
                public class Payer {
                    private final PayPort port;
                    public Payer(PayPort port) { this.port = port; }
                }
                """);

        GraphDelta delta = new SpoonGraphIndexer().index(root, List.of(port, user), List.of());

        assertThat(delta.upsertedFiles().get(1).edges())
                .contains(new GraphEdge("com.acme.Payer", "com.acme.PayPort", EdgeKind.USES_PORT));
    }

    @Test
    void ignoresMissingAndNonJavaFiles() throws IOException {
        Path txt = write("notes.txt", "x");
        GraphDelta delta = new SpoonGraphIndexer().index(root, List.of(txt, root.resolve("Nope.java")), List.of());
        assertThat(delta.upsertedFiles()).isEmpty();
    }
}
