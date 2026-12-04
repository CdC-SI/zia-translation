package zas.admin.zia.translation.service.parser;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks the T7 spike tools: the charts print what truth.json says, and scoring counts only reading errors. */
class SpikeChartTest {

    @TempDir
    Path directory;

    @Test
    void generate_everyItemIsPrintedOnItsPage() throws IOException {
        List<SpikeChart.Item> items = SpikeChart.generate(directory);

        Map<String, List<SpikeChart.Item>> byPage = items.stream().collect(Collectors.groupingBy(SpikeChart.Item::page));
        assertThat(byPage).containsOnlyKeys("P1", "P2", "P3", "P4", "P5", "P6");
        for (Map.Entry<String, List<SpikeChart.Item>> page : byPage.entrySet()) {
            try (PDDocument document = Loader.loadPDF(directory.resolve(page.getKey() + ".pdf").toFile())) {
                assertThat(document.getNumberOfPages()).isEqualTo(1);
                String text = SpikeScoring.normalize(new PDFTextStripper().getText(document));
                for (SpikeChart.Item item : page.getValue()) {
                    assertThat(text).as(item.id()).contains(SpikeScoring.normalize(item.text()));
                }
            }
        }
        assertThat(items).extracting(SpikeChart.Item::id).doesNotHaveDuplicates();
    }

    @Test
    void generate_valuesAreValidAndReproducible(@TempDir Path other) throws IOException {
        List<SpikeChart.Item> items = SpikeChart.generate(directory);

        assertThat(SpikeChart.generate(other)).isEqualTo(items);
        items.stream().filter(item -> SpikeChart.AVS.equals(item.type())).forEach(item -> {
            String digits = item.text().replace(".", "");
            assertThat(digits).hasSize(13).startsWith("756");
            assertThat(digits.charAt(12) - '0').isEqualTo(SpikeChart.ean13CheckDigit(digits.substring(0, 12)));
        });
        items.stream().filter(item -> SpikeChart.IBAN.equals(item.type()))
                .forEach(item -> assertThat(SpikeChart.isValidIban(item.text())).as(item.text()).isTrue());
        assertThat(SpikeChart.isValidIban("CH93 0076 2011 6238 5295 7")).isTrue();
        assertThat(SpikeChart.isValidIban("CH93 0076 2011 6238 5295 8")).isFalse();
    }

    @Test
    void found_ignoresTypographyButNotReadingErrors() {
        SpikeChart.Item amount = new SpikeChart.Item("a", "P1", "sans", SpikeChart.AMOUNT, 7, "CHF 12'345.60");
        SpikeChart.Item iban = new SpikeChart.Item("i", "P1", "sans", SpikeChart.IBAN, 7, "CH93 0076 2011 6238 5295 7");
        SpikeChart.Item name = new SpikeChart.Item("n", "P1", "sans", SpikeChart.NAME, 7, "Zoé Brüngger-Lötscher");

        assertThat(SpikeScoring.found("- Montant **CHF 12’345.60**", amount)).isTrue();
        assertThat(SpikeScoring.found("| Montant | CHF 12'345.80 |", amount)).isFalse();
        assertThat(SpikeScoring.found("IBAN CH9300762011623852957", iban)).isTrue();
        assertThat(SpikeScoring.found("Nom Zoé Brüngger‑Lötscher", name)).isTrue();
        assertThat(SpikeScoring.found("Nom Zoe Brungger-Lotscher", name)).isFalse();
    }

    @Test
    void characterErrorRate_usesTheClosestLine() {
        String output = "# Bloc 1\n- La rente sera versee des le mois prochain.\nautre ligne";

        assertThat(SpikeScoring.characterErrorRate(output, "La rente sera versée dès le mois prochain.")).isEqualTo(2.0 / 42);
        assertThat(SpikeScoring.characterErrorRate("La rente sera versée dès le mois prochain.",
                "La rente sera versée dès le mois prochain.")).isZero();
        assertThat(SpikeScoring.characterErrorRate("", "abc")).isEqualTo(1.0);
    }

    @Test
    void ladder_imageSizesStayUnderTheServerLimit() {
        float a4Width = PDRectangle.A4.getWidth();
        float a4Height = PDRectangle.A4.getHeight();

        assertThat(DpiLadderSpike.sentSide(a4Width, 88)).isEqualTo(704);
        assertThat(DpiLadderSpike.sentSide(a4Height, 88)).isEqualTo(1024);
        assertThat(DpiLadderSpike.sentSide(a4Width, 165)).isEqualTo(1344);
        assertThat(DpiLadderSpike.sentSide(a4Height, 165)).isEqualTo(1920);
        assertThat(DpiLadderSpike.bestPdfDpi(a4Width, a4Height, null)).isEqualTo(166);
        assertThat(DpiLadderSpike.bestPdfDpi(a4Width, a4Height, 150.0)).isEqualTo(150);
        assertThat(DpiLadderSpike.bestPdfDpi(SpikeChart.RECEIPT.getWidth(), SpikeChart.RECEIPT.getHeight(), null)).isEqualTo(300);
        int a3 = DpiLadderSpike.bestPdfDpi(PDRectangle.A3.getWidth(), PDRectangle.A3.getHeight(), null);
        assertThat((long) DpiLadderSpike.sentSide(PDRectangle.A3.getWidth(), a3) * DpiLadderSpike.sentSide(PDRectangle.A3.getHeight(), a3))
                .isLessThanOrEqualTo(DpiLadderSpike.SERVER_MAX_PIXELS);
        assertThat((long) DpiLadderSpike.sentSide(PDRectangle.A3.getWidth(), a3 + 1) * DpiLadderSpike.sentSide(PDRectangle.A3.getHeight(), a3 + 1))
                .isGreaterThan(DpiLadderSpike.SERVER_MAX_PIXELS);
    }

    @Test
    void columns_sortByDpiWithOriginalLast() {
        assertThat(DpiLadderSpike.columnOrder("60")).isLessThan(DpiLadderSpike.columnOrder("165"));
        assertThat(DpiLadderSpike.columnOrder("165")).isLessThan(DpiLadderSpike.columnOrder(DpiLadderSpike.ORIGINAL));
        assertThat(DpiLadderSpike.emBucket(9.7)).isEqualTo("08-10 px");
        assertThat(DpiLadderSpike.columnOrder("08-10 px")).isEqualTo(8);
    }
}
