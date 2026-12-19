package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.example.stockwatch247.model.User;
import org.example.stockwatch247.service.ConflictException;
import org.example.stockwatch247.service.UserInputException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Saved screens (docs/market-screener-plan.md §7, PR D): a person's named screen of one of their watchlists, with its
 * rule and sort, kept until they delete it. The rule is checked as a run checks it, so a saved screen always runs.
 * Another account's screen answers 404, as a missing one does.
 */
@Service
public class SavedScreenService {
    public static final int MAX_PER_ACCOUNT = 25;
    private static final Pattern PRESET = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

    private final JdbcTemplate jdbc;
    private final ChartIndicatorCatalog catalog;
    private final ScreenPresets presets;
    private final ObjectMapper json;
    private final ScreenUniverses universes;

    public SavedScreenService(JdbcTemplate jdbc, ChartIndicatorCatalog catalog, ScreenPresets presets, ObjectMapper json,
                              ScreenUniverses universes) {
        this.universes = universes;
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.presets = presets;
        this.json = json;
    }

    /**
     * A watchlist screen has {@code watchlistId}; its {@code watchlistName} is null once the list was deleted: such a
     * screen can be renamed or deleted, not run. An index screen (PR C2) has {@code indexId} and {@code indexName}.
     */
    public record SavedScreen(long id, String name, String universeKind, Long watchlistId, String watchlistName, String indexId,
                              String indexName, JsonNode definition, String presetId, String sort, boolean pinned,
                              OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime lastRunAt) { }

    public record SaveRequest(String name, ScreenRunService.UniverseRequest universe, JsonNode definition, String presetId, String sort) { }

    private static final String SELECT = """
            select s.id, s.name, s.universe_kind, s.watchlist_id, w.name, s.definition::text, s.preset_id, s.sort, s.pinned,
                   s.created_at, s.updated_at, s.last_run_at, s.universe_id
            from saved_screens s left join watchlists w on w.id = s.watchlist_id
            """;

    private List<SavedScreen> query(String where, Object... arguments) {
        return jdbc.query(SELECT + where, (row, index) -> new SavedScreen(row.getLong(1), row.getString(2), row.getString(3),
                (Long) row.getObject(4), row.getString(5), row.getString(13),
                indexName(row.getString(13)), json.readTree(row.getString(6)), row.getString(7), row.getString(8),
                row.getBoolean(9), row.getObject(10, OffsetDateTime.class), row.getObject(11, OffsetDateTime.class),
                row.getObject(12, OffsetDateTime.class)), arguments);
    }

    private String indexName(String id) {
        return id != null && ScreenUniverses.INDEXES.contains(id) ? universes.indexName(id) : null;
    }

    /** Pinned first, then the most recently changed. */
    public List<SavedScreen> list(User user) {
        return query("where s.user_id = ? order by s.pinned desc, s.updated_at desc, s.id desc", user.getId());
    }

    public SavedScreen get(User user, long id) {
        return query("where s.id = ? and s.user_id = ?", id, user.getId()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Transactional
    public SavedScreen create(User user, SaveRequest request) {
        if (request == null || request.definition() == null || request.definition().isNull()) {
            throw new UserInputException("Add at least one condition.");
        }
        String name = name(request.name());
        ScreenRunService.UniverseRequest universe = request.universe();
        Long watchlistId = null;
        String indexId = null;
        if (universe != null && "INDEX".equals(universe.kind())) {
            indexId = universes.runnableIndex(universe.id()).id();
        } else {
            if (universe == null || !"WATCHLIST".equals(universe.kind()) || universe.watchlistId() == null) {
                throw new UserInputException("Choose a watchlist to screen.");
            }
            watchlistId = universe.watchlistId();
            if (jdbc.queryForList("select id from watchlists where id = ? and user_id = ?", Long.class, watchlistId, user.getId()).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        }
        String sort = ScreenRunService.sort(request.sort());
        ScreenRules.ScreenRule rule = ScreenRules.parse(request.definition(), catalog);
        String presetId = request.presetId() != null && PRESET.matcher(request.presetId()).matches()
                && presets.find(request.presetId()).isPresent() ? request.presetId() : null;
        lock(user);
        Integer saved = jdbc.queryForObject("select count(*) from saved_screens where user_id = ?", Integer.class, user.getId());
        if (saved != null && saved >= MAX_PER_ACCOUNT) {
            throw new ConflictException("You can keep at most " + MAX_PER_ACCOUNT + " saved screens. Delete one first.");
        }
        Long id = jdbc.queryForObject("""
                insert into saved_screens (user_id, name, universe_kind, watchlist_id, universe_id, definition, preset_id, sort)
                values (?, ?, ?, ?, ?, ?::jsonb, ?, ?) returning id
                """, Long.class, user.getId(), name, indexId != null ? "INDEX" : "WATCHLIST", watchlistId, indexId,
                rule.canonicalJson(), presetId, sort);
        return get(user, id);
    }

    @Transactional
    public SavedScreen rename(User user, long id, String requestedName) {
        String name = name(requestedName);
        owned(user, id);
        jdbc.update("update saved_screens set name = ?, updated_at = current_timestamp where id = ?", name, id);
        return get(user, id);
    }

    /** Pinning moves a screen to the top without counting as a change. */
    @Transactional
    public SavedScreen pin(User user, long id, boolean pinned) {
        owned(user, id);
        jdbc.update("update saved_screens set pinned = ? where id = ?", pinned, id);
        return get(user, id);
    }

    @Transactional
    public void delete(User user, long id) {
        owned(user, id);
        jdbc.update("delete from saved_screens where id = ?", id);
    }

    /** A run started from this screen: the screen must be the account's; it records when it last ran. */
    public Long markRun(User user, Long id) {
        if (id == null) return null;
        owned(user, id);
        jdbc.update("update saved_screens set last_run_at = current_timestamp where id = ?", id);
        return id;
    }

    private void owned(User user, long id) {
        if (jdbc.queryForList("select id from saved_screens where id = ? and user_id = ?", Long.class, id, user.getId()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private void lock(User user) {
        jdbc.queryForObject("select id from users where id = ? for update", Long.class, user.getId());
    }

    static String name(String requested) {
        String value = requested == null ? "" : requested.strip();
        if (value.isEmpty() || value.length() > 100 || value.chars().anyMatch(Character::isISOControl)) {
            throw new UserInputException("Name the screen in 1–100 characters without control characters.");
        }
        return value;
    }
}
