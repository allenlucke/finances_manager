package llc.feelingfroggy.finances.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.Array;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.service.EventsRefused.Refused;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dated events and the named sets they are kept in (V49, M13d): somebody recommended a share, a fund
 * bought it, somebody said they were short. What the shares did afterwards is {@link EventStudyService}'s.
 *
 * <p>A list is saved whole or not at all. Half a list would be a set nobody chose.
 *
 * <p>A set is about shares, or about the market itself: then every event in it names SPY, such as the days of
 * a Federal Reserve statement. The two are measured against different things, so no set has both.
 */
@Service
public class MarketEventService {

    static final int MOST_AT_ONCE = 1000;
    private static final int KIND = 40;
    private static final int WHO = 120;
    private static final int TEXT = 500;
    private static final int NAME = 80;
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private final JdbcTemplate jdbc;
    private final MarketService market;
    private final SymbolService symbols;
    private final Clock clock;

    public MarketEventService(JdbcTemplate jdbc, MarketService market, SymbolService symbols, Clock clock) {
        this.jdbc = jdbc;
        this.market = market;
        this.symbols = symbols;
        this.clock = clock;
    }

    /**
     * One event as it was sent, every part of it text, so that a day nobody can read is a refused row with
     * a reason and not a refused request.
     *
     * @param timing {@code before}, {@code during} or {@code after} the session; empty when not known
     * @param direction {@code up}, {@code down} or empty: what the event says the share will do
     */
    public record Row(String symbol, String day, String timing, String kind, String who, String direction,
                      String link, String note) {
    }

    private record Checked(String symbol, LocalDate day, String timing, String kind, String who, String direction,
                           String link, String note) {

        String identity() {
            return String.join("\n", symbol, day.toString(), kind.toLowerCase(Locale.ROOT),
                who == null ? "" : who.toLowerCase(Locale.ROOT));
        }
    }

    public record EventSet(Long id, String name, int events, int symbols, List<String> kinds, LocalDate firstDay,
                           LocalDate lastDay) {
    }

    public record Event(Long id, String symbol, LocalDate day, String timing, String kind, String who,
                        String direction, String link, String note, String saidBy, Instant enteredAt) {
    }

    /** One set and everything in it, the newest first. */
    public record SetDetail(EventSet set, List<Event> events) {
    }

    // ---------- entering ----------

    /**
     * Adds events to the set of this name, which is made when there is none.
     *
     * @throws EventsRefused naming every row that is wrong. Nothing is saved then, the set included
     */
    @Transactional
    public EventSet add(Long userId, String rawName, List<Row> rows, String saidBy) {
        String name = text(rawName);
        if (name == null || name.length() > NAME) {
            throw new DomainRuleViolation("Give the set a name of up to " + NAME + " characters, such as \"TV picks 2026\".");
        }
        if (rows.isEmpty() || rows.size() > MOST_AT_ONCE) {
            throw new DomainRuleViolation("Send from 1 to " + MOST_AT_ONCE + " events at a time.");
        }
        Long set = jdbc.queryForList("SELECT id FROM event_set WHERE user_id = ? AND lower(name) = lower(?)",
            Long.class, userId, name).stream().findFirst().orElse(null);
        Map<String, Integer> seen = new HashMap<>();
        List<Event> already = set == null ? List.of() : events(userId, set);
        already.forEach(e -> seen.put(new Checked(e.symbol(), e.day(), null, e.kind(), e.who(), null,
            null, null).identity(), 0));
        boolean ofMarket = already.isEmpty()
            ? rows.stream().allMatch(r -> r.symbol() != null && EventStudyService.MARKET.equalsIgnoreCase(r.symbol().strip()))
            : EventStudyService.MARKET.equals(already.getFirst().symbol());
        var good = new ArrayList<Checked>();
        var refused = new ArrayList<Refused>();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            try {
                Checked checked = check(userId, row, ofMarket);
                Integer before = seen.putIfAbsent(checked.identity(), i + 1);
                if (before != null) {
                    throw new DomainRuleViolation(before == 0
                        ? "This is in the set already: the same symbol, day, kind and who."
                        : "This is the same as row " + before + ": the same symbol, day, kind and who.");
                }
                good.add(checked);
            } catch (DomainRuleViolation why) {
                refused.add(new Refused(i + 1, text(row.symbol()), why.getMessage()));
            }
        }
        if (!refused.isEmpty()) {
            throw new EventsRefused(refused);
        }
        if (set == null) {
            set = jdbc.queryForObject("INSERT INTO event_set (user_id, name) VALUES (?, ?) RETURNING id", Long.class,
                userId, name);
        }
        OffsetDateTime now = Instant.now(clock).atOffset(ZoneOffset.UTC);
        for (Checked e : good) {
            jdbc.update("""
                INSERT INTO market_event (user_id, event_set_id, security_id, kind, who, direction, public_on, timing,
                                          link, note, said_by, entered_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, userId, set, market.securityFor(userId, e.symbol()).getId(), e.kind(), e.who(), e.direction(),
                Date.valueOf(e.day()), e.timing(), e.link(), e.note(), saidBy, now);
        }
        return set(userId, set).orElseThrow();
    }

    private Checked check(Long userId, Row row, boolean ofMarket) {
        String symbol = shareOrMarket(userId, row.symbol());
        if (EventStudyService.MARKET.equals(symbol) != ofMarket) {
            throw new DomainRuleViolation(ofMarket
                ? "This set is about the market itself, SPY. Put events about a share in a set of their own."
                : "SPY is the market here. Put events about the market itself in a set of their own, with only SPY in it.");
        }
        String kind = limited(row.kind(), KIND, "The kind");
        if (kind == null) {
            throw new DomainRuleViolation("Say what kind of event it is, such as \"tv pick\".");
        }
        return new Checked(symbol, day(row.day()),
            oneOf(row.timing(), Set.of("before", "during", "after"),
                "is not a time of day. Write before, during or after, or leave it out."),
            kind, limited(row.who(), WHO, "Who"),
            oneOf(row.direction(), Set.of("up", "down"), "is not a direction. Write up or down, or leave it out."),
            link(row.link()), limited(row.note(), TEXT, "The note"));
    }

    /** A share or a fund that can be measured against the market, in capitals. */
    String share(Long userId, String raw) {
        String symbol = shareOrMarket(userId, raw);
        if (EventStudyService.MARKET.equals(symbol)) {
            throw new DomainRuleViolation("SPY is the market here, so it cannot be measured against it.");
        }
        return symbol;
    }

    /** The same, and SPY as well: an idea can be about the market itself (M13g). */
    String shareOrMarket(Long userId, String raw) {
        if (text(raw) == null) {
            throw new DomainRuleViolation("Give a symbol, such as MSFT.");
        }
        String typed = raw.strip().toUpperCase(Locale.ROOT);
        if (Symbols.crypto(typed) || typed.endsWith("-USD")) {
            throw new DomainRuleViolation("A coin has no sessions to count. Only shares and funds can be studied.");
        }
        String symbol;
        try {
            symbol = MarketService.normalizeSymbol(raw);
        } catch (DomainRuleViolation notOne) {
            throw new DomainRuleViolation(notOne.getMessage() + ".");
        }
        if (Symbols.moneyFund(symbol) || symbols.find(userId, symbol).map(Security::isCash).orElse(false)) {
            throw new DomainRuleViolation("This is cash. It has no price to measure.");
        }
        return symbol;
    }

    private LocalDate day(String raw) {
        LocalDate day;
        try {
            day = LocalDate.parse(raw == null ? "" : raw.strip());
        } catch (DateTimeParseException e) {
            throw new DomainRuleViolation(text(raw) == null ? "Give the day it became public, as 2026-06-02."
                : "'" + raw.strip() + "' is not a day written as 2026-06-02.");
        }
        LocalDate today = Instant.now(clock).atZone(NEW_YORK).toLocalDate();
        if (day.isAfter(today)) {
            throw new DomainRuleViolation(Dates.date(day) + " has not come yet.");
        }
        // Asked for and never given, it would be asked for again for good.
        LocalDate first = LocalDate.of(today.getYear() - SymbolService.YEARS, 1, 1);
        if (day.isBefore(first)) {
            throw new DomainRuleViolation("Closing prices are asked for back to " + Dates.date(first) + ", and "
                + Dates.date(day) + " is before that.");
        }
        return day;
    }

    /** Only what a browser opens as a page. Somebody clicks this. */
    private static String link(String raw) {
        String link = limited(raw, TEXT, "The link");
        if (link == null) {
            return null;
        }
        try {
            URI uri = new URI(link);
            if (uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return link;
            }
        } catch (URISyntaxException e) {
            // Refused below, in the same words.
        }
        throw new DomainRuleViolation("The link has to be a web address that begins with https:// or http://.");
    }

    private static String oneOf(String raw, Set<String> allowed, String why) {
        String said = text(raw);
        if (said == null) {
            return null;
        }
        if (!allowed.contains(said.toLowerCase(Locale.ROOT))) {
            throw new DomainRuleViolation("'" + said + "' " + why);
        }
        return said.toLowerCase(Locale.ROOT);
    }

    private static String limited(String raw, int most, String what) {
        String said = text(raw);
        if (said != null && said.length() > most) {
            throw new DomainRuleViolation(what + " is longer than " + most + " characters.");
        }
        return said;
    }

    private static String text(String raw) {
        String text = raw == null ? "" : raw.strip().replaceAll("\\s+", " ");
        return text.isEmpty() ? null : text;
    }

    // ---------- reading ----------

    private static final String SETS = """
        SELECT s.id, s.name, count(e.id) AS events, count(DISTINCT e.security_id) AS symbols,
               COALESCE(array_agg(DISTINCT lower(e.kind)) FILTER (WHERE e.id IS NOT NULL), '{}') AS kinds,
               min(e.public_on) AS first_day, max(e.public_on) AS last_day
        FROM event_set s LEFT JOIN market_event e ON e.event_set_id = s.id
        WHERE s.user_id = ? %s GROUP BY s.id, s.name ORDER BY lower(s.name)
        """;

    public List<EventSet> sets(Long userId) {
        return readSets("", userId);
    }

    public Optional<EventSet> set(Long userId, Long id) {
        return readSets("AND s.id = ?", userId, id).stream().findFirst();
    }

    private List<EventSet> readSets(String which, Object... args) {
        return jdbc.query(SETS.formatted(which), (rs, i) -> {
            Array kinds = rs.getArray("kinds");
            return new EventSet(rs.getLong("id"), rs.getString("name"), rs.getInt("events"), rs.getInt("symbols"),
                List.of((String[]) kinds.getArray()), rs.getObject("first_day", LocalDate.class),
                rs.getObject("last_day", LocalDate.class));
        }, args);
    }

    public Optional<SetDetail> detail(Long userId, Long id) {
        return set(userId, id).map(s -> new SetDetail(s, events(userId, id)));
    }

    List<Event> events(Long userId, Long setId) {
        return jdbc.query("""
            SELECT e.id, s.symbol, e.public_on, e.timing, e.kind, e.who, e.direction, e.link, e.note, e.said_by,
                   e.entered_at
            FROM market_event e JOIN security s ON s.id = e.security_id
            WHERE e.user_id = ? AND e.event_set_id = ? ORDER BY e.public_on DESC, s.symbol, e.id
            """, (rs, i) -> new Event(rs.getLong("id"), rs.getString("symbol"),
                rs.getObject("public_on", LocalDate.class), rs.getString("timing"), rs.getString("kind"),
                rs.getString("who"), rs.getString("direction"), rs.getString("link"), rs.getString("note"),
                rs.getString("said_by"), rs.getObject("entered_at", OffsetDateTime.class).toInstant()), userId, setId);
    }

    // ---------- removing ----------

    /** Its set stays, empty or not. @return false when there is no such event */
    @Transactional
    public boolean remove(Long userId, Long eventId) {
        return jdbc.update("DELETE FROM market_event WHERE user_id = ? AND id = ?", userId, eventId) > 0;
    }

    /** With every event in it. What its studies found is kept. @return false when there is no such set */
    @Transactional
    public boolean removeSet(Long userId, Long setId) {
        return jdbc.update("DELETE FROM event_set WHERE user_id = ? AND id = ?", userId, setId) > 0;
    }
}
