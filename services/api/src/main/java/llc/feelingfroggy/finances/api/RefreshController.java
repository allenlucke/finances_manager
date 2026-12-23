package llc.feelingfroggy.finances.api;

import llc.feelingfroggy.finances.service.RefreshService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What to fetch next: when each account was last brought up to date, and the request to paste. */
@RestController
@RequestMapping("/api/v1/refresh")
public class RefreshController {

    private final RefreshService refresh;
    private final CurrentUser currentUser;

    public RefreshController(RefreshService refresh, CurrentUser currentUser) {
        this.refresh = refresh;
        this.currentUser = currentUser;
    }

    @GetMapping
    public RefreshService.Plan plan() {
        return refresh.plan(currentUser.id());
    }
}
