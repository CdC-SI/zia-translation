package zas.admin.zia.translation.service.extraction;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;

/**
 * Confidence answered by the vision model: a label instead of a number.
 * <p>
 * A bare JSON {@code number} lets guided decoding emit the full decimal expansion of a binary float (e.g.
 * {@code 1.0000000000000002220446...}, hundreds of characters per value), which can exhaust the completion budget
 * of a profile with many fields; a self-declared decimal is not calibrated anyway. A label costs one or two tokens,
 * and is defined by criteria the model can observe. The service converts it to a numeric score
 * ({@link #score()}), then {@link ConfidenceCalculator} caps it with its own checks.
 */
enum ConfidenceLevel {

    HIGH(0.9),
    MEDIUM(0.6),
    LOW(0.3);

    /** Definitions of the labels, shared by the JSON Schema and the prompts. */
    static final String DEFINITIONS = "\"high\": clearly legible and copied exactly as printed; "
            + "\"medium\": legible but interpreted (reformatted, inferred from the context, ambiguous label); "
            + "\"low\": partially illegible, cut, or chosen between several candidates";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final double score;

    ConfidenceLevel(double score) {
        this.score = score;
    }

    double score() {
        return score;
    }

    String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Schema of the confidence: a string restricted to the labels. */
    static ObjectNode schema(String subject) {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "string");
        ArrayNode values = schema.putArray("enum");
        for (ConfidenceLevel level : values()) {
            values.add(level.label());
        }
        schema.put("description", "Confidence in " + subject + ". " + DEFINITIONS);
        return schema;
    }

    /**
     * Numeric score of the answered confidence: the score of a label, or a number clamped to [0, 1] (answer of a
     * model that ignores the schema, e.g. in {@code json_object} mode); {@code null} when absent or unknown.
     */
    static Double toScore(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            double value = node.asDouble();
            return Double.isNaN(value) ? null : Math.clamp(value, 0.0, 1.0);
        }
        if (node.isString()) {
            try {
                return valueOf(node.asString().strip().toUpperCase(Locale.ROOT)).score;
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }
        return null;
    }
}
