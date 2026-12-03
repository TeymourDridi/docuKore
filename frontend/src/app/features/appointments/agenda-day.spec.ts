import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter, Router } from '@angular/router';
import { AuthService } from '../../auth/auth.service';
import { RouterTestingHarness } from '@angular/router/testing';
import { LanguageService } from '../../i18n/language.service';
import { supplyNativeDialogMethods } from '../patients/record-deletion-dialog/native-dialog.testing';
import { AgendaDay } from './agenda-day';
import { AppointmentDetail } from './appointment.model';

const endpoint = '/api/appointments';
const date = '2026-12-02';
const context = {
  timeZone: 'Europe/Paris',
  today: date,
  canWrite: true,
  canInitializeTimeZone: false,
};
const booking: AppointmentDetail = {
  id: '11111111-1111-4111-8111-111111111111',
  patient: {
    id: '22222222-2222-4222-8222-222222222222',
    patientNumber: 'P-000012',
    firstName: 'Fictional',
    familyName: 'Patient',
    phone: null,
  },
  startsAt: '2026-12-02T09:00:00Z',
  endsAt: '2026-12-02T09:30:00Z',
  localStart: `${date}T10:00`,
  utcOffset: '+01:00',
  durationMinutes: 30,
  status: 'SCHEDULED',
  version: 2,
  createdAt: '2026-12-01T09:00:00Z',
  updatedAt: '2026-12-01T09:00:00Z',
  timeZone: context.timeZone,
  allowedNextStatuses: ['ARRIVED', 'CANCELLED'],
  reason: '<strong>Fictional reason</strong>',
  notes: null,
  cancellationReason: null,
};

describe('AgendaDay', () => {
  let harness: RouterTestingHarness;
  let http: HttpTestingController;
  let i18n: LanguageService;
  beforeEach(async () => {
    supplyNativeDialogMethods();
    TestBed.configureTestingModule({
      providers: [
        provideRouter([{ path: 'workspace/appointments', component: AgendaDay }]),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    i18n = TestBed.inject(LanguageService);
    i18n.select('en');
    http = TestBed.inject(HttpTestingController);
    harness = await RouterTestingHarness.create();
  });
  afterEach(() => {
    http.verify();
    i18n.select('fr');
  });

  const view = () => harness.routeNativeElement!;
  const text = () => view().textContent ?? '';
  const button = (label: string) => {
    const element = [...view().querySelectorAll('button')].find(
      ({ textContent }) => textContent?.trim() === label
    );
    if (!element) throw new Error(`Missing button: ${label}`);
    return element;
  };
  const click = (label: string) => {
    button(label).click();
    harness.detectChanges();
  };
  const day = (dayDate = date, page = 0) =>
    http.expectOne(
      (request) =>
        request.method === 'GET' &&
        request.url === endpoint &&
        request.params.get('date') === dayDate &&
        request.params.get('page') === String(page)
    );
  const page = (
    pageIndex = 0,
    totalPages = 1,
    content: readonly AppointmentDetail[] = [booking],
    selectedDate = date
  ) => ({
    page: pageIndex,
    size: 20,
    totalPages,
    totalElements: content.length,
    content,
    date: selectedDate,
    timeZone: context.timeZone,
    dayStart: '2026-12-01T23:00:00Z',
    dayEnd: '2026-12-02T23:00:00Z',
  });

  async function load(query = '', canWrite = true): Promise<void> {
    await harness.navigateByUrl(`/workspace/appointments${query}`, AgendaDay);
    http.expectOne(`${endpoint}/context`).flush({ ...context, canWrite });
    harness.detectChanges();
  }

  function showDetails(): void {
    click(i18n.text('appointments.day.details'));
    http.expectOne(`${endpoint}/${booking.id}`).flush(booking);
    harness.detectChanges();
    http
      .expectOne((request) => request.url === `${endpoint}/${booking.id}/history`)
      .flush({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
    harness.detectChanges();
  }

  const patientUrl = `/api/patients/${booking.patient.id}`;
  const resolvedPatient = {
    ...booking.patient,
    dateOfBirth: '1980-01-01',
    createdAt: booking.createdAt,
    initialNote: 'PRIVATE CLINICAL NOTE',
  };

  it('resolves a direct selection through the patient API and requires normal review before saving', async () => {
    await load(`?patientId=${booking.patient.id}`);
    day().flush(page(0, 0, []));
    http.expectOne(patientUrl).flush(resolvedPatient);
    harness.detectChanges();
    const dialog = view().querySelector('app-appointment-dialog')!;
    expect(dialog.textContent).toContain(booking.patient.patientNumber);
    expect(dialog.textContent).toContain('Fictional Patient');
    expect(dialog.textContent).not.toContain('PRIVATE CLINICAL NOTE');
    expect(dialog.querySelector<HTMLInputElement>('input[type=time]')?.value).toBe('');
    http.expectNone({ method: 'POST', url: endpoint });
    http.expectNone((request) => request.url === '/api/patients');
    click(i18n.text('patientCancel'));
    await harness.fixture.whenStable();
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    expect(TestBed.inject(Router).url).toBe('/workspace/appointments');
    expect(
      view().querySelector(`a[href="/workspace/patients/${booking.patient.id}"]`)
    ).not.toBeNull();
    http.expectNone({ method: 'POST', url: endpoint });
  });

  it.each(['', 'not-a-uuid'])(
    'rejects invalid patientId %s without lookup or an editor',
    async (id) => {
      await load(`?patientId=${id}`);
      day().flush(page(0, 0, []));
      harness.detectChanges();
      expect(view().querySelector('[role=alert]')?.textContent).toContain(
        i18n.text('appointments.error.patientUnavailable')
      );
      expect(view().querySelector('app-appointment-dialog')).toBeNull();
      http.expectNone((request) => request.url.startsWith('/api/patients'));
    }
  );

  it.each([404, 409])(
    'handles missing, foreign or unavailable patients safely (%s)',
    async (status) => {
      await load(`?patientId=${booking.patient.id}`);
      day().flush(page(0, 0, []));
      http.expectOne(patientUrl).flush(
        {
          code: status === 409 ? 'PATIENT_UNAVAILABLE' : 'PATIENT_NOT_FOUND',
          message: 'PRIVATE',
        },
        { status, statusText: 'Unavailable' }
      );
      harness.detectChanges();
      expect(text()).toContain(i18n.text('appointments.error.patientUnavailable'));
      expect(text()).not.toContain('PRIVATE');
      expect(view().querySelector('app-appointment-dialog')).toBeNull();
    }
  );

  it('does not resolve or open a selection for READ-only access', async () => {
    await load(`?patientId=${booking.patient.id}`, false);
    day().flush(page(0, 0, []));
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    expect(text()).toContain(i18n.text('appointments.day.readOnly'));
    http.expectNone(patientUrl);
  });

  it('keeps the selection request while context and timezone setup are pending', async () => {
    const component = await harness.navigateByUrl(
      `/workspace/appointments?patientId=${booking.patient.id}`,
      AgendaDay
    );
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    http.expectNone(patientUrl);
    http
      .expectOne(`${endpoint}/context`)
      .flush({ ...context, timeZone: null, today: null, canInitializeTimeZone: true });
    harness.detectChanges();
    http.expectNone(patientUrl);
    (component as unknown as { applyContext: (value: typeof context) => void }).applyContext(
      context
    );
    harness.detectChanges();
    day().flush(page(0, 0, []));
    http.expectOne(patientUrl).flush(resolvedPatient);
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')?.textContent).toContain(
      booking.patient.patientNumber
    );
    http.expectNone({ method: 'POST', url: endpoint });
  });

  it('retries network failure without silently picking a different patient', async () => {
    await load(`?patientId=${booking.patient.id}`);
    day().flush(page(0, 0, []));
    http.expectOne(patientUrl).error(new ProgressEvent('error'));
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    click(i18n.text('retry'));
    http.expectOne(patientUrl).flush(resolvedPatient);
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')?.textContent).toContain(
      booking.patient.patientNumber
    );
  });

  it('cancels obsolete patient lookups when the route changes or the selection is removed', async () => {
    await load(`?patientId=${booking.patient.id}`);
    day().flush(page(0, 0, []));
    const obsolete = http.expectOne(patientUrl);
    const other = '44444444-4444-4444-8444-444444444444';
    await harness.navigateByUrl(`/workspace/appointments?patientId=${other}`, AgendaDay);
    expect(obsolete.cancelled).toBe(true);
    const current = http.expectOne(`/api/patients/${other}`);
    await harness.navigateByUrl('/workspace/appointments', AgendaDay);
    expect(current.cancelled).toBe(true);
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
  });

  it('clears loaded preselection and its query on account change without reopening it', async () => {
    await load(`?patientId=${booking.patient.id}`);
    day().flush(page(0, 0, []));
    http.expectOne(patientUrl).flush(resolvedPatient);
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')).not.toBeNull();
    TestBed.inject(AuthService).load().subscribe();
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/me').flush({
      id: 'fictional-new-account',
      username: 'fictional',
      fullName: 'Fictional',
      email: null,
    });
    http.expectOne('/api/auth/setup').flush({ available: false, deploymentMode: 'LOCAL' });
    harness.detectChanges();
    http.expectOne(`${endpoint}/context`).flush(context);
    await harness.fixture.whenStable();
    day().flush(page(0, 0, []));
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    expect(text()).not.toContain(booking.patient.patientNumber);
    expect(TestBed.inject(Router).url).not.toContain('patientId');
    http.expectNone(patientUrl);
  });

  it('waits for confirmed creation, removes the selection query, and reloads the authoritative agenda', async () => {
    await load(`?date=${date}&patientId=${booking.patient.id}`);
    day().flush(page(0, 0, []));
    http.expectOne(patientUrl).flush(resolvedPatient);
    harness.detectChanges();
    const time = view().querySelector<HTMLInputElement>('input[type=time]')!;
    time.value = '10:00';
    time.dispatchEvent(new Event('input', { bubbles: true }));
    view()
      .querySelector('app-appointment-dialog form')!
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    harness.detectChanges();
    const write = http.expectOne({ method: 'POST', url: endpoint });
    expect(write.request.body).toEqual({
      patientId: booking.patient.id,
      localStart: `${date}T10:00`,
      durationMinutes: 30,
      utcOffset: null,
      reason: null,
      notes: null,
    });
    expect(text()).not.toContain(i18n.text('appointments.day.saved'));
    write.flush(booking);
    await harness.fixture.whenStable();
    day().flush(page());
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    expect(text()).toContain(booking.patient.patientNumber);
    expect(TestBed.inject(Router).url).toBe(`/workspace/appointments?date=${date}`);
    await harness.navigateByUrl(`/workspace/appointments?date=${date}`, AgendaDay);
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
  });

  it('removes patientId when a confirmed booking navigates to its different local date', async () => {
    await load(`?date=${date}&patientId=${booking.patient.id}`);
    day().flush(page(0, 0, []));
    http.expectOne(patientUrl).flush(resolvedPatient);
    harness.detectChanges();
    const time = view().querySelector<HTMLInputElement>('input[type=time]')!;
    time.value = '10:00';
    time.dispatchEvent(new Event('input', { bubbles: true }));
    view()
      .querySelector('app-appointment-dialog form')!
      .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    const write = http.expectOne({ method: 'POST', url: endpoint });
    write.flush({ ...booking, localStart: '2026-12-03T10:00' });
    await harness.fixture.whenStable();
    day('2026-12-03').flush(page(0, 0, [], '2026-12-03'));
    harness.detectChanges();
    expect(TestBed.inject(Router).url).toBe('/workspace/appointments?date=2026-12-03');
    expect(view().querySelector('app-appointment-dialog')).toBeNull();
    expect(view().textContent).not.toContain(i18n.text('appointments.patient.loading'));
    expect(view().textContent).not.toContain('PRIVATE CLINICAL NOTE');
    http.expectNone(patientUrl);
  });

  it('uses the requested date and cancels obsolete day requests when navigating back to Today', async () => {
    await load('?date=2026-12-01');
    const obsolete = day('2026-12-01');
    click(i18n.text('appointments.day.today'));
    http.expectOne(`${endpoint}/context`).flush(context);
    await harness.fixture.whenStable();
    expect(obsolete.cancelled).toBe(true);
    day().flush(page());
    harness.detectChanges();
    expect(
      view().querySelector('input[type=date]')?.getAttribute('value') ??
        (view().querySelector('input[type=date]') as HTMLInputElement).value
    ).toBe(date);
    expect(text()).toContain('10:00');
    expect(text()).toContain('P-000012');
  });

  it('restores the selected date when the native date picker is cleared', async () => {
    await load();
    day().flush(page(0, 0, []));
    harness.detectChanges();
    const input = view().querySelector<HTMLInputElement>('input[type=date]')!;
    input.value = '';
    input.dispatchEvent(new Event('change', { bubbles: true }));
    harness.detectChanges();
    expect(input.value).toBe(date);
  });

  it('uses server page counts and resets pagination when switching days', async () => {
    await load();
    day().flush(page(0, 2));
    harness.detectChanges();
    click(i18n.text('patientNextPage'));
    day(date, 1).flush(page(1, 2, [{ ...booking, status: 'CANCELLED' }]));
    harness.detectChanges();
    expect(button(i18n.text('patientNextPage')).disabled).toBe(true);
    expect(text()).toContain(i18n.text('appointments.status.CANCELLED'));
    click(i18n.text('appointments.day.nextDay'));
    await harness.fixture.whenStable();
    day('2026-12-03').flush(page(0, 0, [], '2026-12-03'));
    harness.detectChanges();
    expect(text()).toContain(i18n.text('appointments.day.empty'));
  });

  it('shows loading, handles the read error and retries the same day', async () => {
    await load();
    expect(text()).toContain(i18n.text('appointments.day.loading'));
    day().flush({ code: 'APPOINTMENTS_UNAVAILABLE' }, { status: 503, statusText: 'Unavailable' });
    harness.detectChanges();
    expect(view().querySelector('[role=alert]')?.textContent).toContain(
      i18n.text('appointments.error.unavailable')
    );
    click(i18n.text('retry'));
    day().flush(page(0, 0, []));
    harness.detectChanges();
    expect(text()).toContain(i18n.text('appointments.day.empty'));
  });

  it('keeps details read-only, renders text safely, and restores focus when dismissed', async () => {
    await load('', false);
    day().flush(page());
    harness.detectChanges();
    const trigger = button(i18n.text('appointments.day.details'));
    trigger.focus();
    showDetails();
    const dialog = view().querySelector('dialog')!;
    expect(dialog.open).toBe(true);
    expect(dialog.contains(document.activeElement)).toBe(true);
    expect(dialog.textContent).toContain('<strong>Fictional reason</strong>');
    expect(dialog.querySelector('strong[data-note]')).toBeNull();
    expect(dialog.textContent).not.toContain(i18n.text('appointments.action.ARRIVED'));
    expect(
      dialog.querySelector(`a[href="/workspace/patients/${booking.patient.id}"]`)
    ).not.toBeNull();
    dialog.dispatchEvent(new Event('cancel', { cancelable: true }));
    harness.detectChanges();
    expect(document.activeElement).toBe(trigger);
  });

  it('requires cancellation confirmation and waits for the backend without duplicate writes', async () => {
    await load();
    day().flush(page());
    harness.detectChanges();
    showDetails();
    expect(text()).not.toContain(i18n.text('appointments.action.NO_SHOW'));
    click(i18n.text('appointments.action.CANCELLED'));
    http.expectNone(`${endpoint}/${booking.id}/status`);
    click(i18n.text('appointments.day.keepAppointment'));
    click(i18n.text('appointments.action.CANCELLED'));
    const confirm = button(i18n.text('appointments.day.confirmCancel'));
    confirm.click();
    confirm.click();
    harness.detectChanges();
    const write = http.expectOne({ method: 'PATCH', url: `${endpoint}/${booking.id}/status` });
    expect(write.request.body).toMatchObject({ version: 2, status: 'CANCELLED' });
    expect(view().querySelector('dialog')?.textContent).toContain(
      i18n.text('appointments.status.SCHEDULED')
    );
    write.flush({ ...booking, status: 'CANCELLED', version: 3, allowedNextStatuses: [] });
    harness.detectChanges();
    day().flush(page(0, 1, [{ ...booking, status: 'CANCELLED' }]));
    http
      .expectOne((request) => request.url === `${endpoint}/${booking.id}/history`)
      .flush({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
    harness.detectChanges();
    expect(view().querySelector('dialog')?.textContent).toContain(
      i18n.text('appointments.status.CANCELLED')
    );
  });

  it('requires an explicit reload after stale status and does not replay the write', async () => {
    await load();
    day().flush(page());
    harness.detectChanges();
    showDetails();
    click(i18n.text('appointments.action.ARRIVED'));
    http
      .expectOne({ method: 'PATCH', url: `${endpoint}/${booking.id}/status` })
      .flush({ code: 'APPOINTMENT_STALE' }, { status: 409, statusText: 'Conflict' });
    harness.detectChanges();
    expect(text()).toContain(i18n.text('appointments.error.stale'));
    http.expectNone(`${endpoint}/${booking.id}`);
    click(i18n.text('appointments.day.reloadDetail'));
    http.expectOne({ method: 'GET', url: `${endpoint}/${booking.id}` }).flush({
      ...booking,
      status: 'ARRIVED',
      version: 3,
      allowedNextStatuses: ['IN_PROGRESS', 'CANCELLED'],
    });
    harness.detectChanges();
    http
      .expectOne((request) => request.url === `${endpoint}/${booking.id}/history`)
      .flush({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
    harness.detectChanges();
    expect(text()).toContain(i18n.text('appointments.action.IN_PROGRESS'));
    http.expectNone(`${endpoint}/${booking.id}/status`);
  });

  it('cancels the old detail when a different route date opens', async () => {
    await load();
    day().flush(page());
    harness.detectChanges();
    click(i18n.text('appointments.day.details'));
    const details = http.expectOne(`${endpoint}/${booking.id}`);
    await harness.navigateByUrl('/workspace/appointments?date=2026-12-03', AgendaDay);
    expect(details.cancelled).toBe(true);
    day('2026-12-03').flush(page(0, 0, []));
    harness.detectChanges();
    expect(view().querySelector('dialog')).toBeNull();
  });

  it('clears loaded context and patient data and cancels work when the account changes', async () => {
    const auth = TestBed.inject(AuthService);
    auth.load().subscribe();
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/me').flush({
      id: 'fictional-account',
      username: 'fictional.owner',
      fullName: 'Fictional Owner',
      email: null,
    });
    http.expectOne('/api/auth/setup').flush({ available: false, deploymentMode: 'LOCAL' });
    await load();
    day().flush(page());
    harness.detectChanges();
    click(i18n.text('appointments.day.details'));
    const obsolete = http.expectOne(`${endpoint}/${booking.id}`);
    auth.clear();
    harness.detectChanges();
    expect(obsolete.cancelled).toBe(true);
    expect(view().querySelector('app-agenda-time-zone, dialog')).toBeNull();
    expect(text()).not.toContain('P-000012');
    http.expectNone(`${endpoint}/context`);
  });

  it('shows both civil dates and offsets for a booking carried over from yesterday', async () => {
    await load();
    const overnight = {
      ...booking,
      startsAt: '2026-12-01T22:30:00Z',
      endsAt: '2026-12-02T00:30:00Z',
      localStart: '2026-12-01T23:30',
      durationMinutes: 120,
    };
    day().flush(page(0, 1, [overnight]));
    harness.detectChanges();
    const times = [...view().querySelectorAll('time')];
    expect(times.map((time) => time.textContent?.trim())).toEqual(['23:30', '01:30']);
    expect(text()).toContain('Dec 1');
    expect(text()).toContain('Dec 2');
    expect(text()).toContain('GMT+01:00');
  });

  it('disambiguates repeated hour endpoints using their actual cabinet offsets', async () => {
    await load('?date=2026-10-25');
    const repeated = {
      ...booking,
      startsAt: '2026-10-25T00:30:00Z',
      endsAt: '2026-10-25T01:30:00Z',
      localStart: '2026-10-25T02:30',
      durationMinutes: 60,
    };
    day('2026-10-25').flush(page(0, 1, [repeated], '2026-10-25'));
    harness.detectChanges();
    expect(text()).toContain('GMT+02:00');
    expect(text()).toContain('GMT+01:00');
  });

  it('does not let a delayed Today response override a newer date selection', async () => {
    await load('?date=2026-12-01');
    day('2026-12-01').flush(page(0, 0, []));
    harness.detectChanges();
    click(i18n.text('appointments.day.today'));
    const today = http.expectOne(`${endpoint}/context`);
    await harness.navigateByUrl('/workspace/appointments?date=2026-12-03', AgendaDay);
    day('2026-12-03').flush(page(0, 0, []));
    today.flush(context);
    harness.detectChanges();
    await harness.fixture.whenStable();
    expect((view().querySelector('input[type=date]') as HTMLInputElement).value).toBe('2026-12-03');
    http.expectNone((request) => request.url === endpoint);
  });

  it('clears retained page data when the account changes', async () => {
    const auth = TestBed.inject(AuthService);
    auth.load().subscribe();
    http.expectOne('/api/auth/csrf').flush(null);
    http.expectOne('/api/auth/me').flush({
      id: 'fictional-account',
      username: 'fictional.owner',
      fullName: 'Fictional Owner',
      email: null,
    });
    http.expectOne('/api/auth/setup').flush({ available: false, deploymentMode: 'LOCAL' });
    await load();
    day().flush(page());
    harness.detectChanges();
    expect(text()).toContain('P-000012');
    auth.clear();
    harness.detectChanges();
    expect(text()).not.toContain('P-000012');
    http.expectNone(`${endpoint}/context`);
  });

  it('reconciles an authoritative day timezone change before accepting a new booking', async () => {
    await load();
    day().flush({ ...page(0, 0, []), timeZone: 'America/New_York' });
    harness.detectChanges();
    http.expectOne(`${endpoint}/context`).flush({ ...context, timeZone: 'America/New_York' });
    harness.detectChanges();
    day().flush({ ...page(0, 0, []), timeZone: 'America/New_York' });
    harness.detectChanges();
    expect(text()).toContain('America/New_York');
    click(i18n.text('appointments.dialog.createTitle'));
    expect(view().querySelector('app-appointment-dialog')?.textContent).toContain(
      'America/New_York'
    );
    http
      .expectOne((request) => request.url === '/api/patients')
      .flush({ content: [], page: 0, size: 10, totalPages: 0, totalElements: 0 });
  });

  it('preserves a create draft across authoritative timezone refresh and requires explicit review', async () => {
    await load();
    day().flush(page(0, 0, []));
    harness.detectChanges();
    click(i18n.text('appointments.dialog.createTitle'));
    http
      .expectOne((request) => request.url === '/api/patients')
      .flush({
        content: [{ ...booking.patient, dateOfBirth: null, createdAt: booking.createdAt }],
        page: 0,
        size: 10,
        totalPages: 1,
        totalElements: 1,
      });
    harness.detectChanges();
    view().querySelector<HTMLButtonElement>('.patient-result')!.click();
    const fill = (selector: string, value: string) => {
      const input = view().querySelector<HTMLInputElement | HTMLTextAreaElement>(selector)!;
      input.value = value;
      input.dispatchEvent(new Event('input', { bubbles: true }));
      harness.detectChanges();
    };
    fill('#appointment-time', '10:15');
    fill('#appointment-reason', 'Fictional draft reason');
    fill('#appointment-notes', 'Fictional recoverable draft');
    const submit = () => {
      view()
        .querySelector('app-appointment-dialog form')!
        .dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
      harness.detectChanges();
    };
    submit();
    http
      .expectOne({ method: 'POST', url: endpoint })
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    harness.detectChanges();
    const obsoleteDay = day();
    http.expectOne(`${endpoint}/context`).flush({ ...context, timeZone: 'America/New_York' });
    harness.detectChanges();
    expect(obsoleteDay.cancelled).toBe(true);
    day().flush({ ...page(0, 0, []), timeZone: 'America/New_York' });
    harness.detectChanges();
    expect(view().querySelector('app-appointment-dialog')?.textContent).toContain('P-000012');
    expect(view().querySelector<HTMLInputElement>('#appointment-time')?.value).toBe('10:15');
    expect(view().querySelector<HTMLInputElement>('#appointment-reason')?.value).toBe(
      'Fictional draft reason'
    );
    expect(view().querySelector<HTMLTextAreaElement>('#appointment-notes')?.value).toBe(
      'Fictional recoverable draft'
    );
    expect(view().querySelector('app-appointment-dialog [role=alert]')?.textContent).toContain(
      'Europe/Paris'
    );
    submit();
    http.expectNone((request) => request.method !== 'GET');
    click('Use reviewed date and time');
    http.expectNone((request) => request.method !== 'GET');
    submit();
    const write = http.expectOne({ method: 'POST', url: endpoint });
    expect(write.request.body).toMatchObject({
      patientId: booking.patient.id,
      localStart: `${date}T10:15`,
      utcOffset: null,
      durationMinutes: 30,
      reason: 'Fictional draft reason',
      notes: 'Fictional recoverable draft',
    });
    write.flush({ code: 'INVALID_INPUT' }, { status: 400, statusText: 'Bad Request' });
  });

  it('unblocks a retained draft after permission refresh even when the false input was not rendered', async () => {
    await load();
    day().flush(page(0, 0, []));
    harness.detectChanges();
    click(i18n.text('appointments.dialog.createTitle'));
    const time = view().querySelector<HTMLInputElement>('#appointment-time')!;
    time.value = '11:15';
    time.dispatchEvent(new Event('input', { bubbles: true }));
    harness.detectChanges();
    http
      .expectOne((request) => request.url === '/api/patients')
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    // A fast successful response can be applied before Angular renders canWrite=false.
    http.expectOne(`${endpoint}/context`).flush(context);
    harness.detectChanges();
    day().flush(page(0, 0, []));
    click(i18n.text('retry'));
    http
      .expectOne((request) => request.url === '/api/patients')
      .flush({
        content: [{ ...booking.patient, dateOfBirth: null, createdAt: booking.createdAt }],
        page: 0,
        size: 10,
        totalPages: 1,
        totalElements: 1,
      });
    harness.detectChanges();
    view().querySelector<HTMLButtonElement>('.patient-result')!.click();
    harness.detectChanges();
    expect(view().querySelector<HTMLInputElement>('#appointment-time')?.value).toBe('11:15');
    const save = view().querySelector<HTMLButtonElement>(
      'app-appointment-dialog button[type=submit]'
    )!;
    expect(save.disabled).toBe(false);
    http.expectNone((request) => request.method !== 'GET');
    save.click();
    harness.detectChanges();
    const write = http.expectOne({ method: 'POST', url: endpoint });
    expect(write.request.body).toMatchObject({
      patientId: booking.patient.id,
      localStart: `${date}T11:15`,
    });
    write.flush({ code: 'INVALID_INPUT' }, { status: 400, statusText: 'Bad Request' });
  });

  it('disables the timezone write during permission refresh and after that refresh fails', async () => {
    await harness.navigateByUrl('/workspace/appointments', AgendaDay);
    http.expectOne(`${endpoint}/context`).flush({ ...context, canInitializeTimeZone: true });
    harness.detectChanges();
    day().flush(page(0, 0, []));
    harness.detectChanges();
    click(i18n.text('appointments.timeZone.change'));
    click(i18n.text('appointments.day.today'));
    expect(view().querySelector('app-agenda-time-zone button[type=submit]')).toBeNull();
    http
      .expectOne(`${endpoint}/context`)
      .flush({ code: 'APPOINTMENTS_UNAVAILABLE' }, { status: 503, statusText: 'Unavailable' });
    harness.detectChanges();
    expect(view().querySelector('app-agenda-time-zone button[type=submit]')).toBeNull();
  });

  it('refreshes permission after a day read is forbidden without replaying writes', async () => {
    await load();
    day().flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    harness.detectChanges();
    expect(text()).not.toContain(i18n.text('appointments.dialog.createTitle'));
    http.expectOne(`${endpoint}/context`).flush({ ...context, canWrite: false });
    harness.detectChanges();
    expect(text()).toContain(i18n.text('appointments.day.readOnly'));
    http.expectNone((request) => request.method !== 'GET');
  });

  it('refreshes permission after a detail read is forbidden', async () => {
    await load();
    day().flush(page());
    harness.detectChanges();
    click(i18n.text('appointments.day.details'));
    http
      .expectOne(`${endpoint}/${booking.id}`)
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    harness.detectChanges();
    http.expectOne(`${endpoint}/context`).flush({ ...context, canWrite: false });
    harness.detectChanges();
    expect(text()).not.toContain(i18n.text('appointments.dialog.createTitle'));
    expect(view().querySelector('[role=alert]')).not.toBeNull();
  });

  it('invalidates an old-zone detail and editor before refreshing context', async () => {
    await load();
    day().flush(page());
    harness.detectChanges();
    click(i18n.text('appointments.day.details'));
    http.expectOne(`${endpoint}/${booking.id}`).flush({ ...booking, timeZone: 'America/New_York' });
    harness.detectChanges();
    expect(view().querySelector('dialog')).toBeNull();
    expect(text()).not.toContain(i18n.text('appointments.dialog.createTitle'));
    http.expectOne(`${endpoint}/context`).flush({ ...context, timeZone: 'America/New_York' });
    harness.detectChanges();
    day().flush({ ...page(0, 0, []), timeZone: 'America/New_York' });
    harness.detectChanges();
    expect(text()).toContain('America/New_York');
  });

  it('cancels a pending status request when the selected date changes', async () => {
    await load();
    day().flush(page());
    harness.detectChanges();
    showDetails();
    click(i18n.text('appointments.action.ARRIVED'));
    const pending = http.expectOne(`${endpoint}/${booking.id}/status`);
    await harness.navigateByUrl('/workspace/appointments?date=2026-12-03', AgendaDay);
    expect(pending.cancelled).toBe(true);
    day('2026-12-03').flush(page(0, 0, [], '2026-12-03'));
    harness.detectChanges();
    expect(view().querySelector('dialog')).toBeNull();
  });

  it('updates visible content in French, English and Arabic with RTL direction', async () => {
    await load();
    day().flush(page());
    for (const [language, direction, title] of [
      ['fr', 'ltr', 'Agenda'],
      ['en', 'ltr', 'Daily agenda'],
      ['ar', 'rtl', 'ال'],
    ] as const) {
      i18n.select(language);
      harness.detectChanges();
      expect(view().querySelector('h1')?.textContent).toContain(title);
      expect(document.documentElement.dir).toBe(direction);
      expect(text()).toContain(i18n.text('appointments.status.SCHEDULED'));
    }
  });
});
