import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  input,
  linkedSignal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { EMPTY, switchMap } from 'rxjs';
import { LanguageService } from '../../../i18n/language.service';
import { CabinetDeletionAccess } from '../../deletion-permissions/cabinet-deletion-access';
import { createDossierFeed } from '../dossier-feed';
import { DossierScrollEnd } from '../dossier-scroll-end';
import { PatientDocumentApi, PatientDocumentChanges } from '../patient-document-api';
import { DocumentQuery, PatientDocument } from '../patient-document.model';
import { PatientDocumentUpload } from '../patient-document-upload/patient-document-upload';
import { PatientDocumentViewer } from '../patient-document-viewer/patient-document-viewer';
import {
  RecordDeletion,
  RecordDeletionDialog,
} from '../record-deletion-dialog/record-deletion-dialog';

@Component({
  selector: 'app-patient-documents',
  imports: [DossierScrollEnd, PatientDocumentUpload, PatientDocumentViewer, RecordDeletionDialog],
  templateUrl: './patient-documents.html',
  styleUrl: './patient-documents.scss',
})
export class PatientDocuments {
  readonly patientId = input.required<string>();
  readonly consultationId = input<string | null>(null);
  readonly mode = input<'documents' | 'paper'>('documents');
  readonly canWrite = input(true);
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PatientDocumentApi);
  private readonly changes = inject(PatientDocumentChanges);
  private readonly injector = inject(Injector);
  private readonly deletionAccess = inject(CabinetDeletionAccess, { optional: true });
  protected readonly canDeleteRecords = computed(
    () => this.deletionAccess?.canDeleteRecords() === true
  );
  private readonly heading = viewChild.required<ElementRef<HTMLHeadingElement>>('heading');
  protected readonly paper = computed(() => this.mode() === 'paper');
  protected readonly association = computed(() => (this.paper() ? null : this.consultationId()));
  private readonly context = computed(() => {
    const consultationId = this.association();
    const query: Omit<DocumentQuery, 'inactive' | 'page'> = this.paper()
      ? { scope: 'all', category: 'PRIOR_RECORD' }
      : consultationId
        ? { scope: 'consultation', consultationId, excludedCategory: 'PRIOR_RECORD' }
        : { scope: 'general', excludedCategory: 'PRIOR_RECORD' };
    return { patientId: this.patientId(), query };
  });
  protected readonly feed = createDossierFeed(this.context, ({ patientId, query }, page) =>
    this.api.list(patientId, { ...query, inactive: false, page })
  );
  protected readonly uploading = linkedSignal({
    source: () => (this.canWrite() ? this.context() : null),
    computation: () => false,
  });
  protected readonly selected = linkedSignal({
    source: this.context,
    computation: (): { document: PatientDocument; trigger: HTMLElement } | null => null,
  });
  protected readonly deletion = linkedSignal({
    source: () => (this.canDeleteRecords() ? this.context() : null),
    computation: (): RecordDeletion | null => null,
  });

  constructor() {
    toObservable(this.patientId)
      .pipe(
        switchMap((patientId) => this.changes.forPatient(patientId)),
        takeUntilDestroyed()
      )
      .subscribe((patientId) => {
        if (patientId === this.patientId()) this.feed.refresh();
      });
  }

  protected documentsChanged(): void {
    this.changes.notify(this.patientId());
  }

  protected contentUrl(document: PatientDocument): string {
    return this.api.contentUrl(this.patientId(), document.id);
  }

  protected downloadUrl(document: PatientDocument): string {
    return this.api.downloadUrl(this.patientId(), document.id);
  }

  private listedDocument(id: string): PatientDocument | undefined {
    const { patientId, query } = this.context();
    return this.feed.state().items.find(
      (item) =>
        item.id === id &&
        item.patientId === patientId &&
        item.active &&
        (!query.category || item.category === query.category) &&
        item.category !== query.excludedCategory &&
        (query.scope === 'all' || item.consultationId === (query.consultationId ?? null))
    );
  }

  protected open(document: PatientDocument, trigger: HTMLElement): void {
    if (!this.selected() && !this.deletion() && this.listedDocument(document.id) === document) {
      this.selected.set({ document, trigger });
    }
  }

  protected closeViewer(): void {
    const trigger = this.selected()?.trigger;
    this.selected.set(null);
    if (trigger && !trigger.isConnected) this.heading().nativeElement.focus();
  }

  protected openDeletion(document: PatientDocument, trigger: HTMLButtonElement): void {
    if (
      !this.canDeleteRecords() ||
      this.deletion() ||
      this.selected() ||
      this.listedDocument(document.id) !== document
    ) {
      return;
    }
    const context = this.context();
    const isCurrent = (): boolean =>
      this.canDeleteRecords() && this.context() === context && this.deletion() === request;
    const request: RecordDeletion = {
      title: 'documentDeleteTitle',
      recordLabel: document.originalFilename,
      trigger,
      delete: () => {
        if (!isCurrent()) return EMPTY;
        if (!this.listedDocument(document.id)) {
          this.closeDeletion(request, false);
          return EMPTY;
        }
        return this.api.deleteDocument(context.patientId, document.id);
      },
      // Once admitted, the journal remains authoritative even if a refresh drops the row.
      acceptsOperation: (operation) =>
        isCurrent() &&
        operation.patientId === context.patientId &&
        operation.targetKind === 'DOCUMENT' &&
        Boolean(operation.id),
    };
    this.deletion.set(request);
  }

  protected closeDeletion(request: RecordDeletion, completed: boolean): void {
    if (this.deletion() !== request) return;
    const context = this.context();
    this.deletion.set(null);
    if (completed) this.changes.notify(context.patientId);
    afterNextRender(
      {
        write: () => {
          if (this.context() !== context || this.deletion() || this.selected()) return;
          if (!completed && request.trigger.isConnected) request.trigger.focus();
          else this.heading().nativeElement.focus();
        },
      },
      { injector: this.injector }
    );
  }
}
