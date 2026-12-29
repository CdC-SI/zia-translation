package zas.admin.zia.translation.service.llm;

/**
 * The translation of one page and the language the model detected in it.
 *
 * @param detectedLanguage the source language name, written in the target language (e.g. "Allemand" for a French
 *                         translation of a German page), or {@code null} when it was not asked or not given
 */
public record PageTranslation(String translatedText, String detectedLanguage) {
}
