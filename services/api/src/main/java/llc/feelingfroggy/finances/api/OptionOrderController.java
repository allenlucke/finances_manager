package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import llc.feelingfroggy.finances.service.OptionOrderService;
import llc.feelingfroggy.finances.service.OptionOrderService.Estimate;
import llc.feelingfroggy.finances.service.OptionOrderService.Expirations;
import llc.feelingfroggy.finances.service.OptionOrderService.OpenOptions;
import llc.feelingfroggy.finances.service.OptionOrderService.Strikes;
import llc.feelingfroggy.finances.service.OrderService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Options on paper (M13f): the broker's list to pick a contract from, the draft, and what is open. A draft is
 * confirmed, cancelled and followed by {@link OrderController}, like any other order.
 */
@RestController
@RequestMapping("/api/v1/orders/options")
public class OptionOrderController {

    private final OptionOrderService options;
    private final OrderService orders;
    private final CurrentUser currentUser;

    public OptionOrderController(OptionOrderService options, OrderService orders, CurrentUser currentUser) {
        this.options = options;
        this.orders = orders;
        this.currentUser = currentUser;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrderController.OrderView propose(@Valid @RequestBody ProposeOption request) {
        return OrderController.OrderView.of(orders.proposeOption(currentUser.id(), new OrderService.OptionProposal(
            request.symbol(), request.intent(), request.expiresOn(), request.strike(), request.kind(),
            request.contracts(), request.orderType(), request.limitPrice(), request.proposedBy(),
            request.rationale())));
    }

    @GetMapping("/expirations")
    public Expirations expirations(@RequestParam String symbol, @RequestParam String kind) {
        return options.expirations(symbol, kind);
    }

    /** Strikes nearest the share's latest price first. */
    @GetMapping("/strikes")
    public Strikes strikes(@RequestParam String symbol, @RequestParam String kind, @RequestParam LocalDate expiresOn) {
        return options.strikes(currentUser.id(), symbol, kind, expiresOn);
    }

    @GetMapping("/estimate")
    public Estimate estimate(@RequestParam String symbol, @RequestParam String kind,
                             @RequestParam LocalDate expiresOn, @RequestParam BigDecimal strike) {
        return options.estimate(symbol, kind, expiresOn, strike);
    }

    /** Options the paper account has sold, and what became of those that are gone. */
    @GetMapping("/open")
    public OpenOptions open() {
        return options.open(currentUser.id());
    }

    /** What is missing or inconsistent is refused by {@code OptionTerms}, in words. */
    public record ProposeOption(@Size(max = 16) String symbol, String intent, LocalDate expiresOn, BigDecimal strike,
                                String kind, BigDecimal contracts, String orderType, BigDecimal limitPrice,
                                String proposedBy, @Size(max = 2000) String rationale) {
    }
}
