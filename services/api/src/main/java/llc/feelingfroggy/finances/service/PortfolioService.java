package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.repo.SecurityRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The household's investments as a whole: every open brokerage and retirement account's newest
 * positions file, put together by security.
 *
 * <p>The values are the files' own and never a quote: a price is not money. Books held for someone else
 * are in none of the figures, and their total is named apart.
 *
 * <p>Nothing here guesses what a holding is ({@code v_investment_holding} says whose word it is). One
 * that nobody has said is never taken for a company, and is counted in a sentence.
 *
 * <p>This is the only place these figures and their sentences are made. The digest passes on
 * {@link #concentrations} as it stands.
 */
@Service
public class PortfolioService {

    /** A company at more than this share of the whole is worth a look, and at more than the second a closer one. */
    private static final BigDecimal LARGE = new BigDecimal("10.0");
    private static final BigDecimal VERY_LARGE = new BigDecimal("25.0");
    /** How many points it may grow by and still be what was hidden. */
    static final BigDecimal SLACK = new BigDecimal("2.0");
    /** A holding this far below its cost, or further, is listed. */
    private static final BigDecimal BELOW_BY = new BigDecimal("100.00");
    /** The wash sale rule's days. */
    private static final int WASH_DAYS = 30;

    private final JdbcTemplate jdbc;
    private final SecurityRepository securities;
    private final SymbolService symbols;
    private final Clock clock;

    public PortfolioService(JdbcTemplate jdbc, SecurityRepository securities, SymbolService symbols, Clock clock) {
        this.jdbc = jdbc;
        this.securities = securities;
        this.symbols = symbols;
        this.clock = clock;
    }

    /** @param share of the total, in percent to one decimal; null when the total is not above zero */
    public record Part(BigDecimal value, BigDecimal share) {
    }

    /**
     * One security over every account that has it.
     *
     * @param kind {@code equity} (a company), {@code etf}, {@code mutual_fund}, {@code bond},
     *     {@code crypto}, {@code cash} or {@code unknown}
     * @param kindFrom whose word that is: {@code file} (cash only), {@code person}, or {@code source}, the
     *     price source's own name for it; null when it is not known
     * @param saidBy who said it, {@code person} or {@code assistant}, when it is somebody's word
     * @param sourceName what the price source calls it; null when it has not said
     * @param accounts how many accounts hold it
     */
    public record Held(Long securityId, String symbol, String name, boolean cash, String kind, String kindFrom,
                       String saidBy, Instant saidAt, String sourceName, BigDecimal value, BigDecimal share,
                       int accounts, BigDecimal taxable, BigDecimal retirement) {
    }

    /**
     * One taxable account's holding that is worth less than was paid for it, by its file.
     *
     * @param difference value less cost, so below zero
     * @param addedOn the latest day in the last 30 that shares of it were added in any of the household's
     *     accounts; null when none is on record
     * @param added that in a sentence; null with it
     */
    public record Below(Long securityId, String symbol, String name, Long accountId, String accountName,
                        BigDecimal value, BigDecimal cost, BigDecimal difference, LocalDate addedOn, String added) {
    }

    /**
     * @param total null when no account of the household's has a positions file, which is not zero
     * @param nothing why there is no total, in a sentence; null when there is one
     * @param by where the values are from: "by the positions files of Dec 22, 2026"
     * @param heldForOthers someone else's money, in none of the other figures
     * @param largestCompany the largest holding known to be a company; null when none is
     * @param companies every holding known to be a company, together
     * @param cash not invested, inside these accounts
     * @param notKnown the holdings nobody has said the kind of, counted; null when there are none
     * @param withoutFile investment accounts with no positions file, so in none of this; null when there are none
     * @param belowCost furthest below first
     * @param costUnknown taxable holdings whose file gives no cost, so not compared; null when there are none
     */
    public record Portfolio(BigDecimal total, String nothing, LocalDate oldestFile, LocalDate newestFile, String by,
                            BigDecimal heldForOthers, Held largestCompany, Part companies, Part cash, Part taxable,
                            Part retirement, List<Held> holdings, String notKnown, String withoutFile,
                            List<Below> belowCost, String costUnknown) {
    }

    /** One company that is a large share of the whole. */
    public record Concentration(Long securityId, BigDecimal share, String severity, String text) {
    }

    private record Row(long accountId, String accountName, boolean isTaxable, boolean others, Long securityId,
                       String symbol, String name, boolean cash, LocalDate asOf, BigDecimal value, BigDecimal cost,
                       String kind, String kindFrom, String saidBy, Instant saidAt, String sourceName) {
    }

    @Transactional(readOnly = true)
    public Portfolio portfolio(Long userId) {
        List<Row> all = rows(userId);
        List<Row> mine = all.stream().filter(r -> !r.others()).toList();
        BigDecimal others = sum(all, Row::others);
        String withoutFile = withoutFile(userId);
        if (mine.isEmpty()) {
            return new Portfolio(null, "No positions file has been brought in for the household's investment accounts yet.",
                null, null, null, others, null, null, null, null, null, List.of(), null, withoutFile, List.of(), null);
        }
        BigDecimal total = sum(mine, r -> true);
        List<Held> holdings = holdings(mine, total);
        return new Portfolio(total, null, oldest(mine), newest(mine), by(mine), others,
            holdings.stream().filter(PortfolioService::isCompany).findFirst().orElse(null),
            part(mine, r -> "equity".equals(r.kind()), total), part(mine, Row::cash, total),
            part(mine, Row::isTaxable, total), part(mine, r -> !r.isTaxable(), total), holdings,
            notKnown(holdings), withoutFile, belowCost(userId, mine), costUnknown(mine));
    }

    /** Every company that is more than a tenth of the whole, the largest first. */
    @Transactional(readOnly = true)
    public List<Concentration> concentrations(Long userId) {
        List<Row> mine = rows(userId).stream().filter(r -> !r.others()).toList();
        BigDecimal total = sum(mine, r -> true);
        // By the share as it is written on the screen, so that the two never disagree.
        return holdings(mine, total).stream()
            .filter(h -> isCompany(h) && h.share() != null && h.share().compareTo(LARGE) > 0)
            .map(h -> new Concentration(h.securityId(), h.share(),
                h.share().compareTo(VERY_LARGE) > 0 ? "medium" : "low",
                h.symbol() + " is " + h.share().toPlainString() + "% of the household's investments: "
                    + dollars(h.value()) + " of " + dollars(total) + ", " + by(mine) + "."))
            .toList();
    }

    /** @return false when the person has no such security */
    @Transactional
    public boolean say(Long userId, Long securityId, String kind, String by) {
        var security = securities.findById(securityId).filter(s -> s.getUserId().equals(userId));
        security.ifPresent(s -> {
            s.sayType(kind, by, Instant.now(clock));
            // Read back by SQL in the same request.
            securities.saveAndFlush(s);
        });
        return security.isPresent();
    }

    // ---------- the parts ----------

    private static boolean isCompany(Held h) {
        return "equity".equals(h.kind());
    }

    /** The largest first. */
    private static List<Held> holdings(List<Row> mine, BigDecimal total) {
        Map<Long, List<Row>> bySecurity = mine.stream()
            .collect(Collectors.groupingBy(Row::securityId, LinkedHashMap::new, Collectors.toList()));
        return bySecurity.values().stream().map(rows -> {
            Row one = rows.getFirst();
            BigDecimal value = sum(rows, r -> true);
            return new Held(one.securityId(), one.symbol(), one.name(), one.cash(), one.kind(), one.kindFrom(),
                one.saidBy(), one.saidAt(), one.sourceName(), value, share(value, total), rows.size(),
                sum(rows, Row::isTaxable), sum(rows, r -> !r.isTaxable()));
        }).sorted(Comparator.comparing(Held::value).reversed().thenComparing(Held::symbol)).toList();
    }

    private static String notKnown(List<Held> holdings) {
        List<Held> unknown = holdings.stream().filter(h -> "unknown".equals(h.kind())).toList();
        if (unknown.isEmpty()) {
            return null;
        }
        BigDecimal worth = unknown.stream().map(Held::value).reduce(BigDecimal.ZERO, BigDecimal::add);
        return (unknown.size() == 1 ? "1 holding worth " + dollars(worth) + " is"
            : unknown.size() + " holdings worth " + dollars(worth) + " are")
            + " not known to be a company or a fund.";
    }

    /** Facts about what the files say. What to do about any of it is the person's business. */
    private List<Below> belowCost(Long userId, List<Row> mine) {
        LocalDate today = LocalDate.now(clock);
        var latest = new LinkedHashMap<Long, SymbolService.Trade>();
        var below = new ArrayList<Below>();
        mine.stream()
            .filter(r -> r.isTaxable() && !r.cash() && r.cost() != null
                && r.cost().subtract(r.value()).compareTo(BELOW_BY) >= 0)
            .sorted(Comparator.comparing((Row r) -> r.value().subtract(r.cost())).thenComparing(Row::symbol))
            .forEach(r -> {
                if (!latest.containsKey(r.securityId())) {
                    latest.put(r.securityId(), lastAdded(userId, r.symbol(), today));
                }
                var added = latest.get(r.securityId());
                below.add(new Below(r.securityId(), r.symbol(), r.name(), r.accountId(), r.accountName(), r.value(),
                    r.cost(), r.value().subtract(r.cost()), added == null ? null : added.date(),
                    added == null ? null : "Shares of " + r.symbol() + " were added on " + Dates.date(added.date())
                        + " in " + added.accountName() + ", which is in the last " + WASH_DAYS + " days."));
            });
        return below;
    }

    /**
     * The newest purchase, reinvested dividend or move in of a security in the last 30 days, in any of the
     * household's accounts. The symbol's own page reads the histories the same way, so a row that names a
     * fund in words, or by an earlier ticker, is counted here when it is there.
     */
    private SymbolService.Trade lastAdded(Long userId, String symbol, LocalDate today) {
        return symbols.owned(userId, symbol).trades().stream()
            .filter(t -> !t.heldForOthers() && ("buy".equals(t.kind()) || "in".equals(t.kind()))
                && !t.date().isBefore(today.minusDays(WASH_DAYS)) && !t.date().isAfter(today))
            .max(Comparator.comparing(SymbolService.Trade::date)).orElse(null);
    }

    private static String costUnknown(List<Row> mine) {
        List<String> unknown = mine.stream().filter(r -> r.isTaxable() && !r.cash() && r.cost() == null)
            .map(r -> r.symbol() + " in " + r.accountName()).sorted().toList();
        return unknown.isEmpty() ? null
            : (unknown.size() == 1 ? "1 taxable holding has no cost in its file, so it is not compared: "
                : unknown.size() + " taxable holdings have no cost in their files, so they are not compared: ")
                + String.join(", ", unknown) + ".";
    }

    private String withoutFile(Long userId) {
        List<String> names = jdbc.queryForList("""
            SELECT a.name FROM account a JOIN ledger_entity e ON e.id = a.ledger_entity_id
            WHERE a.user_id = ? AND a.is_active AND a.account_type IN ('brokerage', 'retirement') AND e.kind <> 'held'
              AND NOT EXISTS (SELECT 1 FROM holding h WHERE h.account_id = a.id)
            ORDER BY a.name
            """, String.class, userId);
        return names.isEmpty() ? null
            : (names.size() == 1 ? "1 investment account has no positions file, so it is in none of this: "
                : names.size() + " investment accounts have no positions file, so they are in none of this: ")
                + String.join(", ", names) + ".";
    }

    // ---------- figures and words ----------

    private static Part part(List<Row> rows, Predicate<Row> which, BigDecimal total) {
        BigDecimal value = sum(rows, which);
        return new Part(value, share(value, total));
    }

    private static BigDecimal sum(Collection<Row> rows, Predicate<Row> which) {
        return rows.stream().filter(which).map(Row::value).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal share(BigDecimal value, BigDecimal total) {
        return total.signum() <= 0 ? null : value.movePointRight(2).divide(total, 1, RoundingMode.HALF_UP);
    }

    private static LocalDate oldest(List<Row> rows) {
        return rows.stream().map(Row::asOf).min(Comparator.naturalOrder()).orElseThrow();
    }

    private static LocalDate newest(List<Row> rows) {
        return rows.stream().map(Row::asOf).max(Comparator.naturalOrder()).orElseThrow();
    }

    private static String by(List<Row> rows) {
        LocalDate oldest = oldest(rows);
        LocalDate newest = newest(rows);
        return "by the positions files of " + Dates.date(oldest)
            + (oldest.equals(newest) ? "" : " to " + Dates.date(newest));
    }

    private static String dollars(BigDecimal amount) {
        return (amount.signum() < 0 ? "-$" : "$") + String.format(Locale.US, "%,.2f", amount.abs());
    }

    private List<Row> rows(Long userId) {
        return jdbc.query("""
            SELECT account_id, account_name, account_type, held_for_others, security_id, symbol, security_name,
                   is_cash, as_of, market_value, cost_basis, kind, kind_from, type_said_by, type_said_at, source_name
            FROM v_investment_holding WHERE user_id = ? ORDER BY symbol, account_id
            """, (rs, i) -> {
                var said = rs.getObject("type_said_at", OffsetDateTime.class);
                return new Row(rs.getLong("account_id"), rs.getString("account_name"),
                    "brokerage".equals(rs.getString("account_type")), rs.getBoolean("held_for_others"),
                    rs.getLong("security_id"), rs.getString("symbol"), rs.getString("security_name"),
                    rs.getBoolean("is_cash"), rs.getObject("as_of", LocalDate.class), rs.getBigDecimal("market_value"),
                    rs.getBigDecimal("cost_basis"), rs.getString("kind"), rs.getString("kind_from"),
                    rs.getString("type_said_by"), said == null ? null : said.toInstant(), rs.getString("source_name"));
            }, userId);
    }
}
