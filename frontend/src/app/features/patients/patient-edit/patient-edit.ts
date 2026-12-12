import { HttpErrorResponse } from '@angular/common/http';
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
import { NonNullableFormBuilder, ReactiveFormsModule, ValidatorFn, Validators } from '@angular/forms';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { PatientApi } from '../patient-api';
import { PatientDetail, UpdatePatientRequest } from '../patient.model';

type PatientField = keyof UpdatePatientRequest;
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

function editableValues(patient: PatientDetail) {
  return {
    firstName: patient.firstName,
    familyName: patient.familyName,
    phone: patient.phone ?? '',
    dateOfBirth: patient.dateOfBirth ?? '',
    // Match the textarea's line endings without treating that normalization as a PATCH edit.
    initialNote: patient.initialNote?.replace(/\r\n?/g, '\n') ?? '',
  };
}

@Component({
  selector: 'app-patient-edit',
  imports: [ReactiveFormsModule],
  templateUrl: './patient-edit.html',
  styleUrl: './patient-edit.scss',
})
export class PatientEdit implements OnInit {
  protected readonly i18n = inject(LanguageService);
  private readonly patientApi = inject(PatientApi);
  private readonly destroyRef = inject(DestroyRef);
  private readonly firstNameInput = viewChild.required<ElementRef<HTMLInputElement>>('textInput');
  private readonly serverFieldErrors = signal<FieldErrors>({});

  readonly patient = input.required<PatientDetail>();
  readonly cancelled = output<void>();
  readonly saved = output<void>();

  protected readonly textFields = [
    { name: 'firstName', label: 'patientFirstNameLabel', required: true },
    { name: 'familyName', label: 'patientFamilyNameLabel', required: true },
    { name: 'phone', label: 'patientPhoneLabel', required: false },
  ] as const;
  protected readonly saving = signal(false);
  protected readonly unchanged = signal(false);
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
    phone: ['', Validators.maxLength(255)],
    dateOfBirth: ['', this.validateBirthDate],
    initialNote: ['', textValidator(10_000)],
  });

  constructor() {
    afterNextRender({ write: () => this.firstNameInput().nativeElement.focus() });
  }

  ngOnInit(): void {
    this.form.reset(editableValues(this.patient()));
  }

  protected fieldError(field: PatientField): TranslationKey | null {
    const control = this.form.controls[field];
    if (control.touched) {
      if (control.hasError('required')) return 'patientRequiredField';
      if (control.hasError('date')) return 'patientBirthDateFormat';
      if (control.hasError('maxlength')) {
        if (field === 'phone') return 'patientPhoneTooLong';
        return field === 'initialNote' ? 'patientNoteTooLong' : 'patientNameTooLong';
      }
    }
    return this.serverFieldErrors()[field] ?? null;
  }

  protected fieldEdited(field: PatientField): void {
    this.unchanged.set(false);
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
      this.submitError.set('patientEditInvalidInput');
      return;
    }

    const patient = this.patient();
    const original = editableValues(patient);
    const values = this.form.getRawValue();
    const { firstName, familyName, phone } = this.form.controls;
    const name = values.firstName.trim();
    const family = values.familyName.trim();
    const number = values.phone.trim() ? values.phone : null;
    const note = values.initialNote.trim() ? values.initialNote : null;
    const request: UpdatePatientRequest = {
      ...(firstName.dirty && name !== original.firstName.trim() ? { firstName: name } : {}),
      ...(familyName.dirty && family !== original.familyName.trim() ? { familyName: family } : {}),
      ...(phone.dirty && number !== patient.phone ? { phone: number } : {}),
      // A blank date from the API may represent a stored partial date, so leave it alone.
      ...(values.dateOfBirth !== original.dateOfBirth
        ? { dateOfBirth: values.dateOfBirth || null }
        : {}),
      ...(values.initialNote !== original.initialNote && note !== patient.initialNote
        ? { initialNote: note }
        : {}),
    };
    if (Object.keys(request).length === 0) {
      this.unchanged.set(true);
      return;
    }

    this.saving.set(true);
    this.patientApi
      .updatePatient(patient.id, request)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => this.saved.emit(),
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
        const fields =
          body && typeof body === 'object' && 'fieldErrors' in body ? body.fieldErrors : null;
        if (fields && typeof fields === 'object') {
          const localizedErrors: FieldErrors = {};
          for (const field of Object.keys(apiFieldMessages) as PatientField[]) {
            if (Object.hasOwn(fields, field)) localizedErrors[field] = apiFieldMessages[field];
          }
          this.serverFieldErrors.set(localizedErrors);
        }
        this.submitError.set('patientEditInvalidInput');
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
        this.submitError.set('patientEditInvalidInput');
        return;
      }
    }
    this.submitError.set('patientEditError');
  }
}
