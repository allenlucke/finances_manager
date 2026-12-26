package llc.feelingfroggy.finances.api;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AssistantClient;
import llc.feelingfroggy.finances.service.AssistantConversations;
import llc.feelingfroggy.finances.service.AssistantService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** Asking the assistant from inside the app, and what was asked before (D-27). */
@RestController
@RequestMapping("/api/v1/assistant")
public class AssistantController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AssistantService service;
    private final AssistantClient client;
    private final CurrentUser currentUser;

    public AssistantController(AssistantService service, AssistantClient client, CurrentUser currentUser) {
        this.service = service;
        this.client = client;
        this.currentUser = currentUser;
    }

    public record Ask(Long conversationId, @NotBlank(message = "Type a question first.")
                      @Size(max = 4000, message = "A question can be 4,000 characters at most.") String message,
                      Map<String, Object> context) {
    }

    @GetMapping("/status")
    public AssistantClient.Status status() {
        return client.status();
    }

    /**
     * Answers with one JSON object a line, as they happen: started, status, text and ping, then done or
     * error. A refusal (no such conversation, too many this hour) is an ordinary error status instead.
     *
     * <p>Written on the request's own thread. There is one person, and it leaves the security context, the
     * session and the order of events exactly as they are for every other request.
     */
    @PostMapping("/ask")
    public void ask(@Valid @RequestBody Ask request, HttpServletResponse response) {
        service.ask(currentUser.id(), request.conversationId(), request.message().strip(), request.context(),
            event -> write(response, event));
    }

    private static void write(HttpServletResponse response, Map<String, Object> event) {
        try {
            if (!response.isCommitted()) {
                response.setContentType("application/x-ndjson");
                response.setHeader("Cache-Control", "no-store");
                // nginx holds a response back until it has a buffer's worth, unless told not to.
                response.setHeader("X-Accel-Buffering", "no");
            }
            var out = response.getOutputStream();
            out.write((JSON.writeValueAsString(event) + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException gone) {
            throw new AssistantService.NobodyListening(gone);
        }
    }

    @GetMapping("/conversations")
    public List<AssistantConversations.Conversation> conversations() {
        return service.list(currentUser.id());
    }

    @GetMapping("/conversations/{id}")
    public AssistantService.Thread conversation(@PathVariable Long id) {
        return service.thread(currentUser.id(), id);
    }

    @DeleteMapping("/conversations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        service.delete(currentUser.id(), id);
    }
}
