import { HttpErrorResponse } from '@angular/common/http';
import { TranslationKey } from '../../i18n/translations';

export interface AgendaContext {
  readonly timeZone: string | null;
  readonly today: string | null;
  readonly canWrite: boolean;
  readonly canInitializeTimeZone: boolean;
}

export type AppointmentStatus =
  'SCHEDULED' | 'ARRIVED' | 'IN_PROGRESS' | 'COMPLETED' | 'NO_SHOW' | 'CANCELLED';

export interface AppointmentPatient {
  readonly id: string;
  readonly patientNumber: string;
  readonly firstName: string;
  readonly familyName: string;
  readonly phone: string | null;
}

export interface AppointmentRow {
  readonly id: string;
  readonly patient: AppointmentPatient;
  readonly startsAt: string;
  readonly endsAt: string;
  readonly localStart: string;
  readonly utcOffset: string;
  readonly durationMinutes: number;
  readonly status: AppointmentStatus;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
  readonly timeZone: string;
  readonly allowedNextStatuses: readonly AppointmentStatus[];
}

export interface AppointmentDetail extends AppointmentRow {
  readonly reason: string | null;
  readonly notes: string | null;
  readonly cancellationReason: string | null;
}

interface ServerPage<T> {
  readonly content: readonly T[];
  readonly page: number;
  readonly size: number;
  readonly totalElements: number;
  readonly totalPages: number;
}

export interface AppointmentDayPage extends ServerPage<AppointmentRow> {
  readonly date: string;
  readonly timeZone: string;
  readonly dayStart: string;
  readonly dayEnd: string;
}

export interface AppointmentHistoryEvent {
  readonly id: string;
  readonly appointmentId: string;
  readonly version: number;
  readonly eventKind: string;
  readonly actorId: string;
  readonly actorRole: string;
  readonly occurredAt: string;
  readonly previousStartsAt: string | null;
  readonly previousEndsAt: string | null;
  readonly previousStatus: AppointmentStatus | null;
  readonly newStartsAt: string;
  readonly newEndsAt: string;
  readonly newStatus: AppointmentStatus;
  readonly changedFields: readonly string[];
}

export type AppointmentHistoryPage = ServerPage<AppointmentHistoryEvent>;

export interface CreateAppointmentRequest {
  readonly patientId: string;
  readonly localStart: string;
  readonly utcOffset?: string | null;
  readonly durationMinutes: number;
  readonly reason?: string | null;
  readonly notes?: string | null;
}

export interface UpdateAppointmentRequest {
  readonly version: number;
  readonly localStart?: string;
  readonly utcOffset?: string | null;
  readonly durationMinutes?: number;
  readonly reason?: string | null;
  readonly notes?: string | null;
}

export interface UpdateAppointmentStatusRequest {
  readonly version: number;
  readonly status: AppointmentStatus;
  readonly cancellationReason?: string | null;
}

const errorKeys: ReadonlyMap<string, TranslationKey> = new Map([
  ['AGENDA_SETUP_REQUIRED', 'appointments.error.setupRequired'],
  ['AGENDA_TIME_ZONE_LOCKED', 'appointments.error.timeZoneLocked'],
  ['APPOINTMENT_CONFLICT', 'appointments.error.conflict'],
  ['APPOINTMENT_STALE', 'appointments.error.stale'],
  ['APPOINTMENT_TRANSITION_INVALID', 'appointments.error.transitionInvalid'],
  ['APPOINTMENT_TIME_AMBIGUOUS', 'appointments.error.ambiguous'],
  ['PATIENT_UNAVAILABLE', 'appointments.error.patientUnavailable'],
  ['PATIENT_NOT_FOUND', 'appointments.error.patientUnavailable'],
  ['APPOINTMENTS_UNAVAILABLE', 'appointments.error.unavailable'],
  ['APPOINTMENT_NOT_FOUND', 'appointments.error.notFound'],
  ['ACCESS_DENIED', 'appointments.error.accessDenied'],
  ['INVALID_INPUT', 'appointments.error.invalidInput'],
  ['CABINET_SELECTION_REQUIRED', 'appointments.error.cabinetSelectionRequired'],
]);

function errorEnvelope(error: unknown): Record<string, unknown> | null {
  const body: unknown = error instanceof HttpErrorResponse ? error.error : null;
  return typeof body === 'object' && body !== null ? (body as Record<string, unknown>) : null;
}

export function appointmentErrorKey(error: unknown): TranslationKey {
  const code = errorEnvelope(error)?.['code'];
  const key = typeof code === 'string' ? errorKeys.get(code) : undefined;
  if (key) return key;
  if (error instanceof HttpErrorResponse) {
    if (error.status === 0) return 'appointments.error.network';
    if (error.status === 401 || error.status === 403) return 'appointments.error.accessDenied';
    if (error.status === 503) return 'appointments.error.unavailable';
  }
  return 'appointments.error.generic';
}

export function appointmentValidOffsets(error: unknown): readonly string[] {
  const body = errorEnvelope(error);
  const offsets: unknown = body?.['validOffsets'];
  if (body?.['code'] !== 'APPOINTMENT_TIME_AMBIGUOUS' || !Array.isArray(offsets)) return [];
  return [
    ...new Set(
      offsets.filter(
        (value: unknown): value is string =>
          typeof value === 'string' && /^(?:Z|[+-](?:0\d|1[0-8]):[0-5]\d(?::[0-5]\d)?)$/.test(value)
      )
    ),
  ];
}

export function appointmentStatusKey(status: AppointmentStatus): TranslationKey {
  return `appointments.status.${status}`;
}
