import { HttpErrorResponse, provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { LanguageService } from '../../i18n/language.service';
import { AgendaTimeZone } from './agenda-time-zone';
import { AgendaContext, appointmentErrorKey } from './appointment.model';

const url = '/api/appointments/time-zone';
const unconfigured: AgendaContext = {
  timeZone: null,
  today: null,
  canWrite: true,
  canInitializeTimeZone: true,
};
const configured: AgendaContext = {
  ...unconfigured,
  timeZone: 'Europe/Paris',
  today: '2026-12-02',
};

// Use the real API and intercept its HTTP requests; the zone list varies by ICU release.
describe('Agenda time zone', () => {
  let fixture: ComponentFixture<AgendaTimeZone>;
  let root: HTMLElement;
  let http: HttpTestingController;

  beforeEach(() => {
    vi.spyOn(Intl, 'supportedValuesOf').mockReturnValue([
      'America/New_York',
      'Etc/GMT+3',
      'Europe/Paris',
      'SystemV/EST5EDT',
    ]);
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    TestBed.inject(LanguageService).select('en');
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    TestBed.inject(LanguageService).select('fr');
    vi.restoreAllMocks();
  });

  function render(context: AgendaContext): void {
    fixture = TestBed.createComponent(AgendaTimeZone);
    root = fixture.nativeElement;
    setContext(context);
  }

  function setContext(context: AgendaContext): void {
    fixture.componentRef.setInput('context', context);
    fixture.detectChanges();
  }

  function element<T extends HTMLElement>(selector: string): T {
    const found = root.querySelector<T>(selector);
    if (!found) throw new Error(`Element not found: ${selector}`);
    return found;
  }

  function search(text: string): void {
    const input = element<HTMLInputElement>('input[type="search"]');
    input.value = text;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function select(zone: string): void {
    const select = element<HTMLSelectElement>('select');
    select.value = zone;
    select.dispatchEvent(new Event('change', { bubbles: true }));
    fixture.detectChanges();
  }

  function submit(): void {
    element('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    fixture.detectChanges();
  }

  function changeTimeZone(): void {
    element<HTMLButtonElement>('button[aria-expanded]').click();
    fixture.detectChanges();
  }

  function options(): string[] {
    return Array.from(element<HTMLSelectElement>('select').options, ({ value }) => value);
  }

  function expectMappedError(status: number, error: { code: string; message: string }): void {
    const key = appointmentErrorKey(new HttpErrorResponse({ status, error }));
    const alert = element('[role="alert"]');
    const translated = TestBed.inject(LanguageService).text(key);
    expect(translated).toBeTruthy();
    expect(alert.textContent?.trim()).toBe(translated);
    expect(alert.textContent).not.toContain(error.message);
  }

  it.each([
    { canInitializeTimeZone: false, canWrite: true },
    { canInitializeTimeZone: true, canWrite: false },
  ])('does not allow setup without both owner and write permissions: %o', (permissions) => {
    render({ ...unconfigured, ...permissions });

    expect(root.textContent).toContain('Ask a cabinet owner');
    expect(root.querySelector('form')).toBeNull();
    http.expectNone(url);
  });

  it('shows the configured zone to non-owners without offering changes', () => {
    render({ ...configured, canInitializeTimeZone: false });

    expect(root.textContent).toContain('Europe/Paris');
    expect(root.querySelector('button')).toBeNull();
  });

  it('offers UTC but never defaults to a zone, and filters the labelled native picker', () => {
    render(unconfigured);

    const searchInput = element<HTMLInputElement>('input[type="search"]');
    const timeZoneSelect = element<HTMLSelectElement>('select');
    expect(searchInput.labels).toHaveLength(1);
    expect(timeZoneSelect.labels).toHaveLength(1);
    expect(options()).toEqual(['', 'UTC', 'America/New_York', 'Europe/Paris']);
    expect(timeZoneSelect.value).toBe('');
    expect(element<HTMLButtonElement>('button[type="submit"]').disabled).toBe(true);
    submit();
    http.expectNone(url);

    search('america/new_york');
    expect(options()).toEqual(['', 'America/New_York']);
    search('new york');
    expect(options()).toEqual(['', 'America/New_York']);
    select('America/New_York');
    search('no matching zone');
    expect(options()).toEqual(['']);
    expect(element('[role="status"]').textContent).toContain('No matching time zones');
    submit();
    http.expectNone(url);
  });

  it('saves an explicit selection once and emits only the confirmed server context', () => {
    render(unconfigured);
    const changed = vi.fn();
    fixture.componentInstance.changed.subscribe(changed);
    select('UTC');

    submit();
    const pending = http.expectOne({ method: 'PUT', url });
    expect(pending.request.body).toEqual({ timeZone: 'UTC' });
    expect(changed).not.toHaveBeenCalled();
    expect(element<HTMLFieldSetElement>('fieldset').disabled).toBe(true);
    submit();
    http.expectNone(url);

    const saved = { ...configured, timeZone: 'UTC' };
    pending.flush(saved);
    expect(changed).toHaveBeenCalledExactlyOnceWith(saved);
    setContext(saved);
    expect(root.textContent).toContain('UTC');
    expect(root.querySelector('select')).toBeNull();
  });

  it('lets an owner cancel a correction without persisting it', () => {
    render(configured);
    changeTimeZone();
    select('UTC');
    changeTimeZone();

    expect(root.textContent).toContain('Europe/Paris');
    expect(root.querySelector('select')).toBeNull();
    http.expectNone(url);

    changeTimeZone();
    expect(element<HTMLSelectElement>('select').value).toBe('');
  });

  it('accepts a correction when the backend confirms it', () => {
    render(configured);
    const changed = vi.fn();
    fixture.componentInstance.changed.subscribe(changed);
    changeTimeZone();
    select('Europe/Paris');
    expect(element<HTMLButtonElement>('button[type="submit"]').disabled).toBe(true);
    select('America/New_York');

    submit();
    const pending = http.expectOne({ method: 'PUT', url });
    expect(pending.request.body).toEqual({ timeZone: 'America/New_York' });
    const saved = { ...configured, timeZone: 'America/New_York', today: '2026-12-01' };
    pending.flush(saved);
    expect(changed).toHaveBeenCalledExactlyOnceWith(saved);
  });

  it('shows the safe error and retains the search and selection after a failed save', () => {
    render(unconfigured);
    const changed = vi.fn();
    fixture.componentInstance.changed.subscribe(changed);
    search('new york');
    select('America/New_York');
    submit();

    const error = { code: 'APPOINTMENTS_UNAVAILABLE', message: 'Unexpected server diagnostic' };
    http.expectOne(url).flush(error, { status: 503, statusText: 'Service Unavailable' });
    fixture.detectChanges();

    expectMappedError(503, error);
    expect(changed).not.toHaveBeenCalled();
    expect(element<HTMLInputElement>('input[type="search"]').value).toBe('new york');
    expect(element<HTMLSelectElement>('select').value).toBe('America/New_York');
    expect(element<HTMLButtonElement>('button[type="submit"]').disabled).toBe(false);
  });

  it('requests a permission refresh on 403 and preserves the draft through refreshed context', () => {
    render(configured);
    const refreshRequested = vi.fn();
    const changed = vi.fn();
    fixture.componentInstance.refreshRequested.subscribe(refreshRequested);
    fixture.componentInstance.changed.subscribe(changed);
    changeTimeZone();
    search('new york');
    select('America/New_York');
    submit();

    const error = { code: 'ACCESS_DENIED', message: 'Unexpected server diagnostic' };
    http.expectOne(url).flush(error, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expectMappedError(403, error);
    expect(refreshRequested).toHaveBeenCalledTimes(1);
    expect(changed).not.toHaveBeenCalled();
    submit();
    http.expectNone(url);

    setContext({ ...configured, canWrite: false });
    expect(root.querySelector('form')).toBeNull();
    setContext({ ...configured });
    expect(element<HTMLInputElement>('input[type="search"]').value).toBe('new york');
    expect(element<HTMLSelectElement>('select').value).toBe('America/New_York');
    expect(element<HTMLButtonElement>('button[type="submit"]').disabled).toBe(false);
  });

  it('disallows further corrections after the backend reports the time zone is locked', () => {
    render(configured);
    const changed = vi.fn();
    const refreshRequested = vi.fn();
    fixture.componentInstance.changed.subscribe(changed);
    fixture.componentInstance.refreshRequested.subscribe(refreshRequested);
    changeTimeZone();
    select('UTC');
    submit();

    const error = { code: 'AGENDA_TIME_ZONE_LOCKED', message: 'Unexpected server diagnostic' };
    http.expectOne(url).flush(error, { status: 409, statusText: 'Conflict' });
    setContext({ ...configured, timeZone: 'America/New_York' });

    expectMappedError(409, error);
    expect(changed).not.toHaveBeenCalled();
    expect(refreshRequested).toHaveBeenCalledTimes(1);
    expect(root.textContent).toContain('America/New_York');
    expect(root.querySelector('form')).toBeNull();
    expect(root.querySelector('button[aria-expanded]')).toBeNull();
  });

  it('cancels observation of a pending save when the agenda is destroyed', () => {
    render(unconfigured);
    const changed = vi.fn();
    fixture.componentInstance.changed.subscribe(changed);
    select('UTC');
    submit();
    const pending = http.expectOne(url);

    fixture.destroy();
    expect(pending.cancelled).toBe(true);
    expect(changed).not.toHaveBeenCalled();
  });
});
