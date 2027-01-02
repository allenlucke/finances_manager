package llc.feelingfroggy.finances.service;

import java.time.Duration;
import java.util.function.Consumer;
import llc.feelingfroggy.finances.repo.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * Runs the record of insider filings (M13l). Exists only when {@code finances.insider-watch.enabled} is true:
 * compose sets it, tests do not, so nothing a test starts can look at the SEC's list.
 *
 * <p>Two threads of its own, because the other timers of this app share one and a price refresh can hold that
 * for minutes. They are not beans, or those timers would take one of them. A look begins
 * {@link #BETWEEN_LOOKS} after the last one ended, so the list is asked for fewer than once in two seconds.
 */
@Component
@ConditionalOnProperty(name = "finances.insider-watch.enabled", havingValue = "true")
public class InsiderWatchScheduler implements DisposableBean {

    static final Duration BETWEEN_LOOKS = Duration.ofMillis(2500);
    private static final Duration BETWEEN_PASSES = Duration.ofSeconds(1);
    private static final Logger log = LoggerFactory.getLogger(InsiderWatchScheduler.class);

    private final InsiderWatchService watch;
    private final AppUserRepository users;
    private final ThreadPoolTaskScheduler looking = thread("insider-look-");
    private final ThreadPoolTaskScheduler working = thread("insider-work-");
    private volatile String said;

    public InsiderWatchScheduler(InsiderWatchService watch, AppUserRepository users) {
        this.watch = watch;
        this.users = users;
    }

    private static ThreadPoolTaskScheduler thread(String name) {
        var one = new ThreadPoolTaskScheduler();
        one.setPoolSize(1);
        one.setThreadNamePrefix(name);
        one.setDaemon(true);
        return one;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        looking.initialize();
        working.initialize();
        looking.scheduleWithFixedDelay(this::look, BETWEEN_LOOKS);
        working.scheduleWithFixedDelay(this::work, BETWEEN_PASSES);
    }

    /** What a look finds is read at once, and not a second later. */
    void look() {
        safely(user -> {
            if (watch.look(user) > 0) {
                working.execute(this::work);
            }
        });
    }

    void work() {
        safely(watch::work);
    }

    /** One that throws is said once, and the next still runs. */
    private void safely(Consumer<Long> what) {
        try {
            if (!watch.awake()) {
                return;
            }
            // One list for the one person this app has (V6). Once for each would ask the SEC twice.
            users.findAll().stream().findFirst().ifPresent(user -> what.accept(user.getId()));
        } catch (RuntimeException e) {
            String words = String.valueOf(e.getMessage());
            if (!words.equals(said)) {
                log.warn("the insider record could not go on: {}", words);
                said = words;
            }
        }
    }

    @Override
    public void destroy() {
        looking.shutdown();
        working.shutdown();
    }
}
