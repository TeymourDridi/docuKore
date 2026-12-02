import { Instant, PatientId } from './patient.model';

export interface CreateConsultationRequest {
  /** ISO-8601 encounter date and time with an explicit UTC offset. */
  readonly consultationDate: string;
  readonly note?: string | null;
}

/** Omitted fields stay unchanged; an explicit null clears the note. */
export interface UpdateConsultationRequest {
  /** ISO-8601 encounter date and time with an explicit UTC offset. */
  readonly consultationDate?: string;
  readonly note?: string | null;
}

/** Persisted consultation returned by the consultation endpoints. */
export interface Consultation {
  readonly id: string;
  readonly patientId: PatientId;
  readonly consultationDate: Instant;
  readonly note: string | null;
  readonly createdAt: Instant;
  readonly updatedAt: Instant;
}

export interface ConsultationPage {
  readonly content: readonly Consultation[];
  readonly page: number;
  readonly size: number;
  readonly totalElements: number;
  readonly totalPages: number;
}
