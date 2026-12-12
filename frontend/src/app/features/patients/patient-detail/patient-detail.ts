import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import {
  EMPTY,
  Subject,
  catchError,
  distinctUntilChanged,
  map,
  of,
  startWith,
  switchMap,
  tap,
} from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { CabinetDeletionAccess } from '../../deletion-permissions/cabinet-deletion-access';
import { PatientApi } from '../patient-api';
import { PatientDocuments } from '../patient-documents/patient-documents';
import { patientDateFormatter } from '../patient-date';
import { PatientConsultationHistory } from '../patient-consultation-history/patient-consultation-history';
import { PatientEdit } from '../patient-edit/patient-edit';
import { PatientMedicalAlerts } from '../patient-medical-alerts/patient-medical-alerts';
import { PatientMedicalInformation } from '../patient-medical-information/patient-medical-information';
import {
  PatientDetail as PatientRecord,
  PatientId,
  patientDeletedNavigation,
} from '../patient.model';
import {
  RecordDeletion,
  RecordDeletionDialog,
} from '../record-deletion-dialog/record-deletion-dialog';

type DetailState =
  | { readonly status: 'loading' | 'notFound' | 'error' }
  | { readonly status: 'ready'; readonly patient: PatientRecord };

const loading: DetailState = { status: 'loading' };
const patientIdPattern = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;

@Component({
  selector: 'app-patient-detail',
  imports: [
    RouterLink,
    PatientEdit,
    PatientMedicalInformation,
    PatientConsultationHistory,
    PatientMedicalAlerts,
    RecordDeletionDialog,
    PatientDocuments,
  ],
  templateUrl: './patient-detail.html',
  styleUrl: './patient-detail.scss',
})
export class PatientDetail {
  protected readonly i18n = inject(LanguageService);
  private readonly route = inject(ActivatedRoute);
  private readonly patientApi = inject(PatientApi);
  private readonly router = inject(Router);
  private readonly injector = inject(Injector);
  private readonly deletionAccess = inject(CabinetDeletionAccess, { optional: true });
  protected readonly canDeleteRecords = computed(
    () => this.deletionAccess?.canDeleteRecords() === true
  );
  protected readonly deletion = signal<{ patientId: PatientId; request: RecordDeletion } | null>(
    null
  );
  private readonly consultationSection = viewChild<ElementRef<HTMLElement>>('consultationSection');
  private readonly documentSection = viewChild<ElementRef<HTMLElement>>('documentSection');
  private readonly editButton = viewChild<ElementRef<HTMLButtonElement>>('editButton');
  private readonly recordTitle = viewChild.required<ElementRef<HTMLHeadingElement>>('recordTitle');
  private readonly reloads = new Subject<void>();
  protected readonly deleted = signal(false);
  protected readonly editingPatient = signal<PatientRecord | null>(null);
  protected readonly editSucceeded = signal(false);
  // Keep the mounted clinical sections and their drafts through a same-patient refresh only.
  protected readonly confirmedPatient = signal<{
    readonly id: PatientId;
    readonly name: string;
  } | null>(null);
  protected readonly confirmedPatientId = computed(() => this.confirmedPatient()?.id ?? null);
  private readonly dateFormatter = computed(() => patientDateFormatter(this.i18n.language()));

  protected readonly state = toSignal(
    this.route.paramMap.pipe(
      map((params) => params.get('patientId')?.toLowerCase() ?? null),
      distinctUntilChanged(),
      tap(() => {
        this.confirmedPatient.set(null);
        this.deletion.set(null);
        this.deleted.set(false);
        this.editingPatient.set(null);
        this.editSucceeded.set(false);
      }),
      switchMap((patientId) =>
        patientId === null || !patientIdPattern.test(patientId)
          ? of<DetailState>({ status: 'notFound' })
          : this.reloads.pipe(
              startWith(undefined),
              switchMap(() => this.load(patientId))
            )
      )
    ),
    { initialValue: loading }
  );

  protected openDeletion(patient: PatientRecord, trigger: HTMLButtonElement): void {
    if (!this.isDeletionTarget(patient.id) || this.deletion()) return;
    this.deletion.set({
      patientId: patient.id,
      request: {
        title: 'deletionPatientTitle',
        recordLabel: `${patient.firstName} ${patient.familyName} — ${patient.patientNumber}`,
        trigger,
        preview: () =>
          this.isDeletionTarget(patient.id) ? this.patientApi.getDeletionImpact(patient.id) : EMPTY,
        delete: (token) =>
          token && this.isDeletionTarget(patient.id)
            ? this.patientApi.deletePatient(patient.id, token)
            : EMPTY,
      },
    });
  }

  protected patientDeleted(patientId: PatientId): void {
    if (!this.isDeletionTarget(patientId)) return;
    this.deletion.set(null);
    this.confirmedPatient.set(null);
    this.editSucceeded.set(false);
    this.deleted.set(true);
    if (this.router.currentNavigation() === null) {
      void this.router.navigate(['/workspace/patients'], {
        replaceUrl: true,
        info: patientDeletedNavigation,
      });
    }
  }

  private isDeletionTarget(patientId: PatientId): boolean {
    const detail = this.state();
    return (
      this.canDeleteRecords() &&
      !this.deleted() &&
      this.editingPatient() === null &&
      this.confirmedPatientId() === patientId &&
      detail.status === 'ready' &&
      detail.patient.id === patientId
    );
  }

  protected focusSection(target: 'consultations' | 'documents'): void {
    const section = target === 'consultations' ? this.consultationSection() : this.documentSection();
    if (!section) return;
    section.nativeElement.focus({ preventScroll: true });
    section.nativeElement.scrollIntoView?.({ block: 'start' });
  }

  protected retry(): void {
    if (this.state().status === 'error') this.reloads.next();
  }

  protected openEdit(patient: PatientRecord): void {
    this.editSucceeded.set(false);
    this.editingPatient.set(patient);
  }

  protected cancelEdit(): void {
    this.editingPatient.set(null);
    afterNextRender(
      { write: () => this.editButton()?.nativeElement.focus() },
      { injector: this.injector }
    );
  }

  protected patientSaved(patient: PatientRecord): void {
    if (this.editingPatient() !== patient) return;
    this.editingPatient.set(null);
    this.editSucceeded.set(true);
    this.reloads.next();
    this.recordTitle().nativeElement.focus();
  }

  protected formatDate(value: string): string {
    // Date-only values are parsed and formatted in UTC so their calendar day does not shift.
    return this.dateFormatter().format(new Date(value));
  }

  private load(patientId: PatientId) {
    return this.patientApi.getPatient(patientId).pipe(
      map((patient): DetailState => ({ status: 'ready', patient })),
      catchError((error: unknown) =>
        of<DetailState>({
          status: error instanceof HttpErrorResponse && error.status === 404 ? 'notFound' : 'error',
        })
      ),
      tap((detail) =>
        this.confirmedPatient.set(
          detail.status === 'ready'
            ? { id: patientId, name: `${detail.patient.firstName} ${detail.patient.familyName}` }
            : null
        )
      ),
      startWith(loading)
    );
  }
}
