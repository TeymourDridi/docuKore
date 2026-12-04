import { provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  TestRequest,
  provideHttpClientTesting,
} from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { Consultation, emptyConsultationClinicalFields } from '../consultation.model';
import { PatientConsultationCreate } from './patient-consultation-create';

const patientId = '11111111-1111-4111-8111-111111111111';
const endpoint = `/api/patients/${patientId}/consultations`;
const currentMinute = '2026-02-03T04:05';
const pastMinute = '2026-02-02T09:15';
const consultation: Consultation = {
  ...emptyConsultationClinicalFields,
  id: '22222222-2222-4222-8222-222222222222',
  patientId,
  consultationDate: '2026-02-02T09:15:00Z',
  note: null,
  createdAt: '2026-02-03T04:05:47Z',
  updatedAt: '2026-02-03T04:05:47Z',
};

describe('PatientConsultationCreate', () => {
  let fixture: ComponentFixture<PatientConsultationCreate>;
  let view: HTMLElement;
  let form: HTMLFormElement;
  let date: HTMLInputElement;
  let note: HTMLTextAreaElement;
  let http: HttpTestingController;
  let i18n: LanguageService;

  beforeEach(() => {
    vi.setSystemTime(new Date(2026, 1, 3, 4, 5, 47, 900));
    TestBed.configureTestingModule({
      imports: [PatientConsultationCreate],
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    http = TestBed.inject(HttpTestingController);
    i18n = TestBed.inject(LanguageService);
    i18n.select('en');
    fixture = TestBed.createComponent(PatientConsultationCreate);
    fixture.componentRef.setInput('patientId', patientId);
    fixture.detectChanges();
    view = fixture.nativeElement;
    form = view.querySelector('form')!;
    date = view.querySelector<HTMLInputElement>('input[formControlName="consultationDate"]')!;
    note = view.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')!;
  });

  afterEach(() => {
    vi.useRealTimers();
    i18n.select('fr');
    http.verify();
  });

  function button(label: string): HTMLButtonElement {
    const match = Array.from(view.querySelectorAll('button')).find(
      (candidate) => candidate.textContent?.trim() === label
    );
    if (!match) throw new Error(`Button not found: ${label}`);
    return match;
  }

  function click(label: string): void {
    button(label).click();
    fixture.detectChanges();
  }

  function enter(field: HTMLInputElement | HTMLTextAreaElement, value: string): void {
    field.value = value;
    field.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function submit(): void {
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    fixture.detectChanges();
  }

  function expectFieldError(field: HTMLInputElement | HTMLTextAreaElement, message: string): void {
    const describedBy = field.getAttribute('aria-describedby')?.split(/\s+/) ?? [];
    const descriptions = describedBy.map((id) => view.querySelector(`#${id}`)?.textContent?.trim());
    expect(field.getAttribute('aria-invalid')).toBe('true');
    expect(descriptions).toContain(message);
  }

  function save(): TestRequest {
    click('Save consultation');
    return http.expectOne({ method: 'POST', url: endpoint });
  }

  it('records entered clinical values, including a zero temperature, with other fields omitted', () => {
    const symptoms = view.querySelector<HTMLTextAreaElement>('#consultation-create-symptoms')!;
    const temperature = view.querySelector<HTMLInputElement>('#consultation-create-temperatureC')!;
    enter(symptoms, 'First line\nSecond line');
    enter(temperature, '0');
    const request = save();
    expect(request.request.body).toEqual({
      consultationDate: expect.any(String),
      symptoms: 'First line\nSecond line',
      temperatureC: 0,
    });
    request.flush(consultation);
  });

  it('blocks a fractional heart rate instead of omitting it from the POST', () => {
    const pulse = view.querySelector<HTMLInputElement>('#consultation-create-heartRate')!;
    enter(pulse, '72.5');
    submit();
    expect(pulse.getAttribute('aria-invalid')).toBe('true');
    http.expectNone(() => true);
  });

  it('focuses the date, defaults to the current local minute, and leaves the note empty', async () => {
    await fixture.whenStable();

    expect(document.activeElement).toBe(date);
    expect(date.type).toBe('datetime-local');
    expect(date.value).toBe(currentMinute);
    expect(note.value).toBe('');
  });

  it('emits cancellation without sending a request', () => {
    const cancelled = vi.fn();
    fixture.componentInstance.cancelled.subscribe(cancelled);
    enter(note, 'Unsaved synthetic note');

    click('Cancel');

    expect(cancelled).toHaveBeenCalledTimes(1);
    http.expectNone(() => true);
  });

  it.each([
    ['', 'This field is required.'],
    ['2026-02-03T04:06', 'The consultation cannot be in the future.'],
    ['2026-02-02T09:15:30', 'Enter a valid date and time.'],
  ])('blocks submission with date %j and shows its validation error', (value, message) => {
    enter(date, value);
    // Dispatch submit directly so the native minute step cannot mask Angular validation.
    submit();

    expectFieldError(date, message);
    http.expectNone(() => true);
  });

  it.each([
    ['a NUL character', 'Synthetic\u0000note', 'Enter valid note text.'],
    ['too many characters', 'x'.repeat(10_001), 'The note cannot exceed 10,000 characters.'],
  ])('blocks submission when the note contains %s', (_case, value, message) => {
    enter(note, value);
    click('Save consultation');

    expectFieldError(note, message);
    http.expectNone(() => true);
  });

  it('posts the selected past local minute with an explicit offset and preserves the raw note', () => {
    const rawNote = '  First fictional line\nSecond fictional line  ';
    enter(date, pastMinute);
    enter(note, rawNote);

    const request = save();
    const timestamp = (request.request.body as { consultationDate: string }).consultationDate;
    expect(timestamp).toMatch(/^2026-02-02T09:15:00[+-]\d{2}:\d{2}$/);
    expect(Date.parse(timestamp)).toBe(new Date(2026, 1, 2, 9, 15).getTime());
    expect(request.request.body).toEqual({ consultationDate: timestamp, note: rawNote });
    request.flush(consultation, { status: 201, statusText: 'Created' });
  });

  it.each([
    ['empty', ''],
    ['Java whitespace only', ' \t\n\u001c'],
  ])('omits an optional note that is %s', (_case, value) => {
    enter(note, value);

    const request = save();
    expect(request.request.body).not.toHaveProperty('note');
    request.flush(consultation, { status: 201, statusText: 'Created' });
  });

  it('preserves a nonbreaking space that Java does not treat as blank', () => {
    const nonbreakingSpace = ' ';
    enter(note, nonbreakingSpace);

    const request = save();
    expect(request.request.body.note).toBe(nonbreakingSpace);
    request.flush(consultation, { status: 201, statusText: 'Created' });
  });

  it('locks the form and ignores repeated submits while awaiting confirmation', () => {
    const cancelled = vi.fn();
    const created = vi.fn();
    fixture.componentInstance.cancelled.subscribe(cancelled);
    fixture.componentInstance.created.subscribe(created);

    const request = save();
    expect(form.getAttribute('aria-busy')).toBe('true');
    expect(date.readOnly).toBe(true);
    expect(note.readOnly).toBe(true);
    expect(button('Saving…').disabled).toBe(true);
    expect(button('Cancel').disabled).toBe(true);

    click('Cancel');
    submit();
    http.expectNone(() => true);
    expect(cancelled).not.toHaveBeenCalled();
    expect(created).not.toHaveBeenCalled();

    request.flush(consultation, { status: 201, statusText: 'Created' });
    expect(created).toHaveBeenCalledExactlyOnceWith(patientId);
  });

  it('localizes known 400 field errors without showing technical response details', () => {
    enter(date, pastMinute);
    enter(note, 'Fictional note');

    save().flush(
      {
        code: 'INVALID_INPUT',
        message: 'Synthetic server detail',
        fieldErrors: {
          consultationDate: 'Synthetic rejected date',
          note: 'Synthetic rejected note',
          unexpected: 'Synthetic unknown field error',
        },
      },
      { status: 400, statusText: 'Bad Request' }
    );
    fixture.detectChanges();

    expectFieldError(date, 'Enter a valid date and time that is not in the future.');
    expectFieldError(note, 'Enter valid note text of at most 10,000 characters.');
    expect(view.textContent).not.toContain('Synthetic');
    expect(view.textContent).not.toContain('INVALID_INPUT');
    expect(date.value).toBe(pastMinute);
    expect(note.value).toBe('Fictional note');
  });

  it('shows a generic failure when a 400 has no recognized field error', () => {
    save().flush(
      { code: 'INVALID_INPUT', fieldErrors: { unexpected: 'Synthetic unknown field error' } },
      { status: 400, statusText: 'Bad Request' }
    );
    fixture.detectChanges();

    expect(view.querySelector('[role="alert"]')?.textContent?.trim()).toBe(
      'Could not save the consultation. Please try again.'
    );
    expect(view.textContent).not.toContain('Synthetic unknown field error');
    expect(button('Save consultation').disabled).toBe(false);
  });
});
