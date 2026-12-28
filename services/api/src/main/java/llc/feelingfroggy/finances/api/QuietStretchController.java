package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.service.HistoryCoverageService;
import llc.feelingfroggy.finances.service.HistoryCoverageService.Quiet;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Days no history file covers, in which a person says nothing happened (V40). */
@RestController
@RequestMapping("/api/v1/quiet-stretches")
public class QuietStretchController {

    private final HistoryCoverageService coverage;
    private final CurrentUser currentUser;

    public QuietStretchController(HistoryCoverageService coverage, CurrentUser currentUser) {
        this.coverage = coverage;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<Quiet> list(@RequestParam(required = false) Long accountId) {
        return coverage.quiet(currentUser.id(), accountId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Quiet confirm(@Valid @RequestBody Say request) {
        return coverage.confirm(currentUser.id(), request.accountId(), request.from(), request.to(), request.note(),
            request.saidBy() == null ? "person" : request.saidBy());
    }

    /** Takes it back. The gap is named again, unless a file has covered it since. */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void undo(@PathVariable Long id) {
        if (!coverage.undo(currentUser.id(), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such stretch.");
        }
    }

    /** First and last day included. */
    public record Say(@NotNull Long accountId, @NotNull LocalDate from, @NotNull LocalDate to,
                      @Size(max = 300) String note, @Pattern(regexp = "person|assistant") String saidBy) {
    }
}
