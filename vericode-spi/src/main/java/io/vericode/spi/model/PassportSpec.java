package io.vericode.spi.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record PassportSpec(
        String capsule,
        String targetClass,
        String entryMethod,
        String intent,
        SignatureSpec signature,
        List<EffectAllowance> effects,
        List<RuleDef> rules,
        List<ExampleDef> examples
) {
    public PassportSpec {
        effects = effects == null ? List.of() : List.copyOf(effects);
        rules = rules == null ? List.of() : List.copyOf(rules);
        examples = examples == null ? List.of() : List.copyOf(examples);
    }

    public record SignatureSpec(String input, String output, String errors, String resultWrapper) {
    }

    public record EffectAllowance(String port, List<String> methods) {
        public EffectAllowance {
            methods = methods == null ? List.of() : List.copyOf(methods);
        }
    }

    public record RuleDef(String id, String text) {
    }

    public record ExampleDef(String id, String description, Map<String, Object> given, Map<String, Object> expect) {
        public ExampleDef {
            given = safeUnmodifiableMap(given);
            expect = safeUnmodifiableMap(expect);
        }

        private static Map<String, Object> safeUnmodifiableMap(Map<String, Object> source) {
            if (source == null || source.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(source));
        }
    }
}
