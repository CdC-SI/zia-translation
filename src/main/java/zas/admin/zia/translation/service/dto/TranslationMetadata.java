package zas.admin.zia.translation.service.dto;

/**
 * What produced a translation, returned by {@code /plain-text?verbose=true}.
 *
 * @param model          the served model's real name (from vLLM {@code /v1/models}), or the configured name
 * @param promptName     the prompt template used
 * @param promptVersion  short hash of that prompt's instructions
 * @param targetLanguage ISO 639-1 code of the target language
 */
public record TranslationMetadata(String model, String promptName, String promptVersion, String targetLanguage) {
}
