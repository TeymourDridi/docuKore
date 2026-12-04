import { FormControl, FormGroup } from '@angular/forms';
import { TranslationKey } from '../../i18n/translations';
import { strippedConsultationNote } from './consultation-form-validation';
import { ConsultationClinicalField, ConsultationClinicalFields } from './consultation.model';

interface Field {
  readonly name: ConsultationClinicalField;
  readonly label: TranslationKey;
  readonly multiline?: boolean;
  readonly minimum?: number;
  readonly maximum?: number;
  readonly scale?: number;
  readonly unit?: TranslationKey;
}

export const consultationClinicalSections: readonly {
  readonly title: TranslationKey;
  readonly fields: readonly Field[];
}[] = [
  {
    title: 'consultationReasonSection',
    fields: [
      { name: 'motif', label: 'consultationMotif' },
      { name: 'symptoms', label: 'consultationSymptoms', multiline: true },
    ],
  },
  {
    title: 'consultationExamSection',
    fields: [
      { name: 'bloodPressure', label: 'consultationBloodPressure' },
      {
        name: 'heartRate',
        label: 'consultationHeartRate',
        minimum: 1,
        maximum: 2147483647,
        scale: 0,
        unit: 'consultationBpm',
      },
      {
        name: 'temperatureC',
        label: 'consultationTemperature',
        minimum: -999.9,
        maximum: 999.9,
        scale: 1,
        unit: 'consultationCelsius',
      },
      {
        name: 'weightKg',
        label: 'consultationWeight',
        minimum: 0.01,
        maximum: 9999.99,
        scale: 2,
        unit: 'consultationKg',
      },
      { name: 'clinicalExamination', label: 'consultationClinicalExam', multiline: true },
      { name: 'medicalObservations', label: 'consultationObservations', multiline: true },
    ],
  },
  {
    title: 'consultationTreatmentSection',
    fields: [
      { name: 'diagnosis', label: 'consultationDiagnosis' },
      { name: 'treatment', label: 'consultationTreatment', multiline: true },
    ],
  },
  {
    title: 'consultationFollowUpSection',
    fields: [
      { name: 'recommendations', label: 'consultationRecommendations', multiline: true },
      { name: 'followUp', label: 'consultationFollowUp', multiline: true },
    ],
  },
];

export const consultationClinicalFields = consultationClinicalSections.flatMap(
  ({ fields }) => fields
);

export type ConsultationClinicalForm = FormGroup<
  Record<ConsultationClinicalField, FormControl<string>>
>;

export function createConsultationClinicalForm(): ConsultationClinicalForm {
  const controls = Object.fromEntries(
    consultationClinicalFields.map((field) => [
      field.name,
      new FormControl('', {
        nonNullable: true,
        validators: (control) =>
          clinicalValue(field, control.value) === undefined ? { clinical: true } : null,
      }),
    ])
  ) as ConsultationClinicalForm['controls'];
  return new FormGroup(controls);
}

export function populateConsultationClinicalForm(
  form: ConsultationClinicalForm,
  saved: ConsultationClinicalFields
): void {
  for (const field of consultationClinicalFields) {
    const value = saved[field.name];
    form.controls[field.name].setValue(value == null ? '' : displayedValue(field, value));
  }
}

export function changedConsultationClinicalFields(
  form: ConsultationClinicalForm,
  before?: ConsultationClinicalFields
): Partial<ConsultationClinicalFields> {
  return Object.fromEntries(
    consultationClinicalFields.flatMap((field) => {
      const input = form.controls[field.name].value;
      const next = clinicalValue(field, input);
      const previous = before?.[field.name];
      const comparison =
        typeof previous === 'string'
          ? clinicalValue(field, displayedValue(field, previous))
          : (previous ?? null);
      if (next === undefined || next === comparison) return [];
      return [[field.name, typeof next === 'string' ? input : next]];
    })
  );
}

function displayedValue(field: Field, value: string | number): string {
  const text = String(value);
  // Textareas and single-line inputs normalize line endings differently.
  return field.multiline ? text.replace(/\r\n?/g, '\n') : text.replace(/[\r\n]/g, '');
}

// undefined means invalid. null means genuinely blank and may clear a stored value.
function clinicalValue(field: Field, raw: string): string | number | null | undefined {
  const text = strippedConsultationNote(raw);
  if (!text) return null;
  if (field.scale === undefined) {
    const limit = field.name === 'bloodPressure' ? 32 : 10_000;
    return text.length <= limit && !/[\x00\p{Cs}]/u.test(text) ? text : undefined;
  }
  const decimal = text
    .replace(/[٠-٩۰-۹]/g, (digit) => String(digit.charCodeAt(0) & 15))
    .replace(/[٫,]/g, '.')
    .replace(/−/g, '-');
  if (!/^-?(?:\d+(?:\.\d+)?|\.\d+)$/.test(decimal)) return undefined;
  const fraction = decimal.split('.')[1]?.replace(/0+$/, '') ?? '';
  const number = Number(decimal);
  if (
    fraction.length > field.scale ||
    !Number.isFinite(number) ||
    number < field.minimum! ||
    number > field.maximum!
  )
    return undefined;
  return number === 0 ? 0 : number;
}
