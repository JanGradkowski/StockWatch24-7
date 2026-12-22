package org.example.stockwatch247.assistant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Google's Gemini API ({@code models/{model}:generateContent}). The key travels in the {@code x-goog-api-key}
 * header, never in the URL, so it stays out of proxy and access logs.
 *
 * <p>Gemini 3.6 Flash and newer ignore sampling settings (temperature, top-p), so none are sent; how much the model
 * thinks is set with {@code thinkingLevel} instead. Thought parts are skipped when the answer is read.</p>
 *
 * <p>Quotas are counted per model, and so is load: when Google turns questions to one model away, another often answers
 * in a second. So the question goes from model to model until one answers or the time for an answer runs out. "High
 * demand" (503) usually passes within seconds, so after a round in which a model said so, the models are asked again
 * after a short, growing pause. A model that connects but stays silent is given up after the attempt timeout and not
 * asked again for this question. One that was overloaded or silent is asked last for a while, so the next question
 * does not wait for it first. A model out of quota rests (as long as Google says, or until its daily reset at midnight
 * Pacific time) and is not asked at all.</p>
 */
@Component
public class GeminiAssistantModel implements AssistantModel {
    private static final Logger log = LoggerFactory.getLogger(GeminiAssistantModel.class);
    private static final Set<String> THINKING_LEVELS = Set.of("LOW", "MEDIUM", "HIGH");
    private static final ZoneId QUOTA_ZONE = ZoneId.of("America/Los_Angeles");
    /** The models are asked at most this many times over; Google recommends a few retries with growing pauses. */
    static final int ROUNDS = 4;
    /** How long an overloaded or silent model is asked last. */
    static final Duration ASKED_LAST = Duration.ofMinutes(15);
    private static final Pattern RETRY_DELAY = Pattern.compile("\"retryDelay\"\\s*:\\s*\"(\\d{1,5})");

    private final RestTemplate http;
    private final ObjectMapper json;
    private final String baseUrl;
    private final String apiKey;
    private final List<String> models;
    private final String thinkingLevel;
    private final int maxOutputTokens;
    /** Time for one answer, over all models and tries. */
    private final Duration budget;
    /** How long one model may stay silent. */
    private final Duration attemptTimeout;
    private final Duration retryDelay;
    private final Clock clock;
    /** Models out of quota, and until when; {@code daily} marks a used-up daily quota. */
    private final Map<String, Rest> resting = new ConcurrentHashMap<>();

    /** Models that were overloaded or silent, and until when they are asked last. */
    private final Map<String, Instant> struggling = new ConcurrentHashMap<>();

    private record Rest(Instant until, boolean daily) { }

    @Autowired
    public GeminiAssistantModel(ObjectMapper json,
                                @Value("${assistant.gemini.base-url:https://generativelanguage.googleapis.com/v1beta}") String baseUrl,
                                @Value("${assistant.gemini.api-key:}") String apiKey,
                                @Value("${assistant.gemini.model:}") String model,
                                @Value("${assistant.gemini.fallback-models:}") String fallbackModels,
                                @Value("${assistant.gemini.thinking-level:LOW}") String thinkingLevel,
                                @Value("${assistant.gemini.max-output-tokens:4096}") int maxOutputTokens,
                                @Value("${assistant.timeout-seconds:50}") long timeoutSeconds,
                                @Value("${assistant.attempt-timeout-seconds:15}") long attemptTimeoutSeconds) {
        this(restTemplate(attemptSeconds(timeoutSeconds, attemptTimeoutSeconds)), json, baseUrl, apiKey, model, fallbackModels,
                thinkingLevel, maxOutputTokens, Duration.ofSeconds(budgetSeconds(timeoutSeconds)),
                Duration.ofSeconds(attemptSeconds(timeoutSeconds, attemptTimeoutSeconds)), Duration.ofSeconds(1), Clock.systemUTC());
    }

    GeminiAssistantModel(RestTemplate http, ObjectMapper json, String baseUrl, String apiKey, String model, String fallbackModels,
                         String thinkingLevel, int maxOutputTokens, Duration budget, Duration attemptTimeout, Duration retryDelay,
                         Clock clock) {
        this.http = http;
        this.json = json;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        Set<String> names = new LinkedHashSet<>();
        names.add(model == null ? "" : model.trim());
        for (String fallback : (fallbackModels == null ? "" : fallbackModels).split(",")) {
            if (validName(fallback.trim())) names.add(fallback.trim());
        }
        this.models = List.copyOf(names);
        String level = thinkingLevel == null ? "" : thinkingLevel.trim().toUpperCase(Locale.ROOT);
        this.thinkingLevel = THINKING_LEVELS.contains(level) ? level : null;
        this.maxOutputTokens = Math.clamp(maxOutputTokens, 256, 65_536);
        this.budget = budget;
        this.attemptTimeout = attemptTimeout;
        this.retryDelay = retryDelay;
        this.clock = clock;
    }

    private static long budgetSeconds(long timeoutSeconds) {
        return Math.clamp(timeoutSeconds, 5, 120);
    }

    /** One model never gets more than the whole time for an answer. */
    private static long attemptSeconds(long timeoutSeconds, long attemptTimeoutSeconds) {
        return Math.clamp(attemptTimeoutSeconds, 5, budgetSeconds(timeoutSeconds));
    }

    private static RestTemplate restTemplate(long readTimeoutSeconds) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(readTimeoutSeconds));
        return new RestTemplate(factory);
    }

    private static boolean validName(String model) {
        return model.matches("[A-Za-z0-9._-]{1,80}");
    }

    @Override
    public boolean configured() {
        return !apiKey.isEmpty() && validName(models.getFirst());
    }

    /**
     * Why one model did not answer. SLOW: connected, but no answer before the timeout. UNKNOWN: Google has no model of
     * this name (any more). REFUSED is a problem with the request itself or the key, which another model would share.
     */
    private enum Failure { OVERLOADED, SLOW, UNREACHABLE, QUOTA, UNKNOWN, REFUSED }

    private static final class Attempt extends RuntimeException {
        final Failure failure;

        Attempt(Failure failure, String reason, Throwable cause) {
            super(reason, cause, false, false);
            this.failure = failure;
        }
    }

    @Override
    public Reply generate(Request request) {
        if (!configured()) throw new UnavailableException("Gemini is not configured", false, null);
        String body = json.writeValueAsString(body(request));
        // A try may take the whole attempt timeout, so none starts later than this.
        Instant lastStart = clock.instant().plus(budget).minus(attemptTimeout);
        Set<String> givenUp = new HashSet<>();
        boolean busy = false;
        Attempt last = null;
        asking:
        for (int round = 0; round < ROUNDS; round++) {
            if (round > 0) pause(round);
            boolean overloaded = false;
            for (String model : strugglingLast()) {
                if (givenUp.contains(model)) continue;
                if (resting(model) != null) {
                    busy = true;
                    continue;
                }
                if (last != null && clock.instant().isAfter(lastStart)) break asking;
                try {
                    Reply reply = reply(model, call(model, body));
                    struggling.remove(model);
                    return reply;
                } catch (Attempt failed) {
                    last = failed;
                    switch (failed.failure) {
                        case REFUSED -> throw new UnavailableException(failed.getMessage(), false, failed);
                        case QUOTA -> busy = true;
                        case OVERLOADED -> {
                            busy = true;
                            overloaded = true;
                            struggling.put(model, clock.instant().plus(ASKED_LAST));
                        }
                        case SLOW -> {
                            busy = true;
                            givenUp.add(model);
                            struggling.put(model, clock.instant().plus(ASKED_LAST));
                        }
                        case UNREACHABLE, UNKNOWN -> givenUp.add(model);
                    }
                }
            }
            if (!overloaded) break;
        }
        boolean daily = models.stream().map(this::resting).allMatch(rest -> rest != null && rest.daily());
        throw new UnavailableException(last == null ? "Every Gemini model is resting" : last.getMessage(), busy, daily, last);
    }

    /** The models in their configured order, those that were overloaded or silent a moment ago at the end. */
    private List<String> strugglingLast() {
        Instant now = clock.instant();
        return models.stream().sorted(Comparator.comparing(model -> struggling.getOrDefault(model, now).isAfter(now))).toList();
    }

    /** The model's rest if it is out of quota now, otherwise null. */
    private Rest resting(String model) {
        Rest rest = resting.get(model);
        return rest != null && rest.until().isAfter(clock.instant()) ? rest : null;
    }

    private String call(String model, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-goog-api-key", apiKey);
        String url = baseUrl + "/models/" + model + ":generateContent";
        try {
            ResponseEntity<String> response = http.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
            return response.getBody() == null ? "{}" : response.getBody();
        } catch (HttpStatusCodeException failure) {
            int status = failure.getStatusCode().value();
            String detail = failure.getResponseBodyAsString();
            // The body explains a refused request; it never contains the key, which is only sent in a header.
            // A quota refusal names the limit it met only after some 400 characters, hence the length.
            log.warn("Gemini {} answered {}: {}", model, status, abbreviate(detail, 1_500));
            if (status == 429) {
                boolean daily = detail.toLowerCase(Locale.ROOT).replace(" ", "").contains("perday");
                Instant until = daily ? clock.instant().atZone(QUOTA_ZONE).toLocalDate().plusDays(1).atStartOfDay(QUOTA_ZONE).toInstant()
                        : clock.instant().plus(retryDelay(detail));
                resting.put(model, new Rest(until, daily));
                throw new Attempt(Failure.QUOTA, "Gemini " + model + " is out of quota", failure);
            }
            Failure kind = status >= 500 ? Failure.OVERLOADED : status == 404 ? Failure.UNKNOWN : Failure.REFUSED;
            throw new Attempt(kind, "Gemini " + model + " answered " + status, failure);
        } catch (RestClientException failure) {
            if (answerTimedOut(failure)) {
                log.warn("Gemini {} did not answer before the timeout, so it counts as busy: {}", model, failure.getMessage());
                throw new Attempt(Failure.SLOW, "Gemini " + model + " did not answer in time", failure);
            }
            log.warn("Gemini {} could not be reached: {}", model, failure.getMessage());
            throw new Attempt(Failure.UNREACHABLE, "Gemini " + model + " could not be reached", failure);
        }
    }

    /** The read timeout ended the wait: connected, but no answer in time. A connect timeout means Google was not reached. */
    private static boolean answerTimedOut(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException timeout) {
                String message = timeout.getMessage() == null ? "" : timeout.getMessage().toLowerCase(Locale.ROOT);
                return !message.contains("connect");
            }
        }
        return false;
    }

    /** How long Google asks to wait after a per-minute limit; a minute when it does not say. */
    private static Duration retryDelay(String detail) {
        Matcher delay = RETRY_DELAY.matcher(detail);
        return Duration.ofSeconds(delay.find() ? Math.clamp(Long.parseLong(delay.group(1)) + 1, 1, 3_600) : 60);
    }

    /** 1, 2, then 4 times the retry delay, and up to half as much again so that waiting questions spread out. */
    private void pause(int round) {
        long millis = retryDelay.toMillis() << (round - 1);
        try {
            Thread.sleep(millis + ThreadLocalRandom.current().nextLong(millis / 2 + 1));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    ObjectNode body(Request request) {
        ObjectNode body = json.createObjectNode();
        body.putObject("systemInstruction").putArray("parts").addObject().put("text", request.system());
        ArrayNode contents = body.putArray("contents");
        for (Turn turn : request.turns()) {
            ObjectNode content = contents.addObject();
            content.put("role", "model".equals(turn.role()) ? "model" : "user");
            content.putArray("parts").addObject().put("text", turn.text());
        }
        ObjectNode config = body.putObject("generationConfig");
        config.put("maxOutputTokens", maxOutputTokens);
        if (thinkingLevel != null) config.putObject("thinkingConfig").put("thinkingLevel", thinkingLevel);
        if (request.schema() != null) {
            config.put("responseMimeType", "application/json");
            config.set("responseJsonSchema", json.valueToTree(request.schema()));
        }
        return body;
    }

    Reply reply(String model, String responseBody) {
        JsonNode body = json.readTree(responseBody);
        JsonNode candidate = body.path("candidates").path(0);
        StringBuilder text = new StringBuilder();
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (part.path("thought").asBoolean(false)) continue;
            text.append(part.path("text").asString(""));
        }
        JsonNode usage = body.path("usageMetadata");
        Usage counts = new Usage(usage.path("promptTokenCount").asInt(0), usage.path("cachedContentTokenCount").asInt(0),
                usage.path("candidatesTokenCount").asInt(0), usage.path("thoughtsTokenCount").asInt(0));
        if (text.isEmpty()) {
            String reason = candidate.path("finishReason").asString(body.path("promptFeedback").path("blockReason").asString("EMPTY"));
            log.warn("Gemini {} returned no answer (finish reason {})", model, reason);
            throw new UnavailableException("Gemini returned no answer: " + reason, false, null);
        }
        if ("MAX_TOKENS".equals(candidate.path("finishReason").asString(""))) {
            log.warn("Gemini {} stopped at the output limit of {} tokens", model, maxOutputTokens);
        }
        return new Reply(text.toString(), counts, model);
    }

    private static String abbreviate(String text, int length) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ");
        return flat.length() <= length ? flat : flat.substring(0, length) + "…";
    }
}
