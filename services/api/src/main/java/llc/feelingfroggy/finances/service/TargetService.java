package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Cadence;
import llc.feelingfroggy.finances.domain.Category;
import llc.feelingfroggy.finances.domain.CategoryKind;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.LedgerEntity;
import llc.feelingfroggy.finances.domain.Target;
import llc.feelingfroggy.finances.repo.TargetRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The one place a target is set, changed or taken away.
 *
 * <p>One rule runs through all of it: a target that has begun governed a day, so it is closed and
 * kept; one that has not begun governed nothing, so replacing or removing it loses no history.
 *
 * <p>"From this month on, this much" is the change made by typing on a category's own row. It always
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

    /**
     * A target from a day forward. The one before it ends that day and is kept. One that starts on
     * that very day and has not begun is changed where it stands, up to the day it already ended.
     *
     * @param carries null keeps what the target it takes over from does; see {@link #carries}
     * @param note    null or blank keeps the note of the target it replaces
     */
    @Transactional
    public Target setFrom(LocalDate from, Long userId, Category category, LedgerEntity books, BigDecimal amount,
                          Cadence cadence, Boolean carries, String note) {
        refuseWrongFund(category, cadence, carries);
        if (notBegun(from)) {
            Optional<Target> same = targets.findEffective(userId, category.getId(), books.getId(), from)
                .filter(target -> target.getEffectiveFrom().equals(from));
            if (same.isPresent()) {
                Target target = same.get();
                target.setAmount(amount);
                target.setCadence(cadence);
                target.setCarriesForward(carries(carries, cadence, target.isCarriesForward()));
                if (note != null && !note.isBlank()) {
                    target.setNote(note);
                }
                return targets.save(target);
            }
        }
        Optional<Target> standing = targets.findOpen(userId, category.getId(), books.getId());
        standing.ifPresent(open -> {
            if (!open.getEffectiveFrom().isBefore(from)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, notBegun(open.getEffectiveFrom())
                    ? "A target for " + category.getName() + " already starts on "
                        + Dates.date(open.getEffectiveFrom())
                        + ". Start this one on that day to replace it, or remove that one first."
                    : "A target for " + category.getName() + " already starts on or after " + Dates.date(from)
                        + ". Pick a later start date to replace it.");
            }
            open.closeOn(from);
            targets.save(open);
        });
        // Flush the close before the insert, or the exclusion constraint sees both as open.
        targets.flush();

        var target = new Target(userId, category, books, amount, from);
        target.setCadence(cadence);
        target.setCarriesForward(carries(carries, cadence, standing.map(Target::isCarriesForward).orElse(false)));
        target.setNote(note);
        return targets.save(target);
    }

    /**
     * Takes away a target that has not begun. The one before it was only cut short to make room, so it
     * runs on to wherever the removed one would have ended. An end that somebody chose is never undone
     * by this: those are always the 1st of a month under way, and no target yet to begin starts there.
     */
    @Transactional
    public void removeNotBegun(Long userId, Long id) {
        Target target = targets.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "There is no such target. It may have been removed already."));
        LocalDate from = target.getEffectiveFrom();
        if (!notBegun(from)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The target for " + target.getCategory().getName()
                + " began on " + Dates.date(from) + ". Only a target that has not begun can be removed.");
        }
        Optional<Target> before = targets.findEffective(userId, target.getCategory().getId(),
            target.getLedgerEntity().getId(), from.minusDays(1));
        LocalDate until = target.getEffectiveTo();
        targets.delete(target);
        // Before the one ahead of it grows, or the exclusion constraint sees the two overlap.
        targets.flush();
        before.ifPresent(earlier -> earlier.closeOn(until));
    }

    /**
     * Whether a target builds up from year to year (V44). Left unsaid, it does what the one it takes over
     * from did, so a new amount never ends a fund by leaving something out. Only a yearly one can, so one
     * set by the month ends it.
     */
    private static boolean carries(Boolean asked, Cadence cadence, boolean before) {
        return cadence == Cadence.YEARLY && (asked == null ? before : asked);
    }

    private static void refuseWrongFund(Category category, Cadence cadence, Boolean carries) {
        if (!Boolean.TRUE.equals(carries)) {
            return;
        }
        if (category.getKind() != CategoryKind.EXPENSE) {
            throw new DomainRuleViolation(category.getName() + " is income, and only a target for spending can build "
                + "up from year to year.");
        }
        if (cadence != Cadence.YEARLY) {
            throw new DomainRuleViolation("Only a yearly target can build up from year to year. Set " + category.getName()
                + " by the year, or leave out building up.");
        }
    }

    private boolean notBegun(LocalDate from) {
        return from.isAfter(LocalDate.now(clock));
    }

    @Transactional
    public Target setFromThisMonth(Long userId, Category category, LedgerEntity books, BigDecimal amount,
                                   Cadence cadence, Boolean carries) {
        refuseWrongFund(category, cadence, carries);
        if (amount.signum() < 0 || amount.stripTrailingZeros().scale() > 2 || amount.compareTo(TOO_MUCH) >= 0) {
            throw new DomainRuleViolation("A target is an amount in dollars and cents, like 250 or 250.00.");
        }
        LocalDate month = LocalDate.now(clock).withDayOfMonth(1);
        Cleared cleared = clearFrom(month, userId, category.getId(), books.getId());
        var target = new Target(userId, category, books, amount, month);
        target.setCadence(cadence);
        target.setCarriesForward(carries(carries, cadence, cleared.carried()));
        target.setNote(cleared.note());
        cleared.nextStart().ifPresent(target::closeOn);
        return targets.save(target);
    }

    /** No target from this month on. Finished months keep the one they had. */
    @Transactional
    public void endFromThisMonth(Long userId, Long categoryId, Long booksId) {
        clearFrom(LocalDate.now(clock).withDayOfMonth(1), userId, categoryId, booksId);
    }

    /**
     * @param note    from the target that was replaced, so replacing an amount does not lose the reason for it
     * @param carried whether the one that governed this month builds up from year to year
     */
    private record Cleared(Optional<LocalDate> nextStart, String note, boolean carried) {
    }

    private Cleared clearFrom(LocalDate month, Long userId, Long categoryId, Long booksId) {
        LocalDate nextMonth = month.plusMonths(1);
        LocalDate nextStart = null;
        String note = null;
        boolean carried = false;
        for (Target target : targets.findNotEndedBy(userId, categoryId, booksId, month)) {
            LocalDate from = target.getEffectiveFrom();
            if (from.isBefore(nextMonth)) {
                carried = target.isCarriesForward(); // In order, so the last to touch the month stands.
            }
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
        return new Cleared(Optional.ofNullable(nextStart), note, carried);
    }
}
