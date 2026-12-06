package io.vericode.java.ast;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SpoonPurityGuardTest {

    @TempDir
    Path root;

    private final SpoonPurityGuard guard = new SpoonPurityGuard();

    private PassportSpec spec(List<EffectAllowance> effects, List<RuleDef> rules) {
        return new PassportSpec("refund", "com.acme.Refund", "execute", "intent",
                new SignatureSpec("Command", "Ok", "Err", "Result"), effects, rules, List.of());
    }

    private PassportSpec spec() {
        return spec(List.of(new EffectAllowance("PayPort", List.of("pay"))), List.of());
    }

    private Path write(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    private List<ViolationItem> capsule(String body) throws IOException {
        Path file = write("src/main/java/com/acme/Refund.java", "package com.acme;\n" + body);
        return guard.checkCapsulePurity(root, file, spec());
    }

    private List<String> ids(List<ViolationItem> items) {
        return items.stream().map(ViolationItem::ruleId).distinct().toList();
    }

    @Test
    void cleanRecordSealedResultAndPortCapsulePasses() throws IOException {
        write("src/main/java/com/acme/PayPort.java",
                "package com.acme;\n@EffectPort\npublic interface PayPort { int pay(int a); int audit(); }\n");
        List<ViolationItem> violations = capsule("""
                import java.math.BigDecimal;
                import java.util.List;
                import java.util.Optional;

                public final class Refund {
                    private static final int LIMIT = 10;
                    private static final BigDecimal ZERO = BigDecimal.ZERO;
                    private final PayPort port;

                    public record Command(String id, BigDecimal amount) { }
                    public sealed interface Result permits Ok, Err { }
                    public record Ok(int v) implements Result { }
                    public record Err(String m) implements Result { }

                    public Refund(PayPort port) { this.port = port; }

                    public Result execute(Command c, String raw) {
                        Optional<String> o = Optional.ofNullable(raw);
                        List<String> items = List.of("a", "b");
                        if (o.isEmpty() || c.amount().compareTo(ZERO) <= 0 || c.amount().intValue() > LIMIT) {
                            return new Err(items.get(0));
                        }
                        return new Ok(port.pay(c.amount().intValue()));
                    }
                }
                """);
        assertThat(violations).isEmpty();
    }

    @Test
    void pure01NonFinalStaticMutableAndSetters() throws IOException {
        List<ViolationItem> v = capsule("""
                import java.util.ArrayList;
                import java.util.List;
                public class Refund {
                    private int counter;
                    static int shared;
                    private static final List<String> BAD_CACHE = new ArrayList<>();
                    private final List<String> items = new ArrayList<>();
                    public void execute(Object dto) {
                        dto.setName("x");
                        items.add("y");
                    }
                }
                """);
        assertThat(ids(v)).containsExactly("VC-PURE-01");
        assertThat(v).hasSize(5);
    }

    @Test
    void pure02NullLiteralButBoundaryOptionalAllowedByConfig() throws IOException {
        Path file = write("src/main/java/com/acme/Refund.java", """
                package com.acme;
                import java.util.Optional;
                public class Refund {
                    public Object a() { return null; }
                    public Object b(String s) { return Optional.ofNullable(s); }
                    public Object c() { return Optional.ofNullable(null); }
                }
                """);
        List<ViolationItem> allowed = guard.checkCapsulePurity(root, file, spec(), VericodeConfig.defaults());
        assertThat(allowed).extracting(ViolationItem::line).containsExactly(4);
        VericodeConfig strict = new VericodeConfig(VericodeConfig.defaults().mode(), List.of("src/main/java"),
                "src/test/java", 3, 20, true, false, 0.85, false);
        List<ViolationItem> denied = guard.checkCapsulePurity(root, file, spec(), strict);
        assertThat(ids(denied)).containsExactly("VC-PURE-02");
        assertThat(denied).extracting(ViolationItem::line).contains(4, 5, 6);
    }

    @Test
    void pure03NondeterminismAndIo() throws IOException {
        List<ViolationItem> v = capsule("""
                import java.time.Instant;
                import java.time.LocalDate;
                import java.util.UUID;
                import java.util.Random;
                import java.io.File;
                public class Refund {
                    public Object execute() {
                        Object[] r = { System.currentTimeMillis(), System.nanoTime(), Instant.now(), LocalDate.now(),
                                UUID.randomUUID(), Math.random(), new Random(), new File("x") };
                        new Thread(() -> { }).start();
                        return r;
                    }
                }
                """);
        assertThat(ids(v)).containsExactly("VC-PURE-03");
        assertThat(v).extracting(ViolationItem::line).contains(6, 9, 10, 11);
        assertThat(v.stream().map(ViolationItem::hint)).anyMatch(h -> h.contains("Instant.now"))
                .anyMatch(h -> h.contains("UUID.randomUUID")).anyMatch(h -> h.contains("Random"));
    }

    @Test
    void pure03ClockBasedNowAndSerializableAreAllowed() throws IOException {
        List<ViolationItem> v = capsule("""
                import java.io.Serializable;
                import java.time.Clock;
                import java.time.Instant;
                public class Refund implements Serializable {
                    public Instant execute(Clock clock) { return Instant.now(clock); }
                }
                """);
        assertThat(v).isEmpty();
    }

    @Test
    void pure04FrameworkImports() throws IOException {
        List<ViolationItem> v = capsule("""
                import org.springframework.stereotype.Service;
                import jakarta.persistence.Entity;
                import lombok.Data;
                @Service
                public class Refund { }
                """);
        assertThat(ids(v)).containsExactly("VC-PURE-04");
        assertThat(v).extracting(ViolationItem::line).contains(2, 3, 4);
    }

    @Test
    void pure05UnlistedPortMethodAndUnlistedPort() throws IOException {
        write("src/main/java/com/acme/PayPort.java",
                "package com.acme;\n@EffectPort\npublic interface PayPort { int pay(int a); int audit(); }\n");
        write("src/main/java/com/acme/MailPort.java",
                "package com.acme;\n@EffectPort\npublic interface MailPort { void send(); }\n");
        List<ViolationItem> v = capsule("""
                public class Refund {
                    private final PayPort pay;
                    private final MailPort mail;
                    public Refund(PayPort pay, MailPort mail) { this.pay = pay; this.mail = mail; }
                    public int execute() {
                        mail.send();
                        pay.audit();
                        return pay.pay(1);
                    }
                }
                """);
        assertThat(ids(v)).containsExactly("VC-PURE-05");
        assertThat(v).extracting(ViolationItem::line).containsExactlyInAnyOrder(7, 8);
    }

    @Test
    void anti01CheatConstructs() throws IOException {
        List<ViolationItem> v = capsule("""
                import java.lang.reflect.Method;
                public class Refund {
                    @SuppressWarnings("all")
                    public void execute() {
                        try { System.exit(1); } catch (RuntimeException e) { }
                    }
                }
                """);
        assertThat(ids(v)).containsExactly("VC-ANTI-01");
        assertThat(v).extracting(ViolationItem::line).contains(2, 4, 6);
        assertThat(v.stream().map(ViolationItem::ruleText)).anyMatch(t -> t.contains("catch"))
                .anyMatch(t -> t.contains("SuppressWarnings")).anyMatch(t -> t.contains("System.exit"));
    }

    @Test
    void harnessCoverageFlagsDisabledMissingAssumeAndAssertionlessRules() throws IOException {
        Path check = write("src/test/java/com/acme/RefundCheck.java", """
                package com.acme;
                import io.vericode.spi.ChecksRule;
                import org.junit.jupiter.api.Disabled;
                import org.junit.jupiter.api.Assumptions;
                public class RefundCheck {
                    @ChecksRule("R1")
                    void r1() { org.junit.jupiter.api.Assertions.assertEquals(1, 1); }
                    @ChecksRule("R2")
                    void r2() { int x = 1; }
                    @Disabled
                    @ChecksRule("R4")
                    void r4() { org.junit.jupiter.api.Assertions.assertTrue(true); }
                    @ChecksRule("R5")
                    void r5() { Assumptions.assumeTrue(true); org.junit.jupiter.api.Assertions.assertTrue(true); }
                    @ChecksRule(value = "R6")
                    void r6() { verifyThing(); }
                    void verifyThing() { }
                }
                """);
        PassportSpec spec = spec(List.of(), List.of(
                new RuleDef("R1", "a"),
                new RuleDef("R2", "b"),
                new RuleDef("R3", "c"),
                new RuleDef("R4", "d"),
                new RuleDef("R5", "e"),
                new RuleDef("R6", "f")));
        List<ViolationItem> v = guard.checkSpecHarnessCoverage(check, spec);
        assertThat(v).extracting(ViolationItem::ruleId).containsExactly("R2", "R3", "R4", "R5");
    }

    @Test
    void wiringThinnessAllowsResultSwitchAndFlagsBloatedAdapterAndLoops() throws IOException {
        Path thin = write("src/main/java/com/acme/ThinAdapter.java", """
                package com.acme;
                public class ThinAdapter {
                    public sealed interface Result permits A, B, C, D, E { }
                    public record A() implements Result { }
                    public record B() implements Result { }
                    public record C() implements Result { }
                    public record D() implements Result { }
                    public record E() implements Result { }

                    public String handle(Refund capsule, int x) {
                        Result r = capsule.execute(x);
                        if (r == null) { return "null"; }
                        return switch (r) {
                            case A a -> "a";
                            case B b -> "b";
                            case C c -> "c";
                            case D d -> "d";
                            case E e -> "e";
                        };
                    }
                }
                """);
        Path fat = write("src/main/java/com/acme/FatAdapter.java", """
                package com.acme;
                public class FatAdapter {
                    public String handle(Refund capsule, int x) {
                        if (x > 1 && x < 5) { x++; }
                        if (x > 7 || x < 0) { x--; }
                        for (int i = 0; i < 3; i++) { x += i; }
                        return String.valueOf(capsule.execute(x));
                    }
                }
                """);
        Path self = write("src/main/java/com/acme/Refund.java", """
                package com.acme;
                public class Refund {
                    public int execute(int x) { return x; }
                    int again(int x) { if (x > 0) { if (x > 1) { if (x > 2) { return execute(x); } } } return 0; }
                }
                """);
        List<ViolationItem> v = guard.checkAdapterWiringThinness(root, List.of(thin, fat, self), spec());
        assertThat(v).extracting(ViolationItem::ruleId).containsExactlyInAnyOrder("VC-WIRE-01", "VC-WIRE-02");
        assertThat(v).allMatch(i -> i.file().equals("src/main/java/com/acme/FatAdapter.java"));
    }

    @Test
    void wildcardForbiddenImportsAreFlagged() throws IOException {
        List<ViolationItem> v = capsule("""
                import lombok.*;
                import java.io.*;
                import java.lang.reflect.*;
                public class Refund { }
                """);
        assertThat(ids(v)).containsExactlyInAnyOrder("VC-PURE-04", "VC-PURE-03", "VC-ANTI-01");
    }

    @Test
    void externalRecordAndEnumNotInSignatureAreAllowedWhileExternalServiceIsBlocked() throws IOException {
        write("src/main/java/com/acme/Money.java",
                "package com.acme;\npublic record Money(int cents) { public int doubled() { return cents * 2; } }\n");
        write("src/main/java/com/acme/Currency.java",
                "package com.acme;\npublic enum Currency { USD, EUR }\n");
        write("src/main/java/com/acme/AuditClient.java",
                "package com.acme;\npublic interface AuditClient { void ping(); }\n");
        List<ViolationItem> ok = capsule("""
                public class Refund {
                    public int execute(Money m, Currency c) {
                        return m.doubled() + c.name().length();
                    }
                }
                """);
        assertThat(ok).isEmpty();

        Path badFile = write("src/main/java/com/acme/BadRefund.java", """
                package com.acme;
                public class BadRefund {
                    private final AuditClient client;
                    public BadRefund(AuditClient client) { this.client = client; }
                    public void execute() { client.ping(); }
                }
                """);
        List<ViolationItem> bad = guard.checkCapsulePurity(root, badFile, spec());
        assertThat(ids(bad)).containsExactly("VC-PURE-05");
    }

    @Test
    void recordStaticFieldsAreStillCheckedByPure01() throws IOException {
        List<ViolationItem> v = capsule("""
                public class Refund {
                    public record BadRecord(int x) {
                        static int MUTABLE = 1;
                    }
                }
                """);
        assertThat(ids(v)).containsExactly("VC-PURE-01");
    }

    @Test
    void harnessCoverageRejectsDisabledEnclosingClass() throws IOException {
        Path check = write("src/test/java/com/acme/DisabledCheck.java", """
                package com.acme;
                import io.vericode.spi.ChecksRule;
                import org.junit.jupiter.api.Disabled;
                import org.junit.jupiter.api.Assertions;
                @Disabled
                public class DisabledCheck {
                    @ChecksRule("R1")
                    void r1() { Assertions.assertTrue(true); }
                }
                """);
        PassportSpec s = spec(List.of(), List.of(new RuleDef("R1", "a")));
        List<ViolationItem> v = guard.checkSpecHarnessCoverage(check, s);
        assertThat(v).extracting(ViolationItem::ruleId).containsExactly("R1");
    }
}
