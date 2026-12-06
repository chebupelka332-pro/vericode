package io.vericode.core.matrix;

import io.vericode.spi.model.MatrixModels.FormalizerAnswer;
import io.vericode.spi.model.MatrixModels.MatrixConflict;
import io.vericode.spi.model.MatrixModels.MatrixDiffResult;
import io.vericode.spi.model.MatrixModels.ScenarioVector;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Compares two independent formalizer answer sets scenario-by-scenario and clusters divergences.
 */
public final class MatrixDiffer {

    private static final int MAX_CONFLICT_CLUSTERS = 5;

    public MatrixDiffResult diff(
            List<ScenarioVector> scenarios,
            List<FormalizerAnswer> answersA,
            List<FormalizerAnswer> answersB
    ) {
        List<ScenarioVector> safeScenarios = scenarios == null ? List.of() : scenarios;
        Map<String, FormalizerAnswer> byIdA = indexByScenarioId(answersA);
        Map<String, FormalizerAnswer> byIdB = indexByScenarioId(answersB);

        List<String> agreed = new ArrayList<>();
        Map<DivergenceSignature, ClusterDraft> clusters = new LinkedHashMap<>();

        for (ScenarioVector scenario : safeScenarios) {
            String id = scenario.id();
            FormalizerAnswer ansA = byIdA.get(id);
            FormalizerAnswer ansB = byIdB.get(id);

            NormalizedOutcome normA = ansA == null ? null : normalizeOutcome(ansA);
            NormalizedOutcome normB = ansB == null ? null : normalizeOutcome(ansB);

            if (normA != null && normA.equals(normB)) {
                agreed.add(id);
            } else {
                DivergenceSignature signature = new DivergenceSignature(normA, normB);
                ClusterDraft draft = clusters.computeIfAbsent(
                        signature,
                        ignored -> new ClusterDraft(scenario.input(), ansA, ansB)
                );
                draft.scenarioIds.add(id);
            }
        }

        List<ClusterDraft> orderedClusters = new ArrayList<>(clusters.values());
        List<MatrixConflict> conflicts = buildCappedConflicts(orderedClusters);

        return new MatrixDiffResult(safeScenarios.size(), agreed, conflicts);
    }

    private static List<MatrixConflict> buildCappedConflicts(List<ClusterDraft> drafts) {
        if (drafts.isEmpty()) {
            return List.of();
        }
        List<ClusterDraft> sorted = new ArrayList<>(drafts);
        if (sorted.size() > MAX_CONFLICT_CLUSTERS) {
            sorted.sort(Comparator.comparingInt((ClusterDraft d) -> d.scenarioIds.size()).reversed());
        }

        List<MatrixConflict> conflicts = new ArrayList<>();
        int limit = Math.min(sorted.size(), MAX_CONFLICT_CLUSTERS);
        for (int i = 0; i < limit; i++) {
            ClusterDraft draft = sorted.get(i);
            List<String> ids = new ArrayList<>(draft.scenarioIds);
            if (i == MAX_CONFLICT_CLUSTERS - 1 && sorted.size() > MAX_CONFLICT_CLUSTERS) {
                for (int j = MAX_CONFLICT_CLUSTERS; j < sorted.size(); j++) {
                    ids.addAll(sorted.get(j).scenarioIds);
                }
            }
            conflicts.add(new MatrixConflict(
                    "C" + (i + 1),
                    ids,
                    draft.sampleInput,
                    draft.optionA,
                    draft.optionB
            ));
        }
        return conflicts;
    }

    private static Map<String, FormalizerAnswer> indexByScenarioId(List<FormalizerAnswer> answers) {
        if (answers == null || answers.isEmpty()) {
            return Map.of();
        }
        Map<String, FormalizerAnswer> map = new LinkedHashMap<>();
        for (FormalizerAnswer answer : answers) {
            if (answer != null && answer.scenarioId() != null) {
                map.put(answer.scenarioId(), answer);
            }
        }
        return map;
    }

    private static NormalizedOutcome normalizeOutcome(FormalizerAnswer answer) {
        Object normOutput = normalizeValue(answer.expectedOutput());
        List<String> normEffects = answer.expectedEffects().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .toList();
        return new NormalizedOutcome(normOutput, normEffects);
    }

    private static Object normalizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    sorted.put(String.valueOf(entry.getKey()), normalizeValue(entry.getValue()));
                }
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> normalizedList = new ArrayList<>(list.size());
            for (Object item : list) {
                normalizedList.add(normalizeValue(item));
            }
            return normalizedList;
        }
        if (value instanceof Number number) {
            return normalizeNumber(number);
        }
        return value;
    }

    private static Object normalizeNumber(Number number) {
        if (number instanceof BigDecimal bd) {
            BigDecimal stripped = bd.stripTrailingZeros();
            return stripped.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : stripped;
        }
        if (number instanceof Double d) {
            if (d.isNaN() || d.isInfinite()) {
                return d;
            }
            return BigDecimal.valueOf(d).stripTrailingZeros();
        }
        if (number instanceof Float f) {
            if (f.isNaN() || f.isInfinite()) {
                return f;
            }
            return BigDecimal.valueOf(f.doubleValue()).stripTrailingZeros();
        }
        return BigDecimal.valueOf(number.longValue());
    }

    private record NormalizedOutcome(Object expectedOutput, List<String> expectedEffects) {
    }

    private record DivergenceSignature(NormalizedOutcome outcomeA, NormalizedOutcome outcomeB) {
    }

    private static final class ClusterDraft {
        final List<String> scenarioIds = new ArrayList<>();
        final Map<String, Object> sampleInput;
        final FormalizerAnswer optionA;
        final FormalizerAnswer optionB;

        ClusterDraft(Map<String, Object> sampleInput, FormalizerAnswer optionA, FormalizerAnswer optionB) {
            this.sampleInput = sampleInput;
            this.optionA = optionA;
            this.optionB = optionB;
        }
    }
}
