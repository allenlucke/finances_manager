package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Array;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What a share and SPY returned over the same sessions, from {@code daily_close} only. Event studies and
 * the notebook both measure with this, so a missing close and a split are treated one way.
 *
 * <p>Nothing is fetched here. Days nobody has asked about are left for {@link CloseHistoryService}.
 */
final class SessionReturns {

    static final String MARKET = "SPY";
    static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final MathContext EXACT = MathContext.DECIMAL64;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    record Close(BigDecimal close, BigDecimal split, String source) {
    }

    /** Why something cannot be measured. {@code why} is the same in a word. */
    record Reason(String why, String says) {
    }

    /** The closes kept of one security over some days, and the days somebody has asked about. */
    record Prices(String symbol, Map<LocalDate, Close> closes, LocalDate knownFrom, LocalDate knownTo,
                  boolean noSource) {

        boolean known(LocalDate day) {
            return knownFrom != null && !day.isBefore(knownFrom) && !day.isAfter(knownTo);
        }

        boolean has(LocalDate day) {
            Close close = closes.get(day);
            return close != null && close.close() != null;
        }

        BigDecimal at(LocalDate day) {
            return closes.get(day).close();
        }
    }

    private final JdbcTemplate jdbc;
    private final CloseHistoryService closeHistory;

    SessionReturns(JdbcTemplate jdbc, CloseHistoryService closeHistory) {
        this.jdbc = jdbc;
        this.closeHistory = closeHistory;
    }

    /** The newest weekday that is over in New York. */
    static LocalDate lastThatCanHaveClosed(Instant now) {
        LocalDate day = now.atZone(NEW_YORK).toLocalDate().minusDays(1);
        while (weekend(day)) {
            day = day.minusDays(1);
        }
        return day;
    }

    static boolean weekend(LocalDate day) {
        return day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    Prices prices(long securityId, String symbol, LocalDate from, LocalDate to) {
        var closes = new TreeMap<LocalDate, Close>();
        jdbc.query("""
            SELECT close_date, close, split_factor, source FROM daily_close
            WHERE security_id = ? AND close_date BETWEEN ? AND ?
            """, rs -> {
                closes.put(rs.getObject("close_date", LocalDate.class), new Close(rs.getBigDecimal("close"),
                    rs.getBigDecimal("split_factor"), rs.getString("source")));
            }, securityId, Date.valueOf(from), Date.valueOf(to));
        record Asked(String outcome, LocalDate from, LocalDate to, List<LocalDate> missing) {
        }
        Asked asked = jdbc.query("""
            SELECT outcome, covered_from, covered_to, missing FROM close_backfill WHERE security_id = ?
            """, (rs, i) -> {
                Array missing = rs.getArray("missing");
                return new Asked(rs.getString("outcome"), rs.getObject("covered_from", LocalDate.class),
                    rs.getObject("covered_to", LocalDate.class),
                    Arrays.stream((Date[]) missing.getArray()).map(Date::toLocalDate).toList());
            }, securityId).stream().findFirst().orElse(null);
        LocalDate knownFrom = closes.isEmpty() ? null : closes.firstKey();
        LocalDate knownTo = closes.isEmpty() ? null : closes.lastKey();
        if (asked != null && asked.from() != null) {
            knownFrom = knownFrom == null || asked.from().isBefore(knownFrom) ? asked.from() : knownFrom;
            knownTo = knownTo == null || asked.to().isAfter(knownTo) ? asked.to() : knownTo;
        }
        // A session with no price is still a session. Kept as a day with no close, so that days are counted right.
        if (asked != null) {
            asked.missing().stream().filter(d -> !d.isBefore(from) && !d.isAfter(to))
                .forEach(d -> closes.putIfAbsent(d, new Close(null, BigDecimal.ONE, null)));
        }
        return new Prices(symbol, closes, knownFrom, knownTo,
            asked != null && ("none".equals(asked.outcome()) || "empty".equals(asked.outcome())));
    }

    /** Leaves the days for the refreshes to bring in, unless somebody has asked about all of them. */
    void ask(Long userId, long securityId, Prices kept, LocalDate from, LocalDate to, LocalDate last) {
        LocalDate until = to.isAfter(last) ? last : to;
        if (from.isAfter(until)) {
            return;
        }
        // No price is ever kept for a weekend, so one at either end is not a day still to come.
        boolean allKnown = from.datesUntil(until.plusDays(1)).allMatch(day -> weekend(day) || kept.known(day));
        if (!allKnown) {
            closeHistory.want(userId, securityId, from, until);
        }
    }

    /** The market's own sessions where SPY's are known, and weekdays where they are not yet. */
    static List<LocalDate> sessions(Prices spy, LocalDate from, LocalDate to) {
        return from.datesUntil(to.plusDays(1))
            .filter(day -> spy.known(day) ? spy.closes().containsKey(day) : !weekend(day)).toList();
    }

    /** Why there is no close for that session, or null when there is one. One not asked about is named in {@code waiting}. */
    static Reason missing(Prices prices, LocalDate day, Collection<String> waiting) {
        if (prices.has(day)) {
            return null;
        }
        if (prices.known(day)) {
            return new Reason("gap", "No closing price is kept for " + prices.symbol() + " on " + Dates.date(day) + ".");
        }
        if (prices.noSource()) {
            return new Reason("no_source", "No price source has past closing prices for " + prices.symbol() + ".");
        }
        waiting.add(prices.symbol());
        return new Reason("waiting", "The closing prices of " + prices.symbol()
            + " are not in yet. They have been asked for.");
    }

    /** Why closes on the two sides of these sessions are in different shares, or null when they are not. */
    static Reason split(Prices prices, List<LocalDate> sessions) {
        for (LocalDate day : sessions) {
            Close close = prices.closes().get(day);
            if (close == null) {
                continue;
            }
            if (close.split() == null) {
                return new Reason("split_not_known", "The source did not say whether " + prices.symbol()
                    + " split in those days.");
            }
            if (close.split().compareTo(BigDecimal.ONE) != 0) {
                return new Reason("split", prices.symbol() + " split on " + Dates.date(day)
                    + ", and prices on the two sides of a split are not compared.");
            }
        }
        return null;
    }

    /** In percent, exact. */
    static BigDecimal move(BigDecimal before, BigDecimal after) {
        return after.subtract(before).multiply(HUNDRED).divide(before, EXACT);
    }
}
