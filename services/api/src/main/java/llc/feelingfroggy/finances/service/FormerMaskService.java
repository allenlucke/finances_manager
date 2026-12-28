package llc.feelingfroggy.finances.service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The last fours an account used to have (V41). A card replaced as lost is the same account under a
 * new number, and its older statements name the old one.
 *
 * <p>Said by a person and never worked out. One number belongs to one account: an earlier number is
 * nobody else's, now or before, or a file naming it could be taken for the wrong one.
 */
@Service
public class FormerMaskService {

    private final JdbcTemplate jdbc;

    public FormerMaskService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @param saidBy {@code person} or {@code assistant} */
    public record FormerMask(String mask, String note, String saidBy, OffsetDateTime saidAt) {
    }

    /** Every earlier number, by account, in the order they were said. */
    @Transactional(readOnly = true)
    public Map<Long, List<FormerMask>> all(Long userId) {
        var found = new HashMap<Long, List<FormerMask>>();
        jdbc.query("""
            SELECT account_id, mask, note, said_by, said_at FROM account_former_mask
            WHERE user_id = ? AND undone_at IS NULL ORDER BY id
            """, rs -> {
                found.computeIfAbsent(rs.getLong("account_id"), id -> new ArrayList<>())
                    .add(new FormerMask(rs.getString("mask"), rs.getString("note"), rs.getString("said_by"),
                        rs.getObject("said_at", OffsetDateTime.class)));
            }, userId);
        return found;
    }

    /** The earlier numbers of one account, without the notes. */
    @Transactional(readOnly = true)
    public List<String> of(Long userId, Long accountId) {
        return all(userId).getOrDefault(accountId, List.of()).stream().map(FormerMask::mask).toList();
    }

    /** The account this is an earlier number of, by name; null when it is nobody's. */
    @Transactional(readOnly = true)
    public String holder(Long userId, String mask) {
        return jdbc.query("""
            SELECT a.name FROM account_former_mask f JOIN account a ON a.id = f.account_id
            WHERE f.user_id = ? AND f.mask = ? AND f.undone_at IS NULL
            """, rs -> rs.next() ? rs.getString(1) : null, userId, mask);
    }

    /**
     * Refuses a current last four that is an earlier number, of this account or another.
     *
     * @param name what the account is called
     */
    @Transactional(readOnly = true)
    public void checkCurrent(Long userId, Long accountId, String name, String mask) {
        String holder = mask == null ? null : holder(userId, mask);
        if (holder == null) {
            return;
        }
        if (accountId != null && of(userId, accountId).contains(mask)) {
            throw new DomainRuleViolation(mask + " is on record as an earlier number of " + name
                + ". Take it off there first.");
        }
        throw new DomainRuleViolation(mask + " is an earlier number of " + holder + ", so " + name
            + " cannot end in it. If they are the same account, choose " + holder
            + " when you import the file. If not, take it off " + holder + " first.");
    }

    /**
     * Says that an account used to end in {@code mask}.
     *
     * @param name    what the account is called
     * @param current the last four it has now, once everything else in the request is applied
     */
    @Transactional
    public void add(Long userId, Long accountId, String name, String current, String mask, String note, String saidBy) {
        String digits = mask == null ? "" : mask.strip();
        if (!digits.matches("[0-9]{1,4}")) {
            throw new DomainRuleViolation("An earlier number is the last four digits it ended in, and nothing else.");
        }
        if (digits.equals(current)) {
            throw new DomainRuleViolation(name + " ends in " + digits + " now, so that is not an earlier number of it.");
        }
        if (of(userId, accountId).contains(digits)) {
            throw new DomainRuleViolation(digits + " is already an earlier number of " + name + ".");
        }
        List<String> now = jdbc.queryForList(
            "SELECT name FROM account WHERE user_id = ? AND id <> ? AND mask = ? ORDER BY name LIMIT 1",
            String.class, userId, accountId, digits);
        if (!now.isEmpty()) {
            throw new DomainRuleViolation(now.getFirst() + " ends in " + digits + ", so that cannot be an earlier number of "
                + name + " as well.");
        }
        String holder = holder(userId, digits);
        if (holder != null) {
            throw new DomainRuleViolation(digits + " is already an earlier number of " + holder
                + ", so it cannot be one of " + name + " as well.");
        }
        jdbc.update("INSERT INTO account_former_mask (user_id, account_id, mask, note, said_by) VALUES (?, ?, ?, ?, ?)",
            userId, accountId, digits, note == null || note.isBlank() ? null : note.strip(),
            Objects.requireNonNullElse(saidBy, "person"));
    }

    /** Takes one off. Files that name it are refused again, and nothing already imported changes. */
    @Transactional
    public void remove(Long userId, Long accountId, String name, String mask) {
        if (jdbc.update("""
            UPDATE account_former_mask SET undone_at = now()
            WHERE user_id = ? AND account_id = ? AND mask = ? AND undone_at IS NULL
            """, userId, accountId, mask) == 0) {
            throw new DomainRuleViolation(mask + " is not an earlier number of " + name + ".");
        }
    }
}
