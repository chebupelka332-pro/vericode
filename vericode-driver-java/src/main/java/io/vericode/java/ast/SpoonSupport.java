package io.vericode.java.ast;

import spoon.Launcher;
import spoon.reflect.CtModel;
import spoon.reflect.code.CtExpression;
import spoon.reflect.code.CtFieldRead;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.code.CtLiteral;
import spoon.reflect.code.CtNewArray;
import spoon.reflect.code.CtTypeAccess;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtType;
import spoon.reflect.reference.CtTypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class SpoonSupport {

    private SpoonSupport() {
    }

    static CtModel buildModel(List<Path> files) {
        Launcher launcher = new Launcher();
        launcher.getEnvironment().setComplianceLevel(21);
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setCommentEnabled(false);
        launcher.getEnvironment().setIgnoreDuplicateDeclarations(true);
        launcher.getEnvironment().setShouldCompile(false);
        launcher.getEnvironment().setLevel("OFF");
        for (Path file : files) {
            launcher.addInputResource(file.toAbsolutePath().toString());
        }
        return launcher.buildModel();
    }

    static boolean hasAnnotation(CtElement element, String simpleName) {
        return findAnnotation(element, simpleName) != null;
    }

    static CtAnnotation<?> findAnnotation(CtElement element, String simpleName) {
        for (CtAnnotation<?> annotation : element.getAnnotations()) {
            if (annotation.getAnnotationType() != null
                    && annotation.getAnnotationType().getSimpleName().equals(simpleName)) {
                return annotation;
            }
        }
        return null;
    }

    static String annotationValue(CtAnnotation<?> annotation, String key) {
        if (annotation == null) {
            return null;
        }
        CtExpression<?> expr = annotation.getValues().get(key);
        if (expr == null) {
            return null;
        }
        return extractExpressionText(expr);
    }

    private static String extractExpressionText(CtExpression<?> expr) {
        if (expr instanceof CtLiteral<?> literal) {
            Object value = literal.getValue();
            return value == null ? null : String.valueOf(value);
        }
        if (expr instanceof CtNewArray<?> array) {
            List<String> parts = new ArrayList<>();
            for (CtExpression<?> element : array.getElements()) {
                String text = extractExpressionText(element);
                if (text != null && !text.isEmpty()) {
                    parts.add(text);
                }
            }
            return parts.isEmpty() ? null : String.join(",", parts);
        }
        if (expr instanceof CtFieldRead<?> fieldRead && fieldRead.getVariable() != null) {
            return fieldRead.getVariable().getSimpleName();
        }
        String raw = expr.toString();
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
            return raw.substring(1, raw.length() - 1);
        }
        return raw;
    }

    static CtTypeReference<?> targetType(CtInvocation<?> invocation) {
        CtExpression<?> target = invocation.getTarget();
        if (target == null) {
            return null;
        }
        if (target instanceof CtTypeAccess<?> typeAccess) {
            return typeAccess.getAccessedType();
        }
        return target.getType();
    }

    static String targetSimpleName(CtInvocation<?> invocation) {
        CtTypeReference<?> type = targetType(invocation);
        if (type != null) {
            return type.getSimpleName();
        }
        CtExpression<?> target = invocation.getTarget();
        return target == null ? "" : simpleName(target.toString());
    }

    static int line(CtElement element) {
        return element.getPosition().isValidPosition() ? element.getPosition().getLine() : 0;
    }

    static String simpleName(String qualified) {
        if (qualified == null) {
            return "";
        }
        int dot = qualified.lastIndexOf('.');
        return dot < 0 ? qualified : qualified.substring(dot + 1);
    }

    static CtType<?> topLevel(CtElement element) {
        CtType<?> parent = element instanceof CtType<?> t ? t : element.getParent(CtType.class);
        while (parent != null && parent.getDeclaringType() != null) {
            parent = parent.getDeclaringType();
        }
        return parent;
    }
}
