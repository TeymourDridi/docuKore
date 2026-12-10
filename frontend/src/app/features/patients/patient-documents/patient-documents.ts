import { HttpErrorResponse } from '@angular/common/http';
import {
  Component,
  DestroyRef,
  computed,
  inject,
  input,
  linkedSignal,
  signal,
} from '@angular/core';
import { takeUntilDestroyed, toObservable, toSignal } from '@angular/core/rxjs-interop';
import { FormControl, ReactiveFormsModule } from '@angular/forms';
import { Subject, catchError, map, of, startWith, switchMap } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { PatientDocumentApi } from '../patient-document-api';
import {
  DocumentCategory,
  DocumentScope,
  PatientDocument,
  documentCategories,
} from '../patient-document.model';
import { PatientDocumentUpload } from '../patient-document-upload/patient-document-upload';
import { PatientDocumentViewer } from '../patient-document-viewer/patient-document-viewer';

@Component({
  selector: 'app-patient-documents',
  imports: [ReactiveFormsModule, PatientDocumentUpload, PatientDocumentViewer],
  templateUrl: './patient-documents.html',
  styleUrl: './patient-documents.scss',
})
export class PatientDocuments {
  readonly patientId = input.required<string>();
  readonly consultationId = input<string | null>(null);
  readonly canWrite = input(true);
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PatientDocumentApi);
  private readonly destroyRef = inject(DestroyRef);
  protected readonly categories = documentCategories;
  protected readonly scope = new FormControl<DocumentScope>('all', { nonNullable: true });
  protected readonly inactive = new FormControl(false, { nonNullable: true });
  private readonly scopeValue = toSignal(this.scope.valueChanges, {
    initialValue: 'all' as DocumentScope,
  });
  private readonly inactiveValue = toSignal(this.inactive.valueChanges, { initialValue: false });
  protected readonly filters = computed(() => ({
    patient: this.patientId(),
    scope: this.consultationId() ? ('consultation' as const) : this.scopeValue(),
    consultation: this.consultationId(),
    inactive: this.inactiveValue(),
  }));
  private readonly pages = new Subject<number>();
  protected readonly selected = linkedSignal({
    source: this.filters,
    computation: (): { document: PatientDocument; trigger: HTMLElement } | null => null,
  });
  protected readonly uploading = linkedSignal({ source: this.filters, computation: () => false });
  protected readonly writeDenied = linkedSignal({
    source: () => this.patientId(),
    computation: () => false,
  });
  protected readonly writable = computed(() => this.canWrite() && !this.writeDenied());
  protected readonly mutation = signal(false);
  protected readonly mutationError = signal(false);
  private readonly response = toSignal(
    toObservable(this.filters).pipe(
      switchMap((filter) =>
        this.pages.pipe(
          startWith(0),
          switchMap((page) => {
            return this.api
              .list(filter.patient, {
                scope: filter.scope,
                consultationId: filter.consultation || undefined,
                inactive: filter.inactive,
                page,
              })
              .pipe(
                map((result) => ({ status: 'ready' as const, result, filter })),
                catchError(() => of({ status: 'error' as const, filter })),
                startWith({ status: 'loading' as const, filter })
              );
          })
        )
      )
    )
  );
  protected readonly state = computed(() => {
    const result = this.response();
    return result?.filter === this.filters() ? result : { status: 'loading' as const };
  });
  protected refresh(page = 0): void {
    this.pages.next(page);
  }
  protected open(document: PatientDocument, trigger: HTMLElement): void {
    if (document.patientId === this.patientId()) this.selected.set({ document, trigger });
  }
  protected patch(
    document: PatientDocument,
    patch: { active?: boolean; category?: DocumentCategory }
  ): void {
    if (!this.writable() || this.mutation() || document.patientId !== this.patientId()) return;
    const patient = this.patientId();
    this.mutation.set(true);
    this.mutationError.set(false);
    this.api
      .patch(patient, document.id, patch)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          if (this.patientId() === patient) this.refresh();
        },
        error: (error: unknown) => {
          if (this.patientId() === patient) {
            this.mutationError.set(true);
            if (error instanceof HttpErrorResponse && error.status === 403)
              this.writeDenied.set(true);
          }
          this.mutation.set(false);
        },
        complete: () => this.mutation.set(false),
      });
  }
  protected categoryChanged(document: PatientDocument, event: Event): void {
    const value = (event.target as HTMLSelectElement).value;
    if (documentCategories.includes(value as DocumentCategory))
      this.patch(document, { category: value as DocumentCategory });
  }
  protected download(document: PatientDocument): string {
    return this.api.downloadUrl(this.patientId(), document.id);
  }
  protected date(value: string): string {
    return new Intl.DateTimeFormat(this.i18n.language(), {
      dateStyle: 'medium',
      timeStyle: 'short',
    }).format(new Date(value));
  }
}
