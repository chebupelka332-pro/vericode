package io.vericode.core.matrix;

import io.vericode.spi.model.MatrixModels.FormalizerAnswer;
import io.vericode.spi.model.MatrixModels.MatrixConflict;
import io.vericode.spi.model.MatrixModels.MatrixDiffResult;
import io.vericode.spi.model.MatrixModels.ScenarioVector;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MatrixDifferTest {

    private final MatrixDiffer differ = new MatrixDiffer();

    @Test
    void separatesAgreedScenariosAndClustersConflictsUpToFive() {
        List<ScenarioVector> scenarios = new ArrayList<>();
        List<FormalizerAnswer> answersA = new ArrayList<>();
        List<FormalizerAnswer> answersB = new ArrayList<>();

        scenarios.add(new ScenarioVector("S0", "Exact match with different key order and numeric types", Map.of("amount", 100)));
        Map<String, Object> outA0 = new LinkedHashMap<>();
        outA0.put("status", "OK");
        outA0.put("cash", 100);
        Map<String, Object> outB0 = new LinkedHashMap<>();
        outB0.put("cash", 100L);
        outB0.put("status", "OK");
        answersA.add(new FormalizerAnswer("S0", outA0, List.of("OrderPort.findById"), "matches"));
        answersB.add(new FormalizerAnswer("S0", outB0, List.of("OrderPort.findById"), "matches too"));

        for (int cluster = 1; cluster <= 7; cluster++) {
            for (int j = 0; j < (cluster == 1 ? 3 : 1); j++) {
                String id = "S-" + cluster + "-" + j;
                scenarios.add(new ScenarioVector(id, "Scenario " + id, Map.of("c", cluster, "j", j)));
                answersA.add(new FormalizerAnswer(id, Map.of("result", "A-" + cluster), List.of("Port.a"), "A rationale"));
                answersB.add(new FormalizerAnswer(id, Map.of("result", "B-" + cluster), List.of("Port.b"), "B rationale"));
            }
        }

        scenarios.add(new ScenarioVector("S-MISS", "Missing in B", Map.of("x", 1)));
        answersA.add(new FormalizerAnswer("S-MISS", Map.of("result", "ONLY_A"), List.of(), "only A"));

        MatrixDiffResult result = differ.diff(scenarios, answersA, answersB);

        assertThat(result.totalScenarios()).isEqualTo(11);
        assertThat(result.agreedScenarioIds()).containsExactly("S0");
        assertThat(result.conflicts()).hasSize(5);
        assertThat(result.conflicts()).extracting(MatrixConflict::clusterId)
                .containsExactly("C1", "C2", "C3", "C4", "C5");

        List<String> allConflictIds = result.conflicts().stream()
                .flatMap(c -> c.scenarioIds().stream())
                .toList();
        assertThat(allConflictIds).hasSize(10);
        assertThat(allConflictIds).contains("S-MISS", "S-1-0", "S-1-1", "S-1-2", "S-7-0");
    }
}
