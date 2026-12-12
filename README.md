# Moundou's Bank

A private financial ledger for the Moundou family. It records money already
exchanged between members; it holds no funds, moves no money, and connects to
no payment network.

**Release 1.0** - Java 21, Spring Boot 3, server-rendered with Thymeleaf and htmx,
Postgres on Neon, deployed as a container on Render.

## Requirements and decisions

The specification is baselined. Changes go through the process in SRS section 1.5
rather than being edited in directly.

| Document | Purpose |
|---|---|
| [Start here](https://moundou.atlassian.net/wiki/spaces/SD/pages/1540098) | The space home: reading paths, and how the documentation is organised. |
| [Software Requirements Specification](https://moundou.atlassian.net/wiki/spaces/SD/pages/2457607) | Baselined requirements. |
| [Architecture Decision Log](https://moundou.atlassian.net/wiki/spaces/SD/pages/2818069) | Why the stack looks like this, and what each choice cost. |
| [Requirements Traceability Matrix](https://moundou.atlassian.net/wiki/spaces/SD/pages/2228228) | Requirement to feature to Jira, both directions. |
| [Test Derivation and Validation](https://moundou.atlassian.net/wiki/spaces/SD/pages/2883588) | The tests the requirements need, derived before any code. |
| System reference: [Architecture overview](https://moundou.atlassian.net/wiki/spaces/SD/pages/29982730), [Data model & ledger rules](https://moundou.atlassian.net/wiki/spaces/SD/pages/30572545), [Conventions & patterns](https://moundou.atlassian.net/wiki/spaces/SD/pages/30244868), [Screen map](https://moundou.atlassian.net/wiki/spaces/SD/pages/30212115), [Runtime & deployment](https://moundou.atlassian.net/wiki/spaces/SD/pages/30408736), [Testing guide](https://moundou.atlassian.net/wiki/spaces/SD/pages/30212133) | How the whole app works now. One page per feature sits in the Features folder. |
| [Vision and Scope](https://moundou.atlassian.net/wiki/spaces/SD/pages/1572865) | Business problem, objectives, risks. |

Backlog: Jira project **MB**.

**New to the code?** Read [ARCHITECTURE.md](ARCHITECTURE.md) first: it maps packages,
screens and stories to the code, and shows how to go from a requirement ID to the
line that enforces it.

## Running locally

The app needs a Postgres database (`DATABASE_URL`, with `SPRING_DATASOURCE_USERNAME`
and `SPRING_DATASOURCE_PASSWORD`), and Google credentials to sign in
(`GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`). Locally, also set
`BASE_URL=http://localhost:8080`. Email is sent only when `BREVO_API_KEY` is set.
Every variable, and where each is set in production, is on
[Runtime & deployment](https://moundou.atlassian.net/wiki/spaces/SD/pages/30408736).

    mvn spring-boot:run          # starts on :8080
    curl localhost:8080/healthz  # never touches the database

## Tests

    mvn test                             # fast suite, no containers
    mvn verify -DskipUnitTests=true      # slow suite, needs a container runtime

The split is not tidiness. A suite slow enough to skip is a suite that gets skipped,
and the slow suite holds the tests that guard the ledger: real Postgres, concurrent
approvals, a database that stops mid-request (ADR-009), and the zero-sum property
test (T-Int-7a). CI runs both on every pull request and every push to `main`.

No container runtime? Point the slow suite at any Postgres 16 you can throw away.
The database it names is wiped on every run:

    IT_DATABASE_URL='jdbc:postgresql://localhost:5432/bank_it?user=bank' \
      mvn verify -DskipUnitTests=true

`AtomicTransactionIT` and `DashboardOfflineIT` start their own container, so they
need Docker either way. More in the
[Testing guide](https://moundou.atlassian.net/wiki/spaces/SD/pages/30212133).

## Database

The schema lives in Flyway migrations in `src/main/resources/db/migration` and is
applied when the application starts (ADR-015). A migration is never edited once
merged; a change is always a new file. Data access is plain SQL through
`JdbcClient`, with no JPA.

If the database cannot be reached at startup, the application logs an error and
starts anyway, so it can serve its degraded mode (AVL-2); migrations then run at
the next startup that reaches the database. A migration that fails on a reachable
database still stops startup (`StartupMigration`).

## Deployment

Built from the `Dockerfile` and deployed to Render after a push to `main`, once
both CI suites have passed (Render's Auto-Deploy is set to *After CI Checks Pass*;
the image build skips the tests, so CI is the only gate). Render has no native
Java runtime, which is why this is a container.

The JVM flags in the Dockerfile are load-bearing: the free tier caps at 512 MB,
and `MaxRAMPercentage` reads the container limit rather than the host's memory.

## Conventions

- Money is **integer minor units**. No float or decimal in the money path (CON-5).
- Money is stored in the **transaction's own currency** (USD, XAF, EUR) and never
  converted. XAF has no minor unit (ADR-013).
- `transaction_date` is a **calendar date**, never a timestamp (ADR-012).
- Dates are defaulted and validated in the **initiating member's time zone**, never
  the server's (CON-8, ADR-012). Timestamps are stored in UTC.
- Approved ledger rows are **never updated or deleted**. Corrections are new
  compensating entries (ADR-003).
- A repayment is approved only while **holding a lock on its loan**, loan first,
  then the repayment (INT-5, `TransactionRepository`). There is deliberately no
  unique constraint on `settles_transaction_id`.
- **No user-facing text in templates or code.** Everything a member reads comes
  from `messages.properties` via `#{key}` (ADR-014, I18N-1). The build fails on a
  literal string or a missing key (`TemplateTextTests`). Release 1.0 is English
  only; the browser's language is deliberately ignored.
- Layout **scales with text size**: `rem`/`em` units, no fixed heights on text,
  nothing that blocks zoom (USE-4, ADR-014).
