package zas.admin.zia.translation.service.ocr;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;
import zas.admin.zia.translation.service.InvalidDocumentException;
import zas.admin.zia.translation.service.image.PixelBudget;
import zas.admin.zia.translation.service.job.DocumentMemoryBudget;
import zas.admin.zia.translation.service.parser.DocumentPages;
import zas.admin.zia.translation.service.parser.DocumentParser;
import zas.admin.zia.translation.service.parser.PageLayout;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OcrJobServiceTest {

    private static final byte[] PDF = "%PDF-1.7 content".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};

    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<FakePages> opened = new ArrayList<>();
    private Executor executor = scheduled::add;
    private DocumentMemoryBudget memoryBudget = new DocumentMemoryBudget(DataSize.ofKilobytes(1), DataSize.ofKilobytes(1));
    private OcrJobStore jobStore;
    private OcrExtractionService ocr;
    private DocumentParser pdfParser;
    private DocumentParser imageParser;

    @BeforeEach
    void setUp() throws IOException {
        jobStore = new OcrJobStore();
        ocr = mock(OcrExtractionService.class);
        pdfParser = mock(DocumentParser.class);
        when(pdfParser.supportedMimeTypes()).thenReturn(List.of("application/pdf"));
        when(pdfParser.open(any())).thenAnswer(invocation -> open(5, Set.of()));
        imageParser = mock(DocumentParser.class);
        when(imageParser.supportedMimeTypes()).thenReturn(List.of("image/png"));
        when(imageParser.open(any())).thenAnswer(invocation -> open(1, Set.of()));
        when(ocr.extractPageText(any())).thenAnswer(invocation -> "# Page " + pageOf(invocation.getArgument(0)));
    }

    private FakePages open(int pageCount, Set<Integer> brokenPages) {
        FakePages pages = new FakePages(pageCount, brokenPages);
        opened.add(pages);
        return pages;
    }

    private static int pageOf(BufferedImage image) {
        return image.getRGB(0, 0) & 0xFFFFFF;
    }

    private OcrJobService service(int maxPages) {
        return new OcrJobService(jobStore, ocr, List.of(pdfParser, imageParser), memoryBudget, executor,
                DataSize.ofKilobytes(1), maxPages);
    }

    private static MockMultipartFile pdf(byte[] bytes) {
        return new MockMultipartFile("file", "document.pdf", "application/pdf", bytes);
    }

    private OcrJobResponse runAll(OcrJobService service, OcrJobResponse submitted) {
        scheduled.forEach(Runnable::run);
        return service.find(submitted.jobId()).orElseThrow();
    }

    @Test
    void submit_withoutPages_readsAllPagesInOrder() throws IOException {
        OcrJobService service = service(20);

        OcrJobResponse submitted = service.submit(pdf(PDF), null);

        assertThat(submitted.status()).isEqualTo(OcrStatus.PENDING);
        assertThat(submitted.pageCount()).isEqualTo(5);
        assertThat(submitted.requestedPages()).containsExactly(1, 2, 3, 4, 5);
        assertThat(submitted.pages()).isEmpty();
        assertThat(scheduled).hasSize(1);

        OcrJobResponse done = runAll(service, submitted);
        assertThat(done.status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(done.pages()).extracting(OcrPage::page).containsExactly(1, 2, 3, 4, 5);
        assertThat(done.pages().get(2).markdown()).isEqualTo("# Page 3");
        assertThat(done.failedPages()).isEmpty();
        assertThat(done.error()).isNull();
        assertThat(opened).allMatch(FakePages::isClosed);
    }

    @Test
    void submit_withPages_readsOnlyExistingRequestedPagesSortedWithoutDuplicates() throws IOException {
        OcrJobService service = service(20);

        OcrJobResponse submitted = service.submit(pdf(PDF), Arrays.asList(4, 2, 9, 2, null, 0));

        assertThat(submitted.requestedPages()).containsExactly(2, 4);
        assertThat(submitted.warnings()).containsExactly(
                "Page null ignored: the document has 5 pages",
                "Page 0 ignored: the document has 5 pages",
                "Page 9 ignored: the document has 5 pages");
        OcrJobResponse done = runAll(service, submitted);
        assertThat(done.pages()).extracting(OcrPage::markdown).containsExactly("# Page 2", "# Page 4");
        assertThat(opened.getLast().rendered).containsExactly(1, 3);
    }

    @Test
    void submit_moreThanMaxPages_readsTheFirstOnesWithWarning() throws IOException {
        OcrJobResponse submitted = service(2).submit(pdf(PDF), List.of());

        assertThat(submitted.requestedPages()).containsExactly(1, 2);
        assertThat(submitted.warnings()).containsExactly("Only 2 of the 5 requested pages are read");
    }

    @Test
    void submit_hugeDocumentWithoutPages_selectsOnlyMaxPages() throws IOException {
        doAnswer(invocation -> open(Integer.MAX_VALUE, Set.of())).when(pdfParser).open(any());

        OcrJobResponse submitted = service(2).submit(pdf(PDF), null);

        assertThat(submitted.requestedPages()).containsExactly(1, 2);
        assertThat(submitted.warnings()).containsExactly("Only 2 of the %d requested pages are read"
                .formatted(Integer.MAX_VALUE));
    }

    @Test
    void submit_image_readsItsSinglePage() throws IOException {
        OcrJobService service = service(20);

        OcrJobResponse submitted = service.submit(new MockMultipartFile("file", "scan.png", "image/png", PNG), null);

        assertThat(submitted.pageCount()).isEqualTo(1);
        assertThat(runAll(service, submitted).pages()).containsExactly(new OcrPage(1, "# Page 1"));
    }

    @Test
    void submit_invalidDocuments_areRejected() throws IOException {
        OcrJobService service = service(20);
        byte[] broken = "%PDF-broken".getBytes(StandardCharsets.US_ASCII);
        byte[] empty = "%PDF-empty".getBytes(StandardCharsets.US_ASCII);
        doThrow(new IOException("broken")).when(pdfParser).open(broken);
        doAnswer(invocation -> open(0, Set.of())).when(pdfParser).open(empty);

        assertThatThrownBy(() -> service.submit(null, null)).isInstanceOf(InvalidDocumentException.class);
        assertThatThrownBy(() -> service.submit(pdf(new byte[0]), null)).isInstanceOf(InvalidDocumentException.class);
        assertThatThrownBy(() -> service.submit(pdf("not a pdf".getBytes(StandardCharsets.US_ASCII)), null))
                .isInstanceOf(InvalidDocumentException.class)
                .hasMessageContaining("Unsupported document format");
        assertThatThrownBy(() -> service.submit(pdf(broken), null))
                .isInstanceOf(InvalidDocumentException.class)
                .hasMessage("The document cannot be read.");
        assertThatThrownBy(() -> service.submit(pdf(empty), null))
                .isInstanceOf(InvalidDocumentException.class)
                .hasMessage("The document has no page.");
        assertThatThrownBy(() -> service.submit(pdf(PDF), List.of(6, 7)))
                .isInstanceOf(InvalidDocumentException.class)
                .hasMessage("No requested page exists in the document (5 pages).");
        assertThatThrownBy(() -> service.submit(pdf(new byte[2048]), null))
                .isInstanceOf(OcrJobService.DocumentTooLargeException.class);
        assertThat(scheduled).isEmpty();
        assertThat(opened).allMatch(FakePages::isClosed);
        assertThat(memoryBudget.reservedBytes()).isZero();
    }

    @Test
    void submit_executorFull_forgetsTheJobReleasesTheBudgetAndThrows() {
        executor = command -> {
            throw new RejectedExecutionException("full");
        };
        OcrJobService service = service(20);

        assertThatThrownBy(() -> service.submit(pdf(PDF), null))
                .isInstanceOf(OcrJobService.OcrCapacityExceededException.class);
        assertThat(jobStore.findExpired(java.time.Duration.ZERO, java.time.Instant.MAX)).isEmpty();
        assertThat(memoryBudget.reservedBytes()).isZero();
    }

    @Test
    void submit_documentCountedInTheMemoryBudgetUntilTheJobEnds() throws IOException {
        memoryBudget = new DocumentMemoryBudget(DataSize.ofBytes(PDF.length + 10L), DataSize.ofBytes(10));
        OcrJobService service = service(20);

        OcrJobResponse submitted = service.submit(pdf(PDF), List.of(1));

        assertThat(memoryBudget.reservedBytes()).isEqualTo(PDF.length);
        assertThatThrownBy(() -> service.submit(pdf(PDF), List.of(1)))
                .isInstanceOf(OcrJobService.OcrCapacityExceededException.class)
                .hasMessage("Too many documents waiting, retry later.");
        assertThat(scheduled).hasSize(1);
        assertThat(runAll(service, submitted).status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(memoryBudget.reservedBytes()).isZero();
    }

    @Test
    void process_pagesAreVisibleWhileRunning() throws IOException {
        OcrJobService service = service(20);
        OcrJobResponse submitted = service.submit(pdf(PDF), List.of(1, 2));
        List<OcrJobResponse> seen = new ArrayList<>();
        doAnswer(invocation -> {
            seen.add(service.find(submitted.jobId()).orElseThrow());
            return "# Page " + pageOf(invocation.getArgument(0));
        }).when(ocr).extractPageText(any());

        runAll(service, submitted);

        assertThat(seen).extracting(OcrJobResponse::status).containsOnly(OcrStatus.RUNNING);
        assertThat(seen.get(0).pages()).isEmpty();
        assertThat(seen.get(1).pages()).extracting(OcrPage::page).containsExactly(1);
    }

    @Test
    void process_failedPage_isReportedAndOthersAreRead() throws IOException {
        OcrJobService service = service(20);
        doAnswer(invocation -> {
            int page = pageOf(invocation.getArgument(0));
            if (page == 2) {
                throw new IllegalStateException("model down");
            }
            return "# Page " + page;
        }).when(ocr).extractPageText(any());

        OcrJobResponse done = runAll(service, service.submit(pdf(PDF), List.of(1, 2, 3)));

        assertThat(done.status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(done.pages()).extracting(OcrPage::page).containsExactly(1, 3);
        assertThat(done.failedPages()).containsExactly(2);
    }

    @Test
    void process_allPagesFailed_failsTheJob() throws IOException {
        OcrJobService service = service(20);
        doThrow(new IllegalStateException("model down")).when(ocr).extractPageText(any());

        OcrJobResponse done = runAll(service, service.submit(pdf(PDF), List.of(1, 2)));

        assertThat(done.status()).isEqualTo(OcrStatus.FAILED);
        assertThat(done.failedPages()).containsExactly(1, 2);
        assertThat(done.error().code()).isEqualTo(OcrError.OCR_FAILED);
    }

    @Test
    void process_documentThatCannotBeOpened_failsTheJob() throws IOException {
        OcrJobService service = service(20);
        OcrJobResponse submitted = service.submit(pdf(PDF), null);
        doThrow(new IOException("corrupted")).when(pdfParser).open(any());

        OcrJobResponse done = runAll(service, submitted);

        assertThat(done.status()).isEqualTo(OcrStatus.FAILED);
        assertThat(done.error().code()).isEqualTo(OcrError.UNREADABLE_DOCUMENT);
        assertThat(done.failedPages()).containsExactly(1, 2, 3, 4, 5);
        verifyNoInteractions(ocr);
    }

    @Test
    void process_noPageRendered_failsTheJobAsUnreadable() throws IOException {
        OcrJobService service = service(20);
        doAnswer(invocation -> open(5, Set.of(1, 2, 3, 4, 5))).when(pdfParser).open(any());

        OcrJobResponse done = runAll(service, service.submit(pdf(PDF), List.of(1, 2)));

        assertThat(done.status()).isEqualTo(OcrStatus.FAILED);
        assertThat(done.error().code()).isEqualTo(OcrError.UNREADABLE_DOCUMENT);
        assertThat(done.failedPages()).containsExactly(1, 2);
        verify(ocr, never()).extractPageText(any());
        assertThat(opened).allMatch(FakePages::isClosed);
    }

    @Test
    void process_brokenPage_isReportedAsFailedAndOthersAreRead() throws IOException {
        OcrJobService service = service(20);
        doAnswer(invocation -> open(5, Set.of(2))).when(pdfParser).open(any());

        OcrJobResponse done = runAll(service, service.submit(pdf(PDF), List.of(1, 2, 3)));

        assertThat(done.status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(done.pages()).extracting(OcrPage::markdown).containsExactly("# Page 1", "# Page 3");
        assertThat(done.failedPages()).containsExactly(2);
    }

    @Test
    void process_readableDocumentWithCloseFailure_preservesSucceededOutcome() throws IOException {
        OcrJobService service = service(20);
        doAnswer(invocation -> {
            FakePages pages = open(5, Set.of());
            if (opened.size() == 2) {
                pages.closeFailure = new IOException("close failed");
            }
            return pages;
        }).when(pdfParser).open(any());

        OcrJobResponse done = runAll(service, service.submit(pdf(PDF), List.of(1, 2)));

        assertThat(done.status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(done.pages()).extracting(OcrPage::page).containsExactly(1, 2);
        assertThat(done.failedPages()).isEmpty();
    }

    @Test
    void process_readableDocumentWithRuntimeCloseFailure_preservesSucceededOutcome() throws IOException {
        OcrJobService service = service(20);
        doAnswer(invocation -> {
            FakePages pages = open(5, Set.of());
            if (opened.size() == 2) {
                pages.closeFailure = new IllegalStateException("close failed");
            }
            return pages;
        }).when(pdfParser).open(any());

        OcrJobResponse done = runAll(service, service.submit(pdf(PDF), List.of(1, 2)));

        assertThat(done.status()).isEqualTo(OcrStatus.SUCCEEDED);
        assertThat(done.pages()).extracting(OcrPage::page).containsExactly(1, 2);
        assertThat(done.failedPages()).isEmpty();
    }

    @Test
    void process_unexpectedError_failsTheJob() throws IOException {
        OcrJobService service = service(20);
        OcrJobResponse submitted = service.submit(pdf(PDF), List.of(1));
        doThrow(new IllegalStateException("bug")).when(pdfParser).open(any());

        OcrJobResponse done = runAll(service, submitted);

        assertThat(done.status()).isEqualTo(OcrStatus.FAILED);
        assertThat(done.error().code()).isEqualTo(OcrError.INTERNAL_ERROR);
    }

    @Test
    void constructor_rejectsInvalidMaxPages() {
        assertThatThrownBy(() -> service(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void find_unknownJob_isEmpty() {
        assertThat(service(20).find("unknown")).isEmpty();
    }

    /** Opened document whose page images carry their page number (1-based) as RGB value. */
    private static final class FakePages implements DocumentPages {

        private final int pageCount;
        private final Set<Integer> brokenPages;
        private final List<Integer> rendered = new ArrayList<>();
        private boolean closed;
        private Exception closeFailure;

        FakePages(int pageCount, Set<Integer> brokenPages) {
            this.pageCount = pageCount;
            this.brokenPages = brokenPages;
        }

        boolean isClosed() {
            return closed;
        }

        @Override
        public int pageCount() {
            return pageCount;
        }

        @Override
        public PageLayout layout(int index) {
            return new PageLayout(595f, 842f);
        }

        @Override
        public BufferedImage render(int index, PixelBudget budget) throws IOException {
            rendered.add(index);
            if (brokenPages.contains(index + 1)) {
                throw new IOException("broken page");
            }
            BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
            image.setRGB(0, 0, index + 1);
            return image;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            if (closeFailure instanceof IOException ex) {
                throw ex;
            }
            if (closeFailure instanceof RuntimeException ex) {
                throw ex;
            }
        }
    }
}
