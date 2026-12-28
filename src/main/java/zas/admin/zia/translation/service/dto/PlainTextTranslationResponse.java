package zas.admin.zia.translation.service.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * @param metadata only with {@code verbose=true}; left out of the JSON otherwise, which keeps the answer unchanged
 */
public record PlainTextTranslationResponse(
        String translatedText,
        @JsonInclude(JsonInclude.Include.NON_NULL) TranslationMetadata metadata
) {}
