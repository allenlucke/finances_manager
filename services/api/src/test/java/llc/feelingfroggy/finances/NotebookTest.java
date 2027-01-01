package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.TradeOrder;
import llc.feelingfroggy.finances.repo.TradeOrderRepository;
import llc.feelingfroggy.finances.service.CloseHistoryService;
import llc.feelingfroggy.finances.service.MarketEventService;
import llc.feelingfroggy.finances.service.MarketService;
import llc.feelingfroggy.finances.service.NotebookService;
import llc.feelingfroggy.finances.service.NotebookService.AuthorRecord;
import llc.feelingfroggy.finances.service.NotebookService.Idea;
import llc.feelingfroggy.finances.service.NotebookService.Mark;
import llc.feelingfroggy.finances.service.NotebookService.NewIdea;
import llc.feelingfroggy.finances.service.NotebookService.Score;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.MovedClock;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Ideas and how they turned out (M13g), over closes made up so that every answer is known. Every weekday is
 * a session, and everything closes at 100 unless a test moves it. The clock starts on Monday, June 1, 2026.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The notebook of ideas")
class NotebookTest extends PostgresIntegrationTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 6, 1);
    private static final LocalDate FIRST = LocalDate.of(2026, 5, 1);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MarketService market;
    @Autowired private MarketEventService symbols;
    @Autowired private TradeOrderRepository orders;
    @Autowired private CloseHistoryService closeHistory;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private NotebookService notebook;
    private long user;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        notebook = new NotebookService(jdbc, market, symbols, orders, closeHistory, clock);
        // Before the open in New York, so Friday's close is still the price.
        clock.at(MONDAY, "07:00");
    }

    // ---------- made-up facts ----------

    private long security(String symbol) {
        return market.securityFor(user, symbol).getId();
    }

    private void flat(LocalDate from, LocalDate to, String... names) {
        for (String symbol : names) {
            long id = security(symbol);
            jdbc.batchUpdate("INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source) "
                + "VALUES (?, ?, ?, 100, 1, 'alpaca')", from.datesUntil(to.plusDays(1))
                .filter(d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY)
                .map(d -> new Object[] {user, id, Date.valueOf(d)}).toList());
        }
    }

    private void close(String symbol, LocalDate day, String price) {
        assertThat(jdbc.update("UPDATE daily_close SET close = ? WHERE security_id = ? AND close_date = ?",
            new BigDecimal(price), security(symbol), Date.valueOf(day))).isOne();
    }

    private static NewIdea up(String symbol, String horizon) {
        return new NewIdea("person", symbol + " goes up from here.", null, symbol, "up", horizon, "fairly", null);
    }

    private static NewIdea down(String symbol, String horizon) {
        return new NewIdea("person", symbol + " falls from here.", null, symbol, "down", horizon, "fairly", null);
    }

    private Idea again(Idea idea) {
        return notebook.one(user, idea.id()).orElseThrow();
    }

    private static BigDecimal of(String figure) {
        return new BigDecimal(figure);
    }

    private static LocalDate day(int month, int day) {
        return LocalDate.of(2026, month, day);
    }

    private int requests(String symbol) {
        return jdbc.queryForObject("SELECT count(*) FROM close_request WHERE security_id = ?", Integer.class, security(symbol));
    }

    private void refused(NewIdea idea, String why) {
        assertThatThrownBy(() -> notebook.add(user, idea)).isInstanceOf(DomainRuleViolation.class).hasMessage(why);
    }

    // ---------- what an idea is ----------

    @Test
    @DisplayName("an idea is never edited: a change of mind is a new entry that points at the old one, and both are scored")
    void neverEdited() {
        Idea first = notebook.add(user, new NewIdea("person", "  Chips go up.\nMost of all this one.  ", null, "NVDA", "up",
            "2026-12-31", "very", null));
        assertThat(first.claim()).as("in the author's own words").isEqualTo("Chips go up.\nMost of all this one.");
        Idea second = notebook.add(user, new NewIdea("person", "I was wrong about chips.", null, "NVDA", "down",
            "2026-12-31", "hunch", first.id()));

        assertThat(second.revises()).isEqualTo(first.id());
        assertThat(again(first).revisedBy()).containsExactly(second.id());
        assertThat(again(first)).usingRecursiveComparison().ignoringFields("revisedBy").isEqualTo(first);
        assertThat(notebook.all(user, "open")).extracting(Idea::id).containsExactly(second.id(), first.id());

        for (String change : List.of("claim = 'Chips fall.'", "sureness = 'hunch'", "direction = 'down'",
                "horizon_on = horizon_on + 1", "author = 'assistant', had_read = 'x'")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE idea SET " + change + " WHERE id = ?", first.id()))
                .as(change).isInstanceOf(DataAccessException.class);
        }
        notebook.reply(user, first.id(), "assistant", "objection", "The orders say otherwise.");
        assertThatThrownBy(() -> jdbc.update("UPDATE idea_reply SET body = 'x'")).isInstanceOf(DataAccessException.class);

        refused(new NewIdea("assistant", "Chips fall.", "A filing.", "NVDA", "down", "2026-12-31", "fairly", first.id()),
            "A change of mind is by the same author. Reply to somebody else's idea instead.");
    }

    @Test
    @DisplayName("without a symbol, a direction and a horizon it is kept and is not scoreable, in words")
    void notScoreable() {
        Idea vague = notebook.add(user, new NewIdea("person", "Rates come down.", null, null, null, null, "hunch", null));
        assertThat(vague.scoreable()).isFalse();
        assertThat(vague.notScoreable()).isEqualTo("Not scoreable: it has no symbol, no direction and no horizon.");
        assertThat(notebook.add(user, new NewIdea("person", "This one goes up.", null, "MSFT", "up", "", "hunch", null))
            .notScoreable()).isEqualTo("Not scoreable: it has no horizon.");
        assertThat(notebook.add(user, up("MSFT", "2026-12-31")).notScoreable()).isNull();
        clock.at(LocalDate.of(2027, 2, 1), "12:00");
        notebook.track(user);
        assertThat(again(vague).state()).isEqualTo("open");
        assertThat(notebook.record(user).getFirst().notMeasured()).as("the vague ones are in no count").isOne();
    }

    @Test
    @DisplayName("what is refused says why, over HTTP as well, and the assistant has to say what it had read")
    void refused() {
        refused(new NewIdea("assistant", "This one goes up.", " ", "MSFT", "up", "2026-12-31", "fairly", null),
            "An idea of the assistant's has to say what it had read.");
        refused(new NewIdea("person", " ", null, null, null, null, "fairly", null), "Write the idea in a sentence or more.");
        refused(new NewIdea("person", "Up.", null, null, null, null, "certain", null), "Say how sure: hunch, fairly or very.");
        refused(up("MSFT", "2026-06-01"), "The horizon has to be a day after today.");
        refused(up("MSFT", "June"), "'June' is not a day written as 2026-06-02.");
        refused(up("SPAXX", "2026-12-31"), "This is cash. It has no price to measure.");
        refused(up("BTC/USD", "2026-12-31"), "A coin has no sessions to count. Only shares and funds can be studied.");
        // Still open by the app's own clock, which is what the HTTP list below goes by.
        assertThat(notebook.add(user, up("spy", LocalDate.now().plusDays(60).toString())).symbol()).isEqualTo("SPY");

        var idea = new HashMap<String, Object>(Map.of("author", "assistant", "claim", "This one goes up.", "sureness", "fairly"));
        var no = api.postJson("/api/v1/notebook/ideas", idea);
        assertThat(no.status()).isEqualTo(422);
        assertThat(no.json().get("detail").asText()).isEqualTo("An idea of the assistant's has to say what it had read.");
        idea.put("hadRead", "The 10-Q filed in May.");
        var yes = api.postJson("/api/v1/notebook/ideas", idea);
        assertThat(yes.status()).isEqualTo(201);
        assertThat(yes.json().get("hadRead").asText()).isEqualTo("The 10-Q filed in May.");
        assertThat(api.get("/api/v1/notebook/ideas?state=open").json()).hasSize(2);
        assertThat(api.get("/api/v1/notebook/ideas/0").status()).isEqualTo(404);
    }

    // ---------- the starting price ----------

    @Test
    @DisplayName("the starting price is the kept quote, with which and of when, and nothing is asked of the market")
    void startsAtTheQuote() {
        clock.at(MONDAY, "12:00");
        jdbc.update("""
            INSERT INTO quote (user_id, security_id, as_of, price, previous_close, fetched_at, source)
            VALUES (?, ?, ?, 101.5, 100, now(), 'alpaca')
            """, user, security("MSFT"), Timestamp.from(MovedClock.moment(MONDAY, "11:55")));
        Idea idea = notebook.add(user, up("MSFT", "2026-12-31"));
        assertThat(idea.startPrice()).isEqualByComparingTo("101.5");
        assertThat(idea.startOn()).isEqualTo(MONDAY);
        assertThat(idea.start()).isEqualTo("$101.50, its last trade on Jun 1, 2026, 11:55 AM");
        assertThat(idea.waiting()).isEqualTo("No session has closed since its starting price.");
        verifyNoInteractions(marketData);

        jdbc.update("UPDATE quote SET source = 'fake'");
        assertThat(notebook.add(user, up("MSFT", "2026-12-31")).start()).endsWith(", a fake price");
    }

    @Test
    @DisplayName("before the open Friday's close is the price; once Monday has opened it is not, and the next close is waited for")
    void startsAtAClose() {
        flat(FIRST, day(5, 29), "SPY", "MSFT");
        close("MSFT", day(5, 29), "80");
        assertThat(notebook.add(user, up("MSFT", "2026-12-31")).start()).isEqualTo("$80.00, its close of May 29, 2026");

        clock.at(MONDAY, "12:00");
        Idea late = notebook.add(user, up("MSFT", "2026-12-31"));
        assertThat(late.startPrice()).as("Friday's price would give it Monday's move").isNull();
        flat(MONDAY, day(6, 2), "SPY", "MSFT");
        close("MSFT", MONDAY, "90");
        close("MSFT", day(6, 2), "99");
        clock.at(day(6, 3), "12:00");
        notebook.track(user);
        assertThat(again(late).start()).isEqualTo("$90.00, its close of Jun 1, 2026");
        assertThat(again(late).soFar().shareReturn()).isEqualTo(of("10.00"));
    }

    @Test
    @DisplayName("with no price kept it is saved, its closes are asked for, and it says the price is not known yet")
    void startNotKnown() {
        Idea idea = notebook.add(user, up("MSFT", "2026-12-31"));
        assertThat(idea.startPrice()).isNull();
        assertThat(idea.start()).isNull();
        assertThat(idea.scoreable()).isTrue();
        assertThat(idea.waiting())
            .isEqualTo("Its starting price is not known yet. It will be the first close on or after Jun 1, 2026.");
        assertThat(requests("MSFT")).isOne();
        assertThat(requests("SPY")).isOne();
        verifyNoInteractions(marketData);

        clock.at(day(6, 3), "12:00");
        assertThat(notebook.track(user)).as("nothing to write yet").isZero();
        assertThat(jdbc.queryForObject("SELECT wanted_to FROM close_request WHERE security_id = ?", LocalDate.class,
            security("MSFT"))).as("and the days since are asked for").isEqualTo(day(6, 2));
    }

    // ---------- tracking ----------

    @Test
    @DisplayName("1 month, 3 months and the horizon are each written once, with SPY beside them")
    void tracked() {
        flat(FIRST, day(5, 29), "SPY", "MSFT");
        Idea idea = notebook.add(user, up("MSFT", "2026-10-31"));
        flat(MONDAY, day(12, 31), "SPY", "MSFT");
        // Friday, May 29 is the start, so 1 month is Monday, June 29 and 3 months Saturday, August 29.
        close("MSFT", day(6, 29), "95");
        close("SPY", day(6, 29), "90");
        close("MSFT", day(8, 28), "112.345");
        close("SPY", day(8, 28), "120");
        close("MSFT", day(10, 30), "130");
        close("SPY", day(10, 30), "104");

        clock.at(day(6, 29), "18:00");
        assertThat(notebook.track(user)).as("the day is not over").isZero();
        clock.at(day(6, 30), "08:00");
        assertThat(notebook.track(user)).isOne();
        assertThat(notebook.track(user)).as("once").isZero();
        Mark month = new Mark("month_1", day(6, 29), day(6, 29), of("-5.00"), of("-10.00"), false, true, false, null);
        assertThat(again(idea).marks()).containsExactly(month);
        assertThat(again(idea).state()).isEqualTo("open");
        assertThat(again(idea).soFar()).as("at the newest close of both")
            .isEqualTo(new NotebookService.SoFar(day(6, 29), of("-5.00"), of("-10.00"), false, true, false));

        clock.at(day(11, 2), "08:00");
        assertThat(notebook.track(user)).isEqualTo(2);
        // A close that is put right afterwards does not change what was written down.
        close("MSFT", day(6, 29), "300");
        assertThat(notebook.track(user)).isZero();
        Mark horizon = new Mark("horizon", day(10, 31), day(10, 30), of("30.00"), of("4.00"), true, true, false, null);
        assertThat(again(idea).marks()).containsExactly(month,
            new Mark("months_3", day(8, 29), day(8, 28), of("12.35"), of("20.00"), true, false, false, null), horizon);
        assertThat(again(idea).outcome()).isEqualTo(horizon);
        assertThat(again(idea).state()).isEqualTo("passed");
        assertThat(again(idea).soFar()).isNull();
    }

    @Test
    @DisplayName("a year is written down only when the horizon is further")
    void aYear() {
        flat(FIRST, LocalDate.of(2028, 7, 3), "SPY", "MSFT");
        Idea long2 = notebook.add(user, up("MSFT", "2028-06-01"));
        Idea one = notebook.add(user, up("MSFT", "2027-05-29"));
        clock.at(LocalDate.of(2028, 7, 4), "12:00");
        notebook.track(user);
        assertThat(again(long2).marks()).extracting(Mark::mark).containsExactly("month_1", "months_3", "year_1", "horizon");
        assertThat(again(one).marks()).extracting(Mark::mark).containsExactly("month_1", "months_3", "horizon");
    }

    @Test
    @DisplayName("one that said down is right when it fell, and beat SPY when it did worse; no move at all is not right")
    void saidDown() {
        flat(FIRST, day(12, 31), "SPY", "MSFT", "AAPL", "NVDA");
        close("MSFT", day(6, 10), "97");
        close("AAPL", day(6, 10), "101");
        close("SPY", day(6, 10), "102");
        Idea fell = notebook.add(user, down("MSFT", "2026-06-10"));
        Idea rose = notebook.add(user, down("AAPL", "2026-06-10"));
        Idea still = notebook.add(user, down("NVDA", "2026-06-10"));
        Idea spy = notebook.add(user, up("SPY", "2026-06-10"));
        clock.at(day(6, 11), "12:00");
        notebook.track(user);
        assertThat(again(fell).outcome())
            .isEqualTo(new Mark("horizon", day(6, 10), day(6, 10), of("-3.00"), of("2.00"), true, true, false, null));
        assertThat(again(rose).outcome().right()).isFalse();
        assertThat(again(rose).outcome().beatIndex()).as("1% is less than 2%").isTrue();
        assertThat(again(still).outcome().right()).isFalse();
        assertThat(again(spy).outcome().right()).isTrue();
        assertThat(again(spy).outcome().beatIndex()).as("SPY cannot beat itself").isNull();
    }

    @Test
    @DisplayName("a close that is missing is waited for, and it says which; a price is never carried to it")
    void missingWaits() {
        flat(FIRST, day(6, 9), "SPY", "MSFT");
        close("MSFT", day(6, 9), "150");
        Idea idea = notebook.add(user, up("MSFT", "2026-06-10"));
        flat(day(6, 10), day(6, 10), "SPY");
        clock.at(day(6, 12), "12:00");
        assertThat(notebook.track(user)).isZero();
        assertThat(again(idea).state()).isEqualTo("passed");
        assertThat(again(idea).outcome()).isNull();
        assertThat(again(idea).waiting())
            .isEqualTo("The closing prices of MSFT are not in yet. They have been asked for.");
        assertThat(requests("MSFT")).isOne();
        assertThat(notebook.record(user).getFirst().notMeasured()).isOne();

        flat(day(6, 10), day(6, 10), "MSFT");
        assertThat(notebook.track(user)).isOne();
        assertThat(again(idea).outcome().shareReturn()).isEqualTo(of("0.00"));
    }

    @Test
    @DisplayName("a split inside the days is written down as not measured, never as a fall by half, and is in no rate")
    void split() {
        flat(FIRST, day(5, 29), "SPY", "MSFT");
        Idea idea = notebook.add(user, up("MSFT", "2026-08-03"));
        flat(MONDAY, day(12, 31), "SPY", "MSFT");
        jdbc.update("UPDATE daily_close SET close = 50 WHERE security_id = ? AND close_date >= '2026-07-15'", security("MSFT"));
        jdbc.update("UPDATE daily_close SET split_factor = 2 WHERE security_id = ? AND close_date = '2026-07-15'",
            security("MSFT"));
        clock.at(day(8, 4), "12:00");
        assertThat(notebook.track(user)).isEqualTo(2);
        assertThat(again(idea).marks()).containsExactly(
            new Mark("month_1", day(6, 29), day(6, 29), of("0.00"), of("0.00"), false, false, false, null),
            new Mark("horizon", day(8, 3), null, null, null, null, null, false,
                "MSFT split on Jul 15, 2026, and prices on the two sides of a split are not compared."));
        AuthorRecord mine = notebook.record(user).getFirst();
        assertThat(mine.all().finished()).isZero();
        assertThat(mine.notMeasured()).isOne();
    }

    @Test
    @DisplayName("one that is withdrawn stays, says when, and is still scored")
    void withdrawn() {
        flat(FIRST, day(12, 31), "SPY", "MSFT");
        close("MSFT", day(6, 10), "90");
        Idea idea = notebook.add(user, up("MSFT", "2026-06-10"));
        clock.at(day(6, 3), "12:00");
        Idea out = notebook.withdraw(user, idea.id());
        assertThat(out.state()).isEqualTo("withdrawn");
        assertThat(out.withdrawnAt()).isEqualTo(MovedClock.moment(day(6, 3), "12:00"));
        assertThatThrownBy(() -> notebook.withdraw(user, idea.id())).hasMessage("It was withdrawn already, on Jun 3, 2026.");
        clock.at(day(6, 11), "12:00");
        notebook.track(user);
        assertThat(again(idea).state()).isEqualTo("passed");
        assertThat(again(idea).withdrawnAt()).isNotNull();
        assertThat(notebook.record(user).getFirst().all().finished()).isOne();
    }

    // ---------- what was done about it ----------

    @Test
    @DisplayName("an order of its own symbol can be linked, another's cannot, and nothing here makes one")
    void actedOn() {
        Idea idea = notebook.add(user, up("MSFT", "2026-12-31"));
        long mine = order("MSFT");
        long other = order("AAPL");
        assertThatThrownBy(() -> notebook.actedOn(user, idea.id(), other))
            .hasMessage("That order is for AAPL and the idea is about MSFT.");
        var acted = notebook.actedOn(user, idea.id(), mine).acted();
        assertThat(acted.what()).isEqualTo("order");
        assertThat(acted.order()).isEqualTo("buy 2 MSFT at a limit of 100 (paper)");
        assertThat(acted.orderStatus()).isEqualTo("draft");
        var not = notebook.notActedOn(user, idea.id(), " Too dear. ").acted();
        assertThat(not.what()).isEqualTo("not");
        assertThat(not.orderId()).isNull();
        assertThat(not.why()).isEqualTo("Too dear.");
        assertThat(notebook.notActedOn(user, idea.id(), null).acted().why()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_order", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();
    }

    private long order(String symbol) {
        return orders.save(new TradeOrder(user, market.securityFor(user, symbol), "paper", "buy", BigDecimal.TWO, "limit",
            BigDecimal.valueOf(100), "day", "person", null, (BigDecimal) null)).getId();
    }

    // ---------- the record ----------

    @Test
    @DisplayName("9 finished ideas are too few to say; 10 have rates; by sureness, by objection, and never the two authors together")
    void theRecord() {
        flat(FIRST, day(6, 30), "SPY", "MSFT", "AAPL", "NVDA");
        close("SPY", day(6, 30), "102");
        close("AAPL", day(6, 30), "110"); // right and beat, when it said up
        close("NVDA", day(6, 30), "101"); // right, and SPY did better
        close("MSFT", day(6, 30), "95"); // wrong for up, right and beat for down
        var ideas = new ArrayList<Idea>();
        for (int i = 0; i < 4; i++) {
            ideas.add(add("person", "AAPL", "up", "very"));
        }
        for (int i = 0; i < 3; i++) {
            ideas.add(add("person", "NVDA", "up", "fairly"));
        }
        for (int i = 0; i < 2; i++) {
            ideas.add(add("person", "MSFT", "up", "hunch"));
        }
        Idea assistants = add("assistant", "AAPL", "up", "very");
        notebook.reply(user, ideas.get(0).id(), "assistant", "objection", "It is dear already.");
        notebook.reply(user, ideas.get(8).id(), "assistant", "objection", "Sales are falling.");
        notebook.reply(user, ideas.get(1).id(), "assistant", "agreement", "So do I.");
        clock.at(day(7, 1), "12:00");
        notebook.reply(user, ideas.get(7).id(), "assistant", "objection", "Said once the answer was known.");
        notebook.track(user);

        AuthorRecord nine = notebook.record(user).get(0);
        assertThat(nine.author()).isEqualTo("person");
        assertThat(nine.tooFew()).isTrue();
        assertThat(nine.says())
            .isEqualTo("Too few to say: 9 finished ideas. Under 10, how many were right is mostly luck.");
        assertThat(nine.all()).as("counts, and no rate").isEqualTo(new Score(9, 7, 4, 9, null, null));

        clock.at(MONDAY, "07:00");
        add("person", "MSFT", "down", "hunch");
        clock.at(day(7, 1), "12:00");
        notebook.track(user);
        AuthorRecord ten = notebook.record(user).get(0);
        assertThat(ten.tooFew()).isFalse();
        assertThat(ten.says()).isEqualTo("10 finished ideas. 8 were right, 80%. 5 of 10 beat SPY, 50%.");
        assertThat(ten.all()).isEqualTo(new Score(10, 8, 5, 10, 80, 50));
        assertThat(ten.bySureness()).extracting(NotebookService.BySureness::sureness).containsExactly("hunch", "fairly", "very");
        // Two wrong and one right; three right that SPY beat; four that were both. None has ten of its own for a rate.
        assertThat(ten.bySureness()).extracting(NotebookService.BySureness::score).containsExactly(
            new Score(3, 1, 1, 3, null, null), new Score(3, 3, 0, 3, null, null), new Score(4, 4, 4, 4, null, null));
        assertThat(ten.objected()).as("one AAPL and one MSFT").isEqualTo(new Score(2, 1, 1, 2, null, null));
        assertThat(ten.notObjected()).isEqualTo(new Score(8, 7, 4, 8, null, null));

        AuthorRecord its = notebook.record(user).get(1);
        assertThat(its.author()).isEqualTo("assistant");
        assertThat(its.all()).isEqualTo(new Score(1, 1, 1, 1, null, null));
        assertThat(its.noReason()).isNull();
        assertThat(again(assistants).hadRead()).isEqualTo("A filing.");
    }

    private Idea add(String author, String symbol, String direction, String sureness) {
        return notebook.add(user, new NewIdea(author, symbol + " goes " + direction + ".",
            "assistant".equals(author) ? "A filing." : null, symbol, direction, "2026-06-30", sureness, null));
    }
}
