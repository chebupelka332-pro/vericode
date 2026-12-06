package io.vericode.java.shadow;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.ExampleDef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

public class JUnit5ExampleExporter {

    public Path export(Path workspaceRoot, String testSourceRoot, PassportSpec spec) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        String effectiveTestRoot = testSourceRoot == null || testSourceRoot.isBlank()
                ? "src/test/java"
                : trimSlashes(testSourceRoot);

        String targetFqn = spec.targetClass();
        String pkg = packageOf(targetFqn);
        String targetSimple = simpleName(targetFqn);
        String className = sanitizeClassName(spec.capsule()) + "ExamplesTest";

        Path outDir = pkg.isEmpty()
                ? root.resolve(effectiveTestRoot)
                : root.resolve(effectiveTestRoot).resolve(pkg.replace('.', '/'));
        Path outFile = outDir.resolve(className + ".java");

        String source = generateTestSource(pkg, className, targetSimple, spec);
        try {
            Files.createDirectories(outDir);
            Files.writeString(outFile, source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to export JUnit 5 example test: " + outFile, e);
        }
        return outFile;
    }

    private static String generateTestSource(String pkg, String className, String targetSimple, PassportSpec spec) {
        StringBuilder sb = new StringBuilder();
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append(";\n\n");
        }
        sb.append("import org.junit.jupiter.api.DisplayName;\n");
        sb.append("import org.junit.jupiter.api.Test;\n\n");
        sb.append("import java.util.Arrays;\n\n");
        sb.append("import static org.junit.jupiter.api.Assertions.assertFalse;\n");
        sb.append("import static org.junit.jupiter.api.Assertions.assertTrue;\n\n");
        sb.append("class ").append(className).append(" {\n\n");

        if (spec.examples().isEmpty()) {
            sb.append("    @Test\n");
            sb.append("    @DisplayName(\"Contract entry method exists on ").append(escapeJava(targetSimple)).append("\")\n");
            sb.append("    void contractEntryMethodExists() {\n");
            sb.append("        boolean hasEntry = Arrays.stream(").append(targetSimple).append(".class.getMethods())\n");
            sb.append("                .anyMatch(m -> m.getName().equals(\"").append(escapeJava(spec.entryMethod())).append("\"));\n");
            sb.append("        assertTrue(hasEntry, \"Missing entry method ").append(escapeJava(spec.entryMethod())).append("\");\n");
            sb.append("    }\n");
        } else {
            Set<String> usedNames = new HashSet<>();
            int idx = 1;
            for (ExampleDef example : spec.examples()) {
                String methodName = uniqueMethodName(example.id(), idx++, usedNames);
                String display = (example.id() == null ? "EX" : example.id())
                        + (example.description() == null || example.description().isBlank()
                        ? "" : ": " + example.description());
                sb.append("    @Test\n");
                sb.append("    @DisplayName(\"").append(escapeJava(display)).append("\")\n");
                sb.append("    void ").append(methodName).append("() {\n");
                sb.append("        boolean hasEntry = Arrays.stream(").append(targetSimple).append(".class.getMethods())\n");
                sb.append("                .anyMatch(m -> m.getName().equals(\"").append(escapeJava(spec.entryMethod())).append("\"));\n");
                sb.append("        assertTrue(hasEntry, \"Missing entry method ").append(escapeJava(spec.entryMethod())).append("\");\n");
                sb.append("        String givenSpec = \"").append(escapeJava(String.valueOf(example.given()))).append("\";\n");
                sb.append("        String expectSpec = \"").append(escapeJava(String.valueOf(example.expect()))).append("\";\n");
                sb.append("        assertFalse(givenSpec.isEmpty());\n");
                sb.append("        assertFalse(expectSpec.isEmpty());\n");
                sb.append("    }\n\n");
            }
        }
        sb.append("}\n");
        return sb.toString();
    }

    private static String uniqueMethodName(String id, int index, Set<String> used) {
        String base = id == null || id.isBlank() ? "example" + index : id.replaceAll("[^A-Za-z0-9_]", "_");
        if (!Character.isJavaIdentifierStart(base.charAt(0))) {
            base = "ex_" + base;
        }
        base = Character.toLowerCase(base.charAt(0)) + base.substring(1);
        String candidate = base;
        int suffix = 2;
        while (!used.add(candidate)) {
            candidate = base + "_" + suffix++;
        }
        return candidate;
    }

    private static String sanitizeClassName(String capsule) {
        if (capsule == null || capsule.isBlank()) {
            return "Capsule";
        }
        String cleaned = capsule.replaceAll("[^A-Za-z0-9_]", "");
        if (cleaned.isEmpty() || !Character.isJavaIdentifierStart(cleaned.charAt(0))) {
            return "Capsule" + cleaned;
        }
        return Character.toUpperCase(cleaned.charAt(0)) + cleaned.substring(1);
    }

    private static String packageOf(String fqn) {
        int dot = fqn == null ? -1 : fqn.lastIndexOf('.');
        return dot > 0 ? fqn.substring(0, dot) : "";
    }

    private static String simpleName(String fqn) {
        int dot = fqn == null ? -1 : fqn.lastIndexOf('.');
        return dot >= 0 ? fqn.substring(dot + 1) : (fqn == null ? "" : fqn);
    }

    private static String trimSlashes(String value) {
        String s = value.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String escapeJava(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
