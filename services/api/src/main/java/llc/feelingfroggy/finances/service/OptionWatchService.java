package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.LargeContract;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolOptions;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.Security;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * What a share's options did in each session (V50, M13e): read once the session is over, kept, and held
 * against the share's own earlier sessions. The only place any sentence about options is made.
 *
 * <p>It watches and never trades. Each sentence is a fact with its figures. A put can be a hedge as easily
 * as a bet, so none says what anybody thinks the share will do. What the options price in is said of the
 * options: the app does not know when a company reports.
 *
 * <p>A session is over when {@link OfficialCloseService} has the share's close of it, and that close is the
 * price the strikes are picked by. So a fund the second source prices, and a coin, are never asked about.
 */
@Service
public class OptionWatchService {

    private static final Logger log = LoggerFactory.getLogger(OptionWatchService.class);

    static final int PER_RUN = 3;
    static final Duration AGAIN = Duration.ofHours(1);
    /** Options are not listed on a share overnight. */
    static final Duration AFTER_NO = Duration.ofDays(30);
    /** Earlier sessions needed before one can be called unusual, and the most it is held against. */
    static final int SESSIONS_NEEDED = 20;
    static final int SESSIONS = 250;
    /** Percent of the earlier sessions that must have had less. */
    private static final int MORE_THAN = 95;
    /** Expirations said on the page, and single contracts said in one brief. */
    private static final int EXPIRATIONS = 3;
    private static final int LARGE_IN_A_BRIEF = 2;
    /** A session longer ago than this is history. Holds a long weekend. */
    private static final int NEWS_DAYS = 4;

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final LocalTime OPENS = LocalTime.of(9, 30);

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String CAUTION = "All of this is estimated, from a feed whose trades are 15 minutes late. A put can "
        + "be a hedge as easily as a bet, and none of it says what the share will do.";

    /**
     * One kept session.
     *
     * @param putCallRatio puts for each call; null when no call traded
     * @param movePct what the nearest expiration that could say priced in, either way; null when none could
     */
    public record Session(LocalDate day, long volume, BigDecimal putCallRatio, BigDecimal movePct,
                          LocalDate moveExpiresOn, boolean whole) {
    }

    /**
     * What is kept of one share's options.
     *
     * @param outcome {@code found}, {@code nothing_listed}, {@code could_not_ask}, {@code off},
     *     {@code not_applicable} or {@code not_asked}
     * @param says that in a sentence, or why what is kept is not newer; null when it speaks for itself
     * @param day the session the sentences are about
     * @param pricedIn the move the nearest expirations price in, a sentence each
     * @param unusual its volume or its puts to calls, only when more than usual for it
     * @param history why nothing can be called unusual yet; null when it can
     * @param large single contracts that traded many times what was open, a sentence each
     * @param figures what traded, what was open and the source's implied volatility
     * @param notes what was left out, and why
     * @param caution what every figure here is and is not
     * @param sessions oldest first
     */
    public record Watch(String symbol, String outcome, String says, LocalDate day, Instant readAt, BigDecimal price,
                        String source, List<String> pricedIn, List<String> unusual, String history,
                        List<String> large, List<String> figures, List<String> notes, String caution,
                        List<Session> sessions) {
    }

    private record Due(long securityId, String symbol, LocalDate day, BigDecimal close) {
    }

    private record Kept(long id, long securityId, String symbol, Instant readAt, SymbolOptions summary) {
    }

    private record Lookup(String outcome, String failure, Instant askAgainAt) {
    }

    /** @param history why it is not ranked; null when it is */
    private record Ranked(List<String> unusual, String history) {
    }

    private final SymbolService symbols;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate each;

    public OptionWatchService(SymbolService symbols, MarketDataClient marketData, JdbcTemplate jdbc, Clock clock,
                              PlatformTransactionManager transactions) {
        this.symbols = symbols;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
        this.each = new TransactionTemplate(transactions);
    }

    // ---------- asking ----------

    /**
     * Reads a few shares' options for the session just over. Runs after the scheduled price refresh, which
     * is what brings the official closes in.
     *
     * @return how many shares were asked about
     */
    public int fill(Long userId) {
        Instant now = Instant.now(clock);
        int asked = 0;
        for (Due due : due(userId, now)) {
            SymbolOptions answer;
            try {
                answer = marketData.options(due.symbol(), due.day(), due.close());
            } catch (MarketDataClient.MarketDataOff off) {
                // A state and not a failure: nothing was asked, so there is nothing to remember.
                break;
            } catch (AiServiceClient.AiServiceException e) {
                // The service itself. The source was never reached, so there is no hour to wait out.
                log.warn("options could not be asked for: {}", e.getMessage());
                break;
            }
            if (answer == null) {
                break;
            }
            asked++;
            each.executeWithoutResult(t -> keep(userId, due, answer, now));
            if ("could_not_ask".equals(answer.outcome())) {
                // The next would fare no better.
                log.warn("options: {}", answer.detail());
                break;
            }
        }
        if (asked > 0) {
            // Counts only: a symbol says what someone is thinking of buying.
            log.info("options asked={}", asked);
        }
        return asked;
    }

    /** Never asked first, then the one asked longest ago. */
    private List<Due> due(Long userId, Instant now) {
        ZonedDateTime there = now.atZone(NEW_YORK);
        LocalDate today = there.toLocalDate();
        if (there.getDayOfWeek() == DayOfWeek.SATURDAY || there.getDayOfWeek() == DayOfWeek.SUNDAY) {
            return List.of();
        }
        // Once the next session opens, the source's figures are that one's.
        LocalDate oldest = there.toLocalTime().isBefore(OPENS) ? today.minusDays(NEWS_DAYS) : today;
        return jdbc.query("""
            SELECT f.security_id, f.symbol, c.close_date, c.price
            FROM v_followed_security f
            JOIN LATERAL (SELECT close_date, price, source FROM official_close
                          WHERE security_id = f.security_id ORDER BY close_date DESC LIMIT 1) c ON TRUE
            LEFT JOIN option_lookup l ON l.security_id = f.security_id
            WHERE f.user_id = ? AND (f.watched OR f.kind = 'equity') AND f.kind <> 'mutual_fund'
              AND c.source <> 'fake' AND c.close_date BETWEEN ? AND ?
              AND NOT EXISTS (SELECT 1 FROM price_lookup p WHERE p.security_id = f.security_id AND p.outcome = 'close')
              AND NOT EXISTS (SELECT 1 FROM option_reading r
                              WHERE r.security_id = f.security_id AND r.day = c.close_date)
              AND (l.id IS NULL OR l.ask_again_at <= ?)
            ORDER BY l.last_asked_at NULLS FIRST, f.symbol
            """, (rs, i) -> new Due(rs.getLong("security_id"), rs.getString("symbol"),
                rs.getObject("close_date", LocalDate.class), rs.getBigDecimal("price")),
            userId, Date.valueOf(oldest), Date.valueOf(today), at(now))
            .stream().filter(d -> couldHaveOptions(d.symbol())).limit(PER_RUN).toList();
    }

    private static boolean couldHaveOptions(String symbol) {
        return Symbols.askable(symbol) && !Symbols.crypto(symbol) && !Symbols.moneyFund(symbol);
    }

    private void keep(Long userId, Due due, SymbolOptions answer, Instant now) {
        boolean failed = "could_not_ask".equals(answer.outcome());
        boolean none = "nothing_listed".equals(answer.outcome());
        jdbc.update("""
            INSERT INTO option_lookup (user_id, security_id, outcome, failure, last_asked_at, ask_again_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = COALESCE(EXCLUDED.outcome, option_lookup.outcome), failure = EXCLUDED.failure,
                last_asked_at = EXCLUDED.last_asked_at, ask_again_at = EXCLUDED.ask_again_at
            """, userId, due.securityId(), failed ? null : answer.outcome(), failed ? sentence(answer.detail()) : null,
            at(now), at(failed ? now.plus(AGAIN) : none ? now.plus(AFTER_NO) : now));
        if (failed || none) {
            return;
        }
        var nearest = answer.safeExpirations().stream().findFirst();
        jdbc.update("""
            INSERT INTO option_reading (user_id, security_id, day, read_at, source, price, call_volume, put_volume,
                                        put_call_ratio, call_open_interest, put_open_interest, open_interest_date,
                                        move_pct, move_expires_on, implied_volatility, whole, summary)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            ON CONFLICT (security_id, day) DO NOTHING
            """, userId, due.securityId(), Date.valueOf(due.day()), at(now), answer.source(), due.close(),
            answer.callVolume(), answer.putVolume(), answer.putCallRatio(), answer.callOpenInterest(),
            answer.putOpenInterest(), day(answer.openInterestDate()),
            nearest.map(MarketDataClient.OptionExpiration::movePct).orElse(null),
            day(nearest.map(MarketDataClient.OptionExpiration::expiresOn).orElse(null)), answer.impliedVolatility(),
            answer.whole(), JSON.writeValueAsString(answer));
    }

    // ---------- a symbol's page ----------

    /** What is kept. Nothing is asked for here. */
    public Watch of(Long userId, String raw) {
        Security security = symbols.find(userId, raw).orElse(null);
        if (security == null) {
            return nothing(raw, "not_asked", "Nothing here has this symbol yet. Watch it first.");
        }
        String symbol = security.getSymbol();
        Kept kept = jdbc.query("""
            SELECT r.id, r.security_id, s.symbol, r.read_at, r.summary::text AS summary
            FROM option_reading r JOIN security s ON s.id = r.security_id
            WHERE r.security_id = ? ORDER BY r.day DESC LIMIT 1
            """, (rs, i) -> kept(rs), security.getId()).stream().findFirst().orElse(null);
        Lookup lookup = jdbc.query("SELECT outcome, failure, ask_again_at FROM option_lookup WHERE security_id = ?",
            (rs, i) -> new Lookup(rs.getString("outcome"), rs.getString("failure"), instant(rs, "ask_again_at")),
            security.getId()).stream().findFirst().orElse(null);
        // Asked of the service on this machine, and never of the source.
        var status = marketData.status();
        String off = status == null ? null : status.optionsOff();
        String failure = lookup == null || lookup.failure() == null ? null
            : lookup.failure() + " It is tried again after " + Dates.moment(lookup.askAgainAt(), clock.getZone()) + ".";
        String none = lookup == null || !"nothing_listed".equals(lookup.outcome()) ? null
            : "It has no options listed. It is looked up again after "
                + Dates.moment(lookup.askAgainAt(), clock.getZone()) + ".";
        String trouble = off != null ? off : failure != null ? failure : none;
        if (kept != null) {
            return found(kept, trouble);
        }
        String why = whyNever(security);
        if (why != null) {
            return nothing(symbol, "not_applicable", why);
        }
        if (trouble != null) {
            return nothing(symbol, off != null ? "off" : failure != null ? "could_not_ask" : "nothing_listed", trouble);
        }
        return nothing(symbol, "not_asked", whyNotYet(userId, security.getId()));
    }

    private Watch found(Kept kept, String trouble) {
        SymbolOptions s = kept.summary();
        var pricedIn = s.safeExpirations().stream().limit(EXPIRATIONS).map(e -> "Options that expire on "
            + Dates.date(e.expiresOn()) + " price in a move of about " + tenth(e.movePct())
            + "% either way by then (estimated).").toList();
        // Only what stands between the reader and the expirations shown.
        LocalDate last = s.safeExpirations().stream().limit(EXPIRATIONS).skip(EXPIRATIONS - 1L).findFirst()
            .map(MarketDataClient.OptionExpiration::expiresOn).orElse(LocalDate.MAX);
        var notes = new ArrayList<String>();
        s.safeSkipped().stream().filter(e -> e.expiresOn().isBefore(last)).limit(EXPIRATIONS)
            .forEach(e -> notes.add(Dates.date(e.expiresOn()) + " is left out: " + e.why() + "."));
        notes.addAll(s.safeNotes());
        notes.add("Options that expire after " + Dates.date(s.day()) + " and by " + Dates.date(s.until())
            + " are counted.");
        Ranked ranked = ranked(kept);
        return new Watch(kept.symbol(), "found", trouble == null ? null
                : "This is from the session of " + Dates.date(s.day()) + ". " + trouble,
            s.day(), kept.readAt(), s.price(), s.source(), pricedIn, ranked.unusual(), ranked.history(),
            s.safeLarge().stream().map(c -> large(kept, c)).toList(), figures(s), notes, CAUTION,
            sessions(kept.securityId(), null).reversed());
    }

    private static Watch nothing(String symbol, String outcome, String says) {
        return new Watch(symbol, outcome, says, null, null, null, null, List.of(), List.of(), null, List.of(),
            List.of(), List.of(), null, List.of());
    }

    /** Why it would never be asked about, or null when it could be. */
    private String whyNever(Security security) {
        if (security.isCash() || Symbols.moneyFund(security.getSymbol())) {
            return "This is cash. It has no options.";
        }
        if (security.isCrypto()) {
            return "This is a coin. Options are looked at for shares and ETFs only.";
        }
        if (!Symbols.askable(security.getSymbol())) {
            return "This is not a ticker, so there is nothing to look it up by.";
        }
        return jdbc.queryForList("""
            SELECT 1 FROM v_security_kind k WHERE k.security_id = ? AND (k.kind = 'mutual_fund'
                OR EXISTS (SELECT 1 FROM price_lookup p WHERE p.security_id = k.security_id AND p.outcome = 'close'))
            """, Integer.class, security.getId()).isEmpty() ? null : "This is a mutual fund. It has no options.";
    }

    private String whyNotYet(Long userId, Long securityId) {
        return jdbc.query("""
            SELECT f.watched OR f.kind = 'equity' AS looked_at FROM v_followed_security f
            WHERE f.user_id = ? AND f.security_id = ?
            """, (rs, i) -> rs.getBoolean("looked_at"), userId, securityId).stream().findFirst()
            .map(lookedAt -> lookedAt
                ? "Its options have not been looked at yet. That is done once a session is over, a few symbols at a time."
                : "Options are looked at for the companies you hold and for what you watch. This is held and is not known "
                    + "to be a company. Watch it to have its options looked at.")
            .orElse("Options are looked at for the companies you hold and for what you watch. Watch it first.");
    }

    // ---------- sentences ----------

    private static List<String> figures(SymbolOptions s) {
        var said = new ArrayList<String>();
        long traded = s.callVolume() + s.putVolume();
        said.add(count(traded, "contract") + " traded on " + Dates.date(s.day()) + ": " + count(s.callVolume(), "call")
            + " and " + count(s.putVolume(), "put")
            + (s.putCallRatio() == null ? "." : ", or " + ratio(s.putCallRatio()) + " puts for each call."));
        if (s.callOpenInterest() != null && s.putOpenInterest() != null && s.openInterestDate() != null) {
            long open = s.callOpenInterest() + s.putOpenInterest();
            said.add(count(open, "contract") + (open == 1 ? " was" : " were") + " open as of "
                + Dates.date(s.openInterestDate()) + ": " + count(s.callOpenInterest(), "call") + " and "
                + count(s.putOpenInterest(), "put") + "." + (open == 0 ? "" : " What traded comes to "
                    + BigDecimal.valueOf(traded * 100).divide(BigDecimal.valueOf(open), 0, RoundingMode.HALF_UP)
                    + "% of that."));
        }
        if (s.impliedVolatility() != null && s.impliedVolatilityExpiresOn() != null) {
            said.add("The source puts implied volatility at " + tenth(s.impliedVolatility().movePointRight(2))
                + "% a year for options at the money that expire on " + Dates.date(s.impliedVolatilityExpiresOn())
                + ".");
        }
        return said;
    }

    /** Held against the share's own earlier sessions, and never against a fixed number. */
    private Ranked ranked(Kept kept) {
        SymbolOptions s = kept.summary();
        if (!s.whole()) {
            return new Ranked(List.of(), "Not all of its contracts were read, so that session is not held against others.");
        }
        List<Session> before = sessions(kept.securityId(), s.day()).stream().filter(Session::whole).toList();
        if (before.size() < SESSIONS_NEEDED) {
            return new Ranked(List.of(), "There is not enough history yet to say what is unusual for it: "
                + SESSIONS_NEEDED + " earlier sessions are needed, and " + before.size()
                + (before.size() == 1 ? " is" : " are") + " kept.");
        }
        long traded = s.callVolume() + s.putVolume();
        String volume = rank(BigDecimal.valueOf(traded), before.stream().map(b -> BigDecimal.valueOf(b.volume())).toList());
        String ratio = s.putCallRatio() == null ? null : rank(s.putCallRatio(),
            before.stream().map(Session::putCallRatio).filter(Objects::nonNull).toList());
        var unusual = new ArrayList<String>();
        if (volume != null) {
            unusual.add(kept.symbol() + " options traded " + count(traded, "contract") + " " + when(s.day()) + volume);
        }
        if (ratio != null) {
            unusual.add(kept.symbol() + " options traded " + ratio(s.putCallRatio()) + " puts for each call "
                + when(s.day()) + ratio);
        }
        return new Ranked(unusual, null);
    }

    /** The end of the sentence, or null when it was not more than on 95% of them, or there are too few. */
    private static String rank(BigDecimal now, List<BigDecimal> before) {
        long less = before.stream().filter(b -> b.compareTo(now) < 0).count();
        return before.size() < SESSIONS_NEEDED || less * 100 < before.size() * (long) MORE_THAN ? null
            : ", more than on " + less + " of the " + before.size() + " earlier sessions kept.";
    }

    private String large(Kept kept, LargeContract c) {
        return String.format(Locale.US, "%,d of the %s %s %ss expiring %s traded %s against %,d open.", c.volume(),
            kept.symbol(), c.strike().stripTrailingZeros().toPlainString(), c.kind(), Dates.date(c.expiresOn()),
            when(kept.summary().day()), c.openInterest());
    }

    private String when(LocalDate day) {
        return day.equals(Instant.now(clock).atZone(NEW_YORK).toLocalDate()) ? "today" : "on " + Dates.date(day);
    }

    private static String count(long n, String what) {
        return String.format(Locale.US, "%,d %s%s", n, what, n == 1 ? "" : "s");
    }

    private static String tenth(BigDecimal n) {
        return n.setScale(1, RoundingMode.HALF_UP).toPlainString();
    }

    /** Two places, or two figures when that would say 0.00. */
    private static String ratio(BigDecimal ratio) {
        BigDecimal two = ratio.setScale(2, RoundingMode.HALF_UP);
        return (two.signum() == 0 && ratio.signum() > 0 ? ratio.round(new MathContext(2, RoundingMode.HALF_UP)) : two)
            .toPlainString();
    }

    // ---------- a brief ----------

    /**
     * What no brief has said yet.
     *
     * @param unusual a sentence each
     * @param large the largest single contracts, two in all. Not a reason to send a brief: a
     *     contract listed days ago often trades five times what was open
     */
    public record Unbriefed(List<Long> ids, List<String> unusual, List<String> large) {
    }

    /** For what is held or watched, the newest session kept of each. An older one still unsaid is let go. */
    public Unbriefed unbriefed(Long userId) {
        LocalDate from = Instant.now(clock).atZone(NEW_YORK).toLocalDate().minusDays(NEWS_DAYS);
        List<Long> ids = jdbc.queryForList("SELECT id FROM option_reading WHERE user_id = ? AND briefed_at IS NULL",
            Long.class, userId);
        List<Kept> newest = jdbc.query("""
            SELECT r.id, r.security_id, f.symbol, r.read_at, r.summary::text AS summary
            FROM v_followed_security f
            JOIN LATERAL (SELECT * FROM option_reading
                          WHERE security_id = f.security_id ORDER BY day DESC LIMIT 1) r ON TRUE
            WHERE f.user_id = ? AND r.briefed_at IS NULL AND r.day >= ? ORDER BY f.symbol
            """, (rs, i) -> kept(rs), userId, Date.valueOf(from));
        record One(Kept kept, LargeContract contract) {
        }
        return new Unbriefed(ids, newest.stream().flatMap(k -> ranked(k).unusual().stream()).toList(),
            newest.stream().flatMap(k -> k.summary().safeLarge().stream().map(c -> new One(k, c)))
                .sorted(Comparator.comparingLong((One o) -> o.contract().volume()).reversed()
                    .thenComparing(o -> o.kept().symbol()))
                .limit(LARGE_IN_A_BRIEF).map(o -> large(o.kept(), o.contract())).toList());
    }

    public void briefed(List<Long> ids, Instant when) {
        jdbc.batchUpdate("UPDATE option_reading SET briefed_at = ? WHERE id = ?",
            ids.stream().map(id -> new Object[] {at(when), id}).toList());
    }

    // ---------- reading rows ----------

    /** Newest first. @param before only those from before it, or null for all */
    private List<Session> sessions(long securityId, LocalDate before) {
        return jdbc.query("""
            SELECT day, call_volume + put_volume AS volume, put_call_ratio, move_pct, move_expires_on, whole
            FROM option_reading WHERE security_id = ? AND (?::date IS NULL OR day < ?::date)
            ORDER BY day DESC LIMIT ?
            """, (rs, i) -> new Session(rs.getObject("day", LocalDate.class), rs.getLong("volume"),
                rs.getBigDecimal("put_call_ratio"), rs.getBigDecimal("move_pct"),
                rs.getObject("move_expires_on", LocalDate.class), rs.getBoolean("whole")),
            securityId, day(before), day(before), SESSIONS);
    }

    private static Kept kept(ResultSet rs) throws SQLException {
        return new Kept(rs.getLong("id"), rs.getLong("security_id"), rs.getString("symbol"), instant(rs, "read_at"),
            JSON.readValue(rs.getString("summary"), SymbolOptions.class));
    }

    private static String sentence(String text) {
        String said = text == null || text.isBlank() ? "The source could not be asked" : text.strip();
        return said.endsWith(".") ? said : said + ".";
    }

    private static Date day(LocalDate day) {
        return day == null ? null : Date.valueOf(day);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
