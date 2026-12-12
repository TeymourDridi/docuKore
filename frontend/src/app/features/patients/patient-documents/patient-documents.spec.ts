import { HttpErrorResponse } from '@angular/common/http';
import { Component, signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { By } from '@angular/platform-browser';
import { Subject, of, throwError } from 'rxjs';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { TranslationKey } from '../../../i18n/translations';
import { CabinetDeletionAccess } from '../../deletion-permissions/cabinet-deletion-access';
import { DossierScrollEnd } from '../dossier-scroll-end';
import { PatientDocumentApi, PatientDocumentChanges } from '../patient-document-api';
import { DocumentDeletionStatus, PatientDocument, PatientDocumentPage } from '../patient-document.model';
import { supplyNativeDialogMethods } from '../record-deletion-dialog/native-dialog.testing';
import { PatientDocuments } from './patient-documents';

const pdf: PatientDocument = {
  id: 'report',
  patientId: 'patient',
  consultationId: null,
  originalFilename: 'نتيجة.pdf',
  mediaType: 'application/pdf',
  fileSizeBytes: 123,
  sha256: 'fictional-digest',
  uploadedAt: '2026-01-01T12:00:00Z',
  uploadedBy: 'fictional-actor',
  category: 'REPORT',
  active: true,
};
const png: PatientDocument = {
  ...pdf,
  id: 'scan',
  originalFilename: 'scan.png',
  mediaType: 'image/png',
};

function page(
  items: readonly PatientDocument[],
  index = 0,
  totalPages = items.length ? 1 : 0,
  totalElements = items.length
): PatientDocumentPage {
  return { items, page: index, size: 20, totalElements, totalPages };
}

@Component({
  imports: [PatientDocuments],
  template: `
    <app-patient-documents patientId="patient" />
    <app-patient-documents patientId="patient" consultationId="visit" />
    <app-patient-documents patientId="patient" mode="paper" />
    <app-patient-documents patientId="other" mode="paper" />
  `,
})
class DocumentViews {}

async function render<T>(fixture: ComponentFixture<T>): Promise<void> {
  fixture.detectChanges();
  await fixture.whenStable();
  fixture.detectChanges();
}

function filenames(root: HTMLElement) {
  return Array.from(root.querySelectorAll('.filename bdi'), (label) => label.textContent);
}

function scrollEnd<T>(fixture: ComponentFixture<T>): void {
  fixture.debugElement.query(By.directive(DossierScrollEnd)).injector.get(DossierScrollEnd).dossierScrollEnd.emit();
}

async function openDeletion<T>(fixture: ComponentFixture<T>, section: HTMLElement) {
  const trigger = section.querySelector<HTMLButtonElement>('button.delete')!;
  trigger.click();
  await render(fixture);
  return trigger;
}

function dialogButton(section: HTMLElement, key: TranslationKey): HTMLButtonElement {
  const label = TestBed.inject(LanguageService).text(key);
  const button = Array.from(section.querySelectorAll<HTMLButtonElement>('dialog button')).find(
    (candidate) => candidate.textContent?.trim() === label
  );
  if (!button) throw new Error(`Missing dialog action: ${key}`);
  return button;
}

describe('PatientDocuments', () => {
  const list = vi.fn<PatientDocumentApi['list']>();
  const upload = vi.fn<PatientDocumentApi['upload']>();
  const deleteDocument = vi.fn<PatientDocumentApi['deleteDocument']>();
  const deletionStatus = vi.fn<PatientDocumentApi['deletionStatus']>();
  const retryDeletion = vi.fn<PatientDocumentApi['retryDeletion']>();
  const operation: DocumentDeletionStatus = {
    id: 'operation',
    targetKind: 'DOCUMENT',
    patientId: 'patient',
    consultationId: null,
    state: 'PENDING',
    remainingDocuments: 1,
    failureCategory: null,
    statusUrl: '/api/patients/patient/deletion-operations/operation',
  };
  const contentUrl = (patient: string, id: string) => `/api/protected/${patient}/${id}/content`;
  const downloadUrl = (patient: string, id: string) => `/api/protected/${patient}/${id}/download`;
  const canDeleteRecords = signal(false);

  beforeEach(() => {
    supplyNativeDialogMethods();
    list.mockReset().mockReturnValue(of(page([pdf])));
    upload.mockReset();
    deleteDocument.mockReset().mockReturnValue(of(operation));
    deletionStatus.mockReset();
    retryDeletion.mockReset();
    canDeleteRecords.set(false);
    TestBed.configureTestingModule({
      providers: [
        { provide: CabinetDeletionAccess, useValue: { canDeleteRecords } },
        {
          provide: PatientDocumentApi,
          useValue: { list, upload, contentUrl, downloadUrl, deleteDocument, deletionStatus, retryDeletion },
        },
      ],
    });
    TestBed.inject(LanguageService).select('fr');
  });

  async function create(canWrite = true) {
    const fixture = TestBed.createComponent(PatientDocuments);
    fixture.componentRef.setInput('patientId', 'patient');
    fixture.componentRef.setInput('canWrite', canWrite);
    await render(fixture);
    return { fixture, root: fixture.nativeElement as HTMLElement };
  }

  async function mountedViews(records: PatientDocument[]) {
    list.mockImplementation((patientId, query) => {
      const matching = records.filter(
        (d) =>
          d.patientId === patientId &&
          d.active !== query.inactive &&
          (!query.category || d.category === query.category) &&
          d.category !== query.excludedCategory &&
          (query.scope !== 'general' || d.consultationId === null) &&
          (query.scope !== 'consultation' || d.consultationId === query.consultationId)
      );
      const start = query.page * 20;
      return of(page(matching.slice(start, start + 20), query.page, Math.ceil(matching.length / 20), matching.length));
    });
    const fixture = TestBed.createComponent(DocumentViews);
    await render(fixture);
    const [general, consultation, paper, other] = (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLElement>('app-patient-documents');
    return { fixture, general, consultation, paper, other };
  }

  it('requests distinct active general, saved-consultation and original-paper feeds', async () => {
    const visit = { ...pdf, id: 'visit-report', consultationId: 'visit', originalFilename: 'visit.pdf' };
    const paperScan = { ...png, category: 'PRIOR_RECORD' as const };
    const linkedScan = { ...paperScan, id: 'linked-scan', consultationId: 'visit', originalFilename: 'linked.png' };
    const { general, consultation, paper, other } = await mountedViews([
      pdf, visit, paperScan, linkedScan,
      { ...pdf, id: 'archived', active: false },
      { ...linkedScan, id: 'archived-scan', active: false },
      { ...visit, id: 'other-visit-report', consultationId: 'other-visit' },
    ]);
    expect(list).toHaveBeenCalledWith('patient', {
      scope: 'general', excludedCategory: 'PRIOR_RECORD', inactive: false, page: 0,
    });
    expect(list).toHaveBeenCalledWith('patient', {
      scope: 'consultation', consultationId: 'visit', excludedCategory: 'PRIOR_RECORD', inactive: false, page: 0,
    });
    expect(list).toHaveBeenCalledWith('patient', {
      scope: 'all', category: 'PRIOR_RECORD', inactive: false, page: 0,
    });
    expect(filenames(general)).toEqual([pdf.originalFilename]);
    expect(filenames(consultation)).toEqual([visit.originalFilename]);
    expect(filenames(paper)).toEqual([paperScan.originalFilename, linkedScan.originalFilename]);
    expect(filenames(other)).toEqual([]);
    expect(other.textContent).toContain(TestBed.inject(LanguageService).text('documentEmpty'));
    for (const section of [general, consultation, paper]) {
      expect(section.querySelector('select, input[type=checkbox], details, nav, time')).toBeNull();
      expect(section.textContent).not.toContain(pdf.uploadedBy);
      expect(section.textContent).not.toContain(pdf.sha256);
    }
  });

  it('renders lazy protected JPEG and PNG thumbnails, a compact PDF, and named read-only actions', async () => {
    const jpeg = { ...png, id: 'jpeg', mediaType: 'image/jpeg', originalFilename: 'scan.jpg' };
    list.mockReturnValue(of(page([png, jpeg, pdf])));
    const { fixture, root } = await create(false);
    expect(root.querySelector('header button, app-patient-document-upload, .file-actions button')).toBeNull();
    const images = Array.from(root.querySelectorAll('.file-list img'));
    expect(images.map((image) => image.getAttribute('src'))).toEqual([
      contentUrl('patient', png.id), contentUrl('patient', jpeg.id),
    ]);
    for (const image of images) {
      expect(image.getAttribute('loading')).toBe('lazy');
      expect(image.getAttribute('alt')).toBe('');
    }
    const rows = root.querySelectorAll<HTMLLIElement>('.file-list li');
    expect(rows[2].querySelector('.file-format')?.textContent).toBe('PDF');
    expect(rows[2].querySelector('img, iframe, app-patient-document-pdf')).toBeNull();
    const i18n = TestBed.inject(LanguageService);
    for (const language of ['en', 'ar'] as const) {
      i18n.select(language);
      await render(fixture);
      for (const [index, file] of [png, jpeg, pdf].entries()) {
        const view = rows[index].querySelector('.filename')!;
        const download = rows[index].querySelector('a')!;
        expect(view.getAttribute('aria-label')).toContain(i18n.text('documentView'));
        expect(view.getAttribute('aria-label')).toContain(file.originalFilename);
        expect(view.querySelector('bdi')?.textContent).toBe(file.originalFilename);
        expect(download.getAttribute('aria-label')).toContain(file.originalFilename);
        expect(download.textContent).toContain(i18n.text('documentDownload'));
        expect(download.getAttribute('href')).toBe(downloadUrl(file.patientId, file.id));
      }
    }
  });

  it('retains rows while appending and on failure, and retries the failed page', async () => {
    const first = new Subject<PatientDocumentPage>();
    const more = new Subject<PatientDocumentPage>();
    list.mockReturnValueOnce(first).mockReturnValueOnce(more).mockReturnValueOnce(of(page([png], 1, 2, 2)));
    const { fixture, root } = await create();
    expect(root.querySelector('[role=status]')).not.toBeNull();
    expect(root.querySelector('.empty')).toBeNull();
    first.next(page([pdf], 0, 2, 2));
    await render(fixture);
    scrollEnd(fixture);
    await render(fixture);
    expect(filenames(root)).toEqual([pdf.originalFilename]);
    expect(root.querySelector('[role=status]')).not.toBeNull();
    expect(root.querySelector('[dossierScrollEnd]')).toBeNull();
    more.error(new Error('private failure detail'));
    await render(fixture);
    expect(filenames(root)).toEqual([pdf.originalFilename]);
    expect(root.querySelector('[role=alert]')?.textContent).toContain(TestBed.inject(LanguageService).text('documentError'));
    expect(root.textContent).not.toContain('private failure detail');
    root.querySelector<HTMLButtonElement>('[role=alert] + button')!.click();
    await render(fixture);
    expect(list.mock.calls.map(([, query]) => query.page)).toEqual([0, 1, 1]);
    expect(filenames(root)).toEqual([pdf.originalFilename, png.originalFilename]);
    expect(root.querySelector('[dossierScrollEnd], [role=alert], [role=status]')).toBeNull();
  });

  it('drops stale pages, the upload form and viewer when patient context changes', async () => {
    const stale = new Subject<PatientDocumentPage>();
    list.mockReturnValueOnce(of(page([png], 0, 2, 2))).mockReturnValueOnce(stale).mockReturnValueOnce(of(page([])));
    const { fixture, root } = await create();
    root.querySelector<HTMLButtonElement>('header button')!.click();
    await render(fixture);
    expect(root.querySelector('app-patient-document-upload')).not.toBeNull();
    scrollEnd(fixture);
    root.querySelector<HTMLButtonElement>('.filename')!.click();
    await render(fixture);
    expect(root.querySelector('dialog img')).not.toBeNull();
    fixture.componentRef.setInput('patientId', 'other');
    await render(fixture);
    stale.next(page([pdf], 1, 2, 2));
    TestBed.inject(PatientDocumentChanges).notify('patient');
    await render(fixture);
    expect(list.mock.calls.map(([patient]) => patient)).toEqual(['patient', 'patient', 'other']);
    expect(filenames(root)).toEqual([]);
    expect(root.querySelector('dialog, app-patient-document-upload')).toBeNull();
    expect(root.textContent).not.toContain(png.originalFilename);
  });

  it('returns viewer focus to its trigger, or to the heading when a refresh removes it', async () => {
    list.mockReturnValue(of(page([png])));
    const { fixture, root } = await create(false);
    const trigger = root.querySelector<HTMLButtonElement>('.filename')!;
    const close = async () => {
      root.querySelector('dialog')!.dispatchEvent(new Event('cancel', { cancelable: true }));
      await render(fixture);
    };
    trigger.click();
    await render(fixture);
    expect(root.querySelector('dialog img')?.getAttribute('src')).toBe(contentUrl('patient', png.id));
    expect(root.ownerDocument.activeElement).toBe(root.querySelector('dialog header button'));
    await close();
    expect(root.ownerDocument.activeElement).toBe(trigger);
    trigger.click();
    await render(fixture);
    list.mockReturnValue(of(page([])));
    TestBed.inject(PatientDocumentChanges).notify('patient');
    await render(fixture);
    expect(root.querySelector('.filename')).toBeNull();
    await close();
    expect(root.ownerDocument.activeElement).toBe(root.querySelector('h2'));
  });

  it('checks deletion permission again at both clicks, independently of upload permission', async () => {
    const { fixture, root } = await create(false);
    expect(root.querySelector('button.delete')).toBeNull();
    canDeleteRecords.set(true);
    await render(fixture);
    expect(root.querySelector('button.add')).toBeNull();
    const staleTrigger = root.querySelector<HTMLButtonElement>('button.delete')!;
    canDeleteRecords.set(false);
    staleTrigger.click(); // Permission changed before the old DOM was removed.
    await render(fixture);
    expect(root.querySelector('dialog')).toBeNull();

    canDeleteRecords.set(true);
    await render(fixture);
    await openDeletion(fixture, root);
    expect(root.querySelector('dialog h2')?.textContent).toBe(
      TestBed.inject(LanguageService).text('documentDeleteTitle')
    );
    expect(root.querySelector('dialog bdi')?.textContent).toBe(pdf.originalFilename);
    expect(root.ownerDocument.activeElement).toBe(dialogButton(root, 'medicalCancel'));
    const confirm = dialogButton(root, 'deletionAction');
    canDeleteRecords.set(false);
    confirm.click();
    await render(fixture);
    expect(deleteDocument).not.toHaveBeenCalled();
    expect(root.querySelector('dialog, button.delete')).toBeNull();
    expect(filenames(root)).toEqual([pdf.originalFilename]);
    expect(list).toHaveBeenCalledTimes(1);
  });

  it('keeps the document when the protected admission endpoint rejects the displayed permission', async () => {
    canDeleteRecords.set(true);
    deleteDocument.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 403 })));
    const { fixture, root } = await create();
    await openDeletion(fixture, root);
    dialogButton(root, 'deletionAction').click();
    await render(fixture);
    expect(deleteDocument).toHaveBeenCalledExactlyOnceWith('patient', pdf.id);
    expect(root.querySelector('dialog [role=alert]')?.textContent).toContain(
      TestBed.inject(LanguageService).text('deletionNoAccess')
    );
    expect(filenames(root)).toEqual([pdf.originalFilename]);
    expect(list).toHaveBeenCalledTimes(1);
    expect(deletionStatus).not.toHaveBeenCalled();
  });

  it('restores focus on cancel and refuses confirmation if the listed document disappears', async () => {
    canDeleteRecords.set(true);
    const { fixture, root } = await create();
    const trigger = await openDeletion(fixture, root);
    dialogButton(root, 'medicalCancel').click();
    await render(fixture);
    expect(root.ownerDocument.activeElement).toBe(trigger);
    expect(list).toHaveBeenCalledTimes(1);

    await openDeletion(fixture, root);
    list.mockReturnValueOnce(of(page([])));
    TestBed.inject(PatientDocumentChanges).notify('patient');
    await render(fixture);
    expect(trigger.isConnected).toBe(false);
    dialogButton(root, 'deletionAction').click();
    await render(fixture);
    expect(deleteDocument).not.toHaveBeenCalled();
    expect(root.querySelector('dialog')).toBeNull();
    expect(root.ownerDocument.activeElement).toBe(root.querySelector('h2'));
    expect(list).toHaveBeenCalledTimes(2);
  });

  it('keeps pending and failed erasures visible and refreshes only the owner’s feeds after completion', async () => {
    canDeleteRecords.set(true);
    const scan = { ...png, id: 'original', category: 'PRIOR_RECORD' as const };
    const visit = { ...pdf, id: 'visit-report', consultationId: 'visit', originalFilename: 'visit.pdf' };
    const foreign = { ...scan, patientId: 'other', originalFilename: 'other.png' };
    const records = [pdf, png, visit, scan, foreign];
    const { fixture, general, consultation, paper, other } = await mountedViews(records);
    list.mockClear();
    const admission = new Subject<DocumentDeletionStatus>();
    deleteDocument.mockReturnValueOnce(admission);
    await openDeletion(fixture, general);
    const confirm = dialogButton(general, 'deletionAction');
    confirm.click();
    confirm.click();
    expect(deleteDocument).toHaveBeenCalledExactlyOnceWith('patient', pdf.id);
    admission.next(operation);
    admission.complete();
    await render(fixture);
    const i18n = TestBed.inject(LanguageService);
    expect(general.querySelector('dialog')?.textContent).toContain(i18n.text('deletionPending'));
    expect(confirm.disabled).toBe(true);
    expect(general.querySelectorAll('dialog section button')).toHaveLength(1);
    expect(list).not.toHaveBeenCalled();

    deletionStatus.mockReturnValueOnce(of({ ...operation, state: 'FAILED' }));
    dialogButton(general, 'deletionCheckStatus').click();
    await render(fixture);
    expect(deletionStatus).toHaveBeenCalledExactlyOnceWith('patient', operation.id);
    expect(general.querySelector('dialog')?.textContent).toContain(i18n.text('deletionCleanupFailed'));
    expect(filenames(general)).toEqual([pdf.originalFilename, png.originalFilename]);
    expect(list).not.toHaveBeenCalled();

    const retried = new Subject<DocumentDeletionStatus>();
    retryDeletion.mockReturnValueOnce(retried);
    const retry = dialogButton(general, 'retry');
    retry.click();
    retry.click();
    expect(retryDeletion).toHaveBeenCalledExactlyOnceWith('patient', operation.id);
    retried.next(operation);
    retried.complete();
    await render(fixture);
    expect(general.querySelector('dialog')?.textContent).toContain(i18n.text('deletionPending'));
    expect(deleteDocument).toHaveBeenCalledTimes(1);
    expect(list).not.toHaveBeenCalled();

    records.splice(records.indexOf(pdf), 1); // Server has now removed this original only.
    deletionStatus.mockReturnValueOnce(of({ ...operation, state: 'COMPLETED', remainingDocuments: 0 }));
    dialogButton(general, 'deletionCheckStatus').click();
    await render(fixture);
    expect(general.querySelector('dialog')).toBeNull();
    expect(filenames(general)).toEqual([png.originalFilename]);
    expect(filenames(consultation)).toEqual([visit.originalFilename]);
    expect(filenames(paper)).toEqual([scan.originalFilename]);
    expect(filenames(other)).toEqual([foreign.originalFilename]);
    expect(list.mock.calls.map(([patient, query]) => [patient, query.scope, query.page])).toEqual(
      expect.arrayContaining([
        ['patient', 'general', 0], ['patient', 'consultation', 0], ['patient', 'all', 0],
      ])
    );
    expect(list).toHaveBeenCalledTimes(3);
    expect(general.ownerDocument.activeElement).toBe(general.querySelector('h2'));
  });

  it('blocks status checks and retries from a still-rendered dialog after revocation', async () => {
    canDeleteRecords.set(true);
    deleteDocument.mockReturnValueOnce(of({ ...operation, state: 'FAILED' }));
    deletionStatus.mockReturnValue(of(operation));
    retryDeletion.mockReturnValue(of(operation));
    const { fixture, root } = await create();
    await openDeletion(fixture, root);
    dialogButton(root, 'deletionAction').click();
    await render(fixture);
    const check = dialogButton(root, 'deletionCheckStatus');
    const retry = dialogButton(root, 'retry');
    canDeleteRecords.set(false);
    retry.click();
    check.click();
    await render(fixture);
    expect(retryDeletion).not.toHaveBeenCalled();
    expect(deletionStatus).not.toHaveBeenCalled();
    expect(root.querySelector('dialog, button.delete')).toBeNull();
    expect(filenames(root)).toEqual([pdf.originalFilename]);
    expect(list).toHaveBeenCalledTimes(1);
  });

  it.each([
    ['patientId', 'other', { ...pdf, patientId: 'other', originalFilename: 'other.pdf' }],
    ['consultationId', 'visit', { ...pdf, consultationId: 'visit', originalFilename: 'visit.pdf' }],
    ['mode', 'paper', { ...pdf, category: 'PRIOR_RECORD', originalFilename: 'paper.pdf' }],
  ] as const)('ignores the old operation when %s changes, even with a reused row ID', async (input, value, next) => {
    canDeleteRecords.set(true);
    list.mockReturnValueOnce(of(page([pdf]))).mockReturnValueOnce(of(page([next])));
    const status = new Subject<DocumentDeletionStatus>();
    deletionStatus.mockReturnValueOnce(status);
    const { fixture, root } = await create();
    const notify = vi.spyOn(TestBed.inject(PatientDocumentChanges), 'notify');
    await openDeletion(fixture, root);
    dialogButton(root, 'deletionAction').click();
    await render(fixture);
    dialogButton(root, 'deletionCheckStatus').click();
    fixture.componentRef.setInput(input, value);
    status.next({ ...operation, state: 'COMPLETED', remainingDocuments: 0 });
    status.complete();
    await render(fixture);
    expect(root.querySelector('dialog')).toBeNull();
    expect(filenames(root)).toEqual([next.originalFilename]);
    expect(notify).not.toHaveBeenCalled();
    expect(list).toHaveBeenCalledTimes(2);
    expect(deleteDocument).toHaveBeenCalledExactlyOnceWith('patient', pdf.id);
    expect(deletionStatus).toHaveBeenCalledExactlyOnceWith('patient', operation.id);
    await openDeletion(fixture, root);
    expect(root.querySelector('dialog bdi')?.textContent).toBe(next.originalFilename);
  });

  it('does not follow or complete a different operation returned by a status check', async () => {
    canDeleteRecords.set(true);
    const wrong = { ...operation, state: 'COMPLETED', remainingDocuments: 0 };
    deletionStatus
      .mockReturnValueOnce(of({ ...wrong, patientId: 'other' }))
      .mockReturnValueOnce(of({ ...wrong, id: 'other-operation' }));
    const { fixture, root } = await create();
    await openDeletion(fixture, root);
    dialogButton(root, 'deletionAction').click();
    await render(fixture);
    for (let attempt = 0; attempt < 2; attempt++) {
      dialogButton(root, 'deletionCheckStatus').click();
      await render(fixture);
      expect(root.querySelector('dialog [role=alert]')?.textContent).toContain(
        TestBed.inject(LanguageService).text('deletionStatusError')
      );
      expect(filenames(root)).toEqual([pdf.originalFilename]);
      expect(list).toHaveBeenCalledTimes(1);
    }
    expect(deletionStatus.mock.calls).toEqual([
      ['patient', operation.id], ['patient', operation.id],
    ]);
  });

  it('uploads paper and consultation files in their own scope and invalidates only same-patient feeds', async () => {
    const records: PatientDocument[] = [];
    upload.mockImplementation((patientId, file, id, category, consultationId) => {
      const saved = { ...png, id, patientId, category, consultationId, originalFilename: file.name };
      records.push(saved);
      return of(saved);
    });
    const { fixture, general, consultation, paper } = await mountedViews(records);
    async function choose(section: HTMLElement, name: string) {
      section.querySelector<HTMLButtonElement>('header button')!.click();
      await render(fixture);
      const chooser = section.querySelector<HTMLInputElement>('input[type=file]')!;
      const file = new File(['fictional'], name, { type: 'image/png' });
      Object.defineProperty(chooser, 'files', { value: [file] });
      chooser.dispatchEvent(new Event('change'));
      await render(fixture);
      return file;
    }
    list.mockClear();
    const paperFile = await choose(paper, 'original.png');
    expect(upload).toHaveBeenCalledWith('patient', paperFile, expect.any(String), 'PRIOR_RECORD', null);
    const visitFile = await choose(consultation, 'report.png');
    expect(upload).toHaveBeenCalledWith('patient', visitFile, expect.any(String), 'OTHER', 'visit');
    expect(filenames(paper)).toEqual([paperFile.name]);
    expect(filenames(consultation)).toEqual([visitFile.name]);
    expect(filenames(general)).toEqual([]);
    expect(list).toHaveBeenCalledTimes(6);
    expect(list).not.toHaveBeenCalledWith('other', expect.anything());
  });
});
