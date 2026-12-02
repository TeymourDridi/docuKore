import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { LanguageService } from '../../../i18n/language.service';
import { supplyNativeDialogMethods } from '../record-deletion-dialog/native-dialog.testing';
import { PatientMedicalAlerts } from './patient-medical-alerts';

const patientId = '11111111-1111-4111-8111-111111111111';
const endpoint = `/api/patients/${patientId}/medical-alerts`;

describe('Stored medical alerts', () => {
  it('makes later inactive alerts reachable, preserves expansion focus, announces removal and refreshes', async () => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    const i18n = TestBed.inject(LanguageService);
    i18n.select('en');
    supplyNativeDialogMethods();
    const http = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(PatientMedicalAlerts);
    fixture.componentRef.setInput('patientId', patientId);
    fixture.componentRef.setInput('canDeleteRecords', true);
    fixture.detectChanges();
    const alerts = Array.from({ length: 21 }, (_, index) => ({
      id: `alert-${index}`,
      description: `Fictional alert ${index}`,
      isActive: index !== 20,
      createdAt: '2024-06-18T10:15:00Z',
    }));
    http.expectOne({ method: 'GET', url: endpoint }).flush(alerts);
    fixture.detectChanges();
    const view: HTMLElement = fixture.nativeElement;
    expect(view.querySelectorAll('li')).toHaveLength(20);
    const button = (label: string, root: ParentNode = view) =>
      Array.from(root.querySelectorAll('button')).find(
        (item) => item.textContent?.trim() === label
      )!;
    button('Show more alerts').focus();
    button('Show more alerts').click();
    fixture.detectChanges();
    await fixture.whenStable();
    const last = view.querySelectorAll('li')[20];
    expect(document.activeElement).toBe(last.querySelector('button'));
    expect(last.textContent).toContain('Inactive');
    button('Delete permanently', last).click();
    fixture.detectChanges();
    button('Delete permanently', view.querySelector('dialog')!).click();
    const deletion = http.expectOne({ method: 'DELETE', url: `${endpoint}/alert-20` });
    expect(deletion.request.body).toBeNull();
    deletion.flush(null, { status: 204, statusText: 'No Content' });
    fixture.detectChanges();
    expect(view.querySelectorAll('li')).toHaveLength(20);
    expect(view.querySelector('[role="status"]')?.textContent).toContain(
      'Medical alert permanently deleted'
    );
    http.expectOne({ method: 'GET', url: endpoint }).flush(alerts.slice(0, 20));
    http.verify();
    i18n.select('fr');
  });
});
