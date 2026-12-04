import {
  Component,
  DestroyRef,
  ElementRef,
  afterNextRender,
  inject,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { NonNullableFormBuilder, ReactiveFormsModule } from '@angular/forms';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { ConsultationApi } from '../consultation-api';
import {
  ConsultationField,
  ConsultationFieldErrors,
  consultationApiFieldErrors,
  consultationFieldError,
  strippedConsultationNote,
  validateConsultationDate,
  validateConsultationNote,
} from '../consultation-form-validation';
import { CreateConsultationRequest } from '../consultation.model';
import { PatientId } from '../patient.model';
import {
  formatLocalDateTime,
  parseLocalDateTime,
  toOffsetDateTime,
} from './consultation-date-time';

import {
  changedConsultationClinicalFields,
  createConsultationClinicalForm,
} from '../consultation-clinical-fields';
import { ConsultationClinicalField } from '../consultation.model';
import { PatientConsultationFields } from '../patient-consultation-fields/patient-consultation-fields';

@Component({
  selector: 'app-patient-consultation-create',
  imports: [ReactiveFormsModule, PatientConsultationFields],
  templateUrl: './patient-consultation-create.html',
  styleUrl: './patient-consultation-create.scss',
})
export class PatientConsultationCreate {
  readonly patientId = input.required<PatientId>();
  readonly cancelled = output<void>();
  readonly created = output<PatientId>();

  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(ConsultationApi);
  private readonly destroyRef = inject(DestroyRef);
  private readonly dateInput = viewChild.required<ElementRef<HTMLInputElement>>('dateInput');
  private readonly clinicalFields = viewChild.required(PatientConsultationFields);
  protected readonly serverFieldErrors = signal<ConsultationFieldErrors>({});

  protected readonly saving = signal(false);
  protected readonly submitFailed = signal(false);
  protected readonly form = inject(NonNullableFormBuilder).group({
    consultationDate: [formatLocalDateTime(new Date()), validateConsultationDate],
    note: ['', validateConsultationNote],
    clinical: createConsultationClinicalForm(),
  });

  constructor() {
    afterNextRender({ write: () => this.dateInput().nativeElement.focus() });
  }

  protected fieldError(field: ConsultationField): TranslationKey | null {
    return (
      consultationFieldError(this.form.controls[field]) ?? this.serverFieldErrors()[field] ?? null
    );
  }

  protected clearFieldError(field: ConsultationField | ConsultationClinicalField): void {
    if (this.serverFieldErrors()[field]) {
      this.serverFieldErrors.update((errors) => ({ ...errors, [field]: undefined }));
    }
  }

  protected cancel(): void {
    if (!this.saving()) this.cancelled.emit();
  }

  protected submit(badDate: boolean): void {
    if (this.saving()) return;
    this.submitFailed.set(false);
    this.serverFieldErrors.set({});
    const date = this.form.controls.consultationDate;
    // The current time may have changed since the last edit.
    date.updateValueAndValidity();
    if (badDate) date.setErrors({ date: true });
    if (this.form.invalid) {
      this.form.markAllAsTouched();
      if (date.invalid) this.dateInput().nativeElement.focus();
      else if (this.form.controls.clinical.invalid) this.clinicalFields().focusFirstInvalid();
      return;
    }

    const { consultationDate, note } = this.form.getRawValue();
    const selectedDate = parseLocalDateTime(consultationDate);
    if (!selectedDate) return;
    const patientId = this.patientId();
    const request: CreateConsultationRequest = {
      consultationDate: toOffsetDateTime(selectedDate),
      ...(strippedConsultationNote(note) ? { note } : {}),
      ...changedConsultationClinicalFields(this.form.controls.clinical),
    };

    this.saving.set(true);
    this.api
      .createConsultation(patientId, request)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => this.created.emit(patientId),
        error: (error: unknown) => {
          this.serverFieldErrors.set(consultationApiFieldErrors(error));
          this.submitFailed.set(true);
          this.saving.set(false);
        },
      });
  }
}
