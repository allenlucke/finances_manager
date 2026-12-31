package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.service.ResultsHistoryService.Older;
import llc.feelingfroggy.finances.service.ResultsHistoryService.Standing;
import llc.feelingfroggy.finances.service.SessionReturns.Prices;
import llc.feelingfroggy.finances.service.SessionReturns.Reason;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * What shares did after a set of dated events, against the market over the same sessions (M13d, D-19). The
 * only place this is worked out, and only from {@code daily_close}, through {@link SessionReturns}.
 *
 * <p>Day 0 is the first session whose close came after the event was public. An event with no time of day is
 * taken as after the close. Each return is measured from the close of day 0, which is what somebody who
 * heard it could have had, and from the close before it, which has the move the news made as well.
 *
 * <p>A set whose events are all about SPY is about the market itself, and SPY less SPY is nothing. There the
 * other side is SPY's average return over every stretch of the same length that began from the first event's
 * day 0 to the last one's, the events' own among them.
 *
 * <p>An event without a close it needs is left out of that horizon and counted, never taken as zero. So is
 * one with a split inside the days measured: the closes kept are in the shares of their own day.
 *
 * <p>Nothing is fetched here. What is missing is asked for through {@link CloseHistoryService}, and a later
 * run has it.
 */
@Service
public class EventStudyService {

    public static final String MARKET = SessionReturns.MARKET;
    public static final String RESULTS = "results";
    static final List<Integer> HORIZONS = List.of(1, 5, 20);
    /** The one a sentence quotes. */
    static final int QUOTED = 5;
    static final int ENOUGH = 30;
    static final int TO_HOLD_OUT = 60;
    static final int MOST_SYMBOLS = 200;
    /** An event entered longer after its day than this is history, and no brief has it. */
    static final int NEWS_DAYS = 7;

    /** Days asked for before the first event and after the last: enough for a holiday week and 20 sessions. */
    private static final int DAYS_BEFORE = 10;
    private static final int DAYS_AFTER = 45;
    private static final int LONGEST = 20;

    private static final ZoneId NEW_YORK = SessionReturns.NEW_YORK;
    private static final LocalTime OPENS = LocalTime.of(9, 30);
    private static final LocalTime CLOSES = LocalTime.of(16, 0);
    private static final LocalTime CLOSES_EARLY = LocalTime.of(13, 0);
    private static final MathContext EXACT = MathContext.DECIMAL64;
    /** The size of t from which an average is unlikely to be chance alone. */
    private static final BigDecimal TWO = BigDecimal.valueOf(2);
    private static final List<String> NUMBERS = List.of("no", "one", "two", "three", "four", "five", "six", "seven",
        "eight", "nine", "ten", "eleven", "twelve");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final MarketEventService events;
    private final MarketService market;
    private final SymbolService symbols;
    private final SessionReturns returns;
    private final ResultsHistoryService resultsHistory;
    private final Clock clock;

    public EventStudyService(JdbcTemplate jdbc, MarketEventService events, MarketService market, SymbolService symbols,
                             CloseHistoryService closeHistory, ResultsHistoryService resultsHistory, Clock clock) {
        this.resultsHistory = resultsHistory;
        this.jdbc = jdbc;
        this.events = events;
        this.market = market;
        this.symbols = symbols;
        this.returns = new SessionReturns(jdbc, closeHistory);
        this.clock = clock;
    }

    // ---------- what a study says ----------

    /** Percents to two decimals. {@code positive} is how many were above nothing. */
    public record Stats(BigDecimal mean, BigDecimal median, int positive, BigDecimal best, BigDecimal worst) {
    }

    /**
     * The same events measured from one starting close.
     *
     * @param excess the share's return less SPY's; for an event that said down, with its sign turned round. In a
     *     study of the market itself, SPY's return less its average over every stretch of that length
     * @param share the share's own return, as it was, and {@code market} SPY's over the same sessions; in a
     *     study of the market itself, {@code market} is over every stretch, event or not
     * @param t the mean excess over its standard error; null with fewer than two events or no spread
     * @param chance what that says, in words; never null
     * @param stretches in a study of the market itself, how many {@code market} is over; otherwise null
     */
    public record Measure(Stats excess, Stats share, Stats market, BigDecimal t, String chance, Integer stretches) {
    }

    /** A stretch of the events, in the order they happened, measured from the close of day 0. */
    public record Part(int counted, LocalDate from, LocalDate to, BigDecimal meanExcess, BigDecimal medianExcess) {
    }

    /**
     * @param sessions how many after day 0
     * @param counted the events measured; the rest were left out of this horizon
     * @param fromDay0 from the close of day 0, and {@code fromBefore} from the close before it; both null
     *     when nothing was counted
     * @param earlier the first two thirds, and {@code later} the rest; null under {@value #TO_HOLD_OUT} events
     */
    public record Horizon(int sessions, int counted, Measure fromDay0, Measure fromBefore, Part earlier, Part later) {
    }

    /** Why one event is not in some of the horizons. {@code why} is the same in a word. */
    public record LeftOut(String symbol, LocalDate day, String kind, String who, List<Integer> sessions, String why,
                          String says) {
    }

    /**
     * One run.
     *
     * @param setId the set it ran on; null for results days, and once the set is gone
     * @param kind the one kind its events are, in lower case; null when they are of several
     * @param symbols the ones asked about, for results days; otherwise null
     * @param saidDown how many of the events said the share would fall
     * @param says the answer in a sentence, or null when nothing could be counted
     * @param cautions what to read before the figures
     * @param waitingFor symbols whose closes have been asked for and are not in
     * @param waitingForResults companies whose older results days have been asked for and are not all in
     * @param split results days by how the share took the news; null for a set, when no day could be told,
     *     and in a study kept from before there was one
     * @param aboutMarket whether every event is about SPY itself, so that it is measured against its own
     *     ordinary days; false in a study kept from before there were any
     */
    public record Study(Long id, Long setId, String name, String kind, List<String> symbols, Instant ranAt, int events,
                        int saidDown, String says, List<String> cautions, List<Horizon> horizons, List<LeftOut> leftOut,
                        List<String> waitingFor, List<String> waitingForResults, Split split, Boolean aboutMarket) {

        /** One kept from before results days went further back has none it waits for. */
        public Study {
            waitingForResults = waitingForResults == null ? List.of() : waitingForResults;
            aboutMarket = Boolean.TRUE.equals(aboutMarket);
        }

        Horizon at(int sessions) {
            return horizons.stream().filter(h -> h.sessions() == sessions).findFirst().orElseThrow();
        }

        private Study kept(Long newId, Long set) {
            return new Study(newId, set, name, kind, symbols, ranAt, events, saidDown, says, cautions, horizons,
                leftOut, waitingFor, waitingForResults, split, aboutMarket);
        }
    }

    /** What followed at one horizon for one group; {@code fromDay0} is null when nothing was counted. */
    public record After(int sessions, int counted, Measure fromDay0) {
    }

    /**
     * Results days that have one thing in common, told at the close of day 0.
     *
     * @param key {@code ahead} or {@code behind}
     * @param name the fact, in words, and never whether the news was good
     * @param events the days in it, whether or not enough sessions have passed to measure them
     * @param tooFew that and the counts, under {@value #ENOUGH} at any horizon; null when there are enough
     * @param says what followed over {@value #QUOTED} sessions, or null when nothing could be counted
     */
    public record Group(String key, String name, int events, String tooFew, String says, List<After> after) {
    }

    /**
     * The same results days in two, by whether the share did better or worse than SPY from the close before
     * day 0 to the close of day 0. What a company announced is not known here, so nothing says it was good.
     *
     * @param inNeither days that moved the same as the market, or whose move cannot be measured
     * @param says how a day is told, and how many are in neither group
     */
    public record Split(List<Group> groups, int inNeither, String says) {
    }

    /** The newest run of one question, and how many times it was asked. */
    public record Kept(Long id, Long setId, String name, Instant ranAt, int runs, int events, String says,
                       boolean tooFew) {
    }

    // ---------- the parts it is worked out from ----------

    /** One event before anything is measured. {@code timing} is null when nobody knows. */
    private record Case(long securityId, String symbol, LocalDate day, String timing, String kind, String who,
                        String direction) {
    }

    /** Percents, exact. */
    private record Returns(BigDecimal share, BigDecimal market, BigDecimal excess) {
    }

    private record Counted(Case event, LocalDate day0, int index, Returns fromDay0, Returns fromBefore) {
    }

    /**
     * What SPY did over every stretch of one length in the dates of a set, event or not, in percent.
     *
     * @param missed stretches left out for want of a closing price at one end
     */
    private record Ordinary(List<BigDecimal> moves, int missed) {

        Returns against(Case event, BigDecimal its) {
            BigDecimal usual = mean(moves);
            BigDecimal excess = its.subtract(usual);
            return new Returns(its, usual, "down".equals(event.direction()) ? excess.negate() : excess);
        }
    }

    /** The two of one horizon: from a day 0, and from the close before it. */
    private record Usual(Ordinary fromDay0, Ordinary fromBefore) {
    }

    // ---------- running one ----------

    /** Measures every event of a set and keeps the answer. */
    @Transactional
    public Study ofSet(Long userId, Long setId) {
        var set = events.set(userId, setId).orElseThrow(() -> new DomainRuleViolation("There is no such set of events."));
        List<Case> cases = jdbc.query("""
            SELECT e.security_id, s.symbol, e.public_on, e.timing, e.kind, e.who, e.direction
            FROM market_event e JOIN security s ON s.id = e.security_id
            WHERE e.user_id = ? AND e.event_set_id = ? ORDER BY e.public_on, s.symbol, e.id
            """, (rs, i) -> new Case(rs.getLong("security_id"), rs.getString("symbol"),
                rs.getObject("public_on", LocalDate.class), rs.getString("timing"), rs.getString("kind"),
                rs.getString("who"), rs.getString("direction")), userId, setId);
        if (cases.isEmpty()) {
            throw new DomainRuleViolation("\"" + set.name() + "\" has no events in it, so there is nothing to study.");
        }
        if (aboutMarket(cases) && cases.stream().map(Case::day).distinct().count() < 2) {
            throw new DomainRuleViolation("\"" + set.name() + "\" is about the market itself, which is compared with all "
                + "the days from its first event to its last. Add at least one more day.");
        }
        return keep(userId, "set " + setId, study(userId, setId, set.name(), null, cases, List.of(
            "A person chose these events. Which ones were left out matters as much as which are in."), List.of()));
    }

    /**
     * Measures the days these companies reported results, from the 8-K filings kept, and keeps the answer.
     * Where they do not go back to 2016 yet they are asked for, and that stands even when this is refused.
     */
    @Transactional(noRollbackFor = DomainRuleViolation.class)
    public Study ofResults(Long userId, List<String> asked) {
        var names = new TreeSet<String>();
        asked.stream().filter(s -> s != null && !s.isBlank()).forEach(s -> names.add(events.share(userId, s)));
        if (names.isEmpty() || names.size() > MOST_SYMBOLS) {
            throw new DomainRuleViolation("Name from 1 to " + MOST_SYMBOLS + " companies.");
        }
        var cases = new ArrayList<Case>();
        var none = new ArrayList<String>();
        for (String symbol : names) {
            List<Case> found = symbols.find(userId, symbol).map(s -> resultsOf(s)).orElse(List.of());
            cases.addAll(found);
            if (found.isEmpty()) {
                none.add(symbol);
            }
        }
        List<Older> older = resultsHistory.want(userId, names);
        String off = resultsHistory.off();
        List<String> about = olderResults(older, off);
        if (cases.isEmpty()) {
            throw new DomainRuleViolation("No results day is kept for " + and(none) + ". Filings are looked up for "
                + "what is held or watched." + about.stream().map(s -> " " + s).collect(Collectors.joining()));
        }
        var chosen = new ArrayList<>(List.of("A person chose these companies, knowing how they have done since. "
            + "Which ones were left out matters as much as which are in."));
        if (!none.isEmpty()) {
            chosen.add("No results day is kept for " + and(none) + ", so " + (none.size() == 1 ? "it is" : "they are")
                + " not in this. Filings are looked up for what is held or watched.");
        }
        chosen.addAll(about);
        return keep(userId, RESULTS + " " + String.join(" ", names),
            study(userId, null, "Results days", List.copyOf(names), cases, chosen,
                off != null ? List.of() : older.stream().filter(Older::coming).map(Older::symbol).toList()));
    }

    /** What is not in of the years before, a sentence for each way that can be. Nothing when it all is. */
    private static List<String> olderResults(List<Older> older, String off) {
        var out = new ArrayList<String>();
        String back = Dates.date(ResultsHistoryService.FROM);
        List<String> coming = older.stream().filter(Older::coming).map(Older::symbol).toList();
        if (!coming.isEmpty()) {
            out.add("Older results days are not all in for " + (older.size() == 1 ? coming.getFirst()
                : coming.size() + " of the " + older.size() + " companies: " + and(coming)) + ". "
                + (off == null ? "They have been asked for, back to " + back + ", and come in a few companies at a time. "
                    + "Run the study again once they are in." : off));
        }
        if (off == null) {
            older.stream().filter(o -> o.standing() == Standing.COULD_NOT_ASK).forEach(o ->
                out.add("The SEC could not be asked for the older ones of " + o.symbol() + ". " + o.failure()));
        }
        BiConsumer<Standing, Function<List<String>, String>> say = (standing, words) -> {
            List<String> those = older.stream().filter(o -> o.standing() == standing).map(Older::symbol).toList();
            if (!those.isEmpty()) {
                out.add(words.apply(those));
            }
        };
        say.accept(Standing.NOT_FOLLOWED, s -> and(s) + (s.size() == 1 ? " is" : " are") + " not held or watched, so "
            + "older results days are not asked for. Watch " + (s.size() == 1 ? "it" : "them") + " first.");
        say.accept(Standing.NOT_A_COMPANY, s -> and(s) + (s.size() == 1 ? " is not a single company, and only companies "
            : " are not single companies, and only companies ") + "report results.");
        say.accept(Standing.NOT_LISTED, s -> "The SEC's list of companies does not have " + and(s) + ", as is usual for a "
            + "fund or a foreign listing.");
        say.accept(Standing.NONE, s -> "The SEC has no 8-K with results from " + and(s) + " since " + back + ".");
        // A company that is younger, or that took another number at the SEC when it was reorganised.
        older.stream().filter(o -> o.first() != null && o.first().isAfter(ResultsHistoryService.FROM.plusMonths(6)))
            .forEach(o -> out.add("The first results the SEC's list has for " + o.symbol() + " are from "
                + Dates.date(o.first()) + "."));
        return out;
    }

    /** An amended 8-K is about results already out, so only the first filing is a results day. */
    private List<Case> resultsOf(Security security) {
        return jdbc.query("""
            SELECT filed_on, accepted_at FROM (
                SELECT DISTINCT ON (accession_number) filed_on, accepted_at, accession_number FROM (
                    SELECT security_id, filed_on, accepted_at, accession_number FROM company_filing
                    WHERE kind = 'results' AND form = '8-K' AND '2.02' = ANY (items)
                    UNION ALL
                    SELECT security_id, filed_on, accepted_at, accession_number FROM results_filing) either
                WHERE security_id = ? ORDER BY accession_number, accepted_at NULLS LAST) once
            ORDER BY filed_on, accepted_at NULLS LAST, accession_number
            """, (rs, i) -> {
                var accepted = rs.getObject("accepted_at", OffsetDateTime.class);
                // The day it was accepted, not filed: one accepted in the evening is filed the next day.
                var there = accepted == null ? null : accepted.atZoneSameInstant(NEW_YORK);
                return new Case(security.getId(), security.getSymbol(),
                    there == null ? rs.getObject("filed_on", LocalDate.class) : there.toLocalDate(),
                    there == null ? null : timing(there.toLocalDate(), there.toLocalTime()), RESULTS, null, null);
            }, security.getId());
    }

    private static boolean aboutMarket(List<Case> cases) {
        return cases.stream().allMatch(c -> MARKET.equals(c.symbol()));
    }

    private static String timing(LocalDate day, LocalTime time) {
        return time.isBefore(OPENS) ? "before"
            : time.isBefore(shutsEarly(day) ? CLOSES_EARLY : CLOSES) ? "during" : "after";
    }

    /** The three short days: before July 4, after Thanksgiving, and December 24. */
    private static boolean shutsEarly(LocalDate day) {
        return (day.getMonth() == Month.JULY && day.getDayOfMonth() == 3)
            || (day.getMonth() == Month.DECEMBER && day.getDayOfMonth() == 24)
            || (day.getMonth() == Month.NOVEMBER && day.equals(
                day.with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY)).plusDays(1)));
    }

    private Study keep(Long userId, String question, Study study) {
        Long id = jdbc.queryForObject("""
            INSERT INTO event_study (user_id, event_set_id, question, kind, ran_at, result)
            VALUES (?, ?, ?, ?, ?, ?::jsonb) RETURNING id
            """, Long.class, userId, study.setId(), question, study.kind(), study.ranAt().atOffset(ZoneOffset.UTC),
            JSON.writeValueAsString(study));
        return study.kept(id, study.setId());
    }

    // ---------- the arithmetic ----------

    private Study study(Long userId, Long setId, String name, List<String> asked, List<Case> cases,
                        List<String> chosen, List<String> waitingForResults) {
        Instant now = Instant.now(clock);
        LocalDate last = SessionReturns.lastThatCanHaveClosed(now);
        LocalDate from = cases.stream().map(Case::day).min(Comparator.naturalOrder()).orElseThrow().minusDays(DAYS_BEFORE);
        LocalDate to = cases.stream().map(Case::day).max(Comparator.naturalOrder()).orElseThrow().plusDays(DAYS_AFTER);

        Security spy = market.securityFor(userId, MARKET);
        Prices spyPrices = returns.prices(spy.getId(), MARKET, from, to);
        returns.ask(userId, spy.getId(), spyPrices, from, to, last);
        Map<Long, List<Case>> bySecurity = cases.stream()
            .collect(Collectors.groupingBy(Case::securityId, LinkedHashMap::new, Collectors.toList()));
        var shares = new HashMap<Long, Prices>();
        bySecurity.forEach((id, its) -> {
            Prices p = returns.prices(id, its.getFirst().symbol(), from, to);
            shares.put(id, p);
            returns.ask(userId, id, p, its.stream().map(Case::day).min(Comparator.naturalOrder()).orElseThrow().minusDays(DAYS_BEFORE),
                its.stream().map(Case::day).max(Comparator.naturalOrder()).orElseThrow().plusDays(DAYS_AFTER), last);
        });

        List<LocalDate> sessions = SessionReturns.sessions(spyPrices, from, to);
        var counted = new TreeMap<Integer, List<Counted>>();
        HORIZONS.forEach(h -> counted.put(h, new ArrayList<>()));
        var leftOut = new ArrayList<LeftOut>();
        var waiting = new TreeSet<String>();
        var resultsDays = new HashSet<List<Object>>();
        var ahead = new HashSet<Case>();
        var behind = new HashSet<Case>();
        int different = 0;
        for (Case event : cases) {
            int zero = dayZero(sessions, event);
            var reasons = new LinkedHashMap<Reason, List<Integer>>();
            boolean again = asked != null && !resultsDays.add(List.of(event.securityId(), zero));
            if (asked != null && !again) {
                different++;
                int took = reaction(shares.get(event.securityId()), spyPrices, sessions, zero, last);
                if (took != 0) {
                    (took > 0 ? ahead : behind).add(event);
                }
            }
            for (int h : HORIZONS) {
                Reason reason = again ? new Reason("repeated", "Another filing is about the same results day, and a day is counted once.")
                    : whyNot(spyPrices, sessions, zero, h, last, waiting);
                if (reason == null) {
                    reason = whyNot(shares.get(event.securityId()), sessions, zero, h, last, waiting);
                }
                if (reason != null) {
                    reasons.computeIfAbsent(reason, r -> new ArrayList<>()).add(h);
                    continue;
                }
                Prices share = shares.get(event.securityId());
                counted.get(h).add(new Counted(event, sessions.get(zero), zero,
                    returns(event, share, spyPrices, sessions.get(zero), sessions.get(zero + h)),
                    returns(event, share, spyPrices, sessions.get(zero - 1), sessions.get(zero + h))));
            }
            reasons.forEach((reason, left) -> leftOut.add(new LeftOut(event.symbol(), event.day(), event.kind(),
                event.who(), left, reason.why(), reason.says())));
        }

        boolean ofMarket = aboutMarket(cases);
        var usual = new HashMap<Integer, Usual>();
        if (ofMarket) {
            int first = cases.stream().mapToInt(c -> dayZero(sessions, c)).min().orElseThrow();
            int end = cases.stream().mapToInt(c -> dayZero(sessions, c)).max().orElseThrow();
            for (int h : HORIZONS) {
                if (counted.get(h).isEmpty()) {
                    continue;
                }
                var its = new Usual(ordinary(spyPrices, sessions, first, end, h, last, waiting),
                    ordinary(spyPrices, sessions, first - 1, end - 1, h + 1, last, waiting));
                usual.put(h, its);
                counted.get(h).replaceAll(c -> new Counted(c.event(), c.day0(), c.index(),
                    its.fromDay0().against(c.event(), c.fromDay0().share()),
                    its.fromBefore().against(c.event(), c.fromBefore().share())));
            }
        }

        List<Horizon> horizons = HORIZONS.stream().map(h -> horizon(h, counted.get(h), usual.get(h))).toList();
        var kinds = cases.stream().map(c -> c.kind().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        int down = (int) cases.stream().filter(c -> "down".equals(c.direction())).count();
        Split split = ahead.isEmpty() && behind.isEmpty() ? null : new Split(List.of(
            group("ahead", "Rose more than the market on the news", ahead, counted),
            group("behind", "Fell behind the market on the news", behind, counted)),
            different - ahead.size() - behind.size(), howTold(different - ahead.size() - behind.size()));
        var closes = new ArrayList<>(shares.values());
        closes.add(spyPrices);
        Horizon quoted = horizons.stream().filter(h -> h.sessions() == QUOTED).findFirst().orElseThrow();
        return new Study(null, setId, name, kinds.size() == 1 ? kinds.iterator().next() : null, asked, now, cases.size(),
            down, quoted.counted() == 0 ? null : "From the close of day 0, the " + answer(quoted, down > 0, ofMarket),
            cautions(cases, down, counted, horizons, split, ofMarket ? aboutTheMarket(cases, sessions, usual) : List.of(),
                chosen, closes), horizons, leftOut, List.copyOf(waiting), waitingForResults, split, ofMarket);
    }

    /**
     * SPY over every stretch of {@code length} sessions whose first close is on one of these sessions. One that
     * is not over yet is not a stretch, and one with no close at an end is counted as missed.
     */
    private static Ordinary ordinary(Prices spy, List<LocalDate> sessions, int from, int to, int length, LocalDate last,
                                     Collection<String> waiting) {
        var moves = new ArrayList<BigDecimal>();
        int missed = 0;
        for (int i = Math.max(from, 0); i <= to && i + length < sessions.size(); i++) {
            LocalDate begins = sessions.get(i);
            LocalDate ends = sessions.get(i + length);
            if (ends.isAfter(last)) {
                break;
            }
            if (SessionReturns.missing(spy, begins, waiting) != null || SessionReturns.missing(spy, ends, waiting) != null
                    || SessionReturns.split(spy, sessions.subList(i + 1, i + length + 1)) != null) {
                missed++;
            } else {
                moves.add(move(spy, begins, ends));
            }
        }
        return new Ordinary(moves, missed);
    }

    /**
     * Whether the share did better than SPY from the close before day 0 to the close of day 0: 1, or -1 for
     * worse. 0 when it did the same, or when that cannot be measured.
     */
    private static int reaction(Prices share, Prices spy, List<LocalDate> sessions, int zero, LocalDate last) {
        // What is waited for is said by the horizons, so nothing is named from here.
        var unsaid = new HashSet<String>();
        if (whyNot(spy, sessions, zero, 0, last, unsaid) != null || whyNot(share, sessions, zero, 0, last, unsaid) != null) {
            return 0;
        }
        LocalDate before = sessions.get(zero - 1);
        LocalDate day0 = sessions.get(zero);
        return move(share, before, day0).compareTo(move(spy, before, day0));
    }

    /** One half of the split, from the events already counted, so no figure in it is worked out another way. */
    private static Group group(String key, String name, Collection<Case> its, Map<Integer, List<Counted>> counted) {
        List<Horizon> horizons = HORIZONS.stream()
            .map(h -> horizon(h, counted.get(h).stream().filter(c -> its.contains(c.event())).toList(), null)).toList();
        Horizon quoted = horizons.stream().filter(h -> h.sessions() == QUOTED).findFirst().orElseThrow();
        return new Group(key, name, its.size(), tooFew(horizons).orElse(null),
            quoted.counted() == 0 ? null : "From the close of day 0, the " + answer(quoted, false, false),
            horizons.stream().map(h -> new After(h.sessions(), h.counted(), h.fromDay0())).toList());
    }

    private static String howTold(int inNeither) {
        return "What the companies announced is not known here. The days are told apart by what the share did against "
            + "SPY from the close before the news to the close of day 0. A share that fell less than SPY did counts as "
            + "rising more, and what followed is measured from the close of day 0, when this was known."
            + (inNeither == 0 ? "" : " " + (inNeither == 1 ? "1 results day is" : inNeither + " results days are")
                + " in neither group: the share moved the same as SPY, or a closing price to tell by is not here.");
    }

    /** Where in the sessions the first close after the event is. */
    private static int dayZero(List<LocalDate> sessions, Case event) {
        boolean beforeTheClose = "before".equals(event.timing()) || "during".equals(event.timing());
        LocalDate first = beforeTheClose ? event.day() : event.day().plusDays(1);
        int i = 0;
        while (i < sessions.size() && sessions.get(i).isBefore(first)) {
            i++;
        }
        return i;
    }

    /** Why this share, or SPY, cannot be measured from the close before day 0 to this horizon; null when it can. */
    private static Reason whyNot(Prices prices, List<LocalDate> sessions, int zero, int h, LocalDate last,
                                 Collection<String> waiting) {
        if (zero < 1 || zero + h >= sessions.size()) {
            return new Reason("gap", "Too few closing prices are kept for " + MARKET + " around those days.");
        }
        if (sessions.get(zero + h).isAfter(last)) {
            return new Reason("too_recent", h == 1 ? "The session after it is not over yet."
                : "The session " + h + " after it is not over yet.");
        }
        for (int at : List.of(zero - 1, zero, zero + h)) {
            Reason none = SessionReturns.missing(prices, sessions.get(at), waiting);
            if (none != null) {
                return none;
            }
        }
        return SessionReturns.split(prices, sessions.subList(zero, zero + h + 1));
    }

    private static Returns returns(Case event, Prices share, Prices spy, LocalDate from, LocalDate to) {
        BigDecimal its = move(share, from, to);
        BigDecimal markets = move(spy, from, to);
        BigDecimal excess = its.subtract(markets);
        return new Returns(its, markets, "down".equals(event.direction()) ? excess.negate() : excess);
    }

    private static BigDecimal move(Prices prices, LocalDate from, LocalDate to) {
        return SessionReturns.move(prices.at(from), prices.at(to));
    }

    /** {@code usual} only in a study of the market itself, and null in every other. */
    private static Horizon horizon(int sessions, List<Counted> counted, Usual usual) {
        if (counted.isEmpty()) {
            return new Horizon(sessions, 0, null, null, null, null);
        }
        Part earlier = null;
        Part later = null;
        if (counted.size() >= TO_HOLD_OUT) {
            var inOrder = counted.stream().sorted(Comparator.comparing(Counted::day0)).toList();
            int cut = inOrder.size() * 2 / 3;
            earlier = part(inOrder.subList(0, cut));
            later = part(inOrder.subList(cut, inOrder.size()));
        }
        return new Horizon(sessions, counted.size(),
            measure(counted, Counted::fromDay0, usual == null ? null : usual.fromDay0()),
            measure(counted, Counted::fromBefore, usual == null ? null : usual.fromBefore()), earlier, later);
    }

    private static Part part(List<Counted> counted) {
        Stats excess = stats(counted.stream().map(c -> c.fromDay0().excess()).toList());
        return new Part(counted.size(), counted.getFirst().day0(), counted.getLast().day0(), excess.mean(),
            excess.median());
    }

    private static Measure measure(List<Counted> counted, Function<Counted, Returns> from, Ordinary usual) {
        List<Returns> all = counted.stream().map(from).toList();
        List<BigDecimal> excess = all.stream().map(Returns::excess).toList();
        BigDecimal t = t(excess);
        String cases = excess.size() == 1 ? "1 event" : excess.size() + " events";
        return new Measure(stats(excess), stats(all.stream().map(Returns::share).toList()),
            stats(usual == null ? all.stream().map(Returns::market).toList() : usual.moves()), t,
            t == null ? "Over " + cases + " there is nothing to test it against."
                : "Over " + cases + ", this " + chance(t) + ".", usual == null ? null : usual.moves().size());
    }

    private static String chance(BigDecimal t) {
        return t.abs().compareTo(TWO) < 0 ? "could easily be chance" : "is unlikely to be chance alone";
    }

    private static Stats stats(List<BigDecimal> values) {
        List<BigDecimal> sorted = values.stream().sorted().toList();
        int n = sorted.size();
        return new Stats(cents(mean(sorted)), cents(sorted.get((n - 1) / 2).add(sorted.get(n / 2)).divide(TWO, EXACT)),
            (int) sorted.stream().filter(v -> v.signum() > 0).count(), cents(sorted.getLast()), cents(sorted.getFirst()));
    }

    private static BigDecimal mean(List<BigDecimal> values) {
        return values.stream().reduce(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(values.size()), EXACT);
    }

    private static BigDecimal cents(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** The mean over its standard error, with the spread taken over n - 1. As it is shown, so that is what is judged. */
    private static BigDecimal t(List<BigDecimal> values) {
        int n = values.size();
        if (n < 2) {
            return null;
        }
        BigDecimal mean = mean(values);
        BigDecimal spread = values.stream().map(v -> v.subtract(mean).pow(2, EXACT)).reduce(BigDecimal.ZERO, BigDecimal::add)
            .divide(BigDecimal.valueOf(n - 1L), EXACT);
        BigDecimal error = spread.divide(BigDecimal.valueOf(n), EXACT).sqrt(EXACT);
        // Rounding in the sixteenth figure is not a spread.
        return error.compareTo(new BigDecimal("0.000000001")) < 0 ? null : cents(mean.divide(error, EXACT));
    }

    // ---------- in words ----------

    /** "41 cases studied moved 0.30% more than the market over the next 5 sessions on average, which …" */
    private static String answer(Horizon h, boolean down, boolean ofMarket) {
        BigDecimal mean = h.fromDay0().excess().mean();
        String size = mean.abs().toPlainString() + "%";
        String moved = mean.signum() == 0 ? " moved the same as the market"
            : !down ? " moved " + size + (mean.signum() > 0 ? " more" : " less") + " than the market"
            : " moved " + size + (mean.signum() > 0 ? " the way the event said" : " against what the event said")
                + ", measured against the market,";
        BigDecimal t = h.fromDay0().t();
        if (ofMarket) {
            String ordinary = "SPY did over an average " + h.sessions() + " sessions in the same span of dates";
            String sessions = " over the next " + h.sessions() + " sessions";
            return h.counted() + (h.counted() == 1 ? " case" : " cases") + " studied moved "
                + (mean.signum() == 0 ? "the same" + sessions + " as " + ordinary
                    : !down ? size + (mean.signum() > 0 ? " more" : " less") + sessions + " than " + ordinary
                    : size + (mean.signum() > 0 ? " the way the event said" : " against what the event said") + sessions
                        + ", measured against what " + ordinary)
                + (t == null ? "." : ", which " + chance(t) + ".");
        }
        return h.counted() + (h.counted() == 1 ? " case" : " cases") + " studied" + moved + " over the next " + h.sessions()
            + " sessions on average" + (t == null ? "." : ", which " + chance(t) + ".");
    }

    /** What a study of the market itself compares, and what closing prices cannot show of it. */
    private static List<String> aboutTheMarket(List<Case> cases, List<LocalDate> sessions, Map<Integer, Usual> usual) {
        var out = new ArrayList<String>();
        if (!usual.isEmpty()) {
            var counts = HORIZONS.stream().filter(usual::containsKey).map(h -> usual.get(h).fromDay0().moves().size()
                + " of " + (h == 1 ? "1 session" : h + " sessions")).toList();
            LocalDate first = sessions.get(cases.stream().mapToInt(c -> dayZero(sessions, c)).min().orElseThrow());
            int end = cases.stream().mapToInt(c -> dayZero(sessions, c)).max().orElseThrow();
            out.add("These events are about the market itself, so there is no market beside it to compare with. SPY's return "
                + "after the events is compared with its average return over every stretch of the same length that began "
                + "from " + Dates.date(first) + " to " + Dates.date(sessions.get(Math.min(end, sessions.size() - 1)))
                + ", the event days included. How many stretches there were: " + and(counts) + ".");
            int missed = usual.values().stream().mapToInt(u -> Math.max(u.fromDay0().missed(), u.fromBefore().missed()))
                .max().orElse(0);
            if (missed > 0) {
                out.add("Up to " + missed + (missed == 1 ? " stretch has" : " stretches have") + " no closing price at one end "
                    + "and " + (missed == 1 ? "is" : "are") + " not in that average.");
            }
        }
        if (cases.stream().anyMatch(c -> "during".equals(c.timing()))) {
            out.add("For an event during the session, such as a statement at 2:00 pm, the close of day 0 is that same day's, "
                + "after it was known. The close before day 0 is the day before's, so what is measured from there has the "
                + "whole day of the event in it.");
        }
        out.add("Only closing prices are used. A move just before an announcement, which published research measured from "
            + "2:00 pm the day before to 2:00 pm, can only be approximated here.");
        return out;
    }

    private static List<String> cautions(List<Case> cases, int down, Map<Integer, List<Counted>> counted,
                                         List<Horizon> horizons, Split split, List<String> aboutTheMarket,
                                         List<String> chosen, List<Prices> prices) {
        boolean ofMarket = !aboutTheMarket.isEmpty();
        var out = new ArrayList<String>();
        if (prices.stream().flatMap(p -> p.closes().values().stream()).anyMatch(c -> "fake".equals(c.source()))) {
            out.add("These closing prices are fake. The result says nothing about any market.");
        }
        List<Counted> any = counted.values().stream().max(Comparator.comparingInt(List::size)).orElseThrow();
        if (any.isEmpty()) {
            out.add("No event could be counted yet. What was left out says why.");
            out.addAll(aboutTheMarket);
        } else {
            tooFew(horizons).ifPresent(out::add);
            out.addAll(aboutTheMarket);
            long names = any.stream().map(c -> c.event().securityId()).distinct().count();
            long months = any.stream().map(c -> YearMonth.from(c.day0())).distinct().count();
            out.add("The " + events(any.size()) + " counted " + (any.size() == 1 ? "is" : "are") + " on "
                + names + (names == 1 ? " symbol" : " symbols") + " in " + months + (months == 1 ? " month" : " months")
                + ". Events in the same weeks" + (ofMarket ? " share" : ", or on the same few symbols, share")
                + " their luck, so they are worth fewer separate cases than that.");
            long shared = overlapping(any);
            if (shared > 0) {
                out.add(events((int) shared) + (shared == 1 ? " is" : " are") + " within " + LONGEST
                    + " sessions of another on the same symbol, so some of the same days are counted more than once.");
            }
        }
        for (Horizon h : horizons) {
            if (h.earlier() != null && h.earlier().meanExcess().signum() * h.later().meanExcess().signum() < 0) {
                out.add("The two parts disagree " + after(h.sessions()) + ": the earlier " + h.earlier().counted()
                    + " events averaged " + signed(h.earlier().meanExcess())
                    + (ofMarket ? " against SPY's own average and the later " : " against the market and the later ")
                    + h.later().counted() + " averaged " + signed(h.later().meanExcess())
                    + ". A pattern that does not hold in the later part is probably not one.");
            }
        }
        out.addAll(chosen);
        int untimed = (int) cases.stream().filter(c -> c.timing() == null).count();
        if (untimed > 0) {
            out.add(events(untimed) + (untimed == 1 ? " has" : " have") + " no time of day on record. "
                + (untimed == 1 ? "It is" : "Each is") + " taken as after the close, so its day 0 is the next session.");
        }
        if (down > 0) {
            out.add(events(down) + " said down. For " + (down == 1 ? "it" : "those") + " the excess is turned round, so a "
                + (ofMarket ? "plus means SPY did what the event said. SPY's own return is as it was."
                    : "plus means the share did what the event said. The share's own return and SPY's are as they were."));
        }
        out.add("Costs are not counted. Dividends are not in the closing prices, "
            + (ofMarket ? "after the events or in the average." : "for the share or for SPY."));
        // One from day 0 and one from the close before it, at each horizon that counted something.
        int averages = 2 * (int) horizons.stream().filter(h -> h.counted() > 0).count();
        int added = split == null ? 0
            : (int) split.groups().stream().flatMap(g -> g.after().stream()).filter(a -> a.counted() > 0).count();
        if (averages > 0) {
            String shown = NUMBERS.get(averages + added);
            out.add(shown.substring(0, 1).toUpperCase(Locale.ROOT) + shown.substring(1) + " averages are shown"
                + (added == 0 ? "" : added == averages ? ", twice as many as without the split in two"
                    : ", " + NUMBERS.get(added) + " of them from the split in two")
                + ". Look at enough of them and one will look like something by chance.");
        }
        out.add("A past pattern is not a promise.");
        return out;
    }

    private static Optional<String> tooFew(List<Horizon> horizons) {
        var few = horizons.stream().filter(h -> h.counted() < ENOUGH).toList();
        if (few.isEmpty()) {
            return Optional.empty();
        }
        String counts = few.stream().map(h -> events(h.counted()) + " " + after(h.sessions())).collect(Collectors.joining(", "));
        return Optional.of("Too few to say: " + counts + ". Under " + ENOUGH + " events, an average is mostly luck.");
    }

    /** How many have another event on the same symbol whose sessions run into theirs. */
    private static long overlapping(List<Counted> counted) {
        return counted.stream().filter(c -> counted.stream().anyMatch(o -> o != c
            && o.event().securityId() == c.event().securityId() && Math.abs(o.index() - c.index()) < LONGEST)).count();
    }

    private static String after(int sessions) {
        return sessions == 1 ? "1 session after" : sessions + " sessions after";
    }

    private static String events(int n) {
        return n == 1 ? "1 event" : n + " events";
    }

    private static String signed(BigDecimal percent) {
        return (percent.signum() > 0 ? "+" : "") + percent.toPlainString() + "%";
    }

    private static String and(List<String> names) {
        return names.size() == 1 ? names.getFirst()
            : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    // ---------- what is kept ----------

    /** Every question ever studied, by its newest run, the one asked last first. */
    public List<Kept> all(Long userId) {
        return jdbc.query("""
            SELECT DISTINCT ON (question) id, event_set_id, result, count(*) OVER (PARTITION BY question) AS runs
            FROM event_study WHERE user_id = ? ORDER BY question, ran_at DESC, id DESC
            """, (rs, i) -> {
                Study s = read(rs.getString("result"), rs.getLong("id"), rs.getObject("event_set_id", Long.class));
                return new Kept(s.id(), s.setId(), s.symbols() == null ? s.name() : s.name() + ": " + String.join(", ", s.symbols()),
                    s.ranAt(), rs.getInt("runs"), s.events(), s.says(), s.at(QUOTED).counted() < ENOUGH);
            }, userId).stream().sorted(Comparator.comparing(Kept::ranAt).thenComparing(Kept::id).reversed()).toList();
    }

    public Optional<Study> one(Long userId, Long id) {
        return jdbc.query("SELECT id, event_set_id, result FROM event_study WHERE user_id = ? AND id = ?",
            (rs, i) -> read(rs.getString("result"), rs.getLong("id"), rs.getObject("event_set_id", Long.class)),
            userId, id).stream().findFirst();
    }

    private static Study read(String json, Long id, Long setId) {
        return JSON.readValue(json, Study.class).kept(id, setId);
    }

    /** Every run of the question this one answered. The events are not touched. @return false when there is none */
    @Transactional
    public boolean remove(Long userId, Long id) {
        return jdbc.update("""
            DELETE FROM event_study WHERE user_id = ? AND question =
                (SELECT question FROM event_study WHERE user_id = ? AND id = ?)
            """, userId, userId, id) > 0;
    }

    // ---------- a brief ----------

    /** @param events the ones no brief had, whether or not there was anything to say of them */
    public record Noticed(List<Long> events, List<String> lines) {
    }

    /**
     * What a kept study says of the kinds of event that just happened to something held or watched: one
     * line a kind. Only a study that counted {@value #ENOUGH} events is quoted. With fewer nothing is said.
     *
     * @param reported symbols whose results filing no brief has said yet
     */
    public Noticed forBrief(Long userId, List<String> reported) {
        record Entered(long id, String symbol, String kind) {
        }
        LocalDate today = Instant.now(clock).atZone(NEW_YORK).toLocalDate();
        List<Entered> entered = jdbc.query("""
            SELECT e.id, f.symbol, e.kind FROM market_event e JOIN v_followed_security f ON f.security_id = e.security_id
            WHERE e.user_id = ? AND e.briefed_at IS NULL AND e.public_on >= ? ORDER BY e.id
            """, (rs, i) -> new Entered(rs.getLong("id"), rs.getString("symbol"), rs.getString("kind")), userId,
            Date.valueOf(today.minusDays(NEWS_DAYS)));
        // An event about the market is told what a study of the market found, and one about a share never is.
        var lines = new ArrayList<String>();
        for (boolean ofMarket : new boolean[] {false, true}) {
            var byKind = new TreeMap<String, TreeSet<String>>();
            entered.stream().filter(e -> MARKET.equals(e.symbol()) == ofMarket).forEach(e ->
                byKind.computeIfAbsent(e.kind().toLowerCase(Locale.ROOT), k -> new TreeSet<>()).add(e.symbol()));
            if (!ofMarket) {
                reported.forEach(symbol -> byKind.computeIfAbsent(RESULTS, k -> new TreeSet<>()).add(symbol));
            }
            byKind.forEach((kind, names) -> quote(userId, kind, ofMarket)
                .ifPresent(said -> lines.add(and(List.copyOf(names)) + ": " + said)));
        }
        return new Noticed(entered.stream().map(Entered::id).toList(), lines);
    }

    /** "After results, the 41 cases studied moved 0.30% more than the market over the next 5 sessions …" */
    private Optional<String> quote(Long userId, String kind, boolean ofMarket) {
        return jdbc.query("""
            SELECT id, event_set_id, result FROM (
                SELECT DISTINCT ON (question) id, event_set_id, kind, ran_at, result FROM event_study
                WHERE user_id = ? ORDER BY question, ran_at DESC, id DESC) newest
            WHERE kind = ? ORDER BY ran_at DESC, id DESC
            """, (rs, i) -> read(rs.getString("result"), rs.getLong("id"), rs.getObject("event_set_id", Long.class)),
            userId, kind).stream().filter(s -> s.aboutMarket() == ofMarket && s.at(QUOTED).counted() >= ENOUGH).findFirst()
            .map(s -> "After " + (RESULTS.equals(kind) ? RESULTS : "\"" + kind + "\"") + ", the "
                + answer(s.at(QUOTED), s.saidDown() > 0, ofMarket));
    }

    public void briefed(List<Long> ids, Instant when) {
        jdbc.batchUpdate("UPDATE market_event SET briefed_at = ? WHERE id = ?",
            ids.stream().map(id -> new Object[] {when.atOffset(ZoneOffset.UTC), id}).toList());
    }
}
