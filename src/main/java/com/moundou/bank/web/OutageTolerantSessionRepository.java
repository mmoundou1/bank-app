package com.moundou.bank.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.session.MapSession;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.transaction.TransactionException;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps signed-in members signed in while the database is down (MB-45, ADR-017; AVL-2).
 *
 * Sessions still live in Postgres (Technical Design D4), so they survive a restart or a
 * redeploy (Auth.Login-4). Every read and write goes there first, and its answer wins. This
 * class also keeps the last known copy of each session in memory, and uses it only when
 * Postgres cannot be reached: a read then returns the copy, and a write updates the copy
 * instead of failing. Without it, Spring Session's filter, which reads the session before
 * any controller and saves it after, failed every request during an outage, so no
 * signed-in member ever saw the offline Home.
 *
 * What it does not do: let anyone sign in during an outage (signing in needs the member's
 * row), or bring back a session Postgres no longer has (expired, or signed out). An outage
 * is a TransactionException (no connection for the transaction) or a DataAccessException
 * (a failed query); any other failure is a bug and is not hidden.
 *
 * The copies live in this process's memory, which relies on a single application instance
 * (CR-19), and are lost on a restart, when the members' rows in Postgres take over again.
 * Specified by OutageTolerantSessionRepositoryTests.
 */
public final class OutageTolerantSessionRepository implements SessionRepository<Session> {

    private static final Logger log = LoggerFactory.getLogger(OutageTolerantSessionRepository.class);

    private final SessionRepository<Session> database;
    private final Map<String, MapSession> lastKnown = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public OutageTolerantSessionRepository(SessionRepository<? extends Session> database) {
        // The sessions it hands out come from the database repository itself (or are this
        // class's copies, which it never passes back to the database), so the cast is safe.
        this.database = (SessionRepository<Session>) database;
    }

    @Override
    public Session createSession() {
        return database.createSession();            // made in memory; no database needed
    }

    @Override
    public void save(Session session) {
        if (session instanceof Copy copy) {
            // Served from memory during an outage: the database repository cannot write it,
            // and its row in Postgres stays as it was.
            if (!copy.originalId.equals(copy.getId())) {
                lastKnown.remove(copy.originalId);  // its id changed, as on signing in
            }
            remember(copy.session);
            return;
        }
        try {
            database.save(session);
        } catch (DataAccessException | TransactionException outage) {
            log.warn("Session store unreachable, session kept in memory: {}", outage.getMessage());
        }
        remember(session);
    }

    @Override
    public Session findById(String id) {
        Session found;
        try {
            found = database.findById(id);
        } catch (DataAccessException | TransactionException outage) {
            MapSession copy = lastKnown.get(id);
            if (copy == null || copy.isExpired()) {
                return null;
            }
            return new Copy(new MapSession(copy));  // a copy of the copy: unsaved changes stay out
        }
        if (found == null) {
            lastKnown.remove(id);                   // expired or signed out: never bring it back
            return null;
        }
        remember(found);
        return found;
    }

    @Override
    public void deleteById(String id) {
        lastKnown.remove(id);
        try {
            database.deleteById(id);
        } catch (DataAccessException | TransactionException outage) {
            // Signing out during an outage: gone from memory now; its row in Postgres stays
            // until it expires, but its cookie has been replaced, so nobody holds it.
            log.warn("Session store unreachable, session {} removed from memory only: {}", id, outage.getMessage());
        }
    }

    private void remember(Session session) {
        lastKnown.put(session.getId(), new MapSession(session));
        lastKnown.values().removeIf(MapSession::isExpired);
    }

    /**
     * A session served from memory during an outage, marked so that save() knows not to hand
     * it to the database repository, which only writes the sessions it made itself.
     */
    private static final class Copy implements Session {
        final MapSession session;
        final String originalId;

        Copy(MapSession session) {
            this.session = session;
            this.originalId = session.getId();
        }

        @Override public String getId() { return session.getId(); }
        @Override public String changeSessionId() { return session.changeSessionId(); }
        @Override public <T> T getAttribute(String name) { return session.getAttribute(name); }
        @Override public java.util.Set<String> getAttributeNames() { return session.getAttributeNames(); }
        @Override public void setAttribute(String name, Object value) { session.setAttribute(name, value); }
        @Override public void removeAttribute(String name) { session.removeAttribute(name); }
        @Override public java.time.Instant getCreationTime() { return session.getCreationTime(); }
        @Override public void setLastAccessedTime(java.time.Instant time) { session.setLastAccessedTime(time); }
        @Override public java.time.Instant getLastAccessedTime() { return session.getLastAccessedTime(); }
        @Override public void setMaxInactiveInterval(java.time.Duration interval) { session.setMaxInactiveInterval(interval); }
        @Override public java.time.Duration getMaxInactiveInterval() { return session.getMaxInactiveInterval(); }
        @Override public boolean isExpired() { return session.isExpired(); }
    }
}
