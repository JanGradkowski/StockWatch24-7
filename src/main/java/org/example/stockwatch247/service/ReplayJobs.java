package org.example.stockwatch247.service;

import jakarta.annotation.PreDestroy;
import org.example.stockwatch247.repository.UserRepository;
import org.example.stockwatch247.security.CurrentAccount;
import org.example.stockwatch247.security.RequestRateLimiter;
import org.example.stockwatch247.service.HistoricalSignalCacheService.JobState;
import org.example.stockwatch247.service.HistoricalSignalCacheService.ReplayJob;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Signal overlays as of a candle replay day (docs/charting-multichart-replay-sharing-plan.md §4.1). A scan can take
 * tens of seconds (an Elliott count), so it never runs in the request thread: the request answers {@code 202
 * {"status":"ANALYSING"}} at once, the scan runs on this instance's single replay thread with its one permit, and the
 * client asks again every 2 s until the stored result comes back. Live overlays never wait for it: it has its own
 * pool, apart from the live {@code computations} semaphore.
 */
@Service
public class ReplayJobs {
    private final HistoricalSignalCacheService cache;
    private final RequestRateLimiter rateLimiter;
    private final UserRepository users;
    /** Starts per account and minute: a chart view asks for one or two chunks per overlay. */
    private final int startsPerMinute;
    private final Semaphore pool = new Semaphore(1);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .name("replay-job").daemon(true).factory());

    public ReplayJobs(HistoricalSignalCacheService cache, RequestRateLimiter rateLimiter, UserRepository users,
                      @org.springframework.beans.factory.annotation.Value("${charts.replay.job-starts-per-minute:8}")
                      int startsPerMinute) {
        this.cache = cache;
        this.rateLimiter = rateLimiter;
        this.users = users;
        this.startsPerMinute = startsPerMinute;
    }

    /** The result with 200 once it is stored; until then 202, after starting the scan when nothing runs yet. */
    public <T> ResponseEntity<Object> answer(ReplayJob job, Class<T> resultType, Principal principal,
                                             Supplier<T> calculation) {
        JobState<T> state = cache.start(job, resultType, pool, executor, () -> admit(principal), calculation);
        return switch (state.status()) {
            case DONE -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(state.result());
            case FAILED -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, state.failure());
            default -> ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                    .body(Map.of("status", "ANALYSING"));
        };
    }

    /** The account's {@code replay-job} bucket; lease keys hold no account, so the limit lives here. */
    private boolean admit(Principal principal) {
        if (principal == null) return false;
        Long userId = CurrentAccount.find(users, principal.getName()).map(user -> user.getId()).orElse(null);
        return userId != null && rateLimiter.tryAcquire("replay-job:" + userId, startsPerMinute, Duration.ofMinutes(1));
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
