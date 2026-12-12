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
  output,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Observable } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { PatientDeletionImpact } from '../patient.model';
import { PatientDocumentApi } from '../patient-document-api';
import { DocumentDeletionStatus, RecordDeletionResult } from '../patient-document.model';

export interface RecordDeletion {
  readonly title: TranslationKey;
  readonly recordLabel: string;
  readonly trigger: HTMLElement;
  readonly preview?: () => Observable<PatientDeletionImpact>;
  readonly delete: (confirmationToken: string | null) => Observable<RecordDeletionResult>;
  /** Journal-only deletions require a matching operation, never a bodyless success. */
  readonly acceptsOperation?: (operation: DocumentDeletionStatus) => boolean;
}

@Component({
  selector: 'app-record-deletion-dialog',
  templateUrl: './record-deletion-dialog.html',
  styleUrl: './record-deletion-dialog.scss',
})
export class RecordDeletionDialog implements OnInit {
  readonly request = input.required<RecordDeletion>();
  readonly cancelled = output<void>();
  readonly deleted = output<void>();
  protected readonly i18n = inject(LanguageService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly documents = inject(PatientDocumentApi);
  protected readonly operation = signal<DocumentDeletionStatus | null>(null);
  protected readonly statusBusy = signal(false);
  protected readonly statusError = signal(false);

  protected checkStatus(retry = false): void {
    const operation = this.operation();
    const acceptsOperation = this.request().acceptsOperation;
    if (
      !operation ||
      this.statusBusy() ||
      this.closed ||
      (retry && operation.state !== 'FAILED') ||
      (acceptsOperation && !acceptsOperation(operation))
    ) {
      return;
    }
    this.statusBusy.set(true);
    this.statusError.set(false);
    const request = retry
      ? this.documents.retryDeletion(operation.patientId, operation.id)
      : this.documents.deletionStatus(operation.patientId, operation.id);
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (status) => {
        this.receiveDeletion(status);
        this.statusBusy.set(false);
      },
      error: () => {
        this.statusError.set(true);
        this.statusBusy.set(false);
      },
      complete: () => this.statusBusy.set(false),
    });
  }

  private receiveDeletion(result: RecordDeletionResult): void {
    if (this.closed) return;
    const current = this.operation();
    const acceptsOperation = this.request().acceptsOperation;
    if (
      (acceptsOperation && (!result || !acceptsOperation(result))) ||
      (current && (!result || result.patientId !== current.patientId || result.id !== current.id))
    ) {
      if (current) this.statusError.set(true);
      else this.writeError.set('deletionWriteError');
      this.submitting.set(false);
      return;
    }
    if (!result || result.state === 'COMPLETED') {
      this.close();
      this.deleted.emit();
      return;
    }
    this.operation.set(result);
    this.submitting.set(false);
  }
  private readonly injector = inject(Injector);
  private readonly dialog = viewChild.required<ElementRef<HTMLDialogElement>>('dialog');
  private readonly cancelButton = viewChild.required<ElementRef<HTMLButtonElement>>('cancelButton');
  private readonly feedback = viewChild<ElementRef<HTMLElement>>('feedback');
  protected readonly impact = signal<PatientDeletionImpact | null>(null);
  protected readonly previewBusy = signal(false);
  protected readonly previewError = signal<TranslationKey | null>(null);
  protected readonly notice = signal<TranslationKey | null>(null);
  protected readonly writeError = signal<TranslationKey | null>(null);
  protected readonly submitting = signal(false);
  protected readonly canConfirm = computed(
    () =>
      !this.submitting() &&
      !this.operation() &&
      (!this.request().preview || Boolean(this.impact()?.confirmationToken))
  );
  private readonly numberFormatter = computed(() => new Intl.NumberFormat(this.i18n.language()));
  private closed = false;

  constructor() {
    afterNextRender({
      write: () => {
        const dialog = this.dialog().nativeElement;
        dialog.showModal();
        this.destroyRef.onDestroy(() => {
          if (dialog.open) dialog.close();
        });
        this.cancelButton().nativeElement.focus();
      },
    });
  }

  ngOnInit(): void {
    this.loadPreview();
  }

  protected formatCount(value: number): string {
    return this.numberFormatter().format(value);
  }

  protected onNativeCancel(event: Event): void {
    event.preventDefault();
    this.cancel();
  }

  protected cancel(): void {
    if (this.closed || this.submitting() || this.operation()) return;
    const trigger = this.request().trigger;
    this.close();
    if (trigger.isConnected) trigger.focus();
    this.cancelled.emit();
  }

  protected retryPreview(): void {
    this.cancelButton().nativeElement.focus();
    this.loadPreview();
  }

  private focusCancelAfterRender(): void {
    afterNextRender(
      { write: () => this.cancelButton().nativeElement.focus() },
      { injector: this.injector }
    );
  }

  private loadPreview(): void {
    const preview = this.request().preview;
    if (!preview || this.previewBusy() || this.closed) return;
    this.impact.set(null);
    this.previewError.set(null);
    this.previewBusy.set(true);
    preview()
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (impact) => {
          this.impact.set(impact);
          this.previewBusy.set(false);
        },
        complete: () => this.previewBusy.set(false),
        error: (error: unknown) => {
          this.previewError.set(deletionError(error, 'deletionPreviewError'));
          this.previewBusy.set(false);
        },
      });
  }

  protected confirm(): void {
    if (this.closed || !this.canConfirm()) return;
    const request = this.request();
    this.submitting.set(true);
    this.cancelButton().nativeElement.focus();
    this.notice.set(null);
    this.writeError.set(null);
    request
      .delete(this.impact()?.confirmationToken ?? null)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (result) => this.receiveDeletion(result),
        complete: () => {
          if (!this.closed) this.submitting.set(false);
        },
        error: (error: unknown) => {
          this.submitting.set(false);
          if (request.preview && needsFreshPreview(error)) {
            this.notice.set('deletionPreviewChanged');
            this.impact.set(null);
            this.focusCancelAfterRender();
            this.loadPreview();
          } else {
            this.writeError.set(deletionError(error, 'deletionWriteError'));
            afterNextRender(
              { write: () => this.feedback()?.nativeElement.focus() },
              { injector: this.injector }
            );
          }
        },
      });
  }

  private close(): void {
    this.closed = true;
    this.dialog().nativeElement.close();
  }
}

function needsFreshPreview(error: unknown): boolean {
  return (
    error instanceof HttpErrorResponse &&
    (error.status === 428 ||
      (error.status === 409 && error.error?.code === 'DELETION_CONFIRMATION_STALE'))
  );
}

function deletionError(error: unknown, fallback: TranslationKey): TranslationKey {
  if (error instanceof HttpErrorResponse) {
    if (error.status === 403) return 'deletionNoAccess';
    if (error.status === 404) return 'deletionRecordUnavailable';
    if (error.status === 409 && error.error?.code === 'PATIENT_HAS_APPOINTMENTS')
      return 'deletionPatientHasAppointments';
    if (error.status === 503 && error.error?.code === 'DELETION_UNAVAILABLE')
      return 'deletionUnavailable';
  }
  return fallback;
}
