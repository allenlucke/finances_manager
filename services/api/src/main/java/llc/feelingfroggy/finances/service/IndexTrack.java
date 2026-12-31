package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Close;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Prices;

/**
 * SPY with its dividends put back in, for {@link PerformanceService}: what a dollar in it on one day came
 * to on another. The closes are what a share closed at and nothing more, so each dividend buys more of SPY
 * at the close of the day it came off the price.
 *
 * @param first the first day both the closes and the dividends are known for, and {@code last} the last
 */
record IndexTrack(Prices prices, NavigableMap<LocalDate, BigDecimal> grown, LocalDate first, LocalDate last) {

    static final MathContext EXACT = MathContext.DECIMAL128;

    /** Money that crossed on a day: above zero was put in. */
    record Flow(LocalDate day, BigDecimal amount) {
    }

    /** Null when no day is known for both. */
    static IndexTrack of(Prices prices, NavigableMap<LocalDate, BigDecimal> dividends, LocalDate from, LocalDate to) {
        if (prices.closes().isEmpty() || prices.from() == null || from == null) {
            return null;
        }
        LocalDate opens = prices.closes().firstKey();
        LocalDate first = opens.isAfter(from) ? opens : from;
        LocalDate last = prices.to().isBefore(to) ? prices.to() : to;
        if (first.isAfter(last)) {
            return null;
        }
        var grown = new TreeMap<LocalDate, BigDecimal>();
        grown.put(LocalDate.MIN, BigDecimal.ONE);
        BigDecimal shares = BigDecimal.ONE;
        for (var e : prices.closes().tailMap(first, false).entrySet()) {
            Close close = e.getValue();
            BigDecimal more = close.splitFactor() == null ? BigDecimal.ONE : close.splitFactor();
            LocalDate before = prices.closes().lowerKey(e.getKey());
            for (BigDecimal paid : dividends.subMap(before, false, e.getKey(), true).values()) {
                more = more.multiply(BigDecimal.ONE.add(paid.divide(close.price(), EXACT)), EXACT);
            }
            if (more.compareTo(BigDecimal.ONE) != 0) {
                shares = shares.multiply(more, EXACT);
                grown.put(e.getKey(), shares);
            }
        }
        return new IndexTrack(prices, grown, first, last);
    }

    /** What one share bought on the first day had become; null for a day with no close to go by. */
    BigDecimal on(LocalDate day) {
        BigDecimal close = day.isBefore(first) || day.isAfter(last) ? null : prices.on(day);
        return close == null ? null : close.multiply(grown.floorEntry(day).getValue(), EXACT);
    }

    /**
     * The same money in SPY.
     *
     * @param shares held from each day on
     * @param ranOut the day more was taken out than it had come to; null when that never happened
     * @param without the first day with no close to go by; null when there is none
     */
    record Shadow(IndexTrack index, NavigableMap<LocalDate, BigDecimal> shares, LocalDate ranOut, LocalDate without) {

        /** To the cent. */
        BigDecimal on(LocalDate day) {
            var held = shares.floorEntry(day);
            return held == null ? BigDecimal.ZERO.setScale(2)
                : held.getValue().multiply(index.on(day), EXACT).setScale(2, RoundingMode.HALF_UP);
        }
    }

    /**
     * The shares of SPY that one account's money moved, below nothing where more was taken out than it had
     * come to. That is no holding anybody could have, and it is right as a part of a larger one: what left
     * this account and went into another is still there. For days with a close only.
     */
    NavigableMap<LocalDate, BigDecimal> moved(Collection<Flow> flows) {
        var byDay = new TreeMap<LocalDate, BigDecimal>();
        flows.forEach(f -> byDay.merge(f.day(), f.amount(), BigDecimal::add));
        BigDecimal held = BigDecimal.ZERO;
        for (var e : byDay.entrySet()) {
            held = held.add(e.getValue().divide(on(e.getKey()), EXACT), EXACT);
            e.setValue(held);
        }
        return byDay;
    }

    /**
     * Shares that had to be put back so that the money as a whole never held less than none, by the day they
     * were first missing. Empty when it never ran out.
     */
    NavigableMap<LocalDate, BigDecimal> putBack(Collection<Flow> flows) {
        var back = new TreeMap<LocalDate, BigDecimal>();
        BigDecimal all = BigDecimal.ZERO;
        for (var e : moved(flows).entrySet()) {
            BigDecimal held = e.getValue().add(all, EXACT);
            // Half a cent under nothing is rounding.
            if (held.multiply(on(e.getKey()), EXACT).compareTo(new BigDecimal("-0.005")) < 0) {
                all = all.subtract(held, EXACT);
                back.put(e.getKey(), all);
            }
        }
        return back;
    }

    Shadow of(Collection<Flow> flows, LocalDate end) {
        var byDay = new TreeMap<LocalDate, BigDecimal>();
        flows.forEach(f -> byDay.merge(f.day(), f.amount(), BigDecimal::add));
        var shares = new TreeMap<LocalDate, BigDecimal>();
        BigDecimal held = BigDecimal.ZERO;
        LocalDate ranOut = null;
        for (var e : byDay.entrySet()) {
            BigDecimal price = on(e.getKey());
            if (price == null) {
                return new Shadow(this, shares, ranOut, e.getKey());
            }
            held = held.add(e.getValue().divide(price, EXACT), EXACT);
            // Half a cent under nothing is rounding.
            if (held.multiply(price, EXACT).compareTo(new BigDecimal("-0.005")) < 0 && ranOut == null) {
                ranOut = e.getKey();
            }
            held = held.max(BigDecimal.ZERO);
            shares.put(e.getKey(), held);
        }
        return new Shadow(this, shares, ranOut, on(end) == null ? end : null);
    }

    /**
     * How fast the money grew, given when each part of it went in and came out: the one rate a day at which
     * every dollar put in, grown from its own day, comes to what was taken out and what is left.
     *
     * @param left what there was at the end, and on which day; more than one when accounts end on different days
     * @return percent to one decimal, for a year when the days come to one and otherwise for those days; null
     *     when no rate does it
     */
    static BigDecimal rate(Collection<Flow> flows, List<Flow> left) {
        var byDay = new TreeMap<LocalDate, BigDecimal>();
        flows.forEach(f -> byDay.merge(f.day(), f.amount(), BigDecimal::add));
        left.forEach(f -> byDay.merge(f.day(), f.amount().negate(), BigDecimal::add));
        byDay.values().removeIf(a -> a.signum() == 0);
        if (byDay.size() < 2) {
            return null;
        }
        int days = Math.toIntExact(byDay.lastKey().toEpochDay() - byDay.firstKey().toEpochDay());
        // Away from no growth at all in both directions, so that of two answers the nearer one is taken.
        BigDecimal low = BigDecimal.ONE;
        BigDecimal high = BigDecimal.ONE;
        int none = over(byDay, BigDecimal.ONE).signum();
        if (none != 0) {
            BigDecimal up = BigDecimal.ONE;
            BigDecimal down = BigDecimal.ONE;
            for (BigDecimal step = new BigDecimal("0.0001"); low.equals(high); step = step.multiply(BigDecimal.TWO)) {
                if (step.compareTo(new BigDecimal("0.9")) > 0) {
                    return null;
                }
                BigDecimal further = BigDecimal.ONE.add(step);
                BigDecimal back = BigDecimal.ONE.subtract(step);
                if (over(byDay, further).signum() != none) {
                    low = up;
                    high = further;
                } else if (over(byDay, back).signum() != none) {
                    low = back;
                    high = down;
                }
                up = further;
                down = back;
            }
            int atLow = over(byDay, low).signum();
            for (int i = 0; i < 60; i++) {
                BigDecimal middle = low.add(high).divide(BigDecimal.TWO, MathContext.DECIMAL64);
                if (over(byDay, middle).signum() == atLow) {
                    low = middle;
                } else {
                    high = middle;
                }
            }
        }
        BigDecimal grew = low.pow(days >= YEAR ? YEAR : days, EXACT);
        return grew.subtract(BigDecimal.ONE).movePointRight(2).setScale(1, RoundingMode.HALF_UP);
    }

    static final int YEAR = 365;

    /** What is over at the end when each dollar grows by {@code daily} a day: nothing at the right rate. */
    private static BigDecimal over(NavigableMap<LocalDate, BigDecimal> byDay, BigDecimal daily) {
        BigDecimal sum = BigDecimal.ZERO;
        LocalDate at = null;
        for (var e : byDay.entrySet()) {
            if (at != null) {
                sum = sum.multiply(daily.pow(Math.toIntExact(e.getKey().toEpochDay() - at.toEpochDay()),
                    MathContext.DECIMAL64), MathContext.DECIMAL64);
            }
            sum = sum.add(e.getValue(), MathContext.DECIMAL64);
            at = e.getKey();
        }
        return sum;
    }
}
