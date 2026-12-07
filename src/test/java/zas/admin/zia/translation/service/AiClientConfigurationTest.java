package zas.admin.zia.translation.service;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.micrometer.observation.ObservationRegistry;
import reactor.test.StepVerifier;
import zas.admin.zia.translation.service.glossary.AcronymLookupTool;

@ExtendWith(OutputCaptureExtension.class)
class AiClientConfigurationTest {

    private static final String COMPLETION_RESPONSE = """
            {"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"test-model",
             "choices":[{"index":0,"message":{"role":"assistant","content":"bonjour"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    /** A model that asks for lookup_acronyms on every turn, like the loop seen in the dev logs (20.10). */
    private static final String TOOL_CALL_RESPONSE = """
            {"id":"chatcmpl-%1$d","object":"chat.completion","created":1,"model":"test-model",
             "choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
               {"id":"call_%1$d","type":"function","function":{"name":"lookup_acronyms",
                "arguments":"{\\"acronyms\\":[\\"AFam\\"],\\"sourceLanguage\\":\\"FR\\"}"}}]},
               "finish_reason":"tool_calls"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    /** The answer the server gives when the max-tokens cap is reached: no error, only the finish reason. */
    private static final String TRUNCATED_RESPONSE = """
            {"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"test-model",
             "choices":[{"index":0,"message":{"role":"assistant","content":"bonj"},"finish_reason":"length"}],
             "usage":{"prompt_tokens":1,"completion_tokens":8192,"total_tokens":8193}}
            """;

    private static final String STREAM_CHUNK = """
            data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test-model",\
            "choices":[{"index":0,"delta":{"role":"assistant","content":"%s"},"finish_reason":%s}]}

            """;

    /** The last chunk of a stream with include_usage: no choices, only the usage of the whole answer. */
    private static final String STREAM_USAGE_CHUNK = """
            data: {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"test-model",\
            "choices":[],"usage":{"prompt_tokens":1,"completion_tokens":8192,"total_tokens":8193}}

            """;

    private final AtomicReference<String> requestPath = new AtomicReference<>();
    private final AtomicReference<String> authorizationHeader = new AtomicReference<>();
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final AtomicReference<IntFunction<String>> responder = new AtomicReference<>(n -> COMPLETION_RESPONSE);
    private final AtomicReference<String> contentType = new AtomicReference<>("application/json");
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            authorizationHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = responder.get().apply(requestBodies.size()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType.get());
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void chatClientCallsOpenAiCompatibleEndpointUnderV1() {
        ChatClient client = new AiClientConfiguration()
                .llmChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        String content = client.prompt().user("hello").call().content();

        assertThat(content).isEqualTo("bonjour");
        assertThat(requestPath.get()).isEqualTo("/v1/chat/completions");
        assertThat(authorizationHeader.get()).isEqualTo("Bearer secret-key");
        assertThat(requestBodies.getLast()).contains("\"model\":\"test-model\"");
    }

    @Test
    void requestsCarryTheMaxTokensCap() {
        ChatClient client = new AiClientConfiguration()
                .visionChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        client.prompt().user("hello").call().content();

        assertThat(requestBodies.getLast()).containsPattern("\"max_(completion_)?tokens\":8192");
    }

    @Test
    void acronymLookupsAreCappedPerRequest() {
        // The fake model asks for the tool on every turn, like the loop seen on 04.11. Only the first 2 calls may
        // run; the 3rd ends the request instead of looping until the context is full.
        responder.set(n -> TOOL_CALL_RESPONSE.formatted(n));
        CountingLookupTool tool = new CountingLookupTool();
        ChatClient client = new AiClientConfiguration()
                .visionChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        assertThatThrownBy(() -> client.prompt().user("Les AFam sont versées.").tools(tool).call().content())
                .isInstanceOf(ToolCallLimitReachedException.class);
        assertThat(tool.executions.get()).isEqualTo(2);
        assertThat(requestBodies).hasSize(3);
    }

    @Test
    void streamedAcronymLookupsAreCappedPerRequest() {
        contentType.set("text/event-stream");
        responder.set(n -> """
                data: {"id":"chatcmpl-%1$d","object":"chat.completion.chunk","created":1,"model":"test-model",\
                "choices":[{"index":0,"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,\
                "id":"call_%1$d","type":"function","function":{"name":"lookup_acronyms",\
                "arguments":"{\\"acronyms\\":[\\"AFam\\"],\\"sourceLanguage\\":\\"FR\\"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """.formatted(n));
        CountingLookupTool tool = new CountingLookupTool();
        ChatClient client = new AiClientConfiguration()
                .llmChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        StepVerifier.create(client.prompt().user("Les AFam sont versées.").tools(tool).stream().content())
                .thenConsumeWhile(token -> true)
                .expectError(ToolCallLimitReachedException.class)
                .verify(Duration.ofSeconds(10));
        assertThat(tool.executions.get()).isEqualTo(2);
    }

    @Test
    void answerCutByMaxTokensCapFails() {
        responder.set(n -> TRUNCATED_RESPONSE);
        ChatClient client = new AiClientConfiguration()
                .visionChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        assertThatThrownBy(() -> client.prompt().user("hello").call().content())
                .isInstanceOf(IncompleteGenerationException.class);
    }

    @Test
    void answerCutByMaxTokensCapIsLoggedBeforeFailing(CapturedOutput output) {
        // FinishReasonAdvisor throws on finish_reason=length: PromptSizeLoggingAdvisor must have logged the
        // usage and finish reason of that answer first, or the diagnosis of a capped generation is lost.
        responder.set(n -> TRUNCATED_RESPONSE);
        ChatClient client = new AiClientConfiguration()
                .visionChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        assertThatThrownBy(() -> client.prompt().user("hello").call().content())
                .isInstanceOf(IncompleteGenerationException.class);
        assertThat(output.getAll())
                .contains("completionTokens=8192")
                .containsIgnoringCase("finishReason=length");
    }

    @Test
    void streamedAnswerCutByMaxTokensCapIsLoggedOnceWithItsText(CapturedOutput output) {
        // Text, finish reason and usage in separate chunks, as an OpenAI-compatible server sends them with
        // stream_options.include_usage. FinishReasonAdvisor cancels the stream on the "length" chunk.
        contentType.set("text/event-stream");
        responder.set(n -> STREAM_CHUNK.formatted("bon", "null") + STREAM_CHUNK.formatted("j", "\"length\"")
                + STREAM_USAGE_CHUNK + "data: [DONE]\n\n");
        ChatClient client = new AiClientConfiguration()
                .llmChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);
        Logger advisorLogger = (Logger) LoggerFactory.getLogger(PromptSizeLoggingAdvisor.class);
        Level previousLevel = advisorLogger.getLevel();
        advisorLogger.setLevel(Level.DEBUG);
        try {
            StepVerifier.create(client.prompt().user("hello").stream().content())
                    .thenConsumeWhile(token -> true)
                    .expectError(IncompleteGenerationException.class)
                    .verify(Duration.ofSeconds(10));
        } finally {
            advisorLogger.setLevel(previousLevel);
        }

        assertThat(output.getAll())
                .containsIgnoringCase("finishReason=length")
                .contains("4 answer chars, stream ended by")
                .contains("answer text: bonj");
        assertThat(output.getAll().split("LLM answer round 1: promptTokens", -1)).hasSize(2);
    }

    @Test
    void streamedAnswerAtInfoLevelIsCountedButItsTextIsNotLogged(CapturedOutput output) {
        contentType.set("text/event-stream");
        responder.set(n -> STREAM_CHUNK.formatted("bon", "null") + STREAM_CHUNK.formatted("jour", "\"stop\"")
                + "data: [DONE]\n\n");
        ChatClient client = new AiClientConfiguration()
                .llmChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);
        Logger advisorLogger = (Logger) LoggerFactory.getLogger(PromptSizeLoggingAdvisor.class);
        Level previousLevel = advisorLogger.getLevel();
        advisorLogger.setLevel(Level.INFO);
        try {
            client.prompt().user("hello").stream().content().collectList().block(Duration.ofSeconds(10));
        } finally {
            advisorLogger.setLevel(previousLevel);
        }

        assertThat(output.getAll())
                .contains("7 answer chars, stream ended by onComplete")
                .doesNotContain("answer text:");
    }

    @Test
    void promptSizeLoggingAdvisorSitsCloserToTheModelThanFinishReasonAdvisor() {
        // A higher order runs later on the request, so it sees the response first.
        assertThat(new PromptSizeLoggingAdvisor().getOrder()).isGreaterThan(new FinishReasonAdvisor().getOrder());
    }

    @Test
    void streamedAnswerCutByMaxTokensCapEndsWithError() {
        contentType.set("text/event-stream");
        responder.set(n -> STREAM_CHUNK.formatted("bon", "null") + STREAM_CHUNK.formatted("j", "\"length\"")
                + "data: [DONE]\n\n");
        ChatClient client = new AiClientConfiguration()
                .llmChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        StepVerifier.create(client.prompt().user("hello").stream().content())
                .expectNext("bon")
                .thenConsumeWhile(token -> true)
                .expectError(IncompleteGenerationException.class)
                .verify(Duration.ofSeconds(10));
    }

    @Test
    void completeStreamedAnswerSucceeds() {
        contentType.set("text/event-stream");
        responder.set(n -> STREAM_CHUNK.formatted("bon", "null") + STREAM_CHUNK.formatted("jour", "\"stop\"")
                + "data: [DONE]\n\n");
        ChatClient client = new AiClientConfiguration()
                .llmChatClient(baseUrl(), "test-model", "secret-key", 8192, 2, true, 8, ObservationRegistry.NOOP);

        String content = String.join("", client.prompt().user("hello").stream().content().collectList()
                .block(Duration.ofSeconds(10)));

        assertThat(content).isEqualTo("bonjour");
    }

    @Test
    void promptSizeLoggingAdvisorIsAddedOnlyWhenEnabled() {
        assertThat(AiClientConfiguration.advisors(false, new ConcurrencyLimitAdvisor("test", 8)))
                .noneMatch(PromptSizeLoggingAdvisor.class::isInstance)
                .anyMatch(ToolCallLimitAdvisor.class::isInstance)
                .anyMatch(FinishReasonAdvisor.class::isInstance);
        assertThat(AiClientConfiguration.advisors(true, new ConcurrencyLimitAdvisor("test", 8))).anyMatch(PromptSizeLoggingAdvisor.class::isInstance);
    }

    @Test
    void baseUrlIsNormalizedToIncludeApiVersion() {
        assertThat(AiClientConfiguration.toOpenAiSdkBaseUrl("http://host:8000")).isEqualTo("http://host:8000/v1");
        assertThat(AiClientConfiguration.toOpenAiSdkBaseUrl("http://host:8000/")).isEqualTo("http://host:8000/v1");
        assertThat(AiClientConfiguration.toOpenAiSdkBaseUrl("http://host:8000/v1")).isEqualTo("http://host:8000/v1");
        assertThat(AiClientConfiguration.toOpenAiSdkBaseUrl("http://host:8000/v1/")).isEqualTo("http://host:8000/v1");
    }

    private String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** Stands in for AcronymLookupTool: same name, counts how often Spring AI really runs it. */
    static class CountingLookupTool {
        final AtomicInteger executions = new AtomicInteger();

        @Tool(name = AcronymLookupTool.TOOL_NAME, description = "test lookup")
        public String lookupAcronyms(@ToolParam(description = "acronyms") List<String> acronyms,
                                     @ToolParam(description = "language") String sourceLanguage) {
            executions.incrementAndGet();
            return "found";
        }
    }
}
