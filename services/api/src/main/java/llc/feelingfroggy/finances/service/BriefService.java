package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.domain.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The briefs (M13b, D-20): what changed since the last one, then what needs a look, up to three times a
 * day.
 *
 * <p>The only place a brief is put together. What needs a look is {@link DigestService#compose} and its
 * sentences. A price here is a price and a move, and never what a holding is worth. A brief states what
 * happened and never says what to do about it.
 */
@Service
public class BriefService {

    private static final Logger log = LoggerFactory.getLogger(BriefService.class);

    /** A move that is named. Smaller ones are counted. */
    static final BigDecimal NAMED = new BigDecimal("2.0");
    /** As long as reads well in a phone's notification. */
    static final int LINES = 12;
    /** An ex-dividend date this near is said, once. */
    static final int DIVIDEND_DAYS = 3;
    /** How far back the first brief ever looks for a price. */
    private static final Duration FIRST = Duration.ofHours(24);

    /**
     * One brief, sent or not.
     *
     * @param slot which of the day's three, or null when somebody asked for it
     * @param slotTime the time that one was set for then
     * @param items how many things needed a look, in the brief or counted in it
     * @param sent whether any channel took it
     * @param deliveryError why not, or which channel did not. Null with {@code sent} false is a brief that
     *     had nothing new in it and was kept quiet, unless {@code noChannel}
     * @param noChannel none was set up, so it is kept in the app and nothing failed
     * @param deliveredTo the channels that took it, by name
     * @param unread whether nobody has opened it. One that was kept quiet never is
     * @param names what the shares in it are called, for those the text has by ticker only
     */
    public record Run(Long id, LocalDate forDate, Instant ranAt, boolean manual, Integer slot, LocalTime slotTime,
                      int items, boolean sent, String deliveryError, String body, boolean noChannel, String deliveredTo,
                      boolean unread, List<SymbolNames.Name> names) {
    }

    /** The brief before this one. {@code keys} is null when it is from before they were kept. */
    private record Previous(Instant at, Set<String> keys) {
    }

    private record Move(long securityId, String symbol, BigDecimal price, BigDecimal changePct, Instant asOf, String source,
                        LocalDate closeDate, Instant previousCloseAt) {
    }

    /** One that is unusual for its own share has the rank to say so. */
    private record Named(Move move, String rank) {

        boolean large() {
            return move.changePct().abs().compareTo(NAMED) >= 0;
        }
    }

    private record Fired(long id, String message, Instant at, boolean held) {
    }

    /** What needs a look and is about a share. The rest quote payees and what a person typed. */
    private static final Set<String> ABOUT_SHARES = Set.of("concentration", "filing", "order");

    /** @param shares whether it names shares, so that the first mention of each has its name */
    private record Line(String text, boolean shares) {
    }

    /**
     * A part of the brief.
     *
     * @param tail the line under its lines when so many of them did not fit, or null when there is none
     */
    private record Part(String heading, List<Line> lines, IntFunction<String> tail) {

        List<Line> written(int shown) {
            var all = new ArrayList<Line>();
            if (heading != null && shown > 0) {
                all.add(new Line(heading, false));
            }
            all.addAll(lines.subList(0, shown));
            String last = tail.apply(lines.size() - shown);
            if (last != null) {
                all.add(new Line(last, false));
            }
            return all;
        }
    }

    private record Brief(String body, boolean quiet, boolean news, List<DigestService.Item> items, List<Long> alerts,
                         List<Long> filings, List<SymbolProfileService.Coming> dividends, List<Long> events, List<Long> options,
                         boolean purchasesSaid, List<SymbolNames.Name> names) {
    }

    private final JdbcTemplate jdbc;
    private final DigestService digest;
    private final NoticePreferences preferences;
    private final Notifier notifier;
    private final Clock clock;
    private final TransactionTemplate apart;
    private final UnusualMoveService unusualMoves;
    private final FilingService filings;
    private final SymbolProfileService profiles;
    private final EventStudyService studies;
    private final OptionWatchService options;
    private final JournalService journal;
    private final SymbolNames names;

    public BriefService(JdbcTemplate jdbc, DigestService digest, NoticePreferences preferences, Notifier notifier,
                        Clock clock, PlatformTransactionManager transactions, UnusualMoveService unusualMoves,
                        FilingService filings, SymbolProfileService profiles, EventStudyService studies,
                        OptionWatchService options, JournalService journal, SymbolNames names) {
        this.names = names;
        this.journal = journal;
        this.options = options;
        this.studies = studies;
        this.unusualMoves = unusualMoves;
        this.filings = filings;
        this.profiles = profiles;
        this.jdbc = jdbc;
        this.digest = digest;
        this.preferences = preferences;
        this.notifier = notifier;
        this.clock = clock;
        this.apart = new TransactionTemplate(transactions);
        this.apart.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // --- when ------------------------------------------------------------------------------

    /**
     * The brief the timer should send now, if any: the latest one whose time has passed today, once. An app
     * that was off all morning sends the one it is time for and not the ones it missed: the later one says
     * everything they would have.
     */
    public Optional<Integer> due(Long userId) {
        var p = preferences.of(userId);
        if (!p.digestEnabled()) {
            return Optional.empty();
        }
        var now = LocalDateTime.now(clock);
        return p.briefs().stream()
            .filter(b -> b.on() && !now.toLocalTime().isBefore(b.at()))
            .max(Comparator.comparing(NoticePreferences.Slot::at))
            .map(NoticePreferences.Slot::slot)
            .filter(slot -> Objects.equals(0, jdbc.queryForObject(
                "SELECT count(*) FROM digest_run WHERE user_id = ? AND for_date = ? AND slot = ?",
                Integer.class, userId, now.toLocalDate(), slot)));
    }

    // --- sending ---------------------------------------------------------------------------

    /**
     * Puts a brief together and sends it. It is recorded whether or not anything went out, in a
     * transaction of its own, so "did it run" and "what did it say" have answers when sending failed.
     *
     * @param slot which of the day's three, or null when somebody asked for one now, which always goes out
     */
    public Run send(Long userId, Integer slot) {
        var p = preferences.of(userId);
        Instant now = Instant.now(clock);
        LocalDate today = LocalDate.now(clock);
        LocalTime at = slot == null ? null : p.brief(slot).orElseThrow().at();
        Brief brief = compose(userId, now);

        boolean sent = false;
        boolean told = true;
        boolean noChannel = false;
        String error = null;
        String to = null;
        if (brief.news() || slot == null || !p.quietWhenEmpty()) {
            if (!notifier.configured()) {
                noChannel = true;
            } else {
                try {
                    notifier.send(brief.quiet() ? "Finances: all quiet"
                        : at == null ? "Finances brief" : "Finances, " + Dates.time(at) + " brief", brief.body());
                    sent = true;
                    to = notifier.reached();
                } catch (Notifier.NotificationFailed e) {
                    error = e.getMessage();
                    sent = e.reachedAnother();
                    told = sent;
                    log.warn("brief not delivered everywhere: {}", e.getMessage());
                }
            }
        }
        return record(userId, new Run(null, today, now, slot == null, slot, at, brief.items().size(), sent, error,
            brief.body(), noChannel, to, true, brief.names()), brief, told);
    }

    private Run record(Long userId, Run run, Brief brief, boolean told) {
        Long id = apart.execute(status -> {
            if (told && !brief.alerts().isEmpty()) {
                jdbc.batchUpdate("UPDATE alert_event SET briefed_at = ? WHERE id = ?", brief.alerts().stream()
                    .map(alert -> new Object[] {Timestamp.from(run.ranAt()), alert}).toList());
            }
            // One that was kept quiet said nothing to anybody, so what was in it waits for the next.
            if (told && (run.sent() || brief.news())) {
                filings.briefed(brief.filings(), run.ranAt());
                profiles.briefed(userId, brief.dividends(), run.ranAt());
                studies.briefed(brief.events(), run.ranAt());
                options.briefed(brief.options(), run.ranAt());
            }
            return jdbc.queryForObject("""
                INSERT INTO digest_run (user_id, for_date, ran_at, manual, slot, slot_time, items, sent,
                                        delivery_error, body, item_keys, told, purchases_said, no_channel, delivered_to)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, run.forDate(), Timestamp.from(run.ranAt()), run.manual(), run.slot(),
                run.slotTime(), run.items(), run.sent(), run.deliveryError(), run.body(),
                brief.items().stream().map(DigestService.Item::key).toArray(String[]::new), told,
                told && (run.sent() || brief.news()) && brief.purchasesSaid(),
                run.noChannel(), run.deliveredTo());
        });
        return new Run(id, run.forDate(), run.ranAt(), run.manual(), run.slot(), run.slotTime(), run.items(),
            run.sent(), run.deliveryError(), run.body(), run.noChannel(), run.deliveredTo(),
            run.sent() || run.noChannel() || run.deliveryError() != null, run.names());
    }

    public List<Run> runs(Long userId, int size) {
        var known = names.known(userId);
        return jdbc.query("""
            SELECT r.*, f.unread FROM digest_run r JOIN v_brief_feed f ON f.kind = 'brief' AND f.source_id = r.id
            WHERE r.user_id = ? ORDER BY r.ran_at DESC, r.id DESC LIMIT ?
            """,
            (rs, i) -> new Run(rs.getLong("id"), rs.getObject("for_date", LocalDate.class),
                instant(rs, "ran_at"), rs.getBoolean("manual"), rs.getObject("slot", Integer.class),
                rs.getObject("slot_time", LocalTime.class), rs.getInt("items"), rs.getBoolean("sent"),
                rs.getString("delivery_error"), rs.getString("body"), rs.getBoolean("no_channel"),
                rs.getString("delivered_to"), rs.getBoolean("unread"), known.leftOut(rs.getString("body"))),
            userId, Math.min(Math.max(size, 1), 100));
    }

    // --- putting it together ---------------------------------------------------------------

    private Brief compose(Long userId, Instant now) {
        Optional<Previous> previous = previous(userId);
        List<Move> moves = moves(userId, previous.map(Previous::at).orElse(now.minus(FIRST)));
        List<Named> named = moves.stream().filter(m -> m.changePct() != null)
            .map(m -> new Named(m, unusualMoves.of(m.securityId()).rank()))
            .filter(n -> n.large() || n.rank() != null)
            // One that is unusual for its share first, whatever its size.
            .sorted(Comparator.comparing((Named n) -> n.rank() == null)
                .thenComparing(n -> n.move().changePct().abs(), Comparator.reverseOrder())
                .thenComparing(n -> n.move().symbol()))
            .toList();
        List<Fired> alerts = alerts(userId);
        List<DigestService.Item> items = digest.compose(userId);
        // With no earlier brief to compare with, everything is said and nothing is called new.
        Set<String> before = previous.map(Previous::keys).orElse(null);
        List<DigestService.Item> fresh = before == null ? items
            : items.stream().filter(i -> !before.contains(i.key())).toList();

        var filed = filings.unbriefed(userId, items.stream().map(DigestService.Item::key)
            .filter(k -> k.startsWith("filing:")).map(k -> k.substring("filing:".length()))
            .collect(Collectors.toSet()));
        LocalDate today = now.atZone(clock.getZone()).toLocalDate();
        var studied = studies.forBrief(userId, filed.reported());
        var dividends = profiles.dividendsComing(userId, today, today.plusDays(DIVIDEND_DAYS));
        var optioned = options.unbriefed(userId);
        // A day of small moves is not news. They are counted in a brief that has something else to say.
        boolean news = !named.isEmpty() || !alerts.isEmpty() || !fresh.isEmpty() || filed.news()
            || !dividends.isEmpty() || !studied.lines().isEmpty() || !optioned.unusual().isEmpty();

        var parts = new ArrayList<Part>();
        if (!moves.isEmpty()) {
            parts.add(marketPart(moves, named));
        }
        if (!alerts.isEmpty()) {
            parts.add(alertPart(alerts));
        }
        if (!filed.lines().isEmpty()) {
            parts.add(new Part("Filed with the SEC:", filed.lines().stream().map(BriefService::bullet).toList(),
                left -> left == 0 ? null : left + " more " + (left == 1 ? "is" : "are") + " on the symbols' own pages."));
        }
        if (!studied.lines().isEmpty()) {
            parts.add(new Part("Studied before, about the past and not a forecast:",
                studied.lines().stream().map(BriefService::bullet).toList(),
                left -> left == 0 ? null : left + " more " + (left == 1 ? "study is" : "studies are")
                    + " on the Event studies screen."));
        }
        if (!dividends.isEmpty()) {
            parts.add(new Part("Dividends coming:", dividends.stream().map(d -> new Line(said(d), true)).toList(),
                left -> left == 0 ? null : left + " more " + (left == 1 ? "goes" : "go") + " ex-dividend within "
                    + DIVIDEND_DAYS + " days."));
        }
        // Large single contracts alone are no news, and do not stand under "Nothing new". They wait for the next.
        var optionLines = news ? Stream.concat(optioned.unusual().stream(), optioned.large().stream()).toList()
            : List.<String>of();
        if (!optionLines.isEmpty()) {
            parts.add(new Part("Options, estimated from a delayed feed:",
                optionLines.stream().map(BriefService::bullet).toList(),
                left -> left == 0 ? null : left + " more " + (left == 1 ? "is" : "are") + " on the symbols' own pages."));
        }
        if (!items.isEmpty()) {
            parts.add(lookPart(items.size(), fresh, before != null));
        }
        boolean quiet = parts.isEmpty();
        // Neither news nor something that needs a look, so a brief is not sent for it and it does not end the quiet.
        String purchases = journal.forBrief(userId);
        if (purchases != null) {
            parts.add(new Part(null, List.of(new Line(purchases, false)), left -> null));
        }
        // After the cut, so that the mention with the name is one that is in the brief.
        var known = names.known(userId);
        var said = new HashSet<String>();
        var lines = new ArrayList<String>();
        for (Line line : fitted(parts, news ? LINES : LINES - 1)) {
            lines.add(line.shares() ? known.firstInFull(line.text(), said) : line.text());
        }
        if (quiet) {
            lines.add(0, "All quiet: nothing needs a look.");
        } else if (!news) {
            lines.add(0, "Nothing new since the last brief.");
        }
        String body = String.join("\n", lines);
        return new Brief(body, quiet, news, items,
            alerts.stream().map(Fired::id).toList(), filed.ids(), dividends, studied.events(), news ? optioned.ids() : List.of(),
            purchases != null && lines.contains(purchases), known.leftOut(body));
    }

    private static Line bullet(String about) {
        return new Line("• " + about, true);
    }

    /** Each part takes a line in turn until there is no room for another; what is left over is counted. */
    private static List<Line> fitted(List<Part> parts, int room) {
        int[] shown = new int[parts.size()];
        boolean grew = true;
        while (grew) {
            grew = false;
            for (int i = 0; i < shown.length; i++) {
                if (shown[i] == parts.get(i).lines().size()) {
                    continue;
                }
                shown[i]++;
                if (written(parts, shown).size() <= room) {
                    grew = true;
                } else {
                    shown[i]--;
                }
            }
        }
        return written(parts, shown);
    }

    private static List<Line> written(List<Part> parts, int[] shown) {
        var all = new ArrayList<Line>();
        for (int i = 0; i < shown.length; i++) {
            all.addAll(parts.get(i).written(shown[i]));
        }
        return all;
    }

    // --- the market ------------------------------------------------------------------------

    private Part marketPart(List<Move> moves, List<Named> named) {
        boolean allLarge = named.stream().allMatch(Named::large);
        long uncompared = moves.stream().filter(m -> m.changePct() == null).count();
        long small = moves.size() - named.size() - uncompared;
        String heading = allLarge ? "Moved 2.0% or more:" : "Moved 2.0% or more, or unusually for the share:";
        return new Part(heading, named.stream()
            .map(n -> new Line(said(n.move()) + (n.rank() == null ? "" : ". " + n.rank()), true)).toList(), left -> {
            var counts = new ArrayList<String>();
            if (left > 0) {
                counts.add(left + (allLarge ? " more moved 2.0% or more." : " more did too."));
            }
            if (small > 0) {
                counts.add(small + (named.isEmpty() ? small == 1 ? " price" : " prices" : small == 1 ? " other" : " others")
                    + " moved less than 2.0%.");
            }
            if (uncompared > 0) {
                counts.add(uncompared + (uncompared == 1 ? " has" : " have") + " no earlier close to compare with.");
            }
            return counts.isEmpty() ? null : String.join(" ", counts);
        });
    }

    /** One price and its move, in the words of {@code price-words.ts}. */
    private String said(Move m) {
        String since = m.closeDate() != null ? " that day"
            : !Symbols.crypto(m.symbol()) ? ""
            : m.previousCloseAt() == null ? " since its last daily close"
            : " since " + Dates.moment(m.previousCloseAt(), clock.getZone());
        String when = m.closeDate() != null ? "close of " + Dates.date(m.closeDate())
            : Dates.moment(m.asOf(), clock.getZone());
        BigDecimal pct = m.changePct().setScale(2, RoundingMode.HALF_UP);
        return "• " + m.symbol() + " " + (pct.signum() > 0 ? "+" : "") + pct.toPlainString() + "%" + since + " to "
            + price(m.price()) + " (" + when + ("fake".equals(m.source()) ? ", a fake price" : "") + ")";
    }

    /** What one share pays, and never what the holding would come to. */
    private static String said(SymbolProfileService.Coming d) {
        return "• " + d.symbol() + " goes ex-dividend on " + Dates.date(d.exDate()) + ": " + d.amounts().stream()
            .map(BigDecimal::stripTrailingZeros).map(a -> "$" + (a.scale() < 2 ? a.setScale(2) : a).toPlainString())
            .collect(Collectors.joining(" and ")) + " a share.";
    }

    /** Under a dollar, cents alone would turn many prices into $0.00, so those have four figures. */
    static String price(BigDecimal price) {
        if (price.compareTo(BigDecimal.ONE) >= 0) {
            return "$" + String.format(Locale.US, "%,.2f", price);
        }
        BigDecimal four = price.round(new MathContext(4, RoundingMode.HALF_UP)).stripTrailingZeros();
        return "$" + (four.scale() < 2 ? four.setScale(2) : four).toPlainString();
    }

    /**
     * What is held in the household's own books, or watched, and has a price the brief before could not have
     * had. A trade or a fund's close is new when it was fetched since. A share's official close only
     * replaces the last trade of a day that is over, so it is new when the bell itself was since.
     */
    private List<Move> moves(Long userId, Instant since) {
        return jdbc.query("""
            SELECT s.security_id, s.symbol, q.price, q.change_pct, q.as_of, q.source, q.close_date, q.previous_close_at
            FROM v_latest_quote q
            JOIN v_followed_security s ON s.security_id = q.security_id
            JOIN quote had ON had.id = q.quote_id
            WHERE s.user_id = ? AND CASE WHEN q.official THEN q.as_of > ? ELSE had.fetched_at > ? END
            ORDER BY s.symbol
            """,
            (rs, i) -> new Move(rs.getLong("security_id"), rs.getString("symbol"), rs.getBigDecimal("price"), rs.getBigDecimal("change_pct"),
                instant(rs, "as_of"), rs.getString("source"), rs.getObject("close_date", LocalDate.class),
                instant(rs, "previous_close_at")),
            userId, Timestamp.from(since), Timestamp.from(since));
    }

    // --- alerts ----------------------------------------------------------------------------

    private Part alertPart(List<Fired> alerts) {
        long held = alerts.stream().filter(Fired::held).count();
        String heading = alerts.size() + (alerts.size() == 1 ? " price alert" : " price alerts") + " fired"
            + (held == 0 ? "" : held == alerts.size() ? ", held back until now"
                : ", " + held + " of them held back until now") + ":";
        return new Part(heading, alerts.stream()
            .map(a -> bullet(a.message() + " (" + Dates.moment(a.at(), clock.getZone()) + ")")).toList(),
            left -> left == 0 ? null : left + " more " + (left == 1 ? "is" : "are") + " on the Markets screen.");
    }

    /**
     * What no brief has named yet, by a mark on the alert and not by its time: one recorded while a brief was
     * being sent is in the next. Those nobody has been told of come first.
     */
    private List<Fired> alerts(Long userId) {
        return jdbc.query("""
            SELECT id, message, fired_at, held FROM alert_event
            WHERE user_id = ? AND briefed_at IS NULL ORDER BY delivered, fired_at, id
            """,
            (rs, i) -> new Fired(rs.getLong("id"), rs.getString("message"), instant(rs, "fired_at"),
                rs.getBoolean("held")),
            userId);
    }

    // --- what needs a look -----------------------------------------------------------------

    private static Part lookPart(int all, List<DigestService.Item> fresh, boolean compared) {
        int old = all - fresh.size();
        return new Part("Needs a look:",
            fresh.stream().map(i -> new Line("• " + (compared ? "New: " : "") + i.text(), ABOUT_SHARES.contains(i.kind())))
                .toList(), left -> {
                var counts = new ArrayList<String>();
                if (left > 0) {
                    counts.add(left + (compared ? " more " + (left == 1 ? "is" : "are") + " new."
                        : " more " + (left == 1 ? "is" : "are") + " on the list."));
                }
                if (old > 0) {
                    counts.add(old + (fresh.isEmpty() ? old == 1 ? " thing is" : " things are"
                        : old == 1 ? " other is" : " others are")
                        + (fresh.isEmpty() ? " still on the list of what needs a look." : " still on the list."));
                }
                return counts.isEmpty() ? null : String.join(" ", counts);
            });
    }

    /** The last brief the person had. One that no channel took is passed over. */
    private Optional<Previous> previous(Long userId) {
        return jdbc.query("""
            SELECT ran_at, item_keys FROM digest_run WHERE user_id = ? AND told
            ORDER BY ran_at DESC, id DESC LIMIT 1
            """,
            (rs, i) -> {
                var keys = rs.getArray("item_keys");
                return new Previous(instant(rs, "ran_at"), keys == null ? null
                    : new HashSet<>(List.of((String[]) keys.getArray())));
            },
            userId).stream().findFirst();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }
}
