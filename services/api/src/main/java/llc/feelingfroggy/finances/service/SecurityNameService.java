package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Account;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Held;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Match;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Move;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Prices;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * What a brokerage history calls a security, and what somebody said that is ({@code
 * security_name_match}, V27).
 *
 * <p>Nothing here suggests a match. A person or their assistant states one, and it is held against
 * what the history itself says before anything is built on it: what each row paid for a share, next
 * to the symbol's closes, or, when no row has a price, whether its shares are exactly the shares the
 * account held. One the prices contradict is refused. One nothing can settle yet waits, unused.
 */
@Service
public class SecurityNameService {

    /** A trade fills between one close and the next, near enough. This is what "near" allows. */
    private static final BigDecimal NEAR = new BigDecimal("0.03");
    /** A share that stopped trading is paid out some days later, at about its last price. */
    private static final int LAST_PRICE_DAYS = 7;
    /** More prices than this are a sample, first and last included. */
    private static final int SHOWN = 20;
    private static final BigDecimal DOLLAR = new BigDecimal("0.01");

    private final HoldingsWalkService walks;
    private final JdbcTemplate jdbc;

    public SecurityNameService(HoldingsWalkService walks, JdbcTemplate jdbc) {
        this.walks = walks;
        this.jdbc = jdbc;
    }

    /** What one row paid or was paid for each share. */
    public record ImpliedPrice(LocalDate date, BigDecimal shares, BigDecimal price) {
    }

    /**
     * @param name what the file calls it; null when there is only a CUSIP
     * @param cusip the one its rows go by, when they do. Match by it: the name can change.
     * @param prices what its rows paid for a share, oldest first; at most {@value #SHOWN} of {@code pricedRows}
     * @param sampleRow one row's own words
     * @param lastDropped why the last match said for it was dropped; null when none was
     */
    public record Unmatched(long accountId, String accountName, String name, String cusip, int rows,
                            LocalDate firstDate, LocalDate lastDate, BigDecimal sharesIn, BigDecimal sharesOut,
                            int pricedRows, List<ImpliedPrice> prices, String sampleRow, String lastDropped) {
    }

    /** @param evidence what it was checked against, or why it could not be, in sentences */
    public record Said(long id, long accountId, String accountName, String kind, String called, String symbol,
                       String status, String evidence, String saidBy, Instant saidAt) {
    }

    public record Names(List<Unmatched> unmatched, List<Said> matches) {
    }

    private record Verdict(String status, String evidence) {
    }

    @Transactional(readOnly = true)
    public Names names(Long userId) {
        Map<Long, String> accounts = accountNames(userId);
        var unmatched = new ArrayList<Unmatched>();
        for (Account account : walks.accounts(userId)) {
            var groups = new LinkedHashMap<String, List<Move>>();
            for (Move m : account.moves()) {
                if (m.movesShares() && account.own(m) == null && account.said(m) == null && m.key() != null) {
                    groups.computeIfAbsent(m.key(), k -> new ArrayList<>()).add(m);
                }
            }
            groups.values().forEach(rows -> unmatched.add(unmatched(account, accounts.get(account.id()), rows)));
        }
        unmatched.sort(Comparator.comparing(Unmatched::accountName).thenComparing(Unmatched::lastDate,
            Comparator.reverseOrder()));
        return new Names(unmatched, said(userId, null));
    }

    private static Unmatched unmatched(Account account, String accountName, List<Move> rows) {
        List<Move> priced = priced(rows);
        List<Move> shown = priced.size() <= SHOWN ? priced : IntStream.range(0, SHOWN)
            .mapToObj(i -> priced.get(i * (priced.size() - 1) / (SHOWN - 1))).toList();
        String dropped = account.matches().stream()
            .filter(x -> x.dropped() && x.is(rows.getLast())).map(Match::evidence).findFirst().orElse(null);
        return new Unmatched(account.id(), accountName, rows.getLast().name(), rows.getLast().cusip(), rows.size(),
            rows.getFirst().day(), rows.getLast().day(), sum(rows, 1), sum(rows, -1), priced.size(),
            shown.stream().map(m -> new ImpliedPrice(m.day(), m.quantity(), paid(m))).toList(),
            rows.getLast().description(), dropped);
    }

    /**
     * "In this account's history, this name (or this CUSIP) is this symbol."
     *
     * @return the match, with what it was checked against. Refused, and nothing kept, when the
     *     history's own prices say otherwise.
     */
    @Transactional
    public Said say(Long userId, Long accountId, String name, String cusip, String symbol, String saidBy) {
        boolean byCusip = Symbols.name(cusip) != null;
        String called = Symbols.name(byCusip ? cusip : name);
        if (called == null || (byCusip && Symbols.name(name) != null)) {
            throw new DomainRuleViolation("Say either the name or the CUSIP, exactly as the history has it.");
        }
        String ticker = Symbols.name(symbol);
        if (ticker == null || !Symbols.askable(ticker) || Symbols.cusip(ticker)) {
            throw new DomainRuleViolation("The symbol has to be a ticker, such as ZZTEST, or a crypto pair.");
        }
        Account account = account(userId, accountId);
        List<Move> rows = account.moves().stream().filter(m -> m.movesShares() && account.own(m) == null
            && called.equals(byCusip ? m.cusip() : Symbols.name(m.name()))).toList();
        if (rows.isEmpty()) {
            throw new DomainRuleViolation("No row of this account's history that needs a match is called \"" + called
                + "\". The list of unmatched names has them as the history writes them.");
        }
        rows.stream().map(account::said).filter(java.util.Objects::nonNull).findFirst().ifPresent(already -> {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "\"" + already.called() + "\" is already said to be "
                + already.symbol() + ". Remove that match first.");
        });

        jdbc.update("""
            INSERT INTO security (user_id, symbol, name) VALUES (?, ?, ?) ON CONFLICT (user_id, symbol) DO NOTHING
            """, userId, ticker, byCusip ? null : rows.getFirst().name());
        jdbc.update("DELETE FROM security_name_match WHERE account_id = ? AND kind = ? AND called = ? AND status = 'dropped'",
            accountId, byCusip ? "cusip" : "name", called);
        Long id = jdbc.queryForObject("""
            INSERT INTO security_name_match (user_id, account_id, kind, called, security_id, status, evidence, said_by)
            SELECT user_id, ?, ?, ?, id, 'waiting', '', ? FROM security WHERE user_id = ? AND symbol = ? RETURNING id
            """, Long.class, accountId, byCusip ? "cusip" : "name", called, saidBy, userId, ticker);

        // Read again, so it is checked beside every other match of the account, as it will be from now on.
        Account now = account(userId, accountId);
        Match mine = now.matches().stream().filter(m -> m.id() == id).findFirst().orElseThrow();
        Verdict verdict = verdict(now, mine, walks.prices(userId));
        if ("dropped".equals(verdict.status())) {
            // Thrown, so the row and any security made for it go with it.
            throw new DomainRuleViolation(verdict.evidence());
        }
        check(userId);
        return said(userId, id).getFirst();
    }

    /**
     * Holds every match against what is known now. One that waited for prices is confirmed or
     * dropped, and a confirmed one is dropped if rows or prices that came later contradict it.
     *
     * @return what was dropped and why, in sentences
     */
    @Transactional
    public List<String> check(Long userId) {
        var dropped = new ArrayList<String>();
        List<Account> accounts = walks.accounts(userId).stream()
            .filter(a -> a.matches().stream().anyMatch(m -> !m.dropped())).toList();
        if (accounts.isEmpty()) {
            return dropped;
        }
        Map<Long, String> names = accountNames(userId);
        Map<Long, Prices> prices = walks.prices(userId);
        for (Account account : accounts) {
            for (Match match : account.matches()) {
                if (match.dropped()) {
                    continue;
                }
                Verdict verdict = verdict(account, match, prices);
                // Nothing new to go on is no reason to stop using one that was confirmed.
                if (match.confirmed() && "waiting".equals(verdict.status())) {
                    continue;
                }
                if (!match.status().equals(verdict.status()) || !match.evidence().equals(verdict.evidence())) {
                    jdbc.update("UPDATE security_name_match SET status = ?, evidence = ? WHERE id = ?",
                        verdict.status(), verdict.evidence(), match.id());
                }
                if ("dropped".equals(verdict.status())) {
                    dropped.add("\"" + match.called() + "\" in " + names.get(account.id()) + " is unmatched again. "
                        + verdict.evidence());
                }
            }
        }
        return dropped;
    }

    @Transactional
    public void remove(Long userId, Long id) {
        if (jdbc.update("DELETE FROM security_name_match WHERE id = ? AND user_id = ?", id, userId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such match.");
        }
    }

    // ---------- the check ----------

    private static Verdict verdict(Account account, Match match, Map<Long, Prices> known) {
        List<Move> rows = account.moves().stream()
            .filter(m -> m.movesShares() && account.own(m) == null && match.is(m)).toList();
        if (rows.isEmpty()) {
            return new Verdict("waiting", "No row of the history is called this now.");
        }
        List<Move> priced = priced(rows);
        if (match.cash()) {
            return dollars(match, priced);
        }
        return priced.isEmpty() ? byShares(account, match, rows)
            : byPrice(match, priced, known.getOrDefault(match.securityId(), Prices.NOTHING));
    }

    /** A money fund is always a dollar, so there is no close to wait for. */
    private static Verdict dollars(Match match, List<Move> priced) {
        var off = priced.stream().filter(m -> paid(m).subtract(BigDecimal.ONE).abs().compareTo(DOLLAR) > 0).toList();
        if (!off.isEmpty()) {
            return new Verdict("dropped", "This is not " + match.symbol() + ", which is always a dollar a share. On "
                + Dates.date(off.getFirst().day()) + " the history has " + money(paid(off.getFirst())) + ".");
        }
        return priced.isEmpty() ? new Verdict("waiting", "No row has a price to check, so it is not used.")
            : new Verdict("confirmed", ofPrices(priced.size(), priced.size()) + " a dollar a share, as "
                + match.symbol() + " always is.");
    }

    private static Verdict byPrice(Match match, List<Move> priced, Prices known) {
        String symbol = match.symbol();
        if (known.settled()) {
            return new Verdict("waiting", ("none".equals(known.outcome()) ? "No price source carries " + symbol
                : "No price source has closing prices for " + symbol + " on those days")
                + ", so this cannot be checked and is not used.");
        }
        if (!known.covers(priced.getFirst().day()) || !known.covers(priced.getLast().day())) {
            return new Verdict("waiting", "Not checked yet. The closing prices of " + symbol
                + " on those days are still to be filled in, and it is not used until they are.");
        }
        int agree = 0;
        int checked = 0;
        Move worst = null;
        BigDecimal worstClose = null;
        BigDecimal worstOff = BigDecimal.ZERO;
        var apart = new ArrayList<BigDecimal>();
        for (Move m : priced) {
            var close = known.closes().floorEntry(m.day());
            if (close == null || close.getKey().isBefore(m.day().minusDays(LAST_PRICE_DAYS))) {
                continue;
            }
            checked++;
            BigDecimal price = close.getValue().price();
            var before = known.closes().lowerEntry(close.getKey());
            // Across a split the day before is in other shares, and says nothing about this one.
            BigDecimal factor = close.getValue().splitFactor();
            BigDecimal previous = before == null || (factor != null && factor.compareTo(BigDecimal.ONE) != 0)
                ? price : before.getValue().price();
            BigDecimal low = price.min(previous).multiply(BigDecimal.ONE.subtract(NEAR));
            BigDecimal high = price.max(previous).multiply(BigDecimal.ONE.add(NEAR));
            BigDecimal off = paid(m).subtract(price).abs().divide(price, 6, RoundingMode.HALF_UP);
            if (paid(m).compareTo(low) >= 0 && paid(m).compareTo(high) <= 0) {
                agree++;
            } else if (off.compareTo(worstOff) > 0) {
                worst = m;
                worstOff = off;
                worstClose = price;
            }
            apart.add(off);
        }
        if (checked == 0) {
            return new Verdict("waiting", "None of those days has a closing price for " + symbol
                + ", so this cannot be checked and is not used.");
        }
        // One row in ten may be odd, a trade on a wild day. More than that is another security.
        if ((checked - agree) * 10 > checked) {
            return new Verdict("dropped", "This does not look like " + symbol + ". " + ofPrices(checked - agree, checked)
                + " nowhere near its closing price. On " + Dates.date(worst.day()) + " the history has "
                + money(paid(worst)) + " a share and " + symbol + " closed at " + money(worstClose) + ".");
        }
        apart.sort(Comparator.naturalOrder());
        return new Verdict("confirmed", ofPrices(agree, checked) + " close to the closing price of " + symbol
            + " that day. The typical difference is " + percent(apart.get(apart.size() / 2)) + "."
            + (checked < priced.size() ? " " + (priced.size() - checked) + " more had no closing price to check." : ""));
    }

    /**
     * An exchange of shares has no price in it. What can be checked is the count: the rows took out,
     * or left, exactly what the account's other rows say it held of the symbol, and with them the
     * whole history of the symbol comes to nothing before it starts.
     */
    private static Verdict byShares(Account account, Match match, List<Move> rows) {
        var waiting = new Verdict("waiting", "No row has a price to check, and its shares are not exactly the "
            + match.symbol() + " shares this account's history holds that day. It is not used until they are.");
        BigDecimal atFile = account.held().stream()
            .filter(h -> h.securityId() == match.securityId() && h.quantity() != null).map(Held::quantity)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        var every = new ArrayList<Move>();
        boolean otherwiseKnown = atFile.signum() != 0;
        for (Move m : account.moves()) {
            Long own = m.movesShares() ? account.own(m) : null;
            Match said = m.movesShares() && own == null ? account.said(m) : null;
            if (own != null && own == match.securityId() || said != null && said.securityId() == match.securityId()) {
                every.add(m);
                otherwiseKnown |= own != null;
            }
        }
        LocalDate start = every.getFirst().day().minusDays(1);
        if (!otherwiseKnown || HoldingsWalkService.sharesOn(start, every, atFile).signum() != 0
                || every.stream().anyMatch(m ->
                    HoldingsWalkService.sharesOn(m.day().minusDays(1), every, atFile).signum() < 0)) {
            return waiting;
        }
        for (LocalDate day : rows.stream().map(Move::day).distinct().toList()) {
            BigDecimal moved = rows.stream().filter(m -> m.day().equals(day)).map(Move::quantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal held = HoldingsWalkService.sharesOn(moved.signum() < 0 ? day.minusDays(1) : day, every, atFile);
            if (moved.signum() != 0 && held.subtract(moved.abs()).abs().compareTo(HoldingsWalkService.NO_SHARES) < 0) {
                return new Verdict("confirmed", "No row has a price to check. Its shares are the "
                    + held.stripTrailingZeros().toPlainString() + " of " + match.symbol() + " the account held on "
                    + Dates.date(day) + ", and with them the history of " + match.symbol() + " adds up.");
            }
        }
        return waiting;
    }

    private static List<Move> priced(List<Move> rows) {
        return rows.stream().filter(m -> m.dollars() != null).toList();
    }

    private static BigDecimal paid(Move m) {
        return m.dollars().divide(m.quantity().abs(), 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal sum(List<Move> rows, int sign) {
        return rows.stream().map(Move::quantity).filter(q -> q.signum() == sign).map(BigDecimal::abs)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String ofPrices(int some, int all) {
        return all == 1 ? "The one price in the history is"
            : (some == all ? "All " + all : some + " of " + all) + " prices in the history are";
    }

    private static String money(BigDecimal amount) {
        return String.format(Locale.US, "$%,.2f", amount);
    }

    private static String percent(BigDecimal share) {
        return String.format(Locale.US, "%.2f percent", share.movePointRight(2));
    }

    // ---------- what is on record ----------

    private Account account(Long userId, Long accountId) {
        return walks.accounts(userId).stream().filter(a -> a.id() == accountId).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "There is no such account with a positions file."));
    }

    private Map<Long, String> accountNames(Long userId) {
        var names = new LinkedHashMap<Long, String>();
        jdbc.query("SELECT id, name FROM account WHERE user_id = ?",
            rs -> { names.put(rs.getLong("id"), rs.getString("name")); }, userId);
        return names;
    }

    private List<Said> said(Long userId, Long id) {
        return jdbc.query("""
            SELECT n.*, a.name AS account_name, s.symbol
            FROM security_name_match n JOIN account a ON a.id = n.account_id JOIN security s ON s.id = n.security_id
            WHERE n.user_id = ? AND (?::bigint IS NULL OR n.id = ?)
            ORDER BY a.name, n.called
            """,
            (rs, i) -> new Said(rs.getLong("id"), rs.getLong("account_id"), rs.getString("account_name"),
                rs.getString("kind"), rs.getString("called"), rs.getString("symbol"), rs.getString("status"),
                rs.getString("evidence"), rs.getString("said_by"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()),
            userId, id, id);
    }
}
