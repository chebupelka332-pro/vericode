package io.vericode.spi;

import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.ExampleDef;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.PassportSpec.SignatureSpec;
import io.vericode.spi.model.PassportYamlIO;
import io.vericode.spi.model.ProjectState.ProjectMode;
import io.vericode.spi.model.ProjectState.TaskPhase;
import io.vericode.spi.model.ProjectState.TaskState;
import io.vericode.spi.model.ProjectState.VericodeConfig;
import io.vericode.spi.model.VerificationModels.VerificationReport;
import io.vericode.spi.model.VerificationModels.VerifyGate;
import io.vericode.spi.model.VerificationModels.VerifyStatus;
import io.vericode.spi.model.VerificationModels.ViolationItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PassportYamlIOTest {

    @Test
    void yamlRoundTripPreservesAllFields(@TempDir Path tempDir) throws Exception {
        PassportSpec spec = new PassportSpec(
                "billing.invoice",
                "com.example.billing.InvoiceCalculator",
                "calculateTotal",
                "Calculate invoice total with tax and discount",
                new SignatureSpec("InvoiceInput", "InvoiceResult", "BillingError", "Result"),
                List.of(new EffectAllowance("ClockPort", List.of("now"))),
                List.of(
                        new RuleDef("R1", "Total must be non-negative"),
                        new RuleDef("R2", "Discount cannot exceed subtotal")
                ),
                List.of(new ExampleDef(
                        "EX1",
                        "Basic invoice",
                        Map.of("subtotal", 100, "discount", 10),
                        Map.of("total", 90)
                ))
        );

        String yaml = PassportYamlIO.toYaml(spec);
        PassportSpec fromString = PassportYamlIO.fromYaml(yaml);
        assertThat(fromString).isEqualTo(spec);

        Path yamlFile = tempDir.resolve("invoice.yaml");
        Files.writeString(yamlFile, yaml);
        PassportSpec fromFile = PassportYamlIO.read(yamlFile);
        assertThat(fromFile).isEqualTo(spec);
    }

    @Test
    void fromYamlNormalizesNullCollections() {
        String yaml = """
                capsule: billing.tax
                targetClass: com.example.TaxCalc
                entryMethod: compute
                rules:
                  - id: R1
                    text: Tax is non-negative
                """;
        PassportSpec spec = PassportYamlIO.fromYaml(yaml);
        assertThat(spec.effects()).isEmpty();
        assertThat(spec.examples()).isEmpty();
        assertThat(spec.rules()).hasSize(1);
    }

    @Test
    void fromYamlRejectsMissingRequiredFields() {
        assertThatThrownBy(() -> PassportYamlIO.fromYaml("""
                targetClass: com.example.Foo
                entryMethod: bar
                rules:
                  - id: R1
                    text: ok
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("capsule");

        assertThatThrownBy(() -> PassportYamlIO.fromYaml("""
                capsule: foo
                entryMethod: bar
                rules:
                  - id: R1
                    text: ok
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetClass");

        assertThatThrownBy(() -> PassportYamlIO.fromYaml("""
                capsule: foo
                targetClass: com.example.Foo
                rules:
                  - id: R1
                    text: ok
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("entryMethod");

        assertThatThrownBy(() -> PassportYamlIO.fromYaml("""
                capsule: foo
                targetClass: com.example.Foo
                entryMethod: bar
                rules: []
                """))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rules");
    }

    @Test
    void jsonMapperSerializesTaskStateAndVerificationReportAndIgnoresUnknownFields() throws Exception {
        var mapper = PassportYamlIO.jsonMapper();

        TaskState state = new TaskState(
                "billing.invoice",
                TaskPhase.LOCKED_IMPL,
                TaskPhase.SPEC_DRAFT,
                1,
                3,
                0,
                false,
                "src/main/java/com/example/InvoiceCalculator.java",
                List.of(".vericode/specs/billing.invoice.yaml"),
                null
        );
        String stateJson = mapper.writeValueAsString(state);
        assertThat(stateJson).contains("\"activeCapsuleId\":\"billing.invoice\"");
        assertThat(stateJson).contains("\"phase\":\"LOCKED_IMPL\"");
        assertThat(mapper.readValue(stateJson, TaskState.class)).isEqualTo(state);

        VerificationReport report = new VerificationReport(
                VerifyStatus.FAILED,
                2,
                3,
                VerifyGate.CONTRACT_PBT,
                1,
                0,
                100,
                5,
                4,
                List.of(new ViolationItem(
                        "R1",
                        "Total must be non-negative",
                        "InvoiceCalculator.java",
                        42,
                        Map.of("amount", -5),
                        "Clamp negative input"
                )),
                List.of()
        );
        String reportJson = mapper.writeValueAsString(report);
        assertThat(reportJson).contains("\"status\":\"FAILED\"");
        assertThat(reportJson).contains("\"failedGate\":\"CONTRACT_PBT\"");
        assertThat(mapper.readValue(reportJson, VerificationReport.class)).isEqualTo(report);

        String withUnknown = "{\"mode\":\"SOLO\",\"unknownField\":123}";
        VericodeConfig cfg = mapper.readValue(withUnknown, VericodeConfig.class);
        assertThat(cfg.mode()).isEqualTo(ProjectMode.SOLO);
    }
}
