package zas.admin.zia.translation.service.parser;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import zas.admin.zia.translation.service.image.PixelBudget;
import zas.admin.zia.translation.service.image.VisionImagePreprocessor;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * T7 spike: OCR of each input page at a ladder of effective DPI, to find how many pixels per character the vision
 * model needs. Not a test: skipped unless {@code -Dzia.spike=true}. Three steps, run one at a time:
 * <pre>
 * mvn -o test -Dzia.spike=true -Dtest='DpiLadderSpike#generate'   # synthetic charts + inputs/synthetic.csv
 * mvn -o test -Dzia.spike=true -Dtest='DpiLadderSpike#run'        # OCR calls (env: ZIA_VISION_BASE_URL, ...)
 * mvn -o test -Dzia.spike=true -Dtest='DpiLadderSpike#score'      # results/calls.csv, items.csv, summary.md
 * </pre>
 * Options: {@code -Dzia.spike.dir} (default ~/t7-data), {@code .inputs=P1,P4}, {@code .levels=88,165,orig},
 * {@code .repeats=3}, {@code .concurrency=4}. A run can be interrupted and started again: calls already done are kept.
 */
@EnabledIfSystemProperty(named = "zia.spike", matches = "true")
class DpiLadderSpike {

    /** Server limit (vLLM max_pixels): an image above it would be resized again by the server. */
    static final long SERVER_MAX_PIXELS = 2_624_040L;
    static final int[] LEVELS = {60, 75, 88, 100, 115, 130, 150, 165};
    static final String ORIGINAL = "orig";
    /** Production preprocessing (T8): PixelBudget render + VisionImagePreprocessor, PNG. */
    static final String PRODUCTION = "prod";
    private static final int MAX_RENDER_DPI = 300;
    private static final float JPEG_QUALITY = 0.75f;
    private static final int MAX_TOKENS = 8192;

    /** Copied verbatim from OcrExtractionService.OCR_PROMPT (private there): keep both identical. */
    static final String OCR_PROMPT =
            """
            Extract all the text from this image exactly as it appears.
            Preserve the document structure using Markdown: use headings (#, ##, etc.) for titles,
            pipe-delimited tables (| col1 | col2 |) for tabular data, and bullet lists (- item) for lists.
            Return only the extracted text in Markdown format, without any commentary.
            """;

    record Input(String id, String file, String truthPage, String source, Double nativeDpi, int page) {
    }

    /** @param jpeg the image bytes sent (JPEG for the ladder levels, PNG for {@value #PRODUCTION}) */
    record Prepared(String level, double dpi, int width, int height, byte[] jpeg, String mimeType) {
    }

    record CallMeta(String inputId, String source, String truthPage, String level, double dpi, int width, int height,
                    int jpegBytes, int repeat, int httpStatus, Integer promptTokens, Integer completionTokens,
                    String finishReason, int reasoningChars, int answerChars, long durationMs, String error) {
    }

    private final ObjectMapper json = JsonMapper.builder().build();
    private final Path dir = Path.of(System.getProperty("zia.spike.dir", System.getProperty("user.home") + "/t7-data"));

    // ------------------------------------------------------------------ step 1: generate

    @Test
    void generate() throws IOException {
        Path synthetic = dir.resolve("inputs/synthetic");
        List<SpikeChart.Item> items = SpikeChart.generate(synthetic);
        json.writerWithDefaultPrettyPrinter().writeValue(synthetic.resolve("truth.json").toFile(), items);
        StringBuilder csv = new StringBuilder("id,file,truth_page,source,native_dpi,page\n");
        for (String page : List.of("P1", "P2", "P3", "P4", "P5", "P6")) {
            csv.append("%s,synthetic/%s.pdf,%s,synthetic,,1%n".formatted(page, page, page));
        }
        Files.writeString(dir.resolve("inputs/synthetic.csv"), csv);
        Path physical = dir.resolve("inputs/physical.csv");
        if (Files.notExists(physical)) {
            Files.writeString(physical, """
                    # One line per printed-and-scanned/photographed copy or real document; file is relative to inputs/.
                    # truth_page: the synthetic page it is a copy of (P1, P4...), or a page id of inputs/real-truth.json.
                    # source: free label, e.g. scan300-grey, scan200-grey, scan200-bw, photo-straight, photo-angled, photo-dim.
                    # native_dpi: scans = scan resolution; photos = height of the sheet in pixels / 11.69 (A4);
                    #             empty for vector PDFs. page: page number in the file (default 1).
                    id,file,truth_page,source,native_dpi,page
                    # P1-scan300,physical/P1-scan300.pdf,P1,scan300-grey,300,1
                    # P1-photo-straight,physical/P1-photo-straight.jpg,P1,photo-straight,262,1
                    """);
        }
        System.out.printf("%d items on 6 pages written to %s%n", items.size(), synthetic);
    }

    // ------------------------------------------------------------------ step 2: run

    @Test
    void run() throws Exception {
        String baseUrl = requiredEnv("ZIA_VISION_BASE_URL");
        String model = requiredEnv("ZIA_VISION_MODEL");
        String apiKey = System.getenv().getOrDefault("ZIA_INTERNAL_API_KEY", "");
        URI endpoint = URI.create(openAiBase(baseUrl) + "/chat/completions");
        int repeats = Integer.getInteger("zia.spike.repeats", 3);
        int concurrency = Integer.getInteger("zia.spike.concurrency", 4);
        Set<String> levelFilter = filter("zia.spike.levels");

        List<Runnable> calls = new ArrayList<>();
        AtomicInteger done = new AtomicInteger();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        for (Input input : inputs()) {
            for (Prepared image : prepare(input)) {
                if (!levelFilter.isEmpty() && !levelFilter.contains(image.level())) {
                    continue;
                }
                for (int repeat = 1; repeat <= repeats; repeat++) {
                    Path meta = dir.resolve("runs/%s/%s-r%d.json".formatted(input.id(), image.level(), repeat));
                    if (Files.exists(meta) && json.readValue(meta.toFile(), CallMeta.class).error() == null) {
                        continue;
                    }
                    int r = repeat;
                    calls.add(() -> {
                        CallMeta result = call(http, endpoint, model, apiKey, input, image, r);
                        System.out.printf("[%d/%d] %s %s r%d: %s%n", done.incrementAndGet(), calls.size(), input.id(),
                                image.level(), r, result.error() != null ? "ERROR " + result.error()
                                        : result.promptTokens() + " prompt tokens, " + result.completionTokens()
                                        + " output tokens, " + result.durationMs() / 1000.0 + " s");
                    });
                }
            }
        }
        System.out.printf("%d calls to make, %d at a time%n", calls.size(), concurrency);
        Semaphore slots = new Semaphore(concurrency);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Runnable call : calls) {
                executor.submit(() -> {
                    slots.acquireUninterruptibly();
                    try {
                        call.run();
                    } finally {
                        slots.release();
                    }
                });
            }
        }
    }

    /**
     * The images sent for one input: each ladder level the page can take without upscaling it or exceeding the
     * server limit, and "orig", the best the server accepts (highest DPI under the limit, or the source itself).
     * Saved under images/ to be looked at.
     */
    List<Prepared> prepare(Input input) throws IOException {
        byte[] bytes = Files.readAllBytes(dir.resolve("inputs").resolve(input.file()));
        List<Prepared> prepared = new ArrayList<>();
        if (input.file().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            try (PDDocument document = Loader.loadPDF(bytes)) {
                PDRectangle box = document.getPage(input.page() - 1).getCropBox();
                int best = bestPdfDpi(box.getWidth(), box.getHeight(), input.nativeDpi());
                PDFRenderer renderer = new PDFRenderer(document);
                for (int dpi : LEVELS) {
                    if (dpi <= best) {
                        prepared.add(encode(String.valueOf(dpi), dpi, renderer.renderImageWithDPI(input.page() - 1, dpi), Integer.MAX_VALUE));
                    }
                }
                prepared.add(encode(ORIGINAL, best, renderer.renderImageWithDPI(input.page() - 1, best), Integer.MAX_VALUE));
            }
        } else {
            BufferedImage image;
            try (DocumentPages pages = new ImageDocumentParser(50_000_000).open(bytes)) {
                // upright (EXIF orientation), RGB, not resized (budget above any photo): as decoded in production
                image = pages.render(input.page() - 1, new PixelBudget(Long.MAX_VALUE));
            }
            int longEdge = Math.max(image.getWidth(), image.getHeight());
            double nativeDpi = input.nativeDpi() != null ? input.nativeDpi() : longEdge / 11.69;
            double pixels = (double) image.getWidth() * image.getHeight();
            for (int dpi : LEVELS) {
                double scale = dpi / nativeDpi;
                if (scale <= 1 && pixels * scale * scale <= SERVER_MAX_PIXELS) {
                    prepared.add(encode(String.valueOf(dpi), dpi, image, (int) Math.floor(longEdge * scale)));
                }
            }
            double scale = Math.min(1.0, Math.sqrt(SERVER_MAX_PIXELS / pixels));
            prepared.add(encode(ORIGINAL, nativeDpi * scale, image, (int) Math.floor(longEdge * scale)));
        }
        prepared.add(production(input, bytes));
        for (Prepared image : prepared) {
            String extension = "image/png".equals(image.mimeType()) ? "png" : "jpg";
            Path file = dir.resolve("images/%s/%s.%s".formatted(input.id(), image.level(), extension));
            Files.createDirectories(file.getParent());
            Files.write(file, image.jpeg());
        }
        return prepared;
    }

    /**
     * Highest whole DPI at which the page, once its sides are rounded down to 32 px, stays under the server limit;
     * never above {@value #MAX_RENDER_DPI} nor above the scan's own resolution.
     */
    static int bestPdfDpi(float widthPt, float heightPt, Double nativeDpi) {
        int limit = nativeDpi != null ? (int) Math.min(MAX_RENDER_DPI, Math.floor(nativeDpi)) : MAX_RENDER_DPI;
        for (int dpi = limit; dpi > 1; dpi--) {
            if ((long) sentSide(widthPt, dpi) * sentSide(heightPt, dpi) <= SERVER_MAX_PIXELS) {
                return dpi;
            }
        }
        return 1;
    }

    /** Pixels of one side after PDFBox rendering (truncated) and rounding down to a multiple of 32. */
    static int sentSide(float points, int dpi) {
        int rendered = (int) (points * dpi / 72f);
        return Math.max(32, rendered / 32 * 32);
    }

    /**
     * Encoding of the T7 ladder: the production preprocessing before T8 (copied here so that the levels stay
     * comparable): resized to maxEdge in one bicubic step, each side rounded down to a multiple of 32, JPEG 0.75.
     */
    private static Prepared encode(String level, double dpi, BufferedImage image, int maxEdge) throws IOException {
        double scale = Math.min(1.0, Math.min((double) maxEdge / image.getWidth(), (double) maxEdge / image.getHeight()));
        int width = Math.max(32, (int) Math.floor(image.getWidth() * scale + 1e-9) / 32 * 32);
        int height = Math.max(32, (int) Math.floor(image.getHeight() * scale + 1e-9) / 32 * 32);
        BufferedImage resized = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = resized.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, width, height);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(image, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (javax.imageio.stream.ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new javax.imageio.IIOImage(resized, null, null), param);
        } finally {
            writer.dispose();
        }
        return new Prepared(level, Math.round(dpi * 10) / 10.0, width, height, out.toByteArray(), "image/jpeg");
    }

    /**
     * The image production sends since T8: page rendered at the budget ({@code -Dzia.spike.prod-pixels}, default
     * 1,000,000) by the parser, padded and encoded as PNG by {@link VisionImagePreprocessor}. Its DPI is the effective
     * resolution of the document (content pixels over the page width, or the photo's native DPI times the shrink).
     */
    private static Prepared production(Input input, byte[] bytes) throws IOException {
        VisionImagePreprocessor preprocessor =
                new VisionImagePreprocessor(Long.getLong("zia.spike.prod-pixels", 1_000_000L));
        boolean pdf = input.file().toLowerCase(Locale.ROOT).endsWith(".pdf");
        DocumentParser parser = pdf ? new PdfDocumentParser() : new ImageDocumentParser(50_000_000);
        try (DocumentPages pages = parser.open(bytes)) {
            int index = input.page() - 1;
            BufferedImage content = pages.render(index, preprocessor.budget());
            double dpi;
            if (pdf) {
                dpi = content.getWidth() / (pages.layout(index).widthPt() / 72.0);
            } else {
                BufferedImage full = pages.render(index, new PixelBudget(Long.MAX_VALUE));
                int longEdge = Math.max(full.getWidth(), full.getHeight());
                double nativeDpi = input.nativeDpi() != null ? input.nativeDpi() : longEdge / 11.69;
                dpi = nativeDpi * content.getWidth() / full.getWidth();
            }
            byte[] png = preprocessor.toPng(content);
            BufferedImage sent = ImageIO.read(new ByteArrayInputStream(png));
            return new Prepared(PRODUCTION, Math.round(dpi * 10) / 10.0, sent.getWidth(), sent.getHeight(), png,
                    "image/png");
        }
    }

    private CallMeta call(HttpClient http, URI endpoint, String model, String apiKey, Input input, Prepared image, int repeat) {
        Map<String, Object> body = Map.of(
                "model", model,
                "max_tokens", MAX_TOKENS,
                "messages", List.of(Map.of("role", "user", "content", List.of(
                        Map.of("type", "text", "text", OCR_PROMPT),
                        Map.of("type", "image_url", "image_url", Map.of(
                                "url", "data:" + image.mimeType() + ";base64," + Base64.getEncoder().encodeToString(image.jpeg())))))));
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMinutes(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (!apiKey.isBlank() && !"none".equals(apiKey)) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        long start = System.nanoTime();
        CallMeta meta;
        String answer = null;
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long durationMs = (System.nanoTime() - start) / 1_000_000;
            if (response.statusCode() != 200) {
                meta = meta(input, image, repeat, response.statusCode(), null, null, null, 0, 0, durationMs,
                        "HTTP " + response.statusCode() + ": " + abbreviate(response.body()));
            } else {
                JsonNode root = json.readTree(response.body());
                JsonNode choice = root.path("choices").path(0);
                JsonNode message = choice.path("message");
                answer = message.path("content").asString("");
                String reasoning = message.path("reasoning_content").asString(message.path("reasoning").asString(""));
                JsonNode usage = root.path("usage");
                meta = meta(input, image, repeat, 200, usage.path("prompt_tokens").asInt(), usage.path("completion_tokens").asInt(),
                        choice.path("finish_reason").asString(""), reasoning.length(), answer.length(), durationMs, null);
            }
        } catch (IOException | RuntimeException exception) {
            meta = meta(input, image, repeat, 0, null, null, null, 0, 0, (System.nanoTime() - start) / 1_000_000,
                    exception.getClass().getSimpleName() + ": " + exception.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", interrupted);
        }
        try {
            Path base = dir.resolve("runs/%s/%s-r%d".formatted(input.id(), image.level(), repeat));
            Files.createDirectories(base.getParent());
            if (answer != null) {
                Files.writeString(base.resolveSibling(base.getFileName() + ".md"), answer);
            }
            json.writerWithDefaultPrettyPrinter().writeValue(base.resolveSibling(base.getFileName() + ".json").toFile(), meta);
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to save the result of " + input.id(), exception);
        }
        return meta;
    }

    private static CallMeta meta(Input input, Prepared image, int repeat, int status, Integer promptTokens,
                                 Integer completionTokens, String finishReason, int reasoningChars, int answerChars,
                                 long durationMs, String error) {
        return new CallMeta(input.id(), input.source(), input.truthPage(), image.level(), image.dpi(), image.width(),
                image.height(), image.jpeg().length, repeat, status, promptTokens, completionTokens, finishReason,
                reasoningChars, answerChars, durationMs, error);
    }

    // ------------------------------------------------------------------ step 3: score

    @Test
    void score() throws IOException {
        Map<String, List<SpikeChart.Item>> truth = new TreeMap<>();
        for (Path file : List.of(dir.resolve("inputs/synthetic/truth.json"), dir.resolve("inputs/real-truth.json"))) {
            if (Files.exists(file)) {
                for (SpikeChart.Item item : json.readValue(file.toFile(), SpikeChart.Item[].class)) {
                    truth.computeIfAbsent(item.page(), page -> new ArrayList<>()).add(item);
                }
            }
        }
        List<CallMeta> metas = new ArrayList<>();
        try (Stream<Path> files = Files.walk(dir.resolve("runs"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                metas.add(json.readValue(file.toFile(), CallMeta.class));
            }
        }
        Path results = dir.resolve("results");
        Files.createDirectories(results);

        StringBuilder calls = new StringBuilder("input,source,truth_page,level,dpi,width,height,jpeg_bytes,repeat,"
                + "http_status,prompt_tokens,expected_image_tokens,residual,completion_tokens,finish_reason,"
                + "reasoning_chars,answer_chars,duration_ms,error\n");
        StringBuilder itemsCsv = new StringBuilder("input,source,truth_page,condition,level,dpi,repeat,item,type,font_pt,em_px,found,cer\n");
        Pivot byCondition = new Pivot();
        Pivot byType = new Pivot();
        Pivot sentences = new Pivot();
        Map<String, int[]> residuals = new TreeMap<>();
        List<Integer> outputTokens = new ArrayList<>();
        int truncated = 0;
        int errors = 0;

        for (CallMeta meta : metas) {
            Integer residual = null;
            if (meta.promptTokens() != null) {
                residual = meta.promptTokens() - expectedImageTokens(meta);
                int[] range = residuals.computeIfAbsent(meta.inputId(), id -> new int[]{Integer.MAX_VALUE, Integer.MIN_VALUE});
                range[0] = Math.min(range[0], residual);
                range[1] = Math.max(range[1], residual);
                outputTokens.add(meta.completionTokens());
            }
            truncated += "length".equals(meta.finishReason()) ? 1 : 0;
            errors += meta.error() != null ? 1 : 0;
            calls.append(csv(meta.inputId(), meta.source(), meta.truthPage(), meta.level(), meta.dpi(), meta.width(),
                    meta.height(), meta.jpegBytes(), meta.repeat(), meta.httpStatus(), meta.promptTokens(),
                    expectedImageTokens(meta), residual, meta.completionTokens(), meta.finishReason(),
                    meta.reasoningChars(), meta.answerChars(), meta.durationMs(), meta.error()));

            Path answerFile = dir.resolve("runs/%s/%s-r%d.md".formatted(meta.inputId(), meta.level(), meta.repeat()));
            if (meta.error() != null || Files.notExists(answerFile)) {
                continue;
            }
            String answer = Files.readString(answerFile);
            for (SpikeChart.Item item : truth.getOrDefault(meta.truthPage(), List.of())) {
                double emPx = item.fontPt() / 72.0 * meta.dpi();
                String group = meta.source() + " / " + item.condition();
                if (SpikeChart.SENTENCE.equals(item.type())) {
                    double cer = SpikeScoring.characterErrorRate(answer, item.text());
                    sentences.add(group, ptLabel(item.fontPt()), meta.level(), cer);
                    itemsCsv.append(csv(meta.inputId(), meta.source(), meta.truthPage(), item.condition(), meta.level(),
                            meta.dpi(), meta.repeat(), item.id(), item.type(), item.fontPt(), round(emPx), "", round(cer)));
                } else {
                    boolean found = SpikeScoring.found(answer, item);
                    byCondition.add(group, ptLabel(item.fontPt()), meta.level(), found ? 1 : 0);
                    if ("synthetic".equals(meta.source()) && List.of("sans", "serif").contains(item.condition())) {
                        // the em-px view is the clean reference: plain synthetic text only
                        byType.add(item.condition(), item.type(), emBucket(emPx), found ? 1 : 0);
                    }
                    itemsCsv.append(csv(meta.inputId(), meta.source(), meta.truthPage(), item.condition(), meta.level(),
                            meta.dpi(), meta.repeat(), item.id(), item.type(), item.fontPt(), round(emPx), found ? 1 : 0, ""));
                }
            }
        }
        Files.writeString(results.resolve("calls.csv"), calls);
        Files.writeString(results.resolve("items.csv"), itemsCsv);

        outputTokens.sort(Comparator.naturalOrder());
        StringBuilder summary = new StringBuilder("# T7 DPI ladder: results\n\n");
        summary.append("%d calls, %d errors, %d cut off by max_tokens (finish_reason=length).%n%n".formatted(metas.size(), errors, truncated));
        summary.append("Output tokens: p50 %d, p95 %d, p99 %d, max %d.%n%n".formatted(
                SpikeScoring.percentile(outputTokens, 50), SpikeScoring.percentile(outputTokens, 95),
                SpikeScoring.percentile(outputTokens, 99), SpikeScoring.percentile(outputTokens, 100)));
        summary.append("## Check: was any image resized by the server?\n\n"
                + "prompt_tokens - (w/32)(h/32) must be the same for every level of an input (prompt text + special tokens). "
                + "A spread means the server changed the image size: those rows are not valid.\n\n"
                + "| input | min residual | max residual |\n|---|---|---|\n");
        residuals.forEach((input, range) -> summary.append("| %s | %d | %d |%s%n".formatted(
                input, range[0], range[1], range[1] - range[0] > 4 ? " ⚠" : "")));
        summary.append("\n## Items read exactly, by font size (rows) and level (columns)\n\n");
        byCondition.appendTo(summary, "font", false);
        summary.append("\n## Plain synthetic text: items read exactly, by type (rows) and pixels per em (columns)\n\n"
                + "The threshold E* is the first column where every type reaches the target.\n\n");
        byType.appendTo(summary, "type", false);
        summary.append("\n## Sentences: mean character error rate, by font size and level\n\n");
        sentences.appendTo(summary, "font", true);
        Files.writeString(results.resolve("summary.md"), summary);
        System.out.printf("Scored %d calls: %s%n", metas.size(), results);
    }

    private static int expectedImageTokens(CallMeta meta) {
        return (meta.width() / 32) * (meta.height() / 32);
    }

    private static String ptLabel(float pt) {
        return "%04.1f pt".formatted(pt);
    }

    /** Pixels per em grouped in 2 px steps, labelled by their lower bound, zero-padded so they sort. */
    static String emBucket(double emPx) {
        int lower = (int) Math.floor(emPx / 2) * 2;
        return "%02d-%02d px".formatted(lower, lower + 2);
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    /** Groups of tables: group → row → column → values; prints the mean of each cell. */
    private static final class Pivot {

        private final Map<String, Map<String, Map<String, List<Double>>>> groups = new TreeMap<>();

        void add(String group, String row, String column, double value) {
            groups.computeIfAbsent(group, g -> new TreeMap<>())
                    .computeIfAbsent(row, r -> new LinkedHashMap<>())
                    .computeIfAbsent(column, c -> new ArrayList<>())
                    .add(value);
        }

        void appendTo(StringBuilder out, String rowTitle, boolean rate) {
            if (groups.isEmpty()) {
                out.append("_No data._\n");
            }
            groups.forEach((group, rows) -> {
                Set<String> columns = new TreeSet<>(Comparator.comparingDouble(DpiLadderSpike::columnOrder).thenComparing(c -> c));
                rows.values().forEach(cells -> columns.addAll(cells.keySet()));
                out.append("**").append(group).append("**\n\n| ").append(rowTitle).append(" |");
                columns.forEach(column -> out.append(' ').append(column).append(" |"));
                out.append("\n|---|").append("---|".repeat(columns.size())).append('\n');
                rows.forEach((row, cells) -> {
                    out.append("| ").append(row).append(" |");
                    for (String column : columns) {
                        List<Double> values = cells.get(column);
                        if (values == null) {
                            out.append("  |");
                        } else {
                            double mean = values.stream().mapToDouble(Double::doubleValue).average().orElse(0);
                            out.append(' ').append(rate ? "%.3f".formatted(mean) : "%.0f %%".formatted(mean * 100))
                                    .append(" (").append(values.size()).append(") |");
                        }
                    }
                    out.append('\n');
                });
                out.append('\n');
            });
        }
    }

    /** Levels sort by DPI with "orig" last; em-px buckets by their lower bound. */
    static double columnOrder(String column) {
        if (ORIGINAL.equals(column)) {
            return Double.MAX_VALUE;
        }
        if (PRODUCTION.equals(column)) {
            return Double.MAX_VALUE / 2;
        }
        String digits = column.replaceAll("^(\\d+).*", "$1");
        return digits.chars().allMatch(Character::isDigit) && !digits.isEmpty() ? Double.parseDouble(digits) : 0;
    }

    // ------------------------------------------------------------------ inputs and helpers

    private List<Input> inputs() throws IOException {
        Set<String> only = filter("zia.spike.inputs");
        List<Input> inputs = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir.resolve("inputs"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".csv")).sorted().toList()) {
                for (String line : Files.readAllLines(file)) {
                    String trimmed = line.strip();
                    if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("id,")) {
                        continue;
                    }
                    String[] f = Arrays.copyOf(trimmed.split(",", -1), 6);
                    Input input = new Input(f[0].strip(), f[1].strip(), f[2].strip(), f[3].strip(),
                            blank(f[4]) ? null : Double.valueOf(f[4].strip()), blank(f[5]) ? 1 : Integer.parseInt(f[5].strip()));
                    if (only.isEmpty() || only.contains(input.id())) {
                        inputs.add(input);
                    }
                }
            }
        }
        return inputs;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static Set<String> filter(String property) {
        String value = System.getProperty(property, "");
        Set<String> values = new TreeSet<>();
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                values.add(part.strip());
            }
        }
        return values;
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set (e.g. set -a; source .env; set +a)");
        }
        return value;
    }

    static String openAiBase(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed.endsWith("/v1") ? trimmed : trimmed + "/v1";
    }

    private static String abbreviate(String text) {
        String flat = text.replaceAll("\\s+", " ");
        return flat.length() > 300 ? flat.substring(0, 300) + "…" : flat;
    }

    private static String csv(Object... values) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            Object value = values[i];
            String text = value == null ? "" : value.toString();
            if (text.contains(",") || text.contains("\"") || text.contains("\n")) {
                text = "\"" + text.replace("\"", "\"\"") + "\"";
            }
            line.append(i == 0 ? "" : ",").append(text);
        }
        return line.append('\n').toString();
    }
}
