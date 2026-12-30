package llc.feelingfroggy.finances.service;

import llc.feelingfroggy.finances.repo.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Sends each person's briefs, up to three a day at the times they set (D-20), when {@code finances.digest.scheduled}. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "finances.digest.scheduled", havingValue = "true")
public class DigestScheduler {

    private static final Logger log = LoggerFactory.getLogger(DigestScheduler.class);

    private final BriefService briefs;
    private final SnapshotService snapshots;
    private final AppUserRepository users;

    public DigestScheduler(BriefService briefs, SnapshotService snapshots, AppUserRepository users) {
        this.briefs = briefs;
        this.snapshots = snapshots;
        this.users = users;
    }

    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT90S")
    public void tick() {
        for (var user : users.findAll()) {
            // Housekeeping on the same beat: today's net worth, once, so a trend exists (M9).
            try {
                snapshots.takeIfMissing(user.getId());
            } catch (RuntimeException e) {
                log.warn("net worth snapshot failed: {}", e.getMessage());
            }
            try {
                briefs.due(user.getId()).ifPresent(slot -> {
                    var run = briefs.send(user.getId(), slot);
                    log.info("brief {} for {}: {} item(s), sent={}", slot, run.forDate(), run.items(), run.sent());
                });
            } catch (RuntimeException e) {
                log.warn("brief failed: {}", e.getMessage());
            }
        }
    }
}
