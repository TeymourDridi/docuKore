import { TestBed } from '@angular/core/testing';
import { pdfDefaultOptions } from 'ngx-extended-pdf-viewer';
import { PatientDocumentPdf } from './patient-document-pdf';

describe('PatientDocumentPdf protected range-source policy', () => {
  it('keeps range reads enabled without eager streaming and disables active PDF content', () => {
    const fixture = TestBed.createComponent(PatientDocumentPdf);
    fixture.componentRef.setInput('source', '/api/patients/p/documents/d/content');
    fixture.componentRef.setInput('language', 'fr');
    // No detectChanges: this policy check must not launch the PDF renderer in jsdom.
    expect(fixture.componentInstance.source()).toBe('/api/patients/p/documents/d/content');
    expect(pdfDefaultOptions.assetsFolder).toBe('/assets/pdf-viewer');
    expect(pdfDefaultOptions.disableRange).toBe(false);
    expect(pdfDefaultOptions.disableStream).toBe(true);
    expect(pdfDefaultOptions.disableAutoFetch).toBe(true);
    expect(pdfDefaultOptions.enableScripting).toBe(false);
    expect(pdfDefaultOptions.enableCatalogAAJavaScript).toBe(false);
    expect(pdfDefaultOptions.enableOpenActionJavaScript).toBe(false);
    expect(pdfDefaultOptions.annotationMode).toBe(0);
    expect(pdfDefaultOptions.enableXfa).toBe(false);
    fixture.destroy();
  });
});
