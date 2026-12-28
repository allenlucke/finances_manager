package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import llc.feelingfroggy.finances.service.SecurityNameService;
import llc.feelingfroggy.finances.service.SecurityNameService.Names;
import llc.feelingfroggy.finances.service.SecurityNameService.Said;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** What a brokerage history calls its securities, and what somebody said each one is. */
@RestController
@RequestMapping("/api/v1/security-names")
public class SecurityNameController {

    private final SecurityNameService names;
    private final CurrentUser currentUser;

    public SecurityNameController(SecurityNameService names, CurrentUser currentUser) {
        this.names = names;
        this.currentUser = currentUser;
    }

    /** Every name nobody has matched, with its evidence, and every match that was said. */
    @GetMapping
    public Names names() {
        return names.names(currentUser.id());
    }

    @PostMapping("/matches")
    @ResponseStatus(HttpStatus.CREATED)
    public Said say(@Valid @RequestBody Say request) {
        return names.say(currentUser.id(), request.accountId(), request.name(), request.cusip(),
            request.earlierTicker(), request.symbol(), request.saidBy() == null ? "person" : request.saidBy());
    }

    @DeleteMapping("/matches/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id) {
        names.remove(currentUser.id(), id);
    }

    /** One of {@code name}, {@code cusip} and {@code earlierTicker}, as the history writes it. */
    public record Say(@NotNull Long accountId, @Size(max = 255) String name, @Size(max = 9) String cusip,
                      @Size(max = 32) String earlierTicker,
                      @NotBlank @Size(max = 16) String symbol,
                      @Pattern(regexp = "person|assistant") String saidBy) {
    }
}
