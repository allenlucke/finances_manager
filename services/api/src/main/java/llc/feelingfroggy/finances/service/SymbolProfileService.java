package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Function;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolAbout;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolActions;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolAnswer;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolNews;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.Security;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * What a source says about a symbol besides its price: what it is, its dividends and splits, its
 * headlines ({@code symbol_profile}, V33).
 *
 * <p>Asked for when a page is opened and what is kept has gone stale, one part at a time, and the
 * request carries the symbol and nothing else. An answer is kept: a name for a month, dividends for a
 * day, headlines for an hour.
 *
 * <p>"Could not ask" never replaces an answer. The earlier one stands, says when it is from, and the
 * source is tried again in an hour.
 *
 * <p>No transaction is held while a source is being asked. Each write stands alone.
 */
@Service
public class SymbolProfileService {

    static final Duration AFTER_FAILURE = Duration.ofHours(1);
    /** A no, or a plan that does not cover it: neither changes within the day. */
    static final Duration AFTER_NO = Duration.ofDays(1);
    /** Names asked for with one price refresh. */
    static final int PER_RUN = 3;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SymbolService symbols;
    private final PriceLookupService lookups;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public SymbolProfileService(SymbolService symbols, PriceLookupService lookups, MarketDataClient marketData,
                                JdbcTemplate jdbc, Clock clock) {
        this.symbols = symbols;
        this.lookups = lookups;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * One part of what is known.
     *
     * @param outcome {@code found}, {@code nothing_in_range}, {@code not_carried}, {@code not_in_plan},
     *     {@code could_not_ask}, {@code off} (no price source is set up), {@code not_applicable}, or
     *     {@code not_asked} (nothing here has the symbol yet)
     * @param says that in a sentence, or that an earlier answer is on show and why; null when the
     *     answer speaks for itself
     * @param answeredAt when the source said it; null when it has not
     * @param notProvided what the free plan has no address for. On the {@code about} part only, whatever
     *     the outcome, so that a missing figure is known for a limit and not taken for a fault.
     */
    public record Told<T>(String symbol, String outcome, String says, Instant answeredAt, T answer,
                          String notProvided) {
    }

    private record Kept(String answer, Instant answeredAt, String failure, Instant askAgainAt) {
    }

    public Told<SymbolAbout> about(Long userId, String raw) {
        Security security = symbols.find(userId, raw).orElse(null);
        Told<SymbolAbout> told = told(userId, raw, security, "about", SymbolAbout.class, Duration.ofDays(30),
            second -> marketData.about(security.getSymbol(), second), "details for this symbol");
        return new Told<>(told.symbol(), told.outcome(), told.says(), told.answeredAt(), told.answer(),
            notProvided(security, told.answer()));
    }

    /**
     * Asks what a few securities are, for the ones nobody has asked about. A price source's own name for what
     * is held can say it is a company or an ETF, and what is held, watched or alerted on with no name on record
     * gets one that {@link SymbolNames} can show. Runs with the scheduled price refresh. It goes through
     * {@link #about}, so it is one request each, once, and leaves the second source's hour as that does.
     *
     * @return how many were asked about
     */
    public int fillNames(Long userId) {
        List<String> without = jdbc.queryForList("""
            SELECT s.symbol FROM security s
            JOIN v_security_kind k ON k.security_id = s.id
            LEFT JOIN symbol_profile p ON p.security_id = s.id AND p.part = 'about'
            WHERE s.user_id = ? AND NOT s.is_cash
              AND ((k.kind = 'unknown' AND s.id IN (SELECT security_id FROM v_investment_holding))
                   OR (s.name IS NULL AND k.source_name IS NULL
                       AND (s.id IN (SELECT security_id FROM v_investment_holding)
                            OR EXISTS (SELECT 1 FROM watchlist w WHERE w.security_id = s.id)
                            OR EXISTS (SELECT 1 FROM price_alert a WHERE a.security_id = s.id AND a.active))))
              AND (p.id IS NULL
                   OR ((p.answer IS NULL OR p.answer ->> 'source' = 'fake') AND p.ask_again_at <= ?))
            ORDER BY 1
            """, String.class, userId, at(Instant.now(clock)));
        int asked = 0;
        for (String symbol : without.stream().filter(Symbols::askable).limit(PER_RUN).toList()) {
            String outcome = about(userId, symbol).outcome();
            if ("off".equals(outcome)) {
                break;
            }
            asked++;
            if ("could_not_ask".equals(outcome)) {
                // The next would most likely fare no better, and there is another refresh in a few minutes.
                break;
            }
        }
        return asked;
    }

    /**
     * Keeps the dividends and splits of a few held shares fresh, so that one coming up is known before anybody
     * opens its page. Runs with the scheduled price refresh, each at most once a day, and goes through
     * {@link #actions}. What the second source prices is left out: it knows only what was already paid.
     *
     * @return how many were asked about
     */
    public int fillActions(Long userId) {
        List<String> stale = jdbc.queryForList("""
            SELECT f.symbol FROM v_followed_security f
            LEFT JOIN symbol_profile p ON p.security_id = f.security_id AND p.part = 'actions'
            WHERE f.user_id = ? AND f.held AND (p.id IS NULL OR p.ask_again_at <= ?)
              AND NOT EXISTS (SELECT 1 FROM price_lookup l
                              WHERE l.security_id = f.security_id AND l.outcome = 'close')
            ORDER BY p.ask_again_at NULLS FIRST, f.symbol
            """, String.class, userId, at(Instant.now(clock)));
        int asked = 0;
        for (String symbol : stale.stream()
                .filter(s -> Symbols.askable(s) && !Symbols.crypto(s) && !Symbols.moneyFund(s)).limit(PER_RUN).toList()) {
            String outcome = actions(userId, symbol).outcome();
            if ("off".equals(outcome)) {
                break;
            }
            asked++;
            if ("could_not_ask".equals(outcome)) {
                break;
            }
        }
        return asked;
    }

    /** A dividend of a held share whose ex-dividend date is near, and that no brief has said. */
    public record Coming(long securityId, String symbol, LocalDate exDate, List<BigDecimal> amounts) {
    }

    /** By what is kept. The days are inclusive. A made-up one is not said. */
    public List<Coming> dividendsComing(Long userId, LocalDate from, LocalDate to) {
        return jdbc.query("""
            SELECT f.security_id, f.symbol, d ->> 'exDate' AS ex_date,
                   array_agg((d ->> 'amount')::numeric ORDER BY (d ->> 'amount')::numeric) AS amounts
            FROM v_followed_security f
            JOIN symbol_profile p ON p.security_id = f.security_id AND p.part = 'actions'
            CROSS JOIN LATERAL jsonb_path_query(p.answer, '$.dividends[*]') d
            WHERE f.user_id = ? AND f.held AND p.answer ->> 'source' <> 'fake'
              AND (d ->> 'exDate')::date BETWEEN ? AND ?
              AND NOT EXISTS (SELECT 1 FROM dividend_notice n
                              WHERE n.security_id = f.security_id AND n.ex_date = (d ->> 'exDate')::date)
            GROUP BY f.security_id, f.symbol, d ->> 'exDate' ORDER BY ex_date, f.symbol
            """, (rs, i) -> new Coming(rs.getLong("security_id"), rs.getString("symbol"),
                LocalDate.parse(rs.getString("ex_date")), List.of((BigDecimal[]) rs.getArray("amounts").getArray())),
            userId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
    }

    /** So that each is said once. */
    public void briefed(Long userId, List<Coming> dividends, Instant when) {
        jdbc.batchUpdate("""
            INSERT INTO dividend_notice (user_id, security_id, ex_date, briefed_at) VALUES (?, ?, ?, ?)
            ON CONFLICT (security_id, ex_date) DO NOTHING
            """, dividends.stream().map(d -> new Object[] {userId, d.securityId(), java.sql.Date.valueOf(d.exDate()),
                at(when)}).toList());
    }

    public Told<SymbolActions> actions(Long userId, String raw) {
        Security security = symbols.find(userId, raw).orElse(null);
        if (security != null && security.isCrypto()) {
            return new Told<>(security.getSymbol(), "not_applicable", "A coin pays no dividends and does not split.",
                null, null, null);
        }
        return told(userId, raw, security, "actions", SymbolActions.class, Duration.ofDays(1),
            // The first source gives a fund it never had the same empty answer as a share that paid
            // nothing, so the second is asked only for what it prices.
            second -> marketData.actions(security.getSymbol(), second && pricedBySecond(security)),
            "dividends or splits for this symbol");
    }

    public Told<SymbolNews> news(Long userId, String raw) {
        Security security = symbols.find(userId, raw).orElse(null);
        return told(userId, raw, security, "news", SymbolNews.class, Duration.ofHours(1),
            second -> marketData.news(security.getSymbol()), "news for this symbol");
    }

    private <T extends SymbolAnswer> Told<T> told(Long userId, String raw, Security security, String part,
                                                  Class<T> type, Duration goodFor, Function<Boolean, T> ask,
                                                  String what) {
        if (security == null) {
            return new Told<>(raw, "not_asked", "Nothing here has this symbol yet. Watch it first.", null, null, null);
        }
        String symbol = security.getSymbol();
        if (security.isCash() || !Symbols.askable(symbol)) {
            return new Told<>(symbol, "not_carried", "No source is asked about this. It is "
                + (security.isCash() ? "cash." : "not a ticker or a crypto pair."), null, null, null);
        }
        Instant now = Instant.now(clock);
        Kept kept = kept(security.getId(), part);
        if (kept != null && now.isBefore(kept.askAgainAt())) {
            return shown(symbol, kept, type, what);
        }
        T answer;
        try {
            answer = ask.apply(lookups.leftThisHour(now) > CloseHistoryService.LEFT_FOR_QUOTES);
        } catch (MarketDataClient.MarketDataOff off) {
            // A state and not a failure: nothing was asked, so there is nothing to remember.
            return unasked(symbol, kept, type, what, "off", "Market data is off. " + off.getMessage());
        } catch (AiServiceClient.AiServiceException e) {
            // The service itself. The source was never reached, so there is no hour to wait out.
            return unasked(symbol, kept, type, what, "could_not_ask", sentence(e.getMessage()));
        }
        boolean failed = "could_not_ask".equals(answer.outcome());
        boolean found = "found".equals(answer.outcome()) || "nothing_in_range".equals(answer.outcome());
        // A made-up answer must not outlive the stand-in it came from.
        Duration wait = failed || "fake".equals(answer.source()) ? AFTER_FAILURE : found ? goodFor : AFTER_NO;
        save(userId, security.getId(), part, failed ? null : JSON.writeValueAsString(answer),
            failed ? sentence(answer.detail()) : null, answer.secondAsked() ? now : null, now, now.plus(wait));
        return shown(symbol, kept(security.getId(), part), type, what);
    }

    /** What was known before, with why it is not newer; or only the why. */
    private <T extends SymbolAnswer> Told<T> unasked(String symbol, Kept kept, Class<T> type, String what,
                                                     String outcome, String why) {
        if (kept == null || kept.answer() == null) {
            return new Told<>(symbol, outcome, why, null, null, null);
        }
        return shown(symbol, new Kept(kept.answer(), kept.answeredAt(), why, kept.askAgainAt()), type, what);
    }

    private <T extends SymbolAnswer> Told<T> shown(String symbol, Kept kept, Class<T> type, String what) {
        if (kept.answer() == null) {
            return new Told<>(symbol, "could_not_ask", kept.failure() + " It is tried again after "
                + Dates.moment(kept.askAgainAt(), clock.getZone()) + ".", null, null, null);
        }
        T answer = JSON.readValue(kept.answer(), type);
        String says = switch (answer.outcome()) {
            case "not_carried" -> "No source here has " + what + ".";
            case "not_in_plan" -> "Alpaca says this account's plan does not cover " + what + ".";
            default -> null;
        };
        if (kept.failure() != null) {
            says = (says == null ? "" : says + " ") + "This is from " + Dates.moment(kept.answeredAt(), clock.getZone())
                + ". " + kept.failure();
        }
        return new Told<>(symbol, answer.outcome(), says, kept.answeredAt(), answer, null);
    }

    private static String sentence(String text) {
        String said = text == null || text.isBlank() ? "The source could not be asked" : text.strip();
        return said.endsWith(".") ? said : said + ".";
    }

    /**
     * From Alpaca's documentation, read 2026-12-25: its index has no address for any of these. IEX is
     * the free plan's only live feed.
     */
    private String notProvided(Security security, SymbolAbout answer) {
        String has = "Alpaca's free plan does not provide: ";
        if (security != null && security.isCrypto()) {
            return has + "a coin's market value or how many there are.";
        }
        if (security != null && (pricedBySecond(security) || (answer != null && "tiingo".equals(answer.source())))) {
            return has + "mutual funds. This fund's prices and description come from Tiingo, whose end-of-day data "
                + "has no list of what the fund holds and no expense ratio.";
        }
        return has + "fundamentals such as earnings, P/E and market value, analyst ratings, or live trades from "
            + "every exchange (its trades are from one, IEX).";
    }

    private boolean pricedBySecond(Security security) {
        return !jdbc.queryForList("SELECT 1 FROM price_lookup WHERE security_id = ? AND outcome = 'close'",
            Integer.class, security.getId()).isEmpty();
    }

    private Kept kept(Long securityId, String part) {
        return jdbc.query("""
            SELECT answer::text AS answer, answered_at, failure, ask_again_at FROM symbol_profile
            WHERE security_id = ? AND part = ?
            """, (rs, i) -> {
                var answered = rs.getObject("answered_at", OffsetDateTime.class);
                return new Kept(rs.getString("answer"), answered == null ? null : answered.toInstant(),
                    rs.getString("failure"), rs.getObject("ask_again_at", OffsetDateTime.class).toInstant());
            }, securityId, part).stream().findFirst().orElse(null);
    }

    private void save(Long userId, Long securityId, String part, String answer, String failure, Instant spent,
                      Instant now, Instant again) {
        jdbc.update("""
            INSERT INTO symbol_profile (user_id, security_id, part, answer, answered_at, failure, second_asked_at,
                                        ask_again_at)
            VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?)
            ON CONFLICT (security_id, part) DO UPDATE
            SET answer = COALESCE(EXCLUDED.answer, symbol_profile.answer),
                answered_at = COALESCE(EXCLUDED.answered_at, symbol_profile.answered_at),
                failure = EXCLUDED.failure, ask_again_at = EXCLUDED.ask_again_at,
                second_asked_at = COALESCE(EXCLUDED.second_asked_at, symbol_profile.second_asked_at)
            """, userId, securityId, part, answer, answer == null ? null : at(now), failure, at(spent), at(again));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
