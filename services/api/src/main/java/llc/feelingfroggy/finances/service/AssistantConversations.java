package llc.feelingfroggy.finances.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * What was asked and what was said (D-27).
 *
 * <p>Every write is its own transaction. An answer takes minutes and can fail anywhere in them, and the
 * record of that has to outlive the failure (see {@link ImportBatchRecorder}).
 */
@Component
public class AssistantConversations {

    private static final int TITLE_LIMIT = 80;
    private static final int LISTED = 50;

    public record Conversation(Long id, String title, Instant createdAt, Instant updatedAt) {
    }

    /** {@code outcome} is null on the person's own messages; otherwise answered, failed or stopped. */
    public record Message(Long id, String role, String text, List<String> tools, String outcome, String error,
                          Instant createdAt) {
    }

    /** A conversation a question is about to join. {@code bridgeId} null means nothing to go back to. */
    public record Place(Long conversationId, String bridgeId) {
    }

    private final JdbcTemplate jdbc;

    public AssistantConversations(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Conversation> list(Long userId) {
        return jdbc.query("""
            SELECT id, title, created_at, updated_at FROM assistant_conversation
            WHERE user_id = ? ORDER BY updated_at DESC, id DESC LIMIT ?
            """, (rs, row) -> conversation(rs), userId, LISTED);
    }

    public Optional<Conversation> find(Long userId, Long id) {
        return jdbc.query("""
            SELECT id, title, created_at, updated_at FROM assistant_conversation WHERE user_id = ? AND id = ?
            """, (rs, row) -> conversation(rs), userId, id).stream().findFirst();
    }

    public List<Message> messages(Long userId, Long conversationId) {
        return jdbc.query("""
            SELECT id, role, text, tools, outcome, error, created_at FROM assistant_message
            WHERE user_id = ? AND conversation_id = ? ORDER BY id
            """,
            (rs, row) -> new Message(rs.getLong("id"), rs.getString("role"), rs.getString("text"),
                List.of((String[]) rs.getArray("tools").getArray()), rs.getString("outcome"),
                rs.getString("error"), instant(rs, "created_at")),
            userId, conversationId);
    }

    /** Keeps the question before it is asked, in a new conversation when {@code conversationId} is null. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Place begin(Long userId, Long conversationId, String text, String contextJson) {
        Long id = conversationId != null ? conversationId : jdbc.queryForObject(
            "INSERT INTO assistant_conversation (user_id, title) VALUES (?, ?) RETURNING id",
            Long.class, userId, title(text));
        jdbc.update("""
            INSERT INTO assistant_message (conversation_id, user_id, role, text, context)
            VALUES (?, ?, 'person', ?, ?::jsonb)
            """, id, userId, text, contextJson);
        touch(userId, id);
        return new Place(id, jdbc.queryForObject(
            "SELECT bridge_id::text FROM assistant_conversation WHERE user_id = ? AND id = ?",
            String.class, userId, id));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void resumable(Long userId, Long conversationId, String bridgeId) {
        jdbc.update("UPDATE assistant_conversation SET bridge_id = ?::uuid WHERE user_id = ? AND id = ?",
            bridgeId, userId, conversationId);
    }

    /** Selects from the conversation, so an answer to one deleted meanwhile is dropped and not an error. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finish(Long userId, Long conversationId, String text, List<String> tools, String outcome,
                       String error) {
        jdbc.update("""
            INSERT INTO assistant_message (conversation_id, user_id, role, text, tools, outcome, error)
            SELECT id, user_id, 'assistant', ?, string_to_array(?, ','), ?, ?
            FROM assistant_conversation WHERE user_id = ? AND id = ?
            """, text, String.join(",", tools), outcome, error, userId, conversationId);
        touch(userId, conversationId);
    }

    /** Whether there was one to delete. */
    @Transactional
    public boolean delete(Long userId, Long id) {
        return jdbc.update("DELETE FROM assistant_conversation WHERE user_id = ? AND id = ?", userId, id) > 0;
    }

    private void touch(Long userId, Long id) {
        jdbc.update("UPDATE assistant_conversation SET updated_at = now() WHERE user_id = ? AND id = ?", userId, id);
    }

    private static String title(String text) {
        String line = text.strip().replaceAll("\\s+", " ");
        return line.length() <= TITLE_LIMIT ? line : line.substring(0, TITLE_LIMIT - 1).strip() + "…";
    }

    private static Conversation conversation(ResultSet rs) throws SQLException {
        return new Conversation(rs.getLong("id"), rs.getString("title"), instant(rs, "created_at"),
            instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }
}
