package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Cadence;
import llc.feelingfroggy.finances.domain.Category;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.LedgerEntity;
import llc.feelingfroggy.finances.domain.Target;
import llc.feelingfroggy.finances.repo.TargetRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * "From this month on, this much" — the change made by typing on a category's own row. It always
 * succeeds, whatever is already set, because it is about a whole month and a month has one target:
 *
 * <ul>
 *   <li>a target from an earlier month ends on the 1st of this one and is kept as history;
 *   <li>one that started during this month is replaced. It never governed a finished month, and the
 *       report only ever showed the latest of a month's targets;
 *   <li>one already set to start in a later month still does, and the new one runs until then.
 * </ul>
 */
@Service
public class TargetService {

    private static final BigDecimal TOO_MUCH = new BigDecimal("1000000000000");

    private final TargetRepository targets;
    private final Clock clock;

    public TargetService(TargetRepository targets, Clock clock) {
        this.targets = targets;
        this.clock = clock;
    }

    @Transactional
    public Target setFromThisMonth(Long userId, Category category, LedgerEntity books, BigDecimal amount,
                                   Cadence cadence) {
        if (amount.signum() < 0 || amount.stripTrailingZeros().scale() > 2 || amount.compareTo(TOO_MUCH) >= 0) {
            throw new DomainRuleViolation("A target is an amount in dollars and cents, like 250 or 250.00.");
        }
        LocalDate month = LocalDate.now(clock).withDayOfMonth(1);
        Cleared cleared = clearFrom(month, userId, category.getId(), books.getId());
        var target = new Target(userId, category, books, amount, month);
        target.setCadence(cadence);
        target.setNote(cleared.note());
        cleared.nextStart().ifPresent(target::closeOn);
        return targets.save(target);
    }

    /** No target from this month on. Finished months keep the one they had. */
    @Transactional
    public void endFromThisMonth(Long userId, Long categoryId, Long booksId) {
        clearFrom(LocalDate.now(clock).withDayOfMonth(1), userId, categoryId, booksId);
    }

    /** @param note from the target that was replaced, so replacing an amount does not lose the reason for it */
    private record Cleared(Optional<LocalDate> nextStart, String note) {
    }

    private Cleared clearFrom(LocalDate month, Long userId, Long categoryId, Long booksId) {
        LocalDate nextMonth = month.plusMonths(1);
        LocalDate nextStart = null;
        String note = null;
        for (Target target : targets.findNotEndedBy(userId, categoryId, booksId, month)) {
            LocalDate from = target.getEffectiveFrom();
            if (from.isBefore(month)) {
                target.closeOn(month);
            } else if (from.isBefore(nextMonth)) {
                note = target.getNote() == null ? note : target.getNote();
                targets.delete(target);
            } else {
                nextStart = from;
                break; // In order, so everything after it is later still.
            }
        }
        // Before any insert, or the exclusion constraint sees the old and the new together.
        targets.flush();
        return new Cleared(Optional.ofNullable(nextStart), note);
    }
}
