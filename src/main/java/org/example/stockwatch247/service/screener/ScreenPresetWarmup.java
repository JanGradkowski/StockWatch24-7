package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.InfrastructureRecovery;
import org.example.stockwatch247.service.chartindicator.ChartIndicatorCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plan §12, PR G: once an index's nightly day is ready, computes each preset's result set on it before anyone asks. A
 * preset screen of an index then reads a stored set: it opens at once and is not a new screen for the day's quota.
 * The work runs on one screener thread at a time, leaving the others to people's screens, and each day is warmed once
 * per instance (another instance skips the sets this one computed).
 */
@Component
public class ScreenPresetWarmup {
    private static final Logger log = LoggerFactory.getLogger(ScreenPresetWarmup.class);

    private final ScreenUniverses universes;
    private final ScreenPresets presets;
    private final ScreenRunService runs;
    private final ScreenRunExecutor executor;
    private final ChartIndicatorCatalog catalog;
    private final boolean enabled;
    private final Map<String, LocalDate> warmed = new ConcurrentHashMap<>();
    private final AtomicBoolean busy = new AtomicBoolean();

    public ScreenPresetWarmup(ScreenUniverses universes, ScreenPresets presets, ScreenRunService runs, ScreenRunExecutor executor,
                              ChartIndicatorCatalog catalog,
                              @Value("${screener.enabled:false}") boolean screenerEnabled,
                              @Value("${screener.warmup.enabled:true}") boolean warmupEnabled) {
        this.universes = universes;
        this.presets = presets;
        this.runs = runs;
        this.executor = executor;
        this.catalog = catalog;
        this.enabled = screenerEnabled && warmupEnabled;
    }

    /** Every ten minutes: hands any ready day not warmed yet to a screener thread. */
    @Scheduled(fixedDelayString = "${screener.warmup.delay-ms:600000}", initialDelayString = "${screener.warmup.initial-delay-ms:300000}")
    public void check() {
        if (!enabled || !busy.compareAndSet(false, true)) return;
        boolean queued = executor.onScreenerThread(() -> {
            try {
                warmReadyDays();
            } catch (RuntimeException failure) {
                if (!InfrastructureRecovery.isDatabaseUnavailable(failure)) log.warn("Preset warm-up failed", failure);
            } finally {
                busy.set(false);
            }
        });
        if (!queued) busy.set(false);
    }

    /** The indexes whose newest day is ready and not warmed here yet: every preset's set on it. Returns the sets computed. */
    int warmReadyDays() {
        int computed = 0;
        for (ScreenUniverses.IndexUniverse index : universes.indexUniverses()) {
            // While tonight's day is prepared, members move past the ready day: wait for the new one.
            if (!"READY".equals(index.state()) || index.readyDay().equals(warmed.get(index.id()))) continue;
            long started = System.nanoTime();
            String universeKey = ScreenUniverses.indexKey(index.id());
            int sets = 0;
            int offered = 0;
            for (ScreenPresets.Preset preset : presets.all()) {
                ScreenRules.ScreenRule rule;
                try {
                    rule = ScreenRules.parse(preset.definition(), catalog);
                } catch (RuntimeException unscreenable) {
                    continue;
                }
                if (rule.usesOutlook() && universes.outlookDay().isEmpty()) continue;
                offered++;
                String cacheKey = runs.cacheKey(universeKey, index.readyDay(), rule.canonicalJson());
                if (executor.warm(universeKey, index.readyDay(), preset.definition(), cacheKey)) sets++;
            }
            warmed.put(index.id(), index.readyDay());
            computed += sets;
            log.info("Preset warm-up: {} of {} preset screens of {} for {} computed in {} ms", sets, offered, index.name(), index.readyDay(),
                    (System.nanoTime() - started) / 1_000_000);
        }
        return computed;
    }
}
