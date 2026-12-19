package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.service.TrackedInstrumentGuard;
import org.example.stockwatch247.service.UserInputException;
import org.example.stockwatch247.service.WatchlistAllowedSignals;
import org.example.stockwatch247.service.WatchlistService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * What a finished screen leads to (docs/market-screener-plan.md §8): an alert on its listed matches or on the whole
 * list it screened, or a new watchlist of its listed matches. The room an alert needs is shown before anything is
 * saved; the builder and {@code CustomAlertService} still enforce every cap when the alert is saved.
 */
@Service
public class ScreenActionsService {
    private final ScreenRunService runs;
    private final TrackedInstrumentGuard tracked;
    private final WatchlistService watchlists;
    private final WatchlistAllowedSignals allowedSignals;
    private final JdbcTemplate jdbc;
    private final int maximumActiveAlerts;

    public ScreenActionsService(ScreenRunService runs, TrackedInstrumentGuard tracked, WatchlistService watchlists,
                                WatchlistAllowedSignals allowedSignals, JdbcTemplate jdbc,
                                @Value("${custom-alerts.max-active-per-user:25}") int maximumActiveAlerts) {
        this.runs = runs;
        this.tracked = tracked;
        this.watchlists = watchlists;
        this.allowedSignals = allowedSignals;
        this.jdbc = jdbc;
        this.maximumActiveAlerts = Math.max(1, maximumActiveAlerts);
    }

    /** An alert on {@code stocks} stocks: how many are new to the account's and the deployment's tracking. */
    public record Option(int stocks, long newForYou, long roomForYou, long newGlobally, long roomGlobally, boolean fits) {
        static Option of(int stocks, TrackedInstrumentGuard.Room room) {
            return new Option(stocks, room.newForUser(), room.roomForUser(), room.newGlobally(), room.roomGlobally(), room.fits());
        }
    }

    /** The watchlist the run screened, when it is still the account's. */
    public record WholeList(long id, String name, boolean allowsCustomAlerts, Option alert) { }

    public record AlertRoom(int listed, int matched, int alertsLeft, int maximumAlerts, Option listedMatches, WholeList watchlist) { }

    public AlertRoom alertRoom(User user, UUID runId) {
        ScreenRunService.ListedMatches listed = runs.listedMatches(user, runId);
        Option listedOption = Option.of(listed.assetIds().size(), tracked.room(user, listed.assetIds(), null));
        WholeList whole = null;
        if (listed.watchlistId() != null) {
            long listId = listed.watchlistId();
            String name = jdbc.queryForList("select name from watchlists where id = ? and user_id = ?", String.class, listId, user.getId())
                    .stream().findFirst().orElse(null);
            if (name != null) {
                List<Long> members = jdbc.queryForList("select stock_asset_id from watchlist_members where watchlist_id = ?", Long.class, listId);
                whole = new WholeList(listId, name, allowedSignals.allows(listId, "CUSTOM"),
                        Option.of(members.size(), tracked.room(user, members, null)));
            }
        }
        Integer active = jdbc.queryForObject("select count(*) from custom_alerts where user_id = ? and active", Integer.class, user.getId());
        int alertsLeft = Math.max(0, maximumActiveAlerts - (active == null ? 0 : active));
        return new AlertRoom(listed.assetIds().size(), listed.matched(), alertsLeft, maximumActiveAlerts, listedOption, whole);
    }

    public record CreatedList(long id, String name, int stocks) { }

    /** A new watchlist of the run's listed matches, named by the reader (the page suggests the screen and its day). */
    @Transactional
    public CreatedList createList(User user, UUID runId, String name) {
        ScreenRunService.ListedMatches listed = runs.listedMatches(user, runId);
        if (listed.assetIds().isEmpty()) throw new UserInputException("This screen listed no stocks.");
        long id = watchlists.createWith(user, name, "", listed.assetIds());
        String saved = jdbc.queryForObject("select name from watchlists where id = ?", String.class, id);
        return new CreatedList(id, saved, listed.assetIds().size());
    }
}
