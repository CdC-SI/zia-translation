package zas.admin.zia.translation.service.pdf;

import org.junit.jupiter.api.Test;
import zas.admin.zia.translation.service.language.TargetLanguage;

import static org.assertj.core.api.Assertions.assertThat;

class PdfFooterTextsTest {

    private final PdfFooterTexts texts = new PdfFooterTexts("Traduit par IA.", "Von KI übersetzt.", "", "",
            "Langue source détectée : {source_language}", "", "", "Detected source language: {source_language}");

    @Test
    void withSource_replacesThePlaceholder() {
        assertThat(texts.withSource(TargetLanguage.FR, "Allemand")).contains("Langue source détectée : Allemand");
        assertThat(texts.withSource(TargetLanguage.EN, "German")).contains("Detected source language: German");
    }

    @Test
    void withSource_unknownLanguage_isTheGenericFooter() {
        assertThat(texts.withSource(TargetLanguage.FR, null)).contains("Traduit par IA.");
        assertThat(texts.withSource(TargetLanguage.FR, "  ")).contains("Traduit par IA.");
    }

    @Test
    void withSource_noTemplateForTheTargetLanguage_isTheGenericFooter() {
        assertThat(texts.withSource(TargetLanguage.DE, "Französisch")).contains("Von KI übersetzt.");
        assertThat(texts.withSource(TargetLanguage.IT, "Tedesco")).isEmpty();
    }

    @Test
    void withSource_cleansTheModelValue() {
        assertThat(texts.withSource(TargetLanguage.FR, " Alle\nmand <b>\t")).contains("Langue source détectée : Alle mand b");
        assertThat(PdfFooterTexts.clean("x".repeat(100))).hasSize(40);
    }

    @Test
    void fourTextConstructor_hasNoFooterWithSource() {
        PdfFooterTexts generic = new PdfFooterTexts("Traduit par IA.", "", "", "");
        assertThat(generic.withSource(TargetLanguage.FR, "Allemand")).contains("Traduit par IA.");
    }
}
