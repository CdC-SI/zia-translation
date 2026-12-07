package zas.admin.zia.translation.service.parser;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentParsersTest {

    private final DocumentParser pdf = new PdfDocumentParser();
    private final DocumentParser image = new ImageDocumentParser();
    private final List<DocumentParser> parsers = List.of(pdf, image);

    @Test
    void select_usesTheContentSignature() {
        byte[] pdfBytes = "%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
        byte[] png = {(byte) 0x89, 'P', 'N', 'G'};

        assertThat(DocumentParsers.select(parsers, pdfBytes, "image/png")).contains(pdf);
        assertThat(DocumentParsers.select(parsers, png, "application/pdf")).contains(image);
    }

    @Test
    void select_unknownContent_usesTheDeclaredTypeExceptPdf() {
        byte[] unknown = "plain".getBytes(StandardCharsets.US_ASCII);

        assertThat(DocumentParsers.select(parsers, unknown, "image/bmp")).contains(image);
        assertThat(DocumentParsers.select(parsers, unknown, "application/pdf")).isEmpty();
        assertThat(DocumentParsers.select(parsers, unknown, null)).isEmpty();
        assertThat(DocumentParsers.select(parsers, unknown, "text/plain")).isEmpty();
    }

    @Test
    void detectMimeType_recognizesTheSupportedSignatures() {
        byte[] lateHeader = ("junk".repeat(10) + "%PDF-1.4").getBytes(StandardCharsets.US_ASCII);

        assertThat(DocumentParsers.detectMimeType(lateHeader)).isEqualTo(DocumentParsers.PDF_MIME_TYPE);
        assertThat(DocumentParsers.detectMimeType(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}))
                .isEqualTo("image/jpeg");
        assertThat(DocumentParsers.detectMimeType("GIF89a".getBytes(StandardCharsets.US_ASCII)))
                .isEqualTo("image/gif");
        assertThat(DocumentParsers.detectMimeType("BM".getBytes(StandardCharsets.US_ASCII))).isEqualTo("image/bmp");
        assertThat(DocumentParsers.detectMimeType(new byte[0])).isNull();
        assertThat(DocumentParsers.hasPdfHeader("%PD".getBytes(StandardCharsets.US_ASCII))).isFalse();
    }
}
