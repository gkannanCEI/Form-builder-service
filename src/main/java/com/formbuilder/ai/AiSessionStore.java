package com.formbuilder.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Server-side AI conversation sessions (the in-memory <code>sessions</code> Map of the Node app).
 * <p>
 * <b>Stateful:</b> sessions live in a {@link ConcurrentHashMap} inside this single application
 * instance. They are lost on restart and are not shared between instances (the source documents the
 * same limitation: "In production, use Redis or DB"). Sessions are bound to the user that created
 * them; another user can never read or modify them.
 */
@Service
public class AiSessionStore {

    /** Id used when a client omits the session id (JS <code>undefined</code> map key). */
    public static final String MISSING_ID = "undefined";

    public record Message(String role, String content) {
    }

    /** One conversation: owner, message history, phase and (for the form wizard) the outline. */
    public static final class Session {
        private final Long userId;
        private final List<Message> history = new ArrayList<>();
        private volatile String phase;
        private volatile JsonNode outline;

        public Session(Long userId) {
            this.userId = userId;
        }

        public Long getUserId() {
            return userId;
        }

        public String getPhase() {
            return phase;
        }

        public void setPhase(String phase) {
            this.phase = phase;
        }

        public JsonNode getOutline() {
            return outline;
        }

        public void setOutline(JsonNode outline) {
            this.outline = outline;
        }

        public synchronized void add(String role, String content) {
            history.add(new Message(role, content));
        }

        /** Snapshot of the history. */
        public synchronized List<Message> history() {
            return new ArrayList<>(history);
        }

        /** Keeps only the last <code>max</code> messages. */
        public synchronized void trimTo(int max) {
            if (history.size() > max) {
                List<Message> tail = new ArrayList<>(history.subList(history.size() - max, history.size()));
                history.clear();
                history.addAll(tail);
            }
        }
    }

    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    public Session create(String id, Long userId) {
        Session session = new Session(userId);
        sessions.put(id, session);
        return session;
    }

    /** New session id (the <code>Date.now().toString()</code> of the Node app), unique within the store. */
    public String newSessionId() {
        long candidate = System.currentTimeMillis();
        while (sessions.containsKey(String.valueOf(candidate))) {
            candidate++;
        }
        return String.valueOf(candidate);
    }

    public void put(String id, Session session) {
        sessions.put(id, session);
    }

    public Optional<Session> find(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(sessions.get(id));
    }

    /**
     * Returns the session with that id, creating it for the user when absent. A session that belongs
     * to another user is never returned: the caller gets a fresh, unstored session instead.
     */
    public Session getOrCreate(String id, Long userId) {
        String key = id == null ? MISSING_ID : id;
        Session session = sessions.computeIfAbsent(key, k -> new Session(userId));
        if (!session.getUserId().equals(userId)) {
            return new Session(userId);
        }
        return session;
    }

    public void remove(String id) {
        if (id != null) {
            sessions.remove(id);
        }
    }

    public int size() {
        return sessions.size();
    }
}
