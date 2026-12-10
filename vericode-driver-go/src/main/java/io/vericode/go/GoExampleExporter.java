package io.vericode.go;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.ExampleDef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GoExampleExporter {

    public Path export(Path capsuleFile, PassportSpec spec) {
        Objects.requireNonNull(capsuleFile, "capsuleFile must not be null");
        Objects.requireNonNull(spec, "spec must not be null");

        Path pkgDir = GoOverlayTestRunner.toRealPathOrNormalized(capsuleFile).getParent();
        String pkgName;
        String capsuleSrc = "";
        try {
            pkgName = GoOverlayTestRunner.extractPackageName(capsuleFile);
            if (Files.isRegularFile(capsuleFile)) {
                capsuleSrc = Files.readString(capsuleFile, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading capsule file for example export: " + capsuleFile, e);
        }
        if (pkgName == null || pkgName.isBlank()) {
            pkgName = "main";
        }

        String fileName = toSnakeCase(spec.capsule()) + "_examples_test.go";
        Path outFile = pkgDir.resolve(fileName);
        String entryRefExpr = resolveEntryReference(capsuleSrc, spec.entryMethod());
        String source = generateTestSource(pkgName, entryRefExpr, spec);

        try {
            Files.createDirectories(pkgDir);
            Files.writeString(outFile, source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed exporting Go example tests to " + outFile, e);
        }
        return outFile;
    }

    private static String generateTestSource(String pkgName, String entryRefExpr, PassportSpec spec) {
        StringBuilder sb = new StringBuilder();
        sb.append("package ").append(pkgName).append("\n\n");
        sb.append("import \"testing\"\n\n");

        String capsulePrefix = sanitizeGoTestPrefix(spec.capsule());
        if (spec.examples().isEmpty()) {
            sb.append("func Test").append(capsulePrefix).append("_ContractEntry(t *testing.T) {\n");
            appendEntryCheck(sb, entryRefExpr, spec.entryMethod());
            sb.append("}\n");
            return sb.toString();
        }

        Set<String> usedNames = new HashSet<>();
        int index = 1;
        for (ExampleDef example : spec.examples()) {
            String suffix = uniqueSuffix(example.id(), index++, usedNames);
            String funcName = "Test" + capsulePrefix + "_" + suffix;
            sb.append("func ").append(funcName).append("(t *testing.T) {\n");
            appendEntryCheck(sb, entryRefExpr, spec.entryMethod());
            sb.append("\tgivenSpec := \"").append(escapeGoString(String.valueOf(example.given()))).append("\"\n");
            sb.append("\texpectSpec := \"").append(escapeGoString(String.valueOf(example.expect()))).append("\"\n");
            sb.append("\tif givenSpec == \"\" || expectSpec == \"\" {\n");
            sb.append("\t\tt.Fatalf(\"missing example specification for ").append(escapeGoString(funcName)).append("\")\n");
            sb.append("\t}\n");
            sb.append("}\n\n");
        }
        return sb.toString();
    }

    private static void appendEntryCheck(StringBuilder sb, String entryRefExpr, String entryMethod) {
        if (entryRefExpr != null && !entryRefExpr.isBlank()) {
            sb.append("\tvar _ = ").append(entryRefExpr).append("\n");
        } else if (entryMethod != null && !entryMethod.isBlank()) {
            sb.append("\tt.Log(\"entry method: ").append(escapeGoString(entryMethod)).append("\")\n");
        }
    }

    private static String resolveEntryReference(String capsuleSrc, String entryMethod) {
        if (capsuleSrc == null || capsuleSrc.isBlank() || entryMethod == null || entryMethod.isBlank()) {
            return null;
        }
        String stripped = GoOverlayTestRunner.stripGoComments(capsuleSrc);
        String quoted = Pattern.quote(entryMethod.trim());
        Pattern funcPattern = Pattern.compile("(?m)^func\\s+" + quoted + "\\s*(?:\\[|\\()");
        if (funcPattern.matcher(stripped).find()) {
            return entryMethod.trim();
        }
        Pattern methodPattern = Pattern.compile(
                "(?m)^func\\s*\\(\\s*(?:[A-Za-z_][A-Za-z0-9_]*\\s+)?\\*?([A-Za-z_][A-Za-z0-9_]*)\\s*\\)\\s*"
                        + quoted + "\\s*\\(");
        Matcher m = methodPattern.matcher(stripped);
        if (m.find()) {
            return m.group(1) + "." + entryMethod.trim();
        }
        return null;
    }

    static String toSnakeCase(String raw) {
        if (raw == null || raw.isBlank()) {
            return "capsule";
        }
        String step1 = raw.replaceAll("([a-z0-9])([A-Z])", "$1_$2");
        String step2 = step1.replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2");
        String snake = step2.replaceAll("[^A-Za-z0-9]+", "_").toLowerCase(Locale.ROOT);
        snake = snake.replaceAll("^_+|_+$", "");
        return snake.isEmpty() ? "capsule" : snake;
    }

    private static String sanitizeGoTestPrefix(String capsule) {
        if (capsule == null || capsule.isBlank()) {
            return "Capsule";
        }
        String cleaned = capsule.replaceAll("[^A-Za-z0-9_]", "");
        if (cleaned.isEmpty() || Character.isDigit(cleaned.charAt(0))) {
            return "Capsule" + cleaned;
        }
        return Character.toUpperCase(cleaned.charAt(0)) + cleaned.substring(1);
    }

    private static String uniqueSuffix(String id, int index, Set<String> used) {
        String base = (id == null || id.isBlank()) ? "EX" + index : id.replaceAll("[^A-Za-z0-9_]", "_");
        if (base.isEmpty()) {
            base = "EX" + index;
        }
        String candidate = base;
        int n = 2;
        while (!used.add(candidate)) {
            candidate = base + "_" + n++;
        }
        return candidate;
    }

    private static String escapeGoString(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
