import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { vi } from 'vitest';
import { LanguageService } from '../../i18n/language.service';
import { PatientListItem, PatientPage } from '../patients/patient.model';
import { supplyNativeDialogMethods } from '../patients/record-deletion-dialog/native-dialog.testing';
import { AppointmentDialog } from './appointment-dialog';
import { AppointmentDetail } from './appointment.model';

const patient: PatientListItem = {
  id: '11111111-1111-4111-8111-111111111111',
  patientNumber: 'P-000123',
  firstName: 'Fictional',
  familyName: 'Patient',
  phone: null,
  dateOfBirth: null,
  createdAt: '2026-01-01T00:00:00Z',
};
const otherPatient = {
  ...patient,
  id: '22222222-2222-4222-8222-222222222222',
  patientNumber: 'P-000124',
};
const appointment: AppointmentDetail = {
  id: '33333333-3333-4333-8333-333333333333',
  patient,
  startsAt: '2026-11-01T06:30:00Z',
  endsAt: '2026-11-01T07:00:00Z',
  localStart: '2026-11-01T01:30',
  utcOffset: '-05:00',
  durationMinutes: 30,
  status: 'SCHEDULED',
  version: 1,
  createdAt: '2026-01-01T00:00:00Z',
  updatedAt: '2026-01-01T00:00:00Z',
  timeZone: 'America/New_York',
  allowedNextStatuses: ['ARRIVED', 'CANCELLED'],
  reason: 'Original reason',
  notes: 'Original note',
  cancellationReason: null,
};
const endpoint = '/api/appointments';
const detailUrl = `${endpoint}/${appointment.id}`;

function page(content: readonly PatientListItem[], current = 0, totalPages = 1): PatientPage {
  return { content, page: current, size: 10, totalElements: totalPages * 10, totalPages };
}

describe('AppointmentDialog', () => {
  let fixture: ComponentFixture<AppointmentDialog>;
  let http: HttpTestingController;
  let trigger: HTMLButtonElement;
  const account = signal({ id: 'fictional-account-one' });

  beforeEach(() => {
    supplyNativeDialogMethods();
    account.set({ id: 'fictional-account-one' });
    TestBed.configureTestingModule({
      imports: [AppointmentDialog],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AuthService, useValue: { account } },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    TestBed.inject(LanguageService).select('en');
    trigger = document.createElement('button');
    document.body.append(trigger);
    trigger.focus();
  });

  afterEach(() => {
    http.verify();
    fixture?.destroy();
    trigger.remove();
    TestBed.inject(LanguageService).select('fr');
    vi.useRealTimers();
  });

  function open(detail: AppointmentDetail | null = null): void {
    fixture = TestBed.createComponent(AppointmentDialog);
    fixture.componentRef.setInput('date', '2026-11-01');
    fixture.componentRef.setInput('timeZone', 'America/New_York');
    fixture.componentRef.setInput('appointment', detail);
    fixture.detectChanges();
  }

  function openPreselected(): void {
    fixture = TestBed.createComponent(AppointmentDialog);
    fixture.componentRef.setInput('date', '2026-11-01');
    fixture.componentRef.setInput('timeZone', 'America/New_York');
    fixture.componentRef.setInput('initialPatient', patient);
    fixture.detectChanges();
  }

  it('preselects only the resolved identity, clears it on Change patient and never chooses the first result', () => {
    openPreselected();
    expect(fixture.nativeElement.textContent).toContain(patient.patientNumber);
    http.expectNone((request) => request.url === '/api/patients');
    button('Change patient').click();
    fixture.detectChanges();
    http.expectOne((request) => request.url === '/api/patients').flush(page([otherPatient]));
    fixture.detectChanges();
    setInput('input[type="time"]', '10:00');
    submit();
    http.expectNone({ method: 'POST', url: endpoint });
    expect(fixture.nativeElement.querySelector('.selected-patient')).toBeNull();
  });

  it('discards an unavailable preselection before permitting another submission', () => {
    openPreselected();
    setInput('input[type="time"]', '10:00');
    submit();
    http
      .expectOne({ method: 'POST', url: endpoint })
      .flush({ code: 'PATIENT_UNAVAILABLE' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain(
      TestBed.inject(LanguageService).text('appointments.error.patientUnavailable')
    );
    submit();
    http.expectNone({ method: 'POST', url: endpoint });
  });

  it('replaces a preselection with a different resolved patient and drops the previous draft', () => {
    openPreselected();
    setInput('input[type="time"]', '10:00');
    fixture.componentRef.setInput('initialPatient', otherPatient);
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain(otherPatient.patientNumber);
    expect(element<HTMLInputElement>('input[type="time"]').value).toBe('');
    setInput('input[type="time"]', '11:00');
    submit();
    const request = http.expectOne({ method: 'POST', url: endpoint });
    expect(request.request.body.patientId).toBe(otherPatient.id);
    request.flush({ ...appointment, patient: otherPatient });
  });

  function element<T extends Element>(selector: string): T {
    const dialogHost: HTMLElement = fixture.nativeElement;
    const match = dialogHost.querySelector<T>(selector);
    if (!match) throw new Error(`Missing dialog element ${selector}`);
    return match;
  }

  function button(label: string): HTMLButtonElement {
    const dialogHost: HTMLElement = fixture.nativeElement;
    const match = Array.from(dialogHost.querySelectorAll('button')).find((candidate) =>
      candidate.textContent?.trim().startsWith(label)
    );
    if (!match) throw new Error(`Missing dialog button ${label}`);
    return match;
  }

  function setInput(selector: string, value: string): void {
    const control = element<HTMLInputElement | HTMLTextAreaElement>(selector);
    control.value = value;
    control.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function submit(): void {
    element('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    fixture.detectChanges();
  }

  function searchRequest(search: string | null, pageIndex = '0') {
    return http.expectOne(
      (req) =>
        req.method === 'GET' &&
        req.url === '/api/patients' &&
        req.params.get('page') === pageIndex &&
        req.params.get('search') === search
    );
  }

  function selectPatient(): void {
    searchRequest(null).flush(page([patient]));
    fixture.detectChanges();
    button('Fictional Patient').click();
    fixture.detectChanges();
  }

  it('preserves edit fields on timezone change and requires latest-version and wall-time review', () => {
    open(appointment);
    setInput('#appointment-time', '02:15');
    setInput('#appointment-notes', 'Fictional retained edit');
    fixture.componentRef.setInput('timeZone', 'Europe/Paris');
    fixture.detectChanges();
    expect(element<HTMLInputElement>('#appointment-time').value).toBe('02:15');
    expect(element<HTMLTextAreaElement>('#appointment-notes').value).toBe(
      'Fictional retained edit'
    );
    submit();
    http.expectNone((request) => request.method !== 'GET');
    button('Load latest appointment').click();
    const latest = {
      ...appointment,
      timeZone: 'Europe/Paris',
      localStart: '2026-11-01T07:30',
      utcOffset: '+01:00',
      version: 2,
    };
    http.expectOne(detailUrl).flush(latest);
    fixture.detectChanges();
    button('Keep my edits').click();
    fixture.detectChanges();
    submit();
    http.expectNone((request) => request.method !== 'GET');
    button('Use reviewed date and time').click();
    fixture.detectChanges();
    http.expectNone((request) => request.method !== 'GET');
    submit();
    const write = http.expectOne({ method: 'PATCH', url: detailUrl });
    expect(write.request.body).toEqual({
      version: 2,
      localStart: '2026-11-01T02:15',
      utcOffset: null,
      notes: 'Fictional retained edit',
    });
    write.flush({ ...latest, localStart: '2026-11-01T02:15', notes: 'Fictional retained edit' });
  });

  it('requires explicit selection and immediately cancels the prior search on typing or page changes', async () => {
    vi.useFakeTimers();
    open();
    const first = searchRequest(null);
    setInput('input[type="time"]', '11:00');
    submit();
    http.expectNone(endpoint);

    setInput('input[type="search"]', 'Ann');
    expect(first.cancelled).toBe(true);
    http.expectNone((req) => req.url === '/api/patients');
    await vi.advanceTimersByTimeAsync(300);
    searchRequest('Ann').flush(page([patient, otherPatient], 0, 2));
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('P-000123');
    expect(element('dialog').textContent).toContain('P-000124');
    expect(element('dialog').textContent).toContain('Not provided');

    const obsolete = button('Fictional Patient');
    button('Next page').click();
    const laterPage = searchRequest('Ann', '1');
    // The disconnected row cannot select a patient while the new page is pending.
    obsolete.click();
    submit();
    http.expectNone(endpoint);
    expect(element('dialog').textContent).not.toContain('P-000123');

    setInput('input[type="search"]', 'Ana');
    expect(laterPage.cancelled).toBe(true);
    await vi.advanceTimersByTimeAsync(300);
    searchRequest('Ana').flush(page([]));
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('No matching patients');
  });

  it('keeps the draft on invalid local time, requires a backend-provided offset, and suppresses duplicate writes', () => {
    open();
    selectPatient();
    setInput('input[type="time"]', '01:30');
    setInput('textarea', 'Keep this note');
    const saved = vi.fn();
    fixture.componentInstance.saved.subscribe(saved);

    submit();
    const firstWrite = http.expectOne({ method: 'POST', url: endpoint });
    expect(firstWrite.request.body).toMatchObject({
      patientId: patient.id,
      localStart: '2026-11-01T01:30',
      durationMinutes: 30,
      notes: 'Keep this note',
    });
    expect(firstWrite.request.body.utcOffset ?? null).toBeNull();
    firstWrite.flush({ code: 'INVALID_INPUT' }, { status: 400, statusText: 'Bad Request' });
    fixture.detectChanges();
    expect(element('[role="alert"]').textContent?.trim()).toBeTruthy();
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('Keep this note');

    submit();
    http
      .expectOne({ method: 'POST', url: endpoint })
      .flush(
        { code: 'APPOINTMENT_TIME_AMBIGUOUS', validOffsets: ['-04:00', '-05:00'] },
        { status: 409, statusText: 'Conflict' }
      );
    fixture.detectChanges();
    submit();
    http.expectNone(endpoint);
    const offsets = element<HTMLSelectElement>('select');
    expect(
      Array.from(offsets.options)
        .slice(1)
        .map((option) => option.value)
    ).toEqual(['-04:00', '-05:00']);
    offsets.value = '-05:00';
    offsets.dispatchEvent(new Event('change', { bubbles: true }));
    submit();
    submit();
    const confirmed = http.expectOne({ method: 'POST', url: endpoint });
    expect(confirmed.request.body).toMatchObject({ utcOffset: '-05:00', notes: 'Keep this note' });
    confirmed.flush(appointment);
    fixture.detectChanges();
    expect(saved).toHaveBeenCalledExactlyOnceWith(appointment);
    expect(element<HTMLDialogElement>('dialog').open).toBe(false);
    expect(document.activeElement).toBe(trigger);
  });

  it('uses the backend local time and reviews the current version before writing only intended changes', () => {
    open(appointment);
    expect(element<HTMLInputElement>('input[type="time"]').value).toBe('01:30');
    http.expectNone((req) => req.url === '/api/patients');
    setInput('textarea', 'My changed note');
    submit();
    const old = http.expectOne({ method: 'PATCH', url: detailUrl });
    expect(old.request.body).toEqual({ version: 1, notes: 'My changed note' });
    old.flush({ code: 'APPOINTMENT_STALE' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    submit();
    http.expectNone(detailUrl);

    button('Load latest appointment').click();
    http.expectOne({ method: 'GET', url: detailUrl }).flush({
      ...appointment,
      version: 2,
      reason: 'Changed on server',
    });
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('Changed on server');
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('My changed note');
    submit();
    http.expectNone(detailUrl);

    button('Keep my edits').click();
    fixture.detectChanges();
    http.expectNone(detailUrl);
    submit();
    const reviewed = http.expectOne({ method: 'PATCH', url: detailUrl });
    expect(reviewed.request.body).toEqual({ version: 2, notes: 'My changed note' });
    reviewed.flush({ ...appointment, version: 3, notes: 'My changed note' });
  });

  it('requires a different interval after an overlap and requests a parent refresh without discarding the draft', () => {
    open();
    selectPatient();
    setInput('input[type="time"]', '10:00');
    setInput('textarea', 'Still here');
    const refresh = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refresh);
    submit();
    http
      .expectOne({ method: 'POST', url: endpoint })
      .flush({ code: 'APPOINTMENT_CONFLICT' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    expect(refresh).toHaveBeenCalledOnce();
    submit();
    http.expectNone(endpoint);
    setInput('input[type="time"]', '11:00');
    submit();
    const adjusted = http.expectOne({ method: 'POST', url: endpoint });
    expect(adjusted.request.body).toMatchObject({
      localStart: '2026-11-01T11:00',
      notes: 'Still here',
    });
    adjusted.flush(appointment);
  });

  it('requests permission refresh on 403, blocks writes without current permission and keeps the dialog open', () => {
    open(appointment);
    const refresh = vi.fn();
    const saved = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refresh);
    fixture.componentInstance.saved.subscribe(saved);
    setInput('textarea', 'Unsaved note');
    submit();
    http
      .expectOne({ method: 'PATCH', url: detailUrl })
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    fixture.componentRef.setInput('canWrite', false);
    fixture.detectChanges();
    submit();
    http.expectNone(detailUrl);
    expect(refresh).toHaveBeenCalledOnce();
    expect(saved).not.toHaveBeenCalled();
    expect(element<HTMLDialogElement>('dialog').open).toBe(true);
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('Unsaved note');
    fixture.componentRef.setInput('canWrite', true);
    fixture.detectChanges();
    submit();
    const permitted = http.expectOne({ method: 'PATCH', url: detailUrl });
    expect(permitted.request.body).toEqual({ version: 1, notes: 'Unsaved note' });
    permitted.flush({ ...appointment, version: 2, notes: 'Unsaved note' });
  });

  it('disregards a save response from the previous day even before change detection', () => {
    open(appointment);
    const saved = vi.fn();
    fixture.componentInstance.saved.subscribe(saved);
    setInput('textarea', 'Old draft');
    submit();
    const inFlight = http.expectOne({ method: 'PATCH', url: detailUrl });
    fixture.componentRef.setInput('date', '2026-11-02');
    inFlight.flush({ ...appointment, version: 2 });
    fixture.detectChanges();
    expect(saved).not.toHaveBeenCalled();
  });

  it('ignores a write after the signed-in identity changes before rendering', () => {
    open(appointment);
    const saved = vi.fn();
    fixture.componentInstance.saved.subscribe(saved);
    setInput('textarea', 'Old identity draft');
    submit();
    const old = http.expectOne({ method: 'PATCH', url: detailUrl });
    account.set({ id: 'fictional-account-two' });
    old.flush({ ...appointment, version: 2 });
    fixture.detectChanges();
    expect(saved).not.toHaveBeenCalled();
    expect(element<HTMLDialogElement>('dialog').open).toBe(false);
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('');
  });

  it('cancels the old patient request when the day changes without showing its rows', () => {
    open();
    const old = searchRequest(null);
    fixture.componentRef.setInput('date', '2026-11-02');
    fixture.detectChanges();
    expect(old.cancelled).toBe(true);
    searchRequest(null).flush(page([otherPatient]));
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('P-000124');
    expect(element('dialog').textContent).not.toContain('P-000123');
  });

  it('retains the query and exact failed page when retrying patient search', async () => {
    vi.useFakeTimers();
    open();
    searchRequest(null).flush(page([patient]));
    setInput('input[type="search"]', 'Fictional');
    await vi.advanceTimersByTimeAsync(300);
    searchRequest('Fictional').flush(page([patient], 0, 3));
    fixture.detectChanges();
    button('Next page').click();
    searchRequest('Fictional', '1').flush({}, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('Patient search failed');
    button(TestBed.inject(LanguageService).text('retry')).click();
    const retried = searchRequest('Fictional', '1');
    expect(retried.request.params.get('size')).toBe('10');
    retried.flush(page([otherPatient], 1, 3));
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('P-000124');
    expect(element<HTMLInputElement>('input[type="search"]').value).toBe('Fictional');
  });

  it('does not let stale review reopen a terminal appointment', () => {
    open(appointment);
    setInput('textarea', 'My draft');
    submit();
    http
      .expectOne({ method: 'PATCH', url: detailUrl })
      .flush({ code: 'APPOINTMENT_TRANSITION_INVALID' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    button('Load latest appointment').click();
    http.expectOne({ method: 'GET', url: detailUrl }).flush({
      ...appointment,
      version: 2,
      status: 'COMPLETED',
      allowedNextStatuses: [],
    });
    fixture.detectChanges();
    expect(element('dialog').textContent).toContain('can no longer be edited');
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('My draft');
    submit();
    http.expectNone(detailUrl);
  });

  it('requires a new backend offset choice when the local time is changed', () => {
    open();
    selectPatient();
    setInput('input[type="time"]', '01:30');
    submit();
    http
      .expectOne({ method: 'POST', url: endpoint })
      .flush(
        { code: 'APPOINTMENT_TIME_AMBIGUOUS', validOffsets: ['-04:00', '-05:00'] },
        { status: 409, statusText: 'Conflict' }
      );
    fixture.detectChanges();
    const choice = element<HTMLSelectElement>('select');
    choice.value = '-05:00';
    choice.dispatchEvent(new Event('change', { bubbles: true }));
    setInput('input[type="time"]', '04:00');
    submit();
    const updated = http.expectOne({ method: 'POST', url: endpoint });
    expect(updated.request.body).toMatchObject({ localStart: '2026-11-01T04:00', utcOffset: null });
    updated.flush(appointment);
  });

  it('sets the typed duration through accessible 15, 30, 45 and 60 minute presets', () => {
    open();
    searchRequest(null).flush(page([]));
    const presets = Array.from(
      (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLButtonElement>('[data-duration]')
    );
    expect(presets.map((candidate) => candidate.dataset['duration'])).toEqual([
      '15',
      '30',
      '45',
      '60',
    ]);
    for (const preset of presets) {
      preset.click();
      fixture.detectChanges();
      expect(element<HTMLInputElement>('#appointment-duration').value).toBe(
        preset.dataset['duration']
      );
    }
    expect(
      element<HTMLInputElement>('#appointment-duration').getAttribute('aria-describedby')
    ).toBeNull();
  });

  it('announces reason and note length validation separately from date and duration errors', () => {
    open();
    searchRequest(null).flush(page([]));
    setInput('#appointment-reason', 'r'.repeat(256));
    setInput('#appointment-notes', 'n'.repeat(2001));
    submit();
    expect(element('#appointment-reason-error').textContent).toContain('255');
    expect(element('#appointment-notes-error').textContent).toContain('2,000');
    expect(element('#appointment-reason').getAttribute('aria-describedby')).toBe(
      'appointment-reason-error'
    );
    expect(element('#appointment-notes').getAttribute('aria-describedby')).toBe(
      'appointment-notes-error'
    );
  });

  it('keeps entered text on a recoverable failure and can retry manually', () => {
    open(appointment);
    setInput('textarea', '<b>Plain text draft</b>');
    submit();
    http
      .expectOne({ method: 'PATCH', url: detailUrl })
      .flush({ code: 'APPOINTMENTS_UNAVAILABLE' }, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('<b>Plain text draft</b>');
    expect(element('dialog').querySelector('b')).toBeNull();
    submit();
    const retry = http.expectOne({ method: 'PATCH', url: detailUrl });
    expect(retry.request.body).toEqual({ version: 1, notes: '<b>Plain text draft</b>' });
    retry.flush({ ...appointment, version: 2, notes: '<b>Plain text draft</b>' });
  });

  it('refreshes permissions after patient search 403 and blocks writes until canWrite is refreshed', () => {
    open();
    const refresh = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refresh);
    setInput('textarea', 'Preserved search draft');
    searchRequest(null).flush({}, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(refresh).toHaveBeenCalledOnce();
    button(TestBed.inject(LanguageService).text('retry')).click();
    selectPatient();
    setInput('input[type="time"]', '10:00');
    submit();
    http.expectNone(endpoint);
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('Preserved search draft');
    fixture.componentRef.setInput('canWrite', false);
    fixture.detectChanges();
    fixture.componentRef.setInput('canWrite', true);
    fixture.detectChanges();
    submit();
    const write = http.expectOne({ method: 'POST', url: endpoint });
    expect(write.request.body.notes).toBe('Preserved search draft');
    write.flush(appointment);
  });

  it('refreshes permissions after latest GET 403 and preserves the stale draft for explicit review', () => {
    open(appointment);
    const refresh = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refresh);
    setInput('textarea', 'Preserved stale draft');
    submit();
    http
      .expectOne({ method: 'PATCH', url: detailUrl })
      .flush({ code: 'APPOINTMENT_STALE' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    button('Load latest appointment').click();
    http
      .expectOne({ method: 'GET', url: detailUrl })
      .flush({}, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(refresh).toHaveBeenCalledOnce();
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('Preserved stale draft');
    button('Load latest appointment').click();
    http.expectOne({ method: 'GET', url: detailUrl }).flush({ ...appointment, version: 2 });
    fixture.detectChanges();
    button('Keep my edits').click();
    submit();
    http.expectNone(detailUrl);
    fixture.componentRef.setInput('canWrite', false);
    fixture.detectChanges();
    fixture.componentRef.setInput('canWrite', true);
    fixture.detectChanges();
    submit();
    const write = http.expectOne({ method: 'PATCH', url: detailUrl });
    expect(write.request.body).toEqual({ version: 2, notes: 'Preserved stale draft' });
    write.flush({ ...appointment, version: 3 });
  });

  it('rejects stale review in a different backend timezone and requests context refresh without rebasing', () => {
    open(appointment);
    const refresh = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refresh);
    setInput('textarea', 'Old-zone draft');
    submit();
    http
      .expectOne({ method: 'PATCH', url: detailUrl })
      .flush({ code: 'APPOINTMENT_STALE' }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    button('Load latest appointment').click();
    http.expectOne({ method: 'GET', url: detailUrl }).flush({
      ...appointment,
      version: 2,
      timeZone: 'Europe/Paris',
      localStart: '2026-11-01T07:30',
      utcOffset: '+01:00',
    });
    fixture.detectChanges();
    expect(refresh).toHaveBeenCalledOnce();
    expect(element<HTMLInputElement>('input[type="time"]').value).toBe('01:30');
    expect(element<HTMLTextAreaElement>('textarea').value).toBe('Old-zone draft');
    const host: HTMLElement = fixture.nativeElement;
    expect(
      Array.from(host.querySelectorAll('button')).some((candidate) =>
        candidate.textContent?.includes('Keep my edits')
      )
    ).toBe(false);
    fixture.componentRef.setInput('canWrite', false);
    fixture.detectChanges();
    fixture.componentRef.setInput('canWrite', true);
    fixture.detectChanges();
    submit();
    http.expectNone(detailUrl);
  });

  it('uses native Escape dismissal and restores focus in RTL without saving', () => {
    TestBed.inject(LanguageService).select('ar');
    open(appointment);
    const closed = vi.fn();
    fixture.componentInstance.closed.subscribe(closed);
    const dialog = element<HTMLDialogElement>('dialog');
    expect(dialog.open).toBe(true);
    expect(document.documentElement.dir).toBe('rtl');
    expect(document.activeElement).toBe(element('input[type="date"]'));
    const cancel = new Event('cancel', { cancelable: true });
    dialog.dispatchEvent(cancel);
    expect(cancel.defaultPrevented).toBe(true);
    expect(dialog.open).toBe(false);
    expect(closed).toHaveBeenCalledOnce();
    expect(document.activeElement).toBe(trigger);
    http.expectNone(detailUrl);
  });
});
