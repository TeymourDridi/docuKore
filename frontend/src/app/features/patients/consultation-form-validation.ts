import { HttpErrorResponse } from '@angular/common/http';
import { AbstractControl, ValidatorFn, Validators } from '@angular/forms';
import { TranslationKey } from '../../i18n/translations';
import { ConsultationClinicalField, emptyConsultationClinicalFields } from './consultation.model';
import { parseLocalDateTime } from './patient-consultation-create/consultation-date-time';

export type ConsultationField = 'consultationDate' | 'note';
export type ConsultationFieldErrors = Partial<
  Record<ConsultationField | ConsultationClinicalField, TranslationKey>
>;

// Match the backend's String.strip() rather than JavaScript's trim().
const javaWhitespace =
  '\\t-\\r\\x1c-\\x20\\u1680\\u2000-\\u2006\\u2008-\\u200a\\u2028\\u2029\\u205f\\u3000';
const noteEdges = new RegExp(`^[${javaWhitespace}]+|[${javaWhitespace}]+$`, 'g');

export function strippedConsultationNote(value: string): string {
  return value.replace(noteEdges, '');
}

export const validateConsultationDate: ValidatorFn = (control) => {
  if (!control.value) return Validators.required(control);
  const date = parseLocalDateTime(control.value);
  if (!date) return { date: true };
  return date.getTime() > Date.now() ? { future: true } : null;
};

export const validateConsultationNote: ValidatorFn = (control) => {
  const note = strippedConsultationNote(control.value);
  if (note.length > 10_000) return { maxlength: true };
  return /[\x00\p{Cs}]/u.test(note) ? { note: true } : null;
};

export function consultationFieldError(control: AbstractControl): TranslationKey | null {
  if (!control.touched) return null;
  if (control.hasError('required')) return 'patientRequiredField';
  if (control.hasError('date')) return 'consultationDateInvalid';
  if (control.hasError('future')) return 'consultationDateFuture';
  if (control.hasError('maxlength')) return 'patientNoteTooLong';
  if (control.hasError('note')) return 'consultationNoteInvalid';
  return null;
}

export function consultationApiFieldErrors(error: unknown): ConsultationFieldErrors {
  if (!(error instanceof HttpErrorResponse) || error.status !== 400) return {};
  const body: unknown = error.error;
  if (!body || typeof body !== 'object' || !('fieldErrors' in body)) return {};
  const errors = body.fieldErrors;
  if (!errors || typeof errors !== 'object') return {};
  return {
    ...(Object.hasOwn(errors, 'consultationDate')
      ? { consultationDate: 'consultationDateRejected' }
      : {}),
    ...(Object.hasOwn(errors, 'note') ? { note: 'consultationNoteRejected' } : {}),
    ...Object.fromEntries(
      Object.keys(emptyConsultationClinicalFields)
        .filter((field) => Object.hasOwn(errors, field))
        .map((field) => [field, 'consultationClinicalFieldRejected'])
    ),
  };
}
