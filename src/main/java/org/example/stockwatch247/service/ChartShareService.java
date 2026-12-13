package org.example.stockwatch247.service;

import org.example.stockwatch247.controller.CandleResponse;
import org.example.stockwatch247.i18n.ServerMessages;
import org.example.stockwatch247.model.Candle;
import org.example.stockwatch247.model.StockAsset;
import org.example.stockwatch247.repository.CandleRepository;
import org.example.stockwatch247.repository.StockAssetRepository;
import org.example.stockwatch247.security.SecurityInputValidator;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchRequest;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorBatchView;
import org.example.stockwatch247.service.ChartTechnicalIndicatorService.IndicatorConfiguration;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition.InputKind;
import org.example.stockwatch247.service.chartindicator.IndicatorDefinition.InputSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Shared charts (docs/charting-multichart-replay-sharing-plan.md §3, §4.3, §4.4, §7): a read-only copy of the
 * owner's chart for signed-in users with the link, frozen at the day before it was shared.
 * <ul>
 *   <li>The snapshot is built on the server from the owner's stored layout and the drawings they picked, so a share
 *   holds nothing else of theirs (no alerts, overlays, watchlists, other drawings or ids).</li>
 *   <li>The link's token is 32 random bytes; only its SHA-256 is stored, and it is returned once, at creation.</li>
 *   <li>Every symbol in a share (each chart, each Compare input) must be US-listed, at creation and at every view.</li>
 *   <li>Viewers read stored candles only, cut at the share day, so a view never asks a market-data provider.</li>
 * </ul>
 */
@Service
public class ChartShareService {
    private static final Logger log = LoggerFactory.getLogger(ChartShareService.class);

    static final Set<Integer> EXPIRY_DAYS = Set.of(1, 7, 30, 90, 365);
    static final int MAX_ACTIVE_SHARES = 100;
    static final int MAX_DRAWINGS = 200;
    static final int MAX_SNAPSHOT_CHARS = 262_144;
    static final int MAX_TITLE = 120;
    static final int MAX_NOTE = 1_000;
    static final int MAX_BYLINE = 60;
    static final int MAX_INDICATORS = 30;
    /** Candles a viewer gets before the first visible bar, and at most in all. */
    static final int CONTEXT_BARS = 500;
    static final int MAX_WINDOW_BARS = 2_000;
    static final int DEFAULT_WINDOW_BARS = 1_000;
    static final Duration RETENTION = Duration.ofDays(90);
    private static final Map<String, Integer> KINDS = Map.of("1", 1, "2h", 2, "2v", 2, "dwm", 3, "1+2", 3, "2x2", 4);
    private static final Set<String> SCOPES = Set.of("stock", "stock.slot2", "stock.slot3", "stock.slot4");
    private static final Set<String> LINKS = Set.of("symbol", "interval", "crosshair", "time");
    /** The layout settings a shared chart shows; the rest of a layout (panel widths, overlays) stays private. */
    private static final List<String> CHART_SETTINGS = List.of("chartType", "scale", "volume", "splits", "priceOnly");
    private static final List<String> RESERVED_BYLINE_WORDS =
            List.of("stockwatch", "support", "admin", "administrator", "pomoc", "wsparcie");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern DRAWING_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ChartStateService state;
    private final UsListings listings;
    private final StockAssetRepository assets;
    private final CandleRepository candles;
    private final ChartTechnicalIndicatorService indicators;
    private final CandleCompletionService completion;
    private final SecureRandom random = new SecureRandom();

    public ChartShareService(JdbcTemplate db, ObjectMapper json, ChartStateService state, UsListings listings,
                             StockAssetRepository assets, CandleRepository candles,
                             ChartTechnicalIndicatorService indicators, CandleCompletionService completion) {
        this.db = db;
        this.json = json;
        this.state = state;
        this.listings = listings;
        this.assets = assets;
        this.candles = candles;
        this.indicators = indicators;
        this.completion = completion;
    }

    public record VisibleRange(Long from, Long to) { }

    /** One chart of the share: the layout scope it was saved under and the drawings the owner picked. */
    public record SlotRequest(String scope, String symbol, String interval, VisibleRange visibleRange, List<String> drawingIds) { }

    public record CreateRequest(Integer expiresInDays, String title, String note, String byline, String kind,
                                Map<String, Object> links, List<SlotRequest> slots) { }

    /** {@code url} carries the token in its fragment; it is shown once, here. */
    public record Created(UUID id, String url, Instant expiresAt, LocalDate asOf) { }

    public record Listed(UUID id, String title, String symbol, LocalDate asOf, Instant createdAt, Instant expiresAt,
                         Instant revokedAt, int viewCount, Instant lastViewedAt) { }

    /** A missing field stays as it is; an empty title or note is removed. */
    public record UpdateRequest(String title, String note, Integer expiresInDays) { }

    /** A share a viewer may open: found by its token, not revoked or expired, its owner still active. */
    public record Shared(UUID id, LocalDate asOf, Instant expiresAt, String title, JsonNode snapshot) {
        public int slotCount() { return snapshot.path("slots").size(); }
    }

    /** What a viewer sees: no owner id, name or email, and no drawing ids of the owner's. */
    public record SharedView(String title, String note, String byline, String kind, JsonNode links, LocalDate asOf,
                             Instant expiresAt, JsonNode slots) { }

    public record CandleWindow(String symbol, String interval, LocalDate asOf, List<CandleResponse> candles) { }

    public record Copied(int drawings, List<String> templates) { }

    // ------------------------------------------------------------------ owner

    @Transactional
    public Created create(long ownerId, CreateRequest request) {
        if (request == null) throw new IllegalArgumentException("A share request is required.");
        int days = requireExpiry(request.expiresInDays());
        String title = plainText(request.title(), MAX_TITLE, false);
        String note = plainText(request.note(), MAX_NOTE, true);
        String byline = byline(request.byline());
        String kind = request.kind() == null ? "1" : request.kind();
        Integer charts = KINDS.get(kind);
        List<SlotRequest> slots = request.slots();
        if (charts == null || slots == null || slots.size() != charts || slots.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("A shared chart has one to four charts.");
        }
        int drawingCount = slots.stream().mapToInt(slot -> slot.drawingIds() == null ? 0 : slot.drawingIds().size()).sum();
        if (drawingCount > MAX_DRAWINGS) throw new UserInputException("A shared chart can have at most 200 drawings.");

        ObjectNode snapshot = json.createObjectNode();
        snapshot.put("version", 1);
        snapshot.put("kind", kind);
        if (note != null) snapshot.put("note", note);
        if (byline != null) snapshot.put("byline", byline);
        snapshot.set("links", links(request.links()));
        ArrayNode slotNodes = snapshot.putArray("slots");
        Set<String> scopes = new HashSet<>();
        for (SlotRequest slot : slots) {
            if (slot.scope() == null || !SCOPES.contains(slot.scope()) || !scopes.add(slot.scope())) {
                throw new IllegalArgumentException("Invalid layout scope.");
            }
            slotNodes.add(slot(ownerId, slot));
        }
        String payload = json.writeValueAsString(snapshot);
        if (payload.length() > MAX_SNAPSHOT_CHARS) throw new UserInputException("This chart is too large to share.");

        Integer active = db.queryForObject("select count(*) from chart_shares where owner_id=? and revoked_at is null "
                + "and expires_at > current_timestamp", Integer.class, ownerId);
        if (active != null && active >= MAX_ACTIVE_SHARES) {
            throw new ConflictException("You have too many active links. Turn one off first.");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        UUID id = UUID.randomUUID();
        Instant expiresAt = Instant.now().plus(Duration.ofDays(days));
        LocalDate asOf = asOf();
        db.update("insert into chart_shares (id, token_hash, owner_id, symbol, title, snapshot, as_of, expires_at) "
                        + "values (?,?,?,?,?,?,?,?)", id, hash(token), ownerId, slots.getFirst().symbol().strip().toUpperCase(Locale.ROOT),
                title, payload, asOf, Timestamp.from(expiresAt));
        return new Created(id, "/shared-chart#" + token, expiresAt, asOf);
    }

    /** Frozen at yesterday: every candle up to the end of it is complete. */
    LocalDate asOf() {
        return completion.today().minusDays(1);
    }

    private ObjectNode slot(long ownerId, SlotRequest slot) {
        String symbol = listings.requireUsListed(SecurityInputValidator.requireMarketSymbol(slot.symbol()));
        String interval = SecurityInputValidator.requireChartInterval(slot.interval());
        ObjectNode node = json.createObjectNode();
        node.put("symbol", symbol);
        node.put("interval", interval);
        node.put("currency", assets.findByTickerSymbolIgnoreCase(symbol).map(StockAsset::getCurrency).orElse("USD"));

        ChartStateService.StoredLayout layout = state.layout(ownerId, slot.scope());
        JsonNode saved = layout == null ? json.createObjectNode() : layout.payload();
        JsonNode extras = saved.path("extras");
        for (String key : CHART_SETTINGS) {
            if (extras.has(key)) node.set(key, extras.get(key).deepCopy());
        }
        node.set("paneHeights", saved.path("paneHeights").isObject() ? saved.get("paneHeights").deepCopy() : json.createObjectNode());
        ArrayNode configs = node.putArray("indicators");
        for (JsonNode config : saved.path("indicators")) {
            if (configs.size() >= MAX_INDICATORS) break;
            IndicatorDefinition definition = config.isObject() ? definition(config.path("type").asString("")) : null;
            if (definition == null) continue;
            for (String compared : symbolInputs(definition, config)) listings.requireUsListed(compared);
            configs.add(config.deepCopy());
        }

        Set<String> picked = new LinkedHashSet<>();
        for (String id : slot.drawingIds() == null ? List.<String>of() : slot.drawingIds()) {
            if (id == null || !DRAWING_ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid drawing id.");
            picked.add(id);
        }
        ArrayNode drawings = node.putArray("drawings");
        if (!picked.isEmpty()) {
            for (ChartStateService.StoredDrawing drawing : state.drawings(ownerId, symbol)) {
                if (!picked.contains(drawing.id()) || !drawing.payload().isObject()) continue;
                // The owner's drawing ids stay private: the share holds its own, and a copy gets new ones again.
                ObjectNode copy = ((ObjectNode) drawing.payload()).deepCopy();
                copy.put("id", UUID.randomUUID().toString());
                drawings.add(copy);
            }
        }
        VisibleRange range = slot.visibleRange();
        if (range != null && range.from() != null && range.to() != null) {
            if (range.from() <= 0 || range.to() <= range.from()) throw new IllegalArgumentException("Invalid visible range.");
            ObjectNode visible = node.putObject("visibleRange");
            visible.put("from", range.from());
            visible.put("to", range.to());
        }
        return node;
    }

    public List<Listed> list(long ownerId) {
        return db.query("select id, title, symbol, as_of, created_at, expires_at, revoked_at, view_count, last_viewed_at "
                        + "from chart_shares where owner_id=? order by created_at desc limit 500",
                (row, index) -> new Listed(row.getObject(1, UUID.class), row.getString(2), row.getString(3),
                        row.getObject(4, LocalDate.class), instant(row.getTimestamp(5)), instant(row.getTimestamp(6)),
                        instant(row.getTimestamp(7)), row.getInt(8), instant(row.getTimestamp(9))), ownerId);
    }

    /** Changes the title, note or expiry of one of the owner's links that is still on; another account's id is "not found". */
    @Transactional
    public Listed update(long ownerId, UUID id, UpdateRequest request) {
        if (request == null) throw new IllegalArgumentException("A share update is required.");
        List<String> snapshots = db.queryForList("select snapshot from chart_shares where id=? and owner_id=? "
                + "and revoked_at is null for update", String.class, id, ownerId);
        if (snapshots.isEmpty()) throw new NotFoundException();
        if (request.title() != null) {
            db.update("update chart_shares set title=? where id=?", plainText(request.title(), MAX_TITLE, false), id);
        }
        if (request.note() != null) {
            ObjectNode snapshot = (ObjectNode) parse(snapshots.getFirst());
            String note = plainText(request.note(), MAX_NOTE, true);
            if (note == null) snapshot.remove("note"); else snapshot.put("note", note);
            db.update("update chart_shares set snapshot=? where id=?", json.writeValueAsString(snapshot), id);
        }
        if (request.expiresInDays() != null) {
            int days = requireExpiry(request.expiresInDays());
            db.update("update chart_shares set expires_at=? where id=?", Timestamp.from(Instant.now().plus(Duration.ofDays(days))), id);
        }
        return list(ownerId).stream().filter(share -> share.id().equals(id)).findFirst().orElseThrow(NotFoundException::new);
    }

    /** Turns one of the owner's links off (again: nothing changes); another account's id is "not found". */
    public void revoke(long ownerId, UUID id) {
        int updated = db.update("update chart_shares set revoked_at=coalesce(revoked_at, current_timestamp) where id=? and owner_id=?",
                id, ownerId);
        if (updated == 0) throw new NotFoundException();
    }

    public int revokeAll(long ownerId) {
        return db.update("update chart_shares set revoked_at=current_timestamp where owner_id=? and revoked_at is null", ownerId);
    }

    /** Links turned off or expired more than 90 days ago are deleted; running it again changes nothing. */
    @Scheduled(cron = "${charts.sharing.cleanup-cron:0 40 3 * * *}")
    public int removeOldShares() {
        Timestamp before = Timestamp.from(Instant.now().minus(RETENTION));
        int removed = db.update("delete from chart_shares where revoked_at < ? or expires_at < ?", before, before);
        if (removed > 0) log.info("Removed {} shared chart links that ended more than 90 days ago", removed);
        return removed;
    }

    // ------------------------------------------------------------------ viewer

    /**
     * The share behind a token, or empty when there is none, it is turned off or expired, its owner has asked to
     * delete the account, or one of its symbols is no longer US-listed. All of these look the same to a viewer.
     */
    public Optional<Shared> find(String token) {
        if (token == null || !TOKEN.matcher(token).matches()) return Optional.empty();
        List<Shared> rows = db.query("select s.id, s.as_of, s.expires_at, s.title, s.snapshot from chart_shares s "
                        + "join users u on u.id = s.owner_id where s.token_hash=? and s.revoked_at is null "
                        + "and s.expires_at > current_timestamp and u.deletion_requested_at is null",
                (row, index) -> new Shared(row.getObject(1, UUID.class), row.getObject(2, LocalDate.class),
                        instant(row.getTimestamp(3)), row.getString(4), parse(row.getString(5))), hash(token));
        if (rows.isEmpty()) return Optional.empty();
        Shared share = rows.getFirst();
        for (String symbol : symbols(share.snapshot())) {
            if (!listings.isUsListed(symbol)) return Optional.empty();
        }
        return Optional.of(share);
    }

    public SharedView view(Shared share) {
        JsonNode snapshot = share.snapshot();
        return new SharedView(share.title(), text(snapshot, "note"), text(snapshot, "byline"),
                snapshot.path("kind").asString("1"), snapshot.path("links"), share.asOf(), share.expiresAt(),
                snapshot.path("slots"));
    }

    /**
     * Stored candles of one chart, cut at the share day: from 500 bars before the first bar the owner saw (or the
     * last 1,000 bars), at most 2,000. Never more history than that, and never a provider request.
     */
    public CandleWindow candles(Shared share, int slotIndex) {
        JsonNode slot = slot(share, slotIndex);
        String symbol = slot.path("symbol").asString();
        String interval = slot.path("interval").asString();
        return new CandleWindow(symbol, interval, share.asOf(),
                window(share, slot).stream().map(CandleResponse::from).toList());
    }

    private List<Candle> window(Shared share, JsonNode slot) {
        String symbol = slot.path("symbol").asString();
        String interval = slot.path("interval").asString();
        long cutoff = CandleCompletionService.asOfCutoff(interval, share.asOf());
        JsonNode from = slot.path("visibleRange").path("from");
        Long visibleFrom = from.isNumber() ? from.asLong() : null;
        List<Candle> newest = candles.findBySymbolAndTimeIntervalAndTimestampLessThanOrderByTimestampDesc(symbol, interval,
                cutoff, PageRequest.of(0, visibleFrom == null ? DEFAULT_WINDOW_BARS : MAX_WINDOW_BARS));
        long start = Long.MIN_VALUE;
        if (visibleFrom != null) {
            List<Candle> context = candles.findBySymbolAndTimeIntervalAndTimestampLessThanOrderByTimestampDesc(symbol,
                    interval, Math.min(visibleFrom, cutoff), PageRequest.of(0, CONTEXT_BARS));
            start = context.isEmpty() ? visibleFrom : context.getLast().getTimestamp();
        }
        List<Candle> window = new ArrayList<>();
        for (int index = newest.size() - 1; index >= 0; index--) {
            Candle candle = newest.get(index);
            if (candle.getTimestamp() != null && candle.getTimestamp() >= start && candle.getTimestamp() < cutoff) window.add(candle);
        }
        return window;
    }

    /** The chart's indicators from the owner's settings, over the candle window; the viewer sends no settings. */
    public IndicatorBatchView indicators(Shared share, int slotIndex) {
        JsonNode slot = slot(share, slotIndex);
        String symbol = slot.path("symbol").asString();
        String interval = slot.path("interval").asString();
        List<Candle> window = window(share, slot);
        List<IndicatorConfiguration> configs = new ArrayList<>();
        for (JsonNode config : slot.path("indicators")) {
            IndicatorDefinition definition = definition(config.path("type").asString(""));
            if (definition == null) continue;
            Map<String, Object> parameters = new LinkedHashMap<>();
            JsonNode inputs = config.path("inputs");
            for (InputSpec spec : definition.inputs()) {
                JsonNode value = inputs.path(spec.key());
                if (value.isNumber()) parameters.put(spec.key(), value.numberValue());
                else if (value.isBoolean()) parameters.put(spec.key(), value.asBoolean());
                else if (value.isString()) parameters.put(spec.key(), value.asString());
            }
            configs.add(new IndicatorConfiguration(config.path("id").asString(""), definition.type(), parameters));
        }
        if (window.isEmpty() || configs.isEmpty()) return new IndicatorBatchView(interval, List.of());
        JsonNode visible = slot.path("visibleRange");
        return indicators.calculateAsOf(symbol, interval, new IndicatorBatchRequest(window.getFirst().getTimestamp(), null,
                visible.path("from").isNumber() ? visible.path("from").asLong() : null,
                visible.path("to").isNumber() ? visible.path("to").asLong() : null, configs), share.asOf());
    }

    /**
     * Copies the share into the viewer's account: its drawings under new ids, and each chart's indicator settings as
     * an indicator-set template named after the share ("… (shared)", with a number when that name is taken).
     */
    @Transactional
    public Copied copy(Shared share, long viewerId) {
        List<String> templatePayloads = new ArrayList<>();
        for (JsonNode slot : share.snapshot().path("slots")) {
            if (slot.path("indicators").isEmpty()) {
                templatePayloads.add(null);
                continue;
            }
            ObjectNode set = json.createObjectNode();
            set.set("indicators", slot.path("indicators").deepCopy());
            String payload = json.writeValueAsString(set);
            if (payload.length() > ChartStateService.MAX_TEMPLATE_BYTES) {
                throw new UserInputException("This indicator set is too large to copy.");
            }
            templatePayloads.add(payload);
        }
        int imported = 0;
        List<String> names = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        state.templates(viewerId, "INDICATOR_SET", "stock").forEach(template -> taken.add(template.name()));
        int index = 0;
        for (JsonNode slot : share.snapshot().path("slots")) {
            String symbol = slot.path("symbol").asString();
            List<JsonNode> drawings = new ArrayList<>();
            for (JsonNode drawing : slot.path("drawings")) {
                ObjectNode copy = ((ObjectNode) drawing).deepCopy();
                copy.put("id", UUID.randomUUID().toString());
                drawings.add(copy);
            }
            if (!drawings.isEmpty()) imported += state.importDrawings(viewerId, symbol, drawings);
            String payload = templatePayloads.get(index++);
            if (payload != null) {
                String name = templateName(share.title() == null || share.title().isBlank() ? symbol : share.title(), taken);
                taken.add(name);
                state.saveTemplate(viewerId, "INDICATOR_SET", "stock", name, payload);
                names.add(name);
            }
        }
        return new Copied(imported, List.copyOf(names));
    }

    /** {@code base (shared)} in the viewer's language, shortened to fit 80 characters, numbered while the name is taken. */
    static String templateName(String base, Set<String> taken) {
        String suffix = " " + ServerMessages.translate("(shared)");
        int room = 80 - suffix.length() - 3;
        String shortened = base.strip();
        if (shortened.length() > room) shortened = shortened.substring(0, room).strip();
        String name = shortened + suffix;
        for (int number = 2; taken.contains(name); number++) name = shortened + suffix + " " + number;
        return name;
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode slot(Shared share, int index) {
        JsonNode slots = share.snapshot().path("slots");
        if (index < 0 || index >= slots.size()) throw new IllegalArgumentException("Invalid chart number.");
        return slots.get(index);
    }

    /** Every symbol a share shows: its charts' symbols and the symbols compared in their indicators. */
    private Set<String> symbols(JsonNode snapshot) {
        Set<String> symbols = new LinkedHashSet<>();
        for (JsonNode slot : snapshot.path("slots")) {
            symbols.add(slot.path("symbol").asString(""));
            for (JsonNode config : slot.path("indicators")) {
                IndicatorDefinition definition = definition(config.path("type").asString(""));
                if (definition != null) symbols.addAll(symbolInputs(definition, config));
            }
        }
        return symbols;
    }

    private static List<String> symbolInputs(IndicatorDefinition definition, JsonNode config) {
        List<String> symbols = new ArrayList<>();
        for (InputSpec spec : definition.inputs()) {
            if (spec.kind() != InputKind.SYMBOL) continue;
            JsonNode value = config.path("inputs").path(spec.key());
            String symbol = value.isString() ? value.asString() : spec.defaultValue() == null ? "" : String.valueOf(spec.defaultValue());
            if (!symbol.isBlank()) symbols.add(symbol.strip().toUpperCase(Locale.ROOT));
        }
        return symbols;
    }

    private IndicatorDefinition definition(String type) {
        return type == null || type.isBlank() ? null
                : indicators.catalog().find(type.trim().toUpperCase(Locale.ROOT)).orElse(null);
    }

    private ObjectNode links(Map<String, Object> raw) {
        ObjectNode links = json.createObjectNode();
        if (raw == null) return links;
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (!LINKS.contains(entry.getKey()) || !(entry.getValue() instanceof Boolean value)) {
                throw new IllegalArgumentException("Invalid chart links.");
            }
            links.put(entry.getKey(), value);
        }
        return links;
    }

    private static int requireExpiry(Integer days) {
        if (days == null || !EXPIRY_DAYS.contains(days)) throw new IllegalArgumentException("Invalid link expiry.");
        return days;
    }

    /** Owner text is plain text: no control characters (line breaks only in a note); empty means none. */
    static String plainText(String raw, int maximum, boolean lineBreaks) {
        if (raw == null) return null;
        String text = raw.replace("\r\n", "\n").strip();
        if (text.isEmpty()) return null;
        if (text.length() > maximum) throw new UserInputException("This text is too long.");
        boolean control = text.chars().anyMatch(character -> Character.isISOControl(character) && !(lineBreaks && character == '\n'));
        if (control) throw new IllegalArgumentException("Text must not contain control characters.");
        return text;
    }

    /** A signature must not pass for StockWatch itself, its support or an administrator. */
    static String byline(String raw) {
        String byline = plainText(raw, MAX_BYLINE, false);
        if (byline == null) return null;
        String lower = byline.toLowerCase(Locale.ROOT);
        if (RESERVED_BYLINE_WORDS.stream().anyMatch(lower::contains)) {
            throw new UserInputException("This signature can't be used. Choose another.");
        }
        return byline;
    }

    private static String text(JsonNode snapshot, String field) {
        JsonNode value = snapshot.path(field);
        return value.isString() ? value.asString() : null;
    }

    private JsonNode parse(String payload) {
        try {
            JsonNode node = json.readTree(payload);
            return node == null || !node.isObject() ? json.createObjectNode() : node;
        } catch (JacksonException invalid) {
            return json.createObjectNode();
        }
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable.", unavailable);
        }
    }

    /** One of the owner's links that does not exist, or belongs to someone else. */
    public static class NotFoundException extends RuntimeException {
        public NotFoundException() {
            super(null, null, false, false);
        }
    }
}
