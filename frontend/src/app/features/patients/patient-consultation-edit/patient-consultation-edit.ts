import {
  Component,
  DestroyRef,
  ElementRef,
  OnInit,
  afterNextRender,
  inject,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { AbstractControl, NonNullableFormBuilder, ReactiveFormsModule } from '@angular/forms';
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
import { Consultation, UpdateConsultationRequest } from '../consultation.model';
import {
  formatLocalDateTime,
  parseLocalDateTime,
  toOffsetDateTime,
} from '../patient-consultation-create/consultation-date-time';

import {
  changedConsultationClinicalFields,
  createConsultationClinicalForm,
  populateConsultationClinicalForm,
} from '../consultation-clinical-fields';
import { ConsultationClinicalField } from '../consultation.model';
import { PatientConsultationFields } from '../patient-consultation-fields/patient-consultation-fields';

@Component({
  selector: 'app-patient-consultation-edit',
  imports: [ReactiveFormsModule, PatientConsultationFields],
  templateUrl: './patient-consultation-edit.html',
  styleUrl: './patient-consultation-edit.scss',
})
export class PatientConsultationEdit implements OnInit {
  readonly consultation = input.required<Consultation>();
  readonly cancelled = output<void>();
  readonly saved = output<Consultation>();

  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(ConsultationApi);
  private readonly destroyRef = inject(DestroyRef);
  private readonly dateInput = viewChild.required<ElementRef<HTMLInputElement>>('dateInput');
  private readonly noteInput = viewChild.required<ElementRef<HTMLTextAreaElement>>('noteInput');
  private readonly clinicalFields = viewChild.required(PatientConsultationFields);
  protected readonly serverFieldErrors = signal<ConsultationFieldErrors>({});
  private readonly submitting = signal(false);
  readonly saving = this.submitting.asReadonly();
  protected readonly submitFailed = signal(false);
  protected readonly unchanged = signal(false);
  private originalMinute = '';
  private originalNote = '';

  protected readonly form = inject(NonNullableFormBuilder).group({
    consultationDate: [
      '',
      (control: AbstractControl<string>) =>
        control.value === this.originalMinute ? null : validateConsultationDate(control),
    ],
    note: ['', validateConsultationNote],
    clinical: createConsultationClinicalForm(),
  });

  constructor() {
    afterNextRender({ write: () => this.dateInput().nativeElement.focus() });
  }

  ngOnInit(): void {
    const consultation = this.consultation();
    this.originalMinute = formatLocalDateTime(new Date(consultation.consultationDate));
    // Textareas normalize line endings when displaying the stored note.
    this.originalNote = consultation.note?.replace(/\r\n?/g, '\n') ?? '';
    this.form.patchValue({ consultationDate: this.originalMinute, note: this.originalNote });
    populateConsultationClinicalForm(this.form.controls.clinical, consultation);
  }

  protected fieldError(field: ConsultationField): TranslationKey | null {
    return (
      consultationFieldError(this.form.controls[field]) ?? this.serverFieldErrors()[field] ?? null
    );
  }

  protected clearFieldError(field: ConsultationField | ConsultationClinicalField): void {
    this.unchanged.set(false);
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
    this.unchanged.set(false);
    this.serverFieldErrors.set({});
    const date = this.form.controls.consultationDate;
    date.updateValueAndValidity();
    if (badDate) date.setErrors({ date: true });
    if (this.form.invalid) {
      this.form.markAllAsTouched();
      if (date.invalid) this.dateInput().nativeElement.focus();
      else if (this.form.controls.clinical.invalid) this.clinicalFields().focusFirstInvalid();
      else this.noteInput().nativeElement.focus();
      return;
    }

    const { consultationDate, note } = this.form.getRawValue();
    // A minute-only input cannot round-trip the original seconds, fractions or DST occurrence.
    const selected =
      consultationDate === this.originalMinute ? null : parseLocalDateTime(consultationDate);
    const strippedNote = strippedConsultationNote(note);
    const noteChanged = strippedNote !== strippedConsultationNote(this.originalNote);
    const clinical = changedConsultationClinicalFields(
      this.form.controls.clinical,
      this.consultation()
    );
    if (!selected && !noteChanged && Object.keys(clinical).length === 0) {
      this.unchanged.set(true);
      return;
    }

    const request: UpdateConsultationRequest = {
      ...(selected ? { consultationDate: toOffsetDateTime(selected) } : {}),
      ...(noteChanged ? { note: strippedNote ? note : null } : {}),
      ...clinical,
    };
    const { patientId, id } = this.consultation();
    this.submitting.set(true);
    this.api
      .updateConsultation(patientId, id, request)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (saved) => {
          this.submitting.set(false);
          this.saved.emit(saved);
        },
        error: (error: unknown) => {
          this.serverFieldErrors.set(consultationApiFieldErrors(error));
          this.submitFailed.set(true);
          this.submitting.set(false);
        },
      });
  }
}
