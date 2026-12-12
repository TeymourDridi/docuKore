import {
  Component,
  DestroyRef,
  OnChanges,
  SimpleChanges,
  computed,
  inject,
  input,
  linkedSignal,
  output,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, ReactiveFormsModule } from '@angular/forms';
import { Subscription } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { PatientDocumentApi } from '../patient-document-api';
import {
  DocumentCategory,
  documentCategories,
  documentTypeFromName,
} from '../patient-document.model';

export interface DocumentUploadItem {
  readonly file: File;
  readonly requestId: string;
  readonly category: DocumentCategory;
  readonly status: 'pending' | 'uploading' | 'success' | 'failure' | 'cancelled' | 'invalid';
}

/** Only metadata is inspected locally; actual format validation belongs to the backend. */
export function acceptableDocument(file: File): boolean {
  const expected = documentTypeFromName(file.name);
  return file.size > 0 && Boolean(expected) && (!file.type || file.type === expected);
}

@Component({
  selector: 'app-patient-document-upload',
  imports: [ReactiveFormsModule],
  templateUrl: './patient-document-upload.html',
  styleUrl: './patient-document-upload.scss',
})
export class PatientDocumentUpload implements OnChanges {
  readonly patientId = input.required<string>();
  readonly consultationId = input<string | null>(null);
  readonly canWrite = input(true);
  readonly initialCategory = input<DocumentCategory>('OTHER');
  readonly changed = output<void>();
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PatientDocumentApi);
  private readonly destroyRef = inject(DestroyRef);
  protected readonly categories = documentCategories;
  protected readonly category = new FormControl<DocumentCategory>('OTHER', { nonNullable: true });
  protected readonly items = linkedSignal({
    source: () => `${this.patientId()}/${this.consultationId()}`,
    computation: (): readonly DocumentUploadItem[] => [],
  });
  protected readonly busy = computed(() =>
    this.items().some((item) => item.status === 'uploading')
  );
  private transfer?: Subscription;
  constructor() {
    this.destroyRef.onDestroy(() => this.transfer?.unsubscribe());
  }
  ngOnChanges(changes: SimpleChanges<PatientDocumentUpload>): void {
    this.transfer?.unsubscribe();
    if (changes.initialCategory) this.category.setValue(this.initialCategory());
  }

  protected select(event: Event): void {
    const chooser = event.target as HTMLInputElement;
    if (!this.canWrite() || !chooser.files) return;
    this.items.update((items) => [
      ...items,
      ...Array.from(chooser.files ?? []).map((file) => ({
        file,
        requestId: crypto.randomUUID(),
        category: this.initialCategory() === 'PRIOR_RECORD' ? 'PRIOR_RECORD' as const : this.category.value,
        status: acceptableDocument(file) ? ('pending' as const) : ('invalid' as const),
      })),
    ]);
    chooser.value = '';
    this.next();
  }
  protected cancel(item: DocumentUploadItem): void {
    if (item.status === 'uploading') this.transfer?.unsubscribe();
    this.replace(item, 'cancelled');
    this.changed.emit(); // Publication may already have committed: cancellation never promises rollback.
    this.next();
  }
  protected retry(item: DocumentUploadItem): void {
    if (!this.canWrite() || !['failure', 'cancelled'].includes(item.status)) return;
    this.replace(item, 'pending');
    this.changed.emit();
    this.next(); // The same File, category, association and request UUID make uncertain replay safe.
  }
  private replace(item: DocumentUploadItem, status: DocumentUploadItem['status']): void {
    this.items.update((items) =>
      items.map((current) => (current === item ? { ...current, status } : current))
    );
  }
  private next(): void {
    if (!this.canWrite() || this.busy()) return;
    const item = this.items().find((candidate) => candidate.status === 'pending');
    if (!item) return;
    const patient = this.patientId();
    const consultation = this.consultationId();
    this.replace(item, 'uploading');
    const current = this.items().find((candidate) => candidate.requestId === item.requestId)!;
    this.transfer = this.api
      .upload(patient, item.file, item.requestId, item.category, consultation)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          if (this.patientId() !== patient || this.consultationId() !== consultation) return;
          this.replace(current, 'success');
          this.changed.emit();
        },
        error: () => {
          if (this.patientId() !== patient || this.consultationId() !== consultation) return;
          this.replace(current, 'failure');
          this.changed.emit();
          this.next();
        },
        complete: () => {
          if (this.patientId() === patient && this.consultationId() === consultation) this.next();
        },
      });
  }
}
