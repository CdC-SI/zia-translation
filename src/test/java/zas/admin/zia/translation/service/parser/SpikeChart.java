package zas.admin.zia.translation.service.parser;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.util.Matrix;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * T7 spike: synthetic test charts with exactly known content. Each block prints the same tricky item types at one
 * font size, with random values (fixed seed) so the model cannot guess them from language. Pages:
 * P1 sans (5-12 pt), P2 serif (5-12 pt), P3 tables (7-9 pt), P4 stamp / light grey / signature (8-10 pt),
 * P5 receipt 80 x 200 mm (6-8 pt), P6 A3 (6-10 pt).
 */
final class SpikeChart {

    /** One value printed on a chart; {@code text} is exactly what the model should read (label excluded). */
    record Item(String id, String page, String condition, String type, float fontPt, String text) {
    }

    static final String AVS = "avs";
    static final String IBAN = "iban";
    static final String AMOUNT = "amount";
    static final String DATE = "date";
    static final String CODE = "code";
    static final String NAME = "name";
    static final String SENTENCE = "sentence";

    static final PDRectangle RECEIPT = new PDRectangle(80 / 25.4f * 72, 200 / 25.4f * 72);
    private static final float[] LADDER = {5, 6, 7, 8, 9, 10, 12};
    private static final float LINE_SPACING = 1.35f;
    private static final float HEADING_PT = 9;
    private static final String CONFUSABLES = "0O1l5S8B2Z";

    private static final List<String> SENTENCES = List.of(
            "Die Rente wird ab dem nächsten Monat überwiesen.",
            "Bitte senden Sie uns die Unterlagen bis Ende März.",
            "Ihr Gesuch wurde geprüft und vollständig bewilligt.",
            "Die Beiträge für das Jahr wurden bereits verbucht.",
            "Für Rückfragen steht Ihnen unser Büro zur Verfügung.",
            "Der Anspruch erlischt mit dem Tod der berechtigten Person.",
            "La rente sera versée dès le mois prochain.",
            "Veuillez nous retourner le formulaire dûment complété.",
            "Les cotisations de l'année ont été déduites du salaire.",
            "Votre demande a été examinée par notre service.",
            "Le droit à la prestation s'éteint au décès de l'ayant droit.",
            "Nous accusons réception de votre lettre du mois passé.",
            "La rendita sarà versata a partire dal mese prossimo.",
            "Vi preghiamo di inviarci i documenti entro fine maggio.",
            "La sua domanda è stata esaminata e accolta.",
            "I contributi dell'anno sono già stati contabilizzati.",
            "Per qualsiasi domanda il nostro ufficio è a disposizione.",
            "Il diritto alla rendita si estingue con la morte.");

    private static final List<String> FIRST_NAMES = List.of(
            "Frédéric", "Zoé", "Noël", "Andrée", "Jürg", "Björn", "Niccolò", "Hélène", "Gaëlle", "Jérôme", "Rösli", "Agnès");
    private static final List<String> NAME_START = List.of(
            "Brü", "Lö", "Pé", "Fä", "Gü", "Zè", "Mö", "Dä", "Rü", "Jö", "Cé", "Hä", "Bé", "Trä");
    private static final List<String> NAME_MIDDLE = List.of("ng", "tsch", "cc", "rl", "zz", "ss", "ll", "nd", "gg", "ch");
    private static final List<String> NAME_END = List.of("ger", "ler", "aud", "ini", "ard", "ment", "ach", "oz", "er", "li");

    private SpikeChart() {
    }

    /** Writes P1-P6 as PDFs into {@code directory} and returns the items printed on them. */
    static List<Item> generate(Path directory) throws IOException {
        Files.createDirectories(directory);
        List<Item> items = new ArrayList<>();
        ladderPage(directory, "P1", PDRectangle.A4, 50, false, "sans", LADDER, items);
        ladderPage(directory, "P2", PDRectangle.A4, 50, true, "serif", LADDER, items);
        tablePage(directory, items);
        hostilePage(directory, items);
        ladderPage(directory, "P5", RECEIPT, 14, false, "sans", new float[]{6, 7, 8}, items);
        ladderPage(directory, "P6", PDRectangle.A3, 50, false, "sans", new float[]{6, 7, 8, 10}, items);
        return items;
    }

    private static void ladderPage(Path directory, String page, PDRectangle size, float margin, boolean serif,
                                   String condition, float[] fontSizes, List<Item> items) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDFont font = serif ? serif(document) : arial(document);
            Values values = new Values(page);
            try (Sheet sheet = new Sheet(document, size, margin)) {
                for (int i = 0; i < fontSizes.length; i++) {
                    block(sheet, font, fontSizes[i], values, page, condition, i + 1, items);
                }
            }
            document.save(directory.resolve(page + ".pdf").toFile());
        }
    }

    /** P4: an 8 pt block under a red stamp, a 9 pt block in light grey, a 10 pt block crossed by a signature. */
    private static void hostilePage(Path directory, List<Item> items) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDFont font = arial(document);
            Values values = new Values("P4");
            try (Sheet sheet = new Sheet(document, PDRectangle.A4, 50)) {
                float[] stamped = block(sheet, font, 8, values, "P4", "stamp", 1, items);
                stamp(sheet, font, stamped);
                sheet.gap(20);
                sheet.cs.setNonStrokingColor(0.62f);
                block(sheet, font, 9, values, "P4", "grey", 2, items);
                sheet.cs.setNonStrokingColor(0f);
                sheet.gap(20);
                float[] signed = block(sheet, font, 10, values, "P4", "signature", 3, items);
                signature(sheet, signed);
            }
            document.save(directory.resolve("P4.pdf").toFile());
        }
    }

    /** P3: three tables (7, 8, 9 pt) of five rows: name, AVS number, date, amount, code. */
    private static void tablePage(Path directory, List<Item> items) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDFont font = arial(document);
            Values values = new Values("P3");
            try (Sheet sheet = new Sheet(document, PDRectangle.A4, 50)) {
                int table = 1;
                for (float size : new float[]{7, 8, 9}) {
                    sheet.line(font, HEADING_PT, "Tableau " + table + " · " + format(size) + " pt");
                    sheet.gap(4);
                    table(sheet, font, size, values, table, items);
                    sheet.gap(24);
                    table++;
                }
            }
            document.save(directory.resolve("P3.pdf").toFile());
        }
    }

    private static void table(Sheet sheet, PDFont font, float size, Values values, int table, List<Item> items)
            throws IOException {
        String[] headers = {"Nom", "N° AVS", "Date", "Montant", "Code"};
        String[] types = {NAME, AVS, DATE, AMOUNT, CODE};
        int rows = 5;
        String[][] cells = new String[rows][types.length];
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < types.length; column++) {
                cells[row][column] = values.next(types[column]);
                items.add(new Item("P3-t%d-r%d-%s".formatted(table, row + 1, types[column]), "P3", "table",
                        types[column], size, cells[row][column]));
            }
        }
        float padding = size * 0.6f;
        float rowHeight = size * 1.8f;
        float[] widths = new float[types.length];
        for (int column = 0; column < types.length; column++) {
            float widest = width(font, size, headers[column]);
            for (String[] row : cells) {
                widest = Math.max(widest, width(font, size, row[column]));
            }
            widths[column] = widest + 2 * padding;
        }
        float tableWidth = 0;
        for (float w : widths) {
            tableWidth += w;
        }
        if (tableWidth > sheet.contentWidth()) {
            throw new IllegalStateException("Table too wide at " + size + " pt");
        }
        float top = sheet.y;
        float bottom = top - (rows + 1) * rowHeight;
        sheet.requireAbove(bottom);
        for (int row = 0; row <= rows; row++) {
            float baseline = top - (row + 1) * rowHeight + (rowHeight - size) / 2 + size * 0.2f;
            float x = sheet.margin;
            for (int column = 0; column < types.length; column++) {
                sheet.text(font, size, x + padding, baseline, row == 0 ? headers[column] : cells[row - 1][column]);
                x += widths[column];
            }
        }
        sheet.cs.setLineWidth(0.5f);
        for (int row = 0; row <= rows + 1; row++) {
            float y = top - row * rowHeight;
            sheet.cs.moveTo(sheet.margin, y);
            sheet.cs.lineTo(sheet.margin + tableWidth, y);
        }
        float x = sheet.margin;
        for (int column = 0; column <= types.length; column++) {
            sheet.cs.moveTo(x, top);
            sheet.cs.lineTo(x, bottom);
            if (column < types.length) {
                x += widths[column];
            }
        }
        sheet.cs.stroke();
        sheet.y = bottom;
    }

    /** Heading, then one line per item type, then a sentence. Returns {top, bottom} of the block. */
    private static float[] block(Sheet sheet, PDFont font, float size, Values values, String page, String condition,
                                 int blockNumber, List<Item> items) throws IOException {
        sheet.line(font, HEADING_PT, "Bloc " + blockNumber + " · " + format(size) + " pt");
        float top = sheet.y;
        String[][] lines = {
                {"N° AVS ", AVS}, {"IBAN ", IBAN}, {"Montant ", AMOUNT}, {"Date ", DATE}, {"Code ", CODE}, {"Nom ", NAME}};
        for (String[] line : lines) {
            String value = values.next(line[1]);
            sheet.line(font, size, line[0] + value);
            items.add(new Item("%s-b%d-%s".formatted(page, blockNumber, line[1]), page, condition, line[1], size, value));
        }
        String sentence = values.sentence(font, size, sheet.contentWidth());
        if (sentence != null) {
            sheet.line(font, size, sentence);
            items.add(new Item("%s-b%d-%s".formatted(page, blockNumber, SENTENCE), page, condition, SENTENCE, size, sentence));
        }
        float bottom = sheet.y - size * 0.4f;
        sheet.gap(10);
        return new float[]{top, bottom};
    }

    private static void stamp(Sheet sheet, PDFont font, float[] block) throws IOException {
        float centerX = sheet.margin + 150;
        float centerY = (block[0] + block[1]) / 2;
        PDExtendedGraphicsState translucent = new PDExtendedGraphicsState();
        translucent.setNonStrokingAlphaConstant(0.55f);
        translucent.setStrokingAlphaConstant(0.55f);
        sheet.cs.saveGraphicsState();
        sheet.cs.setGraphicsStateParameters(translucent);
        sheet.cs.transform(Matrix.getRotateInstance(Math.toRadians(-14), centerX, centerY));
        sheet.cs.setStrokingColor(0.85f, 0.1f, 0.1f);
        sheet.cs.setNonStrokingColor(0.85f, 0.1f, 0.1f);
        sheet.cs.setLineWidth(2.5f);
        sheet.cs.addRect(-115, -28, 230, 56);
        sheet.cs.stroke();
        String text = "PAYÉ · BEZAHLT";
        sheet.text(font, 20, -width(font, 20, text) / 2, -7, text);
        sheet.cs.restoreGraphicsState();
    }

    private static void signature(Sheet sheet, float[] block) throws IOException {
        float x = sheet.margin + 10;
        float y = block[0] - 20;
        sheet.cs.saveGraphicsState();
        sheet.cs.setStrokingColor(0.1f, 0.15f, 0.55f);
        sheet.cs.setLineWidth(1.4f);
        sheet.cs.moveTo(x, y);
        sheet.cs.curveTo(x + 40, y + 30, x + 60, y - 40, x + 100, y - 10);
        sheet.cs.curveTo(x + 130, y + 15, x + 150, y - 60, x + 190, y - 55);
        sheet.cs.curveTo(x + 220, y - 50, x + 240, y + 5, x + 280, y - 20);
        sheet.cs.moveTo(x + 60, y - 70);
        sheet.cs.curveTo(x + 120, y - 30, x + 180, y - 90, x + 260, y - 60);
        sheet.cs.stroke();
        sheet.cs.restoreGraphicsState();
    }

    private static PDFont arial(PDDocument document) throws IOException {
        try (InputStream font = SpikeChart.class.getResourceAsStream("/fonts/Arial.ttf")) {
            if (font == null) {
                throw new IOException("fonts/Arial.ttf not found on the classpath");
            }
            return PDType0Font.load(document, font);
        }
    }

    /**
     * A serif TrueType font, embedded so that the chart renders the same everywhere: {@code -Dzia.spike.serif-font},
     * else PT Serif or DejaVu Serif if installed. Falls back to the standard Times font, which PDFBox renders with
     * whatever font the machine has (possibly a sans serif): check P2 by eye in that case.
     */
    private static PDFont serif(PDDocument document) throws IOException {
        List<String> candidates = new ArrayList<>();
        String configured = System.getProperty("zia.spike.serif-font");
        if (configured != null) {
            candidates.add(configured);
        }
        candidates.add("/usr/share/fonts/truetype/paratype/PTF55F.ttf");
        candidates.add("/usr/share/fonts/truetype/dejavu/DejaVuSerif.ttf");
        for (String candidate : candidates) {
            Path file = Path.of(candidate);
            if (Files.isRegularFile(file)) {
                return PDType0Font.load(document, file.toFile());
            }
        }
        return new PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN);
    }

    static float width(PDFont font, float size, String text) throws IOException {
        return font.getStringWidth(text) / 1000f * size;
    }

    private static String format(float size) {
        return size == Math.rint(size) ? String.valueOf((int) size) : String.valueOf(size);
    }

    /** EAN-13 check digit of the first 12 digits (weights 1, 3, 1, 3...): the last digit of an AVS number. */
    static int ean13CheckDigit(String twelveDigits) {
        int sum = 0;
        for (int i = 0; i < 12; i++) {
            sum += (twelveDigits.charAt(i) - '0') * (i % 2 == 0 ? 1 : 3);
        }
        return (10 - sum % 10) % 10;
    }

    /** ISO 13616 check: the IBAN moved to the end, letters as numbers, modulo 97 must be 1. */
    static boolean isValidIban(String iban) {
        String compact = iban.replace(" ", "");
        return ibanNumber(compact.substring(4) + compact.substring(0, 4)).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    private static BigInteger ibanNumber(String rearranged) {
        StringBuilder digits = new StringBuilder();
        for (char c : rearranged.toCharArray()) {
            digits.append(Character.isLetter(c) ? String.valueOf(c - 'A' + 10) : String.valueOf(c));
        }
        return new BigInteger(digits.toString());
    }

    /** Random values for one page; the seed depends only on the page id, so charts are reproducible. */
    private static final class Values {

        private static final DateTimeFormatter SWISS_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.ROOT);

        private final Random random;
        private final List<String> sentences;

        Values(String page) {
            this.random = new Random(7_000L + page.hashCode());
            this.sentences = new ArrayList<>(SENTENCES);
            Collections.shuffle(sentences, random);
        }

        String next(String type) {
            return switch (type) {
                case AVS -> avs();
                case IBAN -> iban();
                case AMOUNT -> amount();
                case DATE -> date();
                case CODE -> code();
                case NAME -> name();
                default -> throw new IllegalArgumentException(type);
            };
        }

        private String avs() {
            String twelve = "756" + digits(9);
            String all = twelve + ean13CheckDigit(twelve);
            return "%s.%s.%s.%s".formatted(all.substring(0, 3), all.substring(3, 7), all.substring(7, 11), all.substring(11));
        }

        private String iban() {
            String bban = digits(5) + digits(12);
            int check = 98 - ibanNumber(bban + "CH00").mod(BigInteger.valueOf(97)).intValue();
            String compact = "CH%02d%s".formatted(check, bban);
            StringBuilder grouped = new StringBuilder();
            for (int i = 0; i < compact.length(); i += 4) {
                grouped.append(i == 0 ? "" : " ").append(compact, i, Math.min(i + 4, compact.length()));
            }
            return grouped.toString();
        }

        private String amount() {
            int francs = 1_000 + random.nextInt(999_000);
            String digits = String.valueOf(francs);
            StringBuilder grouped = new StringBuilder();
            for (int i = 0; i < digits.length(); i++) {
                if (i > 0 && (digits.length() - i) % 3 == 0) {
                    grouped.append('\'');
                }
                grouped.append(digits.charAt(i));
            }
            return "CHF %s.%02d".formatted(grouped, random.nextInt(100));
        }

        private String date() {
            LocalDate first = LocalDate.of(1930, 1, 1);
            int days = (int) (LocalDate.of(2025, 12, 31).toEpochDay() - first.toEpochDay());
            return first.plusDays(random.nextInt(days)).format(SWISS_DATE);
        }

        private String code() {
            return chars(4) + "-" + chars(3) + "-" + chars(2);
        }

        private String name() {
            String surname = surname();
            if (random.nextInt(10) < 3) {
                surname += "-" + surname();
            }
            return pick(FIRST_NAMES) + " " + surname;
        }

        private String surname() {
            return pick(NAME_START) + pick(NAME_MIDDLE) + pick(NAME_END);
        }

        /** A sentence not used yet on this page that fits the line, or null if none fits. */
        String sentence(PDFont font, float size, float maxWidth) throws IOException {
            for (int i = 0; i < sentences.size(); i++) {
                if (width(font, size, sentences.get(i)) <= maxWidth) {
                    return sentences.remove(i);
                }
            }
            return null;
        }

        private String digits(int count) {
            StringBuilder digits = new StringBuilder();
            for (int i = 0; i < count; i++) {
                digits.append(random.nextInt(10));
            }
            return digits.toString();
        }

        private String chars(int count) {
            StringBuilder chars = new StringBuilder();
            for (int i = 0; i < count; i++) {
                chars.append(CONFUSABLES.charAt(random.nextInt(CONFUSABLES.length())));
            }
            return chars.toString();
        }

        private String pick(List<String> values) {
            return values.get(random.nextInt(values.size()));
        }
    }

    /** One page being drawn, top to bottom. */
    private static final class Sheet implements AutoCloseable {

        final PDPageContentStream cs;
        final float margin;
        private final float pageWidth;
        float y;

        Sheet(PDDocument document, PDRectangle size, float margin) throws IOException {
            PDPage page = new PDPage(size);
            document.addPage(page);
            this.cs = new PDPageContentStream(document, page);
            this.margin = margin;
            this.pageWidth = size.getWidth();
            this.y = size.getHeight() - margin;
        }

        float contentWidth() {
            return pageWidth - 2 * margin;
        }

        void line(PDFont font, float size, String text) throws IOException {
            if (width(font, size, text) > contentWidth()) {
                throw new IllegalStateException("Line too wide at " + size + " pt: " + text);
            }
            y -= size * LINE_SPACING;
            requireAbove(y);
            text(font, size, margin, y, text);
        }

        void text(PDFont font, float size, float x, float baseline, String text) throws IOException {
            cs.beginText();
            cs.setFont(font, size);
            cs.newLineAtOffset(x, baseline);
            cs.showText(text);
            cs.endText();
        }

        void gap(float points) {
            y -= points;
        }

        void requireAbove(float bottom) {
            if (bottom < margin) {
                throw new IllegalStateException("Page full: the chart does not fit");
            }
        }

        @Override
        public void close() throws IOException {
            cs.close();
        }
    }
}
