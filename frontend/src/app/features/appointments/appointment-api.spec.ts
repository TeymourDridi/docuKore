import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AppointmentApi } from './appointment-api';
import { appointmentErrorKey, appointmentValidOffsets } from './appointment.model';

const endpoint = '/api/appointments';
const id = '11111111-1111-4111-8111-111111111111';
const context = {
  timeZone: 'Europe/Paris',
  today: '2026-10-25',
  canWrite: true,
  canInitializeTimeZone: true,
};

describe('AppointmentApi', () => {
  let api: AppointmentApi;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    api = TestBed.inject(AppointmentApi);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('reads context and sets only the explicit IANA time zone', () => {
    api.getContext().subscribe((value) => expect(value).toEqual(context));
    http.expectOne({ method: 'GET', url: `${endpoint}/context` }).flush(context);
    api.updateTimeZone('Europe/Paris').subscribe((value) => expect(value).toEqual(context));
    const request = http.expectOne({ method: 'PUT', url: `${endpoint}/time-zone` });
    expect(request.request.body).toEqual({ timeZone: 'Europe/Paris' });
    request.flush(context);
  });

  it('sends server pagination and the wall-calendar date verbatim', () => {
    api.listDay('2026-10-25', 2, 20).subscribe();
    const day = http.expectOne((request) => request.method === 'GET' && request.url === endpoint);
    expect(day.request.params.keys().sort()).toEqual(['date', 'page', 'size']);
    expect(day.request.params.get('date')).toBe('2026-10-25');
    expect(day.request.params.get('page')).toBe('2');
    expect(day.request.params.get('size')).toBe('20');
    day.flush({ content: [] });
    api.history(id, 1, 20).subscribe();
    const history = http.expectOne(
      (request) => request.method === 'GET' && request.url === `${endpoint}/${id}/history`
    );
    expect(history.request.params.get('page')).toBe('1');
    expect(history.request.params.get('size')).toBe('20');
    history.flush({ content: [] });
  });

  it('keeps start wall time and explicitly selected offset separate', () => {
    const payload = {
      patientId: id,
      localStart: '2026-10-25T02:30',
      utcOffset: '+01:00',
      durationMinutes: 30,
    };
    api.create(payload).subscribe();
    const request = http.expectOne({ method: 'POST', url: endpoint });
    expect(request.request.body).toEqual(payload);
    request.flush({ id }, { status: 201, statusText: 'Created' });
  });

  it('uses flat versioned PATCHes and retains an explicit clear', () => {
    api.get(id).subscribe();
    http.expectOne({ method: 'GET', url: `${endpoint}/${id}` }).flush({ id });
    api.update(id, { version: 2, reason: null }).subscribe();
    const edit = http.expectOne({ method: 'PATCH', url: `${endpoint}/${id}` });
    expect(edit.request.body).toEqual({ version: 2, reason: null });
    edit.flush({ id });
    api
      .updateStatus(id, {
        version: 3,
        status: 'CANCELLED',
        cancellationReason: 'Fictional cancellation',
      })
      .subscribe();
    const status = http.expectOne({ method: 'PATCH', url: `${endpoint}/${id}/status` });
    expect(status.request.body).toEqual({
      version: 3,
      status: 'CANCELLED',
      cancellationReason: 'Fictional cancellation',
    });
    status.flush({ id });
  });

  it.each([
    ['AGENDA_SETUP_REQUIRED', 'setupRequired'],
    ['AGENDA_TIME_ZONE_LOCKED', 'timeZoneLocked'],
    ['APPOINTMENT_CONFLICT', 'conflict'],
    ['APPOINTMENT_STALE', 'stale'],
    ['APPOINTMENT_TRANSITION_INVALID', 'transitionInvalid'],
    ['APPOINTMENT_TIME_AMBIGUOUS', 'ambiguous'],
    ['PATIENT_UNAVAILABLE', 'patientUnavailable'],
    ['APPOINTMENTS_UNAVAILABLE', 'unavailable'],
  ])('maps %s to a safe localized error without rendering response text', (code, key) => {
    expect(
      appointmentErrorKey(
        new HttpErrorResponse({
          status: 409,
          error: { code, message: 'Fictional private backend details' },
        })
      )
    ).toBe(`appointments.error.${key}`);
  });

  it('handles network failures and unrecognized payloads without exposing response content', () => {
    expect(
      appointmentErrorKey(new HttpErrorResponse({ status: 0, error: new ProgressEvent('error') }))
    ).toBe('appointments.error.network');
    expect(
      appointmentErrorKey(
        new HttpErrorResponse({ status: 500, error: 'Fictional private details' })
      )
    ).toBe('appointments.error.generic');
    expect(
      appointmentValidOffsets(
        new HttpErrorResponse({
          status: 409,
          error: {
            code: 'APPOINTMENT_TIME_AMBIGUOUS',
            validOffsets: ['<b>unsafe</b>', '+01:00', '+01:00', false],
          },
        })
      )
    ).toEqual(['+01:00']);
    expect(
      appointmentValidOffsets(
        new HttpErrorResponse({
          status: 409,
          error: { code: 'APPOINTMENT_CONFLICT', validOffsets: ['+01:00'] },
        })
      )
    ).toEqual([]);
  });

  it('exposes only valid offset choices from the ambiguous-time envelope', () => {
    api.create({ patientId: id, localStart: '2026-10-25T02:30', durationMinutes: 30 }).subscribe({
      error: (error: unknown) =>
        expect(appointmentValidOffsets(error)).toEqual(['+02:00', '+01:00']),
    });
    http
      .expectOne({ method: 'POST', url: endpoint })
      .flush(
        { code: 'APPOINTMENT_TIME_AMBIGUOUS', validOffsets: ['+02:00', '+01:00'] },
        { status: 409, statusText: 'Conflict' }
      );
  });
});
