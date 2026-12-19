package org.example.stockwatch247.service.screener;

import org.example.stockwatch247.service.MarketDataProviderRequestBudget;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How many Twelve Data credits the nightly refresh may spend today (docs/market-screener-plan.md §2.4). Checks and
 * people come first: a reserve is kept for them, measured as the most a day of the last week used besides the screener,
 * plus 10 %. {@code screener.refresh.reserve} replaces the measurement, which on the free plan comes out at about the
 * whole daily limit (refused requests are not counted, so demand above the limit is invisible).
 */
@Service
public class ScreenRefreshBudget {
    private final MarketDataProviderRequestBudget budget;
    private final Integer reserveOverride;

    public ScreenRefreshBudget(MarketDataProviderRequestBudget budget, @Value("${screener.refresh.reserve:}") String reserveOverride) {
        this.budget = budget;
        this.reserveOverride = reserveOverride == null || reserveOverride.isBlank() ? null : Math.max(0, Integer.parseInt(reserveOverride.strip()));
    }

    /** Every input, for the job's log and its prepared-day rows. */
    public record Allowance(int dailyLimit, int usedToday, int screenerUsedToday, int reserve, boolean measured, int headroom,
                            int allowed) { }

    public Allowance measure() {
        LocalDate today = budget.today();
        Map<LocalDate, Integer> global = new HashMap<>();
        Map<LocalDate, Integer> screener = new HashMap<>();
        List<MarketDataProviderRequestBudget.DailyUse> uses = budget.dailyUse(8);
        for (MarketDataProviderRequestBudget.DailyUse use : uses) {
            if (MarketDataProviderRequestBudget.TWELVE_DATA_GLOBAL.equals(use.provider())) global.put(use.day(), use.requests());
            if (MarketDataProviderRequestBudget.TWELVE_DATA_SCREENER.equals(use.provider())) screener.put(use.day(), use.requests());
        }
        int usedToday = global.getOrDefault(today, 0);
        int screenerToday = screener.getOrDefault(today, 0);
        int reserve;
        boolean measured = reserveOverride == null;
        if (measured) {
            int highest = 0;
            for (Map.Entry<LocalDate, Integer> day : global.entrySet()) {
                if (day.getKey().equals(today)) continue;
                highest = Math.max(highest, day.getValue() - screener.getOrDefault(day.getKey(), 0));
            }
            reserve = (highest * 11 + 9) / 10;
        } else {
            reserve = reserveOverride;
        }
        int headroom = budget.dailyLimit() - usedToday - reserve;
        int allowed = Math.max(0, Math.min(headroom, budget.screenerDailyLimit() - screenerToday));
        return new Allowance(budget.dailyLimit(), usedToday, screenerToday, reserve, measured, headroom, allowed);
    }
}
