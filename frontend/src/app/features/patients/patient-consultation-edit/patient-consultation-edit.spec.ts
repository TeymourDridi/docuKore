import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { Consultation, emptyConsultationClinicalFields } from '../consultation.model';
import { PatientConsultationEdit } from './patient-consultation-edit';

const patientId = '11111111-1111-4111-8111-111111111111';
const original: Consultation = {
  ...emptyConsultationClinicalFields,
  id: '22222222-2222-4222-8222-222222222222',
  patientId,
  consultationDate: '2025-07-17T15:18:49.123456Z',
  note: 'Fictional first line\r\nFictional second line',
  createdAt: '2025-07-18T12:30:00Z',
  updatedAt: '2025-07-18T12:30:00Z',
};
const endpoint = `/api/patients/${patientId}/consultations/${original.id}`;

function button(view: HTMLElement, label: string): HTMLButtonElement {
  const result = Array.from(view.querySelectorAll('button')).find(
    (candidate) => candidate.textContent?.trim() === label
  );
  if (!result) throw new Error(`Button not found: ${label}`);
  return result;
}

function offsetFor(local: string): string {
  const minutes = -new Date(local).getTimezoneOffset();
  const padded = (value: number) => String(value).padStart(2, '0');
  return `${minutes < 0 ? '-' : '+'}${padded(Math.floor(Math.abs(minutes) / 60))}:${padded(Math.abs(minutes) % 60)}`;
}

const newYork = Intl.DateTimeFormat().resolvedOptions().timeZone === 'America/New_York';

describe('PatientConsultationEdit', () => {
  let fixture: ComponentFixture<PatientConsultationEdit>;
  let http: HttpTestingController;
  let i18n: LanguageService;
  let view: HTMLElement;
  let date: HTMLInputElement;
  let note: HTMLTextAreaElement;
  let form: HTMLFormElement;

  beforeEach(() => {
    vi.setSystemTime(new Date(2026, 1, 3, 4, 5, 47));
    TestBed.configureTestingModule({
      imports: [PatientConsultationEdit],
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    i18n = TestBed.inject(LanguageService);
    i18n.select('en');
  });

  afterEach(() => {
    vi.useRealTimers();
    i18n.select('fr');
    http.verify();
  });

  function open(consultation = original): void {
    fixture = TestBed.createComponent(PatientConsultationEdit);
    fixture.componentRef.setInput('consultation', consultation);
    fixture.detectChanges();
    view = fixture.nativeElement;
    form = view.querySelector('form')!;
    date = view.querySelector('input[type="datetime-local"]')!;
    note = view.querySelector('textarea[formControlName="note"]')!;
  }

  function enter(field: HTMLInputElement | HTMLTextAreaElement, value: string): void {
    field.value = value;
    field.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function click(label: string): void {
    button(view, label).click();
    fixture.detectChanges();
  }

  function expectPatch() {
    return http.expectOne({ method: 'PATCH', url: endpoint });
  }

  function expectFieldError(field: HTMLInputElement | HTMLTextAreaElement, message: string): void {
    expect(field.getAttribute('aria-invalid')).toBe('true');
    expect(
      view.querySelector(`#${field.getAttribute('aria-describedby')}`)?.textContent?.trim()
    ).toBe(message);
  }

  it('prefills the browser-local minute and preserves line breaks', async () => {
    open();
    await fixture.whenStable();

    const displayed = new Date(date.value);
    const instant = new Date(original.consultationDate);
    expect(displayed.getFullYear()).toBe(instant.getFullYear());
    expect(displayed.getMonth()).toBe(instant.getMonth());
    expect(displayed.getDate()).toBe(instant.getDate());
    expect(displayed.getHours()).toBe(instant.getHours());
    expect(displayed.getMinutes()).toBe(instant.getMinutes());
    expect(date.value).toHaveLength(16);
    expect(note.value).toBe('Fictional first line\nFictional second line');
    expect(document.activeElement).toBe(date);
  });

  it('clears a prefilled clinical field without changing the encounter time or other values', () => {
    const saved = { ...original, bloodPressure: '12.5/8', temperatureC: 0, weightKg: 62.35 };
    open(saved);
    const pressure = view.querySelector<HTMLInputElement>('#consultation-edit-bloodPressure')!;
    const temperature = view.querySelector<HTMLInputElement>('#consultation-edit-temperatureC')!;
    expect(pressure.value).toBe('12.5/8');
    expect(temperature.value).toBe('0');
    enter(temperature, '0.0');
    enter(pressure, '');
    click('Save changes');
    const request = expectPatch();
    expect(request.request.body).toEqual({ bloodPressure: null });
    request.flush({ ...saved, bloodPressure: null });
  });

  it('sends only the note after restoring the original displayed minute', () => {
    open();
    const displayedMinute = date.value;
    enter(date, '2025-06-02T13:24');
    enter(date, displayedMinute);
    enter(note, 'Updated first line\nUpdated second line');
    click('Save changes');

    const request = expectPatch();
    expect(request.request.body).toEqual({ note: 'Updated first line\nUpdated second line' });
    request.flush(original);
  });

  it('sends only the changed date with its selected offset, preserving the untouched note', () => {
    open();
    const selected = '2025-07-02T13:24';
    enter(date, selected);
    click('Save changes');

    const request = expectPatch();
    expect(request.request.body).toEqual({
      consultationDate: `${selected}:00${offsetFor(selected)}`,
    });
    request.flush(original);
  });

  it.each(['', ' \t　\n'])('clears a stored note with explicit null for %j', (value) => {
    open();
    enter(note, value);
    click('Save changes');

    const request = expectPatch();
    expect(request.request.body).toEqual({ note: null });
    request.flush({ ...original, note: null });
  });

  it('does not PATCH when the saved values are unchanged after normalization', () => {
    open();
    enter(note, ` \n${note.value}  `);
    click('Save changes');

    http.expectNone(() => true);
    expect(view.textContent).toContain('There are no changes to save.');
  });

  it('does not PATCH an initially absent note left blank', () => {
    open({ ...original, note: null });
    expect(note.value).toBe('');
    enter(note, ' \n');
    click('Save changes');

    http.expectNone(() => true);
  });

  it('cancels without sending a draft', () => {
    open();
    const cancelled = vi.fn();
    fixture.componentInstance.cancelled.subscribe(cancelled);
    enter(note, 'Unsaved fictional note');
    click('Cancel');

    expect(cancelled).toHaveBeenCalledOnce();
    http.expectNone(() => true);
  });

  it.each([
    ['', 'This field is required.'],
    ['2026-02-03T04:06', 'The consultation cannot be in the future.'],
    ['0000-01-01T00:00', 'Enter a valid date and time.'],
  ])('rejects an invalid date or an incomplete input (%j)', (value, message) => {
    open();
    enter(date, value);
    if (value.startsWith('0000')) vi.spyOn(date.validity, 'badInput', 'get').mockReturnValue(true);
    click('Save changes');

    expectFieldError(date, message);
    expect(document.activeElement).toBe(date);
    http.expectNone(() => true);
  });

  it('rejects an overlong normalized note', () => {
    open();
    enter(note, ` ${'x'.repeat(10_001)} `);
    click('Save changes');

    expect(note.getAttribute('aria-invalid')).toBe('true');
    expect(document.activeElement).toBe(note);
    http.expectNone(() => true);
  });

  it('locks the draft during save, reports only localized errors, and retries the same changes', () => {
    open();
    const saved = vi.fn();
    fixture.componentInstance.saved.subscribe(saved);
    enter(note, 'Updated fictional note');
    const save = button(view, 'Save changes');
    save.focus();
    click('Save changes');
    const request = expectPatch();
    expect(form.getAttribute('aria-busy')).toBe('true');
    expect(date.readOnly).toBe(true);
    expect(note.readOnly).toBe(true);
    expect(button(view, 'Saving…')).toBe(save);
    expect(save.disabled).toBe(false);
    expect(save.getAttribute('aria-disabled')).toBe('true');
    expect(document.activeElement).toBe(save);
    expect(button(view, 'Cancel').disabled).toBe(true);
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    http.expectNone(() => true);
    request.flush(
      { fieldErrors: { note: 'do not display this text' } },
      { status: 400, statusText: 'Bad Request' }
    );
    fixture.detectChanges();

    expectFieldError(note, 'Enter valid note text of at most 10,000 characters.');
    expect(view.querySelector('[role="alert"]')?.textContent).toContain(
      'Could not update the consultation.'
    );
    expect(view.textContent).not.toContain('do not display this text');
    expect(note.value).toBe('Updated fictional note');
    expect(note.readOnly).toBe(false);

    click('Save changes');
    const retry = expectPatch();
    expect(retry.request.body).toEqual(request.request.body);
    retry.flush({ ...original, note: 'Updated fictional note' });
    expect(saved).toHaveBeenCalledOnce();
  });

  it.skipIf(!newYork)('rejects a local spring-forward gap', () => {
    open();
    enter(date, '2025-03-09T02:30');
    click('Save changes');

    expectFieldError(date, 'Enter a valid date and time.');
    http.expectNone(() => true);
  });

  it.skipIf(!newYork)('uses the earlier occurrence for a changed repeated hour', () => {
    open();
    enter(date, '2025-11-02T01:30');
    click('Save changes');

    const request = expectPatch();
    expect(request.request.body).toEqual({ consultationDate: '2025-11-02T01:30:00-04:00' });
    request.flush(original);
  });

  it.skipIf(!newYork)('leaves a later repeated instant with fractional seconds unchanged', () => {
    open({ ...original, consultationDate: '2025-11-02T06:30:49.987654Z' });
    expect(date.value).toBe('2025-11-02T01:30');
    enter(note, 'Updated fictional note');
    click('Save changes');

    const request = expectPatch();
    expect(request.request.body).toEqual({ note: 'Updated fictional note' });
    request.flush(original);
  });
});
