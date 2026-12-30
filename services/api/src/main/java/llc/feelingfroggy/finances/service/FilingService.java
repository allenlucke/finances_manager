package llc.feelingfroggy.finances.service;

import java.sql.Array;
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
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolFilings;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.Security;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What companies filed with the SEC (V48, M13c), for the shares held or watched.
 *
 * <p>Runs with the scheduled price refresh, a few shares at a time, and never when a page is opened. A
 * fund, a coin and cash are never asked about: only what is known to be a company, or is not known to be
 * anything.
 *
 * <p>What was filed before a share was first asked about is kept as history and is never news. "Could not
 * ask" is not an answer: what is kept stands, and it is tried again in an hour.
 */
@Service
public class FilingService {

    private static final Logger log = LoggerFactory.getLogger(FilingService.class);

    static final int PER_RUN = 3;
    static final Duration AGAIN = Duration.ofHours(1);
    /** A ticker the SEC does not list: a fund or a foreign listing, and it will be one next week. */
    static final Duration AFTER_NO = Duration.ofDays(30);
    /** News is recent. A share watched again after a year away must not bring that year with it. */
    static final int NEWS_DAYS = 30;
    /** The most of each kind one page is sent. The count is of all of them. */
    private static final int MOST = 100;
    /** An answer goes this far back over the last one's days, for a filing that was listed late. */
    private static final int OVERLAP_DAYS = 7;

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    /** When the SEC takes filings, on a weekday. */
    private static final LocalTime OPENS = LocalTime.of(6, 0);
    private static final LocalTime SHUTS = LocalTime.of(22, 0);

    /** Filed by somebody about the company, or forms with no plain name here. */
    private static final Set<String> COUNTED = Set.of("insider", "other");
    private static final Pattern DOCUMENT = Pattern.compile("[\\w\\-][\\w.\\-]*(/[\\w\\-][\\w.\\-]*)*");

    private final SymbolService symbols;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate each;

    public FilingService(SymbolService symbols, MarketDataClient marketData, JdbcTemplate jdbc, Clock clock,
                         PlatformTransactionManager transactions) {
        this.symbols = symbols;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
        this.each = new TransactionTemplate(transactions);
    }

    /**
     * @param form the SEC's own name for it, such as 8-K
     * @param words what it is, in plain words; empty when only its form is known
     * @param url the document at the SEC, or null when its name is not one a link can be made of
     */
    public record Filing(String accessionNumber, String form, LocalDate filedOn, Instant acceptedAt,
                         List<String> items, String kind, List<String> words, String url) {
    }

    /** @param newest at most {@value #MOST} of the {@code count} */
    public record Group(int count, List<Filing> newest) {
    }

    /**
     * What is kept for one symbol.
     *
     * @param outcome {@code found}, {@code nothing_in_range}, {@code not_carried}, {@code could_not_ask},
     *     {@code off}, {@code not_applicable} or {@code not_asked}
     * @param says that in a sentence, or why what is kept is not newer; null when it speaks for itself
     * @param since the first day asked about; null when there is no answer
     * @param reports the company's own, and what a large holder filed
     */
    public record Filings(String symbol, String outcome, String says, Instant answeredAt, LocalDate since,
                          Group reports, Group insider, Group other) {
    }

    private record Lookup(String outcome, Instant answeredAt, String failure, Instant firstAskedAt, Instant askAgainAt,
                          LocalDate coveredFrom) {
    }

    private record Due(long securityId, String symbol, Lookup lookup) {
    }

    // ---------- asking ----------

    /** @return how many shares were asked about */
    public int fill(Long userId) {
        Instant now = Instant.now(clock);
        int asked = 0;
        for (Due due : due(userId, now)) {
            LocalDate today = now.atZone(NEW_YORK).toLocalDate();
            Lookup before = due.lookup();
            LocalDate since = before == null ? today.minusYears(1)
                : before.answeredAt() == null || "not_carried".equals(before.outcome()) ? before.coveredFrom()
                : before.answeredAt().atZone(NEW_YORK).toLocalDate().minusDays(OVERLAP_DAYS);
            SymbolFilings answer;
            try {
                answer = marketData.filings(due.symbol(), since);
            } catch (MarketDataClient.MarketDataOff off) {
                // A state and not a failure: nothing was asked, so there is nothing to remember.
                break;
            } catch (AiServiceClient.AiServiceException e) {
                // The service itself. The SEC was never reached, so there is no hour to wait out.
                log.warn("company filings could not be asked for: {}", e.getMessage());
                break;
            }
            if (answer == null) {
                break;
            }
            asked++;
            each.executeWithoutResult(t -> keep(userId, due, since, answer, now));
            if ("could_not_ask".equals(answer.outcome())) {
                // The next would fare no better, and a refusal is the SEC asking for fewer.
                log.warn("company filings: {}", answer.detail());
                break;
            }
        }
        if (asked > 0) {
            // Counts only: a symbol says what someone is thinking of buying.
            log.info("company filings asked={}", asked);
        }
        return asked;
    }

    /** Never asked first, then the one asked longest ago. */
    private List<Due> due(Long userId, Instant now) {
        var there = now.atZone(NEW_YORK);
        boolean open = there.getDayOfWeek() != DayOfWeek.SATURDAY && there.getDayOfWeek() != DayOfWeek.SUNDAY
            && !there.toLocalTime().isBefore(OPENS) && there.toLocalTime().isBefore(SHUTS);
        return jdbc.query("""
            SELECT f.security_id, f.symbol, l.id, l.outcome, l.answered_at, l.failure, l.first_asked_at,
                   l.ask_again_at, l.covered_from
            FROM v_followed_security f LEFT JOIN filing_lookup l ON l.security_id = f.security_id
            WHERE f.user_id = ? AND f.kind IN ('equity', 'unknown')
              AND (l.id IS NULL OR (l.ask_again_at <= ? AND (l.answered_at IS NULL OR ?)))
            ORDER BY l.last_asked_at NULLS FIRST, f.symbol
            """, (rs, i) -> new Due(rs.getLong("security_id"), rs.getString("symbol"),
                rs.getObject("id") == null ? null : lookup(rs)), userId, at(now), open)
            .stream().filter(d -> couldBeACompany(d.symbol())).limit(PER_RUN).toList();
    }

    /** Whether a share held or watched is one the SEC is asked about: a company, or not known to be anything. */
    static boolean asksAbout(String symbol, String kind) {
        return ("equity".equals(kind) || "unknown".equals(kind)) && couldBeACompany(symbol);
    }

    private static boolean couldBeACompany(String symbol) {
        return Symbols.askable(symbol) && !Symbols.crypto(symbol) && !Symbols.moneyFund(symbol);
    }

    private void keep(Long userId, Due due, LocalDate since, SymbolFilings answer, Instant now) {
        boolean failed = "could_not_ask".equals(answer.outcome());
        Instant first = due.lookup() == null ? now : due.lookup().firstAskedAt();
        // A later answer covers a week. It is "none" only when there is none from before it either.
        boolean any = !failed && (!answer.safeFilings().isEmpty()
            || !jdbc.queryForList("SELECT 1 FROM company_filing WHERE security_id = ? LIMIT 1", Integer.class,
                due.securityId()).isEmpty());
        String outcome = failed ? null : "not_carried".equals(answer.outcome()) ? "not_carried"
            : any ? "found" : "nothing_in_range";
        jdbc.update("""
            INSERT INTO filing_lookup (user_id, security_id, outcome, answered_at, failure, first_asked_at,
                                       last_asked_at, ask_again_at, covered_from)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = COALESCE(EXCLUDED.outcome, filing_lookup.outcome),
                answered_at = COALESCE(EXCLUDED.answered_at, filing_lookup.answered_at),
                failure = EXCLUDED.failure, last_asked_at = EXCLUDED.last_asked_at,
                ask_again_at = EXCLUDED.ask_again_at
            """, userId, due.securityId(), outcome, failed ? null : at(now), failed ? sentence(answer.detail()) : null,
            at(first), at(now), at(now.plus("not_carried".equals(outcome) ? AFTER_NO : AGAIN)), Date.valueOf(since));
        if (failed) {
            return;
        }
        LocalDate today = now.atZone(NEW_YORK).toLocalDate();
        jdbc.batchUpdate("""
            INSERT INTO company_filing (user_id, security_id, accession_number, cik, primary_document, form, filed_on,
                                        accepted_at, items, kind, words, first_seen_at, is_news)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, security_id, accession_number) DO NOTHING
            """, answer.safeFilings().stream().map(f -> new Object[] {userId, due.securityId(), f.accessionNumber(),
                answer.cik(), f.primaryDocument(), f.form(), Date.valueOf(f.filedOn()), at(f.acceptedAt()),
                array(f.items()), f.kind(), array(f.words()), at(now), isNews(f, first, today)}).toList());
    }

    /** With no time on it, a filing of the day the share was first asked about is taken as history. */
    private static boolean isNews(MarketDataClient.WireFiling f, Instant firstAskedAt, LocalDate today) {
        return !f.filedOn().isBefore(today.minusDays(NEWS_DAYS))
            && (f.acceptedAt() != null ? !f.acceptedAt().isBefore(firstAskedAt)
                : f.filedOn().isAfter(firstAskedAt.atZone(NEW_YORK).toLocalDate()));
    }

    private static String[] array(List<String> words) {
        return words == null ? new String[0] : words.toArray(String[]::new);
    }

    static String sentence(String text) {
        String said = text == null || text.isBlank() ? "The SEC could not be asked" : text.strip();
        return said.endsWith(".") ? said : said + ".";
    }

    // ---------- a symbol's page ----------

    /** What is kept. Nothing is asked for here. */
    public Filings of(Long userId, String raw) {
        Security security = symbols.find(userId, raw).orElse(null);
        if (security == null) {
            return nothing(raw, "not_asked", "Nothing here has this symbol yet. Watch it first.");
        }
        String symbol = security.getSymbol();
        Lookup kept = jdbc.query("""
            SELECT outcome, answered_at, failure, first_asked_at, ask_again_at, covered_from FROM filing_lookup
            WHERE security_id = ?
            """, (rs, i) -> lookup(rs), security.getId()).stream().findFirst().orElse(null);
        String off = off();
        if (kept == null || kept.outcome() == null) {
            String why = whyNever(userId, security);
            if (why != null) {
                return nothing(symbol, "not_applicable", why);
            }
            if (off != null) {
                return nothing(symbol, "off", off);
            }
            if (kept != null) {
                return nothing(symbol, "could_not_ask", kept.failure() + " It is tried again after "
                    + moment(kept.askAgainAt()) + ".");
            }
            return nothing(symbol, "not_asked", followed(userId, security.getId())
                ? "Its filings have not been looked up yet. They come in with the price refreshes, a few symbols at a time."
                : "Filings are looked up for what you hold or watch. Watch it first.");
        }
        String says = switch (kept.outcome()) {
            case "not_carried" -> "The SEC's list of companies does not have this ticker, as is usual for a fund or a "
                + "foreign listing. It is looked up again after " + moment(kept.askAgainAt()) + ".";
            case "nothing_in_range" -> "The SEC has no filings from it since " + Dates.date(kept.coveredFrom()) + ".";
            default -> null;
        };
        String trouble = off != null ? off : kept.failure();
        if (trouble != null) {
            says = (says == null ? "" : says + " ") + "This is from " + moment(kept.answeredAt()) + ". " + trouble;
        }
        Long id = security.getId();
        return new Filings(symbol, kept.outcome(), says, kept.answeredAt(), kept.coveredFrom(),
            group(id, "kind NOT IN ('insider', 'other')"), group(id, "kind = 'insider'"), group(id, "kind = 'other'"));
    }

    private static Filings nothing(String symbol, String outcome, String says) {
        var none = new Group(0, List.of());
        return new Filings(symbol, outcome, says, null, null, none, none, none);
    }

    /** Why it would never be asked about, or null when it would. */
    private String whyNever(Long userId, Security security) {
        if (security.isCash() || Symbols.moneyFund(security.getSymbol())) {
            return "This is cash. Only companies are looked up.";
        }
        if (security.isCrypto()) {
            return "A coin files nothing with the SEC.";
        }
        if (!Symbols.askable(security.getSymbol())) {
            return "This is not a ticker, so there is nothing to look it up by.";
        }
        String kind = jdbc.queryForObject("SELECT kind FROM v_security_kind WHERE user_id = ? AND security_id = ?",
            String.class, userId, security.getId());
        return "equity".equals(kind) || "unknown".equals(kind) ? null
            : "This is not a single company, and only companies are looked up.";
    }

    private boolean followed(Long userId, Long securityId) {
        return !jdbc.queryForList("SELECT 1 FROM v_followed_security WHERE user_id = ? AND security_id = ?",
            Integer.class, userId, securityId).isEmpty();
    }

    /** Asked of the service on this machine, and never of the SEC. */
    private String off() {
        var status = marketData.status();
        return status == null ? null : status.filingsOff();
    }

    private Group group(Long securityId, String which) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM company_filing WHERE security_id = ? AND " + which,
            Integer.class, securityId);
        return new Group(count == null ? 0 : count, jdbc.query("""
            SELECT accession_number, form, filed_on, accepted_at, items, kind, words, cik, primary_document
            FROM company_filing WHERE security_id = ? AND %s
            ORDER BY filed_on DESC, accession_number DESC LIMIT %d
            """.formatted(which, MOST), (rs, i) -> new Filing(rs.getString("accession_number"), rs.getString("form"),
                rs.getObject("filed_on", LocalDate.class), instant(rs, "accepted_at"), list(rs, "items"),
                rs.getString("kind"), list(rs, "words"),
                link(rs.getLong("cik"), rs.getString("accession_number"), rs.getString("primary_document"))),
            securityId));
    }

    /** Made from the parts kept, and only when each is what it should be: somebody clicks this. */
    static String link(long cik, String accession, String document) {
        return document == null || !DOCUMENT.matcher(document).matches() ? null
            : "https://www.sec.gov/Archives/edgar/data/" + cik + "/" + accession.replace("-", "") + "/" + document;
    }

    // ---------- a brief ----------

    /**
     * What no brief has said yet.
     *
     * @param lines a sentence each: the company's own newest first, then insiders' counted by symbol, then
     *     other forms counted
     * @param news whether any of it is worth a brief by itself. Forms with no plain name are not: a bank
     *     files dozens in a day
     * @param reported the symbols that filed results, an amended filing not being one
     */
    public record Unbriefed(List<Long> ids, List<String> lines, boolean news, List<String> reported) {
    }

    private record Told(long id, String symbol, String accession, String form, LocalDate on, String kind,
                        List<String> words) {
    }

    /** @param elsewhere accession numbers the same brief already says under Needs a look */
    public Unbriefed unbriefed(Long userId, Set<String> elsewhere) {
        List<Told> all = jdbc.query("""
            SELECT c.id, f.symbol, c.accession_number, c.form, c.filed_on, c.kind, c.words
            FROM company_filing c JOIN v_followed_security f ON f.security_id = c.security_id
            WHERE c.user_id = ? AND c.is_news AND c.briefed_at IS NULL
            ORDER BY c.filed_on DESC, c.accepted_at DESC NULLS LAST, f.symbol, c.id
            """, (rs, i) -> new Told(rs.getLong("id"), rs.getString("symbol"), rs.getString("accession_number"),
                rs.getString("form"), rs.getObject("filed_on", LocalDate.class), rs.getString("kind"),
                list(rs, "words")), userId);
        var lines = new java.util.ArrayList<String>();
        all.stream().filter(t -> !COUNTED.contains(t.kind()) && !elsewhere.contains(t.accession()))
            .map(FilingService::said).forEach(lines::add);
        for (String kind : List.of("insider", "other")) {
            all.stream().filter(t -> kind.equals(t.kind())).collect(java.util.stream.Collectors.groupingBy(Told::symbol,
                    java.util.TreeMap::new, java.util.stream.Collectors.counting()))
                .forEach((symbol, n) -> lines.add(symbol + ": " + n + " " + kind + (n == 1 ? " filing." : " filings.")));
        }
        return new Unbriefed(all.stream().map(Told::id).toList(), lines,
            all.stream().anyMatch(t -> !"other".equals(t.kind())),
            all.stream().filter(t -> "results".equals(t.kind()) && "8-K".equals(t.form())).map(Told::symbol).distinct()
                .toList());
    }

    private static String said(Told t) {
        String on = " on " + Dates.date(t.on());
        return switch (t.kind()) {
            case "results" -> t.symbol() + " filed its results (" + t.form() + ")" + on + "."
                + (t.words().size() > 1 ? " Also in it: " + String.join("; ", t.words().subList(1, t.words().size())) + "." : "");
            case "quarterly_report", "annual_report" ->
                t.symbol() + " filed its " + t.words().getFirst() + " (" + t.form() + ")" + on + ".";
            // The list does not say whose shares, or whether it is this company that holds them.
            case "large_holder" -> t.symbol() + ": a large holder filing (" + t.form() + ")" + on + ".";
            default -> t.symbol() + " filed an " + t.form() + on
                + (t.words().isEmpty() ? "." : ": " + String.join("; ", t.words()) + ".");
        };
    }

    public void briefed(List<Long> ids, Instant when) {
        jdbc.batchUpdate("UPDATE company_filing SET briefed_at = ? WHERE id = ?",
            ids.stream().map(id -> new Object[] {at(when), id}).toList());
    }

    // ---------- what needs a look ----------

    /** One filing that says something is wrong, with every followed symbol it is about. */
    public record Serious(String accessionNumber, String symbol, String text) {
    }

    /**
     * Bankruptcy, a material impairment, and earlier statements that cannot be relied on, filed since the share
     * was first asked about and in the last {@value #NEWS_DAYS} days. After that it is history, on the
     * symbol's page.
     */
    public List<Serious> serious(Long userId) {
        LocalDate from = Instant.now(clock).atZone(NEW_YORK).toLocalDate().minusDays(NEWS_DAYS);
        return jdbc.query("""
            SELECT c.accession_number, min(f.symbol) AS symbol, string_agg(f.symbol, ' and ' ORDER BY f.symbol) AS names,
                   count(*) AS shares, c.form, c.filed_on, c.items
            FROM company_filing c JOIN v_followed_security f ON f.security_id = c.security_id
            WHERE c.user_id = ? AND c.is_news AND c.filed_on >= ? AND c.kind IN ('results', 'event')
              AND c.items && ARRAY['1.03', '2.06', '4.02']
            GROUP BY c.accession_number, c.form, c.filed_on, c.items
            ORDER BY c.filed_on DESC, c.accession_number
            """, (rs, i) -> {
                var items = list(rs, "items");
                var said = new java.util.ArrayList<String>();
                if (items.contains("1.03")) {
                    said.add("a bankruptcy or receivership (item 1.03)");
                }
                if (items.contains("4.02")) {
                    said.add("that earlier financial statements cannot be relied on (item 4.02)");
                }
                if (items.contains("2.06")) {
                    said.add("a material impairment (item 2.06)");
                }
                return new Serious(rs.getString("accession_number"), rs.getString("symbol"),
                    rs.getString("names") + " reported " + String.join(", and ", said) + " in the " + rs.getString("form")
                        + " filed " + Dates.date(rs.getObject("filed_on", LocalDate.class)) + ".");
            }, userId, Date.valueOf(from));
    }

    // ---------- reading rows ----------

    private static Lookup lookup(ResultSet rs) throws SQLException {
        return new Lookup(rs.getString("outcome"), instant(rs, "answered_at"), rs.getString("failure"),
            instant(rs, "first_asked_at"), instant(rs, "ask_again_at"), rs.getObject("covered_from", LocalDate.class));
    }

    private static List<String> list(ResultSet rs, String column) throws SQLException {
        Array array = rs.getArray(column);
        return array == null ? List.of() : List.of((String[]) array.getArray());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }

    private String moment(Instant instant) {
        return Dates.moment(instant, clock.getZone());
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
