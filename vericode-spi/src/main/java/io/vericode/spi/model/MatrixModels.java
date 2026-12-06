package io.vericode.spi.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class MatrixModels {

    private MatrixModels() {
    }

    public record ScenarioVector(
            String id,
            String description,
            Map<String, Object> input
    ) {
        public ScenarioVector {
            input = input == null || input.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(input));
        }
    }

    public record FormalizerAnswer(
            String scenarioId,
            Map<String, Object> expectedOutput,
            List<String> expectedEffects,
            String rationale
    ) {
        public FormalizerAnswer {
            expectedOutput = expectedOutput == null || expectedOutput.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(expectedOutput));
            expectedEffects = expectedEffects == null ? List.of() : List.copyOf(expectedEffects);
        }
    }

    public record MatrixConflict(
            String clusterId,
            List<String> scenarioIds,
            Map<String, Object> sampleInput,
            FormalizerAnswer optionA,
            FormalizerAnswer optionB
    ) {
        public MatrixConflict {
            scenarioIds = scenarioIds == null ? List.of() : List.copyOf(scenarioIds);
            sampleInput = sampleInput == null || sampleInput.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(sampleInput));
        }
    }

    public record MatrixDiffResult(
            int totalScenarios,
            List<String> agreedScenarioIds,
            List<MatrixConflict> conflicts
    ) {
        public MatrixDiffResult {
            agreedScenarioIds = agreedScenarioIds == null ? List.of() : List.copyOf(agreedScenarioIds);
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        }
    }
}
