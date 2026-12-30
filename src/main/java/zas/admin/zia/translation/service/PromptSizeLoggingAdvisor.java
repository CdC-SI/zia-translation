package zas.admin.zia.translation.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.ArrayList;
import java.util.List;

/**
 * Diagnostic: logs the size of every prompt sent to the model and the usage it reports. Added to the chat clients
 * only when {@code zia.internal.prompt-size-logging.enabled=true}. Ordered inside the tool-calling loop, just
 * inside (closer to the model than) {@link FinishReasonAdvisor}: each round of the loop is logged, so a prompt
 * that grows with tool calls shows up round after round, and an answer cut off by the max-tokens cap is logged
 * here before {@link FinishReasonAdvisor} fails the call on it. A streamed answer is accumulated and logged once,
 * when the stream ends, including when it is cut off by that failure. Sizes and counts go to INFO; the tool-call
 * arguments and the full answer text (fragments of the submitted text, or of a capped/looping answer) go to
 * DEBUG only.
 */
class PromptSizeLoggingAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(PromptSizeLoggingAdvisor.class);

    /** Start of the message DefaultToolCallingManager returns as tool result once a limit is reached. */
    private static final String LIMIT_EXCEEDED_MARKER = "limit (";

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        PromptStats stats = PromptStats.of(request.prompt().getInstructions());
        logRequest(stats);
        ChatClientResponse response = chain.nextCall(request);
        boolean contentLogged = !ContentLogging.isDisabled(request.context());
        List<String> texts = answerTexts(response);
        List<AssistantMessage.ToolCall> calls = toolCalls(response);
        logAnswer(stats.round(), usage(response), finishReason(response), calls.size(), contentLogged ? calls : List.of(),
                texts.stream().mapToInt(String::length).sum(), contentLogged ? texts : List.of(), "");
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        PromptStats stats = PromptStats.of(request.prompt().getInstructions());
        logRequest(stats);
        // Text, finish reason and usage come in separate chunks, and a stream cut by the max-tokens cap is cancelled
        // by FinishReasonAdvisor before its usage chunk arrives: accumulate the chunks and log the answer once, when
        // the stream ends, however it ends (complete, error or cancel). Logged before the end signal goes downstream
        // (not in doFinally, which runs after it): the caller never sees the end of the stream before this log.
        return Flux.defer(() -> {
            StreamedAnswer answer = new StreamedAnswer(!ContentLogging.isDisabled(request.context()));
            return chain.nextStream(request)
                    .doOnNext(answer::add)
                    .doOnComplete(() -> answer.logEnd(stats.round(), SignalType.ON_COMPLETE))
                    .doOnError(error -> answer.logEnd(stats.round(), SignalType.ON_ERROR))
                    .doOnCancel(() -> answer.logEnd(stats.round(), SignalType.CANCEL));
        });
    }

    private static void logRequest(PromptStats stats) {
        log.info("LLM call round {}: {} messages, {} chars (~{} tokens) [system={}, user={}, assistant={}, tool={}], "
                        + "{} tool calls so far, {} tool results, {} limit errors",
                stats.round(), stats.messageCount(), stats.totalChars(), stats.totalChars() / 4,
                stats.systemChars(), stats.userChars(), stats.assistantChars(), stats.toolChars(),
                stats.toolCalls(), stats.toolResults(), stats.limitErrors());
    }

    /**
     * {@code texts} and {@code loggedToolCalls} are logged at DEBUG only (empty when not kept or when content logging
     * is disabled for the call); {@code ending} is empty for a call, {@code ", stream ended by <signal>"} for a stream.
     */
    private static void logAnswer(int round, Usage usage, String finishReason, int toolCallCount,
                                  List<AssistantMessage.ToolCall> loggedToolCalls, int answerChars, List<String> texts,
                                  String ending) {
        log.info("LLM answer round {}: promptTokens={}, completionTokens={}, finishReason={}, {} tool calls requested, "
                        + "{} answer chars{}",
                round,
                usage != null ? usage.getPromptTokens() : null,
                usage != null ? usage.getCompletionTokens() : null,
                finishReason, toolCallCount, answerChars, ending);
        if (log.isDebugEnabled()) {
            loggedToolCalls.forEach(call -> log.debug("LLM answer round {}: tool call {} {}", round, call.name(), call.arguments()));
            texts.stream()
                    .filter(text -> !text.isEmpty())
                    .forEach(text -> log.debug("LLM answer round {}: answer text: {}", round, text));
        }
    }

    private static Usage usage(ChatClientResponse response) {
        ChatResponse chatResponse = response.chatResponse();
        if (chatResponse == null || chatResponse.getMetadata() == null) {
            return null;
        }
        Usage usage = chatResponse.getMetadata().getUsage();
        return usage == null || usage.getPromptTokens() == null || usage.getPromptTokens() == 0 ? null : usage;
    }

    private static List<AssistantMessage.ToolCall> toolCalls(ChatClientResponse response) {
        return generations(response).stream()
                .map(Generation::getOutput)
                .filter(output -> output != null && output.getToolCalls() != null)
                .flatMap(output -> output.getToolCalls().stream())
                .toList();
    }

    private static String finishReason(ChatClientResponse response) {
        return generations(response).stream()
                .map(Generation::getMetadata)
                .filter(metadata -> metadata != null && metadata.getFinishReason() != null)
                .map(metadata -> metadata.getFinishReason())
                .filter(reason -> !reason.isBlank())
                .findFirst()
                .orElse(null);
    }

    private static List<String> answerTexts(ChatClientResponse response) {
        return generations(response).stream()
                .map(Generation::getOutput)
                .filter(output -> output != null && output.getText() != null)
                .map(AssistantMessage::getText)
                .toList();
    }

    private static List<Generation> generations(ChatClientResponse response) {
        ChatResponse chatResponse = response.chatResponse();
        return chatResponse == null ? List.of() : chatResponse.getResults();
    }

    /**
     * The chunks of one streamed answer, merged; one instance per subscription, fed in order by the stream. The text
     * is kept only when DEBUG is enabled (the only level that logs it): at INFO, only its length is counted, so a
     * stream does not hold a copy of the whole answer.
     */
    private static final class StreamedAnswer {
        private final boolean contentLogged;
        private final StringBuilder text;
        private final List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        private int answerChars;
        private Usage usage;
        private String finishReason;

        StreamedAnswer(boolean contentLogged) {
            this.contentLogged = contentLogged;
            this.text = contentLogged && log.isDebugEnabled() ? new StringBuilder() : null;
        }

        void add(ChatClientResponse chunk) {
            for (String chunkText : answerTexts(chunk)) {
                answerChars += chunkText.length();
                if (text != null) {
                    text.append(chunkText);
                }
            }
            toolCalls.addAll(toolCalls(chunk));
            Usage chunkUsage = usage(chunk);
            if (chunkUsage != null) {
                usage = chunkUsage;
            }
            String chunkFinishReason = finishReason(chunk);
            if (chunkFinishReason != null) {
                finishReason = chunkFinishReason;
            }
        }

        void logEnd(int round, SignalType signal) {
            List<String> texts = text != null ? List.of(text.toString()) : List.of();
            logAnswer(round, usage, finishReason, toolCalls.size(), contentLogged ? toolCalls : List.of(), answerChars,
                    texts, ", stream ended by " + signal);
        }
    }

    @Override
    public String getName() {
        return "PromptSizeLoggingAdvisor";
    }

    @Override
    public int getOrder() {
        // Innermost of the diagnostic advisors, just before the model call: logs every response, including
        // one with finishReason=length, before FinishReasonAdvisor (LOWEST_PRECEDENCE - 2) can throw on it.
        return Ordered.LOWEST_PRECEDENCE - 1;
    }

    /**
     * Size of a prompt. {@code round} is 1 for the first call of a request, then +1 per tool-calling round
     * (each round adds one assistant message with the tool calls and one tool message with their results).
     * Characters / 4 is only a rough token estimate; the exact count is the promptTokens of the answer.
     */
    record PromptStats(int round, int messageCount, int systemChars, int userChars, int assistantChars, int toolChars,
                       int toolCalls, int toolResults, int limitErrors) {

        static PromptStats of(List<Message> messages) {
            int assistantMessages = 0;
            int system = 0;
            int user = 0;
            int assistant = 0;
            int tool = 0;
            int toolCalls = 0;
            int toolResults = 0;
            int limitErrors = 0;
            for (Message message : messages) {
                switch (message) {
                    case AssistantMessage assistantMessage -> {
                        assistantMessages++;
                        assistant +=  length(assistantMessage.getText());
                        for (AssistantMessage.ToolCall call : assistantMessage.getToolCalls()) {
                            toolCalls++;
                            assistant += length(call.name()) + length(call.arguments());
                        }
                    }
                    case ToolResponseMessage toolMessage -> {
                        for (ToolResponseMessage.ToolResponse toolResponse : toolMessage.getResponses()) {
                            toolResults++;
                            tool += length(toolResponse.responseData());
                            if (toolResponse.responseData() != null
                                    && toolResponse.responseData().contains(LIMIT_EXCEEDED_MARKER)) {
                                limitErrors++;
                            }
                        }
                    }
                    default -> {
                        if (message.getMessageType() == MessageType.SYSTEM) {
                            system += length(message.getText());
                        } else {
                            user += length(message.getText());
                        }
                    }
                }
            }
            return new PromptStats(assistantMessages + 1, messages.size(), system, user, assistant, tool, toolCalls, toolResults, limitErrors);
        }

        int totalChars() {
            return systemChars + userChars + assistantChars + toolChars;
        }

        private static int length(String text) {
            return text == null ? 0 : text.length();
        }
    }
}
