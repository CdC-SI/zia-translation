package zas.admin.zia.translation.service.ocr;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;
import zas.admin.zia.translation.service.InvalidDocumentException;
import zas.admin.zia.translation.service.parser.DocumentParser;
import zas.admin.zia.translation.service.parser.DocumentParsers;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Asynchronous full-text OCR of some pages of a document (PDF or image) with the vision model, page by page: the
 * pages read so far can be fetched before the end of the job. The content of the document is never logged.
 */
@Service
public class OcrJobService {

    private static final Logger log = LoggerFactory.getLogger(OcrJobService.class);

    private final OcrJobStore jobStore;
    private final OcrExtractionService ocr;
    private final List<DocumentParser> parsers;
    private final Executor executor;
    private final long maxFileSizeBytes;
    private final int maxPages;

    OcrJobService(
            OcrJobStore jobStore,
            OcrExtractionService ocr,
            List<DocumentParser> parsers,
            @Qualifier("translationTaskExecutor") Executor executor,
            @Value("${zia.translation.pdf.max-file-size}") DataSize maxFileSize,
            @Value("${zia.ocr.max-pages:20}") int maxPages) {
        if (maxPages < 1) {
            throw new IllegalArgumentException("zia.ocr.max-pages must be >= 1");
        }
        this.jobStore = jobStore;
        this.ocr = ocr;
        this.parsers = List.copyOf(parsers);
        this.executor = executor;
        this.maxFileSizeBytes = maxFileSize.toBytes();
        this.maxPages = maxPages;
    }

    /**
     * Creates the OCR job of the given pages (1-based) of the document; without pages, the first pages are read.
     * Pages outside the document are ignored with a warning, and at most {@code zia.ocr.max-pages} pages are read.
     *
     * @throws InvalidDocumentException     unreadable or unsupported document, or no page of the document requested
     * @throws DocumentTooLargeException    document larger than the configured maximum
     * @throws OcrCapacityExceededException no capacity left to process the job
     */
    public OcrJobResponse submit(MultipartFile file, List<Integer> pages) throws IOException {
        byte[] document = readDocument(file);
        DocumentParser parser = DocumentParsers.select(parsers, document, file.getContentType())
                .orElseThrow(() -> new InvalidDocumentException(
                        "Unsupported document type: only PDF and images (PNG, JPEG, GIF, BMP) are accepted."));
        int pageCount = pageCount(parser, document);
        List<String> warnings = new ArrayList<>();
        List<Integer> selected = selectPages(pages, pageCount, warnings);

        OcrJob job = OcrJob.pending(UUID.randomUUID().toString(), Instant.now(), pageCount, selected, warnings);
        jobStore.add(job);
        try {
            executor.execute(() -> process(job.jobId(), document, parser, selected));
        } catch (RejectedExecutionException ex) {
            jobStore.delete(job.jobId());
            throw new OcrCapacityExceededException("Too many OCR jobs in progress, retry later.", ex);
        }
        log.info("OCR job {} submitted: {} of {} pages", job.jobId(), selected.size(), pageCount);
        return OcrJobResponse.of(job);
    }

    public Optional<OcrJobResponse> find(String jobId) {
        return jobStore.findById(jobId).map(OcrJobResponse::of);
    }

    void process(String jobId, byte[] document, DocumentParser parser, List<Integer> selected) {
        jobStore.update(jobId, OcrJob::running);
        try {
            List<byte[]> images = render(jobId, document, parser, selected);
            if (images.stream().allMatch(Objects::isNull)) {
                log.warn("OCR job {} failed: unreadable document", jobId);
                selected.forEach(page -> jobStore.update(jobId, job -> job.pageFailed(page)));
                jobStore.update(jobId, job -> job.failed(
                        new OcrError(OcrError.UNREADABLE_DOCUMENT, "The document cannot be read."), Instant.now()));
                return;
            }
            int read = 0;
            for (int index = 0; index < selected.size(); index++) {
                int page = selected.get(index);
                byte[] image = images.get(index);
                if (image == null) {
                    jobStore.update(jobId, job -> job.pageFailed(page));
                    continue;
                }
                try {
                    String markdown = ocr.extractPageText(image);
                    jobStore.update(jobId, job -> job.pageRead(new OcrPage(page, markdown)));
                    read++;
                } catch (RuntimeException ex) {
                    log.warn("OCR job {}: page {} could not be read ({})", jobId, page, ex.getClass().getSimpleName());
                    jobStore.update(jobId, job -> job.pageFailed(page));
                }
            }
            if (read == 0) {
                jobStore.update(jobId, job -> job.failed(
                        new OcrError(OcrError.OCR_FAILED, "No page of the document could be read."), Instant.now()));
                log.warn("OCR job {} failed: no page read", jobId);
                return;
            }
            jobStore.update(jobId, job -> job.succeeded(Instant.now()));
            log.info("OCR job {} succeeded: {} of {} pages read", jobId, read, selected.size());
        } catch (RuntimeException ex) {
            log.error("OCR job {} failed", jobId, ex);
            jobStore.update(jobId, job -> job.failed(
                    new OcrError(OcrError.INTERNAL_ERROR, "Unexpected OCR error."), Instant.now()));
        }
    }

    /**
     * Renders the selected pages at once or, when that fails, page by page so that one broken page does not lose the
     * others.
     *
     * @return one image per selected page, {@code null} for a page that cannot be rendered
     */
    private static List<byte[]> render(String jobId, byte[] document, DocumentParser parser, List<Integer> selected) {
        List<byte[]> images;
        try {
            images = parser.renderSelectedPages(document, selected);
        } catch (IOException | RuntimeException ex) {
            log.warn("OCR job {}: rendering failed ({}), rendering the pages one by one", jobId,
                    ex.getClass().getSimpleName());
            List<byte[]> pageImages = new ArrayList<>(selected.size());
            for (int page : selected) {
                pageImages.add(renderPage(jobId, document, parser, page));
            }
            return pageImages;
        }
        if (images.size() != selected.size()) {
            throw new IllegalStateException("%d pages rendered instead of %d".formatted(images.size(), selected.size()));
        }
        return images;
    }

    private static byte[] renderPage(String jobId, byte[] document, DocumentParser parser, int page) {
        try {
            return parser.renderSelectedPages(document, List.of(page)).getFirst();
        } catch (IOException | RuntimeException ex) {
            log.warn("OCR job {}: page {} cannot be rendered ({})", jobId, page, ex.getClass().getSimpleName());
            return null;
        }
    }

    private List<Integer> selectPages(List<Integer> requested, int pageCount, List<String> warnings) {
        List<Integer> selected = new ArrayList<>();
        if (requested == null || requested.isEmpty()) {
            int read = Math.min(pageCount, maxPages);
            for (int page = 1; page <= read; page++) {
                selected.add(page);
            }
            if (read < pageCount) {
                warnings.add("Only %d of the %d requested pages are read".formatted(read, pageCount));
            }
            return List.copyOf(selected);
        }
        requested.stream().distinct().sorted(Comparator.nullsFirst(Comparator.naturalOrder())).forEach(page -> {
            if (page == null || page < 1 || page > pageCount) {
                warnings.add("Page %s ignored: the document has %d pages".formatted(page, pageCount));
            } else {
                selected.add(page);
            }
        });
        if (selected.isEmpty()) {
            throw new InvalidDocumentException("No requested page exists in the document (%d pages)."
                    .formatted(pageCount));
        }
        if (selected.size() > maxPages) {
            warnings.add("Only %d of the %d requested pages are read".formatted(maxPages, selected.size()));
            return List.copyOf(selected.subList(0, maxPages));
        }
        return List.copyOf(selected);
    }

    private static int pageCount(DocumentParser parser, byte[] document) {
        int pageCount;
        try {
            pageCount = parser.pageCount(document);
        } catch (IOException | RuntimeException ex) {
            throw new InvalidDocumentException("The document cannot be read.");
        }
        if (pageCount < 1) {
            throw new InvalidDocumentException("The document has no page.");
        }
        return pageCount;
    }

    private byte[] readDocument(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new InvalidDocumentException("Part 'file' is missing or empty.");
        }
        if (file.getSize() > maxFileSizeBytes) {
            throw new DocumentTooLargeException("File size (%d bytes) exceeds maximum allowed (%d bytes)."
                    .formatted(file.getSize(), maxFileSizeBytes));
        }
        return file.getBytes();
    }

    public static final class DocumentTooLargeException extends RuntimeException {
        public DocumentTooLargeException(String message) {
            super(message);
        }
    }

    public static final class OcrCapacityExceededException extends RuntimeException {
        public OcrCapacityExceededException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
