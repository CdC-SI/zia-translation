package zas.admin.zia.translation.service;

/**
 * Advisor parameter disabling the logging of the model answer of a call (e.g. text of insured documents read by
 * OCR): {@code .advisors(advisors -> advisors.param(ContentLogging.DISABLED, true))}. Sizes and usage are still
 * logged.
 */
public final class ContentLogging {

    public static final String DISABLED = "zia.content-logging.disabled";

    private ContentLogging() {
    }

    static boolean isDisabled(java.util.Map<String, Object> context) {
        return Boolean.TRUE.equals(context.get(DISABLED));
    }
}
