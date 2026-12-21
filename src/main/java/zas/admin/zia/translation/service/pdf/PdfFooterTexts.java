package zas.admin.zia.translation.service.pdf;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import zas.admin.zia.translation.service.language.TargetLanguage;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;


/**
 * AI-translation disclaimer printed at the bottom of every generated PDF page, one text per target language.
 * A blank text disables the footer for that language.
 * <p>
 * When the source language is known, the {@code footer-with-source} text of the target language is used instead, its
 * {@value #SOURCE_LANGUAGE_PLACEHOLDER} placeholder replaced by the language name.
 */
@Component
public class PdfFooterTexts {

    static final String SOURCE_LANGUAGE_PLACEHOLDER = "{source_language}";
    private static final int MAX_SOURCE_LANGUAGE_LENGTH = 40;

    private final Map<TargetLanguage, String> texts;
    private final Map<TargetLanguage, String> textsWithSource;

    public PdfFooterTexts(String fr, String de, String it, String en) {
        this(fr, de, it, en, "", "", "", "");
    }

    @Autowired
    public PdfFooterTexts(
            @Value("${zia.translation.pdf.footer.fr:}") String fr,
            @Value("${zia.translation.pdf.footer.de:}") String de,
            @Value("${zia.translation.pdf.footer.it:}") String it,
            @Value("${zia.translation.pdf.footer.en:}") String en,
            @Value("${zia.translation.pdf.footer-with-source.fr:}") String frWithSource,
            @Value("${zia.translation.pdf.footer-with-source.de:}") String deWithSource,
            @Value("${zia.translation.pdf.footer-with-source.it:}") String itWithSource,
            @Value("${zia.translation.pdf.footer-with-source.en:}") String enWithSource) {

        this.texts = byLanguage(fr, de, it, en);
        this.textsWithSource = byLanguage(frWithSource, deWithSource, itWithSource, enWithSource);
    }

    /**
     * The footer naming the source language, or {@link #forLanguage} when the source language is unknown or no
     * footer-with-source text is set for the target language.
     *
     * @param sourceLanguage the language name given by the model: cleaned before use (control characters, angle
     *                       brackets and extra spaces removed, at most {@value #MAX_SOURCE_LANGUAGE_LENGTH} characters)
     */
    public Optional<String> withSource(TargetLanguage language, String sourceLanguage) {
        String source = clean(sourceLanguage);
        if (language == null || source.isEmpty()) {
            return forLanguage(language);
        }
        String template = textsWithSource.get(language).strip();
        if (template.isEmpty()) {
            return forLanguage(language);
        }
        return Optional.of(template.replace(SOURCE_LANGUAGE_PLACEHOLDER, source));
    }

    public Optional<String> forLanguage(TargetLanguage language) {
        if (language == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(texts.get(language))
                .map(String::strip)
                .filter(text -> !text.isEmpty());
    }

    private static Map<TargetLanguage, String> byLanguage(String fr, String de, String it, String en) {
        Map<TargetLanguage, String> byLanguage = new EnumMap<>(TargetLanguage.class);
        byLanguage.put(TargetLanguage.FR, nullToEmpty(fr));
        byLanguage.put(TargetLanguage.DE, nullToEmpty(de));
        byLanguage.put(TargetLanguage.IT, nullToEmpty(it));
        byLanguage.put(TargetLanguage.EN, nullToEmpty(en));
        return byLanguage;
    }

    static String clean(String sourceLanguage) {
        if (sourceLanguage == null) {
            return "";
        }
        String cleaned = sourceLanguage.replaceAll("[\\p{Cntrl}<>]", " ").replaceAll("\\s+", " ").strip();
        return cleaned.length() > MAX_SOURCE_LANGUAGE_LENGTH
                ? cleaned.substring(0, MAX_SOURCE_LANGUAGE_LENGTH).strip()
                : cleaned;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
