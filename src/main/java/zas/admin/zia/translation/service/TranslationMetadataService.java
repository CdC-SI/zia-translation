package zas.admin.zia.translation.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import zas.admin.zia.translation.service.dto.TranslationMetadata;
import zas.admin.zia.translation.service.language.TargetLanguageResolver;
import zas.admin.zia.translation.service.llm.TextTranslationService;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Metadata of a {@code /plain-text} translation ({@code verbose=true}): model, prompt and target language.
 * <p>
 * The model is configured under a generic alias ({@code ZIA_LLM_MODEL}, e.g. {@code llm-inference}), and on
 * OpenShift AI vLLM's {@code root} is the mount path ({@code /mnt/models}). The deployment serves the model under its
 * alias and its real name, so the real name is the other {@code /v1/models} entry with the alias's {@code root}.
 * Without one, or when the call fails, the configured name is returned. Cached for 10 minutes.
 */
@Service
public class TranslationMetadataService {

    private static final Logger log = LoggerFactory.getLogger(TranslationMetadataService.class);
    private static final Duration CACHE = Duration.ofMinutes(10);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final RestClient restClient;
    private final String configuredModel;
    private final TextTranslationService textTranslationService;
    private final TargetLanguageResolver targetLanguageResolver;

    private String cachedModel;
    private long cachedUntil;

    @Autowired
    public TranslationMetadataService(@Value("${zia.internal.llm.base-url}") String baseUrl,
                                      @Value("${zia.internal.llm.model}") String configuredModel,
                                      @Value("${zia.internal.api-key}") String apiKey,
                                      TextTranslationService textTranslationService,
                                      TargetLanguageResolver targetLanguageResolver) {
        this(RestClient.builder().requestFactory(timeouts()), baseUrl, configuredModel, apiKey, textTranslationService,
                targetLanguageResolver);
    }

    TranslationMetadataService(RestClient.Builder builder, String baseUrl, String configuredModel, String apiKey,
                               TextTranslationService textTranslationService,
                               TargetLanguageResolver targetLanguageResolver) {
        this.restClient = builder
                .baseUrl(AiClientConfiguration.toOpenAiSdkBaseUrl(baseUrl))
                .defaultHeaders(headers -> {
                    if (apiKey != null && !apiKey.isBlank() && !"none".equals(apiKey)) {
                        headers.setBearerAuth(apiKey);
                    }
                })
                .build();
        this.configuredModel = configuredModel;
        this.textTranslationService = textTranslationService;
        this.targetLanguageResolver = targetLanguageResolver;
    }

    /** @param withAcronymTool the prompt variant that produced the translation */
    public TranslationMetadata plainText(String targetLanguage, boolean withAcronymTool) {
        return new TranslationMetadata(modelName(), TextTranslationService.PLAIN_TEXT_PROMPT_NAME,
                textTranslationService.plainTextPromptVersion(withAcronymTool),
                targetLanguageResolver.resolve(targetLanguage).code());
    }

    synchronized String modelName() {
        if (cachedModel == null || System.nanoTime() - cachedUntil > 0) {
            cachedModel = fetchModelName();
            cachedUntil = System.nanoTime() + CACHE.toNanos();
        }
        return cachedModel;
    }

    private String fetchModelName() {
        try {
            Models models = restClient.get().uri("/models").retrieve().body(Models.class);
            List<Model> served = models != null && models.data() != null ? models.data() : List.of();
            String root = served.stream()
                    .filter(model -> configuredModel.equals(model.id()))
                    .map(Model::root)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            return served.stream()
                    .filter(model -> root != null && root.equals(model.root()) && !configuredModel.equals(model.id()))
                    .map(Model::id)
                    .findFirst()
                    .orElseGet(() -> {
                        log.warn("No real model name next to '{}' in /v1/models: the configured name is reported", configuredModel);
                        return configuredModel;
                    });
        } catch (RestClientException exception) {
            log.warn("Model list unavailable ({}): the configured name '{}' is reported", exception.getMessage(), configuredModel);
            return configuredModel;
        }
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(TIMEOUT);
        factory.setReadTimeout(TIMEOUT);
        return factory;
    }

    record Models(List<Model> data) {
    }

    record Model(String id, String root) {
    }
}
