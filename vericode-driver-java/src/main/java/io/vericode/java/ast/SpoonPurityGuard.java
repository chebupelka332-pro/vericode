package io.vericode.java.ast;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import spoon.reflect.CtModel;
import spoon.reflect.code.BinaryOperatorKind;
import spoon.reflect.code.CtAssert;
import spoon.reflect.code.CtBinaryOperator;
import spoon.reflect.code.CtCase;
import spoon.reflect.code.CtCatch;
import spoon.reflect.code.CtConditional;
import spoon.reflect.code.CtConstructorCall;
import spoon.reflect.code.CtDo;
import spoon.reflect.code.CtExpression;
import spoon.reflect.code.CtFieldRead;
import spoon.reflect.code.CtFor;
import spoon.reflect.code.CtForEach;
import spoon.reflect.code.CtIf;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.code.CtLiteral;
import spoon.reflect.code.CtLoop;
import spoon.reflect.code.CtSwitch;
import spoon.reflect.code.CtSwitchExpression;
import spoon.reflect.code.CtThisAccess;
import spoon.reflect.code.CtWhile;
import spoon.reflect.cu.CompilationUnit;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtEnumValue;
import spoon.reflect.declaration.CtField;
import spoon.reflect.declaration.CtImport;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtRecord;
import spoon.reflect.declaration.CtType;
import spoon.reflect.reference.CtTypeReference;
import spoon.reflect.visitor.filter.TypeFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class SpoonPurityGuard {

    private static final Pattern PORT_DECLARATION =
            Pattern.compile("@EffectPort\\b[^;{]*?\\binterface\\s+(\\w+)");
    private static final Set<String> TIME_TYPES = Set.of("Instant", "LocalDate", "LocalDateTime", "LocalTime",
            "ZonedDateTime", "OffsetDateTime", "OffsetTime", "Year", "YearMonth", "MonthDay");
    private static final List<String> IO_PREFIXES = List.of("java.io.", "java.nio.file.", "java.net.", "java.sql.");
    private static final List<String> FRAMEWORK_PREFIXES = List.of(
            "org.springframework.", "jakarta.persistence.", "javax.persistence.", "org.hibernate.", "lombok.");
    private static final List<String> REFLECTION_PREFIXES = List.of("java.lang.reflect.", "java.lang.invoke.");
    private static final Set<String> IMMUTABLE_STATIC_CONSTANTS = Set.of(
            "String", "BigDecimal", "BigInteger", "Boolean", "Byte", "Short", "Character",
            "Integer", "Long", "Float", "Double", "Enum");
    private static final Set<String> MUTATING_COLLECTION_METHODS = Set.of(
            "add", "addAll", "remove", "removeAll", "put", "putAll", "clear", "retainAll", "replaceAll", "sort");
    private static final List<String> SAFE_JDK_PREFIXES = List.of(
            "java.lang.", "java.math.", "java.time.", "java.util.");
    private static final Set<String> ASSERTION_PREFIXES = Set.of("assert", "verify", "fail");
    private static final int MAX_WIRING_COMPLEXITY = 4;

    public List<ViolationItem> checkCapsulePurity(Path workspaceRoot, Path capsuleJavaFile, PassportSpec spec) {
        return checkCapsulePurity(workspaceRoot, capsuleJavaFile, spec, VericodeConfig.defaults());
    }

    public List<ViolationItem> checkCapsulePurity(Path workspaceRoot, Path capsuleJavaFile, PassportSpec spec,
                                                  VericodeConfig config) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path file = resolve(root, capsuleJavaFile);
        String display = display(root, file);
        List<Path> modelFiles = collectSourceFiles(root, file, config);
        CtModel model = SpoonSupport.buildModel(modelFiles);
        Violations out = new Violations(display);
        Set<String> ports = discoverPorts(root, model, spec);
        Set<String> capsuleTypeNames = collectCapsuleTypeNames(model, file);
        Set<String> externalValueTypes = collectExternalValueTypes(model, file, ports);
        Set<String> signatureTypes = collectSignatureTypes(spec);

        for (CompilationUnit cu : model.getRootPackage().getFactory().CompilationUnit().getMap().values()) {
            if (isSameFile(cu.getFile(), file)) {
                checkImports(cu, out);
            }
        }
        for (CtType<?> type : model.getAllTypes()) {
            if (!type.getPosition().isValidPosition() || !isSameFile(type.getPosition().getFile(), file)) {
                continue;
            }
            checkFieldsAndMutators(type, out);
            checkNulls(type, config, out);
            checkNondeterminism(type, out);
            checkFrameworkReferences(type, out);
            checkPorts(type, spec, ports, capsuleTypeNames, externalValueTypes, signatureTypes, out);
            checkAntiCheat(type, out);
        }
        return out.items();
    }

    public List<ViolationItem> checkSpecHarnessCoverage(Path checkJavaFile, PassportSpec spec) {
        Path file = checkJavaFile.toAbsolutePath().normalize();
        CtModel model = SpoonSupport.buildModel(List.of(file));
        Set<String> covered = new HashSet<>();
        for (CtMethod<?> method : model.getElements(new TypeFilter<>(CtMethod.class))) {
            if (isDisabled(method)) {
                continue;
            }
            CtAnnotation<?> annotation = SpoonSupport.findAnnotation(method, "ChecksRule");
            if (annotation == null || method.getBody() == null || method.getBody().getStatements().isEmpty()) {
                continue;
            }
            if (usesAssume(method) || !hasAssertion(method)) {
                continue;
            }
            String value = SpoonSupport.annotationValue(annotation, "value");
            if (value != null && !value.isBlank()) {
                covered.add(value.trim());
            }
        }
        List<ViolationItem> violations = new ArrayList<>();
        for (RuleDef rule : spec.rules()) {
            if (!covered.contains(rule.id())) {
                violations.add(new ViolationItem(rule.id(), rule.text(), file.toString(), 1, Map.of(),
                        "Rule " + rule.id() + " is not referenced by any enabled @ChecksRule(\"" + rule.id()
                                + "\") method containing an assertion or verification call without Assume"));
            }
        }
        return violations;
    }

    public List<ViolationItem> checkAdapterWiringThinness(Path workspaceRoot, List<Path> sourceFiles, PassportSpec spec) {
        List<Path> files = new ArrayList<>();
        for (Path source : sourceFiles) {
            Path file = resolve(workspaceRoot, source);
            if (Files.isRegularFile(file)) {
                files.add(file);
            }
        }
        if (files.isEmpty()) {
            return List.of();
        }
        String targetFqn = spec.targetClass();
        String targetSimple = SpoonSupport.simpleName(targetFqn);
        CtModel model = SpoonSupport.buildModel(files);
        List<ViolationItem> violations = new ArrayList<>();
        Set<CtElement> seen = new HashSet<>();

        for (CtInvocation<?> invocation : model.getElements(new TypeFilter<>(CtInvocation.class))) {
            if (!invocation.getExecutable().getSimpleName().equals(spec.entryMethod())
                    || !targetsClass(invocation, targetFqn, targetSimple)) {
                continue;
            }
            CtType<?> caller = SpoonSupport.topLevel(invocation);
            if (caller == null || caller.getQualifiedName().equals(targetFqn)) {
                continue;
            }
            CtMethod<?> enclosing = invocation.getParent(CtMethod.class);
            CtElement scope = enclosing != null ? enclosing : caller;
            if (!seen.add(scope)) {
                continue;
            }
            String where = display(workspaceRoot, positionFile(scope, files));
            String name = enclosing != null ? enclosing.getSimpleName() : caller.getSimpleName();
            int complexity = cyclomaticComplexity(scope, spec);
            if (complexity > MAX_WIRING_COMPLEXITY) {
                violations.add(new ViolationItem("VC-WIRE-01",
                        "Adapter calling " + targetFqn + "." + spec.entryMethod() + " must have cyclomatic complexity <= "
                                + MAX_WIRING_COMPLEXITY,
                        where, SpoonSupport.line(scope), Map.of("complexity", complexity, "method", name),
                        "Move branching business logic into the capsule; keep only DTO mapping and a switch over Result"));
            }
            if (!scope.getElements(new TypeFilter<>(CtLoop.class)).isEmpty()) {
                violations.add(new ViolationItem("VC-WIRE-02",
                        "Adapter calling " + targetFqn + "." + spec.entryMethod() + " must not contain loops",
                        where, SpoonSupport.line(scope), Map.of("method", name),
                        "Remove for/while/do loops from the adapter; iterate inside the capsule"));
            }
        }
        return violations;
    }

    private boolean targetsClass(CtInvocation<?> invocation, String fqn, String simple) {
        CtTypeReference<?> type = SpoonSupport.targetType(invocation);
        if (type == null) {
            return false;
        }
        return type.getQualifiedName().equals(fqn) || type.getSimpleName().equals(simple);
    }

    static int cyclomaticComplexity(CtElement scope, PassportSpec spec) {
        int complexity = 1;
        complexity += scope.getElements(new TypeFilter<>(CtIf.class)).size();
        complexity += scope.getElements(new TypeFilter<>(CtConditional.class)).size();
        complexity += scope.getElements(new TypeFilter<>(CtFor.class)).size();
        complexity += scope.getElements(new TypeFilter<>(CtForEach.class)).size();
        complexity += scope.getElements(new TypeFilter<>(CtWhile.class)).size();
        complexity += scope.getElements(new TypeFilter<>(CtDo.class)).size();
        complexity += scope.getElements(new TypeFilter<>(CtCatch.class)).size();

        String resultWrapper = spec != null && spec.signature() != null && spec.signature().resultWrapper() != null
                ? SpoonSupport.simpleName(spec.signature().resultWrapper().replaceAll("<[^>]*>", "").trim())
                : "Result";

        for (CtCase<?> ctCase : scope.getElements(new TypeFilter<>(CtCase.class))) {
            if (ctCase.getCaseExpression() == null && ctCase.getCaseExpressions().isEmpty()) {
                continue;
            }
            if (isResultSwitchCase(ctCase, resultWrapper)) {
                continue;
            }
            complexity++;
        }
        for (CtBinaryOperator<?> op : scope.getElements(new TypeFilter<>(CtBinaryOperator.class))) {
            if (op.getKind() == BinaryOperatorKind.AND || op.getKind() == BinaryOperatorKind.OR) {
                complexity++;
            }
        }
        return complexity;
    }

    private static boolean isResultSwitchCase(CtCase<?> ctCase, String resultWrapperSimple) {
        CtExpression<?> selector = null;
        if (ctCase.getParent() instanceof CtSwitch<?> sw) {
            selector = sw.getSelector();
        } else if (ctCase.getParent() instanceof CtSwitchExpression<?, ?> swe) {
            selector = swe.getSelector();
        }
        if (selector == null || selector.getType() == null) {
            return false;
        }
        String typeName = selector.getType().getSimpleName();
        return typeName.equals(resultWrapperSimple) || typeName.endsWith("Result");
    }

    private boolean usesAssume(CtMethod<?> method) {
        for (CtInvocation<?> invocation : method.getElements(new TypeFilter<>(CtInvocation.class))) {
            String owner = SpoonSupport.targetSimpleName(invocation);
            String name = invocation.getExecutable().getSimpleName();
            if (owner.equals("Assume") || owner.equals("Assumptions") || name.startsWith("assume")) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAssertion(CtMethod<?> method) {
        if (!method.getElements(new TypeFilter<>(CtAssert.class)).isEmpty()) {
            return true;
        }
        for (CtInvocation<?> invocation : method.getElements(new TypeFilter<>(CtInvocation.class))) {
            String name = invocation.getExecutable().getSimpleName();
            for (String prefix : ASSERTION_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            if (SpoonSupport.targetSimpleName(invocation).equals("Verify")) {
                return true;
            }
        }
        return false;
    }

    private void checkImports(CompilationUnit cu, Violations out) {
        for (CtImport anImport : cu.getImports()) {
            String imported = extractImportName(anImport);
            String normalized = imported.endsWith(".*")
                    ? imported.substring(0, imported.length() - 1)
                    : (imported + ".");
            int line = SpoonSupport.line(anImport);
            for (String prefix : FRAMEWORK_PREFIXES) {
                if (normalized.startsWith(prefix)) {
                    out.add("VC-PURE-04", "Framework and ORM imports are forbidden inside a capsule", line,
                            "Remove import " + imported + "; capsule must be framework-free");
                }
            }
            for (String prefix : IO_PREFIXES) {
                if (normalized.startsWith(prefix) && !imported.equals("java.io.Serializable")) {
                    out.add("VC-PURE-03", "Direct I/O is forbidden inside a capsule", line,
                            "Remove import " + imported + "; route I/O through an @EffectPort");
                }
            }
            for (String prefix : REFLECTION_PREFIXES) {
                if (normalized.startsWith(prefix)) {
                    out.add("VC-ANTI-01", "Reflection is forbidden inside a capsule", line,
                            "Remove import " + imported);
                }
            }
        }
    }

    private String extractImportName(CtImport anImport) {
        if (anImport.getReference() != null) {
            return anImport.getReference().toString();
        }
        String raw = anImport.toString().trim();
        if (raw.startsWith("import ")) {
            raw = raw.substring("import ".length()).trim();
        }
        if (raw.startsWith("static ")) {
            raw = raw.substring("static ".length()).trim();
        }
        if (raw.endsWith(";")) {
            raw = raw.substring(0, raw.length() - 1).trim();
        }
        return raw;
    }

    private void checkFieldsAndMutators(CtType<?> type, Violations out) {
        for (CtField<?> field : type.getElements(new TypeFilter<>(CtField.class))) {
            boolean recordComponent = field.getDeclaringType() instanceof CtRecord && !field.isStatic();
            if (field.isImplicit() || field instanceof CtEnumValue<?> || recordComponent
                    || field.getDeclaringType().isInterface()) {
                continue;
            }
            if (!field.isFinal()) {
                out.add("VC-PURE-01", "Capsule fields must be final and immutable", SpoonSupport.line(field),
                        "Make field '" + field.getSimpleName() + "' final or pass state through method parameters");
                continue;
            }
            if (field.isStatic() && !isAllowedStaticConstant(field.getType())) {
                out.add("VC-PURE-01", "Static fields must be immutable constants", SpoonSupport.line(field),
                        "Static final field '" + field.getSimpleName() + "' must be a primitive, String, BigDecimal, or Enum");
            }
        }
        for (CtInvocation<?> invocation : type.getElements(new TypeFilter<>(CtInvocation.class))) {
            String name = invocation.getExecutable().getSimpleName();
            if (name.length() > 3 && name.startsWith("set") && Character.isUpperCase(name.charAt(3))
                    && !invocation.getArguments().isEmpty() && !isBuilderTarget(invocation)) {
                out.add("VC-PURE-01", "Mutating setters are forbidden inside a capsule", SpoonSupport.line(invocation),
                        "Do not call " + name + "(...); build a new immutable value instead");
            } else if (MUTATING_COLLECTION_METHODS.contains(name) && invocation.getTarget() instanceof CtFieldRead<?>) {
                out.add("VC-PURE-01", "Mutating collection fields is forbidden inside a capsule", SpoonSupport.line(invocation),
                        "Do not mutate field via " + name + "(...); use immutable copies");
            }
        }
    }

    private boolean isAllowedStaticConstant(CtTypeReference<?> type) {
        if (type == null) {
            return false;
        }
        if (type.isPrimitive()) {
            return true;
        }
        if (IMMUTABLE_STATIC_CONSTANTS.contains(type.getSimpleName())) {
            return true;
        }
        CtType<?> decl = type.getTypeDeclaration();
        return decl != null && decl.isEnum();
    }

    private boolean isBuilderTarget(CtInvocation<?> invocation) {
        CtTypeReference<?> targetType = SpoonSupport.targetType(invocation);
        if (targetType != null && targetType.getSimpleName().endsWith("Builder")) {
            return true;
        }
        String target = SpoonSupport.targetSimpleName(invocation);
        return target.endsWith("Builder") || target.equals("builder");
    }

    private void checkNulls(CtType<?> type, VericodeConfig config, Violations out) {
        boolean allowBoundary = config == null || config.allowBoundaryNullable();
        for (CtLiteral<?> literal : type.getElements(new TypeFilter<>(CtLiteral.class))) {
            if (literal.getValue() != null) {
                continue;
            }
            CtElement parent = literal.getParent();
            boolean boundary = parent instanceof CtInvocation<?> inv && isOptionalOf(inv, "ofNullable");
            if (boundary && allowBoundary) {
                continue;
            }
            out.add("VC-PURE-02", "null literals are forbidden inside a capsule", SpoonSupport.line(literal),
                    "Use Optional, a sealed Result or an empty value instead of null");
        }
        if (!allowBoundary) {
            for (CtInvocation<?> invocation : type.getElements(new TypeFilter<>(CtInvocation.class))) {
                if (isOptionalOf(invocation, "ofNullable")) {
                    out.add("VC-PURE-02", "Optional.ofNullable is not allowed by the project configuration",
                            SpoonSupport.line(invocation), "Convert nullable values outside the capsule");
                }
            }
        }
    }

    private boolean isOptionalOf(CtInvocation<?> invocation, String method) {
        return invocation.getExecutable().getSimpleName().equals(method)
                && SpoonSupport.targetSimpleName(invocation).equals("Optional");
    }

    private void checkNondeterminism(CtType<?> type, Violations out) {
        for (CtInvocation<?> invocation : type.getElements(new TypeFilter<>(CtInvocation.class))) {
            String method = invocation.getExecutable().getSimpleName();
            String owner = SpoonSupport.targetSimpleName(invocation);
            String key = owner + "." + method;
            boolean bad = switch (key) {
                case "System.currentTimeMillis", "System.nanoTime", "UUID.randomUUID", "Math.random",
                     "CompletableFuture.supplyAsync", "CompletableFuture.runAsync" -> true;
                default -> owner.equals("Thread")
                        || (method.equals("now") && invocation.getArguments().isEmpty() && TIME_TYPES.contains(owner));
            };
            if (bad) {
                out.add("VC-PURE-03", "Non-deterministic environment access is forbidden inside a capsule",
                        SpoonSupport.line(invocation), "Do not call " + key + "(); inject a Clock/Random through an @EffectPort");
            }
        }
        for (CtConstructorCall<?> constructorCall : type.getElements(new TypeFilter<>(CtConstructorCall.class))) {
            String name = constructorCall.getType() == null ? "" : constructorCall.getType().getSimpleName();
            if (name.equals("Random") || name.equals("Thread") || name.equals("SecureRandom")) {
                out.add("VC-PURE-03", "Non-deterministic environment access is forbidden inside a capsule",
                        SpoonSupport.line(constructorCall), "Do not instantiate " + name);
            }
        }
        for (CtTypeReference<?> reference : type.getElements(new TypeFilter<>(CtTypeReference.class))) {
            if (!reference.getPosition().isValidPosition()) {
                continue;
            }
            String qualified = reference.getQualifiedName();
            for (String prefix : IO_PREFIXES) {
                if (qualified.startsWith(prefix) && !qualified.equals("java.io.Serializable")) {
                    out.add("VC-PURE-03", "Direct I/O is forbidden inside a capsule", SpoonSupport.line(reference),
                            "Do not use " + qualified + "; route I/O through an @EffectPort");
                }
            }
            if (qualified.equals("java.lang.Thread")) {
                out.add("VC-PURE-03", "Threads are forbidden inside a capsule", SpoonSupport.line(reference),
                        "Remove Thread usage");
            }
        }
    }

    private void checkFrameworkReferences(CtType<?> type, Violations out) {
        for (CtTypeReference<?> reference : type.getElements(new TypeFilter<>(CtTypeReference.class))) {
            String qualified = reference.getQualifiedName();
            for (String prefix : FRAMEWORK_PREFIXES) {
                if (qualified.startsWith(prefix)) {
                    int line = SpoonSupport.line(reference);
                    if (line == 0 && reference.getParent() != null) {
                        line = SpoonSupport.line(reference.getParent());
                    }
                    out.add("VC-PURE-04", "Framework and ORM types are forbidden inside a capsule",
                            line, "Do not use " + qualified);
                }
            }
        }
    }

    private void checkPorts(CtType<?> type, PassportSpec spec, Set<String> ports,
                            Set<String> capsuleTypeNames, Set<String> externalValueTypes,
                            Set<String> signatureTypes, Violations out) {
        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        for (EffectAllowance effect : spec.effects()) {
            allowed.computeIfAbsent(SpoonSupport.simpleName(effect.port()), k -> new HashSet<>()).addAll(effect.methods());
            allowed.computeIfAbsent(effect.port(), k -> new HashSet<>()).addAll(effect.methods());
        }
        for (CtInvocation<?> invocation : type.getElements(new TypeFilter<>(CtInvocation.class))) {
            CtExpression<?> target = invocation.getTarget();
            if (target == null || target instanceof CtThisAccess<?>) {
                continue;
            }
            CtTypeReference<?> targetType = SpoonSupport.targetType(invocation);
            String ownerSimple = SpoonSupport.targetSimpleName(invocation);
            String ownerQualified = targetType != null ? targetType.getQualifiedName() : ownerSimple;
            String method = invocation.getExecutable().getSimpleName();

            if (isAllowedNonPortOwner(ownerSimple, ownerQualified, targetType,
                    capsuleTypeNames, externalValueTypes, signatureTypes, ports)) {
                continue;
            }
            Set<String> methods = allowed.getOrDefault(ownerQualified, allowed.get(ownerSimple));
            if (methods == null || !methods.contains(method)) {
                out.add("VC-PURE-05", "Port call is not listed in the passport effects section",
                        SpoonSupport.line(invocation),
                        "Call to " + ownerSimple + "." + method + "() is not declared in effects; add it to the passport or remove it");
            }
        }
    }

    private boolean isAllowedNonPortOwner(String simple, String qualified, CtTypeReference<?> typeRef,
                                          Set<String> capsuleTypeNames, Set<String> externalValueTypes,
                                          Set<String> signatureTypes, Set<String> ports) {
        if (ports.contains(simple) || ports.contains(qualified)) {
            return false;
        }
        if (simple.isEmpty() || capsuleTypeNames.contains(simple) || capsuleTypeNames.contains(qualified)
                || externalValueTypes.contains(simple) || externalValueTypes.contains(qualified)
                || signatureTypes.contains(simple) || signatureTypes.contains(qualified)) {
            return true;
        }
        for (String prefix : SAFE_JDK_PREFIXES) {
            if (qualified.startsWith(prefix)) {
                return true;
            }
        }
        if (typeRef != null && typeRef.getTypeDeclaration() != null) {
            CtType<?> decl = typeRef.getTypeDeclaration();
            if (decl instanceof CtRecord || decl.isEnum()) {
                return true;
            }
        }
        return typeRef == null;
    }

    private void checkAntiCheat(CtType<?> type, Violations out) {
        for (CtAnnotation<?> annotation : type.getElements(new TypeFilter<>(CtAnnotation.class))) {
            String name = annotation.getAnnotationType() == null ? "" : annotation.getAnnotationType().getSimpleName();
            if (name.equals("SuppressWarnings") || name.equals("Disabled")) {
                out.add("VC-ANTI-01", "@" + name + " is forbidden inside a capsule", SpoonSupport.line(annotation),
                        "Remove @" + name + " and address the underlying issue");
            }
        }
        for (CtCatch ctCatch : type.getElements(new TypeFilter<>(CtCatch.class))) {
            if (ctCatch.getBody() == null || ctCatch.getBody().getStatements().isEmpty()) {
                out.add("VC-ANTI-01", "Empty catch blocks are forbidden inside a capsule", SpoonSupport.line(ctCatch),
                        "Handle the exception or map it to a Result error");
            }
        }
        for (CtInvocation<?> invocation : type.getElements(new TypeFilter<>(CtInvocation.class))) {
            String owner = SpoonSupport.targetSimpleName(invocation);
            String key = owner + "." + invocation.getExecutable().getSimpleName();
            if (key.equals("System.exit") || key.equals("Runtime.halt") || key.equals("Runtime.getRuntime")
                    || key.equals("Class.forName") || owner.equals("MethodHandles")) {
                out.add("VC-ANTI-01", "Forbidden construct inside a capsule: " + key, SpoonSupport.line(invocation),
                        "Remove " + key);
            }
        }
        for (CtTypeReference<?> reference : type.getElements(new TypeFilter<>(CtTypeReference.class))) {
            String qualified = reference.getQualifiedName();
            for (String prefix : REFLECTION_PREFIXES) {
                if (qualified.startsWith(prefix)) {
                    int line = SpoonSupport.line(reference);
                    if (line == 0 && reference.getParent() != null) {
                        line = SpoonSupport.line(reference.getParent());
                    }
                    out.add("VC-ANTI-01", "Reflection is forbidden inside a capsule", line, "Do not use " + qualified);
                }
            }
        }
    }

    private boolean isDisabled(CtMethod<?> method) {
        if (SpoonSupport.hasAnnotation(method, "Disabled")) {
            return true;
        }
        CtType<?> owner = method.getDeclaringType();
        while (owner != null) {
            if (SpoonSupport.hasAnnotation(owner, "Disabled")) {
                return true;
            }
            owner = owner.getDeclaringType();
        }
        return false;
    }

    private List<Path> collectSourceFiles(Path root, Path capsuleFile, VericodeConfig config) {
        Set<Path> files = new java.util.LinkedHashSet<>();
        files.add(capsuleFile);
        List<String> sourceRoots = config == null || config.sourceRoots().isEmpty()
                ? List.of("src/main/java")
                : config.sourceRoots();
        for (String sourceRoot : sourceRoots) {
            Path dir = root.resolve(sourceRoot).toAbsolutePath().normalize();
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(dir, 16)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".java"))
                        .map(p -> p.toAbsolutePath().normalize())
                        .forEach(files::add);
            } catch (IOException ignored) {
            }
        }
        return new ArrayList<>(files);
    }

    private boolean isSameFile(java.io.File candidate, Path target) {
        return candidate != null && candidate.toPath().toAbsolutePath().normalize().equals(target);
    }

    private Set<String> collectCapsuleTypeNames(CtModel model, Path capsuleFile) {
        Set<String> names = new HashSet<>();
        for (CtType<?> type : model.getAllTypes()) {
            if (type.getPosition().isValidPosition() && isSameFile(type.getPosition().getFile(), capsuleFile)) {
                names.add(type.getSimpleName());
                names.add(type.getQualifiedName());
            }
        }
        return names;
    }

    private Set<String> collectExternalValueTypes(CtModel model, Path capsuleFile, Set<String> ports) {
        Set<String> names = new HashSet<>();
        for (CtType<?> type : model.getAllTypes()) {
            if (type.getPosition().isValidPosition() && isSameFile(type.getPosition().getFile(), capsuleFile)) {
                continue;
            }
            if (ports.contains(type.getSimpleName()) || ports.contains(type.getQualifiedName())) {
                continue;
            }
            if (type instanceof CtRecord || type.isEnum()) {
                names.add(type.getSimpleName());
                names.add(type.getQualifiedName());
            }
        }
        return names;
    }

    private Set<String> collectSignatureTypes(PassportSpec spec) {
        Set<String> names = new HashSet<>();
        if (spec == null || spec.signature() == null) {
            return names;
        }
        addSigType(spec.signature().input(), names);
        addSigType(spec.signature().output(), names);
        addSigType(spec.signature().errors(), names);
        addSigType(spec.signature().resultWrapper(), names);
        return names;
    }

    private void addSigType(String raw, Set<String> names) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        for (String token : raw.replaceAll("[<>]", ",").split("[,|&]")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                names.add(trimmed);
                names.add(SpoonSupport.simpleName(trimmed));
            }
        }
    }

    private Set<String> discoverPorts(Path workspaceRoot, CtModel model, PassportSpec spec) {
        Set<String> ports = new HashSet<>();
        if (spec != null) {
            for (EffectAllowance effect : spec.effects()) {
                ports.add(SpoonSupport.simpleName(effect.port()));
                ports.add(effect.port());
            }
        }
        for (CtType<?> type : model.getAllTypes()) {
            collectAnnotatedPorts(type, ports);
        }
        Path root = workspaceRoot.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(root, 12)) {
            walk.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !isIgnored(root, p))
                    .forEach(p -> scanPortFile(p, ports));
        } catch (IOException ignored) {
            return ports;
        }
        return ports;
    }

    private void collectAnnotatedPorts(CtType<?> type, Set<String> ports) {
        if (SpoonSupport.hasAnnotation(type, "EffectPort")) {
            ports.add(type.getSimpleName());
            ports.add(type.getQualifiedName());
        }
        for (CtType<?> nested : type.getNestedTypes()) {
            collectAnnotatedPorts(nested, ports);
        }
    }

    private void scanPortFile(Path file, Set<String> ports) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (!text.contains("@EffectPort")) {
                return;
            }
            Matcher matcher = PORT_DECLARATION.matcher(text);
            while (matcher.find()) {
                ports.add(matcher.group(1));
            }
        } catch (IOException ignored) {
        }
    }

    private boolean isIgnored(Path root, Path file) {
        Path relative = root.relativize(file);
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            String name = relative.getName(i).toString();
            if (name.equals("build") || name.equals("target") || name.equals(".git") || name.equals(".vericode")
                    || name.equals(".agents") || name.equals("node_modules")) {
                return true;
            }
        }
        return false;
    }

    private Path resolve(Path workspaceRoot, Path file) {
        return (file.isAbsolute() ? file : workspaceRoot.resolve(file)).toAbsolutePath().normalize();
    }

    private String display(Path workspaceRoot, Path file) {
        Path root = workspaceRoot.toAbsolutePath().normalize();
        Path absolute = file.toAbsolutePath().normalize();
        return absolute.startsWith(root) ? root.relativize(absolute).toString().replace('\\', '/') : absolute.toString();
    }

    private Path positionFile(CtElement element, List<Path> fallback) {
        if (element.getPosition().isValidPosition() && element.getPosition().getFile() != null) {
            return element.getPosition().getFile().toPath();
        }
        return fallback.get(0);
    }

    private static final class Violations {
        private final String file;
        private final Map<String, ViolationItem> items = new LinkedHashMap<>();

        Violations(String file) {
            this.file = file;
        }

        void add(String ruleId, String ruleText, int line, String hint) {
            items.putIfAbsent(ruleId + ":" + line + ":" + hint,
                    new ViolationItem(ruleId, ruleText, file, line, Map.of(), hint));
        }

        List<ViolationItem> items() {
            return new ArrayList<>(items.values());
        }
    }
}
