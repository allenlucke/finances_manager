package llc.feelingfroggy.finances.api;

import java.time.Instant;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * Turns the failures this API actually produces into useful status codes.
 *
 * <p>Deliberately terse about database errors. Constraint names and SQL fragments describe the
 * schema to whoever triggered them, and per docs/SECURITY.md an error message is one of the places
 * account identifiers must never leak. The full cause is logged, not returned.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final org.slf4j.Logger log =
        org.slf4j.LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ProblemDetail onValidationFailure(MethodArgumentNotValidException exception) {
        Map<String, String> fields = exception.getBindingResult().getFieldErrors().stream()
            .collect(Collectors.toMap(
                error -> error.getField(),
                error -> error.getDefaultMessage() == null ? "invalid" : error.getDefaultMessage(),
                (first, second) -> first));

        var problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle("Validation failed");
        problem.setProperty("fields", fields);
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /**
     * A constraint the database refused. Most of these are meaningful business rules rather than
     * bugs — a duplicate dedupe key is a re-import, an exclusion violation is an overlapping
     * target — so 409 is more accurate than 500.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail onConstraintViolation(DataIntegrityViolationException exception) {
        log.warn("Constraint violation", exception);
        var problem = ProblemDetail.forStatus(HttpStatus.CONFLICT);
        problem.setTitle("Conflicts with existing data");
        problem.setDetail("The change violates a data rule. Nothing was saved.");
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /** Two edits to the same row; the @Version column caught the second. */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ProblemDetail onStaleWrite(OptimisticLockingFailureException exception) {
        var problem = ProblemDetail.forStatus(HttpStatus.CONFLICT);
        problem.setTitle("Modified by someone else");
        problem.setDetail("This record changed after you loaded it. Reload and try again.");
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /** A rule of the domain said no, in words meant for the person. Returned verbatim. */
    @ExceptionHandler(DomainRuleViolation.class)
    ProblemDetail onRuleViolation(DomainRuleViolation exception) {
        var problem = ProblemDetail.forStatus(HttpStatus.UNPROCESSABLE_ENTITY);
        problem.setTitle("Not allowed");
        problem.setDetail(exception.getMessage());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /** The same for a list of events, with each refused row apart so a screen can say it beside its line. */
    @ExceptionHandler(llc.feelingfroggy.finances.service.EventsRefused.class)
    ProblemDetail onEventsRefused(llc.feelingfroggy.finances.service.EventsRefused exception) {
        var problem = onRuleViolation(exception);
        problem.setProperty("refused", exception.refused());
        return problem;
    }

    /**
     * A controller's own refusal, carrying the sentence it wrote.
     *
     * <p>Without this, a {@code ResponseStatusException} fell through to Boot's default error
     * body, which omits the reason ({@code server.error.include-message} defaults to never). So
     * "Unknown account", "The file is empty" and the parser's "The columns of this CSV are not ones that can be read here" all
     * reached the browser as a bare status, and the import screen showed its generic fallback for
     * every one of them. The reasons are written for a person and carry nothing sensitive; the
     * first HTTP-level import test is what noticed they were never delivered.
     */
    /**
     * Market data being off is a state the person can change, not a fault — so unlike every other
     * 5xx here it keeps its sentence: it names the variable to set.
     */
    @ExceptionHandler(llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff.class)
    ProblemDetail onMarketDataOff(llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff off) {
        var problem = ProblemDetail.forStatus(HttpStatus.SERVICE_UNAVAILABLE);
        problem.setTitle("Market data is off");
        problem.setDetail(off.getMessage());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /**
     * The Python service, or a vendor behind it, refused or could not be reached. Its sentences
     * are written for a person ("Alpaca refused the API key") and are the only clue to what to
     * fix. Unhandled, this was a bare 500: a manual price refresh failed without a word.
     */
    @ExceptionHandler(llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException.class)
    ProblemDetail onServiceRefusal(llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException refused) {
        log.warn("Refused downstream: {}", refused.getMessage());
        var problem = ProblemDetail.forStatus(HttpStatus.BAD_GATEWAY);
        problem.setTitle("Another service could not do that");
        problem.setDetail(refused.getMessage());
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail onRefusal(ResponseStatusException exception) {
        var problem = ProblemDetail.forStatus(exception.getStatusCode());
        if (exception.getStatusCode().is5xxServerError()) {
            // A 5xx reason is a fault's explanation, not a person's, and the two handlers below
            // keep those out of the body on purpose. Nothing throws one today; this keeps the
            // policy from depending on that staying true.
            log.error("Server fault reported as a status exception", exception);
            problem.setTitle("Something went wrong");
            problem.setDetail("Something went wrong on the server. The cause has been logged.");
        } else {
            problem.setTitle("Not accepted");
            problem.setDetail(exception.getReason());
        }
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }

    /**
     * An {@code IllegalStateException} is a fault, not a refusal.
     *
     * <p>This used to echo its message as a 422, on the assumption that only domain rules threw
     * it. The JDK, Hibernate and Spring throw it for internal faults, and every one of those
     * reached the client as a 422 carrying an internal message — while the handler above was
     * carefully hiding constraint names. The cause is logged; the client gets a sentence with
     * nothing in it.
     *
     * <p>Deliberately this one type and not {@code RuntimeException}: a blanket handler would take
     * Spring MVC's own exceptions away from it — an unreadable request body is a 400 and must stay
     * one. Everything not listed here falls through to Boot's default error handling, which does
     * not include exception messages in responses.
     */
    @ExceptionHandler(IllegalStateException.class)
    ProblemDetail onFault(IllegalStateException exception) {
        log.error("Unhandled fault", exception);
        var problem = ProblemDetail.forStatus(HttpStatus.INTERNAL_SERVER_ERROR);
        problem.setTitle("Something went wrong");
        problem.setDetail("The request could not be completed. Nothing was saved.");
        problem.setProperty("timestamp", Instant.now());
        return problem;
    }
}
