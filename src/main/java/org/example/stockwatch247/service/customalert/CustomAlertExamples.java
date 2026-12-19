package org.example.stockwatch247.service.customalert;

import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The example rules users start from (docs/market-screener-plan.md §7), one shared catalog read by the alert builder,
 * the alerts page and the screener. They live in {@code custom-alerts/examples.json}; names and descriptions are the
 * messages {@code js.ca.template.<id>.name} and {@code .text}. Every example is parsed at startup, so a broken one
 * stops the application instead of failing in a user's builder.
 */
@Component
public class CustomAlertExamples {
    static final String RESOURCE = "custom-alerts/examples.json";
    private static final Set<String> TRIGGER_MODES = Set.of("BECOMES_TRUE", "ONCE", "EVERY_CANDLE");

    /**
     * One example. {@code side} is the trade plan a directional example starts with (LONG or SHORT; null: none).
     * {@code screenable} examples are offered as screener presets; {@code kinds} are the condition kinds it uses
     * (VALUE, PATTERN, DIVERGENCE, OUTLOOK, INSIDER, CONGRESS), for the presets' badges.
     */
    public record Example(String id, List<String> intervals, String triggerMode, String side, boolean screenable,
                          List<String> kinds, JsonNode definition) { }

    private final List<Example> examples;

    public CustomAlertExamples(ObjectMapper json, ChartIndicatorCatalog catalog) {
        JsonNode root;
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            root = json.readTree(in);
        } catch (IOException missing) {
            throw new UncheckedIOException("Cannot read " + RESOURCE, missing);
        }
        this.examples = List.copyOf(parse(root, catalog));
    }

    static List<Example> parse(JsonNode root, ChartIndicatorCatalog catalog) {
        if (!root.isArray()) throw new IllegalStateException(RESOURCE + " must be an array");
        List<Example> parsed = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode node : root) {
            String id = node.path("id").asString("");
            if (!id.matches("[a-z0-9]+(-[a-z0-9]+)*") || !ids.add(id)) throw new IllegalStateException("Bad or repeated example id '" + id + "'");
            List<String> intervals = new ArrayList<>();
            for (JsonNode interval : node.path("intervals")) intervals.add(TimeInterval.valueOf(interval.asString()).name());
            if (intervals.isEmpty()) throw new IllegalStateException("Example " + id + " has no interval");
            String triggerMode = node.path("triggerMode").asString("");
            if (!TRIGGER_MODES.contains(triggerMode)) throw new IllegalStateException("Example " + id + " has trigger mode " + triggerMode);
            String side = node.path("side").isNull() || node.path("side").isMissingNode() ? null : node.path("side").asString();
            if (side != null && !Set.of("LONG", "SHORT").contains(side)) throw new IllegalStateException("Example " + id + " has side " + side);
            JsonNode definition = node.path("definition");
            Set<String> kinds = new TreeSet<>();
            for (String interval : intervals) {
                try {
                    CustomAlertDefinition.parse(definition, catalog, TimeInterval.valueOf(interval));
                } catch (RuntimeException invalid) {
                    throw new IllegalStateException("Example " + id + " is not a valid " + interval + " rule: " + invalid.getMessage(), invalid);
                }
            }
            for (JsonNode group : definition.path("groups")) {
                for (JsonNode condition : group.path("conditions")) kinds.add(condition.path("kind").asString());
            }
            parsed.add(new Example(id, List.copyOf(intervals), triggerMode, side, node.path("screenable").asBoolean(false),
                    List.copyOf(kinds), definition.deepCopy()));
        }
        return parsed;
    }

    /** Every example, in the order the builder lists them. */
    public List<Example> all() {
        return examples;
    }

    public Optional<Example> find(String id) {
        return examples.stream().filter(example -> example.id().equals(id)).findFirst();
    }

    /** The examples a screen can run, offered as screener presets. */
    public List<Example> screenable() {
        return examples.stream().filter(Example::screenable).toList();
    }
}
