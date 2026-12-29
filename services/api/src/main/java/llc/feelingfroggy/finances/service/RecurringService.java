package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Recurring charges, found in the ledger rather than declared (M9, D-21).
 *
 * <p>Arithmetic, not a model: rows are grouped by a normalized merchant and direction, and a group
 * with three or more occurrences at a steady interval is a series. Every series carries its
 * evidence — how many times, the typical amount, the last date — and a status a person can act
 * on: upcoming, on track, missing (one due date passed), or ended (two). It is a way of reading;
 * the two things it writes are the person's own word on a series, that it is not recurring or
 * that it is ending.
 *
 * <p>Books held for someone else are left out on both sides: their cash cannot cover this
 * household's bills, and what recurs in them is not one of those bills.
 */
@Service
public class RecurringService {

    /**
     * One recurring thing, with its evidence.
     *
     * @param perMonth what it comes to in a month at its cadence, to the cent; null for money in, and for
     *     one that is missing or has stopped, because neither is in the monthly rate
     * @param missing what to say about one that did not come when it should have; null for any other
     */
    public record Series(String key, String label, String accountName, String direction, String cadence,
                         BigDecimal typicalAmount, boolean amountVaries, BigDecimal lastAmount,
                         LocalDate lastDate, LocalDate nextExpected, int occurrences, String status,
                         Ending ending, Missing missing, BigDecimal perMonth) {

        private Series withMissing(Missing said) {
            return new Series(key, label, accountName, direction, cadence, typicalAmount, amountVaries, lastAmount,
                lastDate, nextExpected, occurrences, status, ending, said, perMonth);
        }

        /** The same finding until it has been seen again and then goes missing again. */
        HiddenFindings.Finding missingFinding() {
            return HiddenFindings.Finding.of("missing_charge:" + key, "medium", lastDate);
        }

        private String missingText() {
            return label + " (" + dollars(typicalAmount) + " " + cadence + ") has not appeared since "
                + Dates.date(lastDate) + "; expected around " + Dates.date(nextExpected);
        }
    }

    /**
     * One that did not come, in the sentence every screen says it with.
     *
     * @param hidden the person's answer, while it still holds; null when it is not hidden
     */
    public record Missing(String key, String text, Hidden hidden) {
    }

    /**
     * The person's word that a series will stop, and how that stands.
     *
     * @param expectMore   how many more were expected, counted from {@code countedFrom}; null when a
     *                     day was given instead
     * @param nothingAfter the last day one is expected on; null when a number was given
     * @param countedFrom  the last occurrence on record when it was said
     * @param seenSince    how many have come since
     * @param left         how many are still expected, or null when a day was given
     * @param keptGoing    it came again after it should have stopped, so it is forecast as usual
     */
    public record Ending(Integer expectMore, LocalDate nothingAfter, LocalDate countedFrom, int seenSince,
                         Integer left, boolean keptGoing, String saidBy, Instant saidAt) {

        /** Whether the n-th occurrence from now (from 1), due on that day, is still expected. */
        private boolean expects(int n, LocalDate due) {
            return keptGoing || (nothingAfter == null ? n <= left : !due.isAfter(nothingAfter));
        }
    }

    private record SaidEnding(Integer expectMore, LocalDate nothingAfter, LocalDate countedFrom, String saidBy,
                              Instant saidAt) {
    }

    /** An expected occurrence inside the forecast window. */
    public record Expected(LocalDate date, String label, String accountName, String direction, BigDecimal amount) {
    }

    /**
     * Something that looks wrong: a duplicate, or an amount far from usual.
     *
     * @param key    the rows it is about, so it can be answered and stay answered
     * @param hidden the person's answer, while it still holds; null when it is not hidden
     */
    public record Anomaly(String kind, String severity, String text, LocalDate date, String key,
                          BigDecimal amount, Hidden hidden) {

        /**
         * The same finding while it is the same rows for the same money. What is usual for the
         * payee drifts with every new charge and changes nothing about this one.
         */
        HiddenFindings.Finding finding() {
            return HiddenFindings.Finding.of(key, severity, amount.stripTrailingZeros().toPlainString());
        }
    }

    public record Hidden(String note, String hiddenBy, Instant hiddenAt) {
    }

    /** A series the person said is not recurring, kept so it can be unsaid. */
    public record Muted(String key, String label) {
    }

    /**
     * @param monthlyRecurringOut what the found series add up to per month at their cadence,
     *     missing ones excluded — a rate, independent of the window, and each one's own added up
     * @param liquidCash the positive balances of checking, savings and cash accounts
     * @param runwayWeeks how many weeks that cash covers the monthly rate; null without both
     * @param forecast that cash at the end of each day of the window, today first, with what is
     *     expected taken off or added on its day; empty when there is no cash to start from
     * @param lowest the lowest of them, the first such day when there are several; null with none
     * @param shortfall when that is below zero, by how much and why, in a sentence; null otherwise
     */
    public record Report(List<Series> series, List<Expected> upcoming, List<Anomaly> anomalies,
                         BigDecimal expectedOut, BigDecimal expectedIn, int days,
                         BigDecimal monthlyRecurringOut, BigDecimal liquidCash, BigDecimal runwayWeeks,
                         List<Muted> muted, List<Balance> forecast, Balance lowest,
                         String shortfall) {
    }

    /** What the cash on hand would come to at the end of a day. */
    public record Balance(LocalDate date, BigDecimal amount) {
    }

    private record Row(long id, long accountId, String accountName, String description, String merchant,
                       String direction, BigDecimal amount, LocalDate date) {
    }

    private static final Pattern NOISE = Pattern.compile("[^A-Z ]+");
    private static final Pattern HOW_PAID =
        Pattern.compile("^(POINT OF SALE (WITHDRAWAL|DEPOSIT)|ACH (PAYMENT|DEPOSIT))\\b");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final BigDecimal CENT = new BigDecimal("0.01");
    private static final int HABITUAL_PAIRS = 3;
    static final String ENDED_AS_EXPECTED = "ended as expected";

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final HiddenFindings hiddenFindings;

    public RecurringService(JdbcTemplate jdbc, Clock clock, HiddenFindings hiddenFindings) {
        this.hiddenFindings = hiddenFindings;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The merchant, with digits, punctuation and trailing location noise stripped: the grouping key. */
    public static String merchantKey(String merchant, String description) {
        String source = merchant != null && !merchant.isBlank() ? merchant : description == null ? "" : description;
        String cleaned = SPACES.matcher(NOISE.matcher(source.toUpperCase(Locale.ROOT)).replaceAll(" ")).replaceAll(" ").strip();
        // How it was paid is not who was paid. Left in, every card purchase at a bank that writes
        // "Point Of Sale Withdrawal KROGER" shared the key "POINT OF SALE", and one person's
        // choice for one store would have been learned for all of them.
        String payee = HOW_PAID.matcher(cleaned).replaceFirst("").strip();
        if (!payee.isBlank()) {
            cleaned = payee;
        }
        // Letters left over from a reference like "MKTPL*2K3J4" are not words; drop the one-letter bits.
        var words = java.util.Arrays.stream(cleaned.split(" ")).filter(w -> w.length() > 1).toList();
        if (words.isEmpty()) {
            return cleaned.isBlank() ? "" : cleaned.split(" ")[0];
        }
        return String.join(" ", words.subList(0, Math.min(words.size(), 3)));
    }

    public Report report(Long userId, int days) {
        LocalDate today = LocalDate.now(clock);
        List<Row> rows = jdbc.query("""
            SELECT r.id, r.account_id, a.name AS account_name, r.description, r.merchant, r.direction,
                   r.amount, r.transaction_date
            FROM v_transaction_resolved r JOIN account a ON a.id = r.account_id
            WHERE r.user_id = ? AND r.transaction_date >= ? AND r.is_transfer = false AND r.pending = false
              AND r.ledger_entity_id NOT IN (SELECT id FROM ledger_entity WHERE kind = 'held')
            ORDER BY r.transaction_date, r.id
            """,
            (rs, i) -> new Row(rs.getLong("id"), rs.getLong("account_id"), rs.getString("account_name"),
                rs.getString("description"), rs.getString("merchant"), rs.getString("direction"),
                rs.getBigDecimal("amount"), rs.getObject("transaction_date", LocalDate.class)),
            userId, today.minusDays(400));

        Map<String, List<Row>> groups = new LinkedHashMap<>();
        for (Row row : rows) {
            String key = merchantKey(row.merchant(), row.description());
            if (key.isBlank()) {
                continue;
            }
            groups.computeIfAbsent(row.accountId() + "|" + row.direction() + "|" + key, k -> new ArrayList<>()).add(row);
        }

        Map<String, String> muted = new LinkedHashMap<>();
        jdbc.query("SELECT series_key, label FROM recurring_mute WHERE user_id = ? ORDER BY id",
            rs -> { muted.put(rs.getString("series_key"), rs.getString("label")); }, userId);

        Map<String, SaidEnding> endings = endings(userId);
        var series = new ArrayList<Series>();
        var anomalies = new ArrayList<Anomaly>();
        for (var entry : groups.entrySet()) {
            List<Row> group = entry.getValue();
            if (muted.containsKey(entry.getKey())) {
                continue;
            }
            anomalies.addAll(duplicatesIn(group));
            if (group.size() < 3) {
                continue;
            }
            Series s = seriesOf(entry.getKey(), group, today, endings.get(entry.getKey()));
            if (s != null) {
                series.add(s);
                anomalies.addAll(unusualAmount(group, s));
            }
        }
        series.sort(Comparator.comparing(Series::nextExpected, Comparator.nullsLast(Comparator.naturalOrder())));

        var upcoming = new ArrayList<Expected>();
        BigDecimal out = BigDecimal.ZERO;
        BigDecimal in = BigDecimal.ZERO;
        LocalDate horizon = today.plusDays(days);
        for (Series s : series) {
            if (s.nextExpected() == null || lapsed(s)) {
                continue;
            }
            LocalDate at = s.nextExpected().isBefore(today) ? today : s.nextExpected();
            // One that is late is drawn on today; whether it is still expected goes by its own day.
            LocalDate due = s.nextExpected();
            for (int n = 1; !at.isAfter(horizon) && (s.ending() == null || s.ending().expects(n, due)); n++) {
                upcoming.add(new Expected(at, s.label(), s.accountName(), s.direction(), s.typicalAmount()));
                if ("debit".equals(s.direction())) {
                    out = out.add(s.typicalAmount());
                } else {
                    in = in.add(s.typicalAmount());
                }
                LocalDate next = advance(at, s.cadence());
                if (!next.isAfter(at)) {
                    break;
                }
                at = next;
                due = advance(due, s.cadence());
            }
        }
        upcoming.sort(Comparator.comparing(Expected::date));
        anomalies.sort(Comparator.comparing(Anomaly::date).reversed());
        var hidden = hiddenFindings.active(userId);
        anomalies.replaceAll(a -> {
            var h = hidden.get(a.key());
            return h == null || !h.covers(a.finding()) ? a : new Anomaly(a.kind(), a.severity(), a.text(), a.date(),
                a.key(), a.amount(), new Hidden(h.note(), h.hiddenBy(), h.hiddenAt()));
        });
        series.replaceAll(s -> {
            if (!"missing".equals(s.status())) {
                return s;
            }
            var finding = s.missingFinding();
            var h = hidden.get(finding.key());
            return s.withMissing(new Missing(finding.key(), s.missingText(), h == null || !h.covers(finding) ? null
                : new Hidden(h.note(), h.hiddenBy(), h.hiddenAt())));
        });

        // The rate, not the window: what the found outflows add up to per month at their cadence.
        BigDecimal monthlyOut = BigDecimal.ZERO;
        for (Series s : series) {
            if (s.perMonth() != null) {
                monthlyOut = monthlyOut.add(s.perMonth());
            }
        }
        BigDecimal liquid = jdbc.queryForObject("""
            SELECT COALESCE(SUM(balance), 0) FROM v_account_balance
            WHERE user_id = ? AND account_type IN ('checking', 'savings', 'cash') AND balance > 0
              AND ledger_entity_id NOT IN (SELECT id FROM ledger_entity WHERE kind = 'held')
            """, BigDecimal.class, userId);
        BigDecimal runway = null;
        if (liquid != null && liquid.signum() > 0 && monthlyOut.signum() > 0) {
            BigDecimal perDay = monthlyOut.divide(new BigDecimal("30.4375"), 6, RoundingMode.HALF_UP);
            runway = liquid.divide(perDay, 6, RoundingMode.HALF_UP)
                .divide(BigDecimal.valueOf(7), 1, RoundingMode.HALF_UP);
        }
        List<Balance> forecast = liquid == null || liquid.signum() <= 0 ? List.of()
            : forecast(today, horizon, liquid, upcoming);
        Balance lowest = forecast.stream().min(Comparator.comparing(Balance::amount)).orElse(null);
        var mutedList = muted.entrySet().stream().map(e -> new Muted(e.getKey(), e.getValue())).toList();
        return new Report(series, upcoming, anomalies, out.setScale(2, RoundingMode.HALF_UP),
            in.setScale(2, RoundingMode.HALF_UP), days, monthlyOut,
            liquid == null ? BigDecimal.ZERO : liquid.setScale(2, RoundingMode.HALF_UP), runway, mutedList,
            forecast, lowest, shortfall(liquid, lowest, upcoming));
    }

    /** The expected charges come to more than there is: said with each figure that makes it so. */
    private static String shortfall(BigDecimal cash, Balance lowest, List<Expected> upcoming) {
        if (lowest == null || lowest.amount().signum() >= 0) {
            return null;
        }
        BigDecimal out = BigDecimal.ZERO;
        BigDecimal in = BigDecimal.ZERO;
        for (Expected e : upcoming) {
            if (e.date().isAfter(lowest.date())) {
                continue;
            }
            if ("debit".equals(e.direction())) {
                out = out.add(e.amount());
            } else {
                in = in.add(e.amount());
            }
        }
        return "By " + Dates.date(lowest.date()) + " the expected charges come to " + dollars(out) + ", which is "
            + dollars(lowest.amount().negate()) + " more than the " + dollars(cash) + " of cash on hand"
            + (in.signum() > 0 ? " and the " + dollars(in) + " expected in by then." : ".");
    }

    /** @param upcoming in the order of their dates, none before {@code today} or after {@code horizon} */
    private static List<Balance> forecast(LocalDate today, LocalDate horizon, BigDecimal start, List<Expected> upcoming) {
        var days = new ArrayList<Balance>();
        BigDecimal balance = start.setScale(2, RoundingMode.HALF_UP);
        int next = 0;
        for (LocalDate day = today; !day.isAfter(horizon); day = day.plusDays(1)) {
            for (; next < upcoming.size() && !upcoming.get(next).date().isAfter(day); next++) {
                Expected e = upcoming.get(next);
                balance = "debit".equals(e.direction()) ? balance.subtract(e.amount()) : balance.add(e.amount());
            }
            days.add(new Balance(day, balance));
        }
        return days;
    }

    /** Occurrences per month for a cadence. */
    static BigDecimal perMonth(String cadence) {
        return switch (cadence) {
            case "weekly" -> new BigDecimal("52").divide(BigDecimal.valueOf(12), 6, RoundingMode.HALF_UP);
            case "biweekly" -> new BigDecimal("26").divide(BigDecimal.valueOf(12), 6, RoundingMode.HALF_UP);
            case "quarterly" -> BigDecimal.ONE.divide(BigDecimal.valueOf(3), 6, RoundingMode.HALF_UP);
            case "yearly" -> BigDecimal.ONE.divide(BigDecimal.valueOf(12), 6, RoundingMode.HALF_UP);
            default -> BigDecimal.ONE;
        };
    }

    /** The person's word: this key is (or is again) not a recurring charge. */
    @org.springframework.transaction.annotation.Transactional
    public void setMuted(Long userId, String key, String label, boolean muted) {
        if (key == null || key.isBlank()) {
            throw new DomainRuleViolation("A series key is needed");
        }
        if (muted) {
            jdbc.update("""
                INSERT INTO recurring_mute (user_id, series_key, label) VALUES (?, ?, ?)
                ON CONFLICT (user_id, series_key) DO UPDATE SET label = COALESCE(EXCLUDED.label, recurring_mute.label)
                """, userId, key, label);
        } else {
            jdbc.update("DELETE FROM recurring_mute WHERE user_id = ? AND series_key = ?", userId, key);
        }
    }

    /**
     * The person's word that a series will stop. Give how many more are expected, or the last day
     * one is; both replace whatever was said before, and the count starts from the last one on
     * record now. The series has to be one that is found, or there is nothing to count from.
     */
    @org.springframework.transaction.annotation.Transactional
    public void setEnding(Long userId, String key, Integer expectMore, LocalDate nothingAfter, String saidBy) {
        if ((expectMore == null) == (nothingAfter == null)) {
            throw new DomainRuleViolation("Say how many more to expect, or the last day to expect one, not both.");
        }
        if (expectMore != null && (expectMore < 0 || expectMore > 60)) {
            throw new DomainRuleViolation("How many more is a number from 0 to 60.");
        }
        Series s = report(userId, 1).series().stream().filter(x -> x.key().equals(key)).findFirst()
            .orElseThrow(() -> new DomainRuleViolation("That is not one of the recurring series found."));
        if (nothingAfter != null && nothingAfter.isBefore(s.lastDate())) {
            throw new DomainRuleViolation(s.label() + " was last seen on " + Dates.date(s.lastDate())
                + ". Choose that day or a later one.");
        }
        jdbc.update("""
            INSERT INTO recurring_ending (user_id, series_key, label, expect_more, nothing_after, counted_from, said_by)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, series_key) DO UPDATE SET label = EXCLUDED.label,
                expect_more = EXCLUDED.expect_more, nothing_after = EXCLUDED.nothing_after,
                counted_from = EXCLUDED.counted_from, said_by = EXCLUDED.said_by, said_at = now()
            """, userId, key, s.label(), expectMore, nothingAfter, s.lastDate(), saidBy);
    }

    /** Not ending after all: forecast without a stop, and missing when it is missed. */
    @org.springframework.transaction.annotation.Transactional
    public void clearEnding(Long userId, String key) {
        if (jdbc.update("DELETE FROM recurring_ending WHERE user_id = ? AND series_key = ?", userId, key) == 0) {
            throw new DomainRuleViolation("Nobody has said that one is ending.");
        }
    }

    private Map<String, SaidEnding> endings(Long userId) {
        var found = new LinkedHashMap<String, SaidEnding>();
        jdbc.query("""
            SELECT series_key, expect_more, nothing_after, counted_from, said_by, said_at
            FROM recurring_ending WHERE user_id = ?
            """,
            rs -> {
                found.put(rs.getString("series_key"), new SaidEnding(rs.getObject("expect_more", Integer.class),
                    rs.getObject("nothing_after", LocalDate.class), rs.getObject("counted_from", LocalDate.class),
                    rs.getString("said_by"), rs.getObject("said_at", OffsetDateTime.class).toInstant()));
            }, userId);
        return found;
    }

    /** What was said, held against what has come since. One that came after its end kept going. */
    private static Ending endingOf(SaidEnding said, List<LocalDate> dates) {
        if (said == null) {
            return null;
        }
        int since = (int) dates.stream().filter(d -> d.isAfter(said.countedFrom())).count();
        Integer left = said.expectMore() == null ? null : Math.max(0, said.expectMore() - since);
        boolean keptGoing = said.expectMore() != null ? since > said.expectMore()
            : dates.get(dates.size() - 1).isAfter(said.nothingAfter());
        return new Ending(said.expectMore(), said.nothingAfter(), said.countedFrom(), since, left, keptGoing,
            said.saidBy(), said.saidAt());
    }

    private Series seriesOf(String key, List<Row> group, LocalDate today, SaidEnding said) {
        var dates = group.stream().map(Row::date).distinct().sorted().toList();
        if (dates.size() < 3) {
            return null;
        }
        var intervals = new ArrayList<Long>();
        for (int i = 1; i < dates.size(); i++) {
            intervals.add(ChronoUnit.DAYS.between(dates.get(i - 1), dates.get(i)));
        }
        long median = medianLong(intervals);
        String cadence = cadenceOf(median);
        if (cadence == null) {
            return null;
        }
        long tolerance = Math.max(2, Math.round(median * 0.2));
        long steady = intervals.stream().filter(d -> Math.abs(d - median) <= tolerance).count();
        if (steady * 100 < intervals.size() * 60L) {
            return null;
        }
        var amounts = group.stream().map(Row::amount).sorted().toList();
        BigDecimal typical = medianDecimal(amounts).setScale(2, RoundingMode.HALF_UP);
        boolean varies = amounts.stream().anyMatch(a -> deviates(a, typical, new BigDecimal("0.25")));
        Row last = group.get(group.size() - 1);
        LocalDate next = advance(last.date(), cadence);
        long grace = switch (cadence) {
            case "weekly", "biweekly" -> 3;
            case "monthly" -> 5;
            default -> 10;
        };
        // Missed once is news: something may have failed, or been cancelled without meaning to.
        // Missed twice running is not news any more, it is a charge that stopped, and saying
        // "missing" about it every day for a year buries the one that went missing last week.
        String status = advance(next, cadence).isBefore(today.minusDays(grace)) ? "ended"
            : next.isBefore(today.minusDays(grace)) ? "missing"
            : !next.isAfter(today.plusDays(14)) ? "upcoming" : "on track";
        // Said to be ending, and every one that was still expected has come or its day has gone by.
        // That is not news. A miss with another still to come is, and stays "missing".
        Ending ending = endingOf(said, dates);
        if (ending != null) {
            LocalDate due = next;
            int n = 1;
            while (ending.expects(n, due) && due.isBefore(today.minusDays(grace))) {
                due = advance(due, cadence);
                n++;
            }
            if (!ending.expects(n, due)) {
                status = ENDED_AS_EXPECTED;
            }
        }
        String label = mostCommon(group.stream().map(r -> r.merchant() != null && !r.merchant().isBlank()
            ? r.merchant() : r.description()).toList());
        return new Series(key, label, last.accountName(), last.direction(), cadence, typical, varies,
            last.amount().setScale(2, RoundingMode.HALF_UP), last.date(), next, dates.size(), status, ending, null,
            "debit".equals(last.direction()) && !lapsed(status)
                ? typical.multiply(perMonth(cadence)).setScale(2, RoundingMode.HALF_UP) : null);
    }

    /** Not arriving any more, whether it has just been missed or has stopped: in no forecast. */
    private static boolean lapsed(Series s) {
        return lapsed(s.status());
    }

    private static boolean lapsed(String status) {
        return "missing".equals(status) || "ended".equals(status) || ENDED_AS_EXPECTED.equals(status);
    }

    /**
     * Same amount, same payee, within two days. Three or more such pairs from one payee is not a
     * run of mistakes, it is how that payee bills — a shop's own till, a vending machine, a bus
     * fare — and flagging every one of them hid the single double charge this exists to catch.
     */
    private List<Anomaly> duplicatesIn(List<Row> group) {
        var found = new ArrayList<Anomaly>();
        for (int i = 1; i < group.size(); i++) {
            Row a = group.get(i - 1);
            Row b = group.get(i);
            if (a.amount().compareTo(b.amount()) == 0 && ChronoUnit.DAYS.between(a.date(), b.date()) <= 2
                && a.id() != b.id()) {
                found.add(new Anomaly("duplicate", "high", "Possible duplicate: " + label(b) + " for "
                    + dollars(b.amount()) + " on " + Dates.date(a.date())
                    + " and again on " + Dates.date(b.date()), b.date(),
                    "duplicate:" + a.id() + ":" + b.id(), b.amount(), null));
            }
        }
        return found.size() >= HABITUAL_PAIRS ? List.of() : found;
    }

    private List<Anomaly> unusualAmount(List<Row> group, Series s) {
        Row last = group.get(group.size() - 1);
        BigDecimal typical = s.typicalAmount();
        if (typical.signum() == 0) {
            return List.of();
        }
        BigDecimal ratio = last.amount().divide(typical, 4, RoundingMode.HALF_UP);
        boolean big = ratio.compareTo(new BigDecimal("1.5")) >= 0
            && last.amount().subtract(typical).compareTo(new BigDecimal("5")) > 0;
        if (!big) {
            return List.of();
        }
        return List.of(new Anomaly("unusual_amount", "medium", label(last) + " was " + dollars(last.amount())
            + " on " + Dates.date(last.date()) + ", usually about " + dollars(typical), last.date(),
            "unusual_amount:" + last.id(), last.amount(), null));
    }

    public static String cadenceOf(long medianDays) {
        if (medianDays >= 6 && medianDays <= 8) return "weekly";
        if (medianDays >= 13 && medianDays <= 15) return "biweekly";
        if (medianDays >= 27 && medianDays <= 33) return "monthly";
        if (medianDays >= 84 && medianDays <= 96) return "quarterly";
        if (medianDays >= 355 && medianDays <= 375) return "yearly";
        return null;
    }

    static LocalDate advance(LocalDate from, String cadence) {
        return switch (cadence) {
            case "weekly" -> from.plusWeeks(1);
            case "biweekly" -> from.plusWeeks(2);
            case "monthly" -> from.plusMonths(1);
            case "quarterly" -> from.plusMonths(3);
            case "yearly" -> from.plusYears(1);
            default -> from;
        };
    }

    private static boolean deviates(BigDecimal amount, BigDecimal typical, BigDecimal fraction) {
        if (typical.signum() == 0) {
            return amount.signum() != 0;
        }
        return amount.subtract(typical).abs().divide(typical, 4, RoundingMode.HALF_UP).compareTo(fraction) > 0;
    }

    private static long medianLong(List<Long> values) {
        var sorted = values.stream().sorted().toList();
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static BigDecimal medianDecimal(List<BigDecimal> sorted) {
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
            : sorted.get(n / 2 - 1).add(sorted.get(n / 2)).divide(BigDecimal.valueOf(2), 4, RoundingMode.HALF_UP);
    }

    private static String mostCommon(List<String> values) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String v : values) {
            counts.merge(v.strip(), 1, Integer::sum);
        }
        return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
    }

    private static String label(Row row) {
        return row.merchant() != null && !row.merchant().isBlank() ? row.merchant() : row.description();
    }

    private static String dollars(BigDecimal amount) {
        // With the thousands separator, as every screen writes money: "$1800.00" beside "$1,800.00"
        // on the same page read as two different habits.
        return "$" + String.format(java.util.Locale.US, "%,.2f", amount);
    }

    static BigDecimal cents(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).max(CENT.negate());
    }
}
