package io.vericode.core.evidence;

import io.vericode.core.vault.SnapshotVault;
import io.vericode.spi.model.PassportSpec;
import io.vericode.spi.model.PassportSpec.EffectAllowance;
import io.vericode.spi.model.PassportSpec.RuleDef;
import io.vericode.spi.model.VerificationModels.VerificationReport;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Renders a concise Markdown Evidence Card summarizing verified contract and integrity proof.
 */
public final class EvidenceCardRenderer {

    public String render(
            PassportSpec spec,
            VerificationReport verificationReport,
            int hostTestsRun,
            Map<String, String> lockedFileSha256
    ) {
        Objects.requireNonNull(spec, "spec must not be null");
        StringBuilder sb = new StringBuilder();
        sb.append("# Evidence Card: ").append(spec.capsule()).append("\n\n");
        sb.append("- **Target Class:** `").append(spec.targetClass()).append("`\n");
        if (spec.intent() != null && !spec.intent().isBlank()) {
            sb.append("- **Intent:** ").append(spec.intent()).append("\n");
        }

        String digest = aggregateSha256(lockedFileSha256);
        sb.append("- **Locked SHA-256 Digest:** `").append(digest).append("`\n\n");

        sb.append("## Verified Rules\n");
        for (RuleDef rule : spec.rules()) {
            sb.append("- **").append(rule.id()).append(":** ").append(rule.text()).append("\n");
        }
        sb.append("\n");

        sb.append("## Verification Metrics\n");
        if (verificationReport != null) {
            sb.append("- **Examples Passed:** ").append(verificationReport.examplesPassed())
                    .append(" / ").append(spec.examples().size()).append("\n");
            sb.append("- **Property Checks Passed:** ").append(verificationReport.propertiesPassed())
                    .append(" (").append(verificationReport.pbtTriesRun()).append(" tries)\n");
            int killed = verificationReport.mutantsKilled();
            int total = verificationReport.mutantsTotal();
            String pct = total > 0
                    ? String.format(Locale.ROOT, "%.1f%%", (killed * 100.0) / total)
                    : "n/a";
            sb.append("- **Mutation Score:** ").append(killed).append(" / ").append(total)
                    .append(" (").append(pct).append(")\n");
        }
        sb.append("- **Host Unit Tests Run:** ").append(hostTestsRun).append("\n\n");

        sb.append("## Allowed `@EffectPort` Dependencies\n");
        if (spec.effects().isEmpty()) {
            sb.append("- None (pure computation)\n");
        } else {
            for (EffectAllowance effect : spec.effects()) {
                sb.append("- `").append(effect.port()).append("`: ")
                        .append(String.join(", ", effect.methods())).append("\n");
            }
        }

        if (lockedFileSha256 != null && !lockedFileSha256.isEmpty()) {
            sb.append("\n## Locked Artifact Digests\n");
            new TreeMap<>(lockedFileSha256).forEach((path, hash) ->
                    sb.append("- `").append(path).append("`: `").append(hash).append("`\n"));
        }

        return sb.toString();
    }

    private static String aggregateSha256(Map<String, String> lockedFileSha256) {
        if (lockedFileSha256 == null || lockedFileSha256.isEmpty()) {
            return "none";
        }
        StringBuilder canonical = new StringBuilder();
        new TreeMap<>(lockedFileSha256).forEach((path, hash) ->
                canonical.append(path).append('=').append(hash).append('\n'));
        return SnapshotVault.sha256Hex(canonical.toString().getBytes(StandardCharsets.UTF_8));
    }
}
