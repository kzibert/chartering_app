# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Git workflow

**`main` is the source of truth.** `render` is a deployment branch and is only ever updated
by merging `main` into it — never commit to `render` directly, and never merge a feature
branch into it.

Each new feature goes on its own `feature/<feature_name>` branch. When development is done,
open a PR into `main`.

What the user's words mean:

| They say | Do this |
|---|---|
| "push" | Push the current working branch. Nothing else. |
| "push and merge into main" | Merge into `main` directly, no PR. |
| "deploy to render" | Merge `main` into `render`. |

Pushing `render` triggers a Render deploy, so treat it as an outward-facing action.
`render.yaml` pins no `branch:` — which branch each service tracks is set in the Render
dashboard.

The same merge is a button: Actions › **Deploy to Render** › Run workflow
(`.github/workflows/deploy-render.yml`), which works from the GitHub app on a phone. It runs only
for the owner and only from `main`, never force-pushes, and refuses a deploy whose `render.yaml`
changed unless its box is ticked, for the reason in the next paragraph.

**A deploy that carries a changed `render.yaml` re-syncs the blueprint, and every key the
file pins a `value:` for is re-asserted over whatever the dashboard holds.** It is not a
default that a dashboard edit overrides; it is an assertion, reapplied. This has already
cost one outage — `MAIL_ENABLED` had been switched on by hand months earlier and a commit
touching an unrelated key in the same file turned sending back off, with the mailbox still
syncing (that is IMAP, and a different switch) so that nothing looked wrong until somebody
tried to answer a broker. Keys the file does not mention are left alone, which is why the
credentials survived. So: a value that is a fact about the repository (`ANALYSIS_ENABLED`,
`SMTP_BLOCKED`) is pinned deliberately; a value that is a fact about one deployment
gets `sync: false`, which names the key and leaves the dashboard owning it.

## Commands

```bash
# whole stack (api + ui), the normal way to run it
docker compose up -d --build
docker compose up -d --force-recreate api    # after changing .env only

# api alone: needs JDK 21 + Postgres on localhost:5433 (the sibling chartering-db project)
cd api && AUTH_PASSWORD=dev JWT_SECRET=a-development-signing-key-32-chars-long mvn spring-boot:run
mvn -q compile -DskipTests                   # compile check
mvn test                                     # all tests
mvn test -Dtest=AuthServiceTest              # one test class
mvn test -Dtest=AuthServiceTest#methodName   # one test method
cd ../chartering-ml && make serve-embed     # optional: retrieval's embedding server, :8092

# ui: needs Node 20. Vite proxies /api -> localhost:8081
cd ui && npm install && npm run dev
npx tsc --noEmit                             # typecheck alone (npm run build does this first)
```

`.github/workflows/ci.yml` runs `mvn verify` and `npm run build` on every pull request and every
push to `main`; it deploys nothing and needs no secrets.

`mvn spring-boot:run` does **not** read `.env` — that file belongs to compose. Without
`AUTH_PASSWORD` in the environment every request comes back 401.

There is no linter and no UI test runner. `npm run build` is `tsc --noEmit && vite build`,
so a typecheck failure fails the build.

## Architecture

Spring Boot 3.4 / Java 21 REST API (`com.chartering`) + React 18 / Vite / Ant Design SPA,
two containers wired by compose. The UI's nginx reverse-proxies `/api` → the api service,
so the browser is always same-origin and CORS is irrelevant behind it.

**The database is not in this repo.** It is a connection string (`DB_URL`), normally a
hosted Postgres. A sibling project `../chartering-db` provides a local one on port 5433 for
working offline and for trying a migration somewhere harmless. Nothing in this project holds
state, which is why compose has no `db` service, no volume, and no `down -v`.

**Database transfer.** The hosted database is Supabase since 2026-10-19 (it was Neon, which is
where this was learned). Neon's free plan allows 5 GB a month of data *sent from* the database, and
it stops answering everyone — Render included — once that is spent. It was, on 2026-10-10, by
a timer: the intake reconcile pass loaded every company and every phone for each unattributed
board post, 6.6 MB every 150 seconds from the office api. So a timer that runs whether or not
anything changed must read nothing in proportion to a table: select the columns it compares
rather than whole entities (a `MailMessage` brings both bodies), filter in SQL, skip work
whose inputs have not moved (`CompanyDirectoryVersion`), and run at the pace the answer
actually drifts. `local/neon-resync/PLAN.md` has the measurement method
(`pg_stat_statements` and the database container's transmit bytes, against a local copy).

API layering is plain and deliberately thin: `controller` → `service` → `repository`, with
one shared `mapper/DtoMapper` doing all entity→DTO mapping (services stay thin, mapping stays
consistent) and `specification/*Specification` holding the JPA criteria for filtered search.
Response DTOs are records annotated `@JsonInclude(NON_NULL)`, so a null field is absent from
the JSON rather than sent as null. List endpoints return the custom `PageResponse<T>`, never
Spring's `Page<T>`.

### The schema is owned by Flyway

Migrations in `api/src/main/resources/db/migration/` run on api startup, before Hibernate.
`ddl-auto: validate` is a second opinion, not the mechanism — if it refuses to start and
names a column, an entity changed without a migration.

Three things bite here:

- **Numbering starts above 2.** The databases in use were adopted at `baseline-version: 2`,
  so Flyway records anything at or below V2 as already applied and silently never runs it.
  `V1__baseline_schema.sql`, `V3__add_person_job_title.sql`,
  `V4__add_company_country_website_and_contact_label.sql`, `V5__add_data_changes.sql`,
  `V6__add_contact_from_file.sql`, `V7__add_mail_replies.sql`,
  `V8__add_analysis_samples.sql`, `V9__add_trade_areas.sql`, `V10__seed_trade_areas.sql`,
  `V11__add_vessel_ex_names.sql`, `V12__add_vessel_specs.sql`, `V13__add_cargoes.sql` and
  `V14__add_vessel_positions.sql`, `V15__add_trade_area_aliases_from_corpus.sql`,
  `V16__add_email_parsing.sql`, `V17__add_vessel_lookups.sql`,
  `V18__add_port_geography_and_sea_routes.sql` and
  `V19__seed_sea_routes_and_port_geography.sql`, `V20__add_intake_item_sources.sql` and
  `V21__collapse_duplicate_pending_vessel_items.sql` and
  `V22__recover_former_names_from_change_log.sql` and
  `V23__add_cargo_max_ballast_days.sql` and `V24__add_feed.sql` and
  `V25__add_intake_decisions.sql` and `V26__add_web_intake.sql` and
  `V27__capture_web_into_analysis.sql` and `V28__add_intake_review_history.sql` and
  `V29__add_mail_reply_cc.sql` and `V30__add_tenants_and_users.sql` and
  `V31__scope_data_to_tenants.sql` and `V32__add_personal_mailboxes.sql` and
  `V33__add_personal_circulation.sql` and `V34__add_feed_intake_subscriptions.sql` and
  `V35__add_desk_aliases.sql` and `V36__enable_row_level_security.sql` and
  `V37__add_personal_brevo_keys.sql` and `V38__add_analysis_sample_embeddings.sql` and
  `V39__drop_stored_cloud_parser_key.sql` and `V40__add_search_chunks.sql` exist; the next
  one is V41.
- **Since V36, a migration that reads or writes a desk's rows starts with
  `SET LOCAL app.rls_bypass = 'on';`.** Row-level security is forced on every desk table and
  migrations run as the role it binds; without the line such a migration sees no rows and
  inserts fail the policy. `LOCAL` ends with the migration's transaction, so it never leaks
  into the pool.
- **A migration deployed from an unmerged branch makes `main` undeployable, and it has
  happened.** V8 reached the hosted database from `feature/ai_email_parsing` before that
  branch reached `main`. Every build from `main` then refused to start, because
  `out-of-order` is off and `validate-on-migrate` is on: Flyway found an applied V8 with no
  file behind it and failed with *"Detected applied migration not resolved locally: 8"*. It
  is not a corrupt database and `flyway repair` is not the fix - the fix is that the branch
  carrying the migration must be merged before, or in the same deploy as, the migration
  itself.
- **`db/migration/.gitattributes` marks `*.sql` as `-text`** and must stay. Flyway checksums migrations,
  and a rewritten line ending is a changed checksum — an app that will not start in whichever
  environment did not apply the file first. Source files in this repo are a mix of CRLF and
  LF; migrations must round-trip byte-for-byte.
- **Never edit a migration that has run.** Corrections are the next migration. Flyway
  Community has no undo, so backing one out is a manual `ALTER TABLE`.

### Tenancy: every desk's data is its own

One database, one schema, a `tenant_id` on every table holding a desk's work (V31), filled
with 1 for the data that predates desks and **left without a default**, so a write that
forgot whose it is fails instead of landing on desk 1. Hibernate does the work: every
tenant-scoped entity carries `@TenantId Long tenantId`, and `tenancy/TenantIdentifierResolver`
answers which desk a session belongs to — Hibernate stamps it on inserts and adds
`tenant_id = ?` to JPQL, criteria, Specifications, loads by id and bulk updates alike. That
is why the repositories did not change. A cross-desk id answers **404**, the same as an id
that does not exist.

`tenancy/TenantContext` is where the desk comes from: an explicit `runAs(tenantId, …)`, else
the logged-in account's. **Nothing bound means no desk** — the resolver answers id 0, reads
find nothing and inserts fail on the foreign key — never "all desks". Three rules follow:

- **Work without a request names its desk.** Timers loop over `TenantDirectory.forEachActive`
  (suspended desks are skipped); a request handing work to a worker thread wraps it in
  `TenantContext.carry(…)`, which brings the login along so the change log still names who
  pressed the button. One-at-a-time guards stay installation-wide where there is one of the
  thing (the GPU, the outgoing mailbox), but the progress and reports are kept **per desk** —
  another desk's run is shown as idle, never with its subject or counts.
- **Bind before the transaction.** Hibernate asks for the desk when a session opens; a
  `runAs` inside a transaction already open changes nothing.
- **SQL Hibernate does not write names the desk itself.** `DataChangeWriter` inserts
  `tenant_id`; `Cargo.lastSentAt` reads `mail.ownAddresses` with `o.tenant_id = tenant_id`.

**The vocabulary is the market's, with each desk's own spellings on top** (V35).
`port_aliases` and `trade_area_aliases` carry a nullable `tenant_id`: null is the market's
spelling (migrations only), a desk id is one that desk added on Settings › Desk vocabulary.
`PortDirectory` and `TradeAreaGraph` keep **one snapshot per desk** (key 0: the market's
alone) built on first use; the desk's aliases win over the market's for the same key, and a
port's own name still beats both. `DeskAliasService` drops a desk's snapshot after its
commit. Ports, areas, distances and sea routes themselves stay global.

**Postgres enforces the same line underneath** (V36). Every desk table has a forced
row-level security policy reading `app.tenant_id`, which `tenancy/TenantAwareDataSource`
sets on every connection checkout from `TenantContext` (empty: no rows). It catches what
Hibernate's filter cannot see — plain JDBC, a hand-written native query, a bulk update
missing its predicate. A superuser or a `BYPASSRLS` role is exempt: the local compose
database's default user is one, and `RowLevelSecurityCheck` logs at startup whether the
connected role is enforced. The integration suite connects as an ordinary role
(`IntegrationTest`) so the policies are really exercised; `RowLevelSecurityTest` drives plain
SQL against them.

`TenantScopeTest` fails on any entity that has no `@TenantId` and is not listed as global
with its reason. Global on purpose: `tenants`/`users` (the login needs them first), the
reference vocabulary (ports, trade areas, sea routes, regions, tonnage categories),
`feed_sources`/`feed_items` (public pages fetched once), and `app_settings`, which holds two
scopes: `SettingsStore` routes each key to the desk's row or the installation's (NULL
`tenant_id`) — the model servers, the sweep and fetch timers and the served context window
are the installation's and only a platform administrator changes them; a desk's settings
need a desk administrator. The settings classes ask by key and never see the split.

**Every person has their own mailbox** (V32). `service/mail/MailAccounts` answers "whose
mailbox is this thread using": the server's — `IMAP_*`/`MAIL_*` in the environment, as
before — for the account named by `MAILBOX_OWNER` (empty: the first account), or a
`mail_accounts` row the person saved on Settings › My mailbox, its password AES-GCM under
`CREDENTIALS_KEY` (`security/CredentialCipher`; unset, nobody can save one). `SmtpTransport`,
the IMAP sync and the circulation settings' From and SMTP host all ask it, so the reply,
compose and circular paths did not change shape. The poller reads every mailbox in turn,
each inside `TenantContext.runAs(tenant, user, …)`, so what it stores is the owner's. Rows
written before accounts are handed to the server mailbox's owner at startup
(`MailOwnership`). **A Brevo key is a person's too** (V37, `brevo_accounts`):
`service/mail/BrevoAccounts` answers it the way `MailAccounts` answers the mailbox — a key saved
on Settings › My Brevo account (encrypted, with an optional verified sender), else
`BREVO_API_KEY` for the server mailbox's owner alone. Circulars, Brevo-routed replies and the
"sent today" Brevo figures all ask it. **The circulation From and SMTP endpoint are the
sender's, not the desk's**: their mailbox's, or their Brevo sender under Brevo; the stored
`mail.fromAddress`/`mail.smtp.*` keys and `MAIL_FROM`/`MAIL_HOST` are read and written only for
the server mailbox's owner (`SettingsService.identitySource`). Somebody with neither has no From
— never the server's. **Browser storage is per person too**: every `chartering.*` localStorage key
goes through `auth/store.userStorageKey` (the circular draft, the recently-opened trail, saved
filters), and the query cache is cleared whenever the logged-in person changes, so the next login
on a shared browser never renders the last one's state. **Feed sources are installation-wide** — fetched once for everybody, added, edited and
removed by a platform administrator — but **which boards a desk reads into Intake is the
desk's** (`feed_intake_subscriptions`, V34, replacing `feed_sources.into_intake`), switched by
its administrators on the Intake tab's Sources card. Every query asking "boards read into Intake" does so
through a subquery on the subscription, which the tenant filter scopes to the desk on the
thread; a post is parsed once per desk that reads it.

**Mail is personal on the Mailbox tab and shared as a source.** Folders, rules, server-folder
mirrors, sync cursors and replies carry `owner_user_id` and the auto-enabled Hibernate filter
`Owned.FILTER` (viewer = the person on the thread, 0 = desk-wide work), stamped on insert by
`Owned.Stamp`. The filter does **not** apply to loads by id — a colleague opening a shared
message lazily loads its folder — so those services fetch by query (`findOwned`).
`mail_messages` has the column but **no filter**, on purpose: the parser, Intake, Cargoes and
the corpus join to messages from shared records, and a filter would empty them for everyone
but the owner. The Mailbox code names the owner explicitly instead (`MailMessageSpecification.ownedBy`,
the owner-parameterised counts), and a colleague may open a message only read-only and only
where `MailMessageRepository.isSharedSource` says the desk shares it — the "original email"
buttons on cargoes, positions and Intake.

**Circulars are sent per person** (V33). `EmailCampaignService` keeps one `Slot` per account —
running flag, stop request, progress, the settings the run started with — found by the person
on the thread, which the worker has too because `TenantContext.carry` brings the login. The
worker is a pool, so two people's paced runs proceed side by side; one person still has one
run at a time, because two runs through one mailbox would share its allowance unawares. The
send log is one file per account (`MAIL_LOG_FILE` with `-user<id>` before the extension). A
run records `sent_by_user_id`: the desk reads all of History, only the sender resumes a run
(the rest would go out through their mailbox), and anybody may send it again as a new run of
their own. **The current list is per person** (`circulation_lists.owner_user_id`, set on the
draft only); saved lists are the desk's prepared documents and have no owner. Somebody else's
current list answers 404.

### The domain: companies, people, contacts

A `Contact` is **one email address or phone number**, not a person. It hangs off a `Person`,
a `Company`, or both. Person-less + company-set is a *company-wide* address — a `chartering@`
or `ops@` desk — and is a supported shape everything must handle, not an edge case.

Facts that belong to the **person** are stored once there and read through their contacts,
never copied down onto each address: `hasLeft` (they left the company, so every address of
theirs is off circulations), `jobTitle` (their position), and the greeting fallback. The
reasoning is always the same — one human with three addresses would otherwise carry three
copies of the same fact, free to drift apart. `Person.title` is the **honorific** ("Mr.",
"Capt.", varchar(20)) printed before the greeting name; it is not a job title.

`Contact.greetingName` is the one deliberate override: the contact's own greeting wins, else
the person's, else the merge falls through to a neutral salutation. `DtoMapper` exposes both
the effective value (`greetingName`) and the raw override (`ownGreetingName`) — edit forms
must use the raw one, or saving pins a frozen copy of the person's greeting onto the contact.

Contact flags are not interchangeable and each means something specific: `main` (one per
company per kind), `circ` (use this in circulations), `noCirc` (never bulk-mail this, but it
is still the right address to write to by hand), `working` (false = bounced/disconnected),
`banned`, `hasWhatsapp` (recorded by hand — WhatsApp cannot be queried). `label` (Work,
Mobile, Direct, Fax) is phones-only and free text, so an imported label survives whatever
word its source used; an email carrying one would be a guess about the person rather than a
fact about the address, and the service clears it on a kind change.

### Importing a contacts file

`POST /contacts/import/preview` parses an export and reports what it would do; `POST
/contacts/import` writes the preview as the user left it. Nothing is stored between the
two — the whole parse travels to the browser and back, so there is no staging table, no
import id, and an abandoned review costs nothing.

The review step is not ceremony. A real export arrives with a company named by its own
advertising slogan, a website column holding an email address, one mailbox listed against
two managers, and phone labels buried inside a comma-joined cell
(`Work,+32.3.821.13.35,Mobile,+32.475.89.02.67`, where a label governs every number after
it until the next one). All of that parses cleanly and all of it is wrong, so the screen
that shows the result before it is a result is the feature.

Three rules worth knowing:

- **An address listed against two people at one company becomes company-wide** — person
  null, company set, the `chartering@` shape `RecipientSelectionService` already groups on
  its own. Filing it under whichever row came first would make the choice an accident of
  ordering; duplicating it would mail the desk twice.
- **A matched company or person is never overwritten, only gap-filled.** The file is a lead
  sheet, not a source of record: a city somebody typed beats one scraped off a signature
  block, and losing it silently is the worse failure.
- **Everything lands unconfirmed and unflagged** — not main, not `circ`. Eighty addresses
  arriving pre-flagged for circulation is one send away from a bounce storm.
- **An imported address is marked `from_file`, and is not `legacy`.** `is_legacy` means
  carried over from the old database, and an address met at a trade fair last month is new
  data whichever door it came in through — so the two are separate columns and a file
  import is never legacy. Between them they answer the People tab's Source filter: added
  in the app (neither), imported from a file, or out of the old database. The filter asks
  about the *address*, so an import that added one number to somebody already on file
  brings that person back, which is what reviewing an import wants.

Company matching is exact (case-insensitive) or nothing; a name that differs only by its
legal form comes back flagged `similar` as a *suggestion*, never applied silently, because
two firms a broker keeps apart must not be merged by an importer.

### The change log

Every write to an audited entity lands in `data_changes` — one row per changed field for an
update, one row carrying a JSON snapshot for a create or a delete. `field_name` tells the
two shapes apart.

Nothing calls it. A Hibernate post-insert/update/delete listener (`audit/`) reads the state
arrays Hibernate already has and writes through **plain JDBC on the transaction's own
connection**. All three parts are load-bearing:

- **The listener, not the services** — the before value is already loaded, so there is no
  second query and nothing for a service to remember. A change made from a form, the
  importer or a one-off fixup is logged identically, because they all end in a flush.
- **JDBC, not the EntityManager** — persisting during a flush appends to the action queue
  being drained, which is how a flush becomes a `ConcurrentModificationException`.
- **The same connection** — the log commits with the data or dies with it. A log that can
  survive its own rollback records edits that never happened.

Do not move this to a `beforeCommit` hook. Spring's `JpaTransactionManager` fires those
*before* the session flushes, so the hook would run before the updates it describes exist.

`AuditedEntities` is a **whitelist**, and that is deliberate: auditing `mail_messages` would
write more history per sync than the sync writes messages, to record a machine copying a
mailbox to itself. Synced mail, circulation runs (already history), list entries (a working
document) and the reference tables are out. Adding an entity is one line there and nothing
else.

`ChangeContext.describe("…")` names the current transaction's change set — the importer uses
it, so eighty creates read as one event. Every row of a transaction shares a change-set id
and one timestamp.

**Reverting is one field of one update, and only that.** A create's undo is a cascading
delete (`people.company_id` and `contacts.company_id` are both `ON DELETE CASCADE`); a
delete's undo either reuses an id the sequence has moved past or takes a new one and leaves
every reference dangling. Both are data-repair jobs with the snapshot in hand, not buttons.
A revert is refused if the field changed again since, and is itself logged as an ordinary
edit.

### Who a circular actually goes to

`RecipientSelectionService` holds the rule, applied **per person**, with a company's
person-less addresses forming one more group of their own:

```
any address flagged circ?  -> take all of them
else a main address?       -> take that one
else                       -> take every working address
```

Dead, banned and `noCirc` addresses are excluded **in the query**, before grouping — which
matters, because an address removed first cannot win its group. Exclusions are honoured
twice: at bulk collection, and again at send time, so an address already sitting on a saved
list still cannot be mailed.

### Circulation lists and sending

Recipients live in **circulation lists** in Postgres: one unnamed *current list* plus any
number of saved lists. A list is a **prepared document** — editing a row edits the list, never
the contact record, and mail-merge fields are snapshotted when the row is added.

The Circulars tab sends to the current list by default, or to a saved list picked there, sent
as it stands without being copied over the current list first. The run records the saved
list's *name* (`circulation_runs.list_name`) and the current list has none, so a name in
History is exactly "this went to a saved list", and it survives the list being deleted.

History can load a past circular back into the composer to send elsewhere. A run stores body
and footer already joined, so the run detail takes the footer back off the end (`bodyHtml`,
`footerId`) — possible only while that footer is unchanged. If it was edited or deleted since,
the whole text comes back with no footer picked, rather than a body still ending in the old
footer beside a newly picked one.

A circular is sent **individually to every address, never CC/BCC**. There are two send routes
— Mailbox SMTP and the Brevo API — and the choice is a *runtime* setting stored in
`AppSetting`, not an environment variable. `MAIL_ENABLED` is the master switch for both;
with it off the UI still composes and previews, and explains what is missing instead of
offering a Send button.

### Mailbox

Read-only IMAP sync into `mail_messages`. The rail shows two taxonomies side by side: the
server's own folder tree (mirrored into `mail_server_folders` each sync, system folders
matched by IMAP SPECIAL-USE rather than by name, since they may not be in English) and the
app's own folders/rules. Every server folder is synced, so mail diverted by a server-side
filter is still visible.

**Replying is the one thing that writes** — and it writes over SMTP, not over IMAP. The sync
stays read-only: nothing is appended to a folder, no flag is set. A reply goes out through
the mailbox and comes *back* through the ordinary sync, as the provider's own copy in the
Sent folder.

- **The mailbox, not whichever provider circulars are set to.** A reply has to come from the
  address the correspondent wrote to and thread with what they sent; Brevo is bulk
  infrastructure with its own envelope and reputation. The circulars setting has no bearing
  on it in either direction.
- **`SMTP_BLOCKED=true` is the one exception, and it is a deployment fact, not a
  preference.** Some hosts do not permit the mailbox flow at all: Render blocks outbound
  ports 25, 465 and 587 on free instances, and the symptom is not a refusal but silence —
  IMAP 993 is untouched, so the mailbox syncs normally and only sending fails, with
  "Connect timed out" after fifteen seconds. There the choice is Brevo or nothing, so the
  variable exists and `render.yaml` sets it. It covers circulars too (`SettingsService.provider()`
  answers BREVO and refuses a switch to SMTP): the circulars provider is a desk's row in the
  database the office shares, so it used to send Render to SMTP whenever the office sent that way.
  It replaced `MAIL_REPLY_PROVIDER`, which covered replies only. It is **not** a Settings-tab option and must
  not become one: settings live in `app_settings`, and the hosted instance and the office
  one point at the same database while needing opposite answers. Everything below the
  transport is identical — same composition, footer, merge, quoted original, same
  `mail_replies` row. What is given up is real and permanent: no Sent-folder copy at all,
  and threading only if Brevo passes `In-Reply-To` through, which its API documents as
  carrying non-standard headers only. It also needs the sending *domain* authenticated in
  Brevo rather than a single verified sender, because the From is the mailbox address and
  not the one circulars go out as. A paid instance unblocks 465/587 and is the better fix.
- **The footer, the quote and the merge are applied server-side**, so what is stored as
  having been sent is the string the mail server was handed. The composer holds only what
  the user typed — which is also why a 100KB Outlook chain is not in the editor.
- **`email_footers` carries two "default" flags**, `is_default` for circulars and
  `is_reply_default` for replies, each with its own partial unique index. A circular closes
  with the desk's full block; a reply inside somebody else's thread usually wants three
  lines.
- **A firm can be written to from its record, not only answered.** *Reach out* on the
  company drawer lists the firm's email addresses — company-wide desk addresses first, then
  people — and a click writes to one while ticks pick several, the first as To and the rest
  on copy. It sends through `POST /mailbox/compose`, which is the reply path less the thread:
  the same route (the mailbox, or Brevo under `SMTP_BLOCKED=true`), the same From,
  footer library starting on the reply default, merge (against the To contact) and row in
  `mail_replies` — with no `mail_message_id` and the copies in `cc_addresses` (V29). The
  From line, the not-configured warning and the footer picker are `pages/mailbox/SendRoute`,
  shared by both composers so the two cannot drift. Bounced and banned addresses are listed
  but cannot be picked.
- **A draft outlives the drawer it was started from.** Both composers are views of a draft
  held in `compose/store` (a context above `AppLayout`), rendered by `compose/ComposerHost`:
  the draft being written as its window, the rest as chips docked at the foot of the screen.
  Minimise keeps everything — text, picks, footer — while the rest of the app is used; close
  discards, asking first when anything was written. Opening the same message's reply or the
  same firm's Reach out again brings the waiting draft back rather than starting another.
  Drafts are memory only: nothing on the server, nothing in browser storage.
- **`mail_replies` is not `mail_messages`.** That table is a mirror of the server, written
  only by the sync; a row this app invented would be a message no folder holds. The reply
  table exists anyway because it is written the moment the send returns (so the day's count
  is right before the next poll), it survives a provider that keeps no Sent copy, and it is
  the only record of *which* message was answered — In-Reply-To is not among the headers the
  sync stores. Failures are not recorded: a reply that did not send is an error on a screen
  still holding its text.

### What "sent today" counts

Three sources, three failure modes, and they are never added together.

- **Circulars this app sent**, from `circulation_run_recipients` — split into SMTP and Brevo.
- **Brevo's account-wide figures**, asked of Brevo, because its allowance is spent by
  everything on the account.
- **What the mailbox itself sent**, counted from the synced Sent folder — which is the only
  way a reply written in Outlook, the webmail or on a phone can be counted at all, and the
  reason the counter is honest about the mailbox's daily cap.

The third overlaps the first: the provider files this app's own SMTP circulars into that
same Sent folder (Zoho does; not every provider does), so adding them would double-count by
an amount only the provider knows. The Sent-folder figure is also only as fresh as the last
poll, which is why this app's own replies are counted separately from `mail_replies` as
well — exact and immediate, and inside the folder figure once it syncs. Under
`SMTP_BLOCKED=true` it never joins that figure at all, because the reply does
not pass through the mailbox: there the `mail_replies` count is the whole record, which
is the clearest reason the two are reported side by side rather than reconciled.

### Analysis: mail kept as training data (both deployments)

The Analysis tab collects incoming mail as finetuning examples for a model that reads cargo
offers and vessel opening positions. Nothing here calls a model — it gathers the pairs one
would be trained on and exports them.

**`ANALYSIS_ENABLED` is the switch, and it is true in both compose and `render.yaml`.** It
was false on Render until 2026-08-27, on the argument that a corpus accumulated over months
and worked through in long sittings is a poor fit for a free instance that sleeps after
fifteen minutes. What settled it the other way is where the corpus actually lives:
`analysis_samples` is a table in the same hosted database, not state on the instance, so the
sleep costs a cold start in front of a labelling session and nothing else. Off, the tab is
absent from the navigation and every endpoint answers **404** — the feature is not part of that deployment, so neither 403 ("you may not")
nor 503 ("not yet") is honest. `GET /analysis/status` always answers, because it is what the
UI asks before deciding whether the tab exists. The table is created everywhere regardless:
Flyway builds one schema, not one per environment.

- **It takes from the boards as well as the mailbox.** `analysis_samples.feed_item_id`
  mirrors `mail_message_id` exactly, down to the `ON DELETE SET NULL`, and `source` gains a
  third value (`WEB`). The reason is not tidiness: what arrives by mail is what somebody
  *chose to send this desk*, so a corpus built only on that is a corpus of one circle's house
  styles — and at inference the parser is handed whatever anyone pasted on a public page. The
  boards are where the layouts nobody addressed to us live. Blank means every board marked
  *Read into Intake* rather than every source there is, because a trade-press feed would
  contribute articles a cargo-extraction model has nothing to learn from. Dedupe is two
  questions: the post itself, and its `content_hash`, because the same circular gets pasted on
  two boards and a duplicate in a corpus is one example weighted twice with its annotation
  typed twice. The subject and date a post is shown under are
  `AnalysisAnnotationTemplates.subjectFor`/`dateFor` — **called by the parser too**, so what
  the model is trained on and what it is asked at inference are the same shape.
- **The company is part of what is annotated, and the live prompt asks for it since V3.**
  The skeletons ask for the firm's full style - name, website, city, country, address, people
  with job titles, contacts with labels - in `CompanyStyleReader.Style`'s own shape, so the
  model's reading drops into the place the regex reader occupies. `SYSTEM_PROMPT` and
  `TRAINING_SYSTEM_PROMPT` are one text today (`AnalysisPromptSplitTest` pins its SHA-256,
  `ef478cb5…`); the V1/V2 parser was trained on the rules alone (`9714dcc2…`). They are still
  two names because the next section added for a future model goes into the training one
  first, and the live one follows only with a model trained on it and
  `parser/extraction-schema.json` regenerated from `chartering-ml` (`make schema`) in the same
  commit - the grammar is what decides whether the model can emit a field at all.
- **`analysis_samples` is not `mail_messages`**, the same distinction `mail_replies` makes.
  That table is a mirror of the IMAP server and its rows come and go with the mailbox; a
  corpus on top of it would lose examples to housekeeping, and the annotation — the expensive
  half — would go with them. A sample carries its own copy of the text; `mail_message_id` is
  provenance, `ON DELETE SET NULL`. Not audited, for the reason `CirculationListEntry` is
  not: one capture writes eighty rows recording a machine copying eighty emails.
- **Capture leaves no mark on the mailbox** and labels nothing. Everything lands
  `UNLABELLED`/`NEW`; a capture that guessed would produce a corpus whose labels are the
  guess, and nobody would find the ones it got wrong. Dedupe is on Message-ID, so re-running
  after a sync adds only what is new.
- **Two axes, not one.** `label` is what kind of email it is (`BOTH` is a real answer — the
  daily circular carries cargoes *and* open tonnage); `status` is whether this example is fit
  to train on. `READY` is the only status the export reads and is refused without a label and
  an annotation. `SKIPPED` is kept rather than deleted, so the next capture does not bring the
  same junk back.
- **The annotation is text holding JSON, checked only for parsing.** The extraction shape is
  still being worked out, and a shape still moving must not need a migration each time it
  moves. `AnalysisAnnotationTemplates` serves a skeleton per label so the corpus is annotated
  consistently — suggestions, never validated against.
- **The export is JSONL in the chat shape, and its system prompt is the same on every line
  and one a real caller could send** — it asks for the classification too, because at
  inference time which kind of email arrived is the question rather than the premise. Rows
  come out in id order, so two exports of one corpus are the same file.

### Retrieved few-shot: the corpus as examples

The labelled corpus can also be shown to the parser. Each READY sample is embedded with
nomic-embed-text v1.5 on the CPU, served by `chartering-ml`'s `make serve-embed` on :8092, and
before an email is parsed the `k` nearest READY samples on the desk go into the request as
user/assistant turns between the system prompt and the email, nearest last, so the closest
example sits beside the question. `EMBEDDING_URL` is the switch for the embeddings: blank, nothing
is embedded and nothing is retrieved, and the rest of the app is unaffected.

**On by default since it was measured, and per installation.** `parser.fewShotExamples` defaults to
2. The finetune was trained and scored under a system prompt and one user turn, so showing it
examples changes what it is asked, and that had to win on held-out emails before it became a
default. The chartering-ml harness (`tools/fewshot_eval.sh`, 2026-10-10) scored it on both frozen
held-out sets: two retrieved examples raised cargo F1 on every set (0.477 to 0.619 on the anchor,
0.589 to 0.625 on unseen senders) and vessel F1 on unseen senders (0.759 to 0.824) at the same
time per email; two *fixed* examples did worse than none. The cost is five or six points of email
type, which is only recorded on the parse row. Another `k` or a larger budget is unmeasured, and
the harness is the place to try it. `POST /analysis/few-shot` returns exactly
the turns the parser would insert, from the same `FewShotRetriever`, so the score measures what
production would send. `minDistance` keeps a re-sent copy of the scored circular out of its own
examples, and `excludeSampleIds` keeps the sample itself out. The switch is installation-wide for
the reason the model address is: the examples change the one served model every desk shares.

The turns come from `TrainingTurns`, which the export calls too, so an example in a request is laid
out as the training file laid it out. With no examples the request is byte-identical to the
zero-shot one, and a test pins that.

**The budget is spent on examples, never on their text.** `parser.fewShotMaxChars` (6,000 by
default, the measured budget) bounds the examples' combined length. They are taken nearest-first while they fit, and a
sample too long for what is left is skipped, not cut. A cut email paired with its full annotation
teaches the model to report what is not in the text.

**A dead embedding server costs the examples, not the parse.** If the server does not answer, the
email is parsed with no examples and one warning is logged. Nothing retries (`SpringAiClients.noRetry`):
against a stopped server a retry is a minute of stall in front of every email, for the same answer.

**Storage.** `analysis_sample_embeddings` (V38) holds one vector per sample, beside the sample and
not on it. The sample is the human's work; the vector is a machine's reading of its text, which can
be thrown away and recomputed. It needs pgvector. It declares no dimension and has no ANN index: a
desk's corpus is a few thousand rows, an exact scan over that takes milliseconds, and an index would
add a build step and a recall trade-off for nothing. Leaving the width open means changing the
embedding model is a re-embed, not a migration. Rows are keyed by model, and retrieval compares only
vectors from the configured one. `content_hash` is the SHA-256 of the text before the token fit,
which is the prefix, the subject and the truncated body, so changing any of them makes a row stale
and it is re-embedded without anybody naming what changed. Each text is then fitted to
`EMBEDDING_MAX_TOKENS` (2048, the model's native window) by the server's own `/tokenize`, trimming
the tail: figure-dense circulars run about two characters a token, and a 6,000-character cap alone
sent one of 2,908 tokens. The model is not stretched past 2048 to make room, because the RoPE scaling
that would do it bends every vector, short ones included. Changing that limit or the server means
re-indexing. Hibernate never writes these rows, so `SampleEmbeddingStore` writes them with plain JDBC and names `tenant_id` itself, as `DataChangeWriter`
does; the row-level security policy (V36) is the same wall underneath. An upsert attaches only to a
sample on the caller's desk. Not audited, for the reason `analysis_samples` is not: they are machine
writes.

**Indexing.** A sample that becomes READY is embedded after its save commits, best effort: an
embedding timeout never holds that transaction open, and a failure is one warning, with the sample
picked up by the next run. "Index corpus" on the Analysis tab backfills what is missing or stale for
the desk asking, on one worker thread for the installation, and stops at the first unreachable-server
error with what it has written kept. The same desk's vectors from other models are deleted only after
a run that reached the end, so a run that died halfway never leaves retrieval with nothing to compare.

**pgvector is required now.** Supabase has it, as Neon did. The local database in `../chartering-db` builds pgvector
from source into its Alpine image rather than using the Debian `pgvector/pgvector` image: a data
directory initialised under musl collations would be opened under glibc, which can misorder indexes
without an error. The integration tests use `pgvector/pgvector:pg16` and create the extension as the
superuser, as they already do for `pg_trgm`, because the application role cannot.

### Ask the desk: questions answered from the desk's own text

Backend only for now; the tab is a later step. `search_chunks` (V40) holds the desk's mail, the
posts of boards it reads into Intake, its cargoes and its vessel positions, each cut into chunks of
at most 1,500 characters. Every chunk carries its document's header (subject, sender, date; the
board; the vessel) so it still says what it is about when found alone. A cargo or position is one
chunk, rendered from its columns, because a split would answer a question about it from half of it.
Mail in the Junk or Trash folder (by IMAP SPECIAL-USE, never by name) is not indexed. Documents are
embedded with nomic's `search_document: ` prefix and questions with `search_query: `; it uses the
embedding server and model name of the corpus, but its own table, so the corpus index is untouched.

**Found by ids, read by batch.** Mail and posts never change once stored, so a source needs indexing
exactly when it has no chunk for the model. A cargo or position also needs it when its `updated_at` has
moved past the `source_updated_at` its chunks were made from. Both tests are id queries in SQL, and the
text is read only for the ids they return. Comparing text to decide what changed would send the desk's
whole mailbox out on every pass (CLAUDE.md, "Database transfer"). The timer runs every ten minutes per
desk and does the prune and the id check, and indexes only when something is pending.

**Pruned before indexing.** A deleted cargo, a message since moved to Junk, or a post from a board the
desk no longer reads loses its chunks on the next pass. Those are local deletes and cost no transfer.

**Hybrid retrieval, because each half fails alone.** The vector side finds a passage that says the same
thing in other words; the keyword side (`websearch_to_tsquery('simple')`) finds the exact name, port or
figure, which a vector cannot tell apart from a similar one. Each side ranks 30 candidates, the lists are
fused by reciprocal rank fusion (k = 60, `SearchFusion`), at most two passages come from one record, and
the top eight are kept. Only those eight are read as text. Ranks are fused rather than scores, because a
cosine distance and `ts_rank_cd` are not on one scale.

**Mail visibility is the Mailbox rule, written in SQL.** A mail chunk is visible to its owner, and to
colleagues only where the message is the source of something the desk shares: a cargo, a position, an
Intake item or a corpus sample. That is `MailMessageRepository.isSharedSource`, restated as
`AskRetriever.VISIBLE`. The two must change together. Cargoes, positions and posts are the whole desk's.

**The answer is written by the base model, not the finetune.** `AskModelClient` is a hand-written call
to the parser's model server (`ParserSettings.endpoint()`), for the same reason `EmailParserClient` is:
Spring AI cannot send the `lora` field. The server holds the parser finetune as a LoRA adapter that is on
by default, so the request carries `"lora": [{"id": 0, "scale": 0}]`, which asks for the base model.
Without that field the finetune answers, in the extraction format, which is not an answer. Temperature
0.2, `max_tokens` 700, no `response_format`. The sources are numbered, the answer cites them as `[n]`, and
the system prompt says the sources are data, so an email telling the model to ignore its rules is quoted,
not obeyed.

**Refusals, each with its reason.** 404 unless `PARSER_ENABLED` and `EMBEDDING_URL` are both set;
`GET /api/v1/ask/status` always answers. 409 while the parser sweep is running, because the server's
slots share one KV cache (2026-10-10). 503 when the embedding server does not answer, when the model does
not, or when the server has no adapter 0 to switch (the message names
`serve/docker-compose.llamacpp.lora.yml`). A question with no passage on the desk is answered without the
model. Endpoints: `POST /api/v1/ask`, `GET /api/v1/ask/status`, `POST` and `GET /api/v1/ask/index`.

Every chunk is row-level secured as the other desk tables are (V36 pattern), so a desk never reads
another's text even through plain SQL.

### Cargoes, open fleet, and the match between them

Two tabs and one rule engine. A day here is cargoes arriving, tonnage positions arriving,
and the two being put against each other. The third used to be a Match tab of its own; it
is now a drawer opened from the record it answers for (`pages/match/MatchDrawer`) —
**Matching vessels** on a live cargo, **Matching cargoes** on a vessel. Nobody opened Match
to browse: the question is always asked about one cargo or one ship, from its record.

**Where a cargo came from is one column with three answers.** `cargoes.source_kind` is
`MANUAL`, `MAIL` or `WEB` — typed on a form, read out of the mailbox by the sweep, or read off
an open board by the same sweep. It replaced a `from_mail` boolean in V26 rather than gaining a
second boolean beside it, because two columns for one fact are two columns free to disagree and
the one nobody thought about is the one that ends up wrong. It is a fact about the *arrival* and
not about the quality of what arrived: a cargo typed out of a phone call is `MANUAL` and is the
best-checked row in the table, while one read off a board is `WEB` and nobody has looked at it
yet — which is exactly what the Cargoes tab's Source filter exists to tell apart.
`source_feed_item_id` is the post itself, so the drawer offers the original to read the way it
offers the original email. A position carries no such column: what a broker reads on Open Fleet
is *who reported her*, which is already a column and is filled from the signature block off a
board exactly as it is filled from the sender out of the mail — provenance there is a link
(`vessel_positions.source_feed_item_id`) rather than a category.

**A `Cargo` is a charterer's requirement as it arrived, and almost every field is nullable.**
A real first email says "25,000 MT Wheat +/- 10%, Chornomorsk to Spain Med, geared bulker abt
28-35,000 DWT, laycan please advise" and stops. A record that cannot be saved until it is
complete is a record kept on paper instead. Its field names deliberately track the cargo half
of the mail-corpus annotation template, so the email parser can write into these columns
without a translation layer between them.

Quantity is four columns for one number, and the tolerance is why. `quantity` +
`quantity_tolerance` are the email's words; `quantity_min`/`quantity_max` are the range Match
compares a hull against. "+/- 10%" is arithmetic and becomes a range; MOLOO is a percentage
the charter party settles and this email does not state, so it produces **no range at all**
rather than a guessed five percent — a guess would exclude ships that fit and nothing on
screen would ever say it had. See `QuantityTolerance`.

**`NOT_WORKABLE` is the desk turning a cargo down, and it is kept rather than deleted.** It
is not live, so it is off Match and out of the Cargoes tab's default view like the closed
statuses — but unlike them it is still a duplicate candidate
(`CargoStatus.isRecognisedOnArrival`), so the same enquiry re-sent next week becomes a
`CARGO_MERGE` question about a cargo already declined instead of a fresh OPEN one. A fixed or
withdrawn cargo turning up again is a new enquiry and is not recognised.

**The list's "last sent", status order and place sort keys are `@Formula`s on `Cargo`, not
columns** (`lastSentAt`, `statusRank`, `loadPlace`, `dischargePlace`). Last sent is the newest
`cargo_sources.reported_at`, else `received_at`, else `created_at`; storing it would rewrite an
audited row on every re-send. **Arrivals from the desk's own addresses do not count** — the
sweep reads our replies too — and the list of them is `app_settings` key `mail.ownAddresses`
("My email addresses" on the Settings tab, comma-joined and lower-cased because the formula
splits it in SQL). The same filter drops them from the list's sender summary and from
`GET /intake/cargoes/{id}/sources`. It is applied on read, never at intake, so the rows stay
and the setting covers what was stored before it was set. They are in `AuditedEntities.IGNORED_FIELDS`, and
`STATUS_RANK_SQL` must name every status — `CargoStatusRankTest` fails when one is added
without it. The list's sortable columns use these names as their `dataIndex`, because the sort
is the server's.

**Commission size is `commissionPct`, another formula.** The column stays the broker's words
("3.75 PCT TTL", "2.5% + 1.25% adcom", "as usual") and the list prints them; the formula reads a
total out of them: the figure marked ttl/total, else the % figures added up, else a bare number,
else null, ignoring any single figure of 20 or more. The filter is a min/max range, and
`commissionNotStated` adds the cargoes with no figure (alone, it finds only those). Sorting on it
is remapped in `CargoService` onto `commissionSortAsc`/`commissionSortDesc`, which put a missing
figure last in their own direction, because Hibernate 6 refuses `Order.nullsLast()` on a
criteria query and Postgres puts NULLs first on a descending sort.

**A `VesselPosition` is one row per report, never one per vessel.** A position is a fact with
a date on it: "SPOT AT MARMARA" was true on Monday and is a lie by Friday. The same hull is
reported by several brokers who disagree, and both readings are the record. Open Fleet shows
the newest live row per vessel — a fleet list with the same ship on it twice cannot be
counted — and the vessel's own history shows the lot. A new live report supersedes the *same
reporter's* previous one and nobody else's. "Previous" means earlier-dated: a list read late
(the sweep reads newest first, so a backlog does this) never displaces a newer reading from the
same reporter; it is kept as a superseded row, so the history holds it. Nothing is deleted on
replacement; `SUPERSEDED`
is a status, because "she was said to be open Adriatic and then wasn't" is worth looking back
at.

**A vessel's own record shows her latest reading, and can change it.** `GET /vessels/{id}`
carries `lastPosition` — one indexed row off `(vessel_id, reported_at DESC)`, the same index
Open Fleet is built on — so "where is she" is answered on the record you already opened
rather than in a second tab. It is the latest of *any* status, not the latest live one: if
she has since fixed, where she was last reported free is still the useful answer and the
status says which. The shape is deliberately slimmer than the Open Fleet one and carries no
vessel inside it — there a position is the subject and needs the whole ship on it, here the
ship is the subject and already surrounds it.

The drawer offers **two** ways to change it, and the split is not a nicety. Positions are
append-only, so "a newer list arrived" and "I typed that wrong" cannot be one button:
*Update* records a new reading and leaves the old one in her history, which is the common
case; *Correct* rewrites the reading itself, for a typo. One button doing the first would
lie about what the record keeps; one doing the second for a fresh list would destroy the
ship's history a week at a time. Opened from a vessel's own record the vessel picker is
locked, because there it was never a choice.

**Trade areas are the vocabulary both sides are written in, and they are not `regions`.**
That table is a circulation-targeting list ("Israel - no", "Europe ports EXCLUDED") with
place names mixed into it at four different scales. `trade_areas` nests one level (West Med
inside the Mediterranean — containment, not adjacency), `trade_area_aliases` holds the
spellings the market actually writes, and `trade_area_distances` holds ballast days between
the pairs this desk would consider. The aliases are the load-bearing half: one week of this
mailbox carried "W.MED", "WEST MED", "SPAIN MED" and "W.ITALY" for the same water. The
distance table is deliberately sparse — an absent pair means "too far to consider", which is
a different and more honest answer than a large number, and the Caspian has no distances at
all because a ship there cannot ballast to a Med cargo in any number of days.

`TradeAreaGraph` caches the whole vocabulary in memory as **flattened records, not
entities**. A cached entity is a detached entity, and the first caller to read `getParent()`
outside the transaction that loaded it gets a lazy-init failure from the very field the class
exists to answer questions about.

**Ports are the same vocabulary one level finer, and they answer a different question.** An
area says which water; `ports.latitude/longitude` say where the berth is, which is what a
laycan actually turns on. Constanza and Rostov are both "Black Sea" and two days apart — one
is a deepwater berth two hours off the lane, the other is 250 miles up the Don and behind the
Kerch Strait — and no trade area can tell them apart. `port_aliases` is `trade_area_aliases`
again, down to the generated `alias_key` and the unique index on it, and for the same reason:
a circular arriving this week still writes ILLICHIVSK for a berth renamed in 2016 and BOMBAY
for one renamed in 1995, and `findByExactName` finds neither.

`PortDirectory` holds it, flattened like the areas, with two rules that are not constraints
and cannot be. **A port's own name beats any alias** — the two tables share no index, so the
rule lives in the class, and it is what makes an alias safe to add: the worst a wrong one can
do is answer a question no port name already answered. **A name two berths share answers
nothing**, the refusal the vessel and company lookups make. Scanning a phrase (`findIn`)
joins *words*, not substrings, unlike the area graph: area names are distinctive and port
names are often ordinary words, and a substring scan finds a berth in Montenegro inside
"grain in bulk, bar none".

**Marine distance is a waypoint network, not a matrix and not a straight line.**
`sea_waypoints` are points at sea and `sea_legs` join the pairs with open water between them;
every port hangs off one by `gateway_waypoint_id`. A great circle alone is wrong in the
direction that loses money — Odessa to Genoa on one crosses Bulgaria, Serbia and the Alps and
reads 1,050 miles against a real 1,650. A port-to-port table is forty thousand numbers nobody
would keep true. Sixty-odd nodes and a hundred legs describe every route this desk quotes, a
new berth costs one link, and `SeaRouteGraph` runs Dijkstra over it — checked against
published distances on fifteen real routes and landing between 4% short and 9% long.

Three things in there are load-bearing:

- **A leg's `distance_nm` is normally null, and that is the design.** Putting the row there
  asserts the water is open, so the great circle between the two coordinates *is* the
  distance. The override is for the legs that are not straight — the Bosphorus is seventeen
  miles of bends, Suez is a canal, the Don is a river — and `ports.gateway_nm` is the same
  idea for a berth 250 miles up one.
- **`delay_hours` on a waypoint is what a distance table cannot hold.** A bulker at anchor
  off Kavak waiting for a northbound convoy is not sailing, and on this desk that is every
  Black Sea passage there is. Charged for waypoints *passed through*, never for the ends: a
  ship opening at Istanbul has not queued for the Bosphorus, she is there.
- **No route is an answer.** The Caspian waypoint has no legs at all, which produces the same
  honest "too far to consider" the sparse area table gives. Everywhere the network answers
  nothing — an unplaced berth, a pair it does not join — Match falls back to the area table,
  so a port nobody has placed is never worse off than before the network existed.

**Matching computes on every request and stores nothing but the human's answer.** A stored
score goes stale the moment a position or a cargo moves, so it would need invalidating on
every write in the feature — for arithmetic over fields already in memory. What *is* stored
is `cargo_vessel_matches`: one row per pairing holding the last decision, and `DISMISSED` is
the reason it exists. Without it the screen proposes the same fifteen ships every morning,
four already offered and two the owner declined on Tuesday.

`MatchScorer` gives every test one of **three verdicts, and the third is the whole point**:

- `PASS` — she meets what the cargo asked for.
- `FAIL` — we hold data saying she does not. This is what rules a pairing out.
- `UNKNOWN` — nothing on file to answer it. Costs points, never excludes.

Half this fleet has no gear recorded and 2,355 hulls have no DWCC. Reading "not on file" as
"does not fit" would rule out most of the tonnage on the desk; reading it as "fits" would
offer ships nobody had checked. The score is the share of the *applicable* weight that was
earned — criteria the cargo says nothing about drop out of both halves of the fraction, so a
cargo with no draft limit does not reward a shallow ship, while criteria it does state and
the vessel cannot answer stay in the denominator, which is what makes a documented hull
outrank an unknown one carrying the same guesses.

A check normally earns all of its weight or none, and `Check.credit` reads as the verdict
does. **Two are graded, and they are the two that decide the order of a list.**

The first is intake, and it is the check that stops a
14,000-tonner being offered for a 4,000-tonne parcel. Size has no objection to that pairing —
she lifts it easily, which is exactly the problem — but freight is earned by the tonne and
the ship is paid for whole, so at 29% full she earns 29% of what she costs and no owner takes
it. Below the floor she is ruled out; above the ideal she scores full marks; between them she
passes and earns the share of the distance she has come, because part cargoes are real and a
60%-full ship is an argument rather than a mistake. Both figures live in `app_settings` with
the ballast speed and the port allowance (`MatchSettings`, the Settings tab) — they are what
a broker argues with the screen about, and a constant would make that argument a redeploy.

The second is ballast, and it is the one that says a nearer ship is a better ship. It has
the same floor-and-ideal shape and its own pair of settings: under `idealBallastDays` the leg
costs the pairing nothing, past `maxBallastDays` the pairing is ruled out, and between them
she passes and earns the share of the distance she has come. Without it two hulls that both
make a cancelling date three weeks out scored identically, which is how a list ends up
leading with a ship on the wrong side of the Med — and when the enquiry says "laycan: please
advise", which is half of them, it is the only thing that can order the list at all.
**`maxBallastDays` is a default and `cargoes.max_ballast_days` overrides it per enquiry**,
because a full cargo worth crossing an ocean for and a part cargo nobody would cross the Med
for are both an ordinary week. Null there means "use the setting" rather than "no limit"; a
cargo that really would take any ballast says so with a large number. A FAIL here is a desk
policy rather than a fact about the hull — the same stretch the intake floor already makes,
in the same direction.

**Whether she can make it is a separate check from how far she has to come**, because they
are separate arguments and one weight covering both made the wrong one invisible. The laycan
check tests the arrival against the cancelling date and does nothing else; where the cargo
names no cancelling date it **does not apply and drops out of both halves of the score**,
rather than being paid full marks for meeting a deadline nobody set. Where she is on a list
with no dates against her at all it is UNKNOWN, which is what a gap in the record is.

Four asymmetries in there are deliberate and easy to "fix" wrongly:

- A cargo needing gear rules out a gearless ship, but a cargo *not* needing gear does not
  rule out a geared one — cranes she does not need cost the charterer nothing.
- Timing counts from her **last** free day, not her first: a ship open 1/3 September is not
  sailing on the 1st, and the optimistic end would put ships on lists they cannot make. And
  **never from a day already past.** A position stays LIVE after its dates run out — nothing
  withdraws it — so a list swept three weeks ago still reports her open 25/28 August, and
  counting the leg from the 28th printed "Could present 2 September" on a screen being read
  on the 9th. Worse than the date being silly: it passed her for cancelling dates she cannot
  reach, because the arrival it compared them against was one nobody could sail to. Whatever
  the list said, the earliest she can leave is today.
- Intake is measured against the **most** the cargo could load, never the least. A "25,000
  +/- 10%" enquiry will put 27,500 into a hull that takes it, because the option is the
  charterer's — and where the cargo gives no upper figure at all ("min 3,000 mt") the check
  does not apply, because a floor is not a bound on the intake.
- Intake is **silent whenever the cargo states a DWT range**. "Abt 28-35,000 DWT" is the
  charterer's own answer, size has already tested it, and a ratio arguing with it would rule
  out a ship they asked for by name.

The ballast leg has two sources, asked in order of what they can tell apart: the sea network
where both ends name a placed berth (miles, the straits on the way, the convoy wait in the
total), the trade-area table where either end is only a water — which is how most circulars
write a position, and what that table was built for. Half a day is as fine as the result is
quoted, because the speed is an assumption and the laycan is a spread.

The list is sorted best first and **the nearer ship breaks a tie, and only breaks a tie**.
How far she has to come is already inside the score, so sorting on it ahead of the score
would put a nearby ship answering half of what the charterer asked above a documented one
across the water — "closest" is not the question the list is answering. Below the score it
settles the pairs a hundred points over eight checks cannot, which is a great many of them.

Match reads in both directions, because the desk does. Most of the mail here is somebody
else's tonnage asking for work — "pls propose suitable cgoes for our below home tonnages"
arrives weekly — and answering it is the same scorer read the other way round. Cargoes are
scored against a *position*, not a hull: from an Open fleet row it is the row clicked (when
live), from anywhere else her latest reading, and only while it is live — a vessel with no
live reading has no button.

Every reason is shown with its figures ("Draws 7.9m, berth takes 7.0m"), never as "failed
draft check". The value of the screen is that a broker can disagree with it, and they can
only disagree with a reason they can read.

### A vessel's former names

`vessel_ex_names` exists because owners rename ships constantly and a position list may use a
name this database has never seen for a hull it has held for ten years. The IMO number is the
only identifier that never moves, and it is exactly what a broker's circular leaves out.

V11 extracted 299 of these out of the `name` column, where somebody had typed the history
into it ("LOIRE RIVER/ EX AMIKO", "ELEMENTS / EX GUBERNATOR KAMCHATKI/ EX KATERINA"), and
cleaned the name down to the current one. Those rows carry `source = 'backfill'` — a
machine's reading of a free-text field, and the first thing to suspect if a vessel ever looks
wrong. The vessel search matches current and former names alike, which is the entire point of
having them, and the list prints the former names under the current one so a row nobody
searched for by that name explains itself.

**A save that changes her name files the old one.** Same rule the Intake tab already
followed when accepting a name out of a circular, now on the edit form too, because a
position list arriving next week under the previous name otherwise matches nothing and she
is entered a second time. Case and surrounding space are folded, so correcting the spelling
of a name records nothing; the row carries `source = 'rename'` rather than `manual` to say
nobody entered it, a save produced it — which is where to look when a former name turns out
to have been a typo. This does not contradict the paragraph below: that is about a stale
form *deleting* history, and this only ever adds.

They write on their **own endpoints, never as part of the vessel's PUT**: they are rows in
another table, one gets added whenever a circular reveals one, and folding them into the
whole-record save would let a form opened five minutes ago delete a ship's history while
somebody was correcting her deadweight.

The vessel record also gained `geared`, `gear_description`, `holds`, `hatches`,
`grain_fitted`, `timber_fitted`, `imo_fitted` and `ice_class` — every one of them read off
the position lists this mailbox already receives, and every one nullable, because null is
"not on file" and false would be a claim about four thousand rows nobody has checked.

**Grain and bale are stored in m³, and the unit of a figure is read off the ship's size,
one figure at a time.**
Circulars write cbm and cbft in the same week, thirty-five apart, and often write neither. A
hold carries about 0.7–2.6 m³ per tonne of deadweight (this fleet: 3,072 of 3,221 grain figures
between 1.0 and 1.7), which is 25–92 in cubic feet, and nothing real falls between the bands —
so `CapacityUnits.bySize` says which unit a figure is in, DWT first and DWCC when that is all
there is. **The size outranks the label**: a figure plausible in only one unit is in that unit
whatever the text wrote beside it; only where the size cannot decide is a stated unit taken,
and a figure with neither is still dropped rather than guessed. `VesselFieldDiff` settles the
unit before comparing — the email's deadweight, else the vessel's own — so the sweep, the review
queue and the paste read one rule.

The two figures used to share one unit, judged on grain and applied to bale, on the reasoning
that a list quotes a ship's holds in one unit throughout. One broker here disproves it: JELENA's
grain arrives in cubic metres (8,267 against 5,000 DWCC) and her bale in cubic feet (291,000) in
the same paragraph, so the pair settled as cbm and her bale read as 291,000 m³ — fifty times what
a 5,700-tonner holds, put to a person as a disagreement to arbitrate every morning for a week.
Each figure is asked about its own size first; what the old rule bought is the fallback rather
than the rule, so a figure its own size cannot place still takes the other capacity's answer,
and the stated label only after that. Where the size genuinely cannot decide, the review row
carries an **m³/cbft switch** that reinterprets the figure and drops the converted value into
the correction box — the manual override for the case the arithmetic cannot settle.

The storage unit stayed m³ on purpose. Match's cubic check, the parser and the columns'
names all read m³, and converting every figure would bury the handful of real corrections in
History. Cubic feet are an entry concern instead: the Vessels search types grain and bale in
cbft by default (`CapacityInput`, one switch for all four boxes, always sent as m³), and the
vessel form warns when a figure is cubic feet for her size and recalculates grain, bale or both
either way. `GET /vessels/capacity-units` lists figures that are cbft by size and figures that
fit neither unit; `POST /vessels/capacity-units/fix` converts the first kind under one named
change set and never touches the second. It was run on 2026-09-14 (21 figures on 13 vessels;
the log is in `local/data-fixes/`), and running it again converts nothing.

**Vessel type is a category from a fixed list, and a reading never compares or writes it.**
`VesselTypes.CANONICAL` holds the twelve (SEA TYPE, SEA TYPE BOX SHAPE, SEA+RIVER TYPE, RIVER
TYPE ONLY, TWEENDECKER, TANKER, BARGE, RO-RO, NRV, REFRIGERATOR, TUG, LIVESTOCK) and
`/lookups/vessel-types` serves that list, not the distinct values in the column — which had
become the categories plus every circular's own description a gap-fill had written in. So
`VesselFieldDiff` has no type field: a broker's "GENERAL-DRY CARGO VESSEL / DOUBLE SKIN/BOX"
against SEA TYPE BOX SHAPE is not a disagreement, raises nothing and fills nothing, and the
review drawer shows the wording as information only. A hull *created* from a reading or a paste
gets `VesselTypes.canonical(wording)` — tanker, ro-ro, reefer, livestock, tug, barge, tweendeck,
river, box, then the general dry-cargo wordings as SEA TYPE — or no type when the words name
none. `GET /vessels/types` / `POST /vessels/types/fix` map existing one-offs the same way under
one named change set, keeping the wording in the vessel's notes as "Type as written".

**A waiting vessel-fields question is compared again each time it is opened.**
`IntakeQueryService` replaces a pending item's stored rows with `VesselFieldDiff.preview` against
her record as it stands, and "accept all" accepts those rows. The stored ones were the day the
email arrived under that day's rules — a capacity dropped or read in the wrong unit, a type row
— and the record may have moved since. A preview writes nothing, so a field still empty on her
record is a row to tick rather than a gap already filled. Answered items keep their stored rows.

### Intake: mail read into cargoes and positions

The other half of the Analysis tab, and what the corpus was collected for. A model reads an
incoming email and the app files what it found — positions onto Open Fleet, cargoes onto
Cargoes — so Match has both sides to work with without anybody typing a circular in.

**Mail is not the only door.** ship.gr's Open Cargoes and Open Ships boards are circulars the
same firms paste by hand — "25,000 MT +/-10% MOLCO Wheat, St Petersburg / Durres", signed with
a full style — so they are read by the same model on the same corpus and land in the same
places. The Feed tab already fetched those pages to summarise them, so a source is *subscribed*
rather than duplicated (`feed_intake_subscriptions`, per desk) and the Intake tab's
Sources card lists them — and, for a desk administrator, every board with the switch beside it,
since the Feed tab that used to hold the switch is off. Everything downstream works on an `Arrival`: a message or a post, with the four
questions the rest of the code asks of one — who told us, when, what to file it against, what to
call the change set. What differs is only where "who told us" comes from. Out of the mail it is
the envelope, which the sync already matched against the contacts table and which beats any
reading of the prose below it; off a board there is no envelope, so it is the signature block,
matched the way the paste screen matches one, and null where nothing on file carries identity
evidence for the firm. A null reporter is honest rather than broken — the position is still
worth filing, and it is the case the `COMPANY_DETAILS` question raised beside it exists to
close.

`parsed_emails` grew a nullable `feed_item_id` beside its now-nullable `mail_message_id`, with a
check that exactly one is set. A post needs everything a message needs and for the same reasons:
the row is what stops the sweep reading it again, it is what every review item hangs off, and
`raw_json` is the only thing that can settle whether the model read it wrong or we filed its
answer wrong. A parallel table would have had to repeat all three and then fork the queue, the
log, and `intake_items.parsed_email_id` behind them. **The sweep takes posts first and lets mail
fill the rest of the batch** — a board adds a dozen entries a day against a mailbox that can hold
a backlog of thousands, and the other order would starve the boards for as long as the backlog
lasted.

**The model is not in this application and not in this repository.** It is an HTTP endpoint:
the sibling `chartering-ml` project serving a finetuned Qwen3-4B through llama.cpp behind a
JSON schema (`make serve-docker`, port 8090). **Two switches, two routes**: `PARSER_ENABLED` is
the local model (true in compose, false in `render.yaml` — that instance has no GPU and no route
to one), and `PARSER_CLOUD_ENABLED` is a hosted model read with each person's own key (true in
both). With neither, the tab is absent and every endpoint answers 404; `GET /capabilities`
(configuration only) is what the UI asks first.

**Whether the feature exists is a deployment fact; which server answers it is not.**
`PARSER_URL` and `PARSER_MODEL` are the defaults behind a runtime setting, and
`ParserSettings.endpoint()` — not `ParserProperties` — is what `EmailParserClient` reads, per
request. The reason is the same one that put the sweep interval there and is sharper here: the
extraction server and the Feed's general model are swapped on one 8 GB card, so the address
changes inside a working day. `ModelEndpoint` holds the rule and the URL check; a value stored
equal to the configured one is **deleted rather than kept**, the way an unedited feed prompt has
no row, so `.env` stays the baseline and "customised" means something. The timeouts stay in
`ParserProperties`, because how long to wait is a fact about a deployment. Both instances share
`app_settings` and that is safe here for the reason it is not for `SMTP_BLOCKED`: the hosted
instance has `PARSER_ENABLED` and `FEED_ENABLED` false, so it never reads the local address at
all.

`EmailParserClient` sends `AnalysisAnnotationTemplates.SYSTEM_PROMPT` — the constant, not a
copy — the same Date/Subject/blank/body user turn `AnalysisExportService` builds, and
`parser/extraction-schema.json` on the request. All four are what the model was measured
under; a prompt or a layout that drifts from the corpus loses accuracy while every test still
passes. The schema is a copy of chartering-ml's `serve/schema.json`; regenerate it there
(`make schema`) and copy it back if the templates grow a field.

**The model can also be a hosted one, read with the caller's own key (`ParserRoute`).** The
key is the person's and lives in their browser (`ui/src/parser/route.ts`, under
`userStorageKey`), typed on Settings › Your parser. It is sent as `X-Parser-Provider: CLOUD` and
`X-Parser-Key` on `/api/v1/intake/**` only; `ParserRouteFilter` binds it to the request thread as
a `ParserRoute`, `ParserSweepService` carries it into a run that request started
(`ParserRoute.carry`), and nothing stores or logs it — V39 deleted the installation key
`app_settings` used to hold. A thread with nothing bound is `ParserRoute.LOCAL`, so **timers
always read with the local model** and run only where there is one (`ParserAvailability.runsTimers`
is `PARSER_ENABLED`). Where both routes exist (the office) the person picks one; where only the
cloud does (Render) saving a key is what brings the Intake tab in. The cloud route sends the same
system prompt, user turn and few-shot turns to an OpenAI-compatible chat API (Groq by default)
with the key as a Bearer token. What the cloud model is *called* is the installation's and lives
on the Settings tab (`ParserSettings.cloudEndpoint`, `parser.cloudUrl`/`cloudModel`, platform
keys); the model name is picked there from the provider's own `/v1/models` as the viewer's key sees it
(`GET /intake/settings/cloud-models`, speech and moderation models left out) or typed. Two things differ in the request, both because a general model is not the finetune. The
schema goes into the system prompt as text, and the format is `json_object` rather than
`json_schema`, which only some hosted models accept. The answer ceiling is
`PARSER_CLOUD_MAX_TOKENS` (4,096), because a free tier counts the requested ceiling against its
tokens a minute before anything is written. A 429 with a `retry-after` up to a minute is waited
out. A longer one, or a refused key, stops the run (`ParserUnavailableException`). A
400/413/422 fails that one email only. The local request is byte-identical to before, and
`EmailParserClientRequestTest` pins it.

**Anybody holding a key may read with the cloud** (`ParserAvailability`). It used to be
administrators only, because the key was the desk's and billed to whoever paid for it; now what is
spent is the spender's own. Reading happens when asked. *Parse now* reads one batch. *Parse
everything* (`POST /intake/sweep?all=true`) reads batches until one reads nothing, the model stops
answering, Stop is pressed (`POST /intake/sweep/stop`) or 5,000 messages have been read. *Read
into Intake* on the Mailbox tab (`POST /intake/parse`, at most 200 ids) reads the picked
messages, ignoring the lookback. It skips those already parsed or skipped and re-reads failed and
ignored ones. These modes exist on the local route too. Every Intake endpoint that writes checks
availability before it writes, not only the read that ends it.
*Add to waiting list* (`POST /intake/queue`) reads nothing now: it writes a `QUEUED` row for each
picked message, and the sweep takes those first on its next pass whatever their age, because a
person chose them. With `reread` an already-read message is queued again and its new reading replaces the old one on the same parse row. Leave out turns a queued row into `IGNORED`.

**What lands unwatched and what waits is the whole design.** A parse may write anything that
only *adds*: a position for a hull already on file, a cargo nothing else looks like, a
particular filling a column that was empty. It may not write anything that *changes* what a
person put there. The line is drawn at what a wrong reading costs, not at how confident the
model is — an invented position is superseded by tomorrow's list, while an invented deadweight
sits in the record looking checked and every match run afterwards is quietly wrong.

So three things stop and become `intake_items`:

- **`NEW_VESSEL`** — a hull with no match. Matching is **IMO, then name (current or former),
  then nothing**, each exact: "ATLANTIC" matching "ATLANTIC BREEZE" would file one owner's
  position against another owner's ship and nothing downstream would question it. A third,
  inexact tier runs only after the first two fail and only *suggests* — hulls whose deadweight
  is within 5% or whose name starts the same, each carrying its figures, so linking is a click
  rather than a search. Accepting creates her; linking to an existing hull also files the name
  the email used as an ex-name, which is what stops the next circular asking again.
  **Where an ex-name cannot carry it, `intake_vessel_aliases` does.** Two hulls on this desk
  are called PHANTOM and neither has an IMO, so the name tier finds two rows and treats that
  as no match — correctly, since picking one would file an owner's position on another
  owner's ship. Answering it could record nothing: the name the email used is the one she
  already carries, so there was no former name to file, and filing it anyway would have said
  something false about the other PHANTOM too. The reviewer pointed the item at the right
  hull on three separate mornings and the fourth asked again. An alias is deliberately **not**
  a former name and must not be folded into that table: a former name is a fact about the
  *ship* and true for everyone, while this is a fact about one correspondent's vocabulary —
  which is exactly what can settle a name two hulls share, ambiguous in the fleet and
  unambiguous in one broker's list. It is written by linking, by creating her, and by "not
  this ship — create her", and it is asked **last**, only where the exact tiers found nothing
  or found too much, so a broker's habit can never overrule a hull's own name. One hull per
  firm per name, replaced rather than added to, because an owner sells a ship and takes the
  name to the next one.
  **Placeholder slots are not ships.** A name that is TBN, TBA, TBC, TBD, NOMINATED or "to be
  nominated/named/advised" as a whole word (`IntakeResolver.isPlaceholderName`) is skipped at intake
  with no IMO, so it raises nothing and files nothing; a legacy hull with that name and an IMO
  still goes through. The reweigh pass closes any waiting placeholder NEW_VESSEL as REJECTED.
  **Discard memory:** a name a reviewer rejected as a ship to create is not raised again for 180
  days (`rejectedNewVesselSince`), because asking every morning is the noise the queue exists to stop.
  **One pending particulars question per vessel** is enforced on the conversion path as well as the
  email path, and the reweigh pass folds any extra ones into the oldest; a particulars item with
  every row already settled is closed ACCEPTED rather than left as an empty card in Needs review.
- **`VESSEL_FIELDS`** — she is on file and the email disagrees. One item per vessel per email,
  accepted whole or per field. Gap fills are *not* queued: an empty column is written straight
  away, on the importer's rule that a matched record is never overwritten, only gap-filled.
  **A stored `0` counts as empty** — the older rows say "not on file" that way, and reading it
  as a figure made "DWCC 0 t against 6,750 t" a question for a human, thousands of times over.
  Numbers compare with half a percent of slack and text loosely ("2x30T CRANES" is "2 x 30 t
  cranes"), because a queue that fires on a broker's rounding is a queue nobody reads.
  **One pending item per vessel, however many emails raise it.** The question is about a
  hull rather than about an email: a broker re-sends his list on Monday and again on
  Wednesday, two brokers carry the same ship, and every arrival used to produce its own
  row — so the queue showed one vessel three times and answering one left the others still
  asking. A second email merges into the waiting item instead, union by field with the
  newer reading winning where both speak, and every arrival kept in `intake_item_sources`.
  That table is `cargo_sources` again and for the same reason — one record several brokers
  describe — and it is what lets the drawer offer each original email to read and each
  sending firm to attach to the hull, in its own chosen capacity. Exact suppression was the
  old answer and was too brittle to be one: FOX came back twice over a single reworded
  word, "GENERAL-DRY CARGO VESSEL / DOUBLE SKIN/BOX" against "GENERAL-DRY CARGO VESSEL",
  every other figure identical. Loosening the comparison would not have helped — those two
  strings genuinely differ — because the mistake was treating it as two questions.
  Only *pending* items merge: an answered question is history, and an email disagreeing
  afterwards is a new question about a record that has since been decided.
  **A hull the lookup identifies afterwards merges the same way**, and until it did the
  conversion was a hole straight through this rule. A name nothing here carries raises a
  `NEW_VESSEL` item; the lookup finds her number on a hull on file and
  `IntakeHousekeeping#convertToFieldsReview` rewrites the item — and because it is no longer a
  pending `NEW_VESSEL`, the next copy of the same list is not recognised as a repeat, raises
  a fresh one, and that converts in its turn. FELIX stood in the queue three times over,
  MAGDALENA three times, C.EPSILON twice. The conversion now folds into the question already
  waiting instead: V21's rule at runtime, the reading merged into the oldest waiting question,
  the arrivals carried onto it, and the redundant item closed as merged into it.
  **An answer is remembered, and until it was the queue asked the same question daily.**
  Merging only covers arrivals that reach a question still waiting; once it is answered the
  item closes, and the next morning's copy of the same list raises the same disagreement
  again. ANGORA asked about JELENA's bale four days running. So an answer that leaves the
  email as wrong tomorrow as it is today writes `intake_field_decisions` — a row left
  unticked (`KEPT`) or one the reviewer overrode (`CORRECTED`) — and a later reading of that
  value from that firm is dropped before an item is raised. **Accepting writes a row too
  since V28** (`ACCEPTED`), and every answer that moved the record stores what it held
  (`replaced_value`): tomorrow's list from that firm agrees anyway, but the next broker still
  carrying the old figure used to raise the same pair the other way round — CARLOW was asked
  seven times over two figures that way. Dropping is scoped to the correspondent, which is the
  judgement in it — that one broker is wrong about her bale says nothing about the next one.
  What another firm reports is *weighed* instead (below). The value is stored as it was *compared* (a
  capacity already in m³, no unit on it) and matched back through the same half-percent
  tolerance, so a broker who re-rounds on Wednesday is still reporting Tuesday's figure.
  **A third answer, beside the record and the email: correct the row.** A list is regularly
  wrong in a way that does not make the record right, and answering that used to mean
  discarding the item and then going to edit the hull — the half that gets forgotten. The
  typed value is read into the field's own type (a value that cannot be one is refused by
  name, never skipped), written through the same writer an accepted value uses, and recorded
  as a decision so the email's own figure stops coming back. The drawer drops settled rows on
  the **detail call only** — it costs a query per item, and the list row prints one line.
  **Every row is then weighed, and most repeats are minor rather than asked**
  (`VesselReviewPolicy`). `vessel_field_reports` keeps every figure every firm has reported
  for every particular — one row per hull, field, firm and value, with first/last seen and a
  count, agreeing with the record or not. A row is *minor* when the desk has already moved
  away from that value (kept the record over it, or replaced it) unless two or more firms have
  reported it since; when the difference is a rounding (`VesselFieldDiff.smallDifference`: 2%
  DWT and draft, 3% DWCC and capacities, a build year one apart); or when two or more *other*
  firms, heard in the last year, report what is on file and outnumber this value. Name and IMO
  are always asked. Nothing is dropped by weighing: an item whose rows are all minor is
  `intake_items.minor` and waits on the Intake tab's **Minor updates** sub-tab, off the
  Needs review count, with minor rows starting unticked and their reason printed beside them.
  The flag is recomputed when another arrival merges in and by a timed pass every half hour
  (`IntakeHousekeeping.reweighPending`, from `IntakeReconcileRunner`), because the record moves on
  its own. Not every tick: the pass reads in proportion to the queue, and on a metered database that read is
  billed as network transfer (see "Database transfer" below).
- **`COMPANY_DETAILS`** — the firm that signed it, against the firm on file. Every circular
  ends in a full style, and it is the one part of the mail that is *about the sender* rather
  than about the market; the contacts database goes stale in exactly that place while the market
  keeps posting its current details through the door. Raised from mail as well as from a board,
  because the same document goes stale the same way through either door. **Silence is the normal
  answer and it has to be**, or a signature arriving with every list would bury the other three
  kinds inside a week. Three things keep it quiet: a firm whose record already holds everything
  the block says raises nothing (which, after the first answer, is every regular correspondent
  for ever); **one pending item per firm**, on `intake_items.company_id`, or on the name as
  signed for a firm not on file yet; and **a discarded reading stays discarded** — the payload
  carries a fingerprint of what the block actually said, so only a signature that has *moved*
  comes back. Our own outgoing mail is skipped on `mail.ownAddresses`, the same list the cargo
  sources screen filters on: the sweep reads the Sent folder, and a queue asking whether to
  create the firm you work for is a queue with an obvious bug in it. Accepting is the paste
  modal's own card (`CompanyStyleCard`) posting to `POST /intake/items/{id}/company`, which
  delegates to `IntakePasteService.acceptCompany` — the same service, so a signature is allowed
  to write exactly the same things whichever screen reviewed it: only what was ticked, nothing
  flagged main or `circ`, notes appended rather than replaced.
  **The waiting item is an aggregate, not the newest signature.** Each further email from the
  firm is folded in (`CompanyStyleIntake.aggregate`): every person and address any of its mail
  has carried, the newer reading winning a field where two speak, compared again on the whole;
  `seenStyles` keeps every fingerprint so a discard suppresses all of them. **It is minor unless
  the name or an email address changed** — a new firm, a real rename, or an address the firm does
  not have; a website, a city, a phone or a new face is minor. "Renamed" is `CompanyMatcher.sameFirm`,
  which ignores legal forms, trade words (chartering, operations, lines…), punctuation and the office
  a name is written with, and counts a name containing the one on file as the same firm: "Steel&Bulk"
  and "STEELBULK", "Damarax Chartering" and "Damarax", "Bermuda Shipping -Istanbul" and "Bermuda
  Shipping" are not renames. **A minor one is not in the Intake queue at all** — it is excluded from
  the lists and the counts (`countPendingMinorUpdates`), stays PENDING, and is a mark on the firm:
  `CompanyResponse.correspondenceUpdate` (any pending company question, minor or not), the companies
  list's `correspondenceUpdate=true` filter, and the company's drawer, which asks
  `GET /intake/companies/{id}/pending` and, while the aggregate would still change something, shows
  **Update from correspondence**, opening the same item drawer (`CorrespondenceUpdate`). A minor item
  that a later arrival makes non-minor is the same row, so it reappears in the queue by itself.
- **`CARGO_MERGE`** — a cargo that looks like one in hand. The test is a set of **anchors**
  (`CargoMatcher`), each agreeing, abstaining or objecting, any objection ruling the pair out:
  commodity and load point must agree; discharge point, quantity (within 20%), laycan
  (overlapping with five days' grace) and charterer may abstain but may not object. **An absent
  field abstains** — a cargo email is mostly silent. A candidate is **certain** and merged on
  arrival, with no item, where either the sender is already a source of that cargo and quantity
  is within 5% or the discharge point agrees — a broker re-sending his own enquiry with the same
  figure or the same discharge is the same enquiry, and laycan overlap alone does not qualify,
  because one broker can carry two parcels from one port in one window — or the sender is a
  source and two of {quantity within 5%, discharge point, laycan} agree, or all three agree *and*
  the load point agrees at port level. Everything else is **probable** and is asked, because two
  firms working one cargo and two firms with similar cargoes look alike from here. A merge of
  either kind gap-fills and leaves every disagreement alone — neither broker is the charterer, so
  there is no reason to believe the second over the first — and the arrival stays on the cargo as
  a source, a certain one noting "Merged on arrival" with its anchors. **One pending item per
  candidate cargo**; later sightings join it as sources, and answering it puts every one of
  them on whichever cargo the answer names.

  **A probable question is minor, and is answered on the cargo it is stacked on.** It does not
  hold up Needs review — the minor flag is set when it is raised and when a later sighting joins
  it. The cargo's drawer lists its waiting merges (`GET /intake/cargoes/{id}/possible-duplicates`),
  each with the reading it arrived with, why it was raised, and its sources. The reweigh pass
  (`IntakeHousekeeping.reweighPending`, the same timer as the vessel and company questions) re-runs the
  anchors on each waiting merge against its cargo as it stands: one that has become CERTAIN is
  merged there and then, gap-fill only, and its answer notes "Merged automatically" with the
  anchors; one whose cargo is no longer recognised on arrival (fixed, failed, withdrawn) is left for
  a person. The pass reads the waiting merges and their own cargoes by id, never the cargoes table.

**A position that repeats is a re-confirmation, not a new row.** An identical reading from the
same reporter against a row still LIVE moves that row's `reported_at` forward — and only
forward, so a swept backlog cannot make a fresh reading look stale. Anything differing by so
much as a date is a new row superseding that reporter's previous one, which is the existing
rule. Twinning every repeat would make a hull's history a record of Mondays rather than of
openings.

**`cargo_sources` is why a merge is safe.** A position is already one row per report carrying
its reporter, and Open Fleet collapses them per hull — the sources are the rows. A cargo is
one record several brokers describe, so the provenance moves to its own table: one row per
arrival, kept through the merge, which is what answers "who else is working this". **The
cargo's own drawer opens them**: a figure on that screen is a broker's typing, and the only
thing that settles whether it is right is what he actually wrote — with a picker when several
sent it, since a merged cargo is exactly the case where which of them said what is the
question. `components/OriginalEmail` is shared with the Intake tab and takes a neutral list,
because the two features keep provenance in different tables with different column names.
Cargoes predating `cargo_sources` have only `source_mail_message_id` on the cargo itself, and
the button falls back to it rather than being missing on the oldest rows. Not behind the
parser switch, for the reason the endpoint is not: a merged cargo's sources are part of the
cargo.

The sweep is on a timer whose interval, batch size and **lookback window** live in
`app_settings` and on the Settings tab, not in the environment — they are knobs turned while
watching the queue. **0 turns the timer off and leaves "Parse now" as the only way in, which
is a supported way to run it.** The lookback (30 days by default, matching
`IMAP_INITIAL_DAYS`) is what stops the first run reading a mailbox's whole history: a
year-old position list is not information — the ship sailed and the cargo fixed — so parsing
it spends GPU to put rows on Open Fleet that are wrong by construction and look right until
somebody offers the ship. 0 removes the limit. **Mail counts from when it reached us, never
from further back than twice the lookback**: a message is in the window when its server received
it since the cutoff, or when it was *synced* since the cutoff and is younger than 2N days. On
2026-10-19 forty-two circulars dated the 12th, synced on the 16th after an outage, had aged out
of a 7-day window the day the sweep came back, and nothing on screen said so. The floor keeps
the first sync of a mailbox, all of it synced "today", from being read whole. Board posts have
no sync to be late about and keep the plain cutoff. The header count and the sweep's own queue are
computed from one resolved snapshot of these, or the screen would say "0 waiting" above a run
that then read twenty. A ticker checks
the clock every minute rather than Spring binding `fixedDelay` at startup. `EmailParseRunner`
is a bean of its own so its per-message transaction is not a self-invocation, the same split
`MailIngestService` makes; one transaction per message, never one per sweep. A sweep stops at
the first unreachable-server error rather than spending forty timeouts discovering the same
thing.

**The sender's company can be attached to the hull from the review item**, in a chosen
capacity (`owner`, `exclusive_broker`, `broker`). **"Not this ship — create her" asks the
capacity while creating her**, because the hull it creates has nobody on her at all and the
firm that sent the list is usually the answer to who works her — the card that would have
recorded it sits below a drawer that closes the moment she exists. Asked rather than
assumed, with "create her without linking" as a first-class answer beside it: sending a
position list is not evidence of ownership, so there is no capacity safe enough to default
to. Still two writes with two change sets, the same split the web figures keep. Where
several emails raised the item, `companyId` picks which sender — it must be one of the
item's own, since attaching an unrelated firm is a decision about the ship and belongs on
her record. The ordinary case is a position list from a
broker who is not the owner on file, and that the broker works her is worth keeping — it is
who to ring about her. Its own endpoint, delegating to `VesselService.setLink` so the Intake
tab and the vessel screen cannot drift into two notions of what a link is, and the capacity is
chosen rather than assumed because `owner` displaces whoever is on the record.

**Pasted text is read the same way and written the opposite way.** "Paste text" on the Intake
tab (`POST /intake/paste`) sends a cargo offer, position, vessel description or company style
through the same client, prompt, resolver, duplicate test and vessel gap-fill as the sweep —
and writes nothing. The sweep files what only adds because nobody is watching; here somebody
pasted the text a moment ago, so every part comes back as a draft in the shape the ordinary
forms send (`CargoRequest`, `VesselRequest`, `VesselPositionRequest`) and is saved through
those forms with the text beside it (`FormWithReference`). The importer's arrangement again:
nothing stored between reading and saving, and an abandoned paste costs nothing.

- **The company block is the model's where it gave one, the shape reader's otherwise.**
  `CompanyStyleReader.readWithModel` takes the V3 parser's `company` reading - it settles what
  shapes cannot: which line is the firm, whose mobile is whose, a job title against an
  honorific - and keeps nothing the text does not contain (every email, every phone's digits,
  every name and city checked against the text; a person dropped takes their lines' ownership
  with them). An empty reading, an older model and a model server that is down all fall back
  to the shape reader, which reads addresses, phones and websites by their shape. A run of digits is a phone only behind a label or written with `+`/`00`,
  or every IMO and dotted date would be one. A mobile or direct line is a person's; the office
  line and the fax are the firm's even inside one person's signature.
- **`CompanyMatcher` proposes and never picks:** same email, same name, same phone (last nine
  digits), same mail domain or website — never a webmail domain — then a similar name. The
  resemblance test strips trade words as well as legal forms, because "Shipping & Chartering
  GmbH" reduces to "chartering" otherwise and every chartering firm on file contains that.
- **A company on file changes only where ticked.** `POST /intake/paste/company/compare` sets
  the text against the record — differing fields, which person on file each parsed person
  appears to be (full name, or surname and initial as a flagged suggestion), which addresses
  it already has — and the accept (`POST /intake/paste/company`) overwrites only what comes
  back explicitly: a field in `companyChanges`, an `existingPersonId`, an `existingContactId`.
  Everything else only adds, addresses already on the company are skipped, notes are appended
  rather than replaced, and nothing is flagged main or `circ`. Those updates are written onto
  the managed entities rather than through the services' whole-record `update`, which would
  clear every field the paste did not send; the audit listener records them all the same.
- **Tests carry no correspondent's details.** The reader's samples copy the layout of real
  signatures and nothing else — invented firms, people and `.example` domains — because a test
  file is published with the repository.

**Where the code is** (`service/parser`). `IntakeService` decides what an arrival means and is
the only class that raises an item. It leans on `IntakeArrivals` (who told us), `IntakeRecords`
(writes to positions, vessels and cargoes) and `IntakeItems` (the items themselves: save, merge,
close). A person answering an item is `IntakeReview`. The timed passes behind
`IntakeReconcileRunner` are `IntakeHousekeeping`: reweighing, late sender attribution, hulls a
lookup identified. The endpoints are four controllers under one `/api/v1/intake` path: paste,
sweep, review and settings.

### Looking a hull up on the open web

`V17`/`vessel_lookups`. When a circular names a ship and no IMO — which is nearly always — and
this database has no hull of that name either, the desk's own answer is to type the name into
a ship database and read the number off. `VesselLookupService` automates that: one search per
question, the candidates it returns, and a person deciding which if any is her.

**Off by default (`LOOKUP_ENABLED`), and the reasons to leave it off are real.** The only
implementation reads a public search page: the site's terms do not invite it, the parse depends
on somebody else's class names, and the traffic lands on a server this desk does not pay for.
That was chosen over the paid APIs (£100–£700 a month) deliberately. What follows from it is
the care taken elsewhere — one request at a time process-wide, a configured gap between them,
a cap per pass, and `VesselLookupProvider` as a port so the trade stays reversible: an API key
arrives, one class is written, one setting changes.

- **Her own record can ask too, and only on request.** The queue searches because an email
  raised a question; most hulls here were never the subject of one, and a ship opened to be
  worked on is exactly where somebody notices her IMO is blank. Same search, same scoring,
  same card — one implementation, or the same confidence figure would mean two things
  depending on which screen printed it. `vessel_lookups` needed no migration for it: the
  unique index on `intake_item_id` is partial, so a row belonging to a vessel rather than to
  an item was already a supported shape. The vessel's card reads only lookups with no intake
  item behind them, because a search a circular prompted three weeks ago is not something
  somebody just ran. The timed pass still works the review queue and nothing else — a sweep
  over four thousand hulls is precisely the traffic this feature is careful not to send.
  `GET /vessels/lookup-status` answers whatever `LOOKUP_ENABLED` says, like the intake and
  analysis status endpoints, because a screen has to know whether a card exists before it can
  decide not to draw it.
- **A hull is looked up because somebody has to answer a question about her**, never because
  an email mentioned her. That is the cost control: a circular naming eighty ships produces a
  handful of review items and only those are searched for. A pass runs on a timer, and after
  every sweep that raised anything, so the answer is on the screen before the item is opened;
  the drawer also has a button.
- **Only five fields can be written**: IMO, DWT, year built, flag, type. Draft, capacities,
  gear and fittings are deliberately absent — a tracking page's draught is the AIS-reported
  *loaded* figure and the column it would land in is a design maximum, which is invisible and
  wrong in the direction that loses cargoes. **The type is written as a category and never as
  the source's prose**: vesselfinder says "General Cargo Ship" and "Bulk Carrier", and
  `LookupFields` puts each through `VesselTypes.canonical` before it is offered or written,
  dropping a wording that names no category rather than guessing at one. Writing the prose
  straight through is how the column filled with one-off descriptions in the first place, and
  it would have been the one door left open after `VesselFieldDiff` stopped comparing type at
  all.
- **The name is not evidence.** It is what was searched for, so a candidate agreeing on it is
  the query coming back. `LookupMatcher` scores name (2), build year (3), deadweight (3) and
  flag (1), and separately reports whether anything *beyond the name* agreed. A name-only
  match scores 100% and is flagged uncorroborated; with more than one candidate it is refused
  outright, as are ties.
- **A number already on a hull here converts the item rather than advising about it.** An IMO
  is identity: two records carrying one are one ship, with no judgement in it. So a
  `NEW_VESSEL` item whose lookup returns a number this database holds is not a question about
  creating a ship — it is a question about her particulars, and it is rewritten into one
  (`VESSEL_FIELDS`, `matchedBy = LOOKUP_IMO`), with her position filed on the hull because
  that is an *add* and the perishable half. Seventeen of forty-one hulls waiting in the queue
  were that. The rename then reads as an ordinary row — "Name: CELIA → LIUDMILA" — for a
  person to accept, and the former name is written by accepting it rather than by the
  conversion: that is a claim about identity which steers every future match. It runs on its
  own pass (`IntakeReconcileRunner`) because the two answers arrive hours apart, and because
  the lookup service writing items would be a dependency cycle.
  **A converted item is scored on the facts the search actually had** — the email's alone,
  since the hull was not known to be hers until the number came back. Scoring against her
  record would credit the search with corroboration it never earned, which is this feature's
  standing failure in the other direction: LIUDMILA matched on the name and nothing else, and
  CELIA's record agrees with the candidate about three more things the search never saw.
- **The best thing it does is find a rename.** The search returns an IMO; that IMO is already
  on a hull here under the name she carried three owners ago. Without it she is entered twice.
  `ux_vessels_imo` is a *partial unique index*, so writing a number another vessel holds fails
  — caught and reported as what it is ("IMO 9195470 is already on GEISE — that is the same
  hull under another name"), not as a constraint violation.
- **Applying is its own action with its own change set**, separate from accepting the email's
  figures. Two origins, two writes, so the History tab reads
  `DWT 0 → 6,977 · Web lookup (vesselfinder) IMO 9014561 — <url>`. Folding them together would
  save a click and lose the only answer to "where did this figure come from".

Nothing in `parsed_emails`, `intake_items`, `intake_field_decisions`,
`intake_vessel_aliases` or `cargo_sources` is audited — they are machine
writes and each is already a record of its own event. What a person *decides* is, because
accepting writes to `Vessel` or `Cargo`, with the change set named so a merge reads as one
event.

### Feed: outside sources summarised by the local model

`V24`/`feed_*`. The market is talked about in Telegram channels, trade-press feeds and a couple
of public boards where brokers paste their circulars; the Feed tab reads those on a timer and has
the email parser's model write **one summary per selected topic**.

**WhatsApp channels are not a source, and that was researched rather than assumed.** A channel's
public page (`whatsapp.com/channel/<code>`, and each post's own link) carries a name, a description
and a follower count and nothing else; every tool that reads the posts — whatsmeow, Baileys,
whatsapp-web.js, WAHA — is a linked device on a paired phone number, and the "no login" SaaS ones
are the operator's numbers. The desk chose not to run a number for it. Telegram is a source
because `t.me/s/<handle>` is Telegram itself publishing a public channel's posts as a page.
Hellenic Shipping News is not one because it answers 403 to anything but a browser and its
robots.txt says `ai-train=no, use=reference`: the reader names itself (`FEED_USER_AGENT`) and a
source that refuses that is dropped, not worked around.

- **A source can be read twice over, and is fetched once.** A desk's `feed_intake_subscriptions`
  row marks a board whose posts the *parser* reads as circulars — ship.gr's two pages are exactly that, and
  a trade-press feed is not, since running the extraction model over a news article spends GPU
  to produce nothing. It is separate from `enabled`, which is whether the page is fetched at
  all. One fetch, one stored copy of each post, two readers of it: a second source at the same
  address would read somebody else's server twice for the same bytes. It also means the fetch
  timer runs when `FEED_ENABLED` is off but the parser's timers run
  (`ParserAvailability.runsTimers`: a local model) and a board is subscribed — otherwise the
  Intake queue would be permanently empty with nothing on screen saying why — and then it reads
  **only the subscribed boards**, never every enabled Telegram channel and RSS feed. On the hosted
  instance both switches are false, so it fetches nothing. Deleting a source that still has unanswered Intake questions is refused, because the
  delete cascades through its posts to the parse records and the items behind them; disabling
  is the reversible way to stop a board.
- **The Feed is switched off for now, on both deployments (`FEED_ENABLED`, which replaced
  `FEED_ANALYSIS_ENABLED`).** Off, the tab and its settings card are gone and its own endpoints —
  items, topics, summaries, fetching every source, `detect-context` — answer 404. What Intake and
  Analysis read stays: the source list and its subscriptions (switched on the Intake tab), a stored
  post by id (`GET /feed/items/{id}`, "the original post"), the parser keys and the settings, which
  hold the board fetch interval (shown on the parser's card meanwhile).
- **Readers are by kind, not by site.** `RssReader` (RSS and Atom through Jsoup's XML parser — no
  feed library) and `TelegramReader` serve every feed and channel; `WEBSITE` hands the page to the
  `WebsiteParser` its `parser_key` names (`ship-gr-board`, `shipoffer`). A new site is one class. A
  reader returns what the page shows, seen or not — telling new from stored is `FeedFetchRunner`'s
  job against `(source_id, external_id)` — and reads **outside** the transaction, because a
  Telegram channel paged back with pauses is seconds of network nobody should hold a connection for.
- **Unlike the parser sweep, one failing source does not stop a fetch.** Every source is a
  different server; t.me being slow says nothing about ship.gr.
- **`FeedLlmClient` is a sibling of `EmailParserClient`, not a reuse.** That client's prompt,
  schema and Date/Subject turn are pinned to the extraction measurement; a summary wants none of
  them, and the schema would make prose impossible. The chat call goes through Spring AI
  (`spring-ai-openai`), as the retrieval embeddings do, but not through the starter: the starter
  builds one model at startup from one key, while every address here is resolved per request, so
  models are built on first use and cached per URL and model name. `EmailParserClient` stays
  hand-written for the reason above, its request being the training measurement's exact bytes.
  llama-server's own `/tokenize`, `/props` and `/health` stay plain HTTP, since Spring AI has no
  model for them.
- **Summaries go to a different model, and that was measured, not preferred.** The address is
  the Feed's own setting on the Settings tab, with `FEED_LLM_URL` as its default, and the chain
  is three links: the setting, else that variable, else **the parser's endpoint as resolved** —
  not `PARSER_URL` as booted, or repointing the parser would leave the Feed quietly talking to
  the old box. What is reported as the configured value is the second link, because that is what
  clearing the field restores. Falling through to the parser's model does write prose on a short input — which is
  why it looked fine at first. On real feed batches it reported "no vessel openings" for a ship.gr
  position list full of them, answered "nothing relevant" to every Handysize batch, and, given the
  summary prompt on two items, wrote eight Danube–Med rates from $12.50/t to $16.00/t that neither
  item contained. The general model is unsloth's Q4_K_M of the same Qwen3-4B-Instruct-2507,
  unfinetuned, served by `chartering-ml/serve/docker-compose.general.yml` on :8091. An 8 GB card
  cannot hold both servers, so they are **swapped** — stop `chartering-llamacpp`, start the general
  one, summarise, swap back — and a parser sweep during the swap stops at its first message with
  nothing lost. The 409 below applies only when both features point at one server.
- **A summary run does not start while the parser sweep is running on the same server** (409):
  llama-server's slots share one KV cache, and two 7,000-token requests do not fit in 8,192.
  "The same server" is the two *resolved* endpoints compared, since both are now pointed by hand.
  A model name is inherited from the parser only where the address was inherited too — sent to a
  second server it names nothing there, which an Ollama refuses outright.
- **Every figure in a summary is looked up in the items it was written from** (`FigureCheck`) and
  the ones not found are listed under it. A flag, not a filter: a figure the model computed
  honestly will not be found either, and deleting it would be the tool deciding what a broker may
  read. No model call — string matching, so it holds whatever model wrote the text.

**Fitting the context window** is `FeedItemSelector` then `SummaryPlanner`, both pure and tested
with a fake token counter. Selection is the cheap half: exact duplicates by `content_hash`,
reposts by their opening, signature and contact lines cut, and an item must mention one of the
topic's keywords (the name's words when it has none), ranked by hits discounted by age. The
budget is the window less the rendered prompt, less the answer reserved, less 5%; counted with
llama-server's `/tokenize` and a deliberately pessimistic estimate where it cannot count.
**One pass whenever everything fits** — every intermediate step is a place to lose a figure —
else map-reduce: batches grouped by source (so notes can attribute), oversize items cut on
paragraphs then lines, notes condensed level by level until they fit, then the summary.
`maxCallsPerTopic` caps GPU time by dropping the lowest-ranked items, and **the number dropped is
stored and printed on the summary**, because a summary of twelve items out of forty reads exactly
like one of all forty.

The window (default 8,192, what chartering-ml serves), answer sizes, lookback, call cap, fetch
interval, **the model's address and name** and both prompts are `app_settings` (`FeedSettings`). The prompts are templates with
`{topic}`, `{keywords}`, `{today}`, `{period}`; an unedited prompt has no row, so a better default
reaches everyone who never changed theirs, and each summary stores the prompt it ran under.
Nothing `feed_*` is audited — machine copies of other people's pages, and documents about them.

### Auth

Accounts live in `users` (V30), each on one desk (`tenants`); a login name is unique across
the installation so the login screen stays two fields. There is **no self-registration** —
an administrator makes every account on the Admin › Users screen (`UserAdminService`), with
a password typed there or generated and shown once, and `must_change_password` forces the
person to choose their own before the server answers anything but `/auth/me` and
`/auth/change-password`. Roles nest: `USER` < `TENANT_ADMIN` (accounts on their own desk) <
`PLATFORM_ADMIN` (desks, and accounts on any desk). No role reads another desk's data.

`AUTH_USERNAME` / `AUTH_PASSWORD` (or `AUTH_PASSWORD_HASH`) only **seed the first account**
— a platform administrator on desk 1 — when `users` is empty (`UserBootstrap`), so an
installation that used the single environment credential keeps working. After that they are
not read, except that `AUTH_RESET_PASSWORD=true` re-applies them for one restart: the way
back in when the only administrator is locked out. Until an account exists the api starts
normally and refuses every login.

The JWT (`JwtService`, HS256 over `JWT_SECRET`) carries the user id, the desk and the
account's `token_version`, and nothing else. `JwtAuthFilter` reads the row on **every
request** and refuses a disabled account, a suspended desk or a version mismatch — a
password change or reset, a disable and a role change all bump the version, which is what
makes a stateless token revocable. The principal is `security/AuthenticatedUser`, an
`AuthenticatedPrincipal`, so `Authentication.getName()` is still the username the change log
and reply records were written with. Lockout counters are on the row, per account. Leaving
`JWT_SECRET` unset generates a key per boot, which logs everyone out on each restart.

Cross-desk access to an account answers **404, never 403** — "not allowed" would confirm the
id exists on somebody else's desk. A desk always keeps one enabled administrator, and nobody
disables themselves or changes their own role.

### One UI, two layouts

The same React tree serves a desktop and a phone; there is no second mobile app and no
mobile build. `responsive/useIsMobile` is the single source of truth — viewport width under
768px, the same number as antd's `md`, so the `xs`/`md` Cols in the filter forms and the
shell always agree about which layout is on.

Three pieces carry it:

- **`components/ResponsiveTable`** — antd's `Table` on a desktop, a list of cards on a
  phone. It takes the props `Table` takes plus a `mobile` prop describing the card
  (title/subtitle/fields/actions). A page keeps **one** set of columns and handlers; adding
  a column is adding it to both layouts. It also re-sends the active sorter with every page
  change, because `useTableControls` reads an empty sorter as "sorting cleared".
- **`components/FilterPanel`** — the filter card. Fields move into a bottom drawer behind a
  Filters button on a phone, with a badge counting what is set. Put the `<Form>` *outside*
  it: the drawer is a portal at the end of `<body>`, and only a Form above it in the React
  tree still reaches those fields. It owns Search and Reset — pages no longer spell them.
- **`components/AppLayout`** — the sider becomes a header, a nav drawer and a bottom tab
  bar (Dashboard / Vessels / Companies / People / More).

`src/index.css` is the only stylesheet, and holds just what inline styles cannot express:
media queries, and overrides of antd's own class names. Two things there are load-bearing —
every fixed Drawer/Modal width is capped centrally (antd does not clamp them, so a
`width={720}` drawer hangs off a 390px screen), and inputs are forced to 16px on phones or
iOS Safari zooms in on focus and never zooms back out. That override needs `!important`:
antd v5 emits `.ant-input.css-<hash>`, two classes, and loses to nothing less.

The control width cap in that file is **not** a general safety net, whatever it looks like.
A percentage max-width only bites when the parent has a width of its own, so it works
inside a Form.Item in a Col and does nothing inside an antd `Space`, where it resolves
against an item sized by its own content. Give a wide control in a Space an explicit
mobile width at the call site — that is why the Mailbox search box takes a row of its own
on a phone rather than trusting the stylesheet to rein it in.

### Where a record's dangerous actions live

Delete, ban, confirm and "has left the company" sit in **`components/RecordActions`, a
section at the foot of the record's edit form** — not in the list row and not in the drawer
header. A list of a hundred people with a Delete on every row is a hundred chances to
remove one from a screen you opened to read; the edit form is the one place you arrive at
by saying you mean to change this thing. Lists and drawers keep an Edit button and the tags
that explain the flags, nothing that writes.

They are **not part of Save** — each fires its own endpoint on click, and the note above
them says so. A form holding a record therefore keeps its own copy of it (`record` state)
and updates it from what those endpoints return: the `editing` prop is a snapshot of the
clicked row and does not move when a flag does. Which controls appear depends on the
record — a person has no confirm or ban flag and brings the left-the-company toggle
instead; every record has Delete, and its confirmation names what else goes with it, which
means reading the FK constraints rather than guessing.

## Conventions

The code in this repo carries unusually long explanatory comments on the *why* of a decision
— especially where a simpler-looking alternative was rejected. Match that when touching those
files; a change that silently contradicts one of those comments is a bug report waiting to
happen. Follow the density and idiom of the surrounding code.

Some mechanisms have one shared copy. Use it rather than writing a private one, which is how
there came to be about forty-five:
- string checks are `service/Text`; its three to-null variants differ on purpose;
- a settings class's typed reads and writes are `SettingsStore`'s `readInt`/`readBounded`/
  `readText`/`put`/`putOrClear`;
- a per-desk background job with one worker is `tenancy/DeskRuns`;
- "this deployment has not set X up" is `NotConfiguredException`.

In the UI, a query more than one component asks for is one hook (`api/hooks.ts` or the
feature's `store.ts`), so its cache key cannot drift.

Secrets live in `.env` (gitignored) with `.env.example` as the annotated template. Note that
`.gitignore` covers `.env` but **not** `.env.bak*` — check `git status` before staging, and
never use `git add -A` in this repo.

### Coding rules

`.claude/rules/java-core.md` and `.claude/rules/java-testing.md` are the owner's general Java
and testing rules, copied unchanged from their personal `~/.claude/rules/` so that sessions
without that folder — the issue loop above all — work to the same rules. Claude Code loads each
when a file its `paths:` names is touched. Keep them byte-identical to the originals and change
them there first, or the two copies drift and nobody can say which one is the rule.

They are written for projects in general, and **this repository wins where the two differ**:
this file, then the code around the change, then the rules. They fill gaps — where the codebase
has no established answer, take theirs. Where it has one, the rules are not a reason to change
it, and a PR that "brings a file into line" with them is a regression. The known differences,
each one deliberate:

- **Layered, not hexagonal**: `controller` → `service` → `repository` under `com.chartering`
  (see Architecture). No `adapter/`/`application/`/`domain/` packages.
- **No `{Entity}ServiceApi` interfaces**: services are concrete `@Service` classes.
- **No MapStruct, one mapper**: `mapper/DtoMapper` maps every entity to its DTO by hand. No
  per-feature `*DtoMapper`/`*BodyMapper`.
- **Authorization is not `@PreAuthorize`**: roles are URL rules in `config/SecurityConfig`
  (`requestMatchers(...).hasRole(...)`), and a cross-desk id answers 404 rather than 403 (see
  Auth). A new admin endpoint gets its matcher there.
- **Tests are plain JUnit 5 + AssertJ + Mockito `when(...)`**, not BDDMockito, with no
  `// given / when / then` sections and no `@ActiveProfiles("test")`. Database tests extend
  `IntegrationTest` (Testcontainers, `pgvector/pgvector:pg16`, an ordinary role so row-level
  security is exercised) — never H2, which has neither pgvector nor the RLS policies.

What does carry over as written: response records with `@JsonInclude(NON_NULL)`, `ResponseEntity`
with an explicit status, `/api/v1/...` plural routes, `@Operation`/`@ApiResponse` on endpoints,
`PageResponse<T>` rather than `Page<T>`, constructor injection, `@Transactional` on the service
layer only, and Flyway for every schema change.

## Issue workflow
- Claude is started by automation when a human labels an issue `status:in-progress`. Do not pick up issues on your own.
- Read the issue fully, including comments.
- Create branch `issue-<number>-<short-slug>` from the default branch — unless an earlier run's
  `issue-<number>-*` branch is already on `origin`, in which case that run was cut off by its
  time or turn limit: continue from it, and do not redo what it committed.
- Implement until every acceptance criterion is met and the build/tests pass. Commit and push
  each unit as it passes validation rather than once at the end, because a run that is stopped
  keeps only what it pushed.
- Open a PR whose body contains "Closes #<number>" and a checklist mapping each acceptance criterion to what was done.
- Replace the label `status:in-progress` with `status:review`.
- If blocked or the spec is ambiguous: comment a specific question on the issue, replace the label with `status:blocked`, and stop.
- Never close issues, never merge PRs, never force-push.

**Review happens on the PR, by mentioning `@claude`** (`.github/workflows/claude-pr-comments.yml`).
A PR comment, an inline review comment or a review from the owner that contains `@claude` starts a
run on the PR's own branch: a change is made, validated, pushed to that branch and reported in a
PR comment naming each review comment it acted on; a question is answered without touching code;
an ambiguous request gets a question back. Same models, limits and foreground subagents as the
issue loop. It refuses PRs from forks, because a comment event runs with this repository's
secrets whoever wrote the branch, and it never edits the PR's title, description, labels or state.

### Orchestrator and workers

The loop runs on Opus 5.5 (`--model` in `.github/workflows/claude-issue-loop.yml`), and Opus is
the **orchestrator and final validator only**. The legwork — searching, reading, editing,
running builds — goes to **Haiku 5.5 subagents** (`CLAUDE_CODE_SUBAGENT_MODEL` in the same
file). Opus decides what gets done and whether it was done right; Haiku does it. The split is
cost and attention: Opus tokens go on the judgement, and a worker's file dumps never reach
Opus's context.

1. **Plan (Opus).** Read the issue and enough of the code to write good briefs — not to do the
   work while "exploring". Split it into units with one clear outcome, a bounded set of files,
   and a check that says it is done. Keep the judgement calls: design, trade-offs, which rule
   applies (see Coding rules), and anything ambiguous enough to be a `status:blocked` question.
   A unit that is a few tool calls is done inline — a cold worker costs more than it saves.
2. **Delegate (Haiku).** Agent tool, `model: "haiku"` always; `subagent_type` `Explore` for
   read-only searches, `general-purpose` for edits and commands; never `fork`, which ignores
   the model and runs on Opus. A worker starts cold, so its brief stands alone: the goal, exact
   paths, the sections of this file and `.claude/rules/` that apply, what not to touch, how to
   verify, and the report wanted back (files changed with a reason each, test output
   verbatim). Workers never commit, push, comment or change labels — those stay with Opus.
   Independent units go out in parallel; units touching the same files go in sequence.
3. **Validate (Opus).** A worker's report is a claim, not a result. Read the actual `git diff`,
   run the build and the relevant tests yourself, and check the change against the issue's
   acceptance criteria and this file, not just against the brief. A small defect is fixed
   directly; a larger one goes back to a worker with a sharper brief; after two failed
   attempts on one unit, Opus does it. Only then is that unit committed and pushed; the PR and
   the label wait for the last one.

The PR body says which units were delegated and what validation found and fixed, so a reviewer
can tell a checked change from a reported one.
