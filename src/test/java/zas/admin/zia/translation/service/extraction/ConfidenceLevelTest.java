package zas.admin.zia.translation.service.extraction;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import static org.assertj.core.api.Assertions.assertThat;

class ConfidenceLevelTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    @Test
    void toScore_convertsLabels_caseInsensitive() {
        assertThat(ConfidenceLevel.toScore(NODES.stringNode("high"))).isEqualTo(0.9);
        assertThat(ConfidenceLevel.toScore(NODES.stringNode(" Medium "))).isEqualTo(0.6);
        assertThat(ConfidenceLevel.toScore(NODES.stringNode("LOW"))).isEqualTo(0.3);
    }

    @Test
    void toScore_acceptsNumbers_clampedToUnitInterval() {
        assertThat(ConfidenceLevel.toScore(NODES.numberNode(0.75))).isEqualTo(0.75);
        assertThat(ConfidenceLevel.toScore(NODES.numberNode(3))).isEqualTo(1.0);
        assertThat(ConfidenceLevel.toScore(NODES.numberNode(-1))).isEqualTo(0.0);
        assertThat(ConfidenceLevel.toScore(NODES.numberNode(Double.NaN))).isNull();
    }

    @Test
    void toScore_returnsNull_whenAbsentOrUnknown() {
        assertThat(ConfidenceLevel.toScore(null)).isNull();
        assertThat(ConfidenceLevel.toScore(NODES.nullNode())).isNull();
        assertThat(ConfidenceLevel.toScore(NODES.stringNode("very high"))).isNull();
        assertThat(ConfidenceLevel.toScore(NODES.booleanNode(true))).isNull();
        assertThat(ConfidenceLevel.toScore(NODES.objectNode())).isNull();
    }

    @Test
    void toScore_readsAnswerOfTheModel() {
        var node = JsonMapper.builder().build().readTree("{\"confidence\": \"high\"}");

        assertThat(ConfidenceLevel.toScore(node.get("confidence"))).isEqualTo(0.9);
    }

    @Test
    void schema_isAStringRestrictedToTheLabels() {
        var schema = ConfidenceLevel.schema("the value");

        assertThat(schema.toString()).startsWith("{\"type\":\"string\",\"enum\":[\"high\",\"medium\",\"low\"]");
        assertThat(schema.get("description").asString()).startsWith("Confidence in the value. ")
                .endsWith(ConfidenceLevel.DEFINITIONS);
    }
}
