package com.mikhail.portfolio.broker;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** A pending intent is deliberately local to its issuing session and invalid after logout/restart. */
final class BrokerSessions {
    static final String KEY = BrokerSessions.class.getName();
    private static final ConcurrentHashMap<UUID, Binding> SESSIONS = new ConcurrentHashMap<>();
    private BrokerSessions() {}

    static UUID bind(HttpServletRequest request, long owner) {
        var session = request.getSession(false);
        if (session == null) throw new IllegalStateException("Expected an authenticated session");
        synchronized (session) {
            if (session.getAttribute(KEY) instanceof Binding binding && binding.owner() == owner) return binding.ref();
            var bound = new Binding(UUID.randomUUID(), owner, session);
            session.setAttribute(KEY, bound);
            return bound.ref();
        }
    }

    static boolean active(UUID ref, long owner) {
        var bound = SESSIONS.get(ref);
        if (bound == null || bound.owner() != owner) return false;
        try {
            var session = bound.session();
            int inactive = session.getMaxInactiveInterval();
            return session.getAttribute(KEY) == bound && (inactive <= 0 || Instant.now().isBefore(
                    Instant.ofEpochMilli(session.getLastAccessedTime()).plusSeconds(inactive)));
        } catch (IllegalStateException invalidated) { return false; }
    }

    record Binding(UUID ref, long owner, HttpSession session) implements HttpSessionBindingListener {
        @Override public void valueBound(HttpSessionBindingEvent event) { SESSIONS.put(ref, this); }
        @Override public void valueUnbound(HttpSessionBindingEvent event) { SESSIONS.remove(ref, this); }
        @Override public String toString() { return "BrokerSessionBinding"; }
    }
}
