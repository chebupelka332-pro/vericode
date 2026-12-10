package io.vericode.core.graph;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import io.vericode.core.vault.SnapshotVault;
import io.vericode.core.workspace.ProjectWorkspaceManager;
import io.vericode.spi.LanguageDriver;
import io.vericode.spi.model.GraphModels.EdgeKind;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.GraphEdge;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import io.vericode.spi.model.GraphModels.PassportNodeSummary;
import io.vericode.spi.model.GraphModels.SliceResult;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportYamlIO;
import io.vericode.spi.model.ProjectState.LockedCapsuleEntry;
import io.vericode.spi.model.ProjectState.LocksRegistry;
import io.vericode.spi.model.ProjectState.VericodeConfig;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * SQLite-backed incremental semantic graph store for code navigation and context slicing.
 */
public final class SqliteGraphStore implements AutoCloseable {

    private static final TypeReference<Map<String, String>> METADATA_TYPE = new TypeReference<>() {};
    private static final int CHARS_PER_TOKEN = 4;

    private final Connection connection;

    public SqliteGraphStore(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Path dbPath = workspaceRoot.resolve(".vericode").resolve("index.db").toAbsolutePath().normalize();
        Connection conn = null;
        try {
            Files.createDirectories(dbPath.getParent());
            conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            this.connection = conn;
            initializeSchema();
        } catch (IOException e) {
            closeQuietly(conn);
            throw new UncheckedIOException("Failed to create index directory for " + dbPath, e);
        } catch (SQLException e) {
            closeQuietly(conn);
            throw new IllegalStateException("Failed to open SQLite graph store at " + dbPath, e);
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
            }
        }
    }

    public static String sha256Hex(Path file) {
        return SnapshotVault.sha256Hex(file);
    }

    public void syncIncremental(
            Path workspaceRoot,
            LanguageDriver driver,
            VericodeConfig config,
            LocksRegistry locks
    ) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        VericodeConfig effectiveConfig = config != null ? config : VericodeConfig.defaults();
        LocksRegistry effectiveLocks = locks != null ? locks : LocksRegistry.empty();

        if (driver != null) {
            Map<String, String> existingHashes = loadIndexedFileHashes();
            List<Path> discovered = driver.discoverSourceFiles(workspaceRoot, effectiveConfig);
            List<Path> changedFiles = new ArrayList<>();
            Set<String> currentRelPaths = new LinkedHashSet<>();

            for (Path file : discovered) {
                String rel = toRelativePath(workspaceRoot, file);
                currentRelPaths.add(rel);
                String sha = sha256Hex(file);
                if (!sha.equals(existingHashes.get(rel))) {
                    changedFiles.add(file);
                }
            }

            List<String> deletedPaths = new ArrayList<>();
            for (String existingRel : existingHashes.keySet()) {
                if (!currentRelPaths.contains(existingRel)) {
                    deletedPaths.add(existingRel);
                }
            }

            if (!changedFiles.isEmpty() || !deletedPaths.isEmpty()) {
                GraphDelta delta = driver.indexFiles(workspaceRoot, changedFiles, deletedPaths);
                applyGraphDelta(delta, deletedPaths);
            }
        }

        syncPassports(workspaceRoot, effectiveLocks);
    }

    public SliceResult slice(String query, int depth, int maxTokens) {
        int totalNodes = countNodes();
        int safeDepth = Math.max(0, depth);
        int maxChars = Math.max(0, maxTokens) * CHARS_PER_TOKEN;

        List<String> seedIds = findSeedNodeIds(query);
        if (seedIds.size() > 50) {
            seedIds = seedIds.subList(0, 50);
        }
        List<GraphNode> nodes = seedIds.isEmpty() ? List.of() : traverseGraphNodes(seedIds, safeDepth);
        if (nodes.size() > 400) {
            nodes = nodes.subList(0, 400);
        }
        List<String> nodeIds = nodes.stream().map(GraphNode::id).toList();
        List<GraphEdge> edges = nodeIds.isEmpty() ? List.of() : loadEdgesBetween(nodeIds);
        List<PassportNodeSummary> passports = loadMatchingPassports(query, nodeIds);

        String formatted = formatContext(query, totalNodes, nodes, edges, passports, maxChars);
        return new SliceResult(query, totalNodes, nodes, edges, passports, formatted);
    }

    public int countFiles() {
        return queryCount("SELECT COUNT(*) FROM files");
    }

    public int countNodes() {
        return queryCount("SELECT COUNT(*) FROM nodes");
    }

    public int countPassports() {
        return queryCount("SELECT COUNT(*) FROM passports");
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to close SQLite graph store", e);
        }
    }

    private void initializeSchema() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL");
            stmt.execute("PRAGMA busy_timeout=5000");
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS files (
                        path TEXT PRIMARY KEY,
                        sha256 TEXT NOT NULL,
                        indexed_at INTEGER NOT NULL
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS nodes (
                        id TEXT PRIMARY KEY,
                        kind TEXT NOT NULL,
                        name TEXT NOT NULL,
                        file_path TEXT,
                        start_line INT NOT NULL,
                        end_line INT NOT NULL,
                        signature TEXT,
                        metadata_json TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS edges (
                        from_id TEXT NOT NULL,
                        to_id TEXT NOT NULL,
                        kind TEXT NOT NULL,
                        PRIMARY KEY (from_id, to_id, kind)
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS passports (
                        capsule_id TEXT PRIMARY KEY,
                        node_id TEXT,
                        spec_path TEXT NOT NULL,
                        summary TEXT,
                        rules_count INT NOT NULL,
                        lock_sha256 TEXT
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_nodes_file_path ON nodes(file_path)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_edges_from ON edges(from_id)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_edges_to ON edges(to_id)");
        }
    }

    private Map<String, String> loadIndexedFileHashes() {
        Map<String, String> hashes = new HashMap<>();
        try (PreparedStatement ps = connection.prepareStatement("SELECT path, sha256 FROM files");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                hashes.put(rs.getString(1), rs.getString(2));
            }
            return hashes;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load indexed files", e);
        }
    }

    private void applyGraphDelta(GraphDelta delta, List<String> discoveredDeleted) {
        Set<String> allDeleted = new LinkedHashSet<>(discoveredDeleted);
        if (delta != null) {
            allDeleted.addAll(delta.deletedRelativePaths());
        }

        try {
            connection.setAutoCommit(false);
            try {
                for (String deletedPath : allDeleted) {
                    deleteFileGraphData(deletedPath, true);
                }

                long now = System.currentTimeMillis();
                if (delta != null) {
                    for (IndexedFileDelta fileDelta : delta.upsertedFiles()) {
                        String relPath = normalizePathString(fileDelta.relativePath());
                        deleteFileGraphData(relPath, false);
                        upsertFile(relPath, fileDelta.sha256(), now);
                        upsertNodes(relPath, fileDelta.nodes());
                        upsertEdges(fileDelta.edges());
                    }
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to apply graph delta", e);
        }
    }

    private void deleteFileGraphData(String filePath, boolean deleteIncomingEdges) throws SQLException {
        String normPath = normalizePathString(filePath);
        try (PreparedStatement delOut = connection.prepareStatement(
                "DELETE FROM edges WHERE from_id IN (SELECT id FROM nodes WHERE file_path = ?)")) {
            delOut.setString(1, normPath);
            delOut.executeUpdate();
        }
        if (deleteIncomingEdges) {
            try (PreparedStatement delIn = connection.prepareStatement(
                    "DELETE FROM edges WHERE to_id IN (SELECT id FROM nodes WHERE file_path = ?)")) {
                delIn.setString(1, normPath);
                delIn.executeUpdate();
            }
        }
        try (PreparedStatement delNodes = connection.prepareStatement("DELETE FROM nodes WHERE file_path = ?")) {
            delNodes.setString(1, normPath);
            delNodes.executeUpdate();
        }
        try (PreparedStatement delFile = connection.prepareStatement("DELETE FROM files WHERE path = ?")) {
            delFile.setString(1, normPath);
            delFile.executeUpdate();
        }
    }

    private void upsertFile(String path, String sha256, long indexedAt) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO files (path, sha256, indexed_at) VALUES (?, ?, ?)")) {
            ps.setString(1, path);
            ps.setString(2, sha256 != null ? sha256 : "");
            ps.setLong(3, indexedAt);
            ps.executeUpdate();
        }
    }

    private void upsertNodes(String defaultFilePath, List<GraphNode> nodes) throws SQLException {
        if (nodes == null || nodes.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT OR REPLACE INTO nodes (id, kind, name, file_path, start_line, end_line, signature, metadata_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            for (GraphNode node : nodes) {
                ps.setString(1, node.id());
                ps.setString(2, node.kind().name());
                ps.setString(3, node.name());
                String filePath = node.filePath() != null ? normalizePathString(node.filePath()) : defaultFilePath;
                ps.setString(4, filePath);
                ps.setInt(5, node.startLine());
                ps.setInt(6, node.endLine());
                ps.setString(7, node.signature());
                ps.setString(8, serializeMetadata(node.metadata()));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void upsertEdges(List<GraphEdge> edges) throws SQLException {
        if (edges == null || edges.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO edges (from_id, to_id, kind) VALUES (?, ?, ?)")) {
            for (GraphEdge edge : edges) {
                ps.setString(1, edge.fromId());
                ps.setString(2, edge.toId());
                ps.setString(3, edge.kind().name());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void syncPassports(Path workspaceRoot, LocksRegistry locks) {
        Path specsDir = workspaceRoot.resolve(".vericode").resolve("specs");
        List<Path> specFiles = List.of();
        if (Files.isDirectory(specsDir)) {
            try (Stream<Path> list = Files.list(specsDir)) {
                specFiles = list
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                            return name.endsWith(".yaml") || name.endsWith(".yml");
                        })
                        .sorted()
                        .toList();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to list specs directory: " + specsDir, e);
            }
        }

        try {
            connection.setAutoCommit(false);
            try {
                try (Statement clear = connection.createStatement()) {
                    clear.execute("DELETE FROM passports");
                }

                for (Path specFile : specFiles) {
                    PassportSpec spec = PassportYamlIO.read(specFile);
                    String specRelPath = toRelativePath(workspaceRoot, specFile);
                    String capsuleNodeId = findNodeIdByTypeName(spec.targetClass(), spec.entryMethod());
                    if (capsuleNodeId != null) {
                        upgradeNodeKind(capsuleNodeId, NodeKind.CAPSULE);
                    }
                    for (EffectAllowance effect : spec.effects()) {
                        String portNodeId = findNodeIdByTypeName(effect.port());
                        if (portNodeId != null) {
                            upgradeNodeKind(portNodeId, NodeKind.EFFECT_PORT);
                        }
                    }

                    LockedCapsuleEntry lockEntry = locks.capsules().get(spec.capsule());
                    String lockSha = resolveLockSha(lockEntry, specRelPath);

                    try (PreparedStatement ps = connection.prepareStatement("""
                            INSERT OR REPLACE INTO passports (capsule_id, node_id, spec_path, summary, rules_count, lock_sha256)
                            VALUES (?, ?, ?, ?, ?, ?)
                            """)) {
                        ps.setString(1, spec.capsule());
                        ps.setString(2, capsuleNodeId);
                        ps.setString(3, specRelPath);
                        ps.setString(4, spec.intent());
                        ps.setInt(5, spec.rules().size());
                        ps.setString(6, lockSha);
                        ps.executeUpdate();
                    }
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to sync passports into SQLite", e);
        }
    }

    private String findNodeIdByFilePath(String filePath, String entryMethod) throws SQLException {
        if (entryMethod != null && !entryMethod.isBlank()) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT id FROM nodes WHERE file_path = ? AND name = ? LIMIT 1")) {
                ps.setString(1, filePath);
                ps.setString(2, entryMethod);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getString(1);
                    }
                }
            }
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id FROM nodes WHERE file_path = ? LIMIT 1")) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private String findNodeIdByTypeName(String typeFqn) throws SQLException {
        return findNodeIdByTypeName(typeFqn, null);
    }

    private String findNodeIdByTypeName(String typeFqn, String entryMethod) throws SQLException {
        if (typeFqn == null || typeFqn.isBlank()) {
            return null;
        }
        try (PreparedStatement exact = connection.prepareStatement("SELECT id FROM nodes WHERE id = ? LIMIT 1")) {
            exact.setString(1, typeFqn);
            try (ResultSet rs = exact.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        }
        if (typeFqn.contains("/") || typeFqn.endsWith(".go")) {
            String byFile = findNodeIdByFilePath(typeFqn, entryMethod);
            if (byFile != null) {
                return byFile;
            }
        }
        int lastDot = typeFqn.lastIndexOf('.');
        String simpleName = lastDot >= 0 ? typeFqn.substring(lastDot + 1) : typeFqn;
        try (PreparedStatement byName = connection.prepareStatement("SELECT id FROM nodes WHERE name = ? LIMIT 1")) {
            byName.setString(1, simpleName);
            try (ResultSet rs = byName.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        }
        return null;
    }

    private void upgradeNodeKind(String nodeId, NodeKind kind) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("UPDATE nodes SET kind = ? WHERE id = ?")) {
            ps.setString(1, kind.name());
            ps.setString(2, nodeId);
            ps.executeUpdate();
        }
    }

    private List<String> findSeedNodeIds(String query) {
        if (query == null || query.isBlank()) {
            return loadTopPriorityNodeIds(20);
        }
        List<String> seeds = querySeedsByTerm(query.trim());
        if (!seeds.isEmpty()) {
            return seeds;
        }
        List<String> tokens = Arrays.stream(query.trim().split("\\s+"))
                .filter(t -> t.length() >= 2)
                .toList();
        if (tokens.size() <= 1) {
            return List.of();
        }
        Set<String> combined = new LinkedHashSet<>();
        for (String token : tokens) {
            combined.addAll(querySeedsByTerm(token));
        }
        return new ArrayList<>(combined);
    }

    private List<String> loadTopPriorityNodeIds(int limit) {
        String sql = "SELECT id FROM nodes ORDER BY " + kindOrderSql("kind") + ", id LIMIT ?";
        List<String> ids = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
            return ids;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load priority seed nodes", e);
        }
    }

    private List<String> querySeedsByTerm(String term) {
        String lower = term.toLowerCase(Locale.ROOT);
        String sql = """
                SELECT id FROM nodes
                WHERE INSTR(LOWER(id), ?) > 0
                   OR INSTR(LOWER(name), ?) > 0
                   OR INSTR(LOWER(COALESCE(signature, '')), ?) > 0
                   OR INSTR(LOWER(COALESCE(metadata_json, '')), ?) > 0
                   OR INSTR(LOWER(COALESCE(file_path, '')), ?) > 0
                UNION
                SELECT node_id FROM passports
                WHERE node_id IS NOT NULL
                  AND (INSTR(LOWER(capsule_id), ?) > 0
                    OR INSTR(LOWER(COALESCE(summary, '')), ?) > 0
                    OR INSTR(LOWER(spec_path), ?) > 0)
                LIMIT 50
                """;
        List<String> ids = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 1; i <= 8; i++) {
                ps.setString(i, lower);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
            return ids;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to search seed nodes", e);
        }
    }

    private List<GraphNode> traverseGraphNodes(List<String> seedIds, int depth) {
        String placeholders = seedIds.stream().map(ignored -> "(?)").collect(Collectors.joining(","));
        String sql = """
                WITH RECURSIVE
                seeds(id) AS (VALUES %s),
                traverse(node_id, lvl) AS (
                    SELECT id, 0 FROM seeds
                    UNION
                    SELECT CASE WHEN e.from_id = t.node_id THEN e.to_id ELSE e.from_id END, t.lvl + 1
                    FROM traverse t
                    JOIN edges e ON e.from_id = t.node_id OR e.to_id = t.node_id
                    WHERE t.lvl < ?
                ),
                ranked(node_id, min_lvl) AS (
                    SELECT node_id, MIN(lvl) FROM traverse GROUP BY node_id
                )
                SELECT n.id, n.kind, n.name, n.file_path, n.start_line, n.end_line, n.signature, n.metadata_json
                FROM ranked r
                JOIN nodes n ON n.id = r.node_id
                ORDER BY r.min_lvl ASC, %s, n.id ASC
                """.formatted(placeholders, kindOrderSql("n.kind"));

        List<GraphNode> nodes = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int idx = 1;
            for (String seedId : seedIds) {
                ps.setString(idx++, seedId);
            }
            ps.setInt(idx, depth);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    nodes.add(new GraphNode(
                            rs.getString(1),
                            NodeKind.valueOf(rs.getString(2)),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getInt(5),
                            rs.getInt(6),
                            rs.getString(7),
                            deserializeMetadata(rs.getString(8))
                    ));
                }
            }
            return nodes;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to traverse semantic graph", e);
        }
    }

    private List<GraphEdge> loadEdgesBetween(List<String> nodeIds) {
        String placeholders = String.join(",", Collections.nCopies(nodeIds.size(), "?"));
        String sql = "SELECT from_id, to_id, kind FROM edges WHERE from_id IN (" + placeholders
                + ") AND to_id IN (" + placeholders + ") ORDER BY from_id, kind, to_id";
        List<GraphEdge> edges = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int idx = 1;
            for (String id : nodeIds) {
                ps.setString(idx++, id);
            }
            for (String id : nodeIds) {
                ps.setString(idx++, id);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    edges.add(new GraphEdge(
                            rs.getString(1),
                            rs.getString(2),
                            EdgeKind.valueOf(rs.getString(3))
                    ));
                }
            }
            return edges;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load edges for graph slice", e);
        }
    }

    private List<PassportNodeSummary> loadMatchingPassports(String query, List<String> nodeIds) {
        String lowerQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        StringBuilder sql = new StringBuilder(
                "SELECT capsule_id, node_id, spec_path, summary, rules_count, lock_sha256 FROM passports");
        List<String> params = new ArrayList<>();

        if (!nodeIds.isEmpty() || !lowerQuery.isEmpty()) {
            sql.append(" WHERE ");
            List<String> clauses = new ArrayList<>();
            if (!nodeIds.isEmpty()) {
                String placeholders = String.join(",", Collections.nCopies(nodeIds.size(), "?"));
                clauses.add("node_id IN (" + placeholders + ")");
                params.addAll(nodeIds);
            }
            if (!lowerQuery.isEmpty()) {
                clauses.add("INSTR(LOWER(capsule_id), ?) > 0 OR INSTR(LOWER(COALESCE(summary, '')), ?) > 0");
                params.add(lowerQuery);
                params.add(lowerQuery);
            }
            sql.append(String.join(" OR ", clauses));
        }
        sql.append(" ORDER BY capsule_id");

        List<PassportNodeSummary> summaries = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setString(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    summaries.add(new PassportNodeSummary(
                            rs.getString(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getInt(5),
                            rs.getString(6)
                    ));
                }
            }
            return summaries;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load passports for graph slice", e);
        }
    }

    private int queryCount(String sql) {
        try (PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to execute count query", e);
        }
    }

    private static String formatContext(
            String query,
            int totalNodes,
            List<GraphNode> nodes,
            List<GraphEdge> edges,
            List<PassportNodeSummary> passports,
            int maxChars
    ) {
        if (maxChars <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        String header = "# Slice `" + (query == null ? "" : query) + "` (" + nodes.size() + "/" + totalNodes + " nodes)\n";
        if (!appendBounded(sb, header, maxChars)) {
            return truncate(header, maxChars);
        }

        if (!passports.isEmpty() && appendBounded(sb, "\n## Passports\n", maxChars)) {
            for (PassportNodeSummary p : passports) {
                String line = "- `" + p.capsuleId() + "` (" + p.rulesCount() + " rules) "
                        + (p.intent() != null ? p.intent() : "")
                        + " [" + p.specPath() + "]\n";
                if (!appendBounded(sb, line, maxChars)) {
                    return sb.toString();
                }
            }
        }

        if (!nodes.isEmpty() && appendBounded(sb, "\n## Nodes\n", maxChars)) {
            for (GraphNode n : nodes) {
                String loc = n.filePath() != null ? n.filePath() + ":" + n.startLine() + "-" + n.endLine() : "";
                String sig = n.signature() != null && !n.signature().isBlank() ? " | " + n.signature() : "";
                String line = "- [" + n.kind() + "] `" + n.id() + "` (" + loc + ")" + sig + "\n";
                if (!appendBounded(sb, line, maxChars)) {
                    return sb.toString();
                }
            }
        }

        if (!edges.isEmpty() && appendBounded(sb, "\n## Edges\n", maxChars)) {
            for (GraphEdge e : edges) {
                String line = "- `" + e.fromId() + "` --[" + e.kind() + "]--> `" + e.toId() + "`\n";
                if (!appendBounded(sb, line, maxChars)) {
                    return sb.toString();
                }
            }
        }

        return sb.toString();
    }

    private static boolean appendBounded(StringBuilder sb, String text, int maxChars) {
        if (sb.length() + text.length() <= maxChars) {
            sb.append(text);
            return true;
        }
        int remaining = maxChars - sb.length();
        if (remaining > 4) {
            sb.append(text, 0, remaining - 4).append("...\n");
        }
        return false;
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        if (maxChars <= 3) {
            return text.substring(0, maxChars);
        }
        return text.substring(0, maxChars - 3) + "...";
    }

    private static String kindOrderSql(String column) {
        return "CASE " + column
                + " WHEN 'CAPSULE' THEN 1"
                + " WHEN 'EFFECT_PORT' THEN 2"
                + " WHEN 'RECORD_DTO' THEN 3"
                + " WHEN 'ENDPOINT' THEN 4"
                + " WHEN 'SERVICE' THEN 5"
                + " WHEN 'REPOSITORY' THEN 6"
                + " WHEN 'ENTITY' THEN 7"
                + " WHEN 'CLASS' THEN 8"
                + " ELSE 9 END";
    }

    private static String resolveLockSha(LockedCapsuleEntry lockEntry, String specRelPath) {
        if (lockEntry == null || lockEntry.fileSha256().isEmpty()) {
            return null;
        }
        String specSha = lockEntry.fileSha256().get(specRelPath);
        if (specSha != null) {
            return specSha;
        }
        return lockEntry.fileSha256().values().iterator().next();
    }

    private static String serializeMetadata(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return "{}";
        }
        try {
            return PassportYamlIO.jsonMapper().writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize node metadata", e);
        }
    }

    private static Map<String, String> deserializeMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> map = PassportYamlIO.jsonMapper().readValue(json, METADATA_TYPE);
            return map == null ? Map.of() : map;
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private static String toRelativePath(Path workspaceRoot, Path file) {
        Path absRoot = workspaceRoot.toAbsolutePath().normalize();
        Path absFile = file.toAbsolutePath().normalize();
        Path rel = absRoot.relativize(absFile);
        if (rel.startsWith("..")) {
            try {
                Path realRoot = workspaceRoot.toRealPath();
                Path realFile = file.toRealPath();
                rel = realRoot.relativize(realFile);
            } catch (IOException ignored) {
            }
        }
        return normalizePathString(rel.toString());
    }

    private static String normalizePathString(String path) {
        return path.replace('\\', '/');
    }
}
