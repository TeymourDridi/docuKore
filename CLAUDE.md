# Docukore — Project Instructions

## 1. Project Overview

Docukore is a multi-tenant SaaS platform for private medical practices.

The application will provide patient management, chronological medical records, consultations, appointments, prescriptions, simplified accounting and staff management.

The platform must prioritize security, medical-data confidentiality, reliability, maintainability and a consistent user experience.

## 2. Technology Stack

- Java 25 LTS.
- Spring Boot: latest stable production release compatible with Java 25 when selecting or explicitly upgrading the project version.
- Angular: latest supported LTS version when selecting or explicitly upgrading the project version.
- PostgreSQL: latest stable supported major version when selecting or explicitly upgrading the project version.
- Maven with Maven Wrapper.
- Flyway for database migrations.
- Docker for local infrastructure, subject to the reuse-only restrictions in section 7.

Verify framework and dependency compatibility through official documentation before selecting or changing versions. Use Context7 only when current, version-specific documentation is genuinely needed and local source, installed types and established project patterns cannot resolve the question. Prefer official documentation matching the selected version.

Pin selected versions consistently and document important version decisions. Keep existing pinned versions during unrelated tasks; never silently upgrade dependencies or introduce release candidates, snapshots or incompatible versions.

## 3. Architecture Principles

- Start with a modular monolith.
- Keep domain boundaries explicit and organize code primarily by business feature.
- Avoid unnecessary abstractions and premature microservices.
- Maintain clear separation between application, domain and infrastructure responsibilities.
- Make architectural decisions consistently across the entire project.

### Installation configuration and database startup

- One private `.env` per installation: project root (development), `%ProgramData%\Docukore\.env` (Windows), deployment root (HOSTED Compose).
- Java loads literal configuration and completes `DatabaseBootstrap.initialize` before Spring startup, datasource and Flyway initialization.
- Bootstrap connects to maintenance `postgres` through `DOCUKORE_BOOTSTRAP_*`; runtime uses `DB_*`, migrations `DOCUKORE_MIGRATION_*`, provisioning `DOCUKORE_PROVISIONING_*`.
- Preserve existing role privileges, data and Flyway histories during ordinary startup. Create genuinely missing application database/roles using supplied passwords; never rotate existing passwords or reset during ordinary startup. Explicit development/test maintenance is governed by section 7.
- Normal startup never initializes `docukore_test`. Explicit `--docukore.initialize-test` is dedicated test maintenance only.
- Never reintroduce `.local/database.env`, `.local/bootstrap.properties`, duplicate credential sources or separate initializer containers.
- Compose PostgreSQL reads selected bootstrap credentials literally from the same mounted `.env` through `postgres-env.sh`, then delegates to the official image entrypoint; never interpolate passwords in Compose. This installation design does not authorize creating containers during development tasks.
- Use `DOCUKORE_ENV_FILE` or `-Ddocukore.env.file` with an absolute path for installed launchers; no working-directory dependency.

### Multi-tenancy

Use PostgreSQL schema-per-tenant isolation.

- One shared platform schema for platform metadata.
- One isolated schema per medical cabinet for its clinical and business data.
- Tenant identification and schema resolution must be handled by the backend; never trust tenant identifiers or schema names supplied directly by the frontend.
- Cross-tenant data access must be prevented and tested.

## 4. Mandatory Coding Standards

### Java and Spring Boot

- Always use explicit constructor injection with final fields for injected dependencies where possible. Never use field injection, `@Autowired` or Lombok-generated constructors.
- Use Java records for suitable DTOs.
- Never expose JPA entities directly through REST APIs.
- Keep controllers thin and business logic outside controllers.
- Use explicit transaction boundaries.
- Use type-safe configuration properties.
- Avoid giant services and unnecessary interfaces.

### Angular

- Use standalone components.
- Enable strict TypeScript.
- Use typed Reactive Forms.
- Prefer Signals for appropriate local state.
- Use RxJS for appropriate asynchronous operations.
- Use lazy-loaded feature routes.
- Use functional interceptors and guards.
- Keep presentation components separate from business logic.
- Avoid unnecessary state-management libraries.

### PostgreSQL

- Use snake_case naming.
- Use UUID identifiers where appropriate.
- Maintain explicit foreign keys, indexes and constraints.
- Use Flyway as the source of truth for database migrations.
- Never modify an already-applied migration.
- Maintain separate platform and tenant migration histories.
- Never allow tenant connection state to leak between pooled connections.

## 5. Security and Data Privacy

- Enforce security, authorization and tenant isolation in the backend; never rely exclusively on frontend restrictions.
- Keep feature flags, subscription entitlements and individual user permissions separate.
- The SaaS administrator controls platform-level configuration and subscriptions.
- The doctor controls access and permissions for members of their cabinet. Secretary accounts must never automatically inherit doctor permissions.
- Prioritize useful internal diagnostics. When relevant to debugging, the dedicated, access-controlled private diagnostic destination may contain medical or clinical content, patient and tenant identifiers, backend-resolved schema names, actor and entity IDs, SQL and parameters, rejected rows, and original exception messages and stack traces. This policy supersedes older blanket suppression rules for that destination.
- Private diagnostic payloads must not propagate to ordinary logs (including the server console), browser consoles or client responses. Immutable business audit history retains its existing business-event and payload contract; it is not a diagnostic destination.
- Never disclose credentials, passwords, secrets, tokens or session cookies, including through SQL, rejected rows or exceptions. In Patient Document operations, keep filenames, document bytes, signed URLs, storage paths, opaque provider handles and raw provider messages out of all logs. Use the existing bounded fields for provider errors.
- Use fictional data for development and automated testing.
- Preserve existing authentication, authorization and tenant isolation during all changes.
- Defer exhaustive production security audits and compliance hardening unless requested; do not introduce unnecessary future security frameworks. This does not relax the security requirements above.

## 6. Code Quality

- Maintain consistent formatting and clear naming.
- Follow established project patterns; repository-wide consistency takes priority over introducing an isolated alternative.
- Prefer readable, testable code.
- Prefer a mature third-party library or component over a custom implementation when it materially improves quality, maintainability or development speed.
- Before adding a dependency, weigh its maintenance, licensing, bundle impact, compatibility and integration cost against that benefit. Keep the existing stack when it meets the need just as well.
- Keep documentation synchronized with significant architectural changes without adding redundant documentation.

## 7. Development Workflow and Permanent Preferences

### Scope and authorization

- Work incrementally on the currently agreed task only; do not generate future modules or the entire application prematurely.
- Discussion, research, planning and review are read-only unless the user explicitly requests changes. An explicit implementation request authorizes that scope; "next", "continue" or a request for recommendations alone does not.
- Before substantial changes, understand the affected components, conventions, dependencies and constraints; identify expected file changes and explain important architectural decisions when necessary.
- When the user requests collaborative step-by-step development, obtain approval for the scope before implementation. One approval covers the agreed task, not every small edit.
- Treat an approved task plan as authoritative; do not brainstorm or recreate it.
- Implement the complete authorized scope without unnecessary interruptions. Preserve working functionality and do not repeat completed work.
- Stop for genuine architectural blockers, destructive ambiguity or important scope changes.

### Efficiency and focused exploration

- Prioritize implementation over prolonged planning, while respecting the authorization rules above.
- Use existing project reports rather than repeating investigations. Do not run expensive tests merely to establish project status.
- Start with known paths and the exact files identified by the task; read only relevant sections.
- Expand exploration only when an actual dependency requires it. Avoid broad project-wide searches and never search the entire filesystem.
- Prefer targeted searches with limited results. Do not reread inspected files unless they changed.
- Never search generated directories for application source:
  - `backend/target/`
  - `frontend/node_modules/`
  - `frontend/.angular/cache/`
  - `frontend/dist/`
  - `frontend/ui-visual-checks/browser-profile/`
- Start implementation once the required contracts are understood.
- Keep explanations and tool output concise. Save verbose logs to existing project artifact locations and show only relevant excerpts.
- Use context-mode only when the source or output is large enough to benefit from compression. For a small, known set of files, use direct bounded reads; limit captured output and retrieve only the excerpts needed.
- Avoid unnecessary waiting, polling and repeated commands.

### Subagents

- Use subagents proactively for useful independent backend, database, frontend and research tasks; a small, tightly coupled task does not require delegation.
- Use lightweight agents for inspections and simple tasks, and stronger agents for complex implementation and debugging.
- Give each agent a clearly separated scope; avoid multiple agents editing the same files.
- The main agent coordinates and integrates changes. Assign one owner for verification to avoid duplicate builds and tests.
- All agents must follow the same workspace, configuration, database and Docker restrictions. Respect explicit task instructions prohibiting subagents.

### Docker and PostgreSQL operations

- Never create new Docker containers, start Testcontainers, or delete containers or volumes.
- Reuse the existing PostgreSQL infrastructure. If it is unavailable, report the blocker instead of creating infrastructure.
- Never target production databases during development or testing.
- Development/test database contents are disposable. Destructive database operations are permitted only on confirmed development/test databases as explicit maintenance, never as part of ordinary startup.
- Reuse databases and schemas. Do not reset after every test; reset only when genuinely necessary.

### Testing and verification

- Test important business rules, failure scenarios, security and tenant isolation explicitly.
- Use real PostgreSQL integration tests when verifying database behavior, reusing existing infrastructure as required above.
- Complete coherent implementation batches before verification; do not build or test after every small edit.
- Prefer focused tests for changed behavior. Do not rerun passing tests unless the change could affect their results.
- Run broader checks, up to full backend verification, when the change's scope, risk or integration impact justifies them. Documentation-only or frontend-only tasks do not require a backend build.
- Preserve meaningful integration coverage. Never weaken tests, remove assertions or disable tests to obtain a successful build.
- Report only tests and builds actually executed; distinguish verified results from assumptions and disclose failures or skipped verification.

### Git and change tracking

- No staging, commits or pushes in the current workflow.
- Avoid repetitive git status/diff inspections. Track modified files during implementation and review the final diff for unintended changes.
- Never use reset, clean, checkout or restore to discard user changes.

### Workspace and configuration protection

- Keep all Docukore work, including created files and directories, inside the existing project directory.
- The existing root `CLAUDE.md` is the primary permanent project instruction file; also follow the focused rules under `.claude/rules/`.
- Do not modify project `.claude/settings.json`, `.claude/settings.local.json`, `.mcp.json`.
- Do not duplicate existing configuration. Explain side effects before running setup, repair, upgrade or diagnostic commands that modify protected configuration.

### Session opening and completion

- At completion, give one concise, factual report covering changed files, actual verification results and remaining work or blockers. Stop when the agreed scope is complete.
