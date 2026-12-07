package zas.admin.zia.translation.service.parser;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Selection of the {@link DocumentParser} of a document from its content signature (PDF, PNG, JPEG, GIF or BMP) or,
 * when the content is not recognized, from its declared content type.
 */
public final class DocumentParsers {

    public static final String PDF_MIME_TYPE = "application/pdf";
    private static final byte[] PDF_HEADER = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final int PDF_HEADER_SEARCH_LIMIT = 1024;

    private DocumentParsers() {
    }

    /**
     * Returns the parser of the document; a declared {@code application/pdf} is not trusted without the PDF header.
     */
    public static Optional<DocumentParser> select(List<DocumentParser> parsers, byte[] document,
                                                  String declaredContentType) {
        String mimeType = detectMimeType(document);
        if (mimeType == null && declaredContentType != null && !PDF_MIME_TYPE.equals(declaredContentType)) {
            mimeType = declaredContentType;
        }
        String resolved = mimeType;
        return parsers.stream()
                .filter(parser -> resolved != null && parser.supportedMimeTypes().contains(resolved))
                .findFirst();
    }

    public static String detectMimeType(byte[] bytes) {
        if (hasPdfHeader(bytes)) {
            return PDF_MIME_TYPE;
        }
        if (startsWith(bytes, 0, new byte[]{(byte) 0x89, 'P', 'N', 'G'})) {
            return "image/png";
        }
        if (startsWith(bytes, 0, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})) {
            return "image/jpeg";
        }
        if (startsWith(bytes, 0, "GIF8".getBytes(StandardCharsets.US_ASCII))) {
            return "image/gif";
        }
        if (startsWith(bytes, 0, "BM".getBytes(StandardCharsets.US_ASCII))) {
            return "image/bmp";
        }
        return null;
    }

    public static boolean hasPdfHeader(byte[] bytes) {
        int limit = Math.min(bytes.length, PDF_HEADER_SEARCH_LIMIT) - PDF_HEADER.length;
        for (int offset = 0; offset <= limit; offset++) {
            if (startsWith(bytes, offset, PDF_HEADER)) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsWith(byte[] bytes, int offset, byte[] prefix) {
        if (bytes.length < offset + prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[offset + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
