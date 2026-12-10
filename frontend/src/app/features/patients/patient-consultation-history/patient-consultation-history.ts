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
import { toObservable, toSignal } from '@angular/core/rxjs-interop';
import { EMPTY, Observable, Subject, catchError, map, of, startWith, switchMap } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { ConsultationApi } from '../consultation-api';
import { PatientDocuments } from '../patient-documents/patient-documents';
import { WorkspaceTeamAccess } from '../../../layout/workspace-shell/workspace-team-access';
import { PrescriptionEncounter, PrescriptionJob } from '../../prescriptions/prescription-job';
import { Consultation, ConsultationPage } from '../consultation.model';
import { consultationClinicalFields } from '../consultation-clinical-fields';
import { Instant, PatientId } from '../patient.model';
import {
  RecordDeletion,
  RecordDeletionDialog,
} from '../record-deletion-dialog/record-deletion-dialog';
import { PatientConsultationCreate } from '../patient-consultation-create/patient-consultation-create';
import { PatientConsultationEdit } from '../patient-consultation-edit/patient-consultation-edit';

type FormState =
  | { readonly status: 'closed' | 'creating' | 'created' | 'updated' | 'deleted' }
  | { readonly status: 'editing'; readonly id: string };

type PageRequest = { readonly page: number; readonly correctOutOfRange?: boolean };

type HistoryState =
  | { readonly status: 'loading' }
  | { readonly status: 'error'; readonly request: PageRequest }
  | { readonly status: 'ready'; readonly result: ConsultationPage };

const loading: HistoryState = { status: 'loading' };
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
    { patientId: PatientId; page: number; request: RecordDeletion } | null
  >({
    source: this.patientId,
    computation: () => null,
  });
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(ConsultationApi);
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
  private readonly pages = new Subject<PageRequest>();
  private readonly response = toSignal(
    toObservable(this.patientId).pipe(
      switchMap((patientId) =>
        this.pages.pipe(
          startWith({ page: 0 }),
          switchMap((request) => this.load(patientId, request)),
          map((state) => ({ patientId, state }))
        )
      )
    )
  );
  protected readonly state = computed(() => {
    const response = this.response();
    return response?.patientId === this.patientId() ? response.state : loading;
  });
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
    this.pages.next({ page: 0 });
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
    const history = this.state();
    if (
      saved.patientId !== this.patientId() ||
      saved.id !== this.editingId() ||
      history.status !== 'ready'
    )
      return;
    this.formState.set({ status: 'updated' });
    this.requestPage({ page: history.result.page, correctOutOfRange: true });
  }

  protected openDeletion(consultation: Consultation, trigger: HTMLButtonElement): void {
    const history = this.state();
    const patientId = this.patientId();
    if (
      !this.canDeleteRecords() ||
      this.deletion() ||
      consultation.patientId !== patientId ||
      this.formState().status === 'creating' ||
      this.editingId() !== null ||
      history.status !== 'ready' ||
      !history.result.content.includes(consultation)
    )
      return;
    const date = this.formatDate(consultation.consultationDate);
    const note = consultation.note?.trim();
    const snippet = note && note.length > 120 ? `${note.slice(0, 120)}…` : note;
    this.deletion.set({
      patientId,
      page: history.result.page,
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
    this.requestPage({ page: current.page, correctOutOfRange: true });
  }

  protected retry(): void {
    const state = this.state();
    if (state.status === 'error') this.requestPage(state.request);
  }

  protected previousPage(): void {
    const state = this.state();
    if (state.status !== 'ready' || this.editingId() !== null) return;
    const { page, totalPages } = state.result;
    // If a page no longer exists, go straight back to the last available page.
    if (page > 0 && totalPages > 0) this.requestPage({ page: Math.min(page - 1, totalPages - 1) });
  }

  protected nextPage(): void {
    const state = this.state();
    if (state.status !== 'ready' || this.editingId() !== null) return;
    const { page, totalPages } = state.result;
    if (page + 1 < totalPages) this.requestPage({ page: page + 1 });
  }

  protected formatDate(value: Instant): string {
    // An encounter is an instant; use the browser's local time, not the birth-date UTC rule.
    return this.dateFormatter().format(new Date(value));
  }

  protected formatCount(total: number): string {
    const key = countKeys[this.pluralRules().select(total)];
    return this.i18n.text(key).replace('{count}', this.numberFormatter().format(total));
  }

  protected formatPage(page: number, total: number): string {
    const numbers = this.numberFormatter();
    return this.i18n
      .text('consultationPageSummary')
      .replace('{page}', numbers.format(page + 1))
      .replace('{total}', numbers.format(total));
  }

  private requestPage(request: PageRequest): void {
    // The active button leaves the DOM during loading; keep focus in the history section.
    this.historyTitle().nativeElement.focus();
    this.pages.next(request);
  }

  private load(patientId: PatientId, request: PageRequest): Observable<HistoryState> {
    return this.api.listConsultations(patientId, request.page, 20).pipe(
      switchMap((result) => {
        const lastPage = Math.max(result.totalPages - 1, 0);
        if (request.correctOutOfRange && request.page > lastPage) {
          // Retry at a strictly lower page rather than chasing the edited row.
          return this.load(patientId, { page: lastPage, correctOutOfRange: true });
        }
        return of<HistoryState>({ status: 'ready', result });
      }),
      catchError(() => of<HistoryState>({ status: 'error', request })),
      startWith(loading)
    );
  }
}
