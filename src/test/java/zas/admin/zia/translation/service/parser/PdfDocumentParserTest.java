package zas.admin.zia.translation.service.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PdfDocumentParserTest {

    private final PdfDocumentParser parser = new PdfDocumentParser();

    @Test
    void supportedMimeTypes_returnsPdf() {
        assertThat(parser.supportedMimeTypes()).containsExactly("application/pdf");
    }

    @Test
    void renderPages_singlePagePdf_returnsOnePageImage() throws IOException {
        byte[] pdfBytes = createMinimalPdf(1);
        List<byte[]> pages = parser.renderPages(pdfBytes);
        assertThat(pages).hasSize(1);
        assertThat(pages.getFirst()).isNotEmpty();
    }

    @Test
    void renderPages_multiPagePdf_returnsCorrectNumberOfPages() throws IOException {
        byte[] pdfBytes = createMinimalPdf(3);
        List<byte[]> pages = parser.renderPages(pdfBytes);
        assertThat(pages).hasSize(3);
    }

    @Test
    void renderPages_withMaxPages_rendersOnlyTheFirstPages() throws IOException {
        byte[] pdfBytes = createMinimalPdf(5);

        RenderedPages rendered = parser.renderPages(pdfBytes, 2);

        assertThat(rendered.pages()).hasSize(2);
        assertThat(rendered.pageCount()).isEqualTo(5);
        assertThat(parser.renderPages(pdfBytes, 10).pages()).hasSize(5);
    }

    @Test
    void renderPages_producesValidPngBytes() throws IOException {
        byte[] pdfBytes = createMinimalPdf(1);
        List<byte[]> pages = parser.renderPages(pdfBytes);
        // PNG magic bytes: 89 50 4E 47
        byte[] pageBytes = pages.getFirst();
        assertThat(pageBytes[0]).isEqualTo((byte) 0x89);
        assertThat(pageBytes[1]).isEqualTo((byte) 0x50); // 'P'
        assertThat(pageBytes[2]).isEqualTo((byte) 0x4E); // 'N'
        assertThat(pageBytes[3]).isEqualTo((byte) 0x47); // 'G'
    }

    @Test
    void pageCount_returnsTheNumberOfPages() throws IOException {
        assertThat(parser.pageCount(createMinimalPdf(3))).isEqualTo(3);
    }

    @Test
    void renderSelectedPages_rendersTheGivenPagesInOrder() throws IOException {
        byte[] pdfBytes = createMinimalPdf(4);

        List<byte[]> pages = parser.renderSelectedPages(pdfBytes, List.of(4, 2));

        assertThat(pages).hasSize(2);
        assertThat(pages.get(0)).isEqualTo(parser.renderPages(pdfBytes).get(3));
        assertThat(pages.get(1)).isEqualTo(parser.renderPages(pdfBytes).get(1));
    }

    @Test
    void renderSelectedPages_pageOutsideTheDocument_throws() throws IOException {
        byte[] pdfBytes = createMinimalPdf(2);

        assertThatThrownBy(() -> parser.renderSelectedPages(pdfBytes, List.of(3)))
                .isInstanceOf(IOException.class)
                .hasMessage("Page 3 does not exist (2 pages)");
        assertThatThrownBy(() -> parser.renderSelectedPages(pdfBytes, List.of(0)))
                .isInstanceOf(IOException.class);
    }

    @Test
    void extractPageLayouts_returnsCorrectDimensions() throws IOException {
        byte[] pdfBytes = createMinimalPdf(2);
        List<PageLayout> layouts = parser.extractPageLayouts(pdfBytes);
        assertThat(layouts).hasSize(2);
        // Default PDPage uses US Letter (612 x 792)
        assertThat(layouts.getFirst().widthPt()).isEqualTo(612f);
        assertThat(layouts.getFirst().heightPt()).isEqualTo(792f);
    }

    @Test
    void extractPageLayouts_landscapePage_detectsLandscape() throws IOException {
        byte[] pdfBytes = createLandscapePdf();
        List<PageLayout> layouts = parser.extractPageLayouts(pdfBytes);
        assertThat(layouts).hasSize(1);
        assertThat(layouts.getFirst().isLandscape()).isTrue();
    }

    private static byte[] createMinimalPdf(int pageCount) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pageCount; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.beginText();
                    cs.newLineAtOffset(50, 700);
                    cs.showText("Page " + (i + 1));
                    cs.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] createLandscapePdf() throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth()));
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.beginText();
                cs.newLineAtOffset(50, 400);
                cs.showText("Landscape page");
                cs.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }
}
