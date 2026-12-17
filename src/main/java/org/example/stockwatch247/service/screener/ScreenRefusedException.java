package org.example.stockwatch247.service.screener;

import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * A screen request the server turns down for a reason the person can act on (docs/market-screener-plan.md §5):
 * 409 while another of their screens runs, 429 past a quota, 503 while the queue is full. {@code extra} goes into
 * the JSON body next to the translated message, such as the active run's id or when the quota resets.
 */
public class ScreenRefusedException extends RuntimeException {
    private final HttpStatus status;
    private final Map<String, Object> extra;

    public ScreenRefusedException(HttpStatus status, String message, Map<String, Object> extra) {
        super(message);
        this.status = status;
        this.extra = Map.copyOf(extra);
    }

    public HttpStatus status() {
        return status;
    }

    public Map<String, Object> extra() {
        return extra;
    }
}
