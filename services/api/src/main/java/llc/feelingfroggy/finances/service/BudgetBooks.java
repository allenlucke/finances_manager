package llc.feelingfroggy.finances.service;

import java.time.LocalDate;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.EntityKind;
import llc.feelingfroggy.finances.domain.LedgerEntity;
import llc.feelingfroggy.finances.repo.LedgerEntityRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Which set of books a budget is for, and since when anything is known about it. */
@Component
class BudgetBooks {

    private final LedgerEntityRepository entities;
    private final JdbcTemplate jdbc;

    BudgetBooks(LedgerEntityRepository entities, JdbcTemplate jdbc) {
        this.entities = entities;
        this.jdbc = jdbc;
    }

    /** @param ledgerEntityId null for the household's own books: a target belongs to one set */
    Long resolve(Long userId, Long ledgerEntityId) {
        if (ledgerEntityId != null) {
            return entities.findByIdAndUserId(ledgerEntityId, userId).map(LedgerEntity::getId)
                .orElseThrow(() -> new DomainRuleViolation("There is no such set of books."));
        }
        return entities.findByUserIdOrderByName(userId).stream()
            .filter(e -> e.getKind() == EntityKind.PERSONAL).findFirst().map(LedgerEntity::getId)
            .orElseThrow(() -> new DomainRuleViolation("There are no household books to make a budget for."));
    }

    /** The month of the first row in these books. A month before it is unknown, not zero. */
    Optional<LocalDate> firstMonth(Long userId, Long books) {
        return Optional.ofNullable(jdbc.queryForObject(
            "SELECT MIN(transaction_date) FROM v_transaction_line WHERE user_id = ? AND ledger_entity_id = ?",
            LocalDate.class, userId, books)).map(day -> day.withDayOfMonth(1));
    }
}
