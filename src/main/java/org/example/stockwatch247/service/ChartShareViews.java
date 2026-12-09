package org.example.stockwatch247.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Approximate view counts for shared charts (plan §7, R21): counted in memory per instance, once per share and
 * account an hour, and added to {@code chart_shares} every minute. A restart loses at most a minute of views, and a
 * viewer who reloads the page is counted once.
 */
@Component
public class ChartShareViews {
    static final int REMEMBERED_VIEWERS = 10_000;
    static final Duration ONCE_PER = Duration.ofHours(1);

    private record Viewer(UUID share, long account) { }

    private record Pending(int views, Instant last) { }

    private final JdbcTemplate db;
    private final Clock clock;
    private final Map<Viewer, Instant> counted = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Viewer, Instant> eldest) {
            return size() > REMEMBERED_VIEWERS;
        }
    };
    private Map<UUID, Pending> pending = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ChartShareViews(JdbcTemplate db) {
        this(db, Clock.systemUTC());
    }

    ChartShareViews(JdbcTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public synchronized void viewed(UUID share, long account) {
        Instant now = clock.instant();
        Viewer viewer = new Viewer(share, account);
        Instant previous = counted.get(viewer);
        if (previous != null && previous.plus(ONCE_PER).isAfter(now)) return;
        counted.put(viewer, now);
        pending.merge(share, new Pending(1, now), (old, added) -> new Pending(old.views() + 1, added.last()));
    }

    /** Adds the views counted since the last flush; a share deleted meanwhile is skipped. */
    @Scheduled(fixedDelayString = "${charts.sharing.view-flush-ms:60000}")
    public void flush() {
        Map<UUID, Pending> flushing;
        synchronized (this) {
            if (pending.isEmpty()) return;
            flushing = pending;
            pending = new HashMap<>();
        }
        flushing.forEach((share, views) -> db.update(
                "update chart_shares set view_count = view_count + ?, last_viewed_at = greatest(coalesce(last_viewed_at, ?), ?) where id = ?",
                views.views(), Timestamp.from(views.last()), Timestamp.from(views.last()), share));
    }
}
