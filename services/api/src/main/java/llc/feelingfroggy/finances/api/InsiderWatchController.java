package llc.feelingfroggy.finances.api;

import llc.feelingfroggy.finances.service.InsiderWatchReport;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Insider filings as they were seen (V57, M13l). There is nothing here to start, change or send. */
@RestController
@RequestMapping("/api/v1/insider-watch")
public class InsiderWatchController {

    private final InsiderWatchReport report;
    private final CurrentUser currentUser;

    public InsiderWatchController(InsiderWatchReport report, CurrentUser currentUser) {
        this.report = report;
        this.currentUser = currentUser;
    }

    @GetMapping
    public InsiderWatchReport.Report report() {
        return report.of(currentUser.id());
    }
}
