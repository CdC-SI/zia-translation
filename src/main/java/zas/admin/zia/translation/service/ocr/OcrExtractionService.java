package zas.admin.zia.translation.service.ocr;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import zas.admin.zia.translation.service.ContentLogging;
import zas.admin.zia.translation.service.image.PixelBudget;
import zas.admin.zia.translation.service.image.VisionImagePreprocessor;

import java.awt.image.BufferedImage;

@Service
public class OcrExtractionService {

    private static final String OCR_PROMPT =
            """
            Extract all the text from this image exactly as it appears.
            Preserve the document structure using Markdown: use headings (#, ##, etc.) for titles,
            pipe-delimited tables (| col1 | col2 |) for tabular data, and bullet lists (- item) for lists.
            Return only the extracted text in Markdown format, without any commentary.
            """;

    private final ChatClient visionClient;
    private final VisionImagePreprocessor imagePreprocessor;

    OcrExtractionService(@Qualifier("visionChatClient") ChatClient visionClient, VisionImagePreprocessor imagePreprocessor) {
        this.visionClient = visionClient;
        this.imagePreprocessor = imagePreprocessor;
    }

    /** The budget to render the pages at: the one of the preprocessor that sends them (no resize afterwards). */
    PixelBudget budget() {
        return imagePreprocessor.budget();
    }

    /**
     * Extracts the text of one rendered page with the vision model.
     */
    public String extractText(BufferedImage pageImage) {
        return read(pageImage, false);
    }

    /**
     * Reads the text of one page; the answer is never logged, even by the diagnostic advisors (documents of insured
     * persons).
     */
    public String extractPageText(BufferedImage pageImage) {
        return read(pageImage, true);
    }

    private String read(BufferedImage pageImage, boolean confidential) {
        Media media = imagePreprocessor.toMedia(pageImage);
        UserMessage message = UserMessage.builder()
                .text(OCR_PROMPT)
                .media(media)
                .build();
        String text = visionClient.prompt()
                .messages(message)
                .advisors(advisors -> advisors.param(ContentLogging.DISABLED, confidential))
                .call()
                .content();
        return text != null ? text : "";
    }
}
