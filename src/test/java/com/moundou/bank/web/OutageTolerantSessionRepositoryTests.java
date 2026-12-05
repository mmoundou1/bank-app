package com.moundou.bank.web;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fast suite. The session store that keeps signed-in members signed in while the database
 * is down (MB-45, ADR-017; AVL-2). Sessions still live in Postgres (Technical Design D4,
 * Auth.Login-4); this keeps a copy of each one in memory, used only when Postgres cannot
 * be reached, so Spring Session's filter never fails a request for want of the database.
 * This is the specification for OutageTolerantSessionRepository.
 *
 * The database is a stand-in: Spring Session's in-memory repository, which a switch makes
 * fail the way JdbcIndexedSessionRepository fails when Postgres is gone (a
 * TransactionException to open its transaction, a DataAccessException for a query).
 */
class OutageTolerantSessionRepositoryTests {

    final Database database = new Database();
    final OutageTolerantSessionRepository sessions = new OutageTolerantSessionRepository(database);

    // ---- the database is up: nothing changes -------------------------------------------

    @Test
    void withTheDatabaseUpEverySessionIsReadAndWrittenThere() {
        Session session = signedIn("Ama");

        assertThat(database.stored).containsKey(session.getId());
        assertThat(sessions.findById(session.getId()).<String>getAttribute("member")).isEqualTo("Ama");
    }

    @Test
    void withTheDatabaseUpItsAnswerWinsOverTheCopy() {
        Session session = signedIn("Ama");
        database.stored.get(session.getId()).setAttribute("member", "Ama M.");   // changed by another instance

        assertThat(sessions.findById(session.getId()).<String>getAttribute("member")).isEqualTo("Ama M.");
    }

    // ---- the database is down: members already signed in stay signed in ----------------

    @Test
    void aSessionSeenBeforeTheOutageIsStillFound() {                            // the offline Home (D1)
        Session session = signedIn("Ama");

        database.down();

        Session found = sessions.findById(session.getId());
        assertThat(found).isNotNull();
        assertThat(found.<String>getAttribute("member")).isEqualTo("Ama");
    }

    @Test
    void savingDuringTheOutageKeepsTheChangeInMemoryWithoutFailing() {
        Session session = signedIn("Ama");
        database.down();

        Session during = sessions.findById(session.getId());
        during.setAttribute("flash", "kept");
        sessions.save(during);

        assertThat(sessions.findById(session.getId()).<String>getAttribute("flash")).isEqualTo("kept");
    }

    @Test
    void aSessionCreatedDuringTheOutageIsKeptForItsNextRequest() {               // oidcLogin in DashboardOfflineIT
        database.down();

        Session created = sessions.createSession();
        created.setAttribute("member", "Ben");
        sessions.save(created);

        assertThat(sessions.findById(created.getId()).<String>getAttribute("member")).isEqualTo("Ben");
    }

    @Test
    void aSessionNeverSeenIsNotFoundDuringTheOutage() {                          // a new browser: sign-in needs the database
        database.down();

        assertThat(sessions.findById("never-seen")).isNull();
    }

    @Test
    void bothKindsOfFailureCountAsTheDatabaseBeingDown() {
        Session session = signedIn("Ama");

        database.downWith(new CannotCreateTransactionException("could not open"));
        assertThat(sessions.findById(session.getId())).isNotNull();

        database.downWith(new CannotGetJdbcConnectionException("refused"));
        assertThat(sessions.findById(session.getId())).isNotNull();
    }

    @Test
    void anyOtherFailureIsNotHidden() {                                          // a bug, not an outage
        Session session = signedIn("Ama");
        database.downWith(new IllegalStateException("a bug"));

        assertThatThrownBy(() -> sessions.findById(session.getId())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sessions.save(session)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aSessionWhoseIdChangesDuringTheOutageIsFoundUnderItsNewIdOnly() {   // session fixation, on signing in
        Session session = signedIn("Ama");
        String oldId = session.getId();
        database.down();

        Session during = sessions.findById(oldId);
        String newId = during.changeSessionId();
        sessions.save(during);

        assertThat(sessions.findById(newId).<String>getAttribute("member")).isEqualTo("Ama");
        assertThat(sessions.findById(oldId)).isNull();
    }

    // ---- the copy never outlives what the database says ---------------------------------

    @Test
    void aSessionTheDatabaseNoLongerHasIsForgottenNotBroughtBackByALaterOutage() {   // expired or deleted there
        Session session = signedIn("Ama");
        database.stored.remove(session.getId());
        assertThat(sessions.findById(session.getId())).isNull();

        database.down();

        assertThat(sessions.findById(session.getId())).isNull();
    }

    @Test
    void signingOutDuringTheOutageEndsTheSessionHereToo() {
        Session session = signedIn("Ama");
        database.down();

        sessions.deleteById(session.getId());

        assertThat(sessions.findById(session.getId())).isNull();
    }

    @Test
    void anExpiredCopyIsNeverServed() {                                          // Auth.Login-6: 30 days
        Session session = signedIn("Ama");
        session.setLastAccessedTime(Instant.now().minus(Duration.ofDays(31)));
        session.setMaxInactiveInterval(Duration.ofDays(30));
        sessions.save(session);
        database.down();

        assertThat(sessions.findById(session.getId())).isNull();
    }

    @Test
    void aCopyThatExpiresDuringTheOutageStopsBeingServed() throws Exception {
        Session session = sessions.createSession();
        session.setMaxInactiveInterval(Duration.ofMillis(300));
        sessions.save(session);
        database.down();
        assertThat(sessions.findById(session.getId())).as("still fresh").isNotNull();

        Thread.sleep(400);

        assertThat(sessions.findById(session.getId())).isNull();
    }

    @Test
    void aSessionChangedButNotSavedDoesNotChangeTheCopy() {
        Session session = signedIn("Ama");
        database.down();

        sessions.findById(session.getId()).setAttribute("member", "someone else");

        assertThat(sessions.findById(session.getId()).<String>getAttribute("member")).isEqualTo("Ama");
    }

    // ---- helpers ------------------------------------------------------------------------

    private Session signedIn(String member) {
        Session session = sessions.createSession();
        session.setAttribute("member", member);
        sessions.save(session);
        return session;
    }

    /** Spring Session's in-memory repository, made to fail on demand like the JDBC one. */
    static final class Database implements SessionRepository<MapSession> {
        final Map<String, Session> stored = new HashMap<>();
        private final MapSessionRepository real = new MapSessionRepository(stored);
        private RuntimeException failure;

        Database() {
            real.setDefaultMaxInactiveInterval(Duration.ofDays(30));
        }

        void down() {
            downWith(new CannotCreateTransactionException("Could not open JDBC Connection for transaction"));
        }

        void downWith(RuntimeException failure) {
            this.failure = failure;
        }

        private void failIfDown() {
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public MapSession createSession() {
            return real.createSession();                // in memory: no database needed, as for JDBC
        }

        @Override
        public void save(MapSession session) {
            failIfDown();
            real.save(session);
        }

        @Override
        public MapSession findById(String id) {
            failIfDown();
            return real.findById(id);
        }

        @Override
        public void deleteById(String id) {
            failIfDown();
            real.deleteById(id);
        }
    }
}
