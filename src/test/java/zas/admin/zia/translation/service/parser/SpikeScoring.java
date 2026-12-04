package zas.admin.zia.translation.service.parser;

import java.text.Normalizer;
import java.util.List;

/**
 * T7 spike: compares an OCR output with the items printed on a chart. Only reading errors count: typography that
 * the model may change without misreading (curly apostrophes, Markdown emphasis and escapes, table pipes, spaces,
 * spaces inside an IBAN) is normalised away; digits, letters, case and accents must match exactly.
 */
final class SpikeScoring {

    private SpikeScoring() {
    }

    static String normalize(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
                .replaceAll("[\u2018\u2019\u02BC\u00B4`]", "'")   // curly and other apostrophes
                .replaceAll("[\u2010\u2011\u2012\u2013]", "-")       // hyphen variants, en dash
                .replace("\\", "")
                .replace("**", "")
                .replace("__", "")
                .replace('|', ' ')
                .replace('\u00A0', ' ')                             // no-break spaces
                .replace('\u202F', ' ');
        return normalized.replaceAll("\\s+", " ").trim();
    }

    /** True if the item's text appears in the output (an IBAN may be written with or without its spaces). */
    static boolean found(String output, SpikeChart.Item item) {
        String out = normalize(output);
        String expected = normalize(item.text());
        if (SpikeChart.IBAN.equals(item.type())) {
            return out.replace(" ", "").contains(expected.replace(" ", ""));
        }
        return out.contains(expected);
    }

    /**
     * Character error rate of a sentence: edit distance to the closest output line, divided by the sentence length
     * (0 = exact, 1 = nothing right). Leading Markdown markers of the line (#, -, *) are ignored.
     */
    static double characterErrorRate(String output, String sentence) {
        String expected = normalize(sentence);
        int best = expected.length();
        for (String line : output.split("\\R")) {
            String candidate = normalize(line.replaceFirst("^\\s*([#>*-]+\\s*)+", ""));
            if (!candidate.isEmpty()) {
                best = Math.min(best, levenshtein(candidate, expected));
            }
        }
        return Math.min(1.0, (double) best / Math.max(1, expected.length()));
    }

    static int levenshtein(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j] + 1, current[j - 1] + 1));
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }

    /** Nearest-rank percentile of sorted values (p in 0..100). */
    static int percentile(List<Integer> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.clamp(rank - 1, 0, sorted.size() - 1));
    }
}
