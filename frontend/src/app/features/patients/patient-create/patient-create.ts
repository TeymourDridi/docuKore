import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  DestroyRef,
  ElementRef,
  afterNextRender,
  inject,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { NonNullableFormBuilder, ReactiveFormsModule, ValidatorFn, Validators } from '@angular/forms';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { PatientApi } from '../patient-api';
import { CreatePatientRequest } from '../patient.model';

type PatientField = keyof CreatePatientRequest;
type FieldErrors = Partial<Record<PatientField, TranslationKey>>;

const apiFieldMessages = {
  firstName: 'patientNameInvalid',
  familyName: 'patientNameInvalid',
  phone: 'patientPhoneInvalid',
  dateOfBirth: 'patientBirthDateFormat',
  initialNote: 'patientNoteTooLong',
} as const satisfies Record<PatientField, TranslationKey>;

const textValidator =
  (maxLength: number, required = false): ValidatorFn =>
  (control) => {
    const value = String(control.value).trim();
    if (required && !value) return { required: true };
    return value.length > maxLength ? { maxlength: true } : null;
  };

@Component({
  selector: 'app-patient-create',
  imports: [ReactiveFormsModule],
  templateUrl: './patient-create.html',
  styleUrl: './patient-create.scss',
})
export class PatientCreate {
  protected readonly i18n = inject(LanguageService);
  private readonly patientApi = inject(PatientApi);
  private readonly destroyRef = inject(DestroyRef);
  private readonly firstNameInput = viewChild.required<ElementRef<HTMLInputElement>>('firstName');
  private readonly serverFieldErrors = signal<FieldErrors>({});

  readonly cancelled = output<void>();
  readonly created = output<void>();

  protected readonly saving = signal(false);
  protected readonly submitError = signal<TranslationKey | null>(null);
  protected readonly today = new Date().toISOString().slice(0, 10);
  private readonly validateBirthDate: ValidatorFn = (control) => {
    const value = String(control.value);
    return value && (!/^(?!0000)\d{4}-\d{2}-\d{2}$/.test(value) || value > this.today)
      ? { date: true }
      : null;
  };

  protected readonly form = inject(NonNullableFormBuilder).group({
    firstName: ['', textValidator(255, true)],
    familyName: ['', textValidator(255, true)],
    // Validate presence without discarding any spacing from the submitted phone.
    phone: ['', [Validators.required, Validators.pattern(/\S/), Validators.maxLength(255)]],
    dateOfBirth: ['', this.validateBirthDate],
    initialNote: ['', textValidator(10_000)],
  });

  constructor() {
    afterNextRender({ write: () => this.firstNameInput().nativeElement.focus() });
  }

  protected fieldError(field: PatientField): TranslationKey | null {
    const control = this.form.controls[field];
    if (control.touched) {
      if (control.hasError('required') || (field === 'phone' && control.hasError('pattern'))) {
        return field === 'phone' ? 'patientPhoneRequired' : 'patientRequiredField';
      }
      if (control.hasError('date')) return 'patientBirthDateFormat';
      if (control.hasError('maxlength')) {
        if (field === 'phone') return 'patientPhoneTooLong';
        return field === 'initialNote' ? 'patientNoteTooLong' : 'patientNameTooLong';
      }
    }
    return this.serverFieldErrors()[field] ?? null;
  }

  protected clearFieldError(field: PatientField): void {
    if (this.serverFieldErrors()[field]) {
      this.serverFieldErrors.update((errors) => ({ ...errors, [field]: undefined }));
    }
  }

  protected cancel(): void {
    if (!this.saving()) this.cancelled.emit();
  }

  protected submit(badBirthDate: boolean): void {
    if (this.saving()) return;
    this.submitError.set(null);
    this.serverFieldErrors.set({});
    if (badBirthDate) this.form.controls.dateOfBirth.setErrors({ date: true });
    if (this.form.invalid) {
      this.form.markAllAsTouched();
      return;
    }

    const { firstName, familyName, phone, dateOfBirth, initialNote } = this.form.getRawValue();
    const note = initialNote.trim();
    const request: CreatePatientRequest = {
      firstName: firstName.trim(),
      familyName: familyName.trim(),
      phone,
      ...(dateOfBirth ? { dateOfBirth } : {}),
      ...(note ? { initialNote: note } : {}),
    };

    this.saving.set(true);
    this.patientApi
      .createPatient(request)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => this.created.emit(),
        error: (error: unknown) => {
          this.handleError(error);
          this.saving.set(false);
        },
      });
  }

  private handleError(error: unknown): void {
    if (error instanceof HttpErrorResponse) {
      const body: unknown = error.error;
      if (error.status === 400) {
        const fieldErrors =
          body && typeof body === 'object' && 'fieldErrors' in body ? body.fieldErrors : null;
        if (fieldErrors && typeof fieldErrors === 'object') {
          const localizedErrors: FieldErrors = {};
          for (const field of Object.keys(apiFieldMessages) as PatientField[]) {
            if (Object.hasOwn(fieldErrors, field)) localizedErrors[field] = apiFieldMessages[field];
          }
          this.serverFieldErrors.set(localizedErrors);
        }
        this.submitError.set('patientCreationInvalidInput');
        return;
      }
      if (
        error.status === 409 &&
        body &&
        typeof body === 'object' &&
        'code' in body &&
        body.code === 'PHONE_CONFLICT'
      ) {
        this.serverFieldErrors.set({ phone: 'patientPhoneConflict' });
        this.submitError.set('patientCreationInvalidInput');
        return;
      }
      if (error.status === 0) {
        this.submitError.set('patientCreationNetworkError');
        return;
      }
    }
    this.submitError.set('patientCreationError');
  }
}
