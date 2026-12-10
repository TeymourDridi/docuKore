import { TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { PatientDocumentApi } from '../patient-document-api';
import { PatientDocument } from '../patient-document.model';
import { PatientDocuments } from './patient-documents';

const document: PatientDocument = {
  id: 'doc',
  patientId: 'patient',
  consultationId: null,
  originalFilename: 'نتيجة.pdf',
  mediaType: 'application/pdf',
  fileSizeBytes: 123,
  sha256: 'hash',
  uploadedAt: '2026-01-01T12:00:00Z',
  uploadedBy: 'actor',
  category: 'REPORT',
  active: true,
};
const page = { items: [document], page: 0, size: 20, totalElements: 1, totalPages: 2 };

describe('PatientDocuments', () => {
  const list = vi.fn<PatientDocumentApi['list']>();
  const patch = vi.fn<PatientDocumentApi['patch']>();
  beforeEach(() => {
    list.mockReset().mockReturnValue(of(page));
    patch.mockReset().mockReturnValue(of(document));
    TestBed.configureTestingModule({
      providers: [
        {
          provide: PatientDocumentApi,
          useValue: { list, patch, downloadUrl: () => '/api/protected/download' },
        },
      ],
    });
  });
  async function create(canWrite = true, consultationId: string | null = null) {
    TestBed.inject(LanguageService).select('fr');
    const fixture = TestBed.createComponent(PatientDocuments);
    fixture.componentRef.setInput('patientId', 'patient');
    fixture.componentRef.setInput('canWrite', canWrite);
    fixture.componentRef.setInput('consultationId', consultationId);
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
    return fixture;
  }
  it('lists with aggregate association filters and distinct inactive history', async () => {
    const fixture = await create();
    expect(list).toHaveBeenLastCalledWith('patient', {
      scope: 'all',
      consultationId: undefined,
      inactive: false,
      page: 0,
    });
    const select = fixture.nativeElement.querySelector('select') as HTMLSelectElement;
    select.value = 'consultation';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    await fixture.whenStable();
    expect(list).toHaveBeenLastCalledWith('patient', {
      scope: 'consultation',
      consultationId: undefined,
      inactive: false,
      page: 0,
    });
    const inactive = fixture.nativeElement.querySelector(
      'input[type=checkbox]'
    ) as HTMLInputElement;
    inactive.click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(list).toHaveBeenLastCalledWith('patient', {
      scope: 'consultation',
      consultationId: undefined,
      inactive: true,
      page: 0,
    });
  });
  it('fixes a saved consultation context and hides write actions in read-only mode', async () => {
    const fixture = await create(false, 'saved-visit');
    expect(list).toHaveBeenLastCalledWith('patient', {
      scope: 'consultation',
      consultationId: 'saved-visit',
      inactive: false,
      page: 0,
    });
    const text = fixture.nativeElement.textContent;
    expect(text).not.toContain('Ajouter des documents');
    expect(text).not.toContain('Désactiver');
    expect(fixture.nativeElement.querySelector('a').getAttribute('href')).toBe(
      '/api/protected/download'
    );
  });
  it('ignores a stale list callback after patient change', async () => {
    const stale = new Subject<typeof page>();
    list.mockReturnValueOnce(stale);
    const fixture = await create();
    fixture.componentRef.setInput('patientId', 'other');
    fixture.detectChanges();
    await fixture.whenStable();
    stale.next({ ...page, items: [{ ...document, originalFilename: 'stale.pdf' }] });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).not.toContain('stale.pdf');
    expect(list).toHaveBeenLastCalledWith('other', expect.anything());
  });
  it('edits category, deactivates and refreshes metadata without replacing the original', async () => {
    const fixture = await create();
    const selects = fixture.nativeElement.querySelectorAll(
      'select'
    ) as NodeListOf<HTMLSelectElement>;
    const category = selects[1];
    category.value = 'IMAGING';
    category.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    await fixture.whenStable();
    expect(patch).toHaveBeenCalledWith('patient', 'doc', { category: 'IMAGING' });
    const deactivate = Array.from(
      fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>
    ).find((button) => button.textContent?.trim() === 'Désactiver')!;
    deactivate.click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect(patch).toHaveBeenCalledWith('patient', 'doc', { active: false });
  });
  it('localizes document actions in English and Arabic', async () => {
    const fixture = await create();
    TestBed.inject(LanguageService).select('en');
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('Download original');
    TestBed.inject(LanguageService).select('ar');
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain('تنزيل الأصل');
    expect(fixture.nativeElement.querySelector('bdi').textContent).toContain('نتيجة.pdf');
  });
});
