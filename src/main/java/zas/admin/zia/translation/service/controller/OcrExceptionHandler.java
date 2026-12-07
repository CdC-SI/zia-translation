package zas.admin.zia.translation.service.controller;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import zas.admin.zia.translation.service.InvalidDocumentException;
import zas.admin.zia.translation.service.dto.ErrorResponse;
import zas.admin.zia.translation.service.ocr.OcrJobService;

import java.time.Instant;

/**
 * Error statuses of the OCR API; other exceptions are handled by the global handler.
 */
@RestControllerAdvice(assignableTypes = OcrController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class OcrExceptionHandler {

    @ExceptionHandler(InvalidDocumentException.class)
    ResponseEntity<ErrorResponse> handleInvalidDocument(InvalidDocumentException ex) {
        return build(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    ResponseEntity<ErrorResponse> handleMissingPart(MissingServletRequestPartException ex) {
        return build(HttpStatus.BAD_REQUEST, "Missing required part: " + ex.getRequestPartName());
    }

    @ExceptionHandler(OcrJobService.DocumentTooLargeException.class)
    ResponseEntity<ErrorResponse> handleTooLarge(OcrJobService.DocumentTooLargeException ex) {
        return build(HttpStatus.CONTENT_TOO_LARGE, ex.getMessage());
    }

    @ExceptionHandler(OcrJobService.OcrCapacityExceededException.class)
    ResponseEntity<ErrorResponse> handleCapacityExceeded(OcrJobService.OcrCapacityExceededException ex) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, "30")
                .body(new ErrorResponse(HttpStatus.TOO_MANY_REQUESTS.value(), ex.getMessage(), Instant.now()));
    }

    private static ResponseEntity<ErrorResponse> build(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(new ErrorResponse(status.value(), message, Instant.now()));
    }
}
