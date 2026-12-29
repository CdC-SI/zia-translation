package zas.admin.zia.translation.service.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import zas.admin.zia.translation.service.IncompleteGenerationException;
import zas.admin.zia.translation.service.ToolCallLimitReachedException;
import zas.admin.zia.translation.service.glossary.AcronymLookupTool;
import zas.admin.zia.translation.service.image.VisionImagePreprocessor;
import zas.admin.zia.translation.service.language.TargetLanguage;

import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

@Service
public class TextTranslationService {

    // Seen in production: an image with no readable text made the model describe the image instead of
    // transcribing it, or ramble until it hit its token cap. Asking it to return nothing was tried first,
    // but models rarely emit a truly empty answer; a concrete marker to output instead is followed reliably.
    private static final String NO_TEXT_MARKER = "NO_TEXT_FOUND";

    private static final String LANGUAGE_INSTRUCTION =
            """
            The target language is %1$s.
            Your answer MUST be written entirely in %2$s, whatever the language of the source text \
            or of these instructions. Do not answer in any other language.
            """;

    private static final String TRANSLATE_PROMPT_TEMPLATE =
            """
            Translate the following text into %1$s.
            %3$s\
            Preserve all Markdown formatting (headings, tables, lists) exactly as-is.
            Return only the translated text, without any commentary or additional explanation.

            Text to translate into %2$s:

            %4$s
            """;

    /** Name of the {@code /plain-text} prompt, returned with its version by {@code /plain-text?verbose=true}. */
    public static final String PLAIN_TEXT_PROMPT_NAME = "TRANSLATE_PLAIN";

    private static final String TRANSLATE_PLAIN_PROMPT_TEMPLATE =
            """
            Translate the following text into %1$s.
            %3$s\
            Return only the translated text, without any commentary, formatting, or additional explanation.

            Text to translate into %2$s:

            %4$s
            """;

    private static final String SINGLE_STRATEGY_PROMPT_TEMPLATE =
            """
            Extract all the text from this image and translate it into %1$s.
            %3$s\
            Preserve the document structure using Markdown: headings (#, ##), tables (| col |), bullet lists (- item).
            Return only the translated text in Markdown format, without any commentary or additional explanation.
            Do not describe the image or invent text. If the image has no readable text, output exactly this and nothing else: NO_TEXT_FOUND
            """;

    private static final String SINGLE_STRATEGY_PLAIN_PROMPT_TEMPLATE =
            """
            Extract all the text from this image and translate it into %1$s.
            %3$s\
            Return only the translated text, without any commentary, formatting, or additional explanation.
            Do not describe the image or invent text. If the image has no readable text, output exactly this and nothing else: NO_TEXT_FOUND
            """;

    // Source language and JSON output, copied from copilot-backend's vision translation
    // (ZasMessageService.translateImageMessage). Used for /pdf and /md jobs when zia.translation.source-language.enabled.
    // No blank line inside: withToolInstruction inserts the acronym instruction at the first blank line of the prompt.
    private static final String SOURCE_LANGUAGE_INSTRUCTION =
            """
            Detect the language of the source text as "detectedLanguage".
            Translate the language name in "detectedLanguage" into %2$s. Examples:
            - If the detected language is French and the target language is French → "Français"
            - If the detected language is German and the target language is French → "Allemand"
            - If the detected language is English and the target language is French → "Anglais"
            - If the detected language is Spanish and the target language is English → "Spanish"
            Output format:
            - Return valid JSON only.
            - The translated text MUST be in "translatedText".
            - The detected language MUST be in "detectedLanguage".
            - The target language MUST be in "targetLanguage".
            - Do NOT include extra fields.
            """;

    // TRANSLATE_PROMPT_TEMPLATE with the source language and the JSON output instead of "Return only the translated text".
    private static final String TRANSLATE_WITH_LANGUAGE_PROMPT_TEMPLATE =
            """
            Translate the following text into %1$s.
            %3$s\
            Preserve all Markdown formatting (headings, tables, lists) exactly as-is, inside "translatedText".
            """ + SOURCE_LANGUAGE_INSTRUCTION + """

            Text to translate into %2$s:

            %4$s
            """;

    // SINGLE_STRATEGY_PROMPT_TEMPLATE with the source language and the JSON output.
    private static final String SINGLE_STRATEGY_WITH_LANGUAGE_PROMPT_TEMPLATE =
            """
            Extract all the text from this image and translate it into %1$s.
            %3$s\
            Preserve the document structure using Markdown inside "translatedText": headings (#, ##), tables (| col |), bullet lists (- item).
            """ + SOURCE_LANGUAGE_INSTRUCTION;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    // Added to the prompt only when the acronym lookup tool is offered (see withToolInstruction).
    private static final String ACRONYM_TOOL_INSTRUCTION =
            """
            Acronyms: you may call the lookup_acronyms tool ONCE, before translating, with all the acronyms of the source text together and the language of the source text. Web and e-mail addresses are not acronyms. Currency codes, units and article numbers are not acronyms. If the source text has no acronym, do not call the tool.
            - The tool result is final. Once you have it, do not call lookup_acronyms again (not with the same acronyms, not with other acronyms, not with another language): write the translation right away.
            - If the tool finds an acronym and one candidate's full name or definition matches its meaning in this text, write one of that candidate's targetForms at every occurrence of the acronym, also inside compound words.
            - If no candidate matches its meaning in this text, the acronym means something else here: translate it as you normally would.
            - If the tool does not find an acronym, translate it as you normally would.
            """;

    /**
     * A translation and the prompt variant that produced it: {@code withAcronymTool} is false when the tool is disabled
     * or when the text comes from the retry without it (lookup cap reached).
     */
    public record Translation(String text, boolean withAcronymTool) { }

    private static final Logger log = LoggerFactory.getLogger(TextTranslationService.class);

    private final ChatClient llmClient;
    private final ChatClient visionClient;
    private final VisionImagePreprocessor imagePreprocessor;
    private final Optional<AcronymLookupTool> acronymLookupTool;

    /**
     * @param acronymLookupTool present only when {@code zia.translation.glossary.tool-enabled=true}
     */
    public TextTranslationService(
            @Qualifier("llmChatClient") ChatClient llmClient,
            @Qualifier("visionChatClient") ChatClient visionClient,
            VisionImagePreprocessor imagePreprocessor,
            Optional<AcronymLookupTool> acronymLookupTool) {

        this.llmClient = llmClient;
        this.visionClient = visionClient;
        this.imagePreprocessor = imagePreprocessor;
        this.acronymLookupTool = acronymLookupTool;
    }

    public List<String> translatePages(List<String> extractedPages, TargetLanguage targetLanguage) {
        return translatePages(extractedPages, targetLanguage, true);
    }

    public List<String> translatePages(List<String> extractedPages, TargetLanguage targetLanguage, boolean renderAsMarkdown) {
        List<String> translated = new ArrayList<>(extractedPages.size());
        for (String pageText : extractedPages) {
            translated.add(translatePage(pageText, targetLanguage, renderAsMarkdown));
        }
        return translated;
    }

    /**
     * Translates the text of one page (OCR output of the TWO-step strategy) in one blocking LLM call.
     */
    public String translatePage(String extractedText, TargetLanguage targetLanguage, boolean renderAsMarkdown) {
        String template = renderAsMarkdown ? TRANSLATE_PROMPT_TEMPLATE : TRANSLATE_PLAIN_PROMPT_TEMPLATE;
        return call(llmClient, buildPrompt(template, targetLanguage, extractedText), null,
                acronymToolLanguage(targetLanguage)).text();
    }

    /**
     * Translates one rendered page image directly with the vision model (single strategy), in one blocking call.
     */
    public String translatePageSingleStrategy(BufferedImage pageImage, TargetLanguage targetLanguage, boolean renderAsMarkdown) {
        String promptTemplate = renderAsMarkdown ? SINGLE_STRATEGY_PROMPT_TEMPLATE : SINGLE_STRATEGY_PLAIN_PROMPT_TEMPLATE;
        Media media = imagePreprocessor.toMedia(pageImage);
        return translateVisionPage(promptTemplate, targetLanguage, media);
    }

    private String translateVisionPage(String promptTemplate, TargetLanguage targetLanguage, Media media) {
        String result = call(visionClient, buildPrompt(promptTemplate, targetLanguage, ""), media,
                acronymToolLanguage(targetLanguage)).text();
        String stripped = result.strip();
        return stripped.isEmpty() || stripped.equalsIgnoreCase(NO_TEXT_MARKER) ? "" : result;
    }

    /**
     * Translates the text of one page (TWO-step strategy) into Markdown and gets its source language, in one JSON
     * answer. When the answer cannot be used, the page is translated again with {@link #translatePage}.
     */
    public PageTranslation translatePageWithLanguage(String extractedText, TargetLanguage targetLanguage) {
        return withLanguage(llmClient, TRANSLATE_WITH_LANGUAGE_PROMPT_TEMPLATE, targetLanguage, extractedText, null,
                () -> translatePage(extractedText, targetLanguage, true));
    }

    /**
     * Single strategy counterpart of {@link #translatePageWithLanguage}.
     */
    public PageTranslation translatePageSingleStrategyWithLanguage(BufferedImage pageImage, TargetLanguage targetLanguage) {
        Media media = imagePreprocessor.toMedia(pageImage);
        return withLanguage(visionClient, SINGLE_STRATEGY_WITH_LANGUAGE_PROMPT_TEMPLATE, targetLanguage, "", media,
                () -> translateVisionPage(SINGLE_STRATEGY_PROMPT_TEMPLATE, targetLanguage, media));
    }

    /**
     * A language problem never fails the page: an answer that is cut off, is not JSON or has no
     * {@code translatedText} is logged and the page is translated again with today's prompt, without language.
     */
    private PageTranslation withLanguage(ChatClient client, String template, TargetLanguage targetLanguage, String text,
                                         Media media, Supplier<String> fallback) {
        try {
            // The JSON is asked in the prompt only: with a response_format (json_schema), vLLM's guided decoding lets the
            // model write nothing but the JSON object, so it would never call lookup_acronyms.
            String answer = call(client, buildPrompt(template, targetLanguage, text), media,
                    acronymToolLanguage(targetLanguage)).text();
            return parsePageTranslation(answer);
        } catch (RuntimeException exception) {
            if (!isUnusableAnswer(exception)) {
                throw exception;
            }
            log.warn("Unusable translation with source language ({}): translating the page again without it",
                    exception.getMessage());
            return new PageTranslation(fallback.get(), null);
        }
    }

    static PageTranslation parsePageTranslation(String answer) {
        if (answer == null) {
            throw new UnusableAnswerException("Empty answer", null);
        }
        int start = answer.indexOf('{');
        int end = answer.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new UnusableAnswerException("No JSON object in the answer", null);
        }
        JsonNode root;
        try {
            root = JSON.readTree(answer.substring(start, end + 1));
        } catch (JacksonException exception) {
            throw new UnusableAnswerException("Invalid JSON in the answer", exception);
        }
        JsonNode translated = root.get("translatedText");
        if (translated == null || !translated.isString()) {
            throw new UnusableAnswerException("No translatedText in the answer", null);
        }
        JsonNode language = root.get("detectedLanguage");
        String detected = language != null && language.isString() && !language.asString().isBlank()
                ? language.asString().strip()
                : null;
        return new PageTranslation(translated.asString(), detected);
    }

    private static boolean isUnusableAnswer(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof IncompleteGenerationException || cause instanceof UnusableAnswerException) {
                return true;
            }
        }
        return false;
    }

    /** The JSON answer of a translation with source language cannot be used. */
    static final class UnusableAnswerException extends RuntimeException {
        UnusableAnswerException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Version of the {@code /plain-text} prompt: the first 8 hex characters of the SHA-256 of its instructions (template,
     * language instruction, acronym instruction when used), without the text. It changes whenever the prompt is edited,
     * so feedback can be compared before and after.
     *
     * @param withAcronymTool the variant that produced the translation, see {@link Translation#withAcronymTool()}
     */
    public String plainTextPromptVersion(boolean withAcronymTool) {
        String prompt = LANGUAGE_INSTRUCTION + TRANSLATE_PLAIN_PROMPT_TEMPLATE
                + (withAcronymTool ? ACRONYM_TOOL_INSTRUCTION : "");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(prompt.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    /**
     * Translates a single plain text in one blocking (non-streamed) LLM call.
     */
    public Translation translateText(String text, TargetLanguage targetLanguage) {
        return call(llmClient, buildPrompt(TRANSLATE_PLAIN_PROMPT_TEMPLATE, targetLanguage, text), null,
                acronymToolLanguage(targetLanguage));
    }

    /**
     * Streams the translation of a single text page token-by-token.
     */
    public Flux<String> translatePageStream(String extractedText, TargetLanguage targetLanguage) {
        return stream(llmClient, buildPrompt(TRANSLATE_PLAIN_PROMPT_TEMPLATE, targetLanguage, extractedText), null,
                acronymToolLanguage(targetLanguage));
    }

    /**
     * Streams the translation of a single image page (single strategy) token-by-token. The {@link #NO_TEXT_MARKER}
     * is filtered out via {@link #suppressNoTextMarker} so blank pages never show it to the user mid-stream.
     */
    public Flux<String> translatePageSingleStrategyStream(BufferedImage pageImage, TargetLanguage targetLanguage) {
        Media media = imagePreprocessor.toMedia(pageImage);
        Flux<String> tokens = stream(visionClient, buildPrompt(SINGLE_STRATEGY_PLAIN_PROMPT_TEMPLATE, targetLanguage, ""), media,
                acronymToolLanguage(targetLanguage));
        return suppressNoTextMarker(tokens);
    }

    /**
     * One translation call, with the acronym tool when enabled. When the model goes over the lookup cap (it keeps
     * calling the tool instead of translating), the translation is made again once, without the tool.
     */
    private Translation call(ChatClient client, String prompt, Media media, Optional<String> toolLanguage) {
        if (toolLanguage.isEmpty()) {
            return translation(request(client, prompt, media), false);
        }
        try {
            return translation(
                    withAcronymTool(request(client, withToolInstruction(prompt, toolLanguage), media), toolLanguage), true);
        } catch (RuntimeException exception) {
            if (!isToolCallLimitExceeded(exception)) {
                throw exception;
            }
            logToolLimitFallback(exception);
            return translation(request(client, prompt, media), false);
        }
    }

    private static Translation translation(ChatClient.ChatClientRequestSpec request, boolean withAcronymTool) {
        String text = request.call().content();
        return new Translation(text != null ? text : "", withAcronymTool);
    }

    /** Streaming counterpart of {@link #call}: the tool rounds stream no token, so the fallback starts clean. */
    private Flux<String> stream(ChatClient client, String prompt, Media media, Optional<String> toolLanguage) {
        if (toolLanguage.isEmpty()) {
            return request(client, prompt, media).stream().content();
        }
        return withAcronymTool(request(client, withToolInstruction(prompt, toolLanguage), media), toolLanguage)
                .stream()
                .content()
                .onErrorResume(TextTranslationService::isToolCallLimitExceeded, exception -> {
                    logToolLimitFallback(exception);
                    return request(client, prompt, media).stream().content();
                });
    }

    /**
     * Holds tokens only while they could still form the {@link #NO_TEXT_MARKER} sentinel with optional
     * surrounding whitespace. As soon as the buffer diverges, it is flushed as-is and later tokens are
     * forwarded unchanged. Blank responses and padded markers emit nothing.
     */
    static Flux<String> suppressNoTextMarker(Flux<String> source) {
        return Flux.defer(() -> {
            StringBuilder buffer = new StringBuilder();
            boolean[] passthrough = {false};
            return source.<String>handle((token, sink) -> {
                if (passthrough[0]) {
                    sink.next(token);
                    return;
                }
                buffer.append(token);
                String buffered = buffer.toString();
                String candidate = buffered.stripLeading();
                boolean couldBeMarker = NO_TEXT_MARKER.regionMatches(true, 0, candidate, 0, candidate.length())
                        || candidate.stripTrailing().equalsIgnoreCase(NO_TEXT_MARKER);
                if (!couldBeMarker) {
                    passthrough[0] = true;
                    sink.next(buffered);
                }
            }).concatWith(Flux.defer(() -> {
                String buffered = buffer.toString();
                if (!passthrough[0] && !buffered.isBlank() && !buffered.strip().equalsIgnoreCase(NO_TEXT_MARKER)) {
                    return Flux.just(buffered);
                }
                return Flux.empty();
            }));
        });
    }

    private static ChatClient.ChatClientRequestSpec request(ChatClient client, String prompt, Media media) {
        if (media == null) {
            return client.prompt().user(prompt);
        }
        UserMessage message = UserMessage.builder()
                .text(prompt)
                .media(media)
                .build();
        return client.prompt().messages(message);
    }

    static boolean isToolCallLimitExceeded(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ToolCallLimitReachedException || cause instanceof ToolCallLimitExceededException) {
                return true;
            }
        }
        return false;
    }

    private static void logToolLimitFallback(Throwable exception) {
        log.warn("The model went over the {} lookup cap ({}): translating again without the tool",
                AcronymLookupTool.TOOL_NAME, exception.getMessage());
    }

    static String buildPrompt(String template, TargetLanguage targetLanguage, String text) {
        String languageInstruction = LANGUAGE_INSTRUCTION.formatted(targetLanguage.promptLabel(), targetLanguage.englishName());
        return template.formatted(targetLanguage.promptLabel(), targetLanguage.englishName(), languageInstruction, text);
    }

    /**
     * The glossary language code of the target language when the tool is enabled, empty otherwise.
     * Every {@link TargetLanguage} (fr, de, it, en) is a glossary language.
     */
    private Optional<String> acronymToolLanguage(TargetLanguage targetLanguage) {
        return acronymLookupTool.map(tool -> targetLanguage.code());
    }

    /**
     * Inserts the acronym instruction after the task, before the text to translate (text prompts have a blank
     * line before "Text to translate into …"); image prompts have no text part, so it goes at the end.
     */
    private static String withToolInstruction(String prompt, Optional<String> toolLanguage) {
        if (toolLanguage.isEmpty()) {
            return prompt;
        }
        int endOfTask = prompt.indexOf("\n\n");
        return endOfTask < 0
                ? prompt + "\n" + ACRONYM_TOOL_INSTRUCTION
                : prompt.substring(0, endOfTask) + "\n\n" + ACRONYM_TOOL_INSTRUCTION + "\n" + prompt.substring(endOfTask + 2);
    }

    /**
     * Offers the lookup_acronyms tool to the model. The target language goes in the tool context, which
     * Spring AI hands to the tool method but never sends to the model.
     */
    private ChatClient.ChatClientRequestSpec withAcronymTool(ChatClient.ChatClientRequestSpec request, Optional<String> toolLanguage) {
        if (toolLanguage.isEmpty()) {
            return request;
        }
        return request
                .tools(acronymLookupTool.orElseThrow())
                .toolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, toolLanguage.get()));
    }
}
