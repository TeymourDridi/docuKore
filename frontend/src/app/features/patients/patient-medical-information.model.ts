import { Instant, PatientId } from './patient.model';

export const allergenTypes = ['DRUG', 'FOOD', 'ENVIRONMENTAL', 'OTHER'] as const;
export type AllergenType = (typeof allergenTypes)[number];

export const reactionSeverities = [
  'UNKNOWN',
  'MILD',
  'MODERATE',
  'SEVERE',
  'LIFE_THREATENING',
] as const;
/** UNKNOWN describes the severity of an existing allergy. */
export type ReactionSeverity = (typeof reactionSeverities)[number];

export interface PatientAllergy {
  readonly id: string;
  readonly patientId: PatientId;
  readonly allergenType: AllergenType;
  readonly allergenName: string;
  readonly reactionSeverity: ReactionSeverity;
  readonly reactionDescription: string | null;
  /** ISO calendar date (yyyy-MM-dd), without a time or offset. */
  readonly onsetDate: string | null;
  readonly isActive: boolean;
  readonly notes: string | null;
  readonly verifiedBy: string | null;
  readonly verifiedAt: Instant | null;
  readonly createdAt: Instant;
  readonly updatedAt: Instant;
}

export interface PatientCondition {
  readonly id: string;
  readonly patientId: PatientId;
  readonly conditionName: string;
  readonly note: string | null;
  readonly isActive: boolean;
  readonly createdAt: Instant;
  readonly updatedAt: Instant;
}

export interface PatientMedicalAlert {
  readonly id: string;
  readonly description: string;
  readonly isActive: boolean;
  readonly createdAt: Instant;
}

export interface CreateAllergyRequest {
  readonly allergenType: AllergenType;
  readonly allergenName: string;
  readonly reactionSeverity: ReactionSeverity;
  readonly reactionDescription?: string | null;
  /** ISO calendar date (yyyy-MM-dd), without a time or offset. */
  readonly onsetDate?: string | null;
  readonly notes?: string | null;
}

/** Omitted fields stay unchanged; null clears reactionDescription, onsetDate or notes. */
export type UpdateAllergyRequest = Partial<CreateAllergyRequest> & {
  readonly isActive?: boolean;
};

export interface CreateConditionRequest {
  readonly conditionName: string;
  readonly note?: string | null;
}

/** Omitted fields stay unchanged; null clears the note. */
export type UpdateConditionRequest = Partial<CreateConditionRequest> & {
  readonly isActive?: boolean;
};
