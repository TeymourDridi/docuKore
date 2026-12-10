import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { PatientDocumentApi } from './patient-document-api';

describe('PatientDocumentApi', () => {
  let api: PatientDocumentApi;
  let http: HttpTestingController;
  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    api = TestBed.inject(PatientDocumentApi);
    http = TestBed.inject(HttpTestingController);
  });
  afterEach(() => http.verify());
  it('queries server pagination and exact persisted consultation association', () => {
    api
      .list('patient', { scope: 'consultation', consultationId: 'visit', inactive: true, page: 2 })
      .subscribe();
    const req = http.expectOne((r) => r.url === '/api/patients/patient/documents');
    expect(req.request.params.get('consultationId')).toBe('visit');
    expect(req.request.params.get('inactive')).toBe('true');
    expect(req.request.params.get('page')).toBe('2');
    expect(req.request.params.get('size')).toBe('20');
    req.flush({ items: [], page: 2, size: 20, totalElements: 0, totalPages: 0 });
  });
  it('reserves the upload before sending any file bytes', () => {
    const file = new File(['original'], 'نتيجة.pdf', { type: 'application/pdf' });
    let uploaded: unknown;
    api.upload('patient', file, 'request', 'REPORT', 'visit').subscribe((document) => {
      uploaded = document;
    });

    const reservation = http.expectOne('/api/patients/patient/documents/uploads');
    expect(reservation.request.method).toBe('POST');
    expect(reservation.request.body).toEqual({
      requestId: 'request',
      originalFilename: file.name,
      declaredMediaType: file.type,
      declaredSizeBytes: file.size,
      category: 'REPORT',
      consultationId: 'visit',
    });
    http.expectNone('/api/patients/patient/documents/uploads/upload-id/content');

    reservation.flush({ uploadId: 'upload-id' });
    const content = http.expectOne('/api/patients/patient/documents/uploads/upload-id/content');
    expect(content.request.method).toBe('PUT');
    expect(content.request.body).toBe(file);
    expect(content.request.headers.get('Content-Type')).toBe('application/octet-stream');
    const document = { id: 'document-id' };
    content.flush(document, { status: 201, statusText: 'Created' });
    expect(uploaded).toEqual(document);
  });

  it('reserves a supported file without browser MIME and sends the same original bytes', () => {
    const file = new File(['fictional'], 'example.JPEG');
    api.upload('patient', file, 'request', 'REPORT', null).subscribe();
    const reservation = http.expectOne('/api/patients/patient/documents/uploads');
    expect(reservation.request.body.declaredMediaType).toBe('image/jpeg');
    reservation.flush({ uploadId: 'upload-id' });
    const content = http.expectOne('/api/patients/patient/documents/uploads/upload-id/content');
    expect(content.request.body).toBe(file);
    content.flush({});
  });

  it('does not replace an explicitly conflicting MIME with the extension type', () => {
    const file = new File(['fictional'], 'example.jpeg', { type: 'image/png' });
    api.upload('patient', file, 'request', 'REPORT', null).subscribe();
    const reservation = http.expectOne('/api/patients/patient/documents/uploads');
    expect(reservation.request.body.declaredMediaType).toBe('image/png');
    reservation.flush({ uploadId: 'upload-id' });
    http.expectOne('/api/patients/patient/documents/uploads/upload-id/content').flush({});
  });

  it('returns the replayed document and encodes reserved upload route identifiers', () => {
    const file = new File(['original'], 'result.pdf', { type: 'application/pdf' });
    let uploaded: unknown;
    api.upload('a/b', file, 'request', 'REPORT', null).subscribe((document) => {
      uploaded = document;
    });
    const reservation = http.expectOne('/api/patients/a%2Fb/documents/uploads');
    reservation.flush({ uploadId: 'c/d' });
    const content = http.expectOne('/api/patients/a%2Fb/documents/uploads/c%2Fd/content');
    const document = { id: 'document-id' };
    content.flush(document, { status: 200, statusText: 'OK' });

    expect(uploaded).toEqual(document);
  });

  it('does not send file bytes when upload reservation fails', () => {
    const file = new File(['original'], 'result.pdf', { type: 'application/pdf' });
    let uploadError: unknown;
    api.upload('patient', file, 'request', 'REPORT', null).subscribe({
      error: (error: unknown) => (uploadError = error),
    });

    const reservation = http.expectOne('/api/patients/patient/documents/uploads');
    expect(reservation.request.body.consultationId).toBeNull();
    reservation.flush({ message: 'reservation failed' }, { status: 400, statusText: 'Bad Request' });

    expect(uploadError).toBeInstanceOf(HttpErrorResponse);
    expect(uploadError).toMatchObject({ status: 400, error: { message: 'reservation failed' } });
    http.expectNone((request) => request.method === 'PUT');
  });

  it('propagates content upload failures', () => {
    const file = new File(['original'], 'result.pdf', { type: 'application/pdf' });
    let uploadError: unknown;
    api.upload('patient', file, 'request', 'REPORT', null).subscribe({
      error: (error: unknown) => (uploadError = error),
    });

    const reservation = http.expectOne('/api/patients/patient/documents/uploads');
    reservation.flush({ uploadId: 'upload-id' });
    const content = http.expectOne('/api/patients/patient/documents/uploads/upload-id/content');
    content.flush({ message: 'content failed' }, { status: 500, statusText: 'Server Error' });

    expect(uploadError).toBeInstanceOf(HttpErrorResponse);
    expect(uploadError).toMatchObject({ status: 500, error: { message: 'content failed' } });
  });

  it('cancels an in-flight reservation without sending file bytes', () => {
    const file = new File(['original'], 'result.pdf', { type: 'application/pdf' });
    const subscription = api.upload('patient', file, 'request', 'REPORT', null).subscribe();
    const reservation = http.expectOne('/api/patients/patient/documents/uploads');

    subscription.unsubscribe();

    expect(reservation.cancelled).toBe(true);
    http.expectNone((request) => request.method === 'PUT');
  });

  it('cancels an in-flight content upload', () => {
    const file = new File(['original'], 'result.pdf', { type: 'application/pdf' });
    const subscription = api.upload('patient', file, 'request', 'REPORT', null).subscribe();
    const reservation = http.expectOne('/api/patients/patient/documents/uploads');
    reservation.flush({ uploadId: 'upload-id' });
    const content = http.expectOne('/api/patients/patient/documents/uploads/upload-id/content');

    subscription.unsubscribe();

    expect(content.cancelled).toBe(true);
  });
  it('uses only same-origin protected routes for content and audited original download', () => {
    expect(api.contentUrl('a/b', 'c/d')).toBe('/api/patients/a%2Fb/documents/c%2Fd/content');
    expect(api.downloadUrl('patient', 'doc')).toBe('/api/patients/patient/documents/doc/download');
  });
  it('patches only metadata and retries the accepted deletion operation', () => {
    api.patch('patient', 'doc', { active: false }).subscribe();
    const patch = http.expectOne('/api/patients/patient/documents/doc');
    expect(patch.request.body).toEqual({ active: false });
    patch.flush({});
    api.retryDeletion('patient', 'operation').subscribe();
    const retry = http.expectOne('/api/patients/patient/deletion-operations/operation/retry');
    expect(retry.request.method).toBe('POST');
    retry.flush({ state: 'PENDING' });
  });
});
