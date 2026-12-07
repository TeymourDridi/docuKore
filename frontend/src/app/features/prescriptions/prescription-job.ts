import {
  Component,
  DestroyRef,
  ElementRef,
  computed,
  effect,
  inject,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { FormControl, ReactiveFormsModule } from '@angular/forms';
import { firstValueFrom, fromEvent, takeUntil } from 'rxjs';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { AuthService } from '../../auth/auth.service';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import { PrescriptionApi, prescriptionError } from './prescription-api';
import { PrescriptionPaper } from './prescription-paper';
import { prescriptionJobId } from './prescription-job-id';
import { copyQuantity, printPrescription, PrintResult } from './prescription-print';
import {
  formatPrescriptionDate,
  PrescriptionLayout,
  standardPrescription,
} from './prescription.model';

export interface PrescriptionEncounter {
  readonly patientId: string;
  readonly consultationId: string;
  readonly label: string;
}

interface JobScope {
  account: string | undefined;
  patientId: string | undefined;
  consultationId: string | undefined;
  revision: number;
}

@Component({
  selector: 'app-prescription-job',
  imports: [ReactiveFormsModule, PrescriptionPaper],
  templateUrl: './prescription-job.html',
  styleUrl: './prescription-workspace.scss',
})
export class PrescriptionJob {
  readonly encounter = input<PrescriptionEncounter | null>(null);
  readonly closed = output<void>();
  protected readonly i18n = inject(LanguageService);
  private readonly auth = inject(AuthService);
  private readonly api = inject(PrescriptionApi);
  private readonly lifetime = inject(DestroyRef);
  private readonly paper = viewChild<ElementRef<HTMLElement>>('paper');
  private readonly revision = signal(0);
  private readonly patientId = computed(() => this.encounter()?.patientId);
  private readonly consultationId = computed(() => this.encounter()?.consultationId);
  private readonly scope = computed(() => ({
    account: this.auth.account()?.id,
    patientId: this.patientId(),
    consultationId: this.consultationId(),
    revision: this.revision(),
  }));
  private readonly loaded = signal<{
    scope: JobScope;
    layout?: PrescriptionLayout;
    doctor?: string | null;
    error?: TranslationKey;
  } | null>(null);
  protected readonly context = computed(() => {
    const loaded = this.loaded();
    return loaded?.scope === this.scope() ? loaded : null;
  });
  protected readonly body = new FormControl('', { nonNullable: true });
  protected readonly quantity = new FormControl<number | null>(1);
  protected readonly addDate = new FormControl(false, { nonNullable: true });
  protected readonly includeSerial = new FormControl(true, { nonNullable: true });
  protected readonly serialVisible = signal(true);
  protected readonly serials = signal<readonly string[]>([]);
  protected readonly serial = computed(() =>
    this.serialVisible() ? (this.serials()[this.sheet() - 1] ?? null) : null
  );
  protected readonly allocationError = signal<TranslationKey | null>(null);
  private allocationId: string | null = null;
  private readonly jobDay = new Date();
  protected readonly bodyText = signal('');
  protected readonly count = signal<number | null>(1);
  protected readonly sheet = signal(1);
  protected readonly day = signal<Date | null>(null);
  protected readonly dateText = computed(() =>
    formatPrescriptionDate(this.day(), this.i18n.language())
  );
  protected readonly printError = signal<PrintResult | 'designChanged' | null>(null);
  protected readonly printing = signal(false);
  private job?: AbortController;

  constructor() {
    this.body.valueChanges.pipe(takeUntilDestroyed()).subscribe((text) => this.bodyText.set(text));
    this.quantity.valueChanges.pipe(takeUntilDestroyed()).subscribe((quantity) => {
      this.count.set(quantity !== null && quantity <= 50 ? copyQuantity(quantity) : null);
      this.sheet.set(1);
      this.serials.set([]);
      this.allocationId = null;
      this.allocationError.set(null);
    });
    this.addDate.valueChanges.pipe(takeUntilDestroyed()).subscribe((checked) => {
      this.day.set(checked ? this.jobDay : null);
    });
    this.includeSerial.valueChanges.pipe(takeUntilDestroyed()).subscribe((checked) => {
      this.serialVisible.set(checked);
      this.allocationError.set(null);
    });
    effect((cleanup) => {
      const scope = this.scope();
      this.body.reset('');
      this.quantity.reset(1);
      this.addDate.reset(scope.consultationId !== undefined);
      this.includeSerial.reset(true);
      this.serials.set([]);
      this.allocationId = null;
      this.allocationError.set(null);
      this.printError.set(null);
      if (!scope.account) return;
      const request = this.loadContext(scope).subscribe({
        next: (context) =>
          this.loaded.set({
            scope,
            layout: context.savedDesign ?? standardPrescription(context.doctorFullName),
            doctor: context.doctorFullName,
          }),
        error: (error: unknown) =>
          this.loaded.set({ scope, error: prescriptionError(error, 'rxUnavailable') }),
      });
      cleanup(() => {
        request.unsubscribe();
        this.job?.abort();
      });
    });
    this.lifetime.onDestroy(() => this.job?.abort());
  }

  protected retry(): void {
    this.revision.update((value) => value + 1);
  }

  protected preview(): Promise<void> {
    return this.prepare(false);
  }

  protected print(): Promise<void> {
    return this.prepare(true);
  }

  protected newJob(): void {
    this.allocationId = null;
    this.serials.set([]);
    this.allocationError.set(null);
    this.printError.set(null);
  }

  private async prepare(sendToPrinter: boolean): Promise<void> {
    const count = this.count();
    const layout = this.context()?.layout;
    if (count === null || this.printing() || !layout) return;
    const scope = this.scope();
    this.job?.abort();
    const job = new AbortController();
    this.job = job;
    this.printError.set(null);
    this.allocationError.set(null);
    this.printing.set(true);
    try {
      const context = await firstValueFrom(
        this.loadContext(scope).pipe(takeUntil(fromEvent(job.signal, 'abort')))
      );
      if (job.signal.aborted || scope !== this.scope()) return;
      const latest = context.savedDesign ?? standardPrescription(context.doctorFullName);
      if (JSON.stringify(latest) !== JSON.stringify(layout)) {
        this.loaded.set({ scope, layout: latest, doctor: context.doctorFullName });
        this.printError.set('designChanged');
        return;
      }
      if (this.includeSerial.value) {
        if (!latest.elements.some((element) => element.type === 'serial')) {
          this.allocationError.set('rxMissingSerial');
          return;
        }
        if (this.serials().length !== count) {
          this.allocationId ??= prescriptionJobId();
          const allocation = await firstValueFrom(
            this.api
              .allocateSerials(this.allocationId, count)
              .pipe(takeUntil(fromEvent(job.signal, 'abort')))
          );
          if (job.signal.aborted || scope !== this.scope()) return;
          this.serials.set(allocation.serials);
        }
      }
      if (!sendToPrinter) return;
      const page = this.paper()?.nativeElement.querySelector<HTMLElement>('.rx-page');
      if (!page) return;
      // Let the shared renderer show the resolved serial before measuring and cloning it.
      await new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));
      if (job.signal.aborted || scope !== this.scope()) return;
      const result = await printPrescription(
        page,
        count,
        job.signal,
        this.includeSerial.value ? this.serials() : undefined
      );
      if (!job.signal.aborted && scope === this.scope() && result !== 'ready') {
        this.printError.set(result);
      }
    } catch (error) {
      if (job.signal.aborted || scope !== this.scope()) return;
      const code: unknown = error instanceof HttpErrorResponse ? error.error?.code : null;
      if (code === 'PRESCRIPTION_SERIAL_MISSING') {
        this.allocationError.set('rxMissingSerial');
      } else if (code === 'PRESCRIPTION_JOB_EXPIRED' || code === 'PRESCRIPTION_JOB_COUNT_CHANGED') {
        this.allocationError.set('rxJobExpired');
      } else if (
        error instanceof HttpErrorResponse &&
        [401, 403, 404, 409].includes(error.status)
      ) {
        this.body.reset('');
        this.serials.set([]);
        this.loaded.set({ scope });
      } else {
        this.printError.set('unavailable');
      }
    } finally {
      if (job === this.job) this.printing.set(false);
    }
  }

  private loadContext(scope: JobScope) {
    return scope.patientId && scope.consultationId
      ? this.api.getConsultationContext(scope.patientId, scope.consultationId)
      : this.api.getDesign();
  }
}
