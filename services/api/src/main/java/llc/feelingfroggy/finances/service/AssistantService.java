package llc.feelingfroggy.finances.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import llc.feelingfroggy.finances.ai.AssistantClient;
import llc.feelingfroggy.finances.ai.AssistantClient.AssistantUnavailable;
import llc.feelingfroggy.finances.config.AssistantProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Passes a question to the assistant and its answer back, and keeps both (D-27).
 *
 * <p>This knows nothing about what the assistant may do. That is decided in the bridge, which hands
 * Claude Code only tools that read.
 */
@Service
public class AssistantService {

    private static final Logger log = LoggerFactory.getLogger(AssistantService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CONTEXT_LIMIT = 4000;
    private static final Duration STOPPING = Duration.ofSeconds(5);

    private final AssistantClient client;
    private final AssistantConversations conversations;
    private final AssistantProperties properties;
    private final Clock clock;
    /** When each person's questions of the last hour were asked. In memory: it stops a loop, not a person. */
    private final Map<Long, Deque<Instant>> asked = new HashMap<>();
    /** Conversations with an answer under way. */
    private final Set<Long> answering = new HashSet<>();

    public AssistantService(AssistantClient client, AssistantConversations conversations,
                            AssistantProperties properties, Clock clock) {
        this.client = client;
        this.conversations = conversations;
        this.properties = properties;
        this.clock = clock;
    }

    /** Where the events go. Throws {@link NobodyListening} when the browser has gone. */
    @FunctionalInterface
    public interface Listener {
        void on(Map<String, Object> event);
    }

    /** The person pressed Stop, or closed the page. */
    public static class NobodyListening extends RuntimeException {
        public NobodyListening(Throwable cause) {
            super(cause);
        }
    }

    /**
     * Refuses by throwing, before anything is written. After that every outcome is an event, and a row.
     */
    public void ask(Long userId, Long conversationId, String message, Map<String, Object> context,
                    Listener listener) {
        if (conversationId != null && conversations.find(userId, conversationId).isEmpty()) {
            throw unknown();
        }
        String contextJson = context == null || context.isEmpty() ? null : JSON.writeValueAsString(context);
        if (contextJson != null && contextJson.length() > CONTEXT_LIMIT) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "There is too much on the screen to send with the question.");
        }
        if (conversationId == null) {
            admit(userId);
            answer(userId, conversations.begin(userId, null, message, contextJson), message, context, listener);
            return;
        }
        take(conversationId);
        try {
            admit(userId);
            answer(userId, conversations.begin(userId, conversationId, message, contextJson), message, context,
                listener);
        } finally {
            release(conversationId);
        }
    }

    private void answer(Long userId, AssistantConversations.Place place, String message,
                        Map<String, Object> context, Listener listener) {
        var answer = new Answer(userId, place.conversationId(), listener);
        try {
            listener.on(Map.of("type", "started", "conversationId", place.conversationId()));
            client.ask(place.bridgeId(), message, context, answer::on);
            answer.finish("answered", null);
        } catch (AssistantUnavailable e) {
            answer.finish("failed", e.getMessage());
            tell(listener, Map.of("type", "error", "message", e.getMessage()));
            return;
        } catch (NobodyListening e) {
            answer.finish("stopped", null);
            return;
        } catch (RuntimeException e) {
            log.error("An answer from the assistant could not be handled", e);
            answer.finish("failed", AssistantClient.CUT_OFF);
            tell(listener, Map.of("type", "error", "message", AssistantClient.CUT_OFF));
            return;
        }
        tell(listener, Map.of("type", "done", "conversationId", place.conversationId(), "tools", answer.tools));
    }

    public List<AssistantConversations.Conversation> list(Long userId) {
        return conversations.list(userId);
    }

    public Thread thread(Long userId, Long id) {
        var conversation = conversations.find(userId, id).orElseThrow(AssistantService::unknown);
        return new Thread(conversation.id(), conversation.title(), conversations.messages(userId, id));
    }

    public void delete(Long userId, Long id) {
        if (!conversations.delete(userId, id)) {
            throw unknown();
        }
    }

    public record Thread(Long id, String title, List<AssistantConversations.Message> messages) {
    }

    /** The record is already written, so a browser that left just now changes nothing. */
    private static void tell(Listener listener, Map<String, Object> event) {
        try {
            listener.on(event);
        } catch (NobodyListening gone) {
            log.debug("Nobody was there for the end of an answer");
        }
    }

    private static ResponseStatusException unknown() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such conversation.");
    }

    /**
     * One answer at a time in a conversation. Waits a little first: somebody who presses Stop and asks
     * again at once is ahead of the last answer finding out that it was stopped.
     */
    private synchronized void take(Long conversationId) {
        long until = System.nanoTime() + STOPPING.toNanos();
        while (answering.contains(conversationId)) {
            long left = Duration.ofNanos(until - System.nanoTime()).toMillis();
            try {
                if (left > 0) {
                    wait(left);
                    continue;
                }
            } catch (InterruptedException e) {
                java.lang.Thread.currentThread().interrupt();
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This conversation is still answering the last question. Wait for it, or stop it first.");
        }
        answering.add(conversationId);
    }

    private synchronized void release(Long conversationId) {
        answering.remove(conversationId);
        notifyAll();
    }

    private synchronized void admit(Long userId) {
        Instant now = clock.instant();
        var recent = asked.computeIfAbsent(userId, id -> new ArrayDeque<>());
        while (!recent.isEmpty() && !recent.peek().isAfter(now.minus(Duration.ofHours(1)))) {
            recent.poll();
        }
        if (recent.size() >= properties.hourlyCap()) {
            long minutes = Duration.between(now, recent.peek().plus(Duration.ofHours(1))).toMinutes() + 1;
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "That is " + properties.hourlyCap()
                + " questions in an hour, which is the most the app will send. You can ask again in "
                + minutes + (minutes == 1 ? " minute." : " minutes."));
        }
        recent.add(now);
    }

    /** One answer as it arrives: passed on, and gathered up to be kept. */
    private final class Answer {
        private final Long userId;
        private final Long conversationId;
        private final Listener listener;
        private final StringBuilder text = new StringBuilder();
        private final List<String> tools = new ArrayList<>();

        private Answer(Long userId, Long conversationId, Listener listener) {
            this.userId = userId;
            this.conversationId = conversationId;
            this.listener = listener;
        }

        private void on(JsonNode event) {
            String type = event.path("type").asString("");
            String said = event.path("text").asString("");
            switch (type) {
                case "started" ->
                    conversations.resumable(userId, conversationId, event.path("conversation_id").asString());
                case "status" -> {
                    String tool = event.path("tool").asString("");
                    if (!tool.isEmpty() && !tools.contains(tool)) {
                        tools.add(tool);
                    }
                    listener.on(Map.of("type", type, "text", said));
                }
                case "text" -> {
                    text.append(said);
                    listener.on(Map.of("type", type, "text", said));
                }
                // Passed on because writing to the browser is the only way to learn that it has gone.
                case "ping" -> listener.on(Map.of("type", type));
                default -> {
                    // "done" ends the call, and nothing else is known.
                }
            }
        }

        private void finish(String outcome, String error) {
            conversations.finish(userId, conversationId, text.toString(), tools, outcome, error);
        }
    }
}
