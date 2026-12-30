package zas.admin.zia.translation.service;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import zas.admin.zia.translation.service.dto.TranslationJobResponse;
import zas.admin.zia.translation.service.dto.TranslationStreamEvent;
import zas.admin.zia.translation.service.image.ImagePreprocessingException;
import zas.admin.zia.translation.service.image.VisionImagePreprocessor;
import zas.admin.zia.translation.service.job.DocumentMemoryBudget;
import zas.admin.zia.translation.service.job.JobOutputFormat;
import zas.admin.zia.translation.service.job.JobStatus;
import zas.admin.zia.translation.service.job.TranslationJob;
import zas.admin.zia.translation.service.job.TranslationJobStore;
import zas.admin.zia.translation.service.language.TargetLanguage;
import zas.admin.zia.translation.service.language.TargetLanguageResolver;
import zas.admin.zia.translation.service.llm.PageTranslation;
import zas.admin.zia.translation.service.llm.TextTranslationService;
import zas.admin.zia.translation.service.ocr.OcrExtractionService;
import zas.admin.zia.translation.service.parser.DocumentPages;
import zas.admin.zia.translation.service.parser.DocumentParser;
import zas.admin.zia.translation.service.parser.DocumentParserResolver;
import zas.admin.zia.translation.service.parser.PageLayout;
import zas.admin.zia.translation.service.pdf.PdfFooterTexts;
import zas.admin.zia.translation.service.pdf.PdfGenerationService;
import zas.admin.zia.translation.service.storage.MarkdownStorageService;
import zas.admin.zia.translation.service.storage.PdfStorageService;

@Service
public class TranslationService {

    private static final Logger log = LoggerFactory.getLogger(TranslationService.class);
    private static final String PDF_TRANSLATION_FAILED_MESSAGE = "PDF translation failed.";
    private static final String MARKDOWN_TRANSLATION_FAILED_MESSAGE = "Markdown translation failed.";
    private static final String MARKDOWN_PAGE_SEPARATOR = "\n\n<div style=\"page-break-after: always;\"></div>\n\n";
    private static final String MARKDOWN_FOOTER_TEMPLATE = "\n\n<div class=\"zia-translation-footer\">%s</div>\n";
    private static final MediaType MARKDOWN_MEDIA_TYPE = new MediaType("text", "markdown");

    private final DocumentParserResolver parserResolver;
    private final OcrExtractionService ocrService;
    private final TextTranslationService textTranslationService;
    private final PdfGenerationService pdfGenerationService;
    private final TranslationJobStore translationJobStore;
    private final PdfStorageService pdfStorageService;
    private final MarkdownStorageService markdownStorageService;
    private final TargetLanguageResolver targetLanguageResolver;
    private final Executor translationTaskExecutor;
    private final DocumentMemoryBudget memoryBudget;
    private final Scheduler translationScheduler;
    private final TranslationStrategy defaultStrategy;
    private final long maxFileSizeBytes;
    private final int maxTextLength;
    private final int pagesInFlight;
    private final VisionImagePreprocessor imagePreprocessor;
    private final PdfFooterTexts footerTexts;
    private final boolean sourceLanguageEnabled;

    /**
     * @param sourceLanguageEnabled {@code /pdf} and {@code /md} jobs ask the model for the source language and name it
     *                              in the PDF footer and in a footer {@code <div>} at the end of the Markdown; {@code false}:
     *                              prompts, PDF and Markdown as before
     */
    TranslationService(
            List<DocumentParser> parsers,
            OcrExtractionService ocrService,
            TextTranslationService textTranslationService,
            VisionImagePreprocessor imagePreprocessor,
            PdfGenerationService pdfGenerationService,
            TranslationJobStore translationJobStore,
            PdfStorageService pdfStorageService,
            MarkdownStorageService markdownStorageService,
            TargetLanguageResolver targetLanguageResolver,
            @Qualifier("translationTaskExecutor") Executor translationTaskExecutor,
            DocumentMemoryBudget memoryBudget,
            @Value("${zia.translation.strategy}") String strategy,
            @Value("${zia.translation.pdf.max-file-size}") String maxFileSize,
            @Value("${zia.translation.text.max-length}") int maxTextLength,
            @Value("${zia.translation.pages-in-flight:4}") int pagesInFlight,
            PdfFooterTexts footerTexts,
            @Value("${zia.translation.source-language.enabled:false}") boolean sourceLanguageEnabled) {
        if (pagesInFlight < 1) {
            throw new IllegalArgumentException("zia.translation.pages-in-flight must be >= 1");
        }

        this.parserResolver = new DocumentParserResolver(parsers);
        this.ocrService = ocrService;
        this.textTranslationService = textTranslationService;
        // pages are rendered at the budget of the preprocessor that sends them (OCR and single strategy)
        this.imagePreprocessor = imagePreprocessor;
        this.pdfGenerationService = pdfGenerationService;
        this.translationJobStore = translationJobStore;
        this.pdfStorageService = pdfStorageService;
        this.markdownStorageService = markdownStorageService;
        this.targetLanguageResolver = targetLanguageResolver;
        this.translationTaskExecutor = translationTaskExecutor;
        this.memoryBudget = memoryBudget;
        this.translationScheduler = Schedulers.fromExecutor(translationTaskExecutor);
        this.defaultStrategy = TranslationStrategy.fromString(strategy);
        this.maxFileSizeBytes = parseSize(maxFileSize);
        this.maxTextLength = maxTextLength;
        this.pagesInFlight = pagesInFlight;
        this.footerTexts = footerTexts;
        this.sourceLanguageEnabled = sourceLanguageEnabled;
    }

    public TranslationJobResponse submitPdfTranslation(MultipartFile file, String targetLanguage, TranslationStrategy strategy) throws IOException {
        TargetLanguage language = targetLanguageResolver.resolve(targetLanguage);
        byte[] bytes = validateAndRead(file);
        DocumentParser parser = parserResolver.resolve(bytes);

        TranslationStrategy resolvedStrategy = resolveStrategy(strategy);
        TranslationJob job = submitJob(JobOutputFormat.PDF, bytes.length,
                jobId -> processPdfJob(jobId, parser, bytes, language, resolvedStrategy));

        return toResponse(job);
    }

    public TranslationJobResponse submitMarkdownTranslation(MultipartFile file, String targetLanguage, TranslationStrategy strategy) throws IOException {
        TargetLanguage language = targetLanguageResolver.resolve(targetLanguage);
        byte[] bytes = validateAndRead(file);
        DocumentParser parser = parserResolver.resolve(bytes);

        TranslationStrategy resolvedStrategy = resolveStrategy(strategy);
        TranslationJob job = submitJob(JobOutputFormat.MARKDOWN, bytes.length,
                jobId -> processMarkdownJob(jobId, parser, bytes, language, resolvedStrategy));

        return toResponse(job);
    }

    /**
     * Creates the job and queues its processing as one step. The document's bytes are counted in the shared
     * {@link DocumentMemoryBudget} until the job ends. When the budget or the executor is full, no job is left behind
     * and the caller gets a {@link TranslationCapacityExceededException} (HTTP 429) instead of a job stuck in PENDING.
     */
    private TranslationJob submitJob(JobOutputFormat outputFormat, long documentBytes, Consumer<String> processing) {
        DocumentMemoryBudget.Reservation reservation = memoryBudget.tryReserve(documentBytes).orElseThrow(() -> {
            log.warn("Document memory budget full ({} of {} bytes reserved), rejected {} job of {} bytes",
                    memoryBudget.reservedBytes(), memoryBudget.maxBytes(), outputFormat, documentBytes);
            return new TranslationCapacityExceededException("Too many documents waiting, retry later.");
        });
        TranslationJob job;
        try {
            job = translationJobStore.createPendingJob(outputFormat);
        } catch (RuntimeException exception) {
            reservation.release();
            throw exception;
        }
        try {
            translationTaskExecutor.execute(() -> {
                try {
                    processing.accept(job.jobId());
                } finally {
                    reservation.release();
                }
            });
        } catch (RejectedExecutionException exception) {
            reservation.release();
            translationJobStore.delete(job.jobId());
            log.warn("Translation queue full, rejected {} job", outputFormat);
            throw new TranslationCapacityExceededException("Too many translations in progress, retry later.", exception);
        }
        return job;
    }

    public Optional<TranslationJobResponse> getJobStatusResponse(String jobId) {
        return translationJobStore.findById(jobId).map(this::toResponse);
    }

    public Optional<JobStatus> getJobStatus(String jobId) {
        return translationJobStore.findById(jobId).map(TranslationJob::status);
    }

    public Optional<TranslatedFile> getTranslatedFile(String jobId) {
        return translationJobStore.findById(jobId).flatMap(job -> {
            if (job.outputFormat() == JobOutputFormat.MARKDOWN) {
                return markdownStorageService.load(jobId)
                        .map(resource -> new TranslatedFile(resource, MARKDOWN_MEDIA_TYPE, jobId + ".md"));
            }
            return pdfStorageService.load(jobId)
                    .map(resource -> new TranslatedFile(resource, MediaType.APPLICATION_PDF, jobId + ".pdf"));
        });
    }

    public Flux<TranslationStreamEvent> translateToTextStream(MultipartFile file, String targetLanguage, TranslationStrategy strategy)
            throws IOException {
        TargetLanguage language = targetLanguageResolver.resolve(targetLanguage);
        TranslationStrategy resolvedStrategy = resolveStrategy(strategy);
        byte[] bytes = validateAndRead(file);
        DocumentParser parser = parserResolver.resolve(bytes);
        // the document is opened once and closed when the stream completes, fails or is cancelled
        return Flux.using(
                () -> openPages(parser, bytes),
                pages -> Flux.range(0, pages.pageCount())
                        .concatMap(index -> streamPageTranslation(pages, index, language, resolvedStrategy)),
                TranslationService::closeQuietly)
                .subscribeOn(translationScheduler);
    }

    private Flux<TranslationStreamEvent> streamPageTranslation(DocumentPages pages, int index, TargetLanguage targetLanguage, TranslationStrategy strategy) {
        int pageNumber = index + 1;
        return Flux.defer(() -> {
            Flux<String> tokenStream;
            if (strategy == TranslationStrategy.SINGLE) {
                tokenStream = Mono.fromCallable(() ->
                                textTranslationService.translatePageSingleStrategyStream(renderPage(pages, index), targetLanguage))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMapMany(stream -> stream);
            } else {
                tokenStream = Mono.fromCallable(() -> ocrService.extractText(renderPage(pages, index)))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMapMany(extractedText -> extractedText.isBlank()
                                ? Flux.empty()
                                : textTranslationService.translatePageStream(extractedText, targetLanguage));
            }

            StringBuilder accumulated = new StringBuilder();
            return tokenStream
                    .map(token -> {
                        accumulated.append(token);
                        return (TranslationStreamEvent) new TranslationStreamEvent.Token(pageNumber, token);
                    })
                    .concatWith(Mono.fromSupplier(() -> new TranslationStreamEvent.PageComplete(pageNumber, accumulated.toString())));
        }).onErrorMap(ImagePreprocessingException.class,
                ex -> new TranslationProcessingException("Failed to process document translation.", ex));
    }

    public List<String> translateToText(MultipartFile file, String targetLanguage) throws IOException {
        TargetLanguage language = targetLanguageResolver.resolve(targetLanguage);
        try (DocumentPages pages = openPages(file)) {
            return translatePages(pages, language, false, defaultStrategy);
        }
    }

    /** Translates a plain text; the result also says which prompt variant produced it. */
    public TextTranslationService.Translation translatePlainText(String text, String targetLanguage) {
        validateText(text);
        TargetLanguage language = targetLanguageResolver.resolve(targetLanguage);
        try {
            TextTranslationService.Translation translation = textTranslationService.translateText(text, language);
            return new TextTranslationService.Translation(translation.text().strip(), translation.withAcronymTool());
        } catch (RuntimeException ex) {
            throw new TranslationProcessingException("Failed to process text translation.", ex);
        }
    }

    public byte[] translateToPdf(MultipartFile file, String targetLanguage) throws IOException {
        TargetLanguage language = targetLanguageResolver.resolve(targetLanguage);
        try (DocumentPages pages = openPages(file)) {
            List<PageLayout> pageLayouts = layouts(pages);
            List<String> translatedPages = translatePages(pages, language, true, defaultStrategy);
            return pdfGenerationService.generatePdf(translatedPages, pageLayouts, language);
        }
    }

    private void processPdfJob(String jobId, DocumentParser parser, byte[] bytes, TargetLanguage targetLanguage, TranslationStrategy strategy) {
        translationJobStore.markProcessing(jobId);
        try (DocumentPages pages = parser.open(bytes)) {
            List<PageLayout> pageLayouts = layouts(pages);
            List<PageTranslation> translatedPages = translatePages(pages, targetLanguage, true, strategy, sourceLanguageEnabled);
            byte[] generatedPdf = sourceLanguageEnabled
                    ? pdfGenerationService.generatePdf(texts(translatedPages), pageLayouts, targetLanguage,
                    sourceLanguage(translatedPages))
                    : pdfGenerationService.generatePdf(texts(translatedPages), pageLayouts, targetLanguage);
            pdfStorageService.store(jobId, generatedPdf);
            translationJobStore.markCompleted(jobId);
        } catch (Exception exception) {
            log.error("PDF translation job failed for jobId={}", jobId, exception);
            translationJobStore.markFailed(jobId, PDF_TRANSLATION_FAILED_MESSAGE);
        } catch (Error error) {
            // e.g. OutOfMemoryError: the job must still end, otherwise it stays PROCESSING forever
            log.error("PDF translation job failed for jobId={}", jobId, error);
            translationJobStore.markFailed(jobId, PDF_TRANSLATION_FAILED_MESSAGE);
            throw error;
        }
    }

    private void processMarkdownJob(String jobId, DocumentParser parser, byte[] bytes, TargetLanguage targetLanguage, TranslationStrategy strategy) {
        translationJobStore.markProcessing(jobId);
        try (DocumentPages pages = parser.open(bytes)) {
            List<PageTranslation> translatedPages = translatePages(pages, targetLanguage, true, strategy, sourceLanguageEnabled);
            String mergedMarkdown = mergeMarkdownPages(texts(translatedPages));
            if (sourceLanguageEnabled) {
                mergedMarkdown += footerTexts.withSource(targetLanguage, sourceLanguage(translatedPages))
                        .map(MARKDOWN_FOOTER_TEMPLATE::formatted)
                        .orElse("");
            }
            markdownStorageService.store(jobId, mergedMarkdown.getBytes(StandardCharsets.UTF_8));
            translationJobStore.markCompleted(jobId);
        } catch (Exception exception) {
            log.error("Markdown translation job failed for jobId={}", jobId, exception);
            translationJobStore.markFailed(jobId, MARKDOWN_TRANSLATION_FAILED_MESSAGE);
        } catch (Error error) {
            // e.g. OutOfMemoryError: the job must still end, otherwise it stays PROCESSING forever
            log.error("Markdown translation job failed for jobId={}", jobId, error);
            translationJobStore.markFailed(jobId, MARKDOWN_TRANSLATION_FAILED_MESSAGE);
            throw error;
        }
    }

    static String mergeMarkdownPages(List<String> pages) {
        return String.join(MARKDOWN_PAGE_SEPARATOR, pages);
    }

    /** As in copilot-backend, the document's language is page 1's; the next pages count only if page 1 has none. */
    static String sourceLanguage(List<PageTranslation> pages) {
        return pages.stream()
                .map(PageTranslation::detectedLanguage)
                .filter(language -> language != null && !language.isBlank())
                .findFirst()
                .orElse(null);
    }

    private static List<String> texts(List<PageTranslation> pages) {
        return pages.stream().map(PageTranslation::translatedText).toList();
    }

    private List<String> translatePages(DocumentPages pages, TargetLanguage targetLanguage, boolean renderAsMarkdown, TranslationStrategy strategy) {
        return texts(translatePages(pages, targetLanguage, renderAsMarkdown, strategy, false));
    }

    /**
     * Translates up to {@code pagesInFlight} pages at the same time, on virtual threads (never on the job pool: a job
     * waiting for page tasks queued behind other jobs would deadlock). Each page is rendered just before its model
     * call, so at most {@code pagesInFlight} page images are in memory. The model server load is capped across all
     * jobs by the ConcurrencyLimitAdvisor of the chat clients.
     * <p>
     * The first failing page fails the whole document: no page is started after it, the running ones are
     * interrupted, and the method returns only once they have all stopped (no model call outlives the job).
     */
    private List<PageTranslation> translatePages(DocumentPages pages, TargetLanguage targetLanguage, boolean renderAsMarkdown,
                                                 TranslationStrategy strategy, boolean withLanguage) {
        int pageCount = pages.pageCount();
        PageTranslation[] translated = new PageTranslation[pageCount];
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Semaphore slots = new Semaphore(pagesInFlight);
        List<Future<?>> tasks = new CopyOnWriteArrayList<>();
        try (ExecutorService pageExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < pageCount && failure.get() == null; index++) {
                slots.acquireUninterruptibly();
                int page = index;
                tasks.add(pageExecutor.submit(() -> {
                    try {
                        if (failure.get() == null) {
                            translated[page] = translatePage(renderPage(pages, page), targetLanguage, renderAsMarkdown, strategy,
                                    withLanguage);
                        }
                    } catch (Throwable pageFailure) {
                        if (failure.compareAndSet(null, pageFailure)) {
                            tasks.forEach(task -> task.cancel(true));
                        }
                    } finally {
                        slots.release();
                    }
                }));
            }
        }   // close() waits for every page task to end
        Throwable firstFailure = failure.get();
        if (firstFailure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (firstFailure instanceof Error error) {
            throw error;
        }
        if (firstFailure != null) {
            throw new TranslationProcessingException("Failed to process document translation.", firstFailure);
        }
        return new ArrayList<>(Arrays.asList(translated));
    }

    /** @param withLanguage the model also gives the source language (Markdown pages only) */
    private PageTranslation translatePage(BufferedImage page, TargetLanguage targetLanguage, boolean renderAsMarkdown,
                                          TranslationStrategy strategy, boolean withLanguage) {
        try {
            if (strategy == TranslationStrategy.SINGLE) {
                return withLanguage
                        ? textTranslationService.translatePageSingleStrategyWithLanguage(page, targetLanguage)
                        : new PageTranslation(textTranslationService.translatePageSingleStrategy(page, targetLanguage, renderAsMarkdown), null);
            }
            String extracted = ocrService.extractText(page);
            if (extracted.isBlank()) {
                return new PageTranslation("", null);
            }
            return withLanguage
                    ? textTranslationService.translatePageWithLanguage(extracted, targetLanguage)
                    : new PageTranslation(textTranslationService.translatePage(extracted, targetLanguage, renderAsMarkdown), null);
        } catch (TranslationProcessingException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new TranslationProcessingException("Failed to process document translation.", ex);
        }
    }

    private static List<PageLayout> layouts(DocumentPages pages) {
        List<PageLayout> layouts = new ArrayList<>(pages.pageCount());
        for (int index = 0; index < pages.pageCount(); index++) {
            layouts.add(pages.layout(index));
        }
        return layouts;
    }

    private BufferedImage renderPage(DocumentPages pages, int index) {
        try {
            return pages.render(index, imagePreprocessor.budget());
        } catch (IOException exception) {
            throw new InvalidDocumentException("Document is invalid or cannot be parsed.", exception);
        }
    }

    private TranslationStrategy resolveStrategy(TranslationStrategy requestStrategy) {
        return requestStrategy != null ? requestStrategy : this.defaultStrategy;
    }

    private DocumentPages openPages(MultipartFile file) throws IOException {
        byte[] bytes = validateAndRead(file);
        DocumentParser parser = parserResolver.resolve(bytes);
        return openPages(parser, bytes);
    }

    private static DocumentPages openPages(DocumentParser parser, byte[] bytes) {
        try {
            return parser.open(bytes);
        } catch (IOException exception) {
            throw new InvalidDocumentException("Document is invalid or cannot be parsed.", exception);
        }
    }

    private static void closeQuietly(DocumentPages pages) {
        try {
            pages.close();
        } catch (IOException exception) {
            log.warn("Unable to close the document", exception);
        }
    }

    private byte[] validateAndRead(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new InvalidDocumentException("File is missing or empty.");
        }
        byte[] bytes = file.getBytes();
        if (bytes.length > maxFileSizeBytes) {
            throw new InvalidDocumentException(
                    "File size (%d bytes) exceeds maximum allowed (%d bytes).".formatted(bytes.length, maxFileSizeBytes));
        }
        return bytes;
    }

    private void validateText(String text) {
        if (text == null || text.isBlank()) {
            throw new InvalidDocumentException("Text is missing or empty.");
        }
        if (text.length() > maxTextLength) {
            throw new InvalidDocumentException(
                    "Text length (%d characters) exceeds maximum allowed (%d characters)."
                            .formatted(text.length(), maxTextLength));
        }
    }

    private TranslationJobResponse toResponse(TranslationJob job) {
        return new TranslationJobResponse(job.jobId(), job.status());
    }

    private static long parseSize(String sizeStr) {
        if (sizeStr == null || sizeStr.isBlank()) {
            return 10L * 1024 * 1024;
        }
        String trimmed = sizeStr.trim().toUpperCase();
        if (trimmed.endsWith("MB")) {
            return Long.parseLong(trimmed.replace("MB", "").trim()) * 1024L * 1024;
        }
        if (trimmed.endsWith("KB")) {
            return Long.parseLong(trimmed.replace("KB", "").trim()) * 1024L;
        }
        return Long.parseLong(trimmed);
    }

    /**
     * A translated file ready to be downloaded, along with the metadata needed
     * to build the HTTP response (Content-Type and file name).
     */
    public record TranslatedFile(Resource resource, MediaType mediaType, String filename) {}
}
