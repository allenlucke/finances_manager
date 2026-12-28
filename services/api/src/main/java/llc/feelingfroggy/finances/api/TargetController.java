package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import llc.feelingfroggy.finances.domain.Cadence;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.Target;
import llc.feelingfroggy.finances.repo.CategoryRepository;
import llc.feelingfroggy.finances.repo.LedgerEntityRepository;
import llc.feelingfroggy.finances.repo.TargetRepository;
import llc.feelingfroggy.finances.service.BudgetPlanService;
import llc.feelingfroggy.finances.service.BudgetProposalService;
import llc.feelingfroggy.finances.service.FundService;
import llc.feelingfroggy.finances.service.TargetService;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Budgets and income forecasts, as effective-dated rows.
 *
 * <p>Changing an amount closes the current row and opens a new one, which keeps the history of what
 * the budget used to be — free, and needed by any honest comparison across months. The rows that are
 * replaced are one that has not begun, and one that started this month when a figure is typed on its
 * row. {@link TargetService} has the rules.
 */
@RestController
@RequestMapping("/api/v1/targets")
public class TargetController {

    private final TargetRepository targets;
    private final CategoryRepository categories;
    private final LedgerEntityRepository entities;
    private final CurrentUser currentUser;
    private final java.time.Clock clock;
    private final BudgetProposalService proposals;
    private final TargetService service;
    private final BudgetPlanService plans;
    private final FundService funds;

    public TargetController(TargetRepository targets, CategoryRepository categories,
                            LedgerEntityRepository entities, CurrentUser currentUser,
                            java.time.Clock clock, BudgetProposalService proposals,
                            TargetService service, BudgetPlanService plans, FundService funds) {
        this.targets = targets;
        this.categories = categories;
        this.entities = entities;
        this.currentUser = currentUser;
        this.clock = clock;
        this.proposals = proposals;
        this.service = service;
        this.plans = plans;
        this.funds = funds;
    }

    @GetMapping
    public List<TargetView> list() {
        return targets.findByUserIdOrderByEffectiveFromDesc(currentUser.id())
            .stream().map(TargetView::of).toList();
    }

    /**
     * Sets the target for a category and entity from a date forward.
     *
     * <p>What is open then is closed on that date and kept. A target that starts on that same date and
     * has not begun is replaced. See {@link TargetService#setFrom}.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public TargetView set(@Valid @RequestBody SetTarget request) {
        Long userId = currentUser.id();
        var category = categories.findByIdAndUserId(request.categoryId(), userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown category"));
        var entity = entities.findByIdAndUserId(request.ledgerEntityId(), userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown entity"));

        // The configured zone, not the container's UTC — see ClockConfig.
        LocalDate from = request.effectiveFrom() == null ? LocalDate.now(clock) : request.effectiveFrom();

        return TargetView.of(service.setFrom(from, userId, category, entity, request.amount(),
            request.cadence() == null ? Cadence.MONTHLY : request.cadence(), request.carriesForward(), request.note()));
    }

    /** Takes away a target that has not begun. One that has is history, and is refused in words. */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id) {
        service.removeNotBegun(currentUser.id(), id);
    }

    /**
     * A target from the 1st of this month, whatever is already set. See {@link TargetService}. It is
     * a monthly one unless the request says otherwise, whatever cadence the one before it had.
     */
    @PutMapping("/this-month")
    @Transactional
    public TargetView setFromThisMonth(@Valid @RequestBody TargetFromThisMonth request) {
        Long userId = currentUser.id();
        var category = categories.findByIdAndUserId(request.categoryId(), userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown category"));
        var entity = entities.findByIdAndUserId(request.ledgerEntityId(), userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown entity"));
        return TargetView.of(service.setFromThisMonth(userId, category, entity, request.amount(),
            request.cadence() == null ? Cadence.MONTHLY : request.cadence(), request.carriesForward()));
    }

    /** No target from the 1st of this month on. The months before keep theirs. */
    @DeleteMapping("/this-month")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void endFromThisMonth(@RequestParam Long categoryId, @RequestParam Long ledgerEntityId) {
        service.endFromThisMonth(currentUser.id(), categoryId, ledgerEntityId);
    }

    /** An amount per category from the last full months. Reads only: nothing is saved. */
    @GetMapping("/proposal")
    public BudgetProposalService.Proposal proposal(@RequestParam(defaultValue = "3") int months,
                                                   @RequestParam(required = false) Long ledgerEntityId) {
        return proposals.propose(currentUser.id(), months, ledgerEntityId);
    }

    /**
     * Whether the targets add up: a year of them against a year's income. Reads only.
     *
     * @param on the day whose targets are meant; today when left out, or the first day any starts
     */
    @GetMapping("/plan")
    public BudgetPlanService.Plan plan(@RequestParam(required = false) Long ledgerEntityId,
                                       @RequestParam(required = false) LocalDate on) {
        return plans.plan(currentUser.id(), ledgerEntityId, on);
    }

    /**
     * Yearly targets that build up from year to year, and how each stands. Reads only.
     *
     * @param on             today when left out
     * @param ledgerEntityId every set of books except those held for someone else when left out
     */
    @GetMapping("/funds")
    public FundService.Funds funds(@RequestParam(required = false) LocalDate on,
                                   @RequestParam(required = false) Long ledgerEntityId) {
        return funds.funds(currentUser.id(), ledgerEntityId, on);
    }

    /**
     * Several targets at once, each by the rules of {@link #set}. All of them or none: a budget
     * half saved is one nobody can tell from a finished one. The same one twice is refused, since the
     * second would quietly replace the first.
     */
    @PostMapping("/all")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public List<TargetView> setAll(@Valid @RequestBody SetTargets request) {
        var seen = new HashSet<List<Object>>();
        for (SetTarget target : request.targets()) {
            LocalDate from = target.effectiveFrom() == null ? LocalDate.now(clock) : target.effectiveFrom();
            if (!seen.add(List.of(target.categoryId(), target.ledgerEntityId(), from))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "One category is in this budget twice, starting on " + Dates.date(from) + ".");
            }
        }
        return request.targets().stream().map(this::set).toList();
    }

    public record TargetFromThisMonth(@NotNull Long categoryId, @NotNull Long ledgerEntityId,
                                      @NotNull BigDecimal amount, Cadence cadence, Boolean carriesForward) {
    }

    public record SetTargets(@NotEmpty List<@Valid SetTarget> targets) {
    }

    public record TargetView(Long id, Long categoryId, Long ledgerEntityId, BigDecimal amount,
                             String cadence, boolean carriesForward, LocalDate effectiveFrom,
                             LocalDate effectiveTo, String note) {
        static TargetView of(Target target) {
            return new TargetView(target.getId(), target.getCategory().getId(),
                target.getLedgerEntity().getId(), target.getAmount(), target.getCadence().code(),
                target.isCarriesForward(), target.getEffectiveFrom(), target.getEffectiveTo(), target.getNote());
        }
    }

    /** @param carriesForward a yearly target that builds up; null keeps what the one before it does */
    public record SetTarget(
        @NotNull Long categoryId,
        @NotNull Long ledgerEntityId,
        @NotNull @PositiveOrZero BigDecimal amount,
        Cadence cadence,
        Boolean carriesForward,
        LocalDate effectiveFrom,
        String note) {
    }
}
