package io.vericode.java.ast;

import io.vericode.spi.model.GraphModels.EdgeKind;
import io.vericode.spi.model.GraphModels.GraphDelta;
import io.vericode.spi.model.GraphModels.GraphEdge;
import io.vericode.spi.model.GraphModels.GraphNode;
import io.vericode.spi.model.GraphModels.IndexedFileDelta;
import io.vericode.spi.model.GraphModels.NodeKind;
import spoon.reflect.CtModel;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtClass;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.declaration.CtField;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtParameter;
import spoon.reflect.declaration.CtRecord;
import spoon.reflect.declaration.CtSealable;
import spoon.reflect.declaration.CtType;
import spoon.reflect.declaration.ModifierKind;
import spoon.reflect.reference.CtExecutableReference;
import spoon.reflect.reference.CtTypeReference;
import spoon.reflect.visitor.filter.TypeFilter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public class SpoonGraphIndexer {

    private static final Map<String, String> HTTP_ANNOTATIONS = Map.of(
            "GetMapping", "GET",
            "PostMapping", "POST",
            "PutMapping", "PUT",
            "DeleteMapping", "DELETE",
            "PatchMapping", "PATCH",
            "RequestMapping", "ANY");

    public GraphDelta index(Path workspaceRoot, List<Path> changedFiles, List<String> deletedRelativePaths) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        List<Path> files = new ArrayList<>();
        for (Path file : changedFiles) {
            Path absolute = file.isAbsolute() ? file.normalize() : root.resolve(file).normalize();
            if (Files.isRegularFile(absolute) && absolute.toString().endsWith(".java")) {
                files.add(absolute);
            }
        }
        List<IndexedFileDelta> upserted = new ArrayList<>();
        if (!files.isEmpty()) {
            CtModel model = SpoonSupport.buildModel(files);
            Map<String, List<CtType<?>>> byFile = new LinkedHashMap<>();
            for (CtType<?> type : model.getAllTypes()) {
                if (type.getPosition().isValidPosition() && type.getPosition().getFile() != null) {
                    String key = type.getPosition().getFile().toPath().toAbsolutePath().normalize().toString();
                    byFile.computeIfAbsent(key, k -> new ArrayList<>()).add(type);
                }
            }
            for (Path file : files) {
                List<CtType<?>> types = byFile.getOrDefault(file.toString(), List.of());
                upserted.add(indexFile(root, file, types));
            }
        }
        return new GraphDelta(upserted, deletedRelativePaths);
    }

    private IndexedFileDelta indexFile(Path root, Path file, List<CtType<?>> types) {
        String relative = root.relativize(file).toString().replace(File.separatorChar, '/');
        Map<String, GraphNode> nodes = new LinkedHashMap<>();
        Set<GraphEdge> edges = new LinkedHashSet<>();
        for (CtType<?> type : types) {
            indexType(relative, type, nodes, edges);
        }
        return new IndexedFileDelta(relative, sha256(file), new ArrayList<>(nodes.values()), new ArrayList<>(edges));
    }

    private void indexType(String relative, CtType<?> type, Map<String, GraphNode> nodes, Set<GraphEdge> edges) {
        String typeId = type.getQualifiedName();
        Map<String, String> metadata = new TreeMap<>();
        NodeKind kind = classify(type, metadata, edges);
        String classPath = classLevelPath(type);
        if (kind == NodeKind.ENDPOINT && !classPath.isEmpty()) {
            metadata.put("httpPath", joinPath(classPath, ""));
        }

        nodes.put(typeId, new GraphNode(typeId, kind, type.getSimpleName(), relative,
                SpoonSupport.line(type), endLine(type), typeSignature(type), metadata));

        for (CtTypeReference<?> iface : type.getSuperInterfaces()) {
            edges.add(new GraphEdge(typeId, iface.getQualifiedName(), EdgeKind.IMPLEMENTS));
            if (kind == NodeKind.REPOSITORY && iface.getSimpleName().endsWith("Repository")
                    && !iface.getActualTypeArguments().isEmpty()) {
                edges.add(new GraphEdge(typeId, iface.getActualTypeArguments().get(0).getQualifiedName(),
                        EdgeKind.TOUCHES_TABLE));
            }
        }
        if (type instanceof CtClass<?> ctClass && ctClass.getSuperclass() != null) {
            edges.add(new GraphEdge(typeId, ctClass.getSuperclass().getQualifiedName(), EdgeKind.IMPLEMENTS));
        }

        for (CtField<?> field : type.getFields()) {
            addPortEdge(typeId, field.getType(), edges);
        }

        boolean controller = SpoonSupport.hasAnnotation(type, "RestController")
                || SpoonSupport.hasAnnotation(type, "Controller");

        for (CtMethod<?> method : type.getMethods()) {
            if (method.isPrivate()) {
                continue;
            }
            indexMethod(relative, type, typeId, method, controller, classPath, nodes, edges);
        }
        if (type instanceof CtClass<?> ctClass) {
            for (var constructor : ctClass.getConstructors()) {
                for (CtParameter<?> parameter : constructor.getParameters()) {
                    addPortEdge(typeId, parameter.getType(), edges);
                }
            }
        }
        for (CtType<?> nested : type.getNestedTypes()) {
            indexType(relative, nested, nodes, edges);
        }
    }

    private void indexMethod(String relative, CtType<?> owner, String typeId, CtMethod<?> method, boolean controller,
                             String classPath, Map<String, GraphNode> nodes, Set<GraphEdge> edges) {
        String methodId = methodId(owner.getQualifiedName(), method);
        Map<String, String> metadata = new TreeMap<>();
        NodeKind kind = NodeKind.METHOD;
        String[] http = httpMapping(method);
        if (controller && http != null) {
            kind = NodeKind.ENDPOINT;
            String fullPath = joinPath(classPath, http[1]);
            metadata.put("httpMethod", http[0]);
            metadata.put("httpPath", fullPath);
        }
        nodes.put(methodId, new GraphNode(methodId, kind, method.getSimpleName(), relative,
                SpoonSupport.line(method), endLine(method), methodSignature(method), metadata));
        if (kind == NodeKind.ENDPOINT) {
            edges.add(new GraphEdge(typeId, methodId, EdgeKind.EXPOSES_HTTP));
        }

        for (CtParameter<?> parameter : method.getParameters()) {
            if (parameter.getType() != null) {
                edges.add(new GraphEdge(methodId, parameter.getType().getQualifiedName(), EdgeKind.ACCEPTS_TYPE));
                addPortEdge(typeId, parameter.getType(), edges);
            }
        }
        if (method.getType() != null && !method.getType().getQualifiedName().equals("void")) {
            edges.add(new GraphEdge(methodId, method.getType().getQualifiedName(), EdgeKind.RETURNS_TYPE));
        }

        for (CtInvocation<?> invocation : method.getElements(new TypeFilter<>(CtInvocation.class))) {
            CtExecutableReference<?> executable = invocation.getExecutable();
            CtTypeReference<?> declaring = executable.getDeclaringType() != null
                    ? executable.getDeclaringType()
                    : SpoonSupport.targetType(invocation);
            if (declaring == null) {
                continue;
            }
            String calleeId = declaring.getQualifiedName() + "#" + executable.getSimpleName()
                    + "(" + referenceParams(executable) + ")";
            edges.add(new GraphEdge(methodId, calleeId, EdgeKind.CALLS));
        }
    }

    private void addPortEdge(String typeId, CtTypeReference<?> reference, Set<GraphEdge> edges) {
        if (reference == null) {
            return;
        }
        CtType<?> declaration = reference.getTypeDeclaration();
        if (declaration != null && SpoonSupport.hasAnnotation(declaration, "EffectPort")) {
            edges.add(new GraphEdge(typeId, reference.getQualifiedName(), EdgeKind.USES_PORT));
        }
    }

    private NodeKind classify(CtType<?> type, Map<String, String> metadata, Set<GraphEdge> edges) {
        if (SpoonSupport.hasAnnotation(type, "EffectPort")) {
            return NodeKind.EFFECT_PORT;
        }
        if (SpoonSupport.hasAnnotation(type, "Entity") || SpoonSupport.hasAnnotation(type, "Table")) {
            CtAnnotation<?> table = SpoonSupport.findAnnotation(type, "Table");
            String tableName = SpoonSupport.annotationValue(table, "name");
            if (tableName != null && !tableName.isBlank()) {
                metadata.put("tableName", tableName);
                edges.add(new GraphEdge(type.getQualifiedName(), "table:" + tableName, EdgeKind.TOUCHES_TABLE));
            }
            return NodeKind.ENTITY;
        }
        if (SpoonSupport.hasAnnotation(type, "Service")) {
            return NodeKind.SERVICE;
        }
        if (SpoonSupport.hasAnnotation(type, "Repository") || extendsRepository(type)) {
            return NodeKind.REPOSITORY;
        }
        if (SpoonSupport.hasAnnotation(type, "RestController") || SpoonSupport.hasAnnotation(type, "Controller")) {
            metadata.put("stereotype", "controller");
            return NodeKind.ENDPOINT;
        }
        if (type instanceof CtRecord) {
            return NodeKind.RECORD_DTO;
        }
        if (type.getModifiers().contains(ModifierKind.SEALED)) {
            metadata.put("sealed", "true");
            if (type instanceof CtSealable sealed && !sealed.getPermittedTypes().isEmpty()) {
                List<String> permitted = new ArrayList<>();
                sealed.getPermittedTypes().forEach(p -> permitted.add(p.getQualifiedName()));
                metadata.put("permits", String.join(",", permitted));
            }
        }
        if (type.isInterface()) {
            metadata.put("interface", "true");
        }
        return NodeKind.CLASS;
    }

    private boolean extendsRepository(CtType<?> type) {
        if (!type.isInterface()) {
            return false;
        }
        for (CtTypeReference<?> iface : type.getSuperInterfaces()) {
            if (iface.getSimpleName().endsWith("Repository")) {
                return true;
            }
        }
        return false;
    }

    private String classLevelPath(CtType<?> type) {
        CtAnnotation<?> mapping = SpoonSupport.findAnnotation(type, "RequestMapping");
        return mapping == null ? "" : annotationPath(mapping);
    }

    private String[] httpMapping(CtMethod<?> method) {
        for (Map.Entry<String, String> entry : HTTP_ANNOTATIONS.entrySet()) {
            CtAnnotation<?> annotation = SpoonSupport.findAnnotation(method, entry.getKey());
            if (annotation != null) {
                String verb = entry.getValue();
                if (verb.equals("ANY")) {
                    String methodValue = SpoonSupport.annotationValue(annotation, "method");
                    if (methodValue != null && !methodValue.isBlank()) {
                        verb = SpoonSupport.simpleName(methodValue).replaceAll("[{}\"\\s]", "");
                    }
                }
                return new String[]{verb, annotationPath(annotation)};
            }
        }
        return null;
    }

    private String annotationPath(CtAnnotation<?> annotation) {
        for (String key : new String[]{"value", "path"}) {
            String raw = SpoonSupport.annotationValue(annotation, key);
            if (raw != null && !raw.isBlank()) {
                return raw.replace("\"", "").trim();
            }
        }
        return "";
    }

    private String joinPath(String base, String sub) {
        String b = trim(base);
        String s = trim(sub);
        String joined = (b.isEmpty() ? "" : "/" + b) + (s.isEmpty() ? "" : "/" + s);
        return joined.isEmpty() ? "/" : joined;
    }

    private String trim(String path) {
        String result = path;
        while (result.startsWith("/")) {
            result = result.substring(1);
        }
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    static String methodId(String ownerFqn, CtExecutable<?> method) {
        List<String> params = new ArrayList<>();
        for (CtParameter<?> parameter : method.getParameters()) {
            params.add(parameter.getType().getQualifiedName());
        }
        return ownerFqn + "#" + method.getSimpleName() + "(" + String.join(",", params) + ")";
    }

    private static String referenceParams(CtExecutableReference<?> executable) {
        List<String> params = new ArrayList<>();
        for (CtTypeReference<?> parameter : executable.getParameters()) {
            params.add(parameter.getQualifiedName());
        }
        return String.join(",", params);
    }

    private String typeSignature(CtType<?> type) {
        String keyword = type instanceof CtRecord ? "record"
                : type.isInterface() ? "interface" : type.isEnum() ? "enum" : "class";
        return keyword + " " + type.getQualifiedName();
    }

    private String methodSignature(CtMethod<?> method) {
        List<String> params = new ArrayList<>();
        for (CtParameter<?> parameter : method.getParameters()) {
            params.add(parameter.getType().getSimpleName() + " " + parameter.getSimpleName());
        }
        String returnType = method.getType() == null ? "void" : method.getType().getSimpleName();
        return returnType + " " + method.getSimpleName() + "(" + String.join(", ", params) + ")";
    }

    private int endLine(CtElement element) {
        return element.getPosition().isValidPosition() ? element.getPosition().getEndLine() : 0;
    }

    private String sha256(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException("Cannot hash " + file, e);
        }
    }
}
