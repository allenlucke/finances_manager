package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import llc.feelingfroggy.finances.service.PerformanceService;
import llc.feelingfroggy.finances.service.PerformanceService.Performance;
import llc.feelingfroggy.finances.service.PortfolioService;
import llc.feelingfroggy.finances.service.PortfolioService.Portfolio;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The household's investments as a whole, and what somebody says a holding is. */
@RestController
@RequestMapping("/api/v1/portfolio")
public class PortfolioController {

    private final PortfolioService portfolio;
    private final PerformanceService performance;
    private final CurrentUser currentUser;

    public PortfolioController(PortfolioService portfolio, PerformanceService performance, CurrentUser currentUser) {
        this.portfolio = portfolio;
        this.performance = performance;
        this.currentUser = currentUser;
    }

    @GetMapping
    public Portfolio portfolio() {
        return portfolio.portfolio(currentUser.id());
    }

    /** The same money in SPY on the same days, for every period. Leaves a request for what is still missing. */
    @GetMapping("/performance")
    public Performance performance() {
        Long user = currentUser.id();
        performance.prepare(user);
        return performance.performance(user);
    }

    /** What a security is, by somebody's word. Returns the whole answer again, because every figure can move. */
    @PutMapping("/securities/{id}/kind")
    public Portfolio say(@PathVariable Long id, @Valid @RequestBody Say request) {
        Long user = currentUser.id();
        if (!portfolio.say(user, id, request.kind(), request.saidBy() == null ? "person" : request.saidBy())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such security.");
        }
        return portfolio.portfolio(user);
    }

    /** @param kind {@code equity}, {@code etf}, {@code mutual_fund}, {@code bond} or {@code crypto}, or
     *     {@code unknown} to take back what was said */
    public record Say(@NotBlank String kind, @Pattern(regexp = "person|assistant") String saidBy) {
    }
}
