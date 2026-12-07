package zas.admin.zia.translation.service.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.UriUtils;
import zas.admin.zia.translation.service.config.TranslatorAccess;
import zas.admin.zia.translation.service.ocr.OcrJobResponse;
import zas.admin.zia.translation.service.ocr.OcrJobService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Asynchronous full-text OCR of the pages of a document (PDF or image) with the vision model, page by page.
 */
@RestController
@RequestMapping(OcrController.BASE_PATH)
@PreAuthorize(TranslatorAccess.PRE_AUTHORIZE_EXPRESSION)
class OcrController {

    static final String BASE_PATH = "/api/v1/ocr-jobs";

    private static final Logger log = LoggerFactory.getLogger(OcrController.class);

    private final OcrJobService ocrJobService;
    private final String retryAfterSeconds;

    OcrController(OcrJobService ocrJobService, @Value("${zia.ocr.retry-after:2}") int retryAfterSeconds) {
        this.ocrJobService = ocrJobService;
        this.retryAfterSeconds = String.valueOf(Math.max(0, retryAfterSeconds));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<OcrJobResponse> submit(
            @RequestPart("file") MultipartFile file,
            @RequestParam(name = "pages", required = false) List<Integer> pages) throws IOException {

        log.info("Received OCR request ({} bytes)", file.getSize());

        OcrJobResponse job = ocrJobService.submit(file, pages);

        // relative to the submission URL, so that it stays valid behind a gateway rewriting the path prefix
        String location = "ocr-jobs/" + UriUtils.encodePathSegment(job.jobId(), StandardCharsets.UTF_8);
        return ResponseEntity.accepted()
                .header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.RETRY_AFTER, retryAfterSeconds)
                .body(job);
    }

    @GetMapping(path = "/{jobId}", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<OcrJobResponse> get(@PathVariable String jobId) {
        return ocrJobService.find(jobId)
                .map(job -> {
                    ResponseEntity.BodyBuilder response = ResponseEntity.ok();
                    if (!job.status().isFinished()) {
                        response.header(HttpHeaders.RETRY_AFTER, retryAfterSeconds);
                    }
                    return response.body(job);
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
