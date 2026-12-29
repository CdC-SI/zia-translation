package zas.admin.zia.translation.service.glossary;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AcronymLookupToolTest {

    private static AcronymLookupTool tool;

    @BeforeAll
    static void setUp() {
        tool = new AcronymLookupTool(new Glossary(JsonMapper.builder().build(), new ClassPathResource("glossary/glossary-fixture.json")));
    }

    @Test
    void lookupAcronyms_usesTheTargetLanguageFromTheToolContext() {
        List<AcronymLookupTool.AcronymLookupResult> toFrench = tool.lookupAcronyms(List.of("AHV"), "DE", context("fr"));
        List<AcronymLookupTool.AcronymLookupResult> toGerman = tool.lookupAcronyms(List.of("AVS"), "FR", context("de"));

        assertThat(toFrench.getFirst().candidates().getFirst().targetForms()).containsExactly("AVS");
        assertThat(toGerman.getFirst().candidates().getFirst().targetForms()).containsExactly("AHV");
    }

    @Test
    void lookupAcronyms_searchesOnlyTheSourceLanguage() {
        AcronymLookupTool.AcronymLookupResult fromGerman = tool.lookupAcronyms(List.of("EPA"), "DE", context("fr")).getFirst();
        AcronymLookupTool.AcronymLookupResult fromItalian = tool.lookupAcronyms(List.of("EPA"), "IT", context("fr")).getFirst();

        assertThat(fromGerman.candidates()).extracting(AcronymLookupTool.Candidate::conceptId).containsExactly("test:epa-de");
        assertThat(fromItalian.found()).isFalse();
    }

    @Test
    void lookupAcronyms_returnsOneResultPerDistinctAcronym() {
        List<AcronymLookupTool.AcronymLookupResult> results =
                tool.lookupAcronyms(List.of("AHV", " AHV ", "XYZ", "", "AK"), "DE", context("fr"));

        assertThat(results).extracting(AcronymLookupTool.AcronymLookupResult::acronym).containsExactly("AHV", "XYZ", "AK");
        assertThat(results).extracting(AcronymLookupTool.AcronymLookupResult::found).containsExactly(true, false, true);
        assertThat(results.get(2).candidates()).hasSize(2);
    }

    @Test
    void lookupAcronyms_withoutSourceLanguage_asksTheModelToCallAgain() {
        assertThatThrownBy(() -> tool.lookupAcronyms(List.of("AHV"), null, context("fr")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceLanguage");
    }

    @Test
    void lookupAcronyms_splitsSlashPairs() {
        assertThat(tool.lookupAcronyms(List.of("AHV/IV", "AHV"), "DE", context("fr")))
                .extracting(AcronymLookupTool.AcronymLookupResult::acronym)
                .containsExactly("AHV", "IV");
    }

    @Test
    void lookupAcronyms_keepsSlashFormsTheGlossaryKnowsWhole() {
        List<AcronymLookupTool.AcronymLookupResult> toFrench =
                tool.lookupAcronyms(List.of(" WL VA/IK ", "AHV/IV"), "DE", context("fr"));
        List<AcronymLookupTool.AcronymLookupResult> toGerman =
                tool.lookupAcronyms(List.of("D CA/CI", "AVS/AI"), "FR", context("de"));

        assertThat(toFrench).extracting(AcronymLookupTool.AcronymLookupResult::acronym)
                .containsExactly("WL VA/IK", "AHV", "IV");
        assertThat(toFrench.getFirst().candidates().getFirst().targetForms()).containsExactly("D CA/CI");
        assertThat(toGerman).extracting(AcronymLookupTool.AcronymLookupResult::acronym)
                .containsExactly("D CA/CI", "AVS", "AI");
        assertThat(toGerman.getFirst().candidates().getFirst().targetForms()).containsExactly("WL VA/IK");
    }

    @Test
    void lookupAcronyms_nullList_returnsEmpty() {
        assertThat(tool.lookupAcronyms(null, "DE", context("fr"))).isEmpty();
    }

    @Test
    void lookupAcronyms_sourceIsTheTargetLanguage_knownForm_saysItIsAlreadyThere() {
        // The model checking its own French form: found, with the decided form ("AF" → "AFam") and a note.
        AcronymLookupTool.AcronymLookupResult result =
                tool.lookupAcronyms(List.of("AF"), "FR", context("fr")).getFirst();

        assertThat(result.found()).isTrue();
        assertThat(result.note()).isEqualTo(AcronymLookupTool.SAME_LANGUAGE_KNOWN);
        assertThat(result.candidates()).extracting(AcronymLookupTool.Candidate::targetForms)
                .containsExactlyInAnyOrder(List.of("AFam"), List.of("AF"));
    }

    @Test
    void lookupAcronyms_sourceIsTheTargetLanguage_unknownForm_saysThereIsNothingToTranslate() {
        AcronymLookupTool.AcronymLookupResult result =
                tool.lookupAcronyms(List.of("XYZ"), "FR", context("fr")).getFirst();

        assertThat(result.found()).isFalse();
        assertThat(result.candidates()).isEmpty();
        assertThat(result.note()).isEqualTo(AcronymLookupTool.SAME_LANGUAGE_UNKNOWN);
    }

    @Test
    void lookupAcronyms_differentLanguages_notesOnlyTheAcronymsNotFound() {
        assertThat(tool.lookupAcronyms(List.of("AHV", "XYZ"), "DE", context("fr")))
                .extracting(AcronymLookupTool.AcronymLookupResult::note)
                .containsExactly(null, AcronymLookupTool.NOT_FOUND);
    }

    @Test
    void lookupAcronyms_candidateCarriesFormsNamesAndDefinition() {
        AcronymLookupTool.Candidate candidate = tool.lookupAcronyms(List.of("AHV"), "DE", context("fr"))
                .getFirst().candidates().getFirst();

        assertThat(candidate.conceptId()).isEqualTo("test:ahv");
        assertThat(candidate.targetForms()).containsExactly("AVS");
        assertThat(candidate.targetFormKind()).isEqualTo(Glossary.TargetFormKind.ACRONYM);
        assertThat(candidate.targetFullNames()).containsExactly("assurance-vieillesse et survivants");
        assertThat(candidate.definition()).isEqualTo("Premier pilier.");
    }

    @Test
    void lookupAcronyms_resultIsSentToTheModelAsJson() {
        // Same path as a real tool call: the callback converts the returned list with AcronymLookupResultConverter.
        String json = lookupCallback().call("{\"acronyms\": [\"BSV\"], \"sourceLanguage\": \"DE\"}", context("fr"));

        assertThat(json)
                .contains("\"acronym\":\"BSV\"")
                .contains("\"found\":true")
                .contains("\"targetForms\":[\"Office fédéral des assurances sociales\"]")
                .contains("\"targetFormKind\":\"FULL_NAME\"")
                .doesNotContain("\"note\"");
    }

    @Test
    void lookupAcronyms_resultTellsTheModelToTranslateWithoutCallingAgain() {
        String json = lookupCallback().call("{\"acronyms\": [\"AHV\"], \"sourceLanguage\": \"DE\"}", context("fr"));

        assertThat(json)
                .startsWith("{\"results\":[")
                .contains("\"nextStep\":\"" + AcronymLookupResultConverter.NEXT_STEP + "\"");
    }

    @Test
    void lookupAcronyms_sameLanguageNoteIsSentToTheModel() {
        String json = lookupCallback().call("{\"acronyms\": [\"XYZ\"], \"sourceLanguage\": \"FR\"}", context("fr"));

        assertThat(json).contains("\"note\":\"The text is already in the target language");
    }

    @Test
    void toolDefinition_offersSourceLanguageAsARequiredString() throws Exception {
        // The JSON Schema Spring AI sends to the model in the request's "tools" field. A free string, not an enum:
        // vLLM does not enforce it, and a value outside an enum would fail before reaching the tool.
        JsonNode schema = JsonMapper.builder().build().readTree(lookupCallback().getToolDefinition().inputSchema());

        assertThat(schema.at("/properties/sourceLanguage/type").asString()).isEqualTo("string");
        assertThat(schema.at("/properties/sourceLanguage/description").asString())
                .contains("DE (German)", "FR (French)", "IT (Italian)", "EN (English)");
        assertThat(schema.get("required")).extracting(JsonNode::asString).contains("acronyms", "sourceLanguage");
        assertThat(schema.at("/properties/toolContext").isMissingNode()).isTrue();
    }

    @Test
    void toolCall_convertsTheModelsLanguageCode() {
        // Same path as a real tool call: Spring AI parses the model's JSON arguments, then calls the method.
        String result = lookupCallback().call("{\"acronyms\": [\"EPA\"], \"sourceLanguage\": \"DE\"}", context("fr"));

        assertThat(result).contains("test:epa-de").doesNotContain("test:epa-en");
    }

    @Test
    void toolCall_lowerCaseCode_isAccepted() {
        String result = lookupCallback().call("{\"acronyms\": [\"EPA\"], \"sourceLanguage\": \"de\"}", context("fr"));

        assertThat(result).contains("test:epa-de").doesNotContain("test:epa-en");
    }

    @Test
    void toolCall_unsupportedLanguage_tellsTheModelToTranslateWithoutTheGlossary() {
        // A Bulgarian text (seen in production): an answer for the model, not a conversion error.
        String json = lookupCallback().call("{\"acronyms\": [\"AHV\", \"NOI\"], \"sourceLanguage\": \"BG\"}", context("fr"));

        assertThat(json)
                .contains("\"acronym\":\"AHV\"", "\"acronym\":\"NOI\"")
                .contains("\"found\":false")
                .doesNotContain("\"found\":true")
                .contains(AcronymLookupTool.UNSUPPORTED_SOURCE_LANGUAGE)
                .contains(AcronymLookupResultConverter.NEXT_STEP);
    }

    @Test
    void sourceLanguage_parse_ignoresCaseAndSpacesAndRejectsOtherLanguages() {
        assertThat(SourceLanguage.parse("de")).contains(SourceLanguage.DE);
        assertThat(SourceLanguage.parse(" EN ")).contains(SourceLanguage.EN);
        assertThat(SourceLanguage.parse("BG")).isEmpty();
        assertThat(SourceLanguage.parse("")).isEmpty();
        assertThat(SourceLanguage.parse(null)).isEmpty();
    }

    @Test
    void truncate_longDefinitionsAreCut() {
        String longText = "a".repeat(AcronymLookupTool.MAX_DEFINITION_LENGTH + 50);

        assertThat(AcronymLookupTool.truncate(longText)).hasSize(AcronymLookupTool.MAX_DEFINITION_LENGTH).endsWith("…");
        assertThat(AcronymLookupTool.truncate("short")).isEqualTo("short");
    }

    private static ToolCallback lookupCallback() {
        return ToolCallbacks.from(tool)[0];
    }

    private static ToolContext context(String targetLanguage) {
        return new ToolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, targetLanguage));
    }
}
