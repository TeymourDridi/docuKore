import { HttpErrorResponse } from '@angular/common/http';
import { ValidatorFn } from '@angular/forms';
import { TranslationKey } from '../../../i18n/translations';

export type MedicalField = 'name' | 'text' | 'allergenType' | 'reactionSeverity' | 'onsetDate';
export type MedicalFieldErrors = Partial<Record<MedicalField, TranslationKey>>;

// Match Java strip() on visible names; Unicode spaces such as NBSP still count as blank on their own.
const javaSpace =
  '\\t-\\r\\x1c-\\x20\\u1680\\u2000-\\u2006\\u2008-\\u200a\\u2028\\u2029\\u205f\\u3000';
const nameEdges = new RegExp(`^[${javaSpace}]+|[${javaSpace}]+$`, 'g');
const blankName = new RegExp(`^[${javaSpace}\\p{White_Space}]*$`, 'u');
const invalidText = /[\x00\p{Cs}]/u;

export function stripMedicalName(value: string): string {
  return value.replace(nameEdges, '');
}

export function isBlankMedicalName(value: string): boolean {
  return blankName.test(value);
}

export function isInvalidMedicalName(value: string): boolean {
  return invalidText.test(value) || [...value].length > 255;
}

export const validateMedicalName: ValidatorFn = ({ value }: { value: string }) => {
  if (isBlankMedicalName(value)) return { required: true };
  return isInvalidMedicalName(stripMedicalName(value)) ? { invalid: true } : null;
};

export function validateMedicalText(limit?: number): ValidatorFn {
  return ({ value }: { value: string }) =>
    invalidText.test(value) || (limit !== undefined && [...value].length > limit)
      ? { invalid: true }
      : null;
}

export const validateOnsetDate: ValidatorFn = ({ value }: { value: string }) => {
  if (!value) return null;
  if (!/^(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(value)) return { invalid: true };
  const date = new Date(value);
  return !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === value
    ? null
    : { invalid: true };
};

export function writeErrorKey(error: unknown): TranslationKey {
  if (error instanceof HttpErrorResponse) {
    if (error.status === 403) return 'medicalWriteDenied';
    if (error.status === 404) return 'medicalRecordUnavailable';
  }
  return 'medicalSaveError';
}

export function apiFieldErrors(error: unknown, isAllergy: boolean): MedicalFieldErrors {
  if (!(error instanceof HttpErrorResponse) || error.status !== 400) return {};
  const body: unknown = error.error;
  if (!body || typeof body !== 'object' || !('fieldErrors' in body)) return {};
  const fields = body.fieldErrors;
  if (!fields || typeof fields !== 'object') return {};
  const has = (key: string) => Object.hasOwn(fields, key);
  return {
    ...(has(isAllergy ? 'allergenName' : 'conditionName') && { name: 'medicalNameInvalid' }),
    ...(isAllergy
      ? {
          ...(has('allergenType') && { allergenType: 'medicalTypeRequired' }),
          ...(has('reactionSeverity') && { reactionSeverity: 'medicalSeverityInvalid' }),
          ...(has('onsetDate') && { onsetDate: 'medicalDateInvalid' }),
          ...(has('reactionDescription') && { text: 'medicalReactionInvalid' }),
        }
      : { ...(has('note') && { text: 'medicalNoteInvalid' }) }),
  };
}
