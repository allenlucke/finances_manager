package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import llc.feelingfroggy.finances.ai.ParsedMovement;
import llc.feelingfroggy.finances.ai.ParsedTransaction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Holds a history's dollars against the ledger's, month by month, when its shares are kept and its
 * money is not because the ledger has it from another file.
 *
 * <p>The two files can count differently and both be right. One dates a contribution by the pay and the
 * other by the purchase, and one can leave dividends or fees out. So the file is added up each of those
 * ways, and the way that leaves the fewest months apart is the one compared, and what it leaves out is
 * said. A month that differs is a caution and stops nothing: neither figure is known to be the wrong one.
 *
 * <p>Money dated June 30 in one and July 1 in the other makes two months differ by opposite amounts. That
 * is a difference in dates and not in dollars, so those months are counted in a sentence and not named.
 *
 * <p>The ledger's months cannot be split into dividends, fees and the rest. So "it does not list dividends"
 * is only ever inferred, and one month that agrees with them counted and not without them disproves it.
 */
@Service
public class LedgerDollarsService {

    /** Dollars split over several funds are rounded for each. */
    private static final BigDecimal A_DOLLAR = BigDecimal.ONE;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMM uuuu", Locale.US);

    private final JdbcTemplate jdbc;

    public LedgerDollarsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @param flow {@code put_in}, {@code income} or {@code fee}, or null when the file does not say */
    record Dollars(LocalDate traded, LocalDate paid, String flow, BigDecimal signed) {
        static Dollars of(ParsedMovement m) {
            return new Dollars(m.tradeDate(), m.payDate() == null ? m.tradeDate() : m.payDate(), m.flow(), m.dollars());
        }

        static Dollars of(ParsedTransaction t) {
            return new Dollars(t.transactionDate(), t.transactionDate(), null,
                "debit".equals(t.direction()) ? t.amount().negate() : t.amount());
        }
    }

    /** @param known the ledger has money for the account in the months the file has */
    record Compared(boolean known, List<String> notes) {
    }

    /**
     * @param dated the months that differ only because money is dated the other side of a month's end, each
     *              with the months it comes to the same with
     * @param apart the months that differ and are not explained by that
     */
    private record Way(boolean byPay, List<String> without, TreeMap<YearMonth, BigDecimal> months,
                       TreeSet<YearMonth> compared, Map<YearMonth, List<YearMonth>> dated, List<YearMonth> apart) {

        /** Whether this leaves out all that the other does and more, with the same dates. */
        boolean leavesOutMoreThan(Way other) {
            return byPay == other.byPay && without.size() > other.without.size() && without.containsAll(other.without);
        }

        /**
         * Whether every month that differs here differs there too. One explained there by its dates has to be
         * explained by the same months here, or two differences that only happen to cancel would do.
         */
        boolean differsOnlyWhere(Way fuller) {
            return fuller.apart.containsAll(apart) && dated.entrySet().stream().allMatch(e ->
                fuller.apart.contains(e.getKey()) || e.getValue().equals(fuller.dated.get(e.getKey())));
        }
    }

    Compared compare(Long accountId, String name, Collection<Dollars> file) {
        var ledger = new TreeMap<YearMonth, BigDecimal>();
        jdbc.query("""
            SELECT date_trunc('month', transaction_date)::date AS month, SUM(signed_amount) AS amount
            FROM v_transaction_resolved WHERE account_id = ? GROUP BY 1
            """, rs -> {
                ledger.put(YearMonth.from(rs.getObject("month", LocalDate.class)), rs.getBigDecimal("amount"));
            }, accountId);

        var ways = new ArrayList<Way>();
        for (boolean byPay : new boolean[] {false, true}) {
            var everything = months(file, byPay, List.of());
            if (everything.isEmpty()) {
                return new Compared(false, List.of());
            }
            for (var without : List.of(List.<String>of(), List.of("income"), List.of("fee"), List.of("income", "fee"))) {
                if (without.stream().allMatch(flow -> file.stream().anyMatch(d -> flow.equals(d.flow())))) {
                    ways.add(way(months(file, byPay, without), everything, ledger, byPay, without));
                }
            }
        }
        // A month that agrees with a flow counted and not without it shows the ledger lists that flow. So a
        // month named by a way that leaves one out is a month that differs whether or not it is counted.
        // Of the ways left, one that leaves something out has to do better and not only as well.
        Way best = ways.stream()
            .filter(way -> ways.stream().filter(way::leavesOutMoreThan)
                .allMatch(way::differsOnlyWhere))
            .min(Comparator.<Way>comparingInt(way -> way.apart().size())
                .thenComparingInt(way -> way.without().size())
                .thenComparingInt(way -> way.dated().size()))
            .orElseThrow();
        if (best.compared().stream().noneMatch(ledger::containsKey)) {
            return new Compared(false, List.of());
        }

        String leftOut = String.join(" or ", best.without().stream()
            .map(flow -> "fee".equals(flow) ? "fees" : "dividends").toList());
        var everything = months(file, best.byPay(), List.of());
        var notes = new ArrayList<String>();
        for (YearMonth month : best.apart()) {
            notes.add(name + ", " + month.format(MONTH) + ": this file has " + money(best.months().get(month))
                + (amount(best.months(), month).compareTo(amount(everything, month)) == 0 ? ""
                    : " without its " + leftOut)
                + " and the ledger has " + money(ledger.get(month)) + ". Nothing was changed.");
        }
        if (!best.dated().isEmpty()) {
            notes.add("In " + best.dated().size() + " months some of its dollars are dated the other side of a month's"
                + " end from the ledger's, and come to the same once those months are added together.");
        }
        int same = best.compared().size() - best.apart().size() - best.dated().size();
        if (best.apart().isEmpty() && best.dated().isEmpty()) {
            notes.add("Its dollars are the ledger's in " + (same == 1 ? "the 1 month" : "each of the " + same + " months")
                + " it has money for.");
        } else if (same > 0) {
            notes.add("In the other " + (same == 1 ? "month" : same + " months") + " its dollars are the ledger's.");
        }
        if (!best.without().isEmpty()) {
            notes.add("The ledger does not seem to list " + leftOut + " for " + name
                + ", so this file's were left out of that comparison.");
        }
        return new Compared(true, notes);
    }

    /** The file's dollars by month, counted one way. */
    private static TreeMap<YearMonth, BigDecimal> months(Collection<Dollars> file, boolean byPay, List<String> without) {
        var months = new TreeMap<YearMonth, BigDecimal>();
        // A trade inside the account puts nothing in and takes nothing out, and its flow says neither.
        boolean says = file.stream().anyMatch(d -> d.flow() != null);
        file.stream().filter(d -> d.signed().signum() != 0 && (d.flow() != null || !says)
                && !(d.flow() != null && without.contains(d.flow())))
            .forEach(d -> months.merge(YearMonth.from(byPay ? d.paid() : d.traded()), d.signed(), BigDecimal::add));
        return months;
    }

    /**
     * @param everything the file with nothing left out. Its first and last months bound every way, or a way
     *                   that left out the only row of the last month would be spared comparing that month.
     */
    private static Way way(TreeMap<YearMonth, BigDecimal> months, TreeMap<YearMonth, BigDecimal> everything,
                           TreeMap<YearMonth, BigDecimal> ledger, boolean byPay, List<String> without) {
        var compared = new TreeSet<>(months.keySet());
        compared.addAll(ledger.subMap(everything.firstKey(), true, everything.lastKey(), true).keySet());
        var differences = new TreeMap<YearMonth, BigDecimal>();
        compared.forEach(m -> differences.put(m, amount(months, m).subtract(amount(ledger, m))));

        var dated = new TreeMap<YearMonth, List<YearMonth>>();
        var apart = new ArrayList<YearMonth>();
        for (YearMonth month : compared) {
            if (!differs(amount(differences, month)) || dated.containsKey(month)) {
                continue;
            }
            var run = datedAcross(month, differences, months, ledger);
            if (run.isEmpty()) {
                apart.add(month);
            }
            run.forEach(m -> dated.put(m, run));
        }
        return new Way(byPay, without, months, compared, dated, apart);
    }

    /**
     * The months from this one that differ and together come to nothing, or none. Two months is money
     * dated across one month's end, and three is money dated across both ends of the middle one, which may
     * itself agree when as much came in as went out. A longer run is not taken: given enough months,
     * differences that have nothing to do with each other add up to nothing.
     */
    private static List<YearMonth> datedAcross(YearMonth first, TreeMap<YearMonth, BigDecimal> differences,
                                               TreeMap<YearMonth, BigDecimal> file, TreeMap<YearMonth, BigDecimal> ledger) {
        YearMonth second = first.plusMonths(1);
        YearMonth third = first.plusMonths(2);
        BigDecimal two = amount(differences, first).add(amount(differences, second));
        if (differs(amount(differences, second)) && !differs(two)) {
            return List.of(first, second);
        }
        if (!differs(amount(differences, third)) || differs(two.add(amount(differences, third)))) {
            return List.of();
        }
        if (differs(amount(differences, second))) {
            return List.of(first, second, third);
        }
        return file.containsKey(second) && ledger.containsKey(second) ? List.of(first, third) : List.of();
    }

    private static boolean differs(BigDecimal difference) {
        return difference.abs().compareTo(A_DOLLAR) > 0;
    }

    private static BigDecimal amount(TreeMap<YearMonth, BigDecimal> months, YearMonth month) {
        return months.getOrDefault(month, BigDecimal.ZERO);
    }

    /**
     * Whether the account has money on record in these days that is none of these rows. A file whose rows
     * are worded its own way cannot be matched to it row by row, and would count it all again.
     */
    boolean hasOther(Long accountId, LocalDate from, LocalDate to, Collection<String> keys) {
        return Boolean.TRUE.equals(jdbc.query(connection -> {
            var s = connection.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM transaction t
                               WHERE t.account_id = ? AND t.deleted_at IS NULL AND t.transaction_date BETWEEN ? AND ?
                                 AND t.dedupe_key <> ALL (?)
                                 AND NOT EXISTS (SELECT 1 FROM transaction_bank_key b
                                                 WHERE b.transaction_id = t.id AND b.dedupe_key = ANY (?)))
                """);
            var array = connection.createArrayOf("text", keys.toArray());
            s.setLong(1, accountId);
            s.setDate(2, Date.valueOf(from));
            s.setDate(3, Date.valueOf(to));
            s.setArray(4, array);
            s.setArray(5, array);
            return s;
        }, rs -> rs.next() && rs.getBoolean(1)));
    }

    private static String money(BigDecimal amount) {
        BigDecimal cents = (amount == null ? BigDecimal.ZERO : amount).setScale(2, RoundingMode.HALF_UP);
        return (cents.signum() < 0 ? "-" : "") + String.format(Locale.US, "$%,.2f", cents.abs());
    }
}
