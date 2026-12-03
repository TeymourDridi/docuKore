import { HttpErrorResponse } from '@angular/common/http';
import { Component, DestroyRef, computed, inject, input, output, signal } from '@angular/core';
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule } from '@angular/forms';
import { finalize } from 'rxjs';
import { LanguageService } from '../../i18n/language.service';
import { AppointmentApi } from './appointment-api';
import { AgendaContext, appointmentErrorKey } from './appointment.model';

@Component({
  selector: 'app-agenda-time-zone',
  imports: [ReactiveFormsModule],
  templateUrl: './agenda-time-zone.html',
  styleUrl: './agenda-time-zone.scss',
})
export class AgendaTimeZone {
  readonly context = input.required<AgendaContext>();
  readonly changed = output<AgendaContext>();
  readonly refreshRequested = output<void>();

  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(AppointmentApi);
  private readonly destroyRef = inject(DestroyRef);
  private readonly supportedZones = supportedTimeZones();
  private readonly deniedContext = signal<AgendaContext | null>(null);

  private readonly search = new FormControl('', { nonNullable: true });
  private readonly selection = new FormControl('', { nonNullable: true });
  protected readonly form = new FormGroup({ search: this.search, selection: this.selection });
  private readonly query = toSignal(this.search.valueChanges, { initialValue: '' });
  private readonly selectedZone = toSignal(this.selection.valueChanges, { initialValue: '' });
  protected readonly visibleZones = computed(() =>
    this.supportedZones.filter((zone) => matchesZone(zone, this.query()))
  );

  protected readonly saving = signal(false);
  protected readonly error = signal<ReturnType<typeof appointmentErrorKey> | null>(null);
  protected readonly correcting = signal(false);
  protected readonly canEdit = computed(
    () =>
      this.context().canInitializeTimeZone &&
      this.context().canWrite &&
      this.error() !== 'appointments.error.timeZoneLocked'
  );
  protected readonly showEditor = computed(
    () => this.canEdit() && (!this.context().timeZone || this.correcting())
  );
  protected readonly canSave = computed(() => {
    const selected = this.selectedZone();
    return (
      this.showEditor() &&
      !this.saving() &&
      this.deniedContext() !== this.context() &&
      selected !== this.context().timeZone &&
      this.visibleZones().includes(selected)
    );
  });

  constructor() {
    this.search.valueChanges.pipe(takeUntilDestroyed()).subscribe((query) => {
      if (!matchesZone(this.selection.value, query)) this.selection.reset();
    });
  }

  protected toggleCorrection(): void {
    if (!this.canEdit() || this.saving()) return;
    if (this.correcting()) {
      this.resetDraft();
      this.error.set(null);
    } else {
      this.correcting.set(true);
    }
  }

  protected save(): void {
    if (!this.canSave()) return;
    this.saving.set(true);
    this.error.set(null);

    this.api
      .updateTimeZone(this.selectedZone())
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        finalize(() => this.saving.set(false))
      )
      .subscribe({
        next: (saved) => {
          this.resetDraft();
          this.changed.emit(saved);
        },
        error: (failure: unknown) => {
          const key = appointmentErrorKey(failure);
          this.error.set(key);
          if (failure instanceof HttpErrorResponse && failure.status === 403) {
            this.deniedContext.set(this.context());
            this.refreshRequested.emit();
          } else if (key === 'appointments.error.timeZoneLocked') {
            this.refreshRequested.emit();
          }
        },
      });
  }

  private resetDraft(): void {
    this.correcting.set(false);
    this.search.reset();
    this.selection.reset();
  }
}

function supportedTimeZones(): readonly string[] {
  // Match the API's region/UTC policy; the server remains authoritative about its time zone data.
  const regions = (Intl.supportedValuesOf?.('timeZone') ?? []).filter(
    (zone) => zone.includes('/') && !zone.startsWith('Etc/') && !zone.startsWith('SystemV/')
  );
  return ['UTC', ...regions];
}

function matchesZone(zone: string, query: string): boolean {
  return zone
    .toLowerCase()
    .replaceAll('_', ' ')
    .includes(query.trim().toLowerCase().replaceAll('_', ' '));
}
