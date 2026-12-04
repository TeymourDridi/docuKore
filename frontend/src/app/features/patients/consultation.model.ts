import { Instant, PatientId } from './patient.model';

export interface ConsultationClinicalFields {
  readonly motif: string | null;
  readonly symptoms: string | null;
  readonly medicalObservations: string | null;
  readonly clinicalExamination: string | null;
  readonly bloodPressure: string | null;
  readonly heartRate: number | null;
  readonly temperatureC: number | null;
  readonly weightKg: number | null;
  readonly diagnosis: string | null;
  readonly treatment: string | null;
  readonly recommendations: string | null;
  readonly followUp: string | null;
}

export type ConsultationClinicalField = keyof ConsultationClinicalFields;

export const emptyConsultationClinicalFields: ConsultationClinicalFields = {
  motif: null,
  symptoms: null,
  medicalObservations: null,
  clinicalExamination: null,
  bloodPressure: null,
  heartRate: null,
  temperatureC: null,
  weightKg: null,
  diagnosis: null,
  treatment: null,
  recommendations: null,
  followUp: null,
};

export interface CreateConsultationRequest extends Partial<ConsultationClinicalFields> {
  /** ISO-8601 encounter date and time with an explicit UTC offset. */
  readonly consultationDate: string;
  readonly note?: string | null;
}

/** Omitted fields stay unchanged; an explicit null clears an optional value. */
export interface UpdateConsultationRequest extends Partial<ConsultationClinicalFields> {
  /** ISO-8601 encounter date and time with an explicit UTC offset. */
  readonly consultationDate?: string;
  readonly note?: string | null;
}

/** Persisted consultation returned by the consultation endpoints. */
export interface Consultation extends ConsultationClinicalFields {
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
