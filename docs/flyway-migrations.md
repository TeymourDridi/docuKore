# Docukore Flyway migrations

- **Type**: Migration architecture and inventory reference
- **Status**: Consolidated pre-release baseline: 6 platform migrations and 12 tenant migrations
- **Last reviewed**: 2026-12-19

Flyway is the sole authority for platform and tenant SQL schemas. Hibernate schema generation and Spring Session
schema initialization are disabled.

## Pre-release and persistent-release policy

Docukore is pre-release. No production installation or persistent database depends on an earlier migration
history, so the historical migration sequence was consolidated directly into the current subject-oriented set.
Development and test databases created from the historical files must be recreated before running this baseline;
they are not upgraded automatically.

Once a migration has been applied by a persistent installation, that migration is immutable. Never edit an applied
migration, its checksum or its Flyway history. Correct it with a new forward migration. Ordinary startup and
provisioning never run Flyway clean, repair, baseline-on-migrate or history edits.

## Migration streams

- **Platform**: location `classpath:db/migration/platform`, history table `flyway_schema_history` in the configured
  platform schema (default `public`). It owns platform tables, views, functions, triggers, privileges and runtime
  ACLs.
- **Tenant**: location `classpath:db/migration/tenant`, per-cabinet history table
  `flyway_schema_history_tenant`. It owns tenant tables, sequences, functions, triggers, privileges and runtime ACLs.
  Tenant scripts never create roles, databases or tenant schemas.

Ownership remains split: `DatabaseBootstrap` manages roles, databases and pre-Spring checks; platform Flyway owns
platform objects; `CabinetProvisioningService` creates tenant schemas and creation receipts; tenant Flyway owns
tenant objects; `TenantStartupMigrations` orchestrates tenant migration status. Tenant schema identifiers must
match `[a-z][a-z0-9_]{0,62}`.

Platform startup runs platform Flyway, then synchronously migrates fully provisioned `ACTIVE` cabinets (including
administratively `SUSPENDED` ones) before startup completes. `PENDING`, `PROVISIONING`, `PROVISIONING_FAILED`
and incomplete cabinets are excluded. Ordinary tenant access requires `READY` and trusted schema evidence.
Provisioning publishes `READY` only after tenant migrations and activation succeed. Each migration attempt is
recorded as `MIGRATING`, then `READY` or `MIGRATION_FAILED`; individual tenant failures do not stop other tenants,
and later startups retry automatically. Registry or claim failures stop startup. No automatic baseline, repair,
clean, history rewrite or administrative suspension occurs.

## Platform migrations (6)

| Version | Script | Subject |
| --- | --- | --- |
| V1 | `V1__create_accounts_and_installation.sql` | Shared account identity (`users`) and installation metadata setup. |
| V2 | `V2__create_cabinet_registry_and_schema_allocations.sql` | Permanent cabinet registry, non-cycling schema-number sequence, allocations, legacy observations, creation receipts and cabinet mapping guards. |
| V3 | `V3__create_memberships_invitations_and_permission_views.sql` | Cabinet memberships, granular permission history, staff invitations and restricted permission views. |
| V4 | `V4__create_registration_and_trial_lifecycle.sql` | First-cabinet registration, email verification tokens and initial 720-hour trial lifecycle. |
| V5 | `V5__create_spring_session_tables.sql` | Spring Session JDBC schema. |
| V6 | `V6__grant_runtime_platform_access.sql` | Exact least-privilege runtime platform ACLs and defaults for future objects. |

## Tenant migrations (12)

| Version | Script | Subject |
| --- | --- | --- |
| V1 | `V1__create_patient_core_and_identity.sql` | Patients, names, identifiers, administrative identity, contacts, addresses and emergency contacts. |
| V2 | `V2__create_staff_profiles.sql` | Cabinet-scoped staff profiles. |
| V3 | `V3__create_patient_medical_safety.sql` | Patient allergies, chronic conditions and medical alerts. |
| V4 | `V4__create_audit_logs.sql` | Append-only business audit history. |
| V5 | `V5__create_import_infrastructure.sql` | Legacy import batches, staging rows, snapshots, matches, events and errors. |
| V6 | `V6__create_consultations.sql` | Chronological patient consultations with structured clinical fields. |
| V7 | `V7__create_patient_deletion_impact.sql` | Protected clinical snapshot and deletion impact digest for a patient. |
| V8 | `V8__create_appointments_and_agenda.sql` | Cabinet agenda settings, non-overlapping appointments and append-only appointment events. |
| V9 | `V9__create_prescriptions.sql` | Prescription serial allocation, reusable designs and bounded print-job receipts. |
| V10 | `V10__create_patient_documents_and_upload_attempts.sql` | Patient document metadata, deletion intents and durable upload-attempt journals. |
| V11 | `V11__support_patient_document_deletion_and_erasure.sql` | Protected deletion impact, fenced document transitions, upload-attempt settlement and verified erasure finalization functions. |
| V12 | `V12__grant_runtime_tenant_access.sql` | Exact least-privilege runtime tenant ACLs and defaults for future objects. |

## Migration invariants

- Scripts define the final schema directly with deterministic constraint names, descriptive index names and no
  `IF NOT EXISTS`, historical backfills, upgrade preflights or historical comments.
- Security-sensitive SQL retains `SECURITY DEFINER` or `SECURITY INVOKER` as intended, fixed
  `SET search_path = pg_catalog, pg_temp`, `pg_catalog` qualification, UTC/DateStyle handling, triggers,
  exclusion and partial unique constraints, composite foreign keys, deliberate `ON DELETE` behavior, and
  non-cycling sequences.
- Runtime roles receive exact grants only. Tests never receive extra privileges to pass. Migration history tables
  are not runtime objects.
- Tenant deletion discovery exposes one canonical two-argument function,
  `patient_document_deletions_due(owner_id UUID, provider TEXT)`, returning due `PATIENT`, `CONSULTATION` and
  `DOCUMENT` operations for the storage owner and provider. Internal filtering remains inside the function; no
  version-suffixed or kind-scoped public variant is granted.
- Single-document deletion accepts work for exactly one document. Its `202` receipt is not erasure confirmation;
  only `COMPLETED` proves the target original and all upload attempts have erasure evidence and metadata removal
  and audit committed. Neither the patient nor the consultation is deleted.

## Patient Document recovery

If `DOCUMENT_RECOVERY_REVIEW_REQUIRED` appears, the host could not prove the outcome of one particular object-storage
write. Automatic checks stop after the one-minute, 15-minute and next-day 02:00 UTC checks and never resend the
upload. Preserve the journal and original scratch volume and investigate the exact multipart call in the authorized
storage account. Deleting a visible object does not prove the call settled. Do not clear the row, create an erasure
receipt or force a pending clinical deletion to complete.

## Verification

Migration tests use only the existing isolated disposable test database through the established test launcher,
never the development or production databases. Source checks (compilation, checkstyle, inventory assertions) are
separate from fresh-database execution. A database carrying the removed historical migrations must be recreated by
the operator before fresh baseline verification.
