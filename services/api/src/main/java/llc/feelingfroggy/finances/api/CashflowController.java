package llc.feelingfroggy.finances.api;

import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.service.NetWorthHistoryService;
import llc.feelingfroggy.finances.service.RecurringService;
import llc.feelingfroggy.finances.service.SnapshotService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The ledger's rhythm (M9, D-21): recurring charges, the weeks ahead, and net worth over time. */
@RestController
@RequestMapping("/api/v1")
public class CashflowController {

    private final RecurringService recurring;
    private final SnapshotService snapshots;
    private final NetWorthHistoryService worked;
    private final CurrentUser currentUser;

    public CashflowController(RecurringService recurring, SnapshotService snapshots,
                              NetWorthHistoryService worked, CurrentUser currentUser) {
        this.recurring = recurring;
        this.snapshots = snapshots;
        this.worked = worked;
        this.currentUser = currentUser;
    }

    /** Recurring series with their evidence, what is expected in the window, and anomalies. */
    @GetMapping("/cashflow")
    public RecurringService.Report cashflow(@RequestParam(defaultValue = "30") int days) {
        return recurring.report(currentUser.id(), Math.min(Math.max(days, 1), 365));
    }

    /** "This is not a recurring charge" — or it is after all. Remembered by the series key. */
    @org.springframework.web.bind.annotation.PutMapping("/cashflow/mute")
    public RecurringService.Report setMuted(@org.springframework.web.bind.annotation.RequestBody Mute request) {
        recurring.setMuted(currentUser.id(), request.key(), request.label(), request.muted());
        return recurring.report(currentUser.id(), 30);
    }

    public record Mute(String key, String label, boolean muted) {
    }

    /** "This one is ending": so many more, or nothing after a day. {@code ending} false takes it back. */
    @org.springframework.web.bind.annotation.PutMapping("/cashflow/ending")
    public RecurringService.Report setEnding(
            @jakarta.validation.Valid @org.springframework.web.bind.annotation.RequestBody EndingSaid request) {
        if (request.ending()) {
            recurring.setEnding(currentUser.id(), request.key(), request.expectMore(), request.nothingAfter(),
                request.saidBy() == null ? "person" : request.saidBy());
        } else {
            recurring.clearEnding(currentUser.id(), request.key());
        }
        return recurring.report(currentUser.id(), 30);
    }

    public record EndingSaid(@jakarta.validation.constraints.NotBlank String key, boolean ending, Integer expectMore,
                             LocalDate nothingAfter,
                             @jakarta.validation.constraints.Pattern(regexp = "person|assistant") String saidBy) {
    }

    @GetMapping("/reports/net-worth/history")
    public List<SnapshotService.Point> netWorthHistory(@RequestParam(defaultValue = "90") int days) {
        return snapshots.history(currentUser.id(), days);
    }

    /**
     * What the bank accounts and cards, and everything together, came to on past days: worked out
     * from the ledger rather than recorded, so it goes back as far as the data does.
     */
    @GetMapping("/reports/net-worth/worked-history")
    public NetWorthHistoryService.History workedHistory() {
        return worked.history(currentUser.id());
    }

    /** Take today's snapshot now rather than waiting for the housekeeping tick. */
    @PostMapping("/reports/net-worth/snapshot")
    public List<SnapshotService.Point> snapshotNow() {
        snapshots.take(currentUser.id());
        return snapshots.history(currentUser.id(), 1);
    }

    /** Forget one recorded day; see {@link SnapshotService#forget}. */
    @DeleteMapping("/reports/net-worth/snapshot/{day}")
    public List<SnapshotService.Point> forgetDay(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day) {
        if (snapshots.forget(currentUser.id(), day) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "No net worth was recorded on " + Dates.date(day) + ".");
        }
        return snapshots.history(currentUser.id(), 3660);
    }
}
