package org.example.stockwatch247.security;

import org.example.stockwatch247.market.MarketIndexCatalog;
import org.example.stockwatch247.service.UserInputException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class SecurityInputValidator {
    private static final Pattern MARKET_SYMBOL = Pattern.compile("[A-Z0-9^][A-Z0-9.^=&_-]{0,19}");
    private static final Pattern SEARCH_QUERY = Pattern.compile("[\\p{L}\\p{N} .&'^_-]{1,64}");
    private static final Pattern MIC_CODE = Pattern.compile("[A-Z0-9]{4,12}");
    private static final Pattern PERSON_NAME = Pattern.compile("[\\p{L}\\p{M} .'-]{1,100}");
    private static final Pattern HEX_COLOR = Pattern.compile("#[0-9A-F]{6}");
    private static final Pattern EMAIL = Pattern.compile(
            "^[A-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?(?:\\.[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?)+$",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> INTERVALS = Set.of(
            "1d", "1wk", "1mo", "1min", "5min", "15min", "30min", "60min");
    /** The intervals the stock chart draws; intraday candles exist only in the data layer. */
    private static final Set<String> CHART_INTERVALS = Set.of("1d", "1wk", "1mo");
    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final java.time.LocalDate EARLIEST_DATE = java.time.LocalDate.of(1900, 1, 1);
    private static final java.time.LocalDate LATEST_DATE = java.time.LocalDate.of(2200, 1, 1);

    private SecurityInputValidator() {
    }

    public static String requireMarketSymbol(String rawSymbol) {
        String symbol = rawSymbol == null ? "" : rawSymbol.trim().toUpperCase(Locale.ROOT);
        if (!MARKET_SYMBOL.matcher(symbol).matches()) {
            throw new UserInputException("Invalid market symbol.");
        }
        return MarketIndexCatalog.canonicalTickerSymbol(symbol);
    }

    public static String requireSearchQuery(String rawQuery) {
        String query = rawQuery == null ? "" : rawQuery.trim();
        if (!SEARCH_QUERY.matcher(query).matches()) {
            throw new UserInputException("Invalid search query.");
        }
        return query;
    }

    public static String requireOptionalMicCode(String rawMicCode) {
        if (rawMicCode == null || rawMicCode.isBlank()) {
            return null;
        }
        String micCode = rawMicCode.trim().toUpperCase(Locale.ROOT);
        if (!MIC_CODE.matcher(micCode).matches()) {
            throw new UserInputException("Invalid market identifier code.");
        }
        return micCode;
    }

    public static String requireInterval(String interval) {
        if (interval == null || !INTERVALS.contains(interval)) {
            throw new UserInputException("Unsupported candle interval.");
        }
        return interval;
    }

    /**
     * The daily, weekly or monthly interval of a chart. New chart inputs (candle replay, shared charts) accept only
     * these, even where the data layer would also take an intraday interval.
     */
    public static String requireChartInterval(String interval) {
        if (interval == null || !CHART_INTERVALS.contains(interval)) {
            throw new UserInputException("Daily, weekly or monthly candles only.");
        }
        return interval;
    }

    /** A calendar date written as an ISO date (2024-03-15), such as the day a candle replay stands on. */
    public static java.time.LocalDate requireAsOfDate(String rawDate) {
        String text = rawDate == null ? "" : rawDate.trim();
        if (!ISO_DATE.matcher(text).matches()) {
            throw new UserInputException("Invalid replay date.");
        }
        try {
            java.time.LocalDate date = java.time.LocalDate.parse(text);
            if (date.isBefore(EARLIEST_DATE) || date.isAfter(LATEST_DATE)) {
                throw new UserInputException("Invalid replay date.");
            }
            return date;
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new UserInputException("Invalid replay date.");
        }
    }

    /** As {@link #requireAsOfDate}, but a missing or blank value means "no date" and gives {@code null}. */
    public static java.time.LocalDate requireOptionalAsOfDate(String rawDate) {
        return rawDate == null || rawDate.isBlank() ? null : requireAsOfDate(rawDate);
    }

    public static String requirePersonName(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        if (!PERSON_NAME.matcher(name).matches()) {
            throw new UserInputException("Name contains unsupported characters.");
        }
        return name;
    }

    public static String requireEmail(String rawEmail) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        if (email.length() > 254 || !EMAIL.matcher(email).matches()) {
            throw new UserInputException("Enter a valid email address.");
        }
        return email;
    }

    public static String requirePassword(String password) {
        if (password == null || password.length() < 15
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new UserInputException("Password must be at least 15 characters and at most 72 UTF-8 bytes.");
        }
        return password;
    }

    public static String requireHexColor(String rawColor) {
        String color = rawColor == null ? "" : rawColor.trim().toUpperCase(Locale.ROOT);
        if (!HEX_COLOR.matcher(color).matches()) {
            throw new UserInputException("Choose a valid six-digit color.");
        }
        return color;
    }

    public static Long requireBeforeTimestamp(Long before) {
        if (before != null && before <= 0L) {
            throw new UserInputException("Invalid candle timestamp.");
        }
        return before;
    }
}
