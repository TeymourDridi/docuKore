import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  DestroyRef,
  ElementRef,
  Injector,
  OnInit,
  afterNextRender,
  computed,
  inject,
  input,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { NgTemplateOutlet } from '@angular/common';
import { EMPTY, Observable, Subject, catchError, concatMap, from, map, of, switchMap } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { Language, TranslationKey } from '../../../i18n/translations';
import { PatientMedicalInformationApi } from '../patient-medical-information-api';
import {
  AllergenType,
  PatientAllergy,
  PatientCondition,
  ReactionSeverity,
  UpdateAllergyRequest,
  UpdateConditionRequest,
  allergenTypes,
  reactionSeverities,
} from '../patient-medical-information.model';
import { PatientMedicalNameInput } from '../patient-medical-name-input/patient-medical-name-input';
import { PatientId } from '../patient.model';
import {
  RecordDeletion,
  RecordDeletionDialog,
} from '../record-deletion-dialog/record-deletion-dialog';
import {
  MedicalField,
  MedicalFieldErrors,
  apiFieldErrors,
  stripMedicalName,
  validateMedicalName,
  validateMedicalText,
  validateOnsetDate,
  writeErrorKey,
} from './medical-information-validation';

type MedicalEntry = PatientAllergy | PatientCondition;

function asAllergy(entry: MedicalEntry | null): PatientAllergy | null {
  return entry && 'allergenName' in entry ? entry : null;
}

class MedicalDraft {
  readonly form;
  readonly optionalOpen;
  readonly serverErrors = signal<MedicalFieldErrors>({});
  readonly error = signal<TranslationKey | null>(null);
  readonly type;

  constructor(
    readonly id: string,
    readonly original: MedicalEntry | null,
    isAllergy: boolean,
    readonly lookup: (query: string, language: Language) => Observable<readonly string[]>
  ) {
    const allergy = asAllergy(original);
    const condition = original && 'conditionName' in original ? original : null;
    const text = condition ? condition.note : allergy?.reactionDescription;
    this.optionalOpen = signal(Boolean(text || allergy?.onsetDate));
    this.type = signal<AllergenType | ''>(allergy?.allergenType ?? '');
    this.form = new FormGroup({
      name: new FormControl(allergy?.allergenName ?? condition?.conditionName ?? '', {
        nonNullable: true,
        validators: validateMedicalName,
      }),
      allergenType: new FormControl<AllergenType | ''>(this.type(), {
        nonNullable: true,
        validators: isAllergy ? Validators.required : [],
      }),
      reactionSeverity: new FormControl<ReactionSeverity>(allergy?.reactionSeverity ?? 'UNKNOWN', {
        nonNullable: true,
      }),
      text: new FormControl(text ?? '', {
        nonNullable: true,
        validators: validateMedicalText(isAllergy ? undefined : 500),
      }),
      onsetDate: new FormControl(allergy?.onsetDate ?? '', {
        nonNullable: true,
        validators: isAllergy ? validateOnsetDate : [],
      }),
    });
    this.form.controls.allergenType.valueChanges.subscribe((type) => this.type.set(type));
    for (const field of Object.keys(this.form.controls) as MedicalField[]) {
      this.form.controls[field].valueChanges.subscribe(() => {
        if (this.serverErrors()[field])
          this.serverErrors.update((errors) => ({ ...errors, [field]: undefined }));
      });
    }
  }

  untouched(): boolean {
    const value = this.form.getRawValue();
    return (
      !value.name &&
      !value.allergenType &&
      value.reactionSeverity === 'UNKNOWN' &&
      !value.text &&
      !value.onsetDate
    );
  }
}

@Component({
  selector: 'app-patient-medical-information',
  imports: [NgTemplateOutlet, ReactiveFormsModule, PatientMedicalNameInput, RecordDeletionDialog],
  templateUrl: './patient-medical-information.html',
  styleUrl: './patient-medical-information.scss',
})
export class PatientMedicalInformation implements OnInit {
  readonly patientId = input.required<PatientId>();
  readonly kind = input.required<'allergy' | 'condition'>();
  readonly canDeleteRecords = input(false);
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PatientMedicalInformationApi);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly addButton = viewChild<ElementRef<HTMLButtonElement>>('addButton');
  private readonly sectionTitle =
    viewChild.required<ElementRef<HTMLHeadingElement>>('sectionTitle');
  protected readonly deletion = signal<{
    patientId: PatientId;
    entryId: string;
    request: RecordDeletion;
  } | null>(null);
  private readonly refreshes = new Subject<void>();
  private nextDraftId = 0;
  private readonly records = signal<readonly MedicalEntry[]>([]);
  protected readonly isAllergy = computed(() => this.kind() === 'allergy');
  protected readonly title = computed(() =>
    this.isAllergy() ? 'medicalAllergiesTitle' : 'medicalConditionsTitle'
  );
  protected readonly addLabel = computed(() =>
    this.isAllergy() ? 'medicalAddAllergy' : 'medicalAddCondition'
  );
  protected readonly nameLabel = computed(() =>
    this.isAllergy() ? 'medicalAllergenName' : 'medicalConditionName'
  );
  protected readonly active = computed(() => this.records().filter((entry) => entry.isActive));
  protected readonly inactive = computed(() => this.records().filter((entry) => !entry.isActive));
  protected readonly drafts = signal<readonly MedicalDraft[]>([]);
  protected readonly busy = signal(false);
  protected readonly loaded = signal(false);
  protected readonly loadError = signal<TranslationKey | null>(null);
  protected readonly statusError = signal<TranslationKey | null>(null);
  protected readonly saved = signal<
    'medicalSaved' | 'medicalPartiallySaved' | 'deletionMedicalSuccess' | null
  >(null);
  protected readonly editingEntryId = computed(() => this.drafts()[0]?.original?.id ?? null);
  protected readonly revision = signal(0);
  protected readonly types = allergenTypes;
  protected readonly severities = reactionSeverities;
  protected readonly typeLabels: Record<AllergenType, TranslationKey> = {
    DRUG: 'medicalDrug',
    FOOD: 'medicalFood',
    ENVIRONMENTAL: 'medicalEnvironmental',
    OTHER: 'medicalOther',
  };
  protected readonly severityLabels: Record<ReactionSeverity, TranslationKey> = {
    UNKNOWN: 'medicalUnknown',
    MILD: 'medicalMild',
    MODERATE: 'medicalModerate',
    SEVERE: 'medicalSevere',
    LIFE_THREATENING: 'medicalLifeThreatening',
  };
  protected readonly asAllergy = asAllergy;
  private readonly dateFormatter = computed(
    () =>
      new Intl.DateTimeFormat(this.i18n.language(), {
        dateStyle: 'medium',
        calendar: 'gregory',
        timeZone: 'UTC',
      })
  );

  ngOnInit(): void {
    // The detail page keys each section by its confirmed patient ID.
    this.refreshes
      .pipe(
        switchMap(() => {
          this.loadError.set(null);
          const request: Observable<readonly MedicalEntry[]> = this.isAllergy()
            ? this.api.listAllergies(this.patientId())
            : this.api.listConditions(this.patientId());
          return request.pipe(
            map((records) => ({ records, error: null })),
            catchError((error: unknown) => of({ records: null, error: this.listErrorKey(error) }))
          );
        }),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe(({ records, error }) => {
        if (records) {
          this.records.set(records);
          this.loaded.set(true);
        } else if (error === 'medicalNoAccess' || error === 'medicalRecordUnavailable') {
          this.records.set([]);
          this.drafts.set([]);
          this.saved.set(null);
          this.loaded.set(false);
        }
        this.loadError.set(error);
      });
    this.refresh();
  }

  protected refresh(): void {
    this.refreshes.next();
  }

  protected dateLabel(date: string): string {
    return this.dateFormatter().format(new Date(date));
  }

  protected entryName(entry: MedicalEntry): string {
    return 'allergenName' in entry ? entry.allergenName : entry.conditionName;
  }

  protected entryText(entry: MedicalEntry): string | null {
    return 'allergenName' in entry ? entry.reactionDescription : entry.note;
  }

  protected open(original: MedicalEntry | null = null): void {
    if (this.busy() || this.drafts().length) return;
    this.statusError.set(null);
    this.saved.set(null);
    const draft = this.makeDraft(original);
    this.drafts.set([draft]);
    this.focusDraft(draft);
  }

  protected insertLine(after: MedicalDraft): void {
    if (this.busy() || after.original) return;
    const draft = this.makeDraft(null);
    this.drafts.update((drafts) =>
      drafts.flatMap((item) => (item === after ? [item, draft] : [item]))
    );
    this.focusDraft(draft);
  }

  protected removeLine(draft: MedicalDraft): void {
    if (this.busy()) return;
    const index = this.drafts().indexOf(draft);
    const remaining = this.drafts().filter((item) => item !== draft);
    if (!remaining.length) {
      this.close();
      return;
    }
    this.drafts.set(remaining);
    this.focusDraft(remaining[Math.min(index, remaining.length - 1)]);
  }

  protected close(): void {
    if (this.busy()) return;
    this.drafts.set([]);
    this.focusAdd();
  }

  protected errorFor(draft: MedicalDraft, field: MedicalField): string | null {
    const control = draft.form.controls[field];
    const key =
      draft.serverErrors()[field] ??
      (control.touched && control.invalid ? this.validationKey(draft, field) : null);
    return key ? this.i18n.text(key) : null;
  }

  protected save(): void {
    if (this.busy() || !this.drafts().length) return;
    const drafts = this.drafts();
    const used = drafts.filter((draft) => draft.original || !draft.untouched());
    const batch = used.length ? used : drafts.slice(0, 1);
    for (const draft of batch) {
      draft.error.set(null);
      draft.serverErrors.set({});
      draft.form.markAllAsTouched();
      this.revealOptionalError(draft);
    }
    const invalid = batch.find((draft) => draft.form.invalid);
    if (invalid) {
      this.focusDraft(invalid, true);
      return;
    }
    const editing = batch[0].original !== null;
    this.busy.set(true);
    this.saved.set(null);
    let wrote = false;
    this.drafts.set(batch);
    from(batch)
      .pipe(
        concatMap((draft) =>
          this.write(draft).pipe(
            map((record) => ({ draft, record, error: null })),
            catchError((error: unknown) => of({ draft, record: null, error }))
          )
        ),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe({
        next: ({ draft, record, error }) => {
          if (record) {
            wrote = true;
            this.store(record);
            this.drafts.update((remaining) => remaining.filter((item) => item !== draft));
          } else {
            draft.serverErrors.set(apiFieldErrors(error, this.isAllergy()));
            draft.error.set(writeErrorKey(error));
            this.revealOptionalError(draft);
          }
        },
        complete: () => {
          if (this.destroyRef.destroyed) return;
          this.busy.set(false);
          if (!this.drafts().length) this.focusAdd();
          if (wrote) {
            this.saved.set(this.drafts().length ? 'medicalPartiallySaved' : 'medicalSaved');
            if (!editing) this.revision.update((value) => value + 1);
            this.refresh();
          }
        },
      });
  }

  protected openDeletion(entry: MedicalEntry, trigger: HTMLButtonElement): void {
    const patientId = this.patientId();
    if (
      !this.canDeleteRecords() ||
      this.deletion() ||
      this.busy() ||
      entry.patientId !== patientId ||
      this.editingEntryId() === entry.id ||
      !this.records().includes(entry)
    )
      return;
    const allergy = asAllergy(entry);
    const status = this.i18n.text(entry.isActive ? 'medicalActive' : 'medicalInactive');
    const type = allergy ? ` — ${this.i18n.text(this.typeLabels[allergy.allergenType])}` : '';
    this.saved.set(null);
    this.deletion.set({
      patientId,
      entryId: entry.id,
      request: {
        title: allergy ? 'deletionAllergyTitle' : 'deletionConditionTitle',
        recordLabel: `${this.entryName(entry)}${type} — ${status}`,
        trigger,
        delete: () => {
          if (!this.canDeleteRecords() || this.patientId() !== patientId) return EMPTY;
          return allergy
            ? this.api.deleteAllergy(patientId, entry.id)
            : this.api.deleteCondition(patientId, entry.id);
        },
      },
    });
  }

  protected entryDeleted(): void {
    const current = this.deletion();
    if (!current || current.patientId !== this.patientId()) return;
    this.deletion.set(null);
    this.records.update((records) => records.filter((entry) => entry.id !== current.entryId));
    this.revision.update((value) => value + 1);
    this.saved.set('deletionMedicalSuccess');
    this.sectionTitle().nativeElement.focus();
    this.refresh();
  }

  protected toggleStatus(entry: MedicalEntry): void {
    if (this.busy() || this.drafts().length) return;
    this.busy.set(true);
    this.statusError.set(null);
    this.saved.set(null);
    const changes = { isActive: !entry.isActive };
    const request: Observable<MedicalEntry> =
      'allergenName' in entry
        ? this.api.updateAllergy(this.patientId(), entry.id, changes)
        : this.api.updateCondition(this.patientId(), entry.id, changes);
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (record) => {
        this.store(record);
        this.busy.set(false);
        this.saved.set('medicalSaved');
        this.refresh();
      },
      error: (error: unknown) => {
        this.busy.set(false);
        this.statusError.set(writeErrorKey(error));
      },
    });
  }

  private makeDraft(original: MedicalEntry | null): MedicalDraft {
    const lookup = (query: string, language: Language): Observable<readonly string[]> => {
      if (!this.isAllergy()) return this.api.suggestConditionNames(query, language);
      const type = draft.type();
      return type ? this.api.suggestAllergenNames(type, query, language) : of([]);
    };
    const draft = new MedicalDraft(
      `${this.kind()}-${++this.nextDraftId}`,
      original,
      this.isAllergy(),
      lookup
    );
    return draft;
  }

  private write(draft: MedicalDraft): Observable<MedicalEntry> {
    const { name, text, allergenType, reactionSeverity, onsetDate } = draft.form.getRawValue();
    const value = stripMedicalName(name);
    const original = draft.original;
    const id = this.patientId();
    if (this.isAllergy()) {
      if (!allergenType) throw new Error('An allergy type must be selected');
      const allergy = asAllergy(original);
      if (!allergy) {
        return this.api.createAllergy(id, {
          allergenType,
          allergenName: value,
          reactionSeverity,
          ...(text !== '' && { reactionDescription: text }),
          ...(onsetDate !== '' && { onsetDate }),
        });
      }
      const changes: UpdateAllergyRequest = {
        ...(name !== allergy.allergenName &&
          value !== allergy.allergenName && { allergenName: value }),
        ...(allergenType !== allergy.allergenType && { allergenType }),
        ...(reactionSeverity !== allergy.reactionSeverity && { reactionSeverity }),
        ...(text !== (allergy.reactionDescription ?? '') && { reactionDescription: text || null }),
        ...(onsetDate !== (allergy.onsetDate ?? '') && { onsetDate: onsetDate || null }),
      };
      return this.api.updateAllergy(id, allergy.id, changes);
    }
    if (!original || !('conditionName' in original)) {
      return this.api.createCondition(id, {
        conditionName: value,
        ...(text !== '' && { note: text }),
      });
    }
    const changes: UpdateConditionRequest = {
      ...(name !== original.conditionName &&
        value !== original.conditionName && { conditionName: value }),
      ...(text !== (original.note ?? '') && { note: text || null }),
    };
    return this.api.updateCondition(id, original.id, changes);
  }

  private validationKey(draft: MedicalDraft, field: MedicalField): TranslationKey {
    switch (field) {
      case 'name':
        return draft.form.controls.name.hasError('required')
          ? 'medicalNameRequired'
          : 'medicalNameInvalid';
      case 'allergenType':
        return 'medicalTypeRequired';
      case 'reactionSeverity':
        return 'medicalSeverityInvalid';
      case 'onsetDate':
        return 'medicalDateInvalid';
      case 'text':
        return this.isAllergy() ? 'medicalReactionInvalid' : 'medicalNoteInvalid';
    }
  }

  private listErrorKey(error: unknown): TranslationKey {
    if (error instanceof HttpErrorResponse) {
      if (error.status === 403) return 'medicalNoAccess';
      if (error.status === 404) return 'medicalRecordUnavailable';
    }
    return 'medicalLoadError';
  }

  private store(entry: MedicalEntry): void {
    this.records.update((records) =>
      records.some((record) => record.id === entry.id)
        ? records.map((record) => (record.id === entry.id ? entry : record))
        : [entry, ...records]
    );
  }

  private revealOptionalError(draft: MedicalDraft): void {
    if (this.errorFor(draft, 'text') || this.errorFor(draft, 'onsetDate'))
      draft.optionalOpen.set(true);
  }

  private focusDraft(draft: MedicalDraft, invalid = false): void {
    afterNextRender(
      {
        write: () => {
          const row = this.host.nativeElement.querySelector(`#${draft.id}`);
          const selector = invalid
            ? '[aria-invalid="true"]'
            : this.isAllergy() && !draft.type()
              ? 'select[name="allergenType"]'
              : 'input[role="combobox"]';
          row?.querySelector<HTMLElement>(selector)?.focus();
        },
      },
      { injector: this.injector }
    );
  }

  private focusAdd(): void {
    afterNextRender(
      {
        write: () => {
          const host = this.host.nativeElement;
          const document = host.ownerDocument;
          if (document.activeElement === document.body || host.contains(document.activeElement)) {
            this.addButton()?.nativeElement.focus();
          }
        },
      },
      { injector: this.injector }
    );
  }
}
