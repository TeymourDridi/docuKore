import { TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { PatientDocumentApi } from '../patient-document-api';
import { PatientDocument } from '../patient-document.model';
import { supplyNativeDialogMethods } from '../record-deletion-dialog/native-dialog.testing';
import { PatientDocumentViewer } from './patient-document-viewer';

const image: PatientDocument = {
  id: 'image',
  patientId: 'patient',
  consultationId: null,
  originalFilename: 'صورة.png',
  mediaType: 'image/png',
  fileSizeBytes: 100,
  sha256: 'hash',
  uploadedAt: '2026-01-01T12:00:00Z',
  uploadedBy: 'actor',
  category: 'IMAGING',
  active: true,
};
describe('PatientDocumentViewer', () => {
  it('renders a protected original URL, supports zoom/error/retry and restores focus on teardown', async () => {
    supplyNativeDialogMethods();
    TestBed.configureTestingModule({
      providers: [
        {
          provide: PatientDocumentApi,
          useValue: {
            contentUrl: () => '/api/protected/content',
            downloadUrl: () => '/api/protected/download',
          },
        },
      ],
    });
    TestBed.inject(LanguageService).select('fr');
    const trigger = document.createElement('button');
    document.body.append(trigger);
    const fixture = TestBed.createComponent(PatientDocumentViewer);
    fixture.componentRef.setInput('document', image);
    fixture.componentRef.setInput('trigger', trigger);
    const closed = vi.fn();
    fixture.componentInstance.closed.subscribe(closed);
    fixture.detectChanges();
    await fixture.whenStable();
    const img = fixture.nativeElement.querySelector('img') as HTMLImageElement;
    expect(img.getAttribute('src')).toBe('/api/protected/content');
    expect(fixture.nativeElement.querySelector('a').getAttribute('href')).toBe(
      '/api/protected/download'
    );
    expect(fixture.nativeElement.querySelector('dialog').open).toBe(true);
    expect(fixture.nativeElement.querySelector('h2').textContent).toContain(image.originalFilename);
    expect(fixture.nativeElement.querySelector('dl')).toBeNull();
    img.dispatchEvent(new Event('error'));
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[role=alert]')).not.toBeNull();
    const buttons = Array.from(
      fixture.nativeElement.querySelectorAll('button') as NodeListOf<HTMLButtonElement>
    );
    buttons.find((button) => button.textContent?.trim() === 'Réessayer')!.click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('img')).not.toBeNull();
    fixture.nativeElement
      .querySelector('dialog')
      .dispatchEvent(new Event('cancel', { cancelable: true }));
    expect(closed).toHaveBeenCalledTimes(1);
    fixture.destroy();
    expect(document.activeElement).toBe(trigger);
    trigger.remove();
  });
});
