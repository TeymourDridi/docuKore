import { DOCUMENT, NgTemplateOutlet } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  DestroyRef,
  ElementRef,
  Injector,
  OnChanges,
  SimpleChanges,
  afterNextRender,
  computed,
  effect,
  inject,
  input,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { EMPTY, Subject, catchError, map, merge, of, switchMap, takeUntil, timer } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import { PatientApi } from '../patients/patient-api';
import { PatientListItem, PatientPage } from '../patients/patient.model';
import { AppointmentApi } from './appointment-api';
import {
  AppointmentDetail,
  CreateAppointmentRequest,
  UpdateAppointmentRequest,
  appointmentErrorKey,
  appointmentValidOffsets,
} from './appointment.model';

const SEARCH_DELAY_MS = 300;
const PAGE_SIZE = 10;

type Scope = {
  readonly date: string;
  readonly timeZone: string;
  readonly appointmentId: string | null;
  readonly accountId: string | null;
  readonly initialPatientId: string | null;
};
type PatientChoice = AppointmentDetail['patient'];
type PatientSearch = { readonly query: string; readonly page: number; readonly scope: Scope };
type Interval = {
  readonly localStart: string;
  readonly utcOffset: string | null;
  readonly durationMinutes: number;
};

@Component({
  selector: 'app-appointment-dialog',
  imports: [ReactiveFormsModule, NgTemplateOutlet],
  templateUrl: './appointment-dialog.html',
  styleUrl: './appointment-dialog.scss',
})
export class AppointmentDialog implements OnChanges {
  readonly date = input.required<string>();
  readonly timeZone = input.required<string>();
  readonly appointment = input<AppointmentDetail | null>(null);
  readonly initialPatient = input<PatientChoice | null>(null);
  readonly canWrite = input(true);
  readonly permissionRevision = input(0);
  readonly saved = output<AppointmentDetail>();
  readonly closed = output<void>();
  readonly refreshRequested = output<void>();

  protected readonly i18n = inject(LanguageService);
  private readonly auth = inject(AuthService);
  private readonly api = inject(AppointmentApi);
  private readonly patients = inject(PatientApi);
  private readonly document = inject(DOCUMENT);
  private readonly destroy = inject(DestroyRef);
  private readonly injector = inject(Injector);
  private readonly dialog = viewChild.required<ElementRef<HTMLDialogElement>>('dialog');
  private readonly searchInput = viewChild<ElementRef<HTMLInputElement>>('searchInput');
  private readonly dateInput = viewChild.required<ElementRef<HTMLInputElement>>('dateInput');
  private readonly changePatientButton =
    viewChild<ElementRef<HTMLButtonElement>>('changePatientButton');
  private readonly feedback = viewChild<ElementRef<HTMLElement>>('feedback');
  private readonly reviewPanel = viewChild<ElementRef<HTMLElement>>('reviewPanel');
  private readonly offsetInput = viewChild<ElementRef<HTMLSelectElement>>('offsetInput');

  protected readonly form = new FormGroup({
    date: new FormControl('', {
      nonNullable: true,
      validators: [Validators.required, Validators.pattern(/^[0-9]{4}-[0-9]{2}-[0-9]{2}$/)],
    }),
    time: new FormControl('', {
      nonNullable: true,
      validators: [Validators.required, Validators.pattern(/^[0-9]{2}:[0-9]{2}$/)],
    }),
    durationMinutes: new FormControl<number | null>(30, [
      Validators.required,
      Validators.min(5),
      Validators.max(240),
      (control) => (Number(control.value) % 5 === 0 ? null : { durationStep: true }),
    ]),
    reason: new FormControl('', { nonNullable: true, validators: Validators.maxLength(255) }),
    notes: new FormControl('', { nonNullable: true, validators: Validators.maxLength(2000) }),
    utcOffset: new FormControl('', { nonNullable: true }),
  });
  protected readonly search = new FormControl('', { nonNullable: true });
  protected readonly selected = signal<PatientChoice | null>(null);
  protected readonly attempted = signal(false);
  protected readonly saving = signal(false);
  protected readonly loadingLatest = signal(false);
  protected readonly saveError = signal<TranslationKey | null>(null);
  protected readonly needsReview = signal(false);
  protected readonly timeZoneReviewFrom = signal<string | null>(null);
  protected readonly latest = signal<AppointmentDetail | null>(null);
  protected readonly base = signal<AppointmentDetail | null>(null);
  protected readonly offsetChoices = signal<readonly string[]>([]);
  protected readonly searchPage = signal<PatientPage | null>(null);
  protected readonly searchFailed = signal(false);
  protected readonly searching = signal(false);
  private readonly refreshingPermission = signal(false);
  private readonly rejectedInterval = signal<Interval | null>(null);
  protected readonly writeBlocked = computed(
    () =>
      !this.canWrite() ||
      this.refreshingPermission() ||
      (this.base()?.status !== undefined && this.base()?.status !== 'SCHEDULED')
  );
  private readonly formatNumber = computed(() => new Intl.NumberFormat(this.i18n.language()));
  protected readonly durationPresets = [15, 30, 45, 60] as const;
  private readonly cancelWork = new Subject<void>();
  private readonly searches = new Subject<{ request: PatientSearch; debounce: boolean } | null>();
  private activeSearch: PatientSearch | null = null;
  private scope: Scope | null = null;
  private opener: HTMLElement | null = null;
  private modal: HTMLDialogElement | null = null;
  private done = false;

  constructor() {
    effect(() => {
      const accountId = this.auth.account()?.id ?? null;
      if (this.scope && this.scope.accountId !== accountId) {
        untracked(() => {
          this.finish();
          this.form.reset();
          this.selected.set(null);
          this.latest.set(null);
          this.base.set(null);
          this.closed.emit();
        });
      }
    });
    afterNextRender({
      write: () => {
        this.opener =
          this.document.activeElement instanceof HTMLElement ? this.document.activeElement : null;
        this.modal = this.dialog().nativeElement;
        this.modal.showModal();
        (this.searchInput() ?? this.dateInput()).nativeElement.focus();
      },
    });
    this.destroy.onDestroy(() => this.finish());

    this.searches
      .pipe(
        switchMap((job) => {
          if (!job) return EMPTY;
          const { request, debounce } = job;
          return (debounce ? timer(SEARCH_DELAY_MS) : of(0)).pipe(
            switchMap(() =>
              this.isActiveSearch(request)
                ? this.patients.listPatients({
                    search: request.query,
                    page: request.page,
                    size: PAGE_SIZE,
                  })
                : EMPTY
            ),
            map((page) => ({ request, page })),
            catchError((error: unknown) => {
              if (this.isActiveSearch(request)) this.refreshOnReadDenied(error);
              return of({ request, page: null });
            })
          );
        }),
        takeUntilDestroyed()
      )
      .subscribe(({ request, page }) => {
        if (!this.isActiveSearch(request)) return;
        this.searchPage.set(page);
        this.searchFailed.set(page === null);
        this.searching.set(false);
      });

    this.search.valueChanges.pipe(takeUntilDestroyed()).subscribe((value) => {
      const query = value.trim();
      if (query !== this.activeSearch?.query) this.loadPatients(0, true);
    });
    merge(this.form.controls.date.valueChanges, this.form.controls.time.valueChanges)
      .pipe(takeUntilDestroyed())
      .subscribe(() => this.clearOffset());
  }

  ngOnChanges(changes: SimpleChanges<AppointmentDialog>): void {
    if (this.canWrite() && (changes.canWrite || changes.permissionRevision)) {
      this.refreshingPermission.set(false);
    }
    if (this.done || (this.scope && this.isCurrentScope(this.scope))) return;
    const detail = this.appointment();
    const previousScope = this.scope;
    this.scope = {
      date: this.date(),
      timeZone: this.timeZone(),
      appointmentId: detail?.id ?? null,
      accountId: this.auth.account()?.id ?? null,
      initialPatientId: this.initialPatient()?.id ?? null,
    };
    const timeZoneChanged =
      previousScope &&
      previousScope.timeZone !== this.scope.timeZone &&
      previousScope.appointmentId === this.scope.appointmentId &&
      previousScope.accountId === this.scope.accountId;
    this.cancelWork.next();
    if (timeZoneChanged) {
      this.cancelSearch();
      this.saving.set(false);
      this.loadingLatest.set(false);
      this.latest.set(null);
      this.refreshingPermission.set(false);
      this.rejectedInterval.set(null);
      this.clearOffset();
      this.timeZoneReviewFrom.set(this.timeZoneReviewFrom() ?? previousScope.timeZone);
      this.needsReview.set(detail !== null);
      this.saveError.set(null);
      if (!detail && !this.selected()) this.loadPatients(0);
      this.focusAfterRender(this.feedback);
      return;
    }
    this.cancelSearch();
    this.base.set(detail);
    this.selected.set(detail?.patient ?? this.initialPatient());
    this.attempted.set(false);
    this.saving.set(false);
    this.loadingLatest.set(false);
    this.saveError.set(null);
    this.needsReview.set(false);
    this.timeZoneReviewFrom.set(null);
    this.latest.set(null);
    this.refreshingPermission.set(false);
    this.rejectedInterval.set(null);
    this.clearOffset();
    this.form.reset(
      {
        date: detail?.localStart.slice(0, 10) ?? this.date(),
        time: detail?.localStart.slice(11, 16) ?? '',
        durationMinutes: detail?.durationMinutes ?? 30,
        reason: detail?.reason ?? '',
        notes: detail?.notes ?? '',
        utcOffset: '',
      },
      { emitEvent: false }
    );
    this.search.reset('', { emitEvent: false });
    if (!detail && !this.selected()) this.loadPatients(0);
  }

  protected displayPatientName(patient: PatientChoice): string {
    return (
      [patient.firstName, patient.familyName].filter(Boolean).join(' ') || patient.patientNumber
    );
  }

  protected formatCount(value: number): string {
    return this.formatNumber().format(value);
  }

  protected setDuration(value: number): void {
    this.form.controls.durationMinutes.setValue(value);
    this.form.controls.durationMinutes.markAsDirty();
  }

  protected selectPatient(patient: PatientListItem): void {
    if (
      !this.activeSearch ||
      !this.isActiveSearch(this.activeSearch) ||
      !this.searchPage()?.content.includes(patient)
    )
      return;
    this.selected.set(patient);
    this.cancelSearch();
    this.focusAfterRender(this.changePatientButton);
  }

  protected changePatient(): void {
    if (this.base()) return;
    this.selected.set(null);
    this.loadPatients(this.lastPage);
    this.focusAfterRender(this.searchInput);
  }

  protected pagePatients(page: number): void {
    const result = this.searchPage();
    if (result && page >= 0 && page < result.totalPages && page !== result.page) {
      this.loadPatients(page);
      this.focusAfterRender(this.searchInput);
    }
  }

  protected retrySearch(): void {
    this.loadPatients(this.lastPage);
    this.focusAfterRender(this.searchInput);
  }

  protected cancel(event?: Event): void {
    event?.preventDefault();
    if (this.done || this.saving()) return;
    this.finish();
    this.closed.emit();
  }

  protected submit(): void {
    const scope = this.scope;
    if (
      !scope ||
      !this.isCurrentScope(scope) ||
      this.saving() ||
      this.writeBlocked() ||
      this.needsReview() ||
      this.timeZoneReviewFrom()
    )
      return;
    this.attempted.set(true);
    this.form.markAllAsTouched();
    const patient = this.selected();
    const interval = this.interval();
    if (!patient || !interval || this.form.invalid || !this.hasRequiredOffset()) return;
    if (sameInterval(this.rejectedInterval(), interval)) return;

    const reason = nullableText(this.form.controls.reason.value);
    const notes = nullableText(this.form.controls.notes.value);
    const existing = this.base();
    const create: CreateAppointmentRequest = { patientId: patient.id, ...interval, reason, notes };
    const update: UpdateAppointmentRequest | null = existing
      ? {
          version: existing.version,
          ...(interval.localStart !== existing.localStart
            ? { localStart: interval.localStart, utcOffset: interval.utcOffset }
            : {}),
          ...(interval.durationMinutes !== existing.durationMinutes
            ? { durationMinutes: interval.durationMinutes }
            : {}),
          ...(reason !== existing.reason ? { reason } : {}),
          ...(notes !== existing.notes ? { notes } : {}),
        }
      : null;

    this.saving.set(true);
    this.saveError.set(null);
    const write =
      existing && update ? this.api.update(existing.id, update) : this.api.create(create);
    write.pipe(takeUntil(this.cancelWork), takeUntilDestroyed(this.destroy)).subscribe({
      next: (result) => {
        if (!this.isCurrentScope(scope)) return;
        this.finish();
        this.saved.emit(result);
      },
      error: (error: unknown) => {
        if (this.isCurrentScope(scope)) this.reportWriteError(error, interval);
      },
    });
  }

  protected reloadLatest(): void {
    const scope = this.scope;
    if (
      !scope?.appointmentId ||
      !this.isCurrentScope(scope) ||
      !this.needsReview() ||
      this.loadingLatest()
    )
      return;
    this.latest.set(null);
    this.saveError.set(null);
    this.loadingLatest.set(true);
    this.api
      .get(scope.appointmentId)
      .pipe(takeUntil(this.cancelWork), takeUntilDestroyed(this.destroy))
      .subscribe({
        next: (result) => {
          if (!this.isCurrentScope(scope)) return;
          this.loadingLatest.set(false);
          if (result.timeZone !== scope.timeZone) {
            this.refreshingPermission.set(true);
            this.saveError.set('appointments.error.stale');
            this.refreshRequested.emit();
            this.focusAfterRender(this.feedback);
            return;
          }
          this.latest.set(result);
          this.focusAfterRender(this.reviewPanel);
        },
        error: (error: unknown) => {
          if (!this.isCurrentScope(scope)) return;
          this.loadingLatest.set(false);
          this.saveError.set(appointmentErrorKey(error));
          this.refreshOnReadDenied(error);
          this.focusAfterRender(this.feedback);
        },
      });
  }

  protected acceptLatest(): void {
    const previous = this.base();
    const latest = this.latest();
    if (
      !previous ||
      latest?.status !== 'SCHEDULED' ||
      !this.scope ||
      latest.timeZone !== this.scope.timeZone ||
      !this.isCurrentScope(this.scope)
    )
      return;
    const fields = this.form.controls;
    // Carry forward only the user's changes; untouched fields adopt the reviewed server values.
    if (`${fields.date.value}T${fields.time.value}` === previous.localStart) {
      fields.date.setValue(latest.localStart.slice(0, 10), { emitEvent: false });
      fields.time.setValue(latest.localStart.slice(11, 16), { emitEvent: false });
      this.clearOffset();
    }
    if (fields.durationMinutes.value === previous.durationMinutes)
      fields.durationMinutes.setValue(latest.durationMinutes);
    if (nullableText(fields.reason.value) === previous.reason)
      fields.reason.setValue(latest.reason ?? '');
    if (nullableText(fields.notes.value) === previous.notes)
      fields.notes.setValue(latest.notes ?? '');
    this.base.set(latest);
    this.selected.set(latest.patient);
    this.latest.set(null);
    this.needsReview.set(false);
    this.saveError.set(null);
    this.focusAfterRender(this.dateInput);
  }

  protected timeZoneReviewMessage(): string {
    return this.i18n
      .text('appointments.dialog.timeZoneChanged')
      .replace('{previous}', this.timeZoneReviewFrom() ?? '')
      .replace('{current}', this.timeZone());
  }

  protected confirmTimeZone(): void {
    if (
      !this.scope ||
      !this.isCurrentScope(this.scope) ||
      this.needsReview() ||
      this.writeBlocked() ||
      this.saving()
    )
      return;
    this.clearOffset();
    this.timeZoneReviewFrom.set(null);
    this.focusAfterRender(this.dateInput);
  }

  protected hasRequiredOffset(): boolean {
    const choices = this.offsetChoices();
    return choices.length === 0 || choices.includes(this.form.controls.utcOffset.value);
  }

  protected isRejectedInterval(): boolean {
    const interval = this.interval();
    return interval !== null && sameInterval(this.rejectedInterval(), interval);
  }

  private lastPage = 0;

  private isCurrentScope(scope: Scope): boolean {
    return (
      !this.done &&
      this.scope === scope &&
      scope.date === this.date() &&
      scope.timeZone === this.timeZone() &&
      scope.appointmentId === (this.appointment()?.id ?? null) &&
      scope.initialPatientId === (this.initialPatient()?.id ?? null) &&
      scope.accountId === (this.auth.account()?.id ?? null)
    );
  }

  private isActiveSearch(request: PatientSearch): boolean {
    return this.activeSearch === request && this.isCurrentScope(request.scope) && !this.selected();
  }

  private loadPatients(page: number, debounce = false): void {
    const scope = this.scope;
    if (!scope || !this.isCurrentScope(scope) || this.selected() || this.base()) return;
    this.lastPage = page;
    const request = { query: this.search.value.trim(), page, scope };
    this.activeSearch = request;
    this.searchPage.set(null);
    this.searchFailed.set(false);
    this.searching.set(true);
    this.searches.next({ request, debounce });
  }

  private cancelSearch(): void {
    this.activeSearch = null;
    this.searches.next(null);
    this.searchPage.set(null);
    this.searchFailed.set(false);
    this.searching.set(false);
  }

  private interval(): Interval | null {
    const { date, time, durationMinutes, utcOffset } = this.form.getRawValue();
    if (durationMinutes === null) return null;
    const localStart = `${date}T${time}`;
    const original = this.base();
    return {
      localStart,
      durationMinutes,
      utcOffset: localStart === original?.localStart ? original.utcOffset : utcOffset || null,
    };
  }

  private clearOffset(): void {
    this.offsetChoices.set([]);
    this.form.controls.utcOffset.reset('', { emitEvent: false });
  }

  private refreshOnReadDenied(error: unknown): void {
    if (error instanceof HttpErrorResponse && error.status === 403) {
      this.refreshingPermission.set(true);
      this.refreshRequested.emit();
    }
  }

  private reportWriteError(error: unknown, interval: Interval): void {
    this.saving.set(false);
    this.saveError.set(appointmentErrorKey(error));
    const code: unknown = error instanceof HttpErrorResponse ? error.error?.code : null;
    if (
      !this.base() &&
      (code === 'PATIENT_UNAVAILABLE' ||
        code === 'PATIENT_NOT_FOUND' ||
        (error instanceof HttpErrorResponse && error.status === 404))
    ) {
      this.selected.set(null);
      this.cancelSearch();
    }
    const offsets = appointmentValidOffsets(error);
    if (offsets?.length) {
      this.offsetChoices.set(offsets);
      this.form.controls.utcOffset.reset('');
      this.focusAfterRender(this.offsetInput);
    } else {
      this.focusAfterRender(this.feedback);
    }
    if (this.base() && (code === 'APPOINTMENT_STALE' || code === 'APPOINTMENT_TRANSITION_INVALID'))
      this.needsReview.set(true);
    if (code === 'APPOINTMENT_CONFLICT') this.rejectedInterval.set(interval);
    if (
      code === 'AGENDA_SETUP_REQUIRED' ||
      (error instanceof HttpErrorResponse && error.status === 403)
    ) {
      this.refreshingPermission.set(true);
      this.refreshRequested.emit();
    } else if (code === 'APPOINTMENT_CONFLICT') {
      this.refreshRequested.emit();
    }
  }

  private focusAfterRender(target: () => ElementRef<HTMLElement> | undefined): void {
    afterNextRender({ write: () => target()?.nativeElement.focus() }, { injector: this.injector });
  }

  private finish(): void {
    if (this.done) return;
    this.done = true;
    this.cancelWork.next();
    this.cancelSearch();
    if (this.modal?.open) this.modal.close();
    if (this.opener?.isConnected) this.opener.focus();
  }
}

function nullableText(value: string): string | null {
  return value.trim() || null;
}

function sameInterval(left: Interval | null, right: Interval): boolean {
  return (
    left?.localStart === right.localStart &&
    left.utcOffset === right.utcOffset &&
    left.durationMinutes === right.durationMinutes
  );
}
