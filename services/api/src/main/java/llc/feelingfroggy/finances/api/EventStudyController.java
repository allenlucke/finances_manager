package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.MarketEventService;
import llc.feelingfroggy.finances.service.MarketEventService.Row;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Dated events, and what shares did after them (V49, D-19). */
@RestController
@RequestMapping("/api/v1/event-studies")
public class EventStudyController {

    private final MarketEventService events;
    private final EventStudyService studies;
    private final CurrentUser currentUser;

    public EventStudyController(MarketEventService events, EventStudyService studies, CurrentUser currentUser) {
        this.events = events;
        this.studies = studies;
        this.currentUser = currentUser;
    }

    @GetMapping("/sets")
    public List<MarketEventService.EventSet> sets() {
        return events.sets(currentUser.id());
    }

    @GetMapping("/sets/{id}")
    public MarketEventService.SetDetail set(@PathVariable Long id) {
        return events.detail(currentUser.id(), id).orElseThrow(() -> missing("There is no such set of events."));
    }

    /** All of them or none. A refusal names each row that is wrong, in {@code refused}. */
    @PostMapping("/events")
    @ResponseStatus(HttpStatus.CREATED)
    public MarketEventService.EventSet add(@Valid @RequestBody Add request) {
        return events.add(currentUser.id(), request.set(), request.events(),
            request.saidBy() == null ? "person" : request.saidBy());
    }

    @DeleteMapping("/events/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeEvent(@PathVariable Long id) {
        if (!events.remove(currentUser.id(), id)) {
            throw missing("There is no such event.");
        }
    }

    /** Its events go with it. What its studies found is kept. */
    @DeleteMapping("/sets/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeSet(@PathVariable Long id) {
        if (!events.removeSet(currentUser.id(), id)) {
            throw missing("There is no such set of events.");
        }
    }

    /** Runs a study and keeps it. Name a set, or the companies whose results days to study. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public EventStudyService.Study run(@RequestBody Run request) {
        boolean companies = request.resultsOf() != null && !request.resultsOf().isEmpty();
        if (companies == (request.setId() != null)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Name a set of events, or the companies whose results days to study, and not both.");
        }
        return companies ? studies.ofResults(currentUser.id(), request.resultsOf())
            : studies.ofSet(currentUser.id(), request.setId());
    }

    /** Everything studied, one row a question, with nothing left out. */
    @GetMapping
    public List<EventStudyService.Kept> all() {
        return studies.all(currentUser.id());
    }

    @GetMapping("/{id}")
    public EventStudyService.Study one(@PathVariable Long id) {
        return studies.one(currentUser.id(), id).orElseThrow(() -> missing("There is no such study."));
    }

    /** Every run of the same question. */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id) {
        if (!studies.remove(currentUser.id(), id)) {
            throw missing("There is no such study.");
        }
    }

    private static ResponseStatusException missing(String why) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, why);
    }

    public record Add(@NotBlank String set, @NotNull List<@NotNull Row> events,
                      @Pattern(regexp = "person|assistant") String saidBy) {
    }

    public record Run(Long setId, List<String> resultsOf) {
    }
}
