package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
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

    private record Way(List<String> without, TreeMap<YearMonth, BigDecimal> months,
                       List<YearMonth> apart) {
    }

    Compared compare(Long accountId, String name, Collection<Dollars> file) {
        var ledger = new TreeMap<YearMonth, BigDecimal>();
        jdbc.query("""
            SELECT date_trunc('month', transaction_date)::date AS month, SUM(signed_amount) AS amount
            FROM v_transaction_resolved WHERE account_id = ? GROUP BY 1
            """, rs -> {
                ledger.put(YearMonth.from(rs.getObject("month", LocalDate.class)), rs.getBigDecimal("amount"));
            }, accountId);

        // Everything the file has comes first, so another way has to do better and not only as well.
        Way best = null;
        for (var without : List.of(List.<String>of(), List.of("income"), List.of("fee"), List.of("income", "fee"))) {
            if (!without.stream().allMatch(flow -> file.stream().anyMatch(d -> flow.equals(d.flow())))) {
                continue;
            }
            for (boolean byPay : new boolean[] {false, true}) {
                Way way = way(file, ledger, byPay, without);
                if (best == null || way.apart().size() < best.apart().size()) {
                    best = way;
                }
            }
        }
        if (best == null || best.months().isEmpty()) {
            return new Compared(false, List.of());
        }
        var months = months(best.months(), ledger);
        if (months.stream().noneMatch(ledger::containsKey)) {
            return new Compared(false, List.of());
        }

        var notes = new ArrayList<String>();
        for (YearMonth month : best.apart()) {
            notes.add(name + ", " + month.format(MONTH) + ": this file has " + money(best.months().get(month))
                + " and the ledger has " + money(ledger.get(month)) + ". Nothing was changed.");
        }
        int same = months.size() - best.apart().size();
        if (best.apart().isEmpty()) {
            notes.add("Its dollars are the ledger's in " + (same == 1 ? "the 1 month" : "each of the " + same + " months")
                + " it has money for.");
        } else if (same > 0) {
            notes.add("In the other " + (same == 1 ? "month" : same + " months") + " its dollars are the ledger's.");
        }
        if (!best.without().isEmpty()) {
            notes.add("The ledger does not seem to list " + String.join(" or ", best.without().stream()
                .map(flow -> "fee".equals(flow) ? "fees" : "dividends").toList())
                + " for " + name + ", so this file's were left out of that comparison.");
        }
        return new Compared(true, notes);
    }

    private static Way way(Collection<Dollars> file, TreeMap<YearMonth, BigDecimal> ledger, boolean byPay,
                           List<String> without) {
        var months = new TreeMap<YearMonth, BigDecimal>();
        // A trade inside the account puts nothing in and takes nothing out, and its flow says neither.
        boolean says = file.stream().anyMatch(d -> d.flow() != null);
        file.stream().filter(d -> d.signed().signum() != 0 && (d.flow() != null || !says)
                && !(d.flow() != null && without.contains(d.flow())))
            .forEach(d -> months.merge(YearMonth.from(byPay ? d.paid() : d.traded()), d.signed(), BigDecimal::add));
        List<YearMonth> apart = months(months, ledger).stream()
            .filter(m -> months.getOrDefault(m, BigDecimal.ZERO).subtract(ledger.getOrDefault(m, BigDecimal.ZERO)).abs()
                .compareTo(A_DOLLAR) > 0).toList();
        return new Way(without, months, apart);
    }

    /** Every month from the file's first to its last that either of them has money in. */
    private static TreeSet<YearMonth> months(TreeMap<YearMonth, BigDecimal> file, TreeMap<YearMonth, BigDecimal> ledger) {
        var months = new TreeSet<YearMonth>(file.keySet());
        if (!file.isEmpty()) {
            months.addAll(ledger.subMap(file.firstKey(), true, file.lastKey(), true).keySet());
        }
        return months;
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
