package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.BacktestClient;
import llc.feelingfroggy.finances.service.StudyService;
import llc.feelingfroggy.finances.service.StudySummary;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Day studies: started here, run in the background, kept as ordinary backtests (D-19). */
@RestController
@RequestMapping("/api/v1/studies")
public class StudyController {

    private final StudyService service;
    private final CurrentUser currentUser;

    public StudyController(StudyService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    /** The fixed lists of symbols, when each was written down, and how. The first is the default. */
    @GetMapping("/universes")
    public List<BacktestClient.WireUniverse> universes() {
        return service.universes();
    }

    /** Answers at once with the progress so far; ask {@code /current} for the rest. */
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public StudyService.Progress start(@Valid @RequestBody Start r) {
        return service.start(currentUser.id(), new StudyService.StartRequest(r.kind(), r.params(), r.symbols(),
            r.universe(), r.timeframe(), r.start(), r.end(), r.initialCash(), r.slippageBps(), r.commission(),
            r.outOfSampleFraction(), Boolean.TRUE.equals(r.again())));
    }

    /** 204 when no study has run since the app started. Kept results are under {@code /backtests}. */
    @GetMapping("/current")
    public ResponseEntity<StudyService.Progress> current() {
        var progress = service.current(currentUser.id());
        return progress == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(progress);
    }

    @DeleteMapping("/current")
    public StudyService.Progress cancel() {
        return service.cancel(currentUser.id());
    }

    /** Every symbol kept for the question this backtest answered, side by side and pooled. */
    @GetMapping("/summary/{backtestId}")
    public StudySummary summary(@PathVariable Long backtestId) {
        return service.summary(currentUser.id(), backtestId);
    }

    /** Removes the whole study this backtest belongs to. {@code kind} and {@code symbols} confirm it. */
    @DeleteMapping("/{backtestId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long backtestId, @RequestParam String kind, @RequestParam int symbols) {
        service.delete(currentUser.id(), backtestId, kind, symbols);
    }

    /** {@code universe}: the key of a named list, never a list of symbols. Null for the default one. */
    public record Start(@NotBlank String kind, Map<String, String> params, List<String> symbols, String universe,
                        String timeframe, @NotNull LocalDate start, @NotNull LocalDate end, BigDecimal initialCash,
                        BigDecimal slippageBps, BigDecimal commission, BigDecimal outOfSampleFraction,
                        Boolean again) {
    }
}
