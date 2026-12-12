import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  input,
  linkedSignal,
  viewChild,
} from '@angular/core';
import { EMPTY, map } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { WorkspaceTeamAccess } from '../../../layout/workspace-shell/workspace-team-access';
import { PrescriptionEncounter, PrescriptionJob } from '../../prescriptions/prescription-job';
import { ConsultationApi } from '../consultation-api';
import { consultationClinicalFields } from '../consultation-clinical-fields';
import { Consultation } from '../consultation.model';
import { createDossierFeed } from '../dossier-feed';
import { DossierScrollEnd } from '../dossier-scroll-end';
import { PatientConsultationCreate } from '../patient-consultation-create/patient-consultation-create';
import { PatientConsultationEdit } from '../patient-consultation-edit/patient-consultation-edit';
import { PatientDocumentChanges } from '../patient-document-api';
import { PatientDocuments } from '../patient-documents/patient-documents';
import { Instant, PatientId } from '../patient.model';
import {
  RecordDeletion,
  RecordDeletionDialog,
} from '../record-deletion-dialog/record-deletion-dialog';

type FormState =
  | { readonly status: 'closed' | 'creating' | 'created' | 'updated' | 'deleted' }
  | { readonly status: 'editing'; readonly id: string };

const countKeys: Record<Intl.LDMLPluralRule, TranslationKey> = {
  zero: 'consultationCountZero',
  one: 'consultationCountOne',
  two: 'consultationCountTwo',
  few: 'consultationCountFew',
  many: 'consultationCountMany',
  other: 'consultationCountOther',
};

@Component({
  selector: 'app-patient-consultation-history',
  imports: [
    DossierScrollEnd,
    PatientConsultationCreate,
    PatientConsultationEdit,
    RecordDeletionDialog,
    PrescriptionJob,
    PatientDocuments,
  ],
  templateUrl: './patient-consultation-history.html',
  styleUrl: './patient-consultation-history.scss',
})
export class PatientConsultationHistory {
  readonly patientId = input.required<PatientId>();
  readonly canDeleteRecords = input(false);
  readonly prescriptionPatient = input<string | null>(null);
  protected readonly teamAccess = inject(WorkspaceTeamAccess, { optional: true });
  protected readonly prescription = linkedSignal<PatientId | null, PrescriptionEncounter | null>({
    source: () =>
      this.prescriptionPatient() && this.teamAccess?.canManageTeam() ? this.patientId() : null,
    computation: () => null,
  });

  protected openPrescription(visit: Consultation): void {
    const name = this.prescriptionPatient();
    if (!name || !this.teamAccess?.canManageTeam() || visit.patientId !== this.patientId()) return;
    if (this.prescription()?.consultationId === visit.id) return;
    this.prescription.set({
      patientId: visit.patientId,
      consultationId: visit.id,
      label: `${name} — ${this.formatDate(visit.consultationDate)}`,
    });
  }
  protected readonly deletion = linkedSignal<
    PatientId,
    { patientId: PatientId; request: RecordDeletion } | null
  >({
    source: this.patientId,
    computation: () => null,
  });
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(ConsultationApi);
  private readonly documentChanges = inject(PatientDocumentChanges);
  private readonly injector = inject(Injector);
  private readonly newConsultation = viewChild<ElementRef<HTMLButtonElement>>('newConsultation');
  protected readonly formState = linkedSignal<PatientId, FormState>({
    source: this.patientId,
    computation: () => ({ status: 'closed' }),
  });
  protected readonly editingId = computed(() => {
    const form = this.formState();
    return form.status === 'editing' ? form.id : null;
  });
  private readonly editor = viewChild(PatientConsultationEdit);
  protected readonly savingEdit = computed(() => this.editor()?.saving() ?? false);
  private readonly historyTitle =
    viewChild.required<ElementRef<HTMLHeadingElement>>('historyTitle');
  protected readonly feed = createDossierFeed(this.patientId, (patientId, page) =>
    this.api
      .listConsultations(patientId, page)
      .pipe(map(({ content, ...pagination }) => ({ items: content, ...pagination })))
  );
  private readonly dateFormatter = computed(
    () =>
      new Intl.DateTimeFormat(this.i18n.language(), {
        dateStyle: 'long',
        timeStyle: 'short',
        calendar: 'gregory',
      })
  );
  private readonly numberFormatter = computed(() => new Intl.NumberFormat(this.i18n.language()));
  private readonly pluralRules = computed(() => new Intl.PluralRules(this.i18n.language()));

  protected clinicalDetails(consultation: Consultation) {
    const numbers = this.numberFormatter();
    return consultationClinicalFields.flatMap(({ name, label, unit }) => {
      const value = consultation[name];
      if (value == null) return [];
      return [{ label, unit, value: typeof value === 'number' ? numbers.format(value) : value }];
    });
  }

  protected openCreation(): void {
    if (this.editingId() === null) this.formState.set({ status: 'creating' });
  }

  protected closeCreation(): void {
    this.finishCreation('closed');
  }

  protected consultationCreated(patientId: PatientId): void {
    if (patientId !== this.patientId() || this.formState().status !== 'creating') return;
    this.finishCreation('created');
    this.feed.refresh();
  }

  private finishCreation(status: 'closed' | 'created'): void {
    const patientId = this.patientId();
    this.formState.set({ status });
    afterNextRender(
      {
        write: () => {
          if (this.patientId() === patientId) this.newConsultation()?.nativeElement.focus();
        },
      },
      { injector: this.injector }
    );
  }

  protected openEdit(consultation: Consultation): void {
    if (
      consultation.patientId !== this.patientId() ||
      this.formState().status === 'creating' ||
      this.savingEdit()
    )
      return;
    this.formState.set({ status: 'editing', id: consultation.id });
  }

  protected closeEdit(consultation: Consultation, trigger: HTMLButtonElement): void {
    if (
      consultation.patientId !== this.patientId() ||
      consultation.id !== this.editingId() ||
      this.savingEdit()
    )
      return;
    this.formState.set({ status: 'closed' });
    trigger.focus();
  }

  protected consultationUpdated(saved: Consultation): void {
    if (saved.patientId !== this.patientId() || saved.id !== this.editingId()) return;
    this.formState.set({ status: 'updated' });
    this.historyTitle().nativeElement.focus();
    this.feed.refresh();
  }

  protected openDeletion(consultation: Consultation, trigger: HTMLButtonElement): void {
    const patientId = this.patientId();
    if (
      !this.canDeleteRecords() ||
      this.deletion() ||
      consultation.patientId !== patientId ||
      this.formState().status === 'creating' ||
      this.editingId() !== null ||
      !this.feed.state().items.includes(consultation)
    )
      return;
    const date = this.formatDate(consultation.consultationDate);
    const note = consultation.note?.trim();
    const snippet = note && note.length > 120 ? `${note.slice(0, 120)}…` : note;
    this.deletion.set({
      patientId,
      request: {
        title: 'deletionConsultationTitle',
        recordLabel: snippet ? `${date} — ${snippet}` : date,
        trigger,
        delete: () =>
          this.canDeleteRecords() && this.patientId() === patientId
            ? this.api.deleteConsultation(patientId, consultation.id)
            : EMPTY,
      },
    });
  }

  protected consultationDeleted(): void {
    const current = this.deletion();
    if (!current || current.patientId !== this.patientId()) return;
    this.deletion.set(null);
    this.formState.set({ status: 'deleted' });
    this.documentChanges.notify(current.patientId);
    this.historyTitle().nativeElement.focus();
    this.feed.refresh();
  }

  protected formatDate(value: Instant): string {
    // An encounter is an instant; use the browser's local time, not the birth-date UTC rule.
    return this.dateFormatter().format(new Date(value));
  }

  protected formatCount(total: number): string {
    const key = countKeys[this.pluralRules().select(total)];
    return this.i18n.text(key).replace('{count}', this.numberFormatter().format(total));
  }
}
