# Docukore

Multi-tenant SaaS platform for private medical practices.

## Overview

Docukore provides patient management, chronological medical records, consultations, appointments, prescriptions, simplified accounting and staff management for medical cabinets.

## Technology Stack

### Backend
- **Java**: 25 LTS (OpenJDK Zulu 25.0.4.1)
- **Spring Boot**: 4.1.2
- **Spring Modulith**: 2.1.2
- **Database**: PostgreSQL 18.7
- **Migrations**: Flyway
- **Build**: Maven 3.9.9 (via Maven Wrapper)

### Frontend
- **Framework**: Angular 22.2.7
- **Runtime**: Node.js 26.13.0
- **Package Manager**: npm 11.20.0
- **Language**: TypeScript (strict mode)
- **Styling**: SCSS

### Infrastructure
- **Local Development**: Docker Compose
- **Database**: PostgreSQL 18.7 in Docker

## Repository Structure

```
docukore/
├── backend/              # Spring Boot application
│   ├── src/
│   │   ├── main/
│   │   │   ├── java/
│   │   │   └── resources/
│   │   └── test/
│   ├── pom.xml
│   └── mvnw.cmd
├── frontend/             # Angular application
│   ├── src/
│   ├── angular.json
│   └── package.json
├── infrastructure/
│   └── docker/
│       └── docker-compose.yml
├── docs/
│   └── adr/             # Architecture Decision Records
└── CLAUDE.md            # Project instructions
```

## Prerequisites

- Java 25 LTS
- Node.js 26.x
- Docker and Docker Compose (for local database)
- Git

## Getting Started

### 1. Reuse existing PostgreSQL

Development and tests reuse the existing PostgreSQL **18.7** container `docukore-postgres`, named volume `docukore-postgres-data`, and mount `/var/lib/postgresql`. Never recreate/delete the container or volume, start Testcontainers, or run `docker compose up/down` for this workflow. If PostgreSQL is unavailable, report the blocker.

Use one ignored root `.env`; `.env.example` lists the supported keys. Preserve existing passwords. Normal Java startup loads the file, verifies/creates missing application roles and `docukore`, then starts Spring and existing Flyway migrations. It never resets existing data or initializes `docukore_test`. Bootstrap uses the existing administrator on maintenance database `postgres`, never the application datasource.

### 2. Run Backend

From the project root:

```powershell
.\run-backend.ps1 -Profile local
.\run-backend.ps1 -Profile hosted
```

No `-Bootstrap` is required. Direct Maven from `backend` discovers the root file automatically:

```powershell
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=local
```

Shared IntelliJ configurations **Docukore Local** and **Docukore Hosted** in `.run/` select the profile and file, not credentials. They use the same application main. LOCAL binds to loopback by default. Health: `http://localhost:8080/actuator/health`.

HOSTED configuration uses optional nonblank `DOCUKORE_HOSTED_<base key>` overrides in the same file. Host-side HOSTED launches use host-reachable URLs. The backend container selects `--docukore.env.context=compose` and four URL-only `DOCUKORE_COMPOSE_<base key>` settings using service hostname `postgres`, while inheriting the same credentials. Before an installed Linux deployment, configure the private B2 bucket and an explicit `DOCUKORE_DOCUMENTS_SCRATCH_ROOT` outside the application. Use the Linux override to mount that directory read-write across container replacements; see [Compose and packaged deployment](docs/environment-configuration.md#6-compose-and-packaged-deployment) for ownership and permissions. For an actual Linux hosted deployment only (not this project's no-new-containers verification workflow):

```sh
docker compose --env-file .env -f infrastructure/docker/docker-compose.yml -f infrastructure/docker/docker-compose.linux-hosted.yml up -d --build
```

Compose mounts the same `.env` read-only in both services. The PostgreSQL entrypoint adapter reads bootstrap credentials literally (including quotes, `$`, `#` and backslashes), applies nonblank HOSTED overrides, and delegates to the official image entrypoint with maintenance database `postgres`. Only a fresh volume receives that initial administrator; existing volume `docukore-postgres-data` remains authoritative and passwords are never rotated. Backend waits for PostgreSQL health before its Java initialization. Do not render configuration containing secrets.

Installed Windows configuration: `%ProgramData%\Docukore\.env`. A future launcher may set `DOCUKORE_ENV_FILE` or `-Ddocukore.env.file=<absolute-path>`; binaries and working directory need not be in the project. No EXE/installer/VM is built here. See [environment configuration](docs/environment-configuration.md).

### 3. Run Frontend

```bash
cd frontend
npm start
```

Open `http://localhost:4200`. On a fresh local installation, Docukore displays first-run setup. Create your doctor account, then sign in to see your account and sign out.

The `local` backend profile binds to loopback and enables one-time setup without email. Without it, deployment defaults to hosted mode: local setup is disabled and cookies require HTTPS. The frontend development server proxies relative `/api` requests to the backend so session cookies and Angular CSRF remain same-origin.

Use a 3–64 character ASCII username locally and a password of at least 12 Unicode characters and at most 72 UTF-8 bytes. Setup creates one installation owner only, not a cabinet or platform administrator. If users already exist when upgrading, setup stays closed. Doctor registration is available at `/register` (also linked from login) and email verification at `/verify-email`. Password recovery remains unimplemented. See the [registration manual checklist](docs/doctor-registration-frontend.md).

See [Task 4 authentication](docs/milestone-1-task-4-authentication.md) for API, security, verification and limitations.

## Build Commands

### Backend

```bash
cd backend

# Compile
./mvnw.cmd compile

# Run tests
./mvnw.cmd test

# Package
./mvnw.cmd package

# Clean build
./mvnw.cmd clean install
```

### Frontend

```bash
cd frontend

# Install dependencies
npm install

# Development server
npm start

# Build for production
npm run build

# Run all tests once (Vitest)
npm test -- --watch=false

# No lint script is configured; production compilation checks strict TS/templates.
```

## Portable local test and executable configuration

Test settings live in the same root `.env`. Ordinary startup never creates or resets the dedicated test database. When genuinely absent, initialize it explicitly through the packaged Java main (or the Maven equivalent), without Spring/Flyway startup:

```powershell
# From backend; explicitly requested test maintenance only
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=local "-Dspring-boot.run.arguments=--docukore.initialize-test"
# From root
.\run-backend-tests.ps1 -ValidateOnly
.\run-backend-tests.ps1 -Tests '*' -Goal verify
.\run-backend-tests.ps1 -Tests '<fully-qualified-class>#<method>' -Goal test
.\scripts\test-env-runner.ps1
.\scripts\test-backend-launcher.ps1
```

The test launcher sends only the five `DOCUKORE_TEST_*` aliases to Maven; administrator/mail/application credentials are excluded. Missing/blank/placeholder keys, malformed syntax, duplicate keys and non-test targets fail before the child starts. The runner uses `docukore_test_runner`; runtime uses `docukore_app`. No Testcontainers or new containers. Defaults select the full suite; use focused selectors for incremental changes. Output is redacted and saved under `backend/target/`. `-Bootstrap` is deprecated; it performs no test database initialization.

### Failure diagnostics and HTTP correlation

In LOCAL, test and HOSTED, backend stdout and the owner-only `diagnostics.log` receive the same classified
application diagnostic events. **Restrict access to stdout, container logs and any retained copies as strictly as to
the file**: both may contain clinical data, SQL and original exception traces. The ordinary application log is not
a third diagnostic destination. Patient Document events retain the operation, bounded provider/driver evidence and
original code locations without logging filenames, bytes, storage paths, provider handles or raw provider messages.

Set `DOCUKORE_DIAGNOSTICS_DIRECTORY` to a dedicated, absolute directory owned by the service account in the
installation `.env` (Spring property `docukore.diagnostics.directory` in tests). LOCAL/test default to
`logs/diagnostics`; HOSTED defaults to `/var/log/docukore/diagnostics` or `%ProgramData%\Docukore\diagnostics` on
Windows. Pre-provision a writable directory for a native service. The supplied Compose layout persists the Linux
default in a dedicated volume outside the replaceable `/app` directory. An override in Compose needs a matching
persistent mount. The appender restricts the directory and file to the service identity and appends, not truncates.

Correlate an API failure using `X-Request-ID`: the JSON `requestId` and `correlationId` are the same server-generated
UUID. HOSTED returns the public error contract, not the backend trace. In a dedicated **fictional-data-only** LOCAL
launch, the Java argument `--docukore.diagnostics.fictional-data=true` enables a `diagnostics` object on failures
with an original exception: exception type, stack trace, and a message when safe for that operation. Tests must
opt in explicitly as well. The Angular interceptor prints those fields, the status, public code and identifiers;
it does not print the request or the whole response. The option is not
a PowerShell launcher switch and is rejected at HOSTED startup. Business audit history is unchanged.

### Hosted verification email

Set `DOCUKORE_MAIL_PROVIDER=GMAIL_API` or `RESEND` explicitly; HOSTED startup rejects a missing/unknown provider or incomplete selected-provider configuration. LOCAL does not bind provider credentials or construct mail HTTP/OAuth clients, even if unrelated mail settings are invalid.

Gmail uses the central administrator-authorized sender, not Google login for doctors. Only `gmail.send` is requested. Keep the Web Application client ID/secret/sender in ignored root `.env`, then run **manually** from project root:

```powershell
node .\scripts\authorize-gmail.mjs
```

The one-time loopback callback is exactly `http://127.0.0.1:8765/oauth2/callback`; the command validates state, browser binding, PKCE and the granted scope before atomically storing the refresh token in `.env`. It sends no email. Start HOSTED afterward with `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\run-backend.ps1 -Profile hosted`. The trusted reachable HTTPS `DOCUKORE_SIGNUP_APPBASEURI` remains required and is not supplied by the application. Until configured, signup records delivery failure and cannot bypass verification. See [Gmail integration and manual checklist](docs/gmail-verification-mail.md).

#### Resend alternative

| Purpose | Spring property | Direct environment variable |
| --- | --- | --- |
| API key | `docukore.mail.resend.api-key` | `DOCUKORE_MAIL_RESEND_APIKEY` |
| Sender | `docukore.mail.resend.sender` | `DOCUKORE_MAIL_RESEND_SENDER` |

Spring's direct environment binding removes hyphens: use **APIKEY**, not `API_KEY` ([Spring Boot external configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html)). The sender is passed as Resend's `from` address. Both values must be configured for transport use; the current application defines no `RESEND_API_KEY` or `RESEND_FROM` aliases. Store the workstation's Resend key privately in the ignored root `.env` under `DOCUKORE_MAIL_RESEND_APIKEY`; never copy it into documentation, templates, logs or source. Configure `DOCUKORE_MAIL_RESEND_SENDER` separately with a verified sender before enabling mail. `.env` is plaintext local configuration: limit access and use a managed secret store for deployed environments. `.env.example` has placeholders only.

Java binds selected provider settings from the single file; LOCAL ignores provider values. The launcher only selects a file and profile, never copies secrets into arguments or persistent environment. Gmail authorization remains the refresh-token writer.

### Future packaged executable contract

The installer establishes PostgreSQL and its initial bootstrap account, writes the private `%ProgramData%\Docukore\.env`, and launches the packaged application. Automatic Java initialization is included in the normal JAR main. Apply restrictive file ACLs and arrange PostgreSQL service readiness; EXE, service packaging and live VM deployment remain future work.

## Database

### Connection Details (Local Development)

- **Host**: localhost
- **Port**: 5432
- **Database**: docukore
- **Runtime login**: `docukore_app`
- **Migration/provisioning login**: `docukore_migrator` (separate, not database owner)
- **Database owner/bootstrap administrator**: existing `docukore` (OID 10; never an ordinary datasource)
- **Passwords**: private only, no defaults; all credentials supplied in .env; existing role passwords are verified, never rotated

Bootstrap performs explicit bootstrap-owned database initialization and scoped object ownership/grants. It does not demote OID 10 or rotate existing passwords. Only `reset-development` explicitly recreates confirmed disposable development/test databases; it never recreates the PostgreSQL container or volume and is not exposed as a launcher switch.

### Migrations

Database migrations are managed by Flyway and located in:
- `backend/src/main/resources/db/migration/platform/`
- `backend/src/main/resources/db/migration/tenant/`

Platform migrations run automatically on application startup and use `flyway_schema_history` in the platform schema. Tenant migrations run during provisioning and use a separate `flyway_schema_history_tenant` in each cabinet schema. Restarting the app or replaying an already ACTIVE cabinet does not upgrade that tenant.

See the [Flyway migration audit](docs/flyway-migrations.md) for the complete SQL inventory, recorded development checksums, and existing-tenant requirements. The allergy and condition workflow requires tenant V13; permanent deletion requires tenant V14. Separately, platform V13 supplies deletion-permission delegation, and platform V14 adds narrowly scoped `READ_WRITE` grant management for Team & Access. Existing tenants below the required version need an explicitly approved migration rollout. Back up existing databases before upgrading. Backend integration tests use the existing dedicated `docukore_test` PostgreSQL database via `run-backend-tests.ps1`, never the development or production application database.

## Architecture

Docukore is built as a **modular monolith** with clear business boundaries:

- **Platform domain**: SaaS-level metadata, subscriptions, tenant provisioning
- **Medical cabinet domain**: Clinical data, patients, consultations, appointments

### Multi-Tenancy

Uses **PostgreSQL schema-per-tenant** isolation:
- One shared platform schema
- One isolated schema per medical cabinet
- Tenant resolution and schema selection handled by backend

Synchronous Hibernate routing, pooled-connection cleanup and authenticated active-membership cabinet access have focused verification, as does cabinet provisioning recovery. Membership alone does not authorize medical-record operations; permanent deletion has separate authorization and database prerequisites.

## Current Status

**Appointments & Agenda — Task 9.6.1 (2026-12-03): WP3/WP4 FRONTEND COMPLETE; ACCEPTANCE AND RELEASE PREREQUISITES OPEN.** The [implementation plan and execution record](docs/task-9-6-1-plan.md) records WP1/WP2 backend implementation and focused verification, plus the completed WP3 agenda UI and WP4 patient-record scheduling integration. The [WP4 completion report](docs/task-9-6-1-completion-report.md) records 161 passing frontend regression tests and a passing production build; these are dated automated results, not backend-connected browser acceptance or release sign-off. Real-backend persistence flows, browser keyboard/focus behavior, narrow viewport and Arabic RTL rendering, and conflict/lifecycle/DST/cross-midnight browser checks remain unverified. The narrow appointment-linked patient-deletion dependency is now implemented and verified under Task 9.5.8.1: existing appointment history produces a localized `409 PATIENT_HAS_APPOINTMENTS` and is preserved. This does not close the other Task 9.6.1 browser/release gates, tenant migration rollout or backup/rollback approval. Task 9.5.8.1's six acceptance criteria are complete and ready for the user's final sign-off as reconciled on 2026-12-04; that sign-off remains pending, and the product is not declared production-ready.

**Doctor-controlled permanent deletion / Team & Access — Task 9.5.8.1 (documentation reconciled 2026-12-04): IMPLEMENTATION AND SIX VERIFIED ACCEPTANCE CRITERIA COMPLETE; READY FOR USER SIGN-OFF.** The final December 3 production-bundle integration passed **144 browser checks, ten permission writes and all persisted clinical/history/audit assertions**; Maven reported **1 passed, zero failures/errors/skips**, and final Checkstyle reported **zero violations**. Earlier dated results remain: appointment compatibility **5 passed**, explicit backend regressions **52 passed**, focused patient-detail **41 passed**, full frontend **415 passed / 6 skipped**, and production build passed. Fresh task-scoped review found no Critical/Important findings; the minor diagnostic-artifact schema mismatch remains deferred and unchanged. Keyboard/focus, accessible-name, live-region, accessibility-tree and Arabic RTL evidence is recorded accurately; **manual screen-reader audio testing was not performed**, a disclosed limitation rather than an implementation blocker. The user's final sign-off has **not** been given. Earlier browser/compilation failures and the failed full-backend attempt (980 tests, one failure, one error, one skip) remain in the report; no clean full-backend or production-readiness claim is made. This December 4 update is documentation-only, with no tests, builds, browser automation or another review rerun. No active-cabinet migration or deployment was performed. See the [criterion-by-criterion closeout](docs/task-9-5-8-1-completion-report.md#acceptance-criteria-reconciliation--2026-12-04).

**Patient medical information backend — Task 9.5.7.1:** The revised contract covers cabinet-authorized listing, creation and editing of allergies and conditions, plus cabinet-scoped name suggestions. Deactivation retains history, and `UNKNOWN` allergy severity does not mean “no known allergies.” The full workflow requires tenant V13. Allergy verification and general medical-alert workflows remain out of scope; the later deletion work includes limited stored-alert lookup and removal. See the [API contract and tenant rollout](docs/patient-medical-safety-backend.md).

**Patient medical information UI — Task 9.5.7.2:** The production patient record includes allergy and chronic condition sections with free-text suggestions, separate entry lines, inline editing, and inactive history. Optional onset dates are supported for allergies only. See the [patient record workflow](docs/patient-medical-safety-backend.md#patient-record-ui-task-9572).

**Consultations — Tasks 9.5.6.1–9.5.6.4:** Consultation history, recording and inline correction are available in the Angular patient record. Recording/history require tenant V11; editing requires V12. See the [consultation API and workspace behavior](docs/patient-consultation-backend.md).

**Production Angular architecture — Task 9.5.5.1:** App now contains only the root outlet, with separate public and authenticated workspace shells and a lazy `/workspace/patients` placeholder. Existing authentication and language services are preserved; the prototype folder remains an unconnected visual reference. Production build passed without warnings. The full frontend run passed 92/94 tests; after correcting lazy-route test fixture timing, the affected file passed 16/16, giving 94 distinct passing results across runs. Changed frontend files pass Prettier; the full-source check still fails on 44 pre-existing prototype formatting issues. No patient API integration or backend changes. See the [architecture and actual verification record](docs/task-9-5-5-1-completion-report.md).

**Patient update — Task 9.5.4 (2026-11-25):** Backend-only `PATCH /api/patients/{patientId}` updates five editable identity/contact/note fields under READ_WRITE authorization and returns the existing detail DTO. Omitted fields preserve storage; optional nulls clear explicitly, including all birth components. Phone replacement retains history, and canonical unchanged phone is a no-op. Effective patient/contact changes and UPDATE audit are atomic. Tenant V10 adds only contact `is_current` UPDATE permission. Focused tests passed 331 distinct cases across update, creation/listing/detail regression, tenant migration and runtime privileges. The final `verify` run passed its 195 tests but failed three test-annotation indentation checks; those were fixed and a separate Checkstyle check passed with zero violations. No full-suite rerun, Angular, archiving or clinical/financial modules added. See the [contract and verification record](docs/task-9-5-4-completion-report.md).

**Patient detail — Task 9.5.3 (2026-11-25):** Backend-only `GET /api/patients/{patientId}` returns eight persisted identity/contact/note fields under existing cabinet READ authorization. Optional values and partial/unknown birth dates remain null; foreign and unknown patient UUIDs share a safe 404. Focused Maven verification passed 136 tests (26 detail + 65 listing + 45 creation regression) and Checkstyle with zero violations. No Angular, editing, archiving or fabricated clinical/financial enrichment. See the [contract, changed files and actual verification](docs/task-9-5-3-completion-report.md).

**Patient directory — Task 9.5.2 (2026-11-25):** Backend-only `GET /api/patients` provides READ-authorized, tenant-local pagination and literal case-insensitive name/number/current-phone search. Defaults are page 0 and size 20, maximum size 100; seven-field rows preserve unknown phone/birth values and omit clinical notes. Focused Maven verification passed 110 tests (65 listing + 45 creation regression), packaging and Checkstyle with zero violations. No Angular/edit/archive integration. See the [contract, changed files and actual verification](docs/task-9-5-2-completion-report.md).

**Patient creation — Task 9.5.1 (2026-11-24):** Backend-only `POST /api/patients` creates identity, supplied phone and CREATE audit atomically in the trusted cabinet schema, using tenant-local backend numbering. The request mirrors the manual prototype form; no synthetic clinical/financial records or Angular API integration. See the [contract, changed files and actual verification](docs/task-9-5-1-completion-report.md). Existing cabinets need tenant V9 applied; multiple available memberships fail closed until a cabinet-selection workflow exists.

**Unified installation configuration (2026-11-24):** One literal `.env`, pre-Spring automatic PostgreSQL initialization, thin LOCAL/HOSTED launchers, shared IntelliJ configurations and Compose healthy ordering are implemented. Final packaged LOCAL/HOSTED launches returned health UP with retained database identity and no pending migration. The full run had one failure (618 tests, one intended skip); its test synchronization was corrected and the six-case class passed, but no clean full rerun exists. That checkpoint reported 77 Checkstyle errors; the later Task 9.5.1 audit passed with zero violations. IDE UI, backend-container/fresh-volume execution and installer deployment remain unexecuted; see the [implementation and verification record](docs/environment-configuration.md#7-implementation-and-verification-record--2026-11-24).

**Gmail HOSTED verification integration (2026-11-20):** Explicit Gmail/Resend provider selection, offline LOCAL isolation, refresh-aware Gmail transport and a one-time local administrator OAuth command are implemented. Backend compiled and 85 focused tests passed, followed by 9 passing configuration/YAML tests; 23 mocked OAuth-command tests and both intercepted launcher modes passed. Actual private configuration syntax was validated without network calls. Real OAuth consent, receipt, HTTPS app-base configuration and live cabinet provisioning remain manual; see [Gmail setup and checklist](docs/gmail-verification-mail.md).

**Doctor registration frontend (2026-11-20):** Angular `/register` and `/verify-email` connect to the existing signup, verification and resend APIs with backend-derived deployment mode and next states. Production Angular build completed without warnings; the initial 69-test frontend run passed, followed by 30 passing targeted tests after validation corrections (unchanged passing tests were not rerun). Backend compiled and one targeted public-metadata test passed. The project-local Resend child-environment check passed without starting a server or sending email. Live hosted delivery and provisioned-cabinet acceptance still require private sender, HTTPS app base and provisioning settings; see [manual checklist and configuration](docs/doctor-registration-frontend.md).

**Milestone 1, Task 7 — incremental recovery verified (2026-11-20)**: Permanent allocation/provenance, independently committed provisioning claims, owned tenant scopes and lock-based interrupted-attempt recovery have focused verification. Latest recovery run: **52 passed, zero failures/errors/skips**, Maven `test` BUILD SUCCESS (31 real PostgreSQL cases + 21 JDBC-boundary cases). This is not full Task 7 or signup/HTTP acceptance; no full suite or Checkstyle verification ran for this micro-task.

- Server-authenticated identity and fresh active, unrevoked membership checks before tenant persistence.
- Synchronous authorized application gateway reusing existing schema-per-cabinet routing and persistence guards.
- Disposable PostgreSQL authorization/lifecycle/isolation tests and real session HTTP tests through a test-only probe.
- Task 5 patient persistence and Task 4 authentication/FR/EN/AR shell retained unchanged.

See the [Task 6 completion report](docs/milestone-1-task-6-cabinet-access-authorization.md) for the authorization contract and verification; the [Task 5 report](docs/milestone-1-task-5-patient-persistence.md) records patient mapping and schema discrepancies. Broader provisioning/signup acceptance, membership-management workflows, clinical permission/entitlement enforcement and patient services/endpoints remain separately authorized work. No patient selection API, Angular screen, consultation or other clinical workflow was added in Task 6.

Task 7's approved stages A–E cover product/lifecycle consistency, forward allocation/registration metadata, permanent-mapping routing, recoverable provisioning/owner/trial and signup/hosted confirmation. Focused micro-task results do not certify every stage. A held cabinet lock returns `IN_PROGRESS`; an interrupted attempt is taken over only after acquiring that same lock, with a fresh fenced token and reused schema/receipt/history. Valid ACTIVE replay preserves suspension and performs no data writes. Independently running Flyway cannot be cancelled on lock-session loss; contention may require another retry, and inconsistent receipt/catalog evidence requires operator recovery. Unverified hosted signup reserves no tenant number. Only initial signup creates a cabinet; authenticated retry can recover only that original cabinet. Angular doctor signup and email verification now connect to the existing backend; runtime configuration and a manual journey remain necessary. No payments/expiry enforcement, patient CRUD, future clinical modules or OCR provider. See [Task 7 assessment and actual stage results](docs/milestone-1-task-7-registration-and-provisioning.md).

## Documentation

- [Flyway migration audit](docs/flyway-migrations.md) — platform and tenant history, checksum evidence and rollout prerequisites
- [Authoritative product specification](docs/product-requirements.md) — implemented, current-task and future capabilities distinguished
- [Architecture Decision Records](docs/adr/)
- [Project Instructions](CLAUDE.md)

## Development Guidelines

See project rules in `.claude/rules/`:
- [Java & Spring Boot Standards](.claude/rules/java-spring.md)
- [Angular Standards](.claude/rules/angular.md)
- [PostgreSQL & Flyway](.claude/rules/postgresql.md)
- [Testing & Quality](.claude/rules/testing-quality.md)
- [API Contracts](.claude/rules/api-contracts.md)
- [Security & Multi-tenancy](.claude/rules/security-multitenancy.md)

## License

Proprietary - All Rights Reserved
