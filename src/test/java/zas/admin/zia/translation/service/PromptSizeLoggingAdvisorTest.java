package zas.admin.zia.translation.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class PromptSizeLoggingAdvisorTest {

    @Test
    void firstCallOfARequestIsRoundOne() {
        PromptSizeLoggingAdvisor.PromptStats stats = PromptSizeLoggingAdvisor.PromptStats.of(List.of(
                new SystemMessage("sys"), new UserMessage("hello")));

        assertThat(stats.round()).isEqualTo(1);
        assertThat(stats.messageCount()).isEqualTo(2);
        assertThat(stats.systemChars()).isEqualTo(3);
        assertThat(stats.userChars()).isEqualTo(5);
        assertThat(stats.totalChars()).isEqualTo(8);
        assertThat(stats.toolCalls()).isZero();
    }

    @Test
    void eachToolRoundAddsAssistantAndToolMessages() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("c1", "function", "lookup_acronyms", "{\"a\":1}");
        AssistantMessage toolCallMessage = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        ToolResponseMessage found = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "lookup_acronyms", "[result]")))
                .build();
        ToolResponseMessage limit = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c2", "lookup_acronyms",
                        "Tool call limit (2) exceeded for tool 'lookup_acronyms'.")))
                .build();

        PromptSizeLoggingAdvisor.PromptStats stats = PromptSizeLoggingAdvisor.PromptStats.of(List.of(
                new UserMessage("hello"), toolCallMessage, found, toolCallMessage, limit));

        assertThat(stats.round()).isEqualTo(3);
        assertThat(stats.toolCalls()).isEqualTo(2);
        assertThat(stats.toolResults()).isEqualTo(2);
        assertThat(stats.limitErrors()).isEqualTo(1);
        assertThat(stats.assistantChars()).isEqualTo(2 * ("lookup_acronyms".length() + "{\"a\":1}".length()));
        assertThat(stats.toolChars()).isEqualTo("[result]".length()
                + "Tool call limit (2) exceeded for tool 'lookup_acronyms'.".length());
    }

    @Test
    void answerTextIsLoggedAtDebugUnlessContentLoggingIsDisabled(CapturedOutput output) {
        Logger logger = (Logger) LoggerFactory.getLogger(PromptSizeLoggingAdvisor.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        try {
            PromptSizeLoggingAdvisor advisor = new PromptSizeLoggingAdvisor();
            CallAdvisorChain chain = mock(CallAdvisorChain.class);
            when(chain.nextCall(any())).thenAnswer(invocation -> ChatClientResponse.builder()
                    .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage(
                            ((ChatClientRequest) invocation.getArgument(0)).prompt().getUserMessage().getText())))))
                    .build());

            advisor.adviseCall(ChatClientRequest.builder().prompt(new Prompt("public answer")).build(), chain);
            advisor.adviseCall(ChatClientRequest.builder().prompt(new Prompt("insured person text"))
                    .context(Map.of(ContentLogging.DISABLED, true)).build(), chain);
        } finally {
            logger.setLevel(previous);
        }

        assertThat(output.getAll())
                .contains("answer text: public answer")
                .contains("19 answer chars")
                .doesNotContain("answer text: insured person text");
    }
}