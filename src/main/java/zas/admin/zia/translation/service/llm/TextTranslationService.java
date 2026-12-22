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
import zas.admin.zia.translation.service.ToolCallLimitReachedException;
import zas.admin.zia.translation.service.glossary.AcronymLookupTool;
import zas.admin.zia.translation.service.image.VisionImagePreprocessor;
import zas.admin.zia.translation.service.language.TargetLanguage;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    // Added to the prompt only when the acronym lookup tool is offered (see withToolInstruction).
    private static final String ACRONYM_TOOL_INSTRUCTION =
            """
            Acronyms: you may call the lookup_acronyms tool ONCE, before translating, with all the acronyms of the source text together and the language of the source text. Web and e-mail addresses are not acronyms. Currency codes, units and article numbers are not acronyms. If the source text has no acronym, do not call the tool.
            - The tool result is final. Once you have it, do not call lookup_acronyms again (not with the same acronyms, not with other acronyms, not with another language): write the translation right away.
            - If the tool finds an acronym and one candidate's full name or definition matches its meaning in this text, write one of that candidate's targetForms at every occurrence of the acronym, also inside compound words.
            - If no candidate matches its meaning in this text, the acronym means something else here: translate it as you normally would.
            - If the tool does not find an acronym, translate it as you normally would.
            """;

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
        String result = call(llmClient, buildPrompt(template, targetLanguage, extractedText), null,
                acronymToolLanguage(targetLanguage));
        return result != null ? result : "";
    }

    /**
     * Translates one rendered page image directly with the vision model (single strategy), in one blocking call.
     */
    public String translatePageSingleStrategy(BufferedImage pageImage, TargetLanguage targetLanguage, boolean renderAsMarkdown) {
        String promptTemplate = renderAsMarkdown ? SINGLE_STRATEGY_PROMPT_TEMPLATE : SINGLE_STRATEGY_PLAIN_PROMPT_TEMPLATE;
        Media media = imagePreprocessor.toMedia(pageImage);
        String result = call(visionClient, buildPrompt(promptTemplate, targetLanguage, ""), media,
                acronymToolLanguage(targetLanguage));
        String stripped = result == null ? "" : result.strip();
        return stripped.isEmpty() || stripped.equalsIgnoreCase(NO_TEXT_MARKER) ? "" : result;
    }

    /**
     * Translates a single plain text in one blocking (non-streamed) LLM call.
     */
    public String translateText(String text, TargetLanguage targetLanguage) {
        String result = call(llmClient, buildPrompt(TRANSLATE_PLAIN_PROMPT_TEMPLATE, targetLanguage, text), null,
                acronymToolLanguage(targetLanguage));
        return result != null ? result : "";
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
    private String call(ChatClient client, String prompt, Media media, Optional<String> toolLanguage) {
        if (toolLanguage.isEmpty()) {
            return request(client, prompt, media).call().content();
        }
        try {
            return withAcronymTool(request(client, withToolInstruction(prompt, toolLanguage), media), toolLanguage)
                    .call()
                    .content();
        } catch (RuntimeException exception) {
            if (!isToolCallLimitExceeded(exception)) {
                throw exception;
            }
            logToolLimitFallback(exception);
            return request(client, prompt, media).call().content();
        }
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
     * Suppresses the {@link #NO_TEXT_MARKER} sentinel from a streamed answer without buffering more than its
     * length: tokens are held only while the accumulated buffer could still be forming the marker. As soon as
     * it diverges or grows past the marker's length, the buffer is flushed as-is and every later token is
     * forwarded unchanged (live streaming resumes). If the stream ends with the buffer exactly equal to the
     * marker, nothing is emitted.
     */
    static Flux<String> suppressNoTextMarker(Flux<String> source) {
        return Flux.create(sink -> {
            StringBuilder buffer = new StringBuilder();
            boolean[] passthrough = {false};
            source.subscribe(
                    token -> {
                        if (passthrough[0]) {
                            sink.next(token);
                            return;
                        }
                        buffer.append(token);
                        boolean stillPrefix = buffer.length() <= NO_TEXT_MARKER.length()
                                && NO_TEXT_MARKER.regionMatches(true, 0, buffer.toString(), 0, buffer.length());
                        if (!stillPrefix) {
                            passthrough[0] = true;
                            sink.next(buffer.toString());
                        }
                    },
                    sink::error,
                    () -> {
                        if (!passthrough[0] && !buffer.toString().strip().equalsIgnoreCase(NO_TEXT_MARKER)) {
                            sink.next(buffer.toString());
                        }
                        sink.complete();
                    });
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
