package zas.admin.zia.translation.service.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import zas.admin.zia.translation.service.IncompleteGenerationException;
import zas.admin.zia.translation.service.TranslationProcessingException;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void maxUploadSize_onTranslation_returns400() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/zia-trad/api/translation/pdf");

        var response = handler.handleMaxUploadSize(new MaxUploadSizeExceededException(1), request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void maxUploadSize_onExtraction_returns413() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/zia-trad/api/v1/extractions");

        var response = handler.handleMaxUploadSize(new MaxUploadSizeExceededException(1), request);

        assertThat(response.getStatusCode().value()).isEqualTo(413);
    }

    @Test
    void maxUploadSize_onOcr_returns413() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/zia-trad/api/v1/ocr-jobs");

        var response = handler.handleMaxUploadSize(new MaxUploadSizeExceededException(1), request);

        assertThat(response.getStatusCode().value()).isEqualTo(413);
    }

    @Test
    void translationProcessing_returns422AndLogsTheCause(CapturedOutput output) {
        var cause = new IncompleteGenerationException("The model reached the max-tokens cap");

        var response = handler.handleTranslationProcessing(
                new TranslationProcessingException("Failed to process text translation.", cause));

        assertThat(response.getStatusCode().value()).isEqualTo(422);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().message()).isEqualTo("Failed to process text translation.");
        assertThat(output.getAll())
                .contains("WARN")
                .contains("Translation processing failed: Failed to process text translation.")
                .contains("IncompleteGenerationException: The model reached the max-tokens cap");
    }
}
