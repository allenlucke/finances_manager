package llc.feelingfroggy.finances.api;

import llc.feelingfroggy.finances.service.GivingService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The giving plan and how it stands (D-25). One plan per person; setting it replaces it. */
@RestController
@RequestMapping("/api/v1/giving")
public class GivingController {

    private final GivingService giving;
    private final CurrentUser currentUser;

    public GivingController(GivingService giving, CurrentUser currentUser) {
        this.giving = giving;
        this.currentUser = currentUser;
    }

    /** The plan, each month since it started, and the standing in one sentence. */
    @GetMapping
    public GivingService.Report report() {
        return giving.report(currentUser.id());
    }

    @PutMapping
    public GivingService.Report save(@RequestBody GivingService.SavePlan request) {
        return giving.save(currentUser.id(), request);
    }

    /** Removes the plan. Nothing in the ledger changes: what was given stays given. */
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove() {
        giving.remove(currentUser.id());
    }
}
