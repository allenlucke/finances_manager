package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import llc.feelingfroggy.finances.service.BriefFeedService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The Briefs page, the count beside its name, and what has been read (D-20). */
@RestController
@RequestMapping("/api/v1/briefs")
public class BriefFeedController {

    private final BriefFeedService feed;
    private final CurrentUser currentUser;

    public BriefFeedController(BriefFeedService feed, CurrentUser currentUser) {
        this.feed = feed;
        this.currentUser = currentUser;
    }

    /** @param before the key of the last one already shown, for the ones older than it */
    @GetMapping
    public BriefFeedService.Feed feed(@RequestParam(required = false) String before,
                                      @RequestParam(defaultValue = "30") int size) {
        if (before != null) {
            known(before);
        }
        return feed.feed(currentUser.id(), before, size);
    }

    @GetMapping("/unread")
    public BriefFeedService.Unread unread() {
        return feed.unread(currentUser.id());
    }

    /** It was opened. Answers with what is still unread. */
    @PutMapping("/{key}/read")
    public BriefFeedService.Unread read(@PathVariable String key) {
        known(key);
        feed.read(currentUser.id(), key);
        return feed.unread(currentUser.id());
    }

    /** "Mark all read": all of them up to the newest one that was on the screen. */
    @PostMapping("/read-through")
    public BriefFeedService.Unread readThrough(@Valid @RequestBody Through request) {
        known(request.key());
        feed.readThrough(currentUser.id(), request.key());
        return feed.unread(currentUser.id());
    }

    public record Through(@NotBlank String key) {
    }

    private void known(String key) {
        if (!feed.exists(currentUser.id(), key)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such brief or notification.");
        }
    }
}
