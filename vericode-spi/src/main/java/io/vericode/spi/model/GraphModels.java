package io.vericode.spi.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class GraphModels {

    private GraphModels() {
    }

    public enum NodeKind {
        CAPSULE,
        EFFECT_PORT,
        RECORD_DTO,
        ENDPOINT,
        SERVICE,
        REPOSITORY,
        ENTITY,
        CLASS,
        METHOD
    }

    public enum EdgeKind {
        CALLS,
        USES_PORT,
        ACCEPTS_TYPE,
        RETURNS_TYPE,
        IMPLEMENTS,
        EXPOSES_HTTP,
        TOUCHES_TABLE
    }

    public record GraphNode(
            String id,
            NodeKind kind,
            String name,
            String filePath,
            int startLine,
            int endLine,
            String signature,
            Map<String, String> metadata
    ) {
        public GraphNode {
            metadata = metadata == null || metadata.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }
    }

    public record GraphEdge(String fromId, String toId, EdgeKind kind) {
    }

    public record IndexedFileDelta(
            String relativePath,
            String sha256,
            List<GraphNode> nodes,
            List<GraphEdge> edges
    ) {
        public IndexedFileDelta {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
        }
    }

    public record GraphDelta(
            List<IndexedFileDelta> upsertedFiles,
            List<String> deletedRelativePaths
    ) {
        public GraphDelta {
            upsertedFiles = upsertedFiles == null ? List.of() : List.copyOf(upsertedFiles);
            deletedRelativePaths = deletedRelativePaths == null ? List.of() : List.copyOf(deletedRelativePaths);
        }
    }

    public record PassportNodeSummary(
            String capsuleId,
            String nodeId,
            String specPath,
            String intent,
            int rulesCount,
            String lockSha256
    ) {
    }

    public record SliceResult(
            String query,
            int totalGraphNodes,
            List<GraphNode> nodes,
            List<GraphEdge> edges,
            List<PassportNodeSummary> passports,
            String formattedContext
    ) {
        public SliceResult {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
            passports = passports == null ? List.of() : List.copyOf(passports);
        }
    }
}
