package zas.admin.zia.translation.service.ocr;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * OCR job of some pages of a document. The pages read so far are available while the job is {@code RUNNING}.
 *
 * @param requestedPages pages to read (1-based), in reading order
 * @param pages          pages read so far, in reading order
 * @param failedPages    pages the vision model could not read
 */
record OcrJob(
        String jobId,
        OcrStatus status,
        Instant submittedAt,
        int pageCount,
        List<Integer> requestedPages,
        List<OcrPage> pages,
        List<Integer> failedPages,
        List<String> warnings,
        OcrError error,
        Instant completedAt) {

    OcrJob {
        requestedPages = List.copyOf(requestedPages);
        pages = List.copyOf(pages);
        failedPages = List.copyOf(failedPages);
        warnings = List.copyOf(warnings);
    }

    static OcrJob pending(String jobId, Instant submittedAt, int pageCount, List<Integer> requestedPages,
                          List<String> warnings) {
        return new OcrJob(jobId, OcrStatus.PENDING, submittedAt, pageCount, requestedPages, List.of(), List.of(),
                warnings, null, null);
    }

    OcrJob running() {
        return new OcrJob(jobId, OcrStatus.RUNNING, submittedAt, pageCount, requestedPages, pages, failedPages,
                warnings, null, null);
    }

    OcrJob pageRead(OcrPage page) {
        List<OcrPage> read = new ArrayList<>(pages);
        read.add(page);
        return new OcrJob(jobId, status, submittedAt, pageCount, requestedPages, read, failedPages, warnings, null,
                null);
    }

    OcrJob pageFailed(int page) {
        List<Integer> failed = new ArrayList<>(failedPages);
        failed.add(page);
        return new OcrJob(jobId, status, submittedAt, pageCount, requestedPages, pages, failed, warnings, null, null);
    }

    OcrJob succeeded(Instant now) {
        return new OcrJob(jobId, OcrStatus.SUCCEEDED, submittedAt, pageCount, requestedPages, pages, failedPages,
                warnings, null, now);
    }

    OcrJob failed(OcrError failure, Instant now) {
        return new OcrJob(jobId, OcrStatus.FAILED, submittedAt, pageCount, requestedPages, pages, failedPages,
                warnings, failure, now);
    }
}
