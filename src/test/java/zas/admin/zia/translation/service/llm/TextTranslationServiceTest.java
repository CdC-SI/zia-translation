package zas.admin.zia.translation.service.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import zas.admin.zia.translation.service.ToolCallLimitReachedException;
import zas.admin.zia.translation.service.glossary.AcronymLookupTool;
import zas.admin.zia.translation.service.image.VisionImagePreprocessor;
import zas.admin.zia.translation.service.language.TargetLanguage;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TextTranslationServiceTest {

    private static final BufferedImage PAGE = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);

    @Mock
    private ChatClient llmClient;

    @Mock
    private ChatClient visionClient;

    @Mock
    private VisionImagePreprocessor imagePreprocessor;

    @Mock
    private AcronymLookupTool acronymLookupTool;

    @Test
    void translatePages_singlePage_returnsTranslation() {
        stubLlmClient("Texte traduit");
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        List<String> result = service.translatePages(List.of("Source text"), TargetLanguage.FR);

        assertThat(result).containsExactly("Texte traduit");
    }

    @Test
    void translatePages_multiplePages_returnsOneTranslationPerPage() {
        stubLlmClient("Translated");
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        List<String> result = service.translatePages(List.of("Page 1", "Page 2", "Page 3"), TargetLanguage.DE);

        assertThat(result).hasSize(3);
    }

    @Test
    void translatePages_nullContent_returnsEmptyString() {
        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn(null);

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List<String> result = service.translatePages(List.of("text"), TargetLanguage.FR);

        assertThat(result).containsExactly("");
    }

    @Test
    void translatePageSingleStrategy_singlePage_returnsTranslation() {
        stubImagePreprocessor();
        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Translated via vision");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(any(Message.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List<String> result = List.of(service.translatePageSingleStrategy(PAGE, TargetLanguage.FR, true));

        assertThat(result).containsExactly("Translated via vision");
    }

    @Test
    void translatePages_renderAsMarkdownFalse_doesNotIncludeMarkdownInstructions() {
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Plain translated text");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(promptCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List<String> result = service.translatePages(List.of("Some text"), TargetLanguage.FR, false);

        assertThat(result).containsExactly("Plain translated text");
        assertThat(promptCaptor.getValue())
                .doesNotContain("Markdown")
                .doesNotContain("headings")
                .doesNotContain("tables");
    }

    @Test
    void translatePages_renderAsMarkdownTrue_includesMarkdownInstructions() {
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("# Markdown translated text");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(promptCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List<String> result = service.translatePages(List.of("Some text"), TargetLanguage.FR, true);

        assertThat(result).containsExactly("# Markdown translated text");
        assertThat(promptCaptor.getValue()).contains("Markdown");
    }

    @Test
    void translatePageSingleStrategy_renderAsMarkdownFalse_doesNotIncludeMarkdownInstructions() {
        stubImagePreprocessor();
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Plain vision result");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(messageCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List<String> result = List.of(service.translatePageSingleStrategy(PAGE, TargetLanguage.FR, false));

        assertThat(result).containsExactly("Plain vision result");
        assertThat(messageCaptor.getValue().getText())
                .doesNotContain("Markdown")
                .doesNotContain("headings")
                .doesNotContain("tables");
    }

    @Test
    void translatePageSingleStrategy_renderAsMarkdownTrue_includesMarkdownInstructions() {
        stubImagePreprocessor();
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("# Vision markdown result");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(messageCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List<String> result = List.of(service.translatePageSingleStrategy(PAGE, TargetLanguage.FR, true));

        assertThat(result).containsExactly("# Vision markdown result");
        assertThat(messageCaptor.getValue().getText()).contains("Markdown");
    }

    @Test
    void translatePageStream_streamsTokens() {
        ChatClient.StreamResponseSpec streamResponseSpec = mock(ChatClient.StreamResponseSpec.class);
        when(streamResponseSpec.content()).thenReturn(Flux.just("Bonjour", " le", " monde"));

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        StepVerifier.create(service.translatePageStream("Hello world", TargetLanguage.FR))
                .expectNext("Bonjour")
                .expectNext(" le")
                .expectNext(" monde")
                .verifyComplete();
    }

    @Test
    void translatePageSingleStrategyStream_streamsTokens() {
        stubImagePreprocessor();
        ChatClient.StreamResponseSpec streamResponseSpec = mock(ChatClient.StreamResponseSpec.class);
        when(streamResponseSpec.content()).thenReturn(Flux.just("Token1", "Token2"));

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(any(Message.class))).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        StepVerifier.create(service.translatePageSingleStrategyStream(PAGE, TargetLanguage.DE))
                .expectNext("Token1")
                .expectNext("Token2")
                .verifyComplete();
    }

    @Test
    void translatePageSingleStrategy_usesPreprocessedJpegMedia() {
        stubImagePreprocessor();
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Translated via vision");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(messageCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List.of(service.translatePageSingleStrategy(PAGE, TargetLanguage.FR, true));

        verify(imagePreprocessor).toMedia(any(BufferedImage.class));
        UserMessage message = (UserMessage) messageCaptor.getValue();
        assertThat(message.getMedia().get(0).getMimeType()).isEqualTo(MimeTypeUtils.IMAGE_JPEG);
    }

    @Test
    void translatePageSingleStrategyStream_usesPreprocessedJpegMedia() {
        stubImagePreprocessor();
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);

        ChatClient.StreamResponseSpec streamResponseSpec = mock(ChatClient.StreamResponseSpec.class);
        when(streamResponseSpec.content()).thenReturn(Flux.just("Token1"));

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(messageCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        StepVerifier.create(service.translatePageSingleStrategyStream(PAGE, TargetLanguage.DE))
                .expectNext("Token1")
                .verifyComplete();

        verify(imagePreprocessor).toMedia(any(BufferedImage.class));
        UserMessage message = (UserMessage) messageCaptor.getValue();
        assertThat(message.getMedia().get(0).getMimeType()).isEqualTo(MimeTypeUtils.IMAGE_JPEG);
    }

    private void stubImagePreprocessor() {
        Media jpegMedia = new Media(MimeTypeUtils.IMAGE_JPEG, new ByteArrayResource(new byte[]{9, 9, 9}));
        when(imagePreprocessor.toMedia(any(BufferedImage.class))).thenReturn(jpegMedia);
    }

    @Test
    void translateText_returnsTranslation() {
        stubLlmClient("Bonjour le monde");
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        String result = service.translateText("Hello world", TargetLanguage.FR);

        assertThat(result).isEqualTo("Bonjour le monde");
    }

    @Test
    void translateText_usesPlainPrompt_nonStreamedCall() {
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Translated plain text");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(promptCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        String result = service.translateText("Some text", TargetLanguage.FR);

        assertThat(result).isEqualTo("Translated plain text");
        assertThat(promptCaptor.getValue())
                .doesNotContain("Markdown")
                .doesNotContain("headings")
                .doesNotContain("tables");
    }

    @Test
    void translateText_nullContent_returnsEmptyString() {
        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn(null);

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        String result = service.translateText("text", TargetLanguage.FR);

        assertThat(result).isEmpty();
    }

    private void stubLlmClient(String content) {
        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn(content);

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);
    }

    @Test
    void translatePages_promptNamesTargetLanguageExplicitly() {
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Hallo");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(promptCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        service.translatePages(List.of("Bonjour"), TargetLanguage.DE);

        assertThat(promptCaptor.getValue())
                .contains("into German (Deutsch, ISO 639-1 code \"de\")")
                .contains("MUST be written entirely in German")
                .contains("Text to translate into German:")
                .endsWith("Bonjour\n");
    }

    @Test
    void translatePageSingleStrategy_promptNamesTargetLanguageExplicitly() {
        stubImagePreprocessor();
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("Testo");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.messages(messageCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(visionClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        List.of(service.translatePageSingleStrategy(PAGE, TargetLanguage.IT, true));

        assertThat(messageCaptor.getValue().getText())
                .contains("translate it into Italian (italiano, ISO 639-1 code \"it\")")
                .contains("MUST be written entirely in Italian")
                .doesNotContain("%");
    }

    @Test
    void translateText_sourceTextWithPercentSign_isKeptVerbatim() {
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn("100 %");

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        when(requestSpec.user(promptCaptor.capture())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);

        when(llmClient.prompt()).thenReturn(requestSpec);

        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());
        service.translateText("100 %s %d", TargetLanguage.EN);

        assertThat(promptCaptor.getValue())
                .contains("into English (ISO 639-1 code \"en\")")
                .contains("100 %s %d");
    }

    @Test
    void translatePages_toolEnabled_offersAcronymToolAndPutsInstructionBeforeTheText() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec("Texte");
        when(llmClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        withTool().translatePages(List.of("Die AHV"), TargetLanguage.FR);

        verify(requestSpec).user(promptCaptor.capture());
        verify(requestSpec).tools(acronymLookupTool);
        verify(requestSpec).toolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, "fr"));
        String prompt = promptCaptor.getValue();
        assertThat(prompt.indexOf("lookup_acronyms"))
                .isGreaterThan(prompt.indexOf("Return only the translated text"))
                .isLessThan(prompt.indexOf("Text to translate into French"));
        assertThat(prompt).endsWith("Die AHV\n");
    }

    @Test
    void translatePageSingleStrategy_toolEnabled_offersAcronymTool() {
        stubImagePreprocessor();
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec("Texte");
        when(visionClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);

        List.of(withTool().translatePageSingleStrategy(PAGE, TargetLanguage.FR, true));

        verify(requestSpec).messages(messageCaptor.capture());
        verify(requestSpec).tools(acronymLookupTool);
        verify(requestSpec).toolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, "fr"));
        assertThat(messageCaptor.getValue().getText()).contains("lookup_acronyms");
    }

    @Test
    void translateText_toolEnabled_offersAcronymTool() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec("Die AHV");
        when(llmClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        String result = withTool().translateText("L'AVS", TargetLanguage.DE);

        assertThat(result).isEqualTo("Die AHV");
        verify(requestSpec).user(promptCaptor.capture());
        verify(requestSpec).tools(acronymLookupTool);
        verify(requestSpec).toolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, "de"));
        assertThat(promptCaptor.getValue()).contains("lookup_acronyms").endsWith("L'AVS\n");
    }

    @Test
    void translatePageStream_toolEnabled_offersAcronymTool() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningStreamSpec(Flux.just("Bonjour"));
        when(llmClient.prompt()).thenReturn(requestSpec);

        StepVerifier.create(withTool().translatePageStream("Guten Tag", TargetLanguage.DE))
                .expectNext("Bonjour")
                .verifyComplete();

        verify(requestSpec).tools(acronymLookupTool);
        verify(requestSpec).toolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, "de"));
    }

    @Test
    void translatePageSingleStrategyStream_toolEnabled_offersAcronymTool() {
        stubImagePreprocessor();
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningStreamSpec(Flux.just("Token"));
        when(visionClient.prompt()).thenReturn(requestSpec);

        StepVerifier.create(withTool().translatePageSingleStrategyStream(PAGE, TargetLanguage.IT))
                .expectNext("Token")
                .verifyComplete();

        verify(requestSpec).tools(acronymLookupTool);
        verify(requestSpec).toolContext(Map.of(AcronymLookupTool.TARGET_LANGUAGE, "it"));
    }

    @Test
    void translatePages_toolDisabled_doesNotOfferTool() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec("Texte");
        when(llmClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty())
                .translatePages(List.of("Die AHV"), TargetLanguage.FR);

        verify(requestSpec).user(promptCaptor.capture());
        verify(requestSpec, never()).tools(any());
        verify(requestSpec, never()).toolContext(any());
        assertThat(promptCaptor.getValue()).doesNotContain("lookup_acronyms");
    }

    @Test
    void translateText_toolLimitExceeded_translatesAgainWithoutTheTool() {
        ChatClient.ChatClientRequestSpec withToolSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(withToolSpec.call()).thenThrow(toolLimitExceeded());
        ChatClient.ChatClientRequestSpec withoutToolSpec = selfReturningCallSpec("Die AHV");
        when(llmClient.prompt()).thenReturn(withToolSpec, withoutToolSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        String result = withTool().translateText("L'AVS", TargetLanguage.DE);

        assertThat(result).isEqualTo("Die AHV");
        verify(withToolSpec).tools(acronymLookupTool);
        verify(withoutToolSpec, never()).tools(any());
        verify(withoutToolSpec, never()).toolContext(any());
        verify(withoutToolSpec).user(promptCaptor.capture());
        assertThat(promptCaptor.getValue()).doesNotContain("lookup_acronyms").endsWith("L'AVS\n");
    }

    @Test
    void translateText_otherFailure_isNotRetried() {
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(requestSpec.call()).thenThrow(new IllegalStateException("server down"));
        when(llmClient.prompt()).thenReturn(requestSpec);

        assertThatThrownBy(() -> withTool().translateText("L'AVS", TargetLanguage.DE))
                .isInstanceOf(IllegalStateException.class);
        verify(llmClient).prompt();
    }

    @Test
    void translatePageStream_toolLimitExceeded_streamsATranslationWithoutTheTool() {
        ChatClient.ChatClientRequestSpec withToolSpec = selfReturningStreamSpec(Flux.error(toolLimitExceeded()));
        ChatClient.ChatClientRequestSpec withoutToolSpec = selfReturningStreamSpec(Flux.just("Bon", "jour"));
        when(llmClient.prompt()).thenReturn(withToolSpec, withoutToolSpec);

        StepVerifier.create(withTool().translatePageStream("Guten Tag", TargetLanguage.FR))
                .expectNext("Bon", "jour")
                .verifyComplete();

        verify(withoutToolSpec, never()).tools(any());
    }

    @Test
    void isToolCallLimitExceeded_looksThroughWrappingExceptions() {
        assertThat(TextTranslationService.isToolCallLimitExceeded(new RuntimeException(toolLimitExceeded()))).isTrue();
        assertThat(TextTranslationService.isToolCallLimitExceeded(
                new ToolCallLimitExceededException(AcronymLookupTool.TOOL_NAME, 2, null))).isTrue();
        assertThat(TextTranslationService.isToolCallLimitExceeded(new RuntimeException("other"))).isFalse();
    }

    private static ToolCallLimitReachedException toolLimitExceeded() {
        return new ToolCallLimitReachedException("cap reached");
    }

    // --- translation with source language (/pdf and /md jobs) ---

    private static final String JSON_ANSWER =
            "{\"translatedText\": \"# Titre\\n\\nTexte\", \"detectedLanguage\": \"Allemand\", \"targetLanguage\": \"French\"}";

    private static ChatClient.ChatClientRequestSpec selfReturningCallSpec(String first, String second) {
        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn(first, second);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        return requestSpec;
    }

    @Test
    void translatePageWithLanguage_parsesTheJsonAnswer_askedInThePromptByDefault() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec(JSON_ANSWER);
        when(llmClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        PageTranslation result = service.translatePageWithLanguage("# Titel\n\nText", TargetLanguage.FR);

        assertThat(result).isEqualTo(new PageTranslation("# Titre\n\nTexte", "Allemand"));
        verify(requestSpec).user(promptCaptor.capture());
        verify(requestSpec, never()).options(any(org.springframework.ai.chat.prompt.ChatOptions.Builder.class));
        assertThat(promptCaptor.getValue())
                .contains("Detect the language of the source text as \"detectedLanguage\"")
                .contains("Translate the language name in \"detectedLanguage\" into French")
                .contains("\"Allemand\"")
                .contains("The translated text MUST be in \"translatedText\"")
                .doesNotContain("Return only the translated text")
                .endsWith("# Titel\n\nText\n");
    }

    @Test
    void translatePageWithLanguage_notJson_translatesAgainWithTodaysPrompt() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec("Titre sans JSON", "# Titre");
        when(llmClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        PageTranslation result = service.translatePageWithLanguage("# Titel", TargetLanguage.FR);

        assertThat(result).isEqualTo(new PageTranslation("# Titre", null));
        verify(requestSpec, times(2)).user(promptCaptor.capture());
        assertThat(promptCaptor.getAllValues().get(1))
                .contains("Return only the translated text")
                .doesNotContain("detectedLanguage");
    }

    @Test
    void translatePageWithLanguage_cutOffAnswer_translatesAgainWithTodaysPrompt() {
        ChatClient.CallResponseSpec cutOff = mock(ChatClient.CallResponseSpec.class);
        when(cutOff.content()).thenThrow(new zas.admin.zia.translation.service.IncompleteGenerationException("length"));
        ChatClient.CallResponseSpec complete = mock(ChatClient.CallResponseSpec.class);
        when(complete.content()).thenReturn("# Titre");
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(requestSpec.call()).thenReturn(cutOff, complete);
        when(llmClient.prompt()).thenReturn(requestSpec);
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        assertThat(service.translatePageWithLanguage("# Titel", TargetLanguage.FR)).isEqualTo(new PageTranslation("# Titre", null));
    }

    @Test
    void translatePageWithLanguage_modelCallFails_isNotRetried() {
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(requestSpec.call()).thenThrow(new IllegalStateException("connection refused"));
        when(llmClient.prompt()).thenReturn(requestSpec);
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        assertThatThrownBy(() -> service.translatePageWithLanguage("Text", TargetLanguage.FR))
                .isInstanceOf(IllegalStateException.class);
        verify(requestSpec, times(1)).call();
    }

    @Test
    void translatePageWithLanguage_toolEnabled_offersAcronymToolBeforeTheText() {
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec(JSON_ANSWER);
        when(llmClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        withTool().translatePageWithLanguage("Die AHV", TargetLanguage.FR);

        verify(requestSpec).user(promptCaptor.capture());
        verify(requestSpec).tools(acronymLookupTool);
        String prompt = promptCaptor.getValue();
        assertThat(prompt.indexOf("lookup_acronyms"))
                .isGreaterThan(prompt.indexOf("Do NOT include extra fields"))
                .isLessThan(prompt.indexOf("Text to translate into French"));
    }

    @Test
    void translatePageSingleStrategyWithLanguage_visionJson_andMarkdownFallback() {
        stubImagePreprocessor();
        ChatClient.ChatClientRequestSpec requestSpec = selfReturningCallSpec("{oops", "# Titre");
        when(visionClient.prompt()).thenReturn(requestSpec);
        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
        TextTranslationService service = new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.empty());

        PageTranslation result = service.translatePageSingleStrategyWithLanguage(PAGE, TargetLanguage.FR);

        assertThat(result).isEqualTo(new PageTranslation("# Titre", null));
        verify(requestSpec, times(2)).messages(messageCaptor.capture());
        assertThat(messageCaptor.getAllValues().get(0).getText()).contains("detectedLanguage").contains("Extract all the text");
        assertThat(messageCaptor.getAllValues().get(1).getText())
                .contains("Return only the translated text in Markdown format")
                .doesNotContain("detectedLanguage");
        verify(imagePreprocessor, times(1)).toMedia(any(BufferedImage.class));
    }

    @Test
    void parsePageTranslation_fencedJson_blankLanguage_missingText() {
        assertThat(TextTranslationService.parsePageTranslation(
                "```json\n{\"translatedText\": \"Bonjour\", \"detectedLanguage\": \" \", \"targetLanguage\": \"French\"}\n```"))
                .isEqualTo(new PageTranslation("Bonjour", null));
        assertThatThrownBy(() -> TextTranslationService.parsePageTranslation("{\"detectedLanguage\": \"Allemand\"}"))
                .isInstanceOf(TextTranslationService.UnusableAnswerException.class);
        assertThatThrownBy(() -> TextTranslationService.parsePageTranslation("{\"translatedText\": "))
                .isInstanceOf(TextTranslationService.UnusableAnswerException.class);
    }

    private TextTranslationService withTool() {
        return new TextTranslationService(llmClient, visionClient, imagePreprocessor, Optional.of(acronymLookupTool));
    }

    private static ChatClient.ChatClientRequestSpec selfReturningCallSpec(String content) {
        ChatClient.CallResponseSpec callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        when(callResponseSpec.content()).thenReturn(content);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        return requestSpec;
    }

    private static ChatClient.ChatClientRequestSpec selfReturningStreamSpec(Flux<String> tokens) {
        ChatClient.StreamResponseSpec streamResponseSpec = mock(ChatClient.StreamResponseSpec.class);
        when(streamResponseSpec.content()).thenReturn(tokens);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        when(requestSpec.stream()).thenReturn(streamResponseSpec);
        return requestSpec;
    }
}
