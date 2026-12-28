package llc.feelingfroggy.finances.api;

import java.time.LocalDate;
import llc.feelingfroggy.finances.service.BenefitService;
import org.springframework.http.HttpStatus;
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

/** A plain record of benefits and insurance (D-28). Nothing here touches the ledger. */
@RestController
@RequestMapping("/api/v1/benefits")
public class BenefitController {

    public record Paychecks(Integer paychecksPerYear) {
    }

    private final BenefitService benefits;
    private final CurrentUser currentUser;

    public BenefitController(BenefitService benefits, CurrentUser currentUser) {
        this.benefits = benefits;
        this.currentUser = currentUser;
    }

    /** What is in effect on a day, today by default. With {@code all}, what ended and what starts later too. */
    @GetMapping
    public BenefitService.Report list(@RequestParam(required = false) LocalDate on,
                                      @RequestParam(defaultValue = "false") boolean all) {
        return benefits.report(currentUser.id(), on, all);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public BenefitService.Benefit create(@RequestBody BenefitService.SaveBenefit request) {
        return benefits.create(currentUser.id(), request);
    }

    /** Replaces the whole record, its list of figures included. */
    @PutMapping("/{id}")
    public BenefitService.Benefit replace(@PathVariable Long id, @RequestBody BenefitService.SaveBenefit request) {
        return benefits.replace(currentUser.id(), id, request).orElseThrow(BenefitController::noSuchBenefit);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable Long id) {
        if (!benefits.remove(currentUser.id(), id)) {
            throw noSuchBenefit();
        }
    }

    /** How many times a year this person is paid. */
    @PutMapping("/paychecks-per-year")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void paychecks(@RequestBody Paychecks request) {
        benefits.setPaychecksPerYear(currentUser.id(), request.paychecksPerYear());
    }

    private static ResponseStatusException noSuchBenefit() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such benefit.");
    }
}
