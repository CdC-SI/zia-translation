package zas.admin.zia.translation.service.ocr;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * OCR job of the contract: {@code pages} grows while the job is {@code RUNNING}; {@code error} is set when
 * {@code FAILED}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OcrJobResponse(
        String jobId,
        OcrStatus status,
        Instant submittedAt,
        int pageCount,
        List<Integer> requestedPages,
        List<OcrPage> pages,
        List<Integer> failedPages,
        List<String> warnings,
        OcrError error) {

    static OcrJobResponse of(OcrJob job) {
        return new OcrJobResponse(job.jobId(), job.status(), job.submittedAt(), job.pageCount(), job.requestedPages(),
                job.pages(), job.failedPages(), job.warnings(), job.error());
    }
}
