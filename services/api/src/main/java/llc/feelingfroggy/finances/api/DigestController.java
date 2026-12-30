package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Reminder;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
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

/** What needs a look, and the reminders that feed it (M8, D-20). */
@RestController
@RequestMapping("/api/v1")
public class DigestController {

    private final DigestService service;
    private final BriefService briefs;
    private final NoticePreferences preferences;
    private final Notifier notifier;
    private final CurrentUser currentUser;

    public DigestController(DigestService service, BriefService briefs, NoticePreferences preferences,
                            Notifier notifier, CurrentUser currentUser) {
        this.briefs = briefs;
        this.preferences = preferences;
        this.notifier = notifier;
        this.service = service;
        this.currentUser = currentUser;
    }

    /** The list the dashboard shows and a brief reads: same code, same words. */
    @GetMapping("/digest/preview")
    public List<DigestService.Item> preview() {
        return service.compose(currentUser.id());
    }

    /** What is still found and was hidden, with who hid it, when and why. */
    @GetMapping("/digest/hidden")
    public List<DigestService.HiddenItem> hidden() {
        return service.hidden(currentUser.id());
    }

    /** "Seen, hide this", or bring it back. Returns what is hidden now. */
    @PutMapping("/digest/hidden")
    public List<DigestService.HiddenItem> setHidden(@Valid @RequestBody Hide request) {
        String by = request.by() == null ? "person" : request.by();
        if (request.hidden()) {
            service.hide(currentUser.id(), request.key(), request.note(), by);
        } else {
            service.bringBack(currentUser.id(), request.key(), by);
        }
        return service.hidden(currentUser.id());
    }

    public record Hide(@NotBlank String key, boolean hidden, String note,
                       @Pattern(regexp = "person|assistant") String by) {
    }

    /** A brief now. It always goes out: somebody asked. */
    @PostMapping("/digest/send")
    public BriefService.Run send() {
        return briefs.send(currentUser.id(), null);
    }

    @GetMapping("/digest/runs")
    public List<BriefService.Run> runs(@RequestParam(defaultValue = "20") int size) {
        return briefs.runs(currentUser.id(), size);
    }

    @GetMapping("/digest/settings")
    public SettingsView settings() {
        return view(preferences.of(currentUser.id()));
    }

    @PutMapping("/digest/settings")
    public SettingsView saveSettings(@RequestBody Settings s) {
        var current = preferences.of(currentUser.id());
        return view(preferences.save(currentUser.id(), new NoticePreferences.Preferences(
            s.digestEnabled() == null ? current.digestEnabled() : s.digestEnabled(),
            changed(current.briefs(), s.briefs()),
            s.staleAfterDays() == null ? current.staleAfterDays() : s.staleAfterDays(),
            s.draftWaitHours() == null ? current.draftWaitHours() : s.draftWaitHours(),
            s.quietWhenEmpty() == null ? current.quietWhenEmpty() : s.quietWhenEmpty(),
            s.alertCap() == null ? current.alertCap() : s.alertCap())));
    }

    /** The three as they are, with what was said about any of them put in. */
    private static List<NoticePreferences.Slot> changed(List<NoticePreferences.Slot> current, List<Brief> said) {
        if (said == null) {
            return current;
        }
        if (said.stream().anyMatch(b -> b.slot() < 1 || b.slot() > NoticePreferences.BRIEFS)) {
            throw new DomainRuleViolation("There are three briefs, numbered 1 to 3");
        }
        return current.stream().map(c -> said.stream().filter(b -> b.slot() == c.slot()).findFirst()
            .map(b -> new NoticePreferences.Slot(c.slot(), b.at() == null ? c.at() : b.at(),
                b.on() == null ? c.on() : b.on()))
            .orElse(c)).toList();
    }

    private SettingsView view(NoticePreferences.Preferences p) {
        return new SettingsView(p.digestEnabled(), p.briefs(), p.staleAfterDays(), p.draftWaitHours(),
            p.quietWhenEmpty(), p.alertCap(), notifier.configured(), notifier.channels());
    }

    @GetMapping("/reminders")
    public List<ReminderView> reminders() {
        return service.reminders(currentUser.id()).stream().map(ReminderView::of).toList();
    }

    @PostMapping("/reminders")
    @ResponseStatus(HttpStatus.CREATED)
    public ReminderView add(@Valid @RequestBody NewReminder r) {
        return ReminderView.of(service.addReminder(currentUser.id(), r.title(), r.notes(), r.dueOn(),
            r.cadence(), r.leadDays(), r.amount()));
    }

    @PutMapping("/reminders/{id}")
    public ReminderView update(@PathVariable Long id, @RequestBody EditReminder r) {
        return ReminderView.of(service.updateReminder(currentUser.id(), id, null, r.title(), r.notes(),
            r.dueOn(), r.cadence(), r.leadDays(), r.amount(), r.active()));
    }

    @PostMapping("/reminders/{id}/done")
    public ReminderView done(@PathVariable Long id) {
        return ReminderView.of(service.completeReminder(currentUser.id(), id));
    }

    /** "Remind me tomorrow". The due date does not move. */
    @PostMapping("/reminders/{id}/snooze")
    public ReminderView snooze(@PathVariable Long id) {
        return ReminderView.of(service.snoozeReminder(currentUser.id(), id));
    }

    @DeleteMapping("/reminders/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        service.deleteReminder(currentUser.id(), id);
    }

    public record Settings(Boolean digestEnabled, List<Brief> briefs, Integer staleAfterDays,
                           Integer draftWaitHours, Boolean quietWhenEmpty, Integer alertCap) {
    }

    /** What to change about one of the three. What is left out stays. */
    public record Brief(int slot, LocalTime at, Boolean on) {
    }

    /**
     * @param notifierConfigured whether a push has anywhere to go. Not a preference: it is how the
     *     app was started, and a screen that offers to send to a phone has to know it first.
     * @param channels every channel by name and whether it is set up. Never an address.
     */
    public record SettingsView(boolean digestEnabled, List<NoticePreferences.Slot> briefs, int staleAfterDays,
                               int draftWaitHours, boolean quietWhenEmpty, int alertCap, boolean notifierConfigured,
                               List<Notifier.ChannelState> channels) {
    }

    public record NewReminder(@NotBlank @Size(max = 120) String title, @Size(max = 2000) String notes,
                              @NotNull LocalDate dueOn, String cadence, Integer leadDays, BigDecimal amount) {
    }

    public record EditReminder(String title, String notes, LocalDate dueOn, String cadence, Integer leadDays,
                               BigDecimal amount, Boolean active) {
    }

    public record ReminderView(Long id, String title, String notes, LocalDate dueOn, String cadence, int leadDays,
                               BigDecimal amount, boolean active, LocalDate lastDoneOn, LocalDate snoozedUntil) {
        static ReminderView of(Reminder r) {
            return new ReminderView(r.getId(), r.getTitle(), r.getNotes(), r.getDueOn(), r.getCadence(),
                r.getLeadDays(), r.getAmount(), r.isActive(), r.getLastDoneOn(), r.getSnoozedUntil());
        }
    }
}
