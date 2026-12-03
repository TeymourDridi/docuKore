import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  DestroyRef,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { AuthService } from '../../auth/auth.service';
import { FormControl, ReactiveFormsModule, Validators } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { Subject, catchError, map, of, startWith, switchMap, takeUntil } from 'rxjs';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import { PatientApi } from '../patients/patient-api';
import { AgendaTimeZone } from './agenda-time-zone';
import { AppointmentApi } from './appointment-api';
import { AppointmentDialog } from './appointment-dialog';
import { AppointmentHistory } from './appointment-history';
import {
  AgendaContext,
  AppointmentDayPage,
  AppointmentDetail,
  AppointmentRow,
  AppointmentStatus,
  appointmentErrorKey,
  appointmentStatusKey,
} from './appointment.model';

const daySize = 20;

type ReadState<T> =
  | { readonly kind: 'loading' }
  | { readonly kind: 'error'; readonly key: TranslationKey }
  | { readonly kind: 'ready'; readonly value: T };

const loading = { kind: 'loading' } as const;
const statusActions = {
  ARRIVED: 'appointments.action.ARRIVED',
  IN_PROGRESS: 'appointments.action.IN_PROGRESS',
  COMPLETED: 'appointments.action.COMPLETED',
  NO_SHOW: 'appointments.action.NO_SHOW',
  CANCELLED: 'appointments.action.CANCELLED',
} as const;

type DetailTarget = { readonly id: string; readonly trigger: HTMLElement };
type ContextRequest = {
  readonly goToday: boolean;
  readonly dateAtRequest: string | null;
  readonly navigation: number;
  readonly cancelOnly?: boolean;
};

@Component({
  selector: 'app-agenda-day',
  imports: [AgendaTimeZone, AppointmentDialog, AppointmentHistory, ReactiveFormsModule, RouterLink],
  templateUrl: './agenda-day.html',
  styleUrl: './agenda-day.scss',
})
export class AgendaDay {
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(AppointmentApi);
  private readonly patients = inject(PatientApi);
  private readonly patientRequest = signal<string | null>(null);
  private readonly selectionHandled = signal(false);
  private readonly selectionRetry = signal(0);
  protected readonly selectionLoading = signal(false);
  protected readonly selectionError = signal<TranslationKey | null>(null);
  protected readonly returnPatientId = signal<string | null>(null);
  private readonly selectionQuery = computed(() => {
    const id = this.patientRequest();
    return id !== null && !this.selectionHandled() && this.canWrite() && this.timeZone()
      ? { id, accountId: this.accountId(), retry: this.selectionRetry() }
      : null;
  });
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly auth = inject(AuthService);
  private readonly destroy = inject(DestroyRef);
  private readonly injector = inject(Injector);

  private readonly contextRequests = new Subject<ContextRequest>();
  private navigation = 0;
  private readonly accountId = signal<string | null>(this.auth.account()?.id ?? null);
  private readonly detailsClosed = new Subject<void>();
  private readonly dateQuery = signal<string | null>(null);
  private readonly pageIndex = signal(0);
  private readonly revision = signal(0);
  private readonly detailRequest = new Subject<string>();
  private readonly detailDialog = viewChild<ElementRef<HTMLDialogElement>>('detailDialog');
  private readonly detailClose = viewChild<ElementRef<HTMLButtonElement>>('detailClose');
  private readonly keepAppointment = viewChild<ElementRef<HTMLButtonElement>>('keepAppointment');
  private readonly dateInput = viewChild<ElementRef<HTMLInputElement>>('dateInput');
  private cancellationTrigger: HTMLElement | null = null;

  protected readonly context = signal<AgendaContext | null>(null);
  protected readonly checkingContext = signal(true);
  protected readonly permissionRevision = signal(0);
  protected readonly contextError = signal<TranslationKey | null>(null);
  protected readonly canWrite = computed(() =>
    Boolean(
      this.context()?.canWrite &&
      !this.checkingContext() &&
      !this.contextError() &&
      !this.reconcilingTimeZone()
    )
  );
  protected readonly date = computed(() => this.dateQuery() ?? this.context()?.today ?? null);
  private readonly reconcilingTimeZone = signal(false);
  private readonly timeZone = computed(() => this.context()?.timeZone ?? null);
  protected readonly timezoneContext = computed(() => {
    const context = this.context();
    if (!context) return null;
    return this.canWrite()
      ? context
      : { ...context, canWrite: false, canInitializeTimeZone: false };
  });
  private readonly dayQuery = computed(() => {
    const date = this.date();
    const timeZone = this.timeZone();
    return date && timeZone && !this.reconcilingTimeZone()
      ? {
          date,
          timeZone,
          page: this.pageIndex(),
          revision: this.revision(),
          accountId: this.accountId(),
        }
      : null;
  });
  private readonly dayResult = signal<{
    query: ReturnType<AgendaDay['dayQuery']>;
    state: ReadState<AppointmentDayPage>;
  } | null>(null);
  protected readonly day = computed(() => {
    const result = this.dayResult();
    return result && result.query === this.dayQuery() ? result.state : loading;
  });
  protected readonly selectedDetail = signal<DetailTarget | null>(null);
  protected readonly detail = signal<ReadState<AppointmentDetail>>(loading);
  protected readonly editor = signal<{
    appointment: AppointmentDetail | null;
    patient?: AppointmentDetail['patient'];
  } | null>(null);
  protected readonly confirmingCancellation = signal(false);
  protected readonly cancellationReason = new FormControl('', {
    nonNullable: true,
    validators: [Validators.maxLength(255)],
  });
  protected readonly savingStatus = signal(false);
  protected readonly statusError = signal<TranslationKey | null>(null);
  protected readonly mustReloadDetail = signal(false);
  protected readonly announcement = signal<TranslationKey | null>(null);
  protected readonly statusKey = appointmentStatusKey;

  protected readonly formattedDate = computed(() => {
    const date = this.date();
    return date
      ? new Intl.DateTimeFormat(this.i18n.language(), {
          dateStyle: 'full',
          timeZone: 'UTC',
          calendar: 'gregory',
        }).format(new Date(`${date}T00:00:00Z`))
      : '';
  });
  private readonly numberFormat = computed(() => new Intl.NumberFormat(this.i18n.language()));

  constructor() {
    this.route.queryParamMap.pipe(takeUntilDestroyed()).subscribe((params) => {
      const raw = params.get('date');
      const date = raw && validCalendarDate(raw) ? raw : null;
      if (this.dateQuery() !== date) {
        const before = this.date();
        this.navigation++;
        this.dateQuery.set(date);
        if (before !== this.date()) {
          const hadSelection = this.selectionHandled();
          this.resetDaySelection();
          if (hadSelection) this.clearSelectionQuery();
        }
      }
      const patientId = params.get('patientId');
      if (patientId !== this.patientRequest()) {
        this.editor.set(null);
        this.selectionHandled.set(false);
        this.selectionError.set(null);
        this.selectionLoading.set(false);
        this.returnPatientId.set(null);
        this.patientRequest.set(patientId);
      }
    });

    toObservable(this.selectionQuery)
      .pipe(
        switchMap((query) => {
          this.selectionLoading.set(false);
          if (!query) return of(null);
          this.selectionError.set(null);
          if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(query.id)) {
            return of({ query, error: 'appointments.error.patientUnavailable' as TranslationKey });
          }
          this.selectionLoading.set(true);
          return this.patients.getPatient(query.id).pipe(
            map((patient) => ({
              query,
              patient: {
                id: patient.id,
                patientNumber: patient.patientNumber,
                firstName: patient.firstName,
                familyName: patient.familyName,
                phone: patient.phone,
              },
            })),
            catchError((error: unknown) => {
              if (error instanceof HttpErrorResponse && error.status === 403) this.refreshContext();
              return of({
                query,
                error:
                  error instanceof HttpErrorResponse && error.status === 404
                    ? ('appointments.error.patientUnavailable' as TranslationKey)
                    : appointmentErrorKey(error),
              });
            })
          );
        }),
        takeUntilDestroyed()
      )
      .subscribe((result) => {
        if (!result || result.query !== this.selectionQuery()) return;
        this.selectionLoading.set(false);
        if ('error' in result) {
          this.selectionError.set(result.error);
          return;
        }
        if (result.patient.id.toLowerCase() !== result.query.id.toLowerCase()) {
          this.selectionError.set('appointments.error.patientUnavailable');
          return;
        }
        this.returnPatientId.set(result.patient.id);
        this.selectionHandled.set(true);
        this.editor.set({ appointment: null, patient: result.patient });
      });

    toObservable(this.auth.account)
      .pipe(startWith(this.auth.account()), takeUntilDestroyed())
      .subscribe((account) => {
        const nextId = account?.id ?? null;
        if (this.accountId() === nextId) return;
        this.accountId.set(nextId);
        this.clearSelectionQuery();
        this.returnPatientId.set(null);
        this.contextRequests.next({
          goToday: false,
          dateAtRequest: null,
          navigation: this.navigation,
          cancelOnly: true,
        });
        this.detailsClosed.next();
        this.closeDetail(false);
        this.editor.set(null);
        this.context.set(null);
        this.contextError.set(null);
        this.checkingContext.set(false);
        if (nextId) this.refreshContext();
      });

    this.contextRequests
      .pipe(
        startWith<ContextRequest>({
          goToday: false,
          dateAtRequest: null,
          navigation: this.navigation,
        }),
        switchMap((request) => {
          if (request.cancelOnly) return of({ cancelled: true as const });
          this.checkingContext.set(true);
          this.contextError.set(null);
          return this.api.getContext().pipe(
            map((value) => ({ value, request })),
            catchError((error: unknown) => of({ error: appointmentErrorKey(error), request }))
          );
        }),
        takeUntilDestroyed()
      )
      .subscribe((result) => {
        if ('cancelled' in result) return;
        this.checkingContext.set(false);
        if ('error' in result) {
          this.contextError.set(result.error);
        } else {
          if (
            result.request.goToday &&
            this.navigation === result.request.navigation &&
            this.date() === result.request.dateAtRequest &&
            result.value.today
          ) {
            if (this.date() !== result.value.today) this.pickDate(result.value.today);
          }
          this.applyContext(result.value);
        }
      });

    toObservable(this.dayQuery)
      .pipe(
        switchMap((query) =>
          query
            ? this.api.listDay(query.date, query.page, daySize).pipe(
                map((value) => ({ query, state: { kind: 'ready', value } as const })),
                catchError((error: unknown) => {
                  if (error instanceof HttpErrorResponse && error.status === 403)
                    this.refreshContext();
                  return of({
                    query,
                    state: { kind: 'error', key: appointmentErrorKey(error) } as const,
                  });
                })
              )
            : of(null)
        ),
        takeUntilDestroyed()
      )
      .subscribe((result) => {
        if (this.dayQuery() === null) {
          this.dayResult.set(null);
          return;
        }
        if (!result || result.query !== this.dayQuery()) return;
        if (result.state.kind === 'ready' && this.reconcileTimeZone(result.state.value.timeZone))
          return;
        this.dayResult.set(result);
      });

    this.detailRequest
      .pipe(
        switchMap((id) =>
          this.api.get(id).pipe(
            map((value): ReadState<AppointmentDetail> => ({ kind: 'ready', value })),
            catchError((error: unknown) => {
              if (error instanceof HttpErrorResponse && error.status === 403) this.refreshContext();
              return of({ kind: 'error', key: appointmentErrorKey(error) } as const);
            }),
            startWith(loading),
            takeUntil(this.detailsClosed)
          )
        ),
        takeUntilDestroyed()
      )
      .subscribe((state) => {
        if (state.kind === 'ready' && this.reconcileTimeZone(state.value.timeZone)) return;
        this.detail.set(state);
        if (state.kind === 'ready') {
          this.mustReloadDetail.set(false);
          this.statusError.set(null);
          if (!state.value.allowedNextStatuses.includes('CANCELLED'))
            this.confirmingCancellation.set(false);
        }
      });
  }

  protected refreshContext(): void {
    this.contextRequests.next({
      goToday: false,
      dateAtRequest: this.date(),
      navigation: this.navigation,
    });
  }

  protected goToday(): void {
    this.contextRequests.next({
      goToday: true,
      dateAtRequest: this.date(),
      navigation: this.navigation,
    });
  }

  protected applyContext(context: AgendaContext): void {
    const previous = this.context();
    this.reconcilingTimeZone.set(false);
    this.context.set(context);
    this.permissionRevision.update((revision) => revision + 1);
    if (
      previous?.timeZone !== context.timeZone ||
      (!this.dateQuery() && previous?.today !== context.today)
    ) {
      this.resetDaySelection({ preserveEditor: Boolean(previous?.timeZone && context.timeZone) });
    }
  }

  private reconcileTimeZone(timeZone: string): boolean {
    if (timeZone === this.timeZone()) return false;
    this.reconcilingTimeZone.set(true);
    this.dayResult.set(null);
    this.resetDaySelection({ preserveEditor: true });
    this.refreshContext();
    return true;
  }

  protected changeDay(delta: number): void {
    const selected = this.date();
    if (!selected) return;
    // UTC here represents the calendar date only, not an appointment time or an office offset.
    const date = new Date(`${selected}T00:00:00Z`);
    date.setUTCDate(date.getUTCDate() + delta);
    this.pickDate(date.toISOString().split('T')[0]);
  }

  protected pickDate(date: string): void {
    if (!validCalendarDate(date)) {
      this.afterRender(() => {
        const input = this.dateInput()?.nativeElement;
        if (input) input.value = this.date() ?? '';
      });
      return;
    }
    if (this.date() === date) return;
    void this.router.navigate([], {
      relativeTo: this.route,
      queryParams: { date },
      queryParamsHandling: 'merge',
    });
  }

  protected changePage(page: number, totalPages: number): void {
    if (page < 0 || page >= totalPages) return;
    this.pageIndex.set(page);
  }

  protected refreshDay(): void {
    this.revision.update((value) => value + 1);
  }

  private resetDaySelection(options: { preserveEditor?: boolean } = {}): void {
    this.pageIndex.set(0);
    this.closeDetail(false);
    if (!options.preserveEditor) this.editor.set(null);
    this.announcement.set(null);
  }

  protected formatTime(instant: string, timeZone: string): string {
    return new Intl.DateTimeFormat(this.i18n.language(), {
      hour: '2-digit',
      minute: '2-digit',
      hourCycle: 'h23',
      timeZone,
    }).format(new Date(instant));
  }

  protected endpointLabel(instant: string, timeZone: string): string {
    const date = new Date(instant);
    const civilDate = new Intl.DateTimeFormat(this.i18n.language(), {
      year: 'numeric',
      month: 'short',
      day: 'numeric',
      timeZone,
    }).format(date);
    const offset =
      new Intl.DateTimeFormat('en', {
        timeZone,
        timeZoneName: 'longOffset',
      })
        .formatToParts(date)
        .find((part) => part.type === 'timeZoneName')?.value ?? '';
    return `${civilDate} · ${offset}`;
  }

  protected duration(minutes: number): string {
    return this.i18n
      .text('appointments.day.duration')
      .replace('{minutes}', this.numberFormat().format(minutes));
  }

  protected pageLabel(page: number, total: number): string {
    return this.i18n
      .text('appointments.day.pageSummary')
      .replace('{page}', this.numberFormat().format(page + 1))
      .replace('{total}', this.numberFormat().format(total));
  }

  protected openDetail(row: AppointmentRow, trigger: HTMLElement): void {
    this.selectedDetail.set({ id: row.id, trigger });
    this.detailRequest.next(row.id);
    this.afterRender(() => {
      const dialog = this.detailDialog()?.nativeElement;
      if (dialog && !dialog.open) dialog.showModal();
      this.detailClose()?.nativeElement.focus();
    });
  }

  protected reloadDetail(): void {
    const target = this.selectedDetail();
    if (!target || this.savingStatus()) return;
    this.detailClose()?.nativeElement.focus();
    this.detailRequest.next(target.id);
  }

  protected onCancel(event: Event): void {
    event.preventDefault();
    if (this.savingStatus()) return;
    if (this.confirmingCancellation()) this.keep();
    else this.closeDetail();
  }

  protected closeDetail(restoreFocus = true): void {
    const target = this.selectedDetail();
    if (!target) return;
    this.detailsClosed.next();
    this.detailDialog()?.nativeElement.close();
    this.selectedDetail.set(null);
    this.detail.set(loading);
    this.savingStatus.set(false);
    this.statusError.set(null);
    this.mustReloadDetail.set(false);
    this.confirmingCancellation.set(false);
    this.cancellationReason.reset();
    this.cancellationTrigger = null;
    if (restoreFocus) {
      if (target.trigger.isConnected) target.trigger.focus();
      else this.dateInput()?.nativeElement.focus();
    }
  }

  protected create(): void {
    if (this.canWrite()) this.editor.set({ appointment: null });
  }

  protected edit(appointment: AppointmentDetail): void {
    if (!this.canWrite() || this.mustReloadDetail() || appointment.status !== 'SCHEDULED') return;
    this.closeDetail();
    this.editor.set({ appointment });
  }

  protected retrySelection(): void {
    this.selectionRetry.update((revision) => revision + 1);
  }

  protected closeEditor(): void {
    this.editor.set(null);
    this.clearSelectionQuery();
  }

  private clearSelectionQuery(date?: string): void {
    this.patientRequest.set(null);
    this.selectionError.set(null);
    this.selectionLoading.set(false);
    this.selectionHandled.set(false);
    void this.router.navigate([], {
      relativeTo: this.route,
      queryParams: { patientId: null, ...(date ? { date } : {}) },
      queryParamsHandling: 'merge',
      replaceUrl: true,
    });
  }

  protected saved(appointment?: AppointmentDetail): void {
    this.editor.set(null);
    this.clearSelectionQuery(appointment?.localStart.slice(0, 10));
    this.announcement.set('appointments.day.saved');
    this.refreshDay();
    this.afterRender(() => this.dateInput()?.nativeElement.focus());
  }

  protected refreshAfterEditorError(): void {
    this.refreshContext();
    this.refreshDay();
  }

  protected actionKey(status: AppointmentStatus): TranslationKey {
    return status === 'SCHEDULED' ? appointmentStatusKey(status) : statusActions[status];
  }

  protected chooseStatus(
    appointment: AppointmentDetail,
    status: AppointmentStatus,
    trigger: HTMLElement
  ): void {
    if (!this.canChangeStatus(appointment, status)) return;
    if (status === 'CANCELLED') {
      this.cancellationTrigger = trigger;
      this.confirmingCancellation.set(true);
      this.afterRender(() => this.keepAppointment()?.nativeElement.focus());
    } else {
      this.writeStatus(appointment, status);
    }
  }

  protected keep(): void {
    this.confirmingCancellation.set(false);
    this.cancellationReason.reset();
    this.afterRender(() => {
      if (this.cancellationTrigger?.isConnected) this.cancellationTrigger.focus();
      else this.detailClose()?.nativeElement.focus();
    });
  }

  protected writeStatus(appointment: AppointmentDetail, status: AppointmentStatus): void {
    if (!this.canChangeStatus(appointment, status)) return;
    if (
      status === 'CANCELLED' &&
      (!this.confirmingCancellation() || this.cancellationReason.invalid)
    )
      return;
    this.savingStatus.set(true);
    this.statusError.set(null);
    this.detailClose()?.nativeElement.focus();
    const cancellationReason =
      status === 'CANCELLED' ? this.cancellationReason.value.trim() || null : undefined;
    this.api
      .updateStatus(appointment.id, { version: appointment.version, status, cancellationReason })
      .pipe(takeUntil(this.detailsClosed), takeUntilDestroyed(this.destroy))
      .subscribe({
        next: (value) => {
          this.savingStatus.set(false);
          this.confirmingCancellation.set(false);
          this.cancellationReason.reset();
          this.detail.set({ kind: 'ready', value });
          this.announcement.set('appointments.day.statusChanged');
          this.refreshDay();
        },
        error: (error: unknown) => {
          this.savingStatus.set(false);
          const key = appointmentErrorKey(error);
          this.statusError.set(key);
          if (
            key === 'appointments.error.stale' ||
            key === 'appointments.error.transitionInvalid' ||
            key === 'appointments.error.conflict' ||
            key === 'appointments.error.network'
          ) {
            this.mustReloadDetail.set(true);
          }
          if (
            key === 'appointments.error.setupRequired' ||
            (error instanceof HttpErrorResponse && error.status === 403)
          )
            this.refreshContext();
        },
      });
  }

  private canChangeStatus(appointment: AppointmentDetail, status: AppointmentStatus): boolean {
    return (
      this.canWrite() &&
      !this.savingStatus() &&
      !this.mustReloadDetail() &&
      appointment.allowedNextStatuses.includes(status)
    );
  }

  private afterRender(callback: () => void): void {
    afterNextRender({ write: callback }, { injector: this.injector });
  }
}

function validCalendarDate(value: string): boolean {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || value.startsWith('0000')) return false;
  const date = new Date(`${value}T00:00:00Z`);
  return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value;
}
