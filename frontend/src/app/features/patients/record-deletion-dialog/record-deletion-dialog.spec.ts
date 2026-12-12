import { TestBed } from '@angular/core/testing';
import { of, throwError } from 'rxjs';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { PatientDocumentApi } from '../patient-document-api';
import { DocumentDeletionStatus } from '../patient-document.model';
import { supplyNativeDialogMethods } from './native-dialog.testing';
import { RecordDeletion, RecordDeletionDialog } from './record-deletion-dialog';

const pending: DocumentDeletionStatus = {
  id: 'operation',
  patientId: 'patient',
  consultationId: null,
  targetKind: 'PATIENT',
  state: 'PENDING',
  remainingDocuments: 2,
  failureCategory: null,
  statusUrl: '/api/patients/patient/deletion-operations/operation',
};
describe('RecordDeletionDialog document cleanup', () => {
  const deletionStatus = vi.fn<PatientDocumentApi['deletionStatus']>();
  const retryDeletion = vi.fn<PatientDocumentApi['retryDeletion']>();
  beforeEach(() => {
    supplyNativeDialogMethods();
    deletionStatus.mockReset();
    retryDeletion.mockReset();
    TestBed.configureTestingModule({
      providers: [{ provide: PatientDocumentApi, useValue: { deletionStatus, retryDeletion } }],
    });
  });
  it('does not treat an empty admission response as completed for a journal-only deletion', async () => {
    const i18n = TestBed.inject(LanguageService);
    const fixture = TestBed.createComponent(RecordDeletionDialog);
    const request: RecordDeletion = {
      title: 'documentDeleteTitle',
      recordLabel: 'example.pdf',
      trigger: document.createElement('button'),
      acceptsOperation: (operation) => operation.targetKind === 'DOCUMENT',
      delete: () => of(null),
    };
    fixture.componentRef.setInput('request', request);
    const deleted = vi.fn();
    fixture.componentInstance.deleted.subscribe(deleted);
    fixture.detectChanges();
    await fixture.whenStable();
    const root = fixture.nativeElement as HTMLElement;
    root.querySelector<HTMLButtonElement>('button.danger')!.click();
    fixture.detectChanges();
    expect(deleted).not.toHaveBeenCalled();
    expect(root.querySelector('dialog')?.open).toBe(true);
    expect(root.querySelector('[role=alert]')?.textContent).toContain(i18n.text('deletionWriteError'));
    expect(deletionStatus).not.toHaveBeenCalled();
  });

  it('shows complete and unfinished document impact, and never reports 202 as successful erasure', async () => {
    TestBed.inject(LanguageService).select('fr');
    const trigger = document.createElement('button');
    document.body.append(trigger);
    const request: RecordDeletion = {
      title: 'deletionPatientTitle',
      recordLabel: 'Fictional',
      trigger,
      preview: () =>
        of({
          consultations: 1,
          allergies: 0,
          conditions: 0,
          medicalAlerts: 0,
          documents: 3,
          documentBytes: 987,
          incompleteUploads: 2,
          confirmationToken: 'signed',
        }),
      delete: vi.fn(() => of(pending)),
    };
    const fixture = TestBed.createComponent(RecordDeletionDialog);
    fixture.componentRef.setInput('request', request);
    const deleted = vi.fn();
    fixture.componentInstance.deleted.subscribe(deleted);
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('987');
    expect(fixture.nativeElement.textContent).toContain('Transferts inachevés');
    (fixture.nativeElement.querySelector('button.danger') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(request.delete).toHaveBeenCalledWith('signed');
    expect(deleted).not.toHaveBeenCalled();
    expect(fixture.nativeElement.textContent).toContain('Suppression acceptée');
    deletionStatus.mockReturnValueOnce(throwError(() => new Error('unavailable')));
    const check = () =>
      Array.from(
        fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>
      ).find((button) => button.textContent?.trim() === 'Vérifier l’état')!;
    check().click();
    fixture.detectChanges();
    expect(deleted).not.toHaveBeenCalled();
    expect(fixture.nativeElement.textContent).toContain('État indisponible');
    deletionStatus.mockReturnValueOnce(of({ ...pending, state: 'FAILED' }));
    check().click();
    fixture.detectChanges();
    retryDeletion.mockReturnValueOnce(
      of({ ...pending, state: 'COMPLETED', remainingDocuments: 0 })
    );
    const retry = Array.from(
      fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>
    ).find((button) => button.textContent?.trim() === 'Réessayer')!;
    retry.click();
    fixture.detectChanges();
    expect(retryDeletion).toHaveBeenCalledWith('patient', 'operation');
    expect(deleted).toHaveBeenCalledTimes(1);
    fixture.destroy();
    trigger.remove();
  });
});
