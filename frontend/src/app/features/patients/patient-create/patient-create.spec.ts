import { HttpErrorResponse } from '@angular/common/http';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { Subject, of, throwError } from 'rxjs';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { PatientApi } from '../patient-api';
import { PatientList } from '../patient-list/patient-list';
import { PatientDetail, PatientPage } from '../patient.model';

const newPatient: PatientDetail = {
  id: '11111111-1111-4111-8111-111111111111',
  patientNumber: 'P-000123',
  firstName: 'Example',
  familyName: 'Patient',
  phone: ' 22  34 56 78 ',
  dateOfBirth: null,
  initialNote: null,
  createdAt: '2024-06-15T12:00:00Z',
};
const emptyPage: PatientPage = {
  content: [],
  page: 0,
  size: 20,
  totalElements: 0,
  totalPages: 0,
};

function httpError(status: number, error?: unknown): HttpErrorResponse {
  return new HttpErrorResponse({ status, error });
}

describe('Patient creation in the directory', () => {
  let fixture: ComponentFixture<PatientList>;
  let view: HTMLElement;
  const listPatients = vi.fn<PatientApi['listPatients']>();
  const createPatient = vi.fn<PatientApi['createPatient']>();

  beforeEach(() => {
    listPatients.mockReset().mockReturnValue(of(emptyPage));
    createPatient.mockReset().mockReturnValue(of(newPatient));
    TestBed.configureTestingModule({
      imports: [PatientList],
      providers: [
        provideRouter([]),
        { provide: PatientApi, useValue: { listPatients, createPatient } },
      ],
    });
    TestBed.inject(LanguageService).select('en');
    fixture = TestBed.createComponent(PatientList);
    view = fixture.nativeElement;
    fixture.detectChanges();
  });

  afterEach(() => {
    TestBed.inject(LanguageService).select('fr');
    vi.useRealTimers();
  });

  function button(text: string): HTMLButtonElement {
    const match = Array.from(view.querySelectorAll('button')).find(
      (candidate) => candidate.textContent?.trim() === text
    );
    if (!match) throw new Error(`Button not found: ${text}`);
    return match;
  }

  function click(text: string): void {
    button(text).click();
    fixture.detectChanges();
  }

  function field(name: string): HTMLInputElement | HTMLTextAreaElement {
    const match = view.querySelector<HTMLInputElement | HTMLTextAreaElement>(`[name="${name}"]`);
    if (!match) throw new Error(`Field not found: ${name}`);
    return match;
  }

  function enter(input: HTMLInputElement | HTMLTextAreaElement, value: string): void {
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function enterRequiredFields(): void {
    enter(field('firstName'), '  Example ');
    enter(field('familyName'), ' Patient  ');
    enter(field('phone'), ' 22  34 56 78 ');
  }

  function fieldError(name: string): string | null | undefined {
    const errorId = field(name).getAttribute('aria-describedby');
    return errorId ? view.querySelector(`#${errorId}`)?.textContent?.trim() : null;
  }

  it('opens a blank labelled form with focus on the first field and restores focus on cancel', async () => {
    expect(view.querySelector('form')).toBeNull();
    click('New patient');
    await fixture.whenStable();
    expect(document.activeElement).toBe(field('firstName'));
    expect(field('firstName').labels?.[0].textContent).toContain('First name');
    expect(field('firstName').value).toBe('');
    enter(field('firstName'), 'Unsaved');
    click('Cancel');
    expect(view.querySelector('form')).toBeNull();
    expect(document.activeElement).toBe(button('New patient'));
    expect(createPatient).not.toHaveBeenCalled();
    click('New patient');
    expect(field('firstName').value).toBe('');
  });

  it('shows field errors without making an API call when the required fields are empty', () => {
    click('New patient');
    click('Create patient');
    expect(fieldError('firstName')).toBe('This field is required.');
    expect(fieldError('familyName')).toBe('This field is required.');
    expect(fieldError('phone')).toBe('A phone number is required.');
    expect(field('firstName').getAttribute('aria-invalid')).toBe('true');
    expect(fieldError('dateOfBirth')).toBeNull();
    expect(fieldError('initialNote')).toBeNull();
    expect(createPatient).not.toHaveBeenCalled();
  });

  it('rejects whitespace-only names and phone', () => {
    click('New patient');
    enter(field('firstName'), '   ');
    enter(field('familyName'), '   ');
    enter(field('phone'), '   ');
    click('Create patient');
    expect(fieldError('firstName')).toBe('This field is required.');
    expect(fieldError('familyName')).toBe('This field is required.');
    expect(fieldError('phone')).toBe('A phone number is required.');
    expect(createPatient).not.toHaveBeenCalled();
  });

  it('checks backend text length limits and rejects a future birth date', () => {
    click('New patient');
    enter(field('firstName'), 'A'.repeat(256));
    enter(field('familyName'), 'B'.repeat(256));
    enter(field('phone'), ` ${'1'.repeat(254)} `);
    enter(field('dateOfBirth'), '9999-12-31');
    enter(field('initialNote'), 'N'.repeat(10_001));
    click('Create patient');
    expect(fieldError('firstName')).toContain('255');
    expect(fieldError('familyName')).toContain('255');
    expect(fieldError('phone')).toContain('255');
    expect(fieldError('dateOfBirth')).toContain('future');
    expect(fieldError('initialNote')).toContain('10,000');
    expect(createPatient).not.toHaveBeenCalled();
  });

  it('trims names, preserves the phone as entered and omits blank optional fields', () => {
    click('New patient');
    enterRequiredFields();
    enter(field('initialNote'), '   ');
    click('Create patient');
    expect(createPatient).toHaveBeenCalledExactlyOnceWith({
      firstName: 'Example',
      familyName: 'Patient',
      phone: ' 22  34 56 78 ',
    });
  });

  it('passes the calendar date as entered and keeps multiline notes', () => {
    click('New patient');
    enterRequiredFields();
    enter(field('dateOfBirth'), '2000-02-29');
    enter(field('initialNote'), '  First line\nSecond line  ');
    click('Create patient');
    expect(createPatient).toHaveBeenCalledExactlyOnceWith({
      firstName: 'Example',
      familyName: 'Patient',
      phone: ' 22  34 56 78 ',
      dateOfBirth: '2000-02-29',
      initialNote: 'First line\nSecond line',
    });
  });

  it('keeps the form open and prevents another submission while saving', () => {
    const pending = new Subject<PatientDetail>();
    createPatient.mockReturnValue(pending);
    click('New patient');
    enterRequiredFields();
    click('Create patient');
    expect(view.querySelector('form')?.getAttribute('aria-busy')).toBe('true');
    expect(button('Creating…').disabled).toBe(true);
    view.querySelector('form')?.dispatchEvent(new Event('submit', { cancelable: true }));
    expect(createPatient).toHaveBeenCalledTimes(1);
    expect(listPatients).toHaveBeenCalledTimes(1);
    expect(view.textContent).not.toContain('Patient created successfully.');
  });

  it('on confirmation clears search, resets pagination, and displays the refreshed API row', async () => {
    vi.useFakeTimers();
    const search = view.querySelector<HTMLInputElement>('input[type="search"]')!;
    const filteredPage = { ...emptyPage, totalElements: 24, totalPages: 2 };
    listPatients.mockReturnValueOnce(of(filteredPage));
    enter(search, 'Different');
    await vi.advanceTimersByTimeAsync(300);
    fixture.detectChanges();
    listPatients.mockReturnValueOnce(of({ ...filteredPage, page: 1 }));
    click('Next page');
    expect(listPatients).toHaveBeenLastCalledWith({ page: 1, search: 'Different' });
    expect(view.textContent).toContain('Page 2 of 2');

    const creation = new Subject<PatientDetail>();
    const refresh = new Subject<PatientPage>();
    createPatient.mockReturnValue(creation);
    listPatients.mockReturnValueOnce(refresh);
    click('New patient');
    enterRequiredFields();
    click('Create patient');
    expect(listPatients).toHaveBeenCalledTimes(3);
    creation.next(newPatient);
    creation.complete();
    fixture.detectChanges();

    expect(view.querySelector('form')).toBeNull();
    expect(document.activeElement).toBe(button('New patient'));
    expect(view.textContent).toContain('Patient created successfully.');
    expect(search.value).toBe('');
    expect(listPatients).toHaveBeenCalledTimes(4);
    expect(listPatients).toHaveBeenLastCalledWith({});
    expect(view.querySelector('tbody tr')).toBeNull();

    const directoryPatient = { ...newPatient, phone: '+21622345678' };
    refresh.next({ ...emptyPage, content: [directoryPatient], totalElements: 25, totalPages: 2 });
    refresh.complete();
    fixture.detectChanges();
    expect(view.querySelector('tbody tr')?.textContent).toContain('P-000123');
    expect(view.querySelector('tbody tr')?.textContent).toContain(directoryPatient.phone);
    expect(view.textContent).toContain('Page 1 of 2');
  });

  it('replaces a pending debounced search when creation succeeds', async () => {
    vi.useFakeTimers();
    click('New patient');
    enterRequiredFields();
    enter(view.querySelector<HTMLInputElement>('input[type="search"]')!, 'Pending');
    click('Create patient');
    expect(listPatients).toHaveBeenCalledTimes(2);
    expect(listPatients).toHaveBeenLastCalledWith({});
    await vi.advanceTimersByTimeAsync(300);
    expect(listPatients).toHaveBeenCalledTimes(2);
  });

  it('localizes backend field errors without exposing the response text and clears them on edit', () => {
    createPatient.mockReturnValueOnce(
      throwError(() =>
        httpError(400, {
          code: 'INVALID_INPUT',
          message: 'Untranslated server details',
          fieldErrors: { phone: 'Untranslated phone error', extra: 'Unexpected field' },
        })
      )
    );
    click('New patient');
    enterRequiredFields();
    click('Create patient');
    expect(fieldError('phone')).toContain('Enter a valid phone number');
    expect(view.textContent).not.toContain('Untranslated');
    expect(view.textContent).not.toContain('Unexpected field');
    expect(field('phone').value).toBe(' 22  34 56 78 ');
    enter(field('phone'), '+33 1 23 45 67 89');
    expect(fieldError('phone')).toBeNull();
    click('Create patient');
    expect(createPatient).toHaveBeenCalledTimes(2);
    expect(view.querySelector('form')).toBeNull();
  });

  it('shows a duplicate phone conflict next to the phone field', () => {
    createPatient.mockReturnValueOnce(throwError(() => httpError(409, { code: 'PHONE_CONFLICT' })));
    click('New patient');
    enterRequiredFields();
    click('Create patient');
    expect(fieldError('phone')).toContain('already in use');
    expect(listPatients).toHaveBeenCalledTimes(1);
  });

  it.each([
    [500, 'The patient could not be created.'],
    [400, 'Some fields are not valid.'],
    [0, 'The connection was interrupted.'],
  ])('preserves all values and allows retry after HTTP status %i', (status, message) => {
    createPatient.mockReturnValueOnce(throwError(() => httpError(status)));
    click('New patient');
    enterRequiredFields();
    enter(field('dateOfBirth'), '2000-02-29');
    enter(field('initialNote'), 'Synthetic note');
    click('Create patient');
    expect(view.querySelector('[role="alert"]')?.textContent).toContain(message);
    expect(field('firstName').value).toBe('  Example ');
    expect(field('familyName').value).toBe(' Patient  ');
    expect(field('phone').value).toBe(' 22  34 56 78 ');
    expect(field('dateOfBirth').value).toBe('2000-02-29');
    expect(field('initialNote').value).toBe('Synthetic note');
    expect(listPatients).toHaveBeenCalledTimes(1);
    click('Create patient');
    expect(createPatient).toHaveBeenCalledTimes(2);
    expect(view.querySelector('form')).toBeNull();
  });

  it('uses the French and Arabic dictionaries and inherits RTL direction', () => {
    const i18n = TestBed.inject(LanguageService);
    i18n.select('fr');
    fixture.detectChanges();
    click('Nouveau patient');
    expect(field('firstName').labels?.[0].textContent).toContain('Prénom');
    i18n.select('ar');
    fixture.detectChanges();
    expect(document.documentElement.dir).toBe('rtl');
    expect(field('firstName').labels?.[0].textContent).toContain('الاسم الأول');
    expect(field('phone').getAttribute('dir')).toBe('ltr');
    click('إنشاء المريض');
    expect(fieldError('firstName')).toBe('هذا الحقل مطلوب.');
  });
});
