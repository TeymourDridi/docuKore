import { TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { vi } from 'vitest';
import { PatientDocumentApi } from '../patient-document-api';
import { PatientDocument } from '../patient-document.model';
import { PatientDocumentUpload, acceptableDocument } from './patient-document-upload';

describe('PatientDocumentUpload', () => {
  it('validates empty/declared formats without arbitrary file-size or pixel caps', () => {
    expect(acceptableDocument(new File([], 'empty.pdf', { type: 'application/pdf' }))).toBe(false);
    expect(acceptableDocument(new File(['bytes'], 'wrong.pdf', { type: 'image/png' }))).toBe(false);
    const large = new File(['bytes'], 'large.png', { type: 'image/png' });
    Object.defineProperty(large, 'size', { value: 2 ** 42 });
    expect(acceptableDocument(large)).toBe(true);
    expect(acceptableDocument(new File(['bytes'], 'image.jpeg', { type: '' }))).toBe(true);
  });
  it('sends scans from the dedicated paper uploader to PRIOR_RECORD without a category picker', () => {
    const upload = vi.fn<PatientDocumentApi['upload']>().mockReturnValue(of({} as PatientDocument));
    TestBed.configureTestingModule({ providers: [{ provide: PatientDocumentApi, useValue: { upload } }] });
    const fixture = TestBed.createComponent(PatientDocumentUpload);
    fixture.componentRef.setInput('patientId', 'patient');
    fixture.componentRef.setInput('initialCategory', 'PRIOR_RECORD');
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('select')).toBeNull();
    const input = fixture.nativeElement.querySelector('input[type=file]') as HTMLInputElement;
    const file = new File(['scan'], 'paper.png', { type: 'image/png' });
    Object.defineProperty(input, 'files', { value: [file] });
    input.dispatchEvent(new Event('change'));
    expect(upload).toHaveBeenCalledWith('patient', file, expect.any(String), 'PRIOR_RECORD', null);
  });
  it('uploads sequentially and retries the identical request after an uncertain cancellation', async () => {
    const first = new Subject<PatientDocument>();
    const upload = vi
      .fn<PatientDocumentApi['upload']>()
      .mockReturnValueOnce(first)
      .mockReturnValue(of({} as PatientDocument));
    TestBed.configureTestingModule({
      providers: [{ provide: PatientDocumentApi, useValue: { upload } }],
    });
    const fixture = TestBed.createComponent(PatientDocumentUpload);
    fixture.componentRef.setInput('patientId', 'patient');
    fixture.componentRef.setInput('consultationId', 'saved-visit');
    fixture.detectChanges();
    const input = fixture.nativeElement.querySelector('input') as HTMLInputElement;
    const file = new File(['original'], 'report.pdf', { type: 'application/pdf' });
    Object.defineProperty(input, 'files', {
      value: [file, new File(['other'], 'other.png', { type: 'image/png' })],
    });
    input.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(upload).toHaveBeenCalledTimes(1);
    const originalArgs = upload.mock.calls[0];
    expect(originalArgs[3]).toBe('OTHER');
    expect(originalArgs[4]).toBe('saved-visit');
    const cancel = fixture.nativeElement.querySelector('li button') as HTMLButtonElement;
    cancel.click();
    fixture.detectChanges();
    expect(upload).toHaveBeenCalledTimes(2);
    const retry = fixture.nativeElement.querySelector('li button') as HTMLButtonElement;
    retry.click();
    fixture.detectChanges();
    expect(upload.mock.calls[2]).toEqual(originalArgs);
    fixture.destroy();
  });
});
