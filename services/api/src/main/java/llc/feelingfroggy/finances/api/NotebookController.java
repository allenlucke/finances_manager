package llc.feelingfroggy.finances.api;

import java.util.List;
import java.util.Set;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.NotebookService;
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

/** The notebook of ideas, and why each purchase was made (V52, D-19). Nothing here makes an order. */
@RestController
@RequestMapping("/api/v1/notebook")
public class NotebookController {

    private static final Set<String> STATES = Set.of("open", "passed", "withdrawn");

    private final NotebookService notebook;
    private final JournalService journal;
    private final CurrentUser currentUser;

    public NotebookController(NotebookService notebook, JournalService journal, CurrentUser currentUser) {
        this.notebook = notebook;
        this.journal = journal;
        this.currentUser = currentUser;
    }

    /** Every idea, newest first, or only those that are open, passed or withdrawn. */
    @GetMapping("/ideas")
    public List<NotebookService.Idea> ideas(@RequestParam(required = false) String state) {
        if (state != null && !STATES.contains(state)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "The state is open, passed or withdrawn.");
        }
        return notebook.all(currentUser.id(), state);
    }

    @GetMapping("/ideas/{id}")
    public NotebookService.Idea idea(@PathVariable Long id) {
        return notebook.one(currentUser.id(), id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such idea."));
    }

    @PostMapping("/ideas")
    @ResponseStatus(HttpStatus.CREATED)
    public NotebookService.Idea add(@RequestBody NotebookService.NewIdea idea) {
        return notebook.add(currentUser.id(), idea);
    }

    @PostMapping("/ideas/{id}/replies")
    @ResponseStatus(HttpStatus.CREATED)
    public NotebookService.Idea reply(@PathVariable Long id, @RequestBody Said said) {
        return notebook.reply(currentUser.id(), id, said.author(), said.kind(), said.text());
    }

    /** It stays where it is, marked, and is still scored. */
    @PostMapping("/ideas/{id}/withdraw")
    public NotebookService.Idea withdraw(@PathVariable Long id) {
        return notebook.withdraw(currentUser.id(), id);
    }

    /** The order that came of it, or that nothing did. An order is linked here and never made. */
    @PutMapping("/ideas/{id}/acted")
    public NotebookService.Idea acted(@PathVariable Long id, @RequestBody Acted acted) {
        return acted.orderId() == null ? notebook.notActedOn(currentUser.id(), id, acted.why())
            : notebook.actedOn(currentUser.id(), id, acted.orderId());
    }

    @GetMapping("/record")
    public List<NotebookService.AuthorRecord> record() {
        return notebook.record(currentUser.id());
    }

    @GetMapping("/purchases")
    public JournalService.Waiting purchases() {
        return journal.waiting(currentUser.id());
    }

    @PostMapping("/purchases/{key}/reason")
    @ResponseStatus(HttpStatus.CREATED)
    public NotebookService.Idea reason(@PathVariable String key, @RequestBody Why why) {
        return journal.reason(currentUser.id(), key, why.why(), why.horizon(), why.sureness());
    }

    @PostMapping("/purchases/{key}/no-reason")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void noReason(@PathVariable String key) {
        journal.noReason(currentUser.id(), key);
    }

    @DeleteMapping("/purchases/{key}/no-reason")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void askAgain(@PathVariable String key) {
        journal.askAgain(currentUser.id(), key);
    }

    public record Said(String author, String kind, String text) {
    }

    /** @param orderId an order that exists, or null for "not acted on", with {@code why} if there is a reason */
    public record Acted(Long orderId, String why) {
    }

    public record Why(String why, String horizon, String sureness) {
    }
}
