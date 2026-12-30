package zas.admin.zia.translation.service.ocr;

public record OcrError(String code, String message) {

    public static final String UNREADABLE_DOCUMENT = "UNREADABLE_DOCUMENT";
    public static final String OCR_FAILED = "OCR_FAILED";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
}
