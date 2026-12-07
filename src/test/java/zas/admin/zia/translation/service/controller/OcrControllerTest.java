package zas.admin.zia.translation.service.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import zas.admin.zia.translation.service.InvalidDocumentException;
import zas.admin.zia.translation.service.ocr.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {OcrController.class, OcrExceptionHandler.class})
@AutoConfigureMockMvc(addFilters = false)
class OcrControllerTest {

    private static final String JOB_ID = "1b7e3c52-0f0e-4d55-9a0e-6c8f0a4b2d11";
    private static final Instant SUBMITTED_AT = Instant.parse("2026-12-07T09:15:00Z");
    private static final MockMultipartFile FILE =
            new MockMultipartFile("file", "scan.pdf", "application/pdf", "%PDF-1.7".getBytes());

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OcrJobService ocrJobService;

    private static OcrJobResponse job(OcrStatus status, List<OcrPage> pages, OcrError error) {
        return new OcrJobResponse(JOB_ID, status, SUBMITTED_AT, 3, List.of(1, 3), pages, List.of(),
                List.of("Page 7 ignored: the document has 3 pages"), error);
    }

    @Test
    void submit_returns202WithLocationAndRetryAfter() throws Exception {
        when(ocrJobService.submit(any(), eq(List.of(3, 1, 7))))
                .thenReturn(job(OcrStatus.PENDING, List.of(), null));

        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE).param("pages", "3", "1", "7"))
                .andExpect(status().isAccepted())
                .andExpect(header().string(HttpHeaders.LOCATION, "ocr-jobs/" + JOB_ID))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"))
                .andExpect(jsonPath("$.jobId").value(JOB_ID))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.submittedAt").value("2026-12-07T09:15:00Z"))
                .andExpect(jsonPath("$.pageCount").value(3))
                .andExpect(jsonPath("$.requestedPages[1]").value(3))
                .andExpect(jsonPath("$.warnings[0]").value("Page 7 ignored: the document has 3 pages"))
                .andExpect(jsonPath("$.error").doesNotExist());
    }

    @Test
    void submit_withoutPages_passesNull() throws Exception {
        when(ocrJobService.submit(any(), isNull())).thenReturn(job(OcrStatus.PENDING, List.of(), null));

        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE))
                .andExpect(status().isAccepted());
    }

    @Test
    void submit_missingFile_returns400() throws Exception {
        mockMvc.perform(multipart(OcrController.BASE_PATH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Missing required part: file"));

        verifyNoInteractions(ocrJobService);
    }

    @Test
    void submit_invalidDocument_returns400() throws Exception {
        when(ocrJobService.submit(any(), any())).thenThrow(new InvalidDocumentException("The document has no page."));

        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("The document has no page."));
    }

    @Test
    void submit_documentTooLarge_returns413() throws Exception {
        when(ocrJobService.submit(any(), any())).thenThrow(new OcrJobService.DocumentTooLargeException("too large"));

        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.message").value("too large"));
    }

    @Test
    void submit_noCapacity_returns429WithRetryAfter() throws Exception {
        when(ocrJobService.submit(any(), any())).thenThrow(
                new OcrJobService.OcrCapacityExceededException("busy", new RuntimeException()));

        mockMvc.perform(multipart(OcrController.BASE_PATH).file(FILE))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "30"))
                .andExpect(jsonPath("$.message").value("busy"));
    }

    @Test
    void get_runningJob_returnsPagesReadWithRetryAfter() throws Exception {
        when(ocrJobService.find(JOB_ID)).thenReturn(Optional.of(
                job(OcrStatus.RUNNING, List.of(new OcrPage(1, "# Décision")), null)));

        mockMvc.perform(get(OcrController.BASE_PATH + "/" + JOB_ID))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.pages[0].page").value(1))
                .andExpect(jsonPath("$.pages[0].markdown").value("# Décision"));
    }

    @Test
    void get_finishedJob_returnsWithoutRetryAfter() throws Exception {
        when(ocrJobService.find(JOB_ID)).thenReturn(Optional.of(job(OcrStatus.FAILED, List.of(),
                new OcrError(OcrError.OCR_FAILED, "No page of the document could be read."))));

        mockMvc.perform(get(OcrController.BASE_PATH + "/" + JOB_ID))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.error.code").value(OcrError.OCR_FAILED));
    }

    @Test
    void get_unknownJob_returns404() throws Exception {
        when(ocrJobService.find("unknown")).thenReturn(Optional.empty());

        mockMvc.perform(get(OcrController.BASE_PATH + "/unknown"))
                .andExpect(status().isNotFound());
    }
}
