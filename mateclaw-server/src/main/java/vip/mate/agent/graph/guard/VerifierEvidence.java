package vip.mate.agent.graph.guard;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import vip.mate.agent.context.TokenEstimator;

/** Presents complete structured tool results to the publication reviewer without a second JSON quoting layer. */
public final class VerifierEvidence {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private VerifierEvidence() {}

    public static String render(String canonicalFacts) {
        if (canonicalFacts == null || canonicalFacts.isEmpty()) return canonicalFacts;
        try {
            JsonNode facts = JSON.readTree(canonicalFacts);
            if (facts == null || !facts.path("successfulSubstantiveCalls").isArray()) return canonicalFacts;
            boolean changed = false;
            for (JsonNode node : facts.path("successfulSubstantiveCalls")) {
                if (!(node instanceof ObjectNode call) || !call.path("resultComplete").isBoolean()
                        || !call.path("resultComplete").booleanValue() || !call.path("resultSummary").isTextual()) continue;
                String raw = call.get("resultSummary").textValue();
                if (!raw.startsWith("{") && !raw.startsWith("[")) continue;
                JsonNode parsed;
                try {
                    parsed = JSON.readTree(raw);
                } catch (JsonProcessingException invalidToolJson) {
                    continue;
                }
                // An exact round trip preserves number spellings, escaping and whitespace for literal evidence checks.
                if (parsed != null && parsed.isContainerNode() && raw.equals(JSON.writeValueAsString(parsed))) {
                    call.set("resultSummary", parsed);
                    changed = true;
                }
            }
            if (!changed) return canonicalFacts;
            String rendered = JSON.writeValueAsString(facts);
            return TokenEstimator.estimateTokens(rendered) <= TokenEstimator.estimateTokens(canonicalFacts)
                    ? rendered : canonicalFacts;
        } catch (JsonProcessingException invalidProjection) {
            return canonicalFacts;
        }
    }
}
