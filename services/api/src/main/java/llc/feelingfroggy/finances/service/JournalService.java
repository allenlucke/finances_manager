package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.service.NotebookService.Idea;
import llc.feelingfroggy.finances.service.NotebookService.NewIdea;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * One sentence of why at each purchase (V52, M13g). The sentence becomes an idea in the notebook, so it is
 * scored later like any other. What a purchase is, is {@code v_purchase}'s to say.
 *
 * <p>Purchases of the last {@value #DAYS} days are asked about. Older ones are counted and not listed, or a
 * first visit would be a wall. A sale is not asked about.
 */
@Service
public class JournalService {

    static final int DAYS = 90;

    private final JdbcTemplate jdbc;
    private final NotebookService notebook;
    private final Clock clock;

    public JournalService(JdbcTemplate jdbc, NotebookService notebook, Clock clock) {
        this.jdbc = jdbc;
        this.notebook = notebook;
        this.clock = clock;
    }

    /**
     * @param key what it is answered by
     * @param price what a share cost, or null for an order placed by hand with no price given
     * @param account where it was bought, or null for an order of the app's
     * @param paper bought on the paper account, with no money
     */
    public record Purchase(String key, String symbol, LocalDate boughtOn, BigDecimal quantity, BigDecimal price,
                           String account, boolean paper) {
    }

    /** @param older what is left out, in a sentence, or null when nothing is */
    public record Waiting(List<Purchase> purchases, String older) {
    }

    private record Found(Purchase purchase, Long accountId, Long orderId, long securityId, Long answerId, Long ideaId) {
    }

    public Waiting waiting(Long userId) {
        LocalDate since = since();
        List<Purchase> recent = find("AND answer_id IS NULL AND bought_on >= ?", userId, Date.valueOf(since)).stream()
            .map(Found::purchase).toList();
        int older = jdbc.queryForObject("""
            SELECT count(*) FROM v_purchase WHERE user_id = ? AND answer_id IS NULL AND bought_on < ?
            """, Integer.class, userId, Date.valueOf(since));
        return new Waiting(recent, older == 0 ? null : (older == 1 ? "1 purchase" : older + " purchases") + " from before "
            + Dates.date(since) + (older == 1 ? " has" : " have") + " no reason written and " + (older == 1 ? "is" : "are")
            + " not listed.");
    }

    private LocalDate since() {
        return Instant.now(clock).atZone(SessionReturns.NEW_YORK).toLocalDate().minusDays(DAYS);
    }

    private List<Found> find(String which, Object... args) {
        return jdbc.query("SELECT * FROM v_purchase WHERE user_id = ? " + which
            + " ORDER BY bought_on DESC, symbol, purchase_key", (rs, i) -> new Found(
                new Purchase(rs.getString("purchase_key"), rs.getString("symbol"), rs.getObject("bought_on", LocalDate.class),
                    rs.getBigDecimal("quantity"), rs.getBigDecimal("price"), rs.getString("account_name"),
                    rs.getBoolean("paper")),
                rs.getObject("account_id", Long.class), rs.getObject("trade_order_id", Long.class),
                rs.getLong("security_id"), rs.getObject("answer_id", Long.class), rs.getObject("idea_id", Long.class)), args);
    }

    private Found unanswered(Long userId, String key) {
        Found found = find("AND purchase_key = ?", userId, key).stream().findFirst()
            .orElseThrow(() -> new DomainRuleViolation("There is no such purchase."));
        if (found.answerId() != null) {
            throw new DomainRuleViolation("That purchase has an answer already.");
        }
        return found;
    }

    /**
     * Keeps the sentence as an idea of the person's: up, from what the purchase cost.
     *
     * @param horizon a day as text, or null for one year from the purchase
     */
    @Transactional
    public Idea reason(Long userId, String key, String why, String horizon, String sureness) {
        Found found = unanswered(userId, key);
        Purchase bought = found.purchase();
        Long idea = notebook.write(userId, new NewIdea("person", why, null, bought.symbol(), "up",
            horizon == null || horizon.isBlank() ? bought.boughtOn().plusYears(1).toString() : horizon, sureness, null),
            new NotebookService.Paid(bought.boughtOn(), bought.price()));
        answer(userId, found, idea);
        return found.orderId() == null ? notebook.one(userId, idea).orElseThrow()
            : notebook.actedOn(userId, idea, found.orderId());
    }

    /** Stops the asking. It is kept, and counted in the person's record. */
    @Transactional
    public void noReason(Long userId, String key) {
        answer(userId, unanswered(userId, key), null);
    }

    /** Puts one marked by mistake back among those waiting. A reason that was written stays. */
    @Transactional
    public void askAgain(Long userId, String key) {
        Found found = find("AND purchase_key = ?", userId, key).stream().findFirst()
            .orElseThrow(() -> new DomainRuleViolation("There is no such purchase."));
        if (found.answerId() == null || found.ideaId() != null) {
            throw new DomainRuleViolation("That purchase is not marked as having no particular reason.");
        }
        jdbc.update("DELETE FROM purchase_answer WHERE user_id = ? AND id = ?", userId, found.answerId());
    }

    private void answer(Long userId, Found found, Long idea) {
        jdbc.update("""
            INSERT INTO purchase_answer (user_id, account_id, trade_order_id, security_id, bought_on, idea_id, answered_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, userId, found.accountId(), found.orderId(), found.securityId(), Date.valueOf(found.purchase().boughtOn()),
            idea, Instant.now(clock).atOffset(ZoneOffset.UTC));
    }

    /** The one line a brief has about them, or null when none wait or a brief said it already today. */
    String forBrief(Long userId) {
        int waiting = jdbc.queryForObject("""
            SELECT count(*) FROM v_purchase WHERE user_id = ? AND answer_id IS NULL AND bought_on >= ?
              AND NOT EXISTS (SELECT 1 FROM digest_run r WHERE r.user_id = v_purchase.user_id AND r.for_date = ?
                                AND r.purchases_said)
            """, Integer.class, userId, Date.valueOf(since()), Date.valueOf(LocalDate.now(clock)));
        return waiting == 0 ? null : waiting == 1 ? "1 purchase from the last " + DAYS + " days has no reason written."
            : waiting + " purchases from the last " + DAYS + " days have no reason written.";
    }
}
