package llc.feelingfroggy.finances.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import llc.feelingfroggy.finances.domain.AppUser;
import llc.feelingfroggy.finances.repo.AppUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("The timers of the insider record")
class InsiderWatchSchedulerTest {

    private final InsiderWatchService watch = mock(InsiderWatchService.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final InsiderWatchScheduler scheduler = new InsiderWatchScheduler(watch, users);

    @BeforeEach
    void one() {
        var user = mock(AppUser.class);
        when(user.getId()).thenReturn(1L);
        when(users.findAll()).thenReturn(List.of(user));
        when(watch.awake()).thenReturn(true);
    }

    @Test
    @DisplayName("a look that throws does not stop the next one")
    void goesOn() {
        when(watch.look(1L)).thenThrow(new IllegalStateException("the database is away")).thenReturn(0);
        assertThatCode(scheduler::look).doesNotThrowAnyException();
        scheduler.look();
        verify(watch, times(2)).look(1L);
    }

    @Test
    @DisplayName("out of hours not even the database is asked")
    void asleep() {
        when(watch.awake()).thenReturn(false);
        scheduler.look();
        scheduler.work();
        verify(users, never()).findAll();
        verify(watch, never()).look(any());
        verify(watch, never()).work(any());
    }

    @Test
    @DisplayName("it stops cleanly, started or not")
    void stops() {
        assertThatCode(scheduler::destroy).doesNotThrowAnyException();
        when(watch.awake()).thenReturn(false);
        scheduler.start();
        assertThatCode(scheduler::destroy).doesNotThrowAnyException();
    }
}
