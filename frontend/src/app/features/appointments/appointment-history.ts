import { HttpErrorResponse } from '@angular/common/http';
import { Component, computed, inject, input, output } from '@angular/core';
import { toObservable, toSignal } from '@angular/core/rxjs-interop';
import { Subject, catchError, map, of, startWith, switchMap } from 'rxjs';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import { AppointmentApi } from './appointment-api';
import {
  AppointmentHistoryEvent,
  AppointmentHistoryPage,
  appointmentStatusKey,
} from './appointment.model';

type HistoryState =
  | { readonly status: 'loading' }
  | { readonly status: 'error'; readonly page: number }
  | { readonly status: 'ready'; readonly result: AppointmentHistoryPage };

const loading: HistoryState = { status: 'loading' };
const PAGE_SIZE = 20;

@Component({
  selector: 'app-appointment-history',
  standalone: true,
  templateUrl: './appointment-history.html',
  styleUrl: './appointment-history.scss',
})
export class AppointmentHistory {
  readonly appointmentId = input.required<string>();
  readonly timeZone = input.required<string>();
  readonly revision = input<number>(0);
  readonly refreshRequested = output<void>();

  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(AppointmentApi);
  private readonly pages = new Subject<number>();
  private readonly scope = computed(() => ({
    id: this.appointmentId(),
    revision: this.revision(),
  }));
  private readonly response = toSignal(
    toObservable(this.scope).pipe(
      switchMap((scope) =>
        this.pages.pipe(
          startWith(0),
          switchMap((page) =>
            this.api.history(scope.id, page, PAGE_SIZE).pipe(
              map((result): HistoryState => ({ status: 'ready', result })),
              catchError((error: unknown) => {
                if (
                  scope === this.scope() &&
                  error instanceof HttpErrorResponse &&
                  error.status === 403
                ) {
                  this.refreshRequested.emit();
                }
                return of<HistoryState>({ status: 'error', page });
              }),
              startWith(loading)
            )
          ),
          map((state) => ({ scope, state }))
        )
      )
    )
  );
  protected readonly state = computed(() => {
    const response = this.response();
    return response?.scope === this.scope() ? response.state : loading;
  });
  private readonly dateFormatter = computed(
    () =>
      new Intl.DateTimeFormat(this.i18n.language(), {
        calendar: 'gregory',
        dateStyle: 'medium',
        timeStyle: 'short',
        timeZone: this.timeZone(),
      })
  );
  private readonly numberFormatter = computed(() => new Intl.NumberFormat(this.i18n.language()));

  private utcOffset(instant: string): string {
    return (
      new Intl.DateTimeFormat('en', {
        timeZone: this.timeZone(),
        timeZoneName: 'longOffset',
      })
        .formatToParts(new Date(instant))
        .find((part) => part.type === 'timeZoneName')?.value ?? ''
    );
  }

  private intervalLabel(start: string, end: string): string {
    return `${this.dateFormatter().formatRange(new Date(start), new Date(end))} (${this.utcOffset(start)} – ${this.utcOffset(end)})`;
  }

  protected retry(): void {
    const state = this.state();
    if (state.status === 'error') this.pages.next(state.page);
  }

  protected goToPage(page: number): void {
    const state = this.state();
    if (state.status === 'ready' && page >= 0 && page < state.result.totalPages) {
      this.pages.next(page);
    }
  }

  protected pageSummary(page: AppointmentHistoryPage): string {
    const format = this.numberFormatter();
    return this.i18n
      .text('appointments.history.pageSummary')
      .replace('{page}', format.format(page.page + 1))
      .replace('{total}', format.format(page.totalPages));
  }

  protected formatDate(instant: string): string {
    return this.dateFormatter().format(new Date(instant));
  }

  protected eventKey(kind: string): TranslationKey {
    switch (kind) {
      case 'CREATED':
        return 'appointments.history.event.created';
      case 'EDITED':
        return 'appointments.history.event.edited';
      case 'RESCHEDULED':
        return 'appointments.history.event.rescheduled';
      case 'STATUS_CHANGED':
        return 'appointments.history.event.statusChanged';
      default:
        return 'appointments.history.event.unknown';
    }
  }

  protected actorLabel(role: string): string {
    if (role !== 'OWNER' && role !== 'MEMBER') {
      return this.i18n.text('appointments.history.actorUnknown');
    }
    const label = this.i18n.text(role === 'OWNER' ? 'teamAccessRoleOwner' : 'teamAccessRoleMember');
    return this.i18n.text('appointments.history.actor').replace('{role}', label);
  }

  protected changeDetails(
    event: AppointmentHistoryEvent
  ): { before: string; after: string } | null {
    if (event.eventKind === 'STATUS_CHANGED' && event.previousStatus !== null) {
      return {
        before: this.i18n.text(appointmentStatusKey(event.previousStatus)),
        after: this.i18n.text(appointmentStatusKey(event.newStatus)),
      };
    }
    if (event.eventKind === 'RESCHEDULED' && event.previousStartsAt && event.previousEndsAt) {
      return {
        before: this.intervalLabel(event.previousStartsAt, event.previousEndsAt),
        after: this.intervalLabel(event.newStartsAt, event.newEndsAt),
      };
    }
    return null;
  }
}
