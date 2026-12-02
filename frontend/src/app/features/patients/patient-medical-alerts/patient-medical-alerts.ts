import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  input,
  signal,
  viewChild,
  viewChildren,
} from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { EMPTY, Subject, catchError, map, of, startWith, switchMap } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { PatientMedicalInformationApi } from '../patient-medical-information-api';
import { PatientMedicalAlert } from '../patient-medical-information.model';
import { Instant, PatientId } from '../patient.model';
import {
  RecordDeletion,
  RecordDeletionDialog,
} from '../record-deletion-dialog/record-deletion-dialog';

const batchSize = 20;

@Component({
  selector: 'app-patient-medical-alerts',
  imports: [RecordDeletionDialog],
  templateUrl: './patient-medical-alerts.html',
  styleUrl: './patient-medical-alerts.scss',
})
export class PatientMedicalAlerts {
  readonly patientId = input.required<PatientId>();
  readonly canDeleteRecords = input(false);
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PatientMedicalInformationApi);
  private readonly title = viewChild<ElementRef<HTMLHeadingElement>>('alertsTitle');
  private readonly injector = inject(Injector);
  private readonly triggers = viewChildren<ElementRef<HTMLButtonElement>>('trigger');
  private readonly refreshes = new Subject<void>();
  private readonly records = signal<readonly PatientMedicalAlert[]>([]);
  private readonly displayed = signal(batchSize);
  protected readonly visible = computed(() => this.records().slice(0, this.displayed()));
  protected readonly hasMore = computed(() => this.records().length > this.displayed());
  protected readonly loading = signal(true);
  protected readonly error = signal<TranslationKey | null>(null);
  protected readonly succeeded = signal(false);
  protected readonly deletion = signal<{
    patientId: PatientId;
    alertId: string;
    request: RecordDeletion;
  } | null>(null);
  private readonly dateFormatter = computed(
    () =>
      new Intl.DateTimeFormat(this.i18n.language(), {
        dateStyle: 'medium',
        timeStyle: 'short',
        calendar: 'gregory',
      })
  );

  constructor() {
    toObservable(computed(() => (this.canDeleteRecords() ? this.patientId() : null)))
      .pipe(
        switchMap((patientId) => {
          this.records.set([]);
          this.deletion.set(null);
          this.succeeded.set(false);
          this.displayed.set(batchSize);
          this.error.set(null);
          this.loading.set(patientId !== null);
          if (patientId === null) return EMPTY;
          return this.refreshes.pipe(
            startWith(undefined),
            switchMap(() =>
              this.api.listMedicalAlerts(patientId).pipe(
                map((records) => ({ patientId, records, error: null })),
                catchError((error: unknown) =>
                  of({ patientId, records: null, error: alertListError(error) })
                )
              )
            )
          );
        }),
        takeUntilDestroyed()
      )
      .subscribe(({ patientId, records, error }) => {
        if (this.patientId() !== patientId || !this.canDeleteRecords()) return;
        if (records) this.records.set(records);
        else if (
          error === 'deletionNoAccess' ||
          error === 'deletionRecordUnavailable' ||
          error === 'deletionUnavailable'
        )
          this.records.set([]);
        this.error.set(error);
        this.loading.set(false);
      });
  }

  protected formatDate(value: Instant): string {
    return this.dateFormatter().format(new Date(value));
  }

  protected showMore(): void {
    const firstRevealed = this.visible().length;
    const patientId = this.patientId();
    const document = this.title()?.nativeElement.ownerDocument;
    const previousFocus = document?.activeElement;
    this.displayed.update((count) => count + batchSize);
    afterNextRender(
      {
        write: () => {
          if (this.patientId() !== patientId || !this.canDeleteRecords()) return;
          if (
            document?.activeElement === previousFocus ||
            document?.activeElement === document?.body
          )
            this.triggers()[firstRevealed]?.nativeElement.focus();
        },
      },
      { injector: this.injector }
    );
  }

  protected refresh(): void {
    this.error.set(null);
    this.loading.set(true);
    this.refreshes.next();
  }

  protected openDeletion(alert: PatientMedicalAlert, trigger: HTMLButtonElement): void {
    const patientId = this.patientId();
    if (this.deletion() || !this.canDeleteRecords() || !this.records().includes(alert)) return;
    this.succeeded.set(false);
    this.deletion.set({
      patientId,
      alertId: alert.id,
      request: {
        title: 'deletionAlertTitle',
        recordLabel: `${alert.description} — ${this.formatDate(alert.createdAt)}`,
        trigger,
        delete: () =>
          this.canDeleteRecords() && this.patientId() === patientId
            ? this.api.deleteMedicalAlert(patientId, alert.id)
            : EMPTY,
      },
    });
  }

  protected alertDeleted(): void {
    const current = this.deletion();
    if (!current || current.patientId !== this.patientId() || !this.canDeleteRecords()) return;
    this.deletion.set(null);
    this.records.update((records) => records.filter((record) => record.id !== current.alertId));
    this.succeeded.set(true);
    this.title()?.nativeElement.focus();
    this.refresh();
  }
}

function alertListError(error: unknown): TranslationKey {
  if (error instanceof HttpErrorResponse) {
    if (error.status === 403) return 'deletionNoAccess';
    if (error.status === 404) return 'deletionRecordUnavailable';
    if (error.status === 503 && error.error?.code === 'DELETION_UNAVAILABLE')
      return 'deletionUnavailable';
  }
  return 'deletionAlertsLoadError';
}
