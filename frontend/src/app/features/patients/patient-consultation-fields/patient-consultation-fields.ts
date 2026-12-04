import { Component, ElementRef, inject, input, output } from '@angular/core';
import { ReactiveFormsModule } from '@angular/forms';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import {
  ConsultationClinicalForm,
  consultationClinicalSections,
} from '../consultation-clinical-fields';
import { ConsultationFieldErrors } from '../consultation-form-validation';
import { ConsultationClinicalField } from '../consultation.model';

@Component({
  selector: 'app-patient-consultation-fields',
  imports: [ReactiveFormsModule],
  templateUrl: './patient-consultation-fields.html',
  styleUrl: './patient-consultation-fields.scss',
})
export class PatientConsultationFields {
  readonly form = input.required<ConsultationClinicalForm>();
  readonly idPrefix = input.required<string>();
  readonly saving = input(false);
  readonly serverErrors = input.required<ConsultationFieldErrors>();
  readonly fieldChanged = output<ConsultationClinicalField>();

  protected readonly sections = consultationClinicalSections;
  protected readonly i18n = inject(LanguageService);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);

  protected error(
    field: (typeof consultationClinicalSections)[number]['fields'][number]
  ): TranslationKey | null {
    const control = this.form().controls[field.name];
    if (control.touched && control.invalid) {
      switch (field.name) {
        case 'heartRate':
          return 'consultationHeartRateInvalid';
        case 'temperatureC':
          return 'consultationTemperatureInvalid';
        case 'weightKg':
          return 'consultationWeightInvalid';
        case 'bloodPressure':
          return 'consultationBloodPressureInvalid';
        default:
          return 'consultationClinicalTextInvalid';
      }
    }
    return this.serverErrors()[field.name] ?? null;
  }

  focusFirstInvalid(): void {
    this.host.nativeElement
      .querySelector<HTMLElement>('input.ng-invalid, textarea.ng-invalid')
      ?.focus();
  }
}
