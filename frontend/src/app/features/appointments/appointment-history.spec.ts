import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { vi } from 'vitest';
import { LanguageService } from '../../i18n/language.service';
import { AppointmentHistory } from './appointment-history';
import {
  AppointmentHistoryEvent,
  AppointmentHistoryPage,
  appointmentStatusKey,
} from './appointment.model';

const appointmentId = '11111111-1111-4111-8111-111111111111';
const otherAppointmentId = '22222222-2222-4222-8222-222222222222';
const created: AppointmentHistoryEvent = {
  id: '33333333-3333-4333-8333-333333333333',
  appointmentId,
  version: 1,
  eventKind: 'CREATED',
  actorId: '44444444-4444-4444-8444-444444444444',
  actorRole: 'OWNER',
  occurredAt: '2026-04-02T00:30:00Z',
  previousStartsAt: null,
  previousEndsAt: null,
  previousStatus: null,
  newStartsAt: '2026-04-08T13:00:00Z',
  newEndsAt: '2026-04-08T13:30:00Z',
  newStatus: 'SCHEDULED',
  changedFields: ['starts_at', 'ends_at', 'status'],
};
const changed: AppointmentHistoryEvent = {
  ...created,
  id: '55555555-5555-4555-8555-555555555555',
  version: 2,
  eventKind: 'STATUS_CHANGED',
  actorRole: 'MEMBER',
  occurredAt: '2026-04-08T13:00:00Z',
  previousStartsAt: created.newStartsAt,
  previousEndsAt: created.newEndsAt,
  previousStatus: 'SCHEDULED',
  newStatus: 'ARRIVED',
  changedFields: ['status'],
};
const emptyPage: AppointmentHistoryPage = {
  content: [],
  page: 0,
  size: 20,
  totalElements: 0,
  totalPages: 0,
};
const firstPage: AppointmentHistoryPage = {
  ...emptyPage,
  content: [changed, created],
  totalElements: 2,
  totalPages: 1,
};
const multiPage: AppointmentHistoryPage = {
  ...firstPage,
  content: Array.from({ length: 20 }, (_, index) => ({
    ...changed,
    id: `66666666-6666-4666-8666-${String(index).padStart(12, '0')}`,
    version: 21 - index,
  })),
  totalElements: 21,
  totalPages: 2,
};
const lastPage: AppointmentHistoryPage = { ...multiPage, content: [created], page: 1 };

describe('AppointmentHistory', () => {
  let fixture: ComponentFixture<AppointmentHistory>;
  let http: HttpTestingController;
  let i18n: LanguageService;
  let view: HTMLElement;

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [AppointmentHistory],
      providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])],
    });
    http = TestBed.inject(HttpTestingController);
    i18n = TestBed.inject(LanguageService);
    i18n.select('en');
    fixture = TestBed.createComponent(AppointmentHistory);
    fixture.componentRef.setInput('appointmentId', appointmentId);
    fixture.componentRef.setInput('timeZone', 'America/New_York');
    fixture.detectChanges();
    view = fixture.nativeElement;
  });

  afterEach(() => {
    http.verify();
    i18n.select('fr');
  });

  function expectPage(page = 0, id = appointmentId) {
    return http.expectOne(
      (request) =>
        request.method === 'GET' &&
        request.url === `/api/appointments/${id}/history` &&
        request.params.get('page') === String(page) &&
        request.params.get('size') === '20'
    );
  }

  function button(label: string): HTMLButtonElement {
    const element = Array.from(view.querySelectorAll('button')).find(
      (candidate) => candidate.textContent?.trim() === label
    );
    if (!element) throw new Error(`Button not found: ${label}`);
    return element;
  }

  it('requests context refresh when history access is forbidden', () => {
    const refresh = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refresh);
    expectPage().flush({}, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(refresh).toHaveBeenCalledOnce();
  });

  it('shows loading, then an empty history without navigation', () => {
    expect(view.querySelector('[role="status"]')?.textContent).toContain(
      i18n.text('appointments.history.loading')
    );
    expectPage().flush(emptyPage);
    fixture.detectChanges();
    expect(view.querySelector('[role="status"]')?.textContent).toContain(
      i18n.text('appointments.history.empty')
    );
    expect(view.querySelector('ol, nav')).toBeNull();
  });

  it('shows event kinds, dates and actor roles in the backend order without exposing actor IDs', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();
    const entries = view.querySelectorAll('ol > li');
    expect(Array.from(view.querySelectorAll('time'), (time) => time.dateTime)).toEqual([
      changed.occurredAt,
      created.occurredAt,
    ]);
    expect(entries[0].textContent).toContain(i18n.text('appointments.history.event.statusChanged'));
    expect(entries[0].textContent).toContain(i18n.text('teamAccessRoleMember'));
    expect(entries[0].textContent).toContain(i18n.text('appointments.history.before'));
    expect(entries[0].textContent).toContain(i18n.text(appointmentStatusKey('SCHEDULED')));
    expect(entries[0].textContent).toContain(i18n.text('appointments.history.after'));
    expect(entries[0].textContent).toContain(i18n.text(appointmentStatusKey('ARRIVED')));
    expect(entries[1].textContent).toContain(i18n.text('appointments.history.event.created'));
    expect(entries[1].textContent).toContain(i18n.text('teamAccessRoleOwner'));
    expect(view.textContent).not.toContain(created.actorId);
  });

  it('distinguishes reschedules across the repeated daylight-saving hour', () => {
    const repeated: AppointmentHistoryEvent = {
      ...created,
      eventKind: 'RESCHEDULED',
      occurredAt: '2026-10-24T15:00:00Z',
      previousStartsAt: '2026-10-25T00:30:00Z',
      previousEndsAt: '2026-10-25T00:45:00Z',
      newStartsAt: '2026-10-25T01:30:00Z',
      newEndsAt: '2026-10-25T01:45:00Z',
    };
    fixture.componentRef.setInput('timeZone', 'Europe/Paris');
    expectPage().flush({ ...firstPage, content: [repeated], totalElements: 1 });
    fixture.detectChanges();
    const details = view.querySelectorAll('ol > li dd');
    expect(details[0].textContent).toContain('GMT+02:00');
    expect(details[1].textContent).toContain('GMT+01:00');
  });

  it('shows edited and rescheduled events without rendering unexpected codes as HTML', () => {
    const rescheduled: AppointmentHistoryEvent = {
      ...changed,
      eventKind: 'RESCHEDULED',
      newStartsAt: '2026-04-08T14:00:00Z',
      newEndsAt: '2026-04-08T14:30:00Z',
      changedFields: ['starts_at', 'ends_at'],
    };
    expectPage().flush({
      ...firstPage,
      content: [
        rescheduled,
        { ...created, eventKind: 'EDITED' },
        {
          ...created,
          id: 'unknown',
          eventKind: '<script>canary</script>',
          actorRole: '<b>canary</b>',
        },
      ],
      totalElements: 3,
    });
    fixture.detectChanges();
    const entries = view.querySelectorAll('ol > li');
    expect(entries[0].textContent).toContain(i18n.text('appointments.history.event.rescheduled'));
    expect(entries[0].textContent).toContain(i18n.text('appointments.history.before'));
    expect(entries[0].textContent).toContain(i18n.text('appointments.history.after'));
    const details = entries[0].querySelectorAll('dd');
    expect(details[0].textContent).toContain('9:00');
    expect(details[0].textContent).toContain('9:30');
    expect(details[1].textContent).toContain('10:00');
    expect(details[1].textContent).toContain('10:30');
    expect(entries[1].textContent).toContain(i18n.text('appointments.history.event.edited'));
    expect(entries[2].textContent).toContain(i18n.text('appointments.history.event.unknown'));
    expect(entries[2].textContent).toContain(i18n.text('appointments.history.actorUnknown'));
    expect(view.querySelector('script, b')).toBeNull();
    expect(view.textContent).not.toContain('canary');
  });

  it('reformats the same timestamp for French, Arabic and cabinet time-zone changes without refetching', () => {
    expectPage().flush({ ...firstPage, content: [created], totalElements: 1 });
    fixture.detectChanges();
    expect(view.querySelector('time')?.textContent?.trim()).toBe('Apr 1, 2026, 8:30 PM');

    i18n.select('fr');
    fixture.componentRef.setInput('timeZone', 'UTC');
    fixture.detectChanges();
    expect(view.querySelector('time')?.textContent?.trim()).toBe('2 avr. 2026, 00:30');
    expect(view.textContent).toContain(i18n.text('appointments.history.title'));

    i18n.select('ar');
    fixture.detectChanges();
    expect(view.textContent).toContain(i18n.text('appointments.history.title'));
    expect(view.textContent).toContain(i18n.text('appointments.history.event.created'));
    expect(view.querySelector('time')?.textContent?.trim()).toBe('02‏/04‏/2026، 12:30 ص');
    expect(view.querySelector('time')?.dateTime).toBe(created.occurredAt);
    http.expectNone((request) => request.url.endsWith('/history'));
  });

  it('navigates zero-based pages using server pagination', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    expect(button(i18n.text('patientPreviousPage')).disabled).toBe(true);
    button(i18n.text('patientNextPage')).click();
    fixture.detectChanges();
    expectPage(1).flush(lastPage);
    fixture.detectChanges();
    expect(view.querySelectorAll('ol > li')).toHaveLength(1);
    expect(button(i18n.text('patientNextPage')).disabled).toBe(true);
    button(i18n.text('patientPreviousPage')).click();
    fixture.detectChanges();
    expectPage().flush(multiPage);
    fixture.detectChanges();
    expect(view.querySelectorAll('ol > li')).toHaveLength(20);
  });

  it('hides raw API errors and retries the failed page', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button(i18n.text('patientNextPage')).click();
    fixture.detectChanges();
    expectPage(1).flush(
      { message: 'Fictional internal details' },
      { status: 503, statusText: 'Service Unavailable' }
    );
    fixture.detectChanges();
    expect(view.querySelector('[role="alert"]')?.textContent).toContain(
      i18n.text('appointments.history.error')
    );
    expect(view.textContent).not.toContain('Fictional internal details');
    expect(view.querySelector('time')).toBeNull();
    const retry = button(i18n.text('retry'));
    retry.click();
    retry.click();
    fixture.detectChanges();
    expectPage(1).flush(lastPage);
    fixture.detectChanges();
    expect(view.querySelector('[role="alert"]')).toBeNull();
    expect(view.querySelector('time')?.dateTime).toBe(created.occurredAt);
  });

  it('loads page zero only after the confirmed revision changes and cancels the previous read', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button(i18n.text('patientNextPage')).click();
    fixture.detectChanges();
    expectPage(1).flush(lastPage);
    fixture.detectChanges();
    expect(view.querySelector('time')?.dateTime).toBe(created.occurredAt);
    http.expectNone((request) => request.url.endsWith('/history'));

    fixture.componentRef.setInput('revision', 3);
    fixture.detectChanges();
    expect(view.querySelector('time')).toBeNull();
    const stale = expectPage();
    fixture.componentRef.setInput('revision', 4);
    fixture.detectChanges();
    expect(stale.cancelled).toBe(true);
    expectPage().flush(firstPage);
    fixture.detectChanges();
    expect(view.querySelector('time')?.dateTime).toBe(changed.occurredAt);

    fixture.componentRef.setInput('revision', 4);
    fixture.detectChanges();
    http.expectNone((request) => request.url.endsWith('/history'));
  });

  it('cancels the old request and resets pagination when the appointment changes', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button(i18n.text('patientNextPage')).click();
    fixture.detectChanges();
    const stale = expectPage(1);

    fixture.componentRef.setInput('appointmentId', otherAppointmentId);
    fixture.detectChanges();
    expect(stale.cancelled).toBe(true);
    expect(view.querySelector('time')).toBeNull();
    const current = expectPage(0, otherAppointmentId);
    fixture.destroy();
    expect(current.cancelled).toBe(true);
  });
});
