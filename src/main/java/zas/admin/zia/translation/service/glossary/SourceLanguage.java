package zas.admin.zia.translation.service.glossary;

import java.util.Arrays;
import java.util.Optional;

/**
 * Source languages the glossary covers. The model sends the language of the source text to lookup_acronyms as a free
 * string (vLLM does not enforce a schema {@code enum}): the tool parses it with {@link #parse}, so that any other
 * value gets an answer instead of a conversion error.
 */
public enum SourceLanguage {
    DE("de"),
    FR("fr"),
    IT("it"),
    EN("en");

    private final String code;

    SourceLanguage(String code) {
        this.code = code;
    }

    /** Glossary language code ("de"…), as used in the taxonomy file and in {@link Glossary}'s index. */
    public String code() {
        return code;
    }

    /** The language of a code sent by the model ("DE", "de", " De "), empty when the glossary does not cover it. */
    public static Optional<SourceLanguage> parse(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String code = value.strip();
        return Arrays.stream(values())
                .filter(language -> language.name().equalsIgnoreCase(code))
                .findFirst();
    }
}
