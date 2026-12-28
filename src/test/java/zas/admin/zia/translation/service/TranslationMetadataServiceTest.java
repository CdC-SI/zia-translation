package zas.admin.zia.translation.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import zas.admin.zia.translation.service.dto.TranslationMetadata;
import zas.admin.zia.translation.service.language.TargetLanguageResolver;
import zas.admin.zia.translation.service.llm.TextTranslationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TranslationMetadataServiceTest {

    // What the OpenShift AI deployment answers: the alias and the real name, both on the mounted folder.
    private static final String MODELS = """
            {"object": "list", "data": [
              {"id": "llm-inference", "root": "/mnt/models", "owned_by": "vllm"},
              {"id": "Qwen3.8-Flash-Next-NVFP4", "root": "/mnt/models", "owned_by": "vllm"}
            ]}""";

    private final TextTranslationService textTranslationService = mock(TextTranslationService.class);
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    private TranslationMetadataService service(String apiKey) {
        return new TranslationMetadataService(builder, "http://vllm:8000", "llm-inference", apiKey,
                textTranslationService, new TargetLanguageResolver("fr"));
    }

    @Test
    void plainTextReportsTheRealModelNameThePromptAndTheTargetLanguage() {
        when(textTranslationService.plainTextPromptVersion(true)).thenReturn("a1b2c3d4");
        when(textTranslationService.plainTextPromptVersion(false)).thenReturn("e5f6a7b8");
        server.expect(requestTo("http://vllm:8000/v1/models")).andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer key"))
                .andRespond(withSuccess(MODELS, MediaType.APPLICATION_JSON));
        var service = service("key");

        assertThat(service.plainText("Deutsch", true))
                .isEqualTo(new TranslationMetadata("Qwen3.8-Flash-Next-NVFP4", "TRANSLATE_PLAIN", "a1b2c3d4", "de"));
        assertThat(service.plainText("Deutsch", false).promptVersion()).isEqualTo("e5f6a7b8");
        assertThat(service.modelName()).as("cached: a single call to /v1/models").isEqualTo("Qwen3.8-Flash-Next-NVFP4");
        server.verify();
    }

    @Test
    void theConfiguredNameIsReportedWithoutARealNameOrWhenTheCallFails() {
        server.expect(requestTo("http://vllm:8000/v1/models"))
                .andExpect(request -> assertThat(request.getHeaders().containsHeader("Authorization")).isFalse())
                .andRespond(withSuccess("""
                        {"data": [{"id": "llm-inference", "root": "/mnt/models"}]}""", MediaType.APPLICATION_JSON));
        assertThat(service("none").modelName()).isEqualTo("llm-inference");

        server.reset();
        server.expect(requestTo("http://vllm:8000/v1/models")).andRespond(withServerError());
        assertThat(service("none").modelName()).isEqualTo("llm-inference");
        server.verify();
    }
}
