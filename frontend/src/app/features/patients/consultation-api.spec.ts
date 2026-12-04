import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { firstValueFrom } from 'rxjs';
import { ConsultationApi } from './consultation-api';
import {
  Consultation,
  ConsultationPage,
  emptyConsultationClinicalFields,
} from './consultation.model';

const patientId = '9ac9da9d-c4a4-4d50-96bf-ea16001299c3';
const consultationId = '1b8f39a3-9dbf-4ea7-9e2e-7c29f5952c6a';
const endpoint = `/api/patients/${patientId}/consultations`;

describe('ConsultationApi', () => {
  let api: ConsultationApi;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    api = TestBed.inject(ConsultationApi);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('requests the first page by patient UUID with the default size', async () => {
    const result = firstValueFrom(api.listConsultations(patientId));
    const request = http.expectOne(`${endpoint}?page=0&size=20`);
    expect(request.request.method).toBe('GET');
    expect(request.request.body).toBeNull();
    const page: ConsultationPage = {
      content: [
        {
          ...emptyConsultationClinicalFields,
          id: consultationId,
          patientId,
          consultationDate: '2026-03-24T13:30:00.123456Z',
          note: null,
          createdAt: '2026-03-25T09:12:31.235870Z',
          updatedAt: '2026-03-25T09:12:31.235870Z',
        },
      ],
      page: 0,
      size: 20,
      totalElements: 1,
      totalPages: 1,
    };
    request.flush(page);
    expect(await result).toEqual(page);
  });

  it('sends explicit pagination and keeps the server totals for an out-of-range page', async () => {
    const result = firstValueFrom(api.listConsultations(patientId, 3, 10));
    const request = http.expectOne(`${endpoint}?page=3&size=10`);
    expect(request.request.method).toBe('GET');
    const page: ConsultationPage = {
      content: [],
      page: 3,
      size: 10,
      totalElements: 11,
      totalPages: 2,
    };
    request.flush(page);
    expect(await result).toEqual(page);
  });

  it('posts an offset-aware encounter and an unchanged note by patient UUID', async () => {
    const body = {
      consultationDate: '2026-03-24T14:30:00+01:00',
      note: '  First line\nSecond line  ',
    };
    const result = firstValueFrom(api.createConsultation(patientId, body));
    const request = http.expectOne({ method: 'POST', url: endpoint });
    expect(request.request.body).toEqual(body);
    const saved: Consultation = {
      ...emptyConsultationClinicalFields,
      id: consultationId,
      patientId,
      consultationDate: '2026-03-24T13:30:00Z',
      note: 'First line\nSecond line',
      createdAt: '2026-03-25T09:12:31.235870Z',
      updatedAt: '2026-03-25T09:12:31.235870Z',
    };
    request.flush(saved, { status: 201, statusText: 'Created' });
    expect(await result).toEqual(saved);
  });

  it('omits an unspecified note and propagates the HTTP error', async () => {
    const body = { consultationDate: '2026-03-24T13:30:00+00:00' };
    const result = firstValueFrom(api.createConsultation(patientId, body));
    const request = http.expectOne({ method: 'POST', url: endpoint });
    expect(request.request.body).toEqual(body);
    const error = { code: 'ACCESS_DENIED' };
    request.flush(error, { status: 403, statusText: 'Forbidden' });
    await expect(result).rejects.toMatchObject({ status: 403, error });
  });

  it.each([
    ['only the date', { consultationDate: '2026-03-24T14:30:00+01:00' }, 'Existing note'],
    ['only the note', { note: '  Updated fictional note  ' }, 'Updated fictional note'],
    ['an explicit null note', { note: null }, null],
  ] as const)('patches %s and returns the persisted consultation', async (_case, body, note) => {
    const result = firstValueFrom(api.updateConsultation(patientId, consultationId, body));
    const request = http.expectOne({ method: 'PATCH', url: `${endpoint}/${consultationId}` });
    expect(request.request.body).toStrictEqual(body);
    const saved: Consultation = {
      ...emptyConsultationClinicalFields,
      id: consultationId,
      patientId,
      consultationDate: '2026-03-24T13:30:00Z',
      note,
      createdAt: '2026-03-25T09:12:31.235870Z',
      updatedAt: '2026-03-25T10:54:13.323799Z',
    };
    request.flush(saved);
    expect(await result).toEqual(saved);
  });

  it('forwards a zero vital and an explicit clinical clear without adding omitted fields', async () => {
    const body = { temperatureC: 0, diagnosis: null };
    const result = firstValueFrom(api.updateConsultation(patientId, consultationId, body));
    const request = http.expectOne({ method: 'PATCH', url: `${endpoint}/${consultationId}` });
    expect(request.request.body).toStrictEqual(body);
    request.flush({ ...body, id: consultationId });
    expect(await result).toMatchObject(body);
  });

  it('encodes both identifiers as path segments and propagates the PATCH error', async () => {
    const result = firstValueFrom(
      api.updateConsultation('patient/id', 'consultation?#', { note: null })
    );
    const request = http.expectOne({
      method: 'PATCH',
      url: '/api/patients/patient%2Fid/consultations/consultation%3F%23',
    });
    const error = { code: 'CONSULTATION_NOT_FOUND' };
    request.flush(error, { status: 404, statusText: 'Not Found' });
    await expect(result).rejects.toMatchObject({ status: 404, error });
  });
});
