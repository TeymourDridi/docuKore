import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { WorkspaceTeamAccess } from '../../../layout/workspace-shell/workspace-team-access';
import { AuthService } from '../../../auth/auth.service';
import {
  Consultation,
  ConsultationPage,
  emptyConsultationClinicalFields,
} from '../consultation.model';
import {
  formatLocalDateTime,
  toOffsetDateTime,
} from '../patient-consultation-create/consultation-date-time';
import { supplyNativeDialogMethods } from '../record-deletion-dialog/native-dialog.testing';
import { PatientConsultationHistory } from './patient-consultation-history';

const patientId = '11111111-1111-4111-8111-111111111111';
const otherPatientId = '22222222-2222-4222-8222-222222222222';
const recent: Consultation = {
  ...emptyConsultationClinicalFields,
  id: '33333333-3333-4333-8333-333333333333',
  patientId,
  consultationDate: '2026-03-24T23:30:00.123456Z',
  note: 'First line\n<b>Second line</b>',
  createdAt: '2026-03-26T08:00:00Z',
  updatedAt: '2026-03-26T08:00:00Z',
};
const older: Consultation = {
  ...recent,
  id: '44444444-4444-4444-8444-444444444444',
  consultationDate: '2026-03-20T08:15:00Z',
  note: null,
  createdAt: '2026-03-27T08:00:00Z',
};
const emptyPage: ConsultationPage = {
  content: [],
  page: 0,
  size: 20,
  totalElements: 0,
  totalPages: 0,
};
const firstPage: ConsultationPage = {
  ...emptyPage,
  content: [recent, older],
  totalElements: 2,
  totalPages: 1,
};
const multiPage: ConsultationPage = {
  ...firstPage,
  content: Array.from({ length: 20 }, (_, index) => ({
    ...recent,
    id: `55555555-5555-4555-8555-${String(index).padStart(12, '0')}`,
  })),
  totalElements: 21,
  totalPages: 2,
};

describe('PatientConsultationHistory', () => {
  let fixture: ComponentFixture<PatientConsultationHistory>;
  let http: HttpTestingController;
  let i18n: LanguageService;
  let view: HTMLElement;
  const owner = signal(false);

  beforeEach(() => {
    vi.setSystemTime(new Date('2026-04-01T12:00:00Z'));
    owner.set(false);
    TestBed.configureTestingModule({
      imports: [PatientConsultationHistory],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: WorkspaceTeamAccess, useValue: { canManageTeam: owner } },
        { provide: AuthService, useValue: { account: () => ({ id: 'doctor' }) } },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    i18n = TestBed.inject(LanguageService);
    i18n.select('en');
    fixture = TestBed.createComponent(PatientConsultationHistory);
    fixture.componentRef.setInput('patientId', patientId);
    fixture.detectChanges();
    view = fixture.nativeElement;
  });

  afterEach(() => {
    vi.useRealTimers();
    http.verify();
    i18n.select('fr');
  });

  it('opens the selected saved consultation for an owner and cancels it on patient switch', () => {
    expectPage().flush(firstPage);
    fixture.componentRef.setInput('prescriptionPatient', 'Patient Exemple');
    fixture.detectChanges();
    expect(view.textContent).not.toContain('Create prescription');

    owner.set(true);
    fixture.detectChanges();
    const rows = view.querySelectorAll('.consultation');
    button('Create prescription', rows[1]).click();
    fixture.detectChanges();
    const contextUrl = `/api/patients/${patientId}/consultations/${older.id}/prescription-context`;
    const context = http.expectOne({ method: 'GET', url: contextUrl });
    expect(view.querySelector('app-prescription-job')?.textContent).toContain('Patient Exemple');
    expect(view.querySelector('app-prescription-job .rx-page')).toBeNull();

    fixture.componentRef.setInput('patientId', otherPatientId);
    fixture.detectChanges();
    expectPage(0, otherPatientId).flush(emptyPage);
    fixture.detectChanges();
    expect(context.cancelled).toBe(true);
    expect(view.querySelector('app-prescription-job')).toBeNull();
  });

  it('keeps a consultation prescription draft open when the history page changes', () => {
    expectPage().flush(multiPage);
    fixture.componentRef.setInput('prescriptionPatient', 'Patient Exemple');
    owner.set(true);
    fixture.detectChanges();
    button('Create prescription', view.querySelector('.consultation')!).click();
    fixture.detectChanges();
    http
      .expectOne(
        `/api/patients/${patientId}/consultations/${multiPage.content[0].id}/prescription-context`
      )
      .flush({ savedDesign: null, doctorFullName: 'Fiction' });
    fixture.detectChanges();
    const draft = view.querySelector<HTMLTextAreaElement>('app-prescription-job textarea')!;
    draft.value = 'Fictional draft';
    draft.dispatchEvent(new Event('input'));
    button('Next page').click();
    expectPage(1).flush({ ...multiPage, content: [older], page: 1 });
    fixture.detectChanges();
    expect(view.querySelector<HTMLTextAreaElement>('app-prescription-job textarea')?.value).toBe(
      'Fictional draft'
    );
  });

  it('confirms one deletion, then corrects an out-of-range history page and focuses the heading', () => {
    supplyNativeDialogMethods();
    expectPage().flush(multiPage);
    fixture.detectChanges();
    expect(view.querySelector('button.danger-outline')).toBeNull();
    fixture.componentRef.setInput('canDeleteRecords', true);
    fixture.detectChanges();
    button('Next page').click();
    expectPage(1).flush({ ...multiPage, content: [older], page: 1 });
    fixture.detectChanges();
    button('Delete permanently').click();
    fixture.detectChanges();
    const dialog = view.querySelector('dialog')!;
    const confirm = button('Delete permanently', dialog);
    const url = `/api/patients/${patientId}/consultations/${older.id}`;
    http.expectNone({ method: 'DELETE', url });
    confirm.click();
    confirm.click();
    const write = http.expectOne({ method: 'DELETE', url });
    expect(write.request.body).toBeNull();
    const escape = new Event('cancel', { cancelable: true });
    dialog.dispatchEvent(escape);
    fixture.detectChanges();
    expect(escape.defaultPrevented).toBe(true);
    expect(dialog.open).toBe(true);
    expect(write.cancelled).toBe(false);
    expect(view.querySelectorAll('.consultation')).toHaveLength(1);
    write.flush(null, { status: 204, statusText: 'No Content' });
    expectPage(1).flush({ ...emptyPage, page: 1, totalElements: 20, totalPages: 1 });
    expectPage(0).flush({ ...multiPage, totalElements: 20, totalPages: 1 });
    fixture.detectChanges();
    expect(view.querySelector('dialog')).toBeNull();
    expect(view.textContent).toContain('Consultation permanently deleted');
    expect(view.querySelectorAll('.consultation')).toHaveLength(20);
    expect(document.activeElement).toBe(view.querySelector('h2'));
  });

  function expectPage(page = 0, id = patientId) {
    return http.expectOne({
      method: 'GET',
      url: `/api/patients/${id}/consultations?page=${page}&size=20`,
    });
  }

  function button(label: string, scope: ParentNode = view): HTMLButtonElement {
    const result = Array.from(scope.querySelectorAll('button')).find(
      (candidate) => candidate.textContent?.trim() === label
    );
    if (!result) throw new Error(`Button not found: ${label}`);
    return result;
  }

  function editField<K extends 'input' | 'textarea'>(tag: K): HTMLElementTagNameMap[K] {
    const field = view
      .querySelector('app-patient-consultation-edit')
      ?.querySelector<HTMLElementTagNameMap[K]>(
        tag === 'textarea' ? 'textarea[formControlName="note"]' : 'input[type="datetime-local"]'
      );
    if (!field) throw new Error(`Editor field not found: ${tag}`);
    return field;
  }

  function changeField(field: HTMLInputElement | HTMLTextAreaElement, value: string): void {
    field.value = value;
    field.dispatchEvent(new Event('input'));
  }

  function expectUpdate(consultation: Consultation) {
    return http.expectOne({
      method: 'PATCH',
      url: `/api/patients/${patientId}/consultations/${consultation.id}`,
    });
  }

  function formatDate(language: string, consultation = recent): string {
    return new Intl.DateTimeFormat(language, {
      dateStyle: 'long',
      timeStyle: 'short',
      calendar: 'gregory',
    }).format(new Date(consultation.consultationDate));
  }

  it('shows loading, then displays encounter times in server order and renders notes as text', () => {
    expect(view.textContent).toContain('Loading consultations…');
    expect(view.querySelector('nav')).toBeNull();
    expectPage().flush(firstPage);
    fixture.detectChanges();

    expect(view.querySelector('h2')?.textContent?.trim()).toBe('Consultation history');
    const times = Array.from(view.querySelectorAll('time'));
    expect(times.map((time) => time.dateTime)).toEqual([
      recent.consultationDate,
      older.consultationDate,
    ]);
    expect(times[0].textContent?.trim()).toBe(formatDate('en'));
    const notes = Array.from(view.querySelectorAll('.note'));
    expect(notes.map((note) => note.textContent?.trim())).toEqual([
      recent.note,
      'No note recorded.',
    ]);
    expect(notes[0].querySelector('b')).toBeNull();
    expect(notes[0].getAttribute('dir')).toBe('auto');
    expect(view.textContent).toContain('2 consultations');
    expect(view.textContent).toContain('Page 1 of 1');
    expect(button('Previous page').disabled).toBe(true);
    expect(button('Next page').disabled).toBe(true);
  });

  it('shows only populated clinical details, with localized labels and unchanged legacy notes', () => {
    expectPage().flush({
      ...firstPage,
      content: [
        {
          ...recent,
          motif: 'Fictional review',
          symptoms: '<b>Plain text</b>',
          temperatureC: 0,
          weightKg: 62.35,
        },
        older,
      ],
    });
    fixture.detectChanges();
    const details = view.querySelectorAll('.clinical-details');
    expect(details).toHaveLength(1);
    expect(view.textContent).toContain('Fictional review');
    expect(details[0].textContent).toContain('Temperature');
    expect(details[0].textContent).toContain('0 °C');
    expect(details[0].textContent).toContain('<b>Plain text</b>');
    expect(details[0].querySelector('b')).toBeNull();
    expect(details[0].textContent).not.toContain('Heart rate');
    expect(view.querySelector('.note')?.textContent).toContain(recent.note!);
    i18n.select('fr');
    fixture.detectChanges();
    expect(view.textContent).toContain('Température');
    expect(view.textContent).toContain('62,35 kg');
    i18n.select('ar');
    fixture.detectChanges();
    expect(view.textContent).toContain('درجة الحرارة');
    expect(view.textContent).toContain('Fictional review');
  });

  it('shows a zero count and no pagination for an empty history', () => {
    expectPage().flush(emptyPage);
    fixture.detectChanges();

    expect(view.textContent).toContain('No consultations recorded.');
    expect(view.textContent).toContain('0 consultations');
    expect(view.querySelector('nav,ol')).toBeNull();
  });

  it('navigates using server pagination and ignores repeated clicks while loading', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    expect(view.textContent).toContain('21 consultations');
    expect(button('Previous page').disabled).toBe(true);
    const next = button('Next page');
    next.click();
    next.click();
    fixture.detectChanges();

    expect(view.textContent).toContain('Loading consultations…');
    expect(view.querySelector('time')).toBeNull();
    expectPage(1).flush({ ...multiPage, content: [older], page: 1 });
    fixture.detectChanges();
    expect(view.textContent).toContain('Page 2 of 2');
    expect(button('Next page').disabled).toBe(true);
    button('Previous page').click();
    expectPage(0).flush(multiPage);
    fixture.detectChanges();
    expect(view.textContent).toContain('Page 1 of 2');
  });

  it('distinguishes an unavailable page from empty history and returns to the last available page', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button('Next page').click();
    expectPage(1).flush({ ...firstPage, page: 1, content: [] });
    fixture.detectChanges();

    expect(view.textContent).toContain('This page is no longer available.');
    expect(view.textContent).not.toContain('No consultations recorded.');
    expect(view.textContent).not.toContain('Page 2 of 1');
    expect(view.textContent).toContain('2 consultations');
    expect(button('Next page').disabled).toBe(true);
    http.expectNone({ method: 'GET' });
    button('Previous page').click();
    expectPage(0).flush(firstPage);
    fixture.detectChanges();
    expect(view.textContent).toContain('Page 1 of 1');
  });

  it('shows a safe localized error and retries only the failed page', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button('Next page').click();
    expectPage(1).flush(
      { message: 'Fictional internal details' },
      { status: 403, statusText: 'Forbidden' }
    );
    i18n.select('fr');
    fixture.detectChanges();

    expect(view.querySelector('[role="alert"]')?.textContent).toContain(
      'Impossible de charger les consultations.'
    );
    expect(view.textContent).not.toContain('Fictional internal details');
    expect(view.querySelector('time,nav')).toBeNull();
    const retry = button('Réessayer');
    retry.click();
    retry.click();
    expectPage(1).flush({ ...multiPage, content: [older], page: 1 });
    fixture.detectChanges();
    expect(view.textContent).toContain('Page 2 sur 2');
  });

  it('cancels the old page on patient change and starts the new patient on page zero', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button('Next page').click();
    const oldPage = expectPage(1);

    fixture.componentRef.setInput('patientId', otherPatientId);
    fixture.detectChanges();
    expect(oldPage.cancelled).toBe(true);
    expect(view.querySelector('time')).toBeNull();
    expectPage(0, otherPatientId).flush(emptyPage);
    fixture.detectChanges();
    expect(view.textContent).toContain('No consultations recorded.');
  });

  it('updates French and Arabic display without refetching or changing the instant', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();

    i18n.select('fr');
    fixture.detectChanges();
    expect(view.textContent).toContain('Historique des consultations');
    expect(view.textContent).toContain(formatDate('fr'));
    const frenchEditLabel = button('Modifier', view.querySelector('ol > li')!).getAttribute(
      'aria-label'
    );
    expect(frenchEditLabel).toContain('Modifier');
    expect(frenchEditLabel).toContain(formatDate('fr'));
    expect(frenchEditLabel).not.toContain(formatDate('en'));

    i18n.select('ar');
    fixture.detectChanges();
    expect(view.ownerDocument.documentElement.dir).toBe('rtl');
    expect(view.textContent).toContain('سجل الاستشارات');
    expect(view.textContent).toContain('استشارتان');
    expect(view.textContent).toContain(new Intl.NumberFormat('ar').format(2));
    expect(view.textContent).toContain(formatDate('ar'));
    expect(view.querySelector('time')?.dateTime).toBe(recent.consultationDate);
    http.expectNone((request) => request.url.endsWith('/consultations'));
  });

  it('opens a new consultation alongside the existing history and cancels without a POST', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();

    button('New consultation').click();
    fixture.detectChanges();
    expect(view.querySelector('form')).not.toBeNull();
    expect(view.querySelectorAll('time')).toHaveLength(2);
    expect(view.textContent).toContain('2 consultations');
    const note = view.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')!;
    note.value = 'Fictional unsaved draft';
    note.dispatchEvent(new Event('input'));

    button('Cancel').click();
    fixture.detectChanges();
    expect(view.querySelector('form')).toBeNull();
    expect(view.ownerDocument.activeElement).toBe(button('New consultation'));
    button('New consultation').click();
    fixture.detectChanges();
    expect(view.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')?.value).toBe(
      ''
    );
    http.expectNone((request) => request.url.endsWith('/consultations'));
  });

  it('reloads page zero with the server count after saving from a later page', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button('Next page').click();
    expectPage(1).flush({ ...multiPage, content: [older], page: 1 });
    fixture.detectChanges();

    button('New consultation').click();
    fixture.detectChanges();
    button('Save consultation').click();
    const post = http.expectOne({
      method: 'POST',
      url: `/api/patients/${patientId}/consultations`,
    });
    const retrospective = {
      ...older,
      id: '66666666-6666-4666-8666-666666666666',
      consultationDate: '2026-03-19T08:15:00Z',
      note: 'Saved retrospective note',
    };
    expect(view.textContent).toContain('Page 2 of 2');
    http.expectNone((request) => request.method === 'GET');
    post.flush(retrospective, { status: 201, statusText: 'Created' });
    fixture.detectChanges();

    expect(view.querySelector('form')).toBeNull();
    expect(view.ownerDocument.activeElement).toBe(button('New consultation'));
    expect(view.textContent).toContain('Consultation recorded.');
    expect(view.textContent).not.toContain(retrospective.note);
    expectPage(0).flush({ ...multiPage, totalElements: 22 });
    fixture.detectChanges();

    expect(view.textContent).toContain('22 consultations');
    expect(view.textContent).toContain('Page 1 of 2');
    expect(view.querySelectorAll('time')).toHaveLength(20);
    expect(view.textContent).not.toContain(retrospective.note);
  });

  it('keeps a failed draft, retries it, and cancels an older page request when refreshing', () => {
    expectPage().flush(multiPage);
    fixture.detectChanges();
    button('New consultation').click();
    fixture.detectChanges();
    const date = view.querySelector<HTMLInputElement>('input[type="datetime-local"]')!;
    const note = view.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')!;
    date.value = '2025-11-27T08:30';
    date.dispatchEvent(new Event('input'));
    note.value = 'Fictional retry note\nSecond line';
    note.dispatchEvent(new Event('input'));
    const postRequest = { method: 'POST', url: `/api/patients/${patientId}/consultations` };
    button('Save consultation').click();
    const firstPost = http.expectOne(postRequest);
    firstPost.flush({ message: 'Fictional internal detail' }, { status: 500, statusText: 'Error' });
    fixture.detectChanges();

    expect(view.textContent).toContain('Could not save the consultation. Please try again.');
    expect(view.textContent).not.toContain('Fictional internal detail');
    expect(view.textContent).not.toContain('Consultation recorded.');
    expect(date.value).toBe('2025-11-27T08:30');
    expect(note.value).toBe('Fictional retry note\nSecond line');
    http.expectNone((request) => request.method === 'GET');

    button('Next page').click();
    const stalePage = expectPage(1);
    fixture.detectChanges();
    button('Save consultation').click();
    const retry = http.expectOne(postRequest);
    expect(retry.request.body).toEqual(firstPost.request.body);
    retry.flush(older, { status: 201, statusText: 'Created' });
    expect(stalePage.cancelled).toBe(true);
    expectPage().flush({ ...multiPage, totalElements: 22 });
    fixture.detectChanges();
    expect(view.querySelector('form')).toBeNull();
    expect(view.textContent).toContain('22 consultations');
  });

  it('localizes the creation action and form in the Arabic RTL layout', () => {
    expectPage().flush(emptyPage);
    i18n.select('fr');
    fixture.detectChanges();
    expect(button('Nouvelle consultation')).toBeDefined();

    i18n.select('ar');
    fixture.detectChanges();
    button('استشارة جديدة').click();
    fixture.detectChanges();
    expect(view.ownerDocument.documentElement.dir).toBe('rtl');
    expect(view.querySelector('h3')?.textContent).toContain('تسجيل استشارة');
    expect(view.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')?.dir).toBe(
      'auto'
    );
    expect(button('حفظ الاستشارة')).toBeDefined();
    http.expectNone((request) => request.url.endsWith('/consultations'));
  });

  it('prefills a single inline editor for the selected consultation without hiding the row', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();

    const rows = Array.from(view.querySelectorAll('ol > li'));
    expect(rows).toHaveLength(2);
    const editButtons = rows.map((row) => button('Edit', row));
    for (const [index, consultation] of firstPage.content.entries()) {
      expect(editButtons[index].getAttribute('aria-label')).toContain('Edit');
      expect(editButtons[index].getAttribute('aria-label')).toContain(
        formatDate('en', consultation)
      );
    }

    editButtons[0].click();
    fixture.detectChanges();

    const editors = view.querySelectorAll('app-patient-consultation-edit');
    expect(editors).toHaveLength(1);
    const editor = editors[0];
    expect(rows[0].contains(editor)).toBe(true);
    expect(rows[0].querySelector('time')?.dateTime).toBe(recent.consultationDate);
    expect(rows[0].querySelector('.note')).toBeNull();
    const date = editor.querySelector<HTMLInputElement>('input[type="datetime-local"]')!;
    const note = editor.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')!;
    expect(date.value).toBe(formatLocalDateTime(new Date(recent.consultationDate)));
    expect(note.value).toBe(recent.note);
    expect(date.labels?.item(0)?.textContent).toContain('Consultation date and time');
    expect(note.labels?.item(0)?.textContent).toContain('Consultation note (optional)');
    expect(button('Save changes')).toBeDefined();
    expect(button('Cancel')).toBeDefined();
    http.expectNone(() => true);
  });

  it('switches to another row, discards unsaved changes and restores focus on cancel', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();
    const [recentRow, olderRow] = view.querySelectorAll('ol > li');

    button('Edit', recentRow).click();
    fixture.detectChanges();
    changeField(editField('textarea'), 'Unsaved note for the first consultation');

    button('Edit', olderRow).click();
    fixture.detectChanges();
    expect(view.querySelectorAll('app-patient-consultation-edit')).toHaveLength(1);
    expect(olderRow.querySelector('app-patient-consultation-edit')).not.toBeNull();
    expect(editField('input').value).toBe(formatLocalDateTime(new Date(older.consultationDate)));
    expect(editField('textarea').value).toBe('');

    button('Cancel', olderRow).click();
    fixture.detectChanges();
    expect(view.querySelector('app-patient-consultation-edit')).toBeNull();
    expect(view.ownerDocument.activeElement).toBe(button('Edit', olderRow));

    button('Edit', recentRow).click();
    fixture.detectChanges();
    expect(editField('textarea').value).toBe(recent.note);
    http.expectNone(() => true);
  });

  it('refreshes the same later page in server order even when the edited row moved off it', () => {
    const olderStill = {
      ...older,
      id: '66666666-6666-4666-8666-666666666666',
      consultationDate: '2026-03-18T08:15:00Z',
      note: 'Another consultation on page two',
    };
    const shifted = {
      ...multiPage.content[19],
      consultationDate: '2026-03-23T08:15:00Z',
      note: 'Shifted from page one',
    };
    expectPage().flush({
      ...multiPage,
      content: [...multiPage.content.slice(0, 19), shifted],
      totalElements: 22,
    });
    fixture.detectChanges();
    button('Next page').click();
    const secondPage = { ...multiPage, page: 1, totalElements: 22, content: [older, olderStill] };
    expectPage(1).flush(secondPage);
    fixture.detectChanges();

    const [selectedRow, otherRow] = view.querySelectorAll('ol > li');
    button('Edit', selectedRow).click();
    fixture.detectChanges();
    const nextDate = '2026-03-28T12:00';
    const nextNote = 'Updated note now on page one';
    changeField(editField('input'), nextDate);
    changeField(editField('textarea'), nextNote);
    const save = button('Save changes');
    save.click();
    save.click();
    const update = expectUpdate(older);
    expect(update.request.body).toEqual({
      consultationDate: toOffsetDateTime(new Date(nextDate)),
      note: nextNote,
    });
    fixture.detectChanges();
    const switchRow = button('Edit', otherRow);
    const previous = button('Previous page');
    expect(switchRow.disabled).toBe(true);
    expect(previous.disabled).toBe(true);
    switchRow.click();
    previous.click();
    fixture.detectChanges();
    expect(selectedRow.querySelector('app-patient-consultation-edit')).not.toBeNull();
    expect(selectedRow.querySelector('time')?.dateTime).toBe(older.consultationDate);
    expect(view.textContent).not.toContain('Consultation updated.');
    http.expectNone(() => true);

    update.flush({ ...older, consultationDate: new Date(nextDate).toISOString(), note: nextNote });
    fixture.detectChanges();
    expect(view.querySelector('app-patient-consultation-edit')).toBeNull();
    expect(view.ownerDocument.activeElement).toBe(view.querySelector('h2'));
    expect(view.textContent).toContain('Consultation updated.');
    expectPage(1).flush({ ...secondPage, content: [shifted, olderStill] });
    fixture.detectChanges();

    expect(view.textContent).toContain('Page 2 of 2');
    expect(view.textContent).toContain('22 consultations');
    expect(view.textContent).not.toContain(nextNote);
    expect(Array.from(view.querySelectorAll('time'), (time) => time.dateTime)).toEqual([
      shifted.consultationDate,
      olderStill.consultationDate,
    ]);
    expect(view.querySelector('.note')?.textContent?.trim()).toBe(shifted.note);
  });

  it('automatically requests the last available page when the updated page no longer exists', () => {
    const threePages = { ...multiPage, totalElements: 41, totalPages: 3 };
    expectPage().flush(threePages);
    fixture.detectChanges();
    button('Next page').click();
    expectPage(1).flush({ ...threePages, page: 1 });
    fixture.detectChanges();
    button('Next page').click();
    expectPage(2).flush({ ...threePages, page: 2, content: [older] });
    fixture.detectChanges();

    button('Edit').click();
    fixture.detectChanges();
    const nextNote = 'Edited just before the page count changed';
    changeField(editField('textarea'), nextNote);
    button('Save changes').click();
    expectUpdate(older).flush({ ...older, note: nextNote });
    expectPage(2).flush({ ...multiPage, page: 2, content: [] });
    fixture.detectChanges();
    expect(view.textContent).not.toContain('This page is no longer available.');
    expectPage(1).flush({ ...multiPage, page: 1, content: [{ ...older, note: nextNote }] });
    fixture.detectChanges();
    expect(view.textContent).toContain('Page 2 of 2');
    expect(view.textContent).toContain('Consultation updated.');
    expect(view.querySelector('.note')?.textContent?.trim()).toBe(nextNote);
  });

  it('keeps the success message and retries only history when the post-save refresh fails', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();
    button('Edit').click();
    fixture.detectChanges();
    const note = 'Fictional revised note';
    changeField(editField('textarea'), note);
    button('Save changes').click();
    expectUpdate(recent).flush({ ...recent, note });
    expectPage().flush(null, { status: 503, statusText: 'Service Unavailable' });
    fixture.detectChanges();

    expect(view.querySelector('app-patient-consultation-edit')).toBeNull();
    expect(view.textContent).toContain('Consultation updated.');
    expect(view.textContent).toContain('Consultations could not be loaded.');
    button('Try again').click();
    expectPage().flush({ ...firstPage, content: [{ ...recent, note }, older] });
    fixture.detectChanges();
    expect(view.querySelector('.note')?.textContent?.trim()).toBe(note);
    http.expectNone((request) => request.method === 'PATCH');
  });

  it('localizes the edit controls and note direction in the Arabic RTL layout', () => {
    expectPage().flush(firstPage);
    i18n.select('ar');
    fixture.detectChanges();
    button('تعديل').click();
    fixture.detectChanges();

    const editor = view.querySelector('app-patient-consultation-edit')!;
    expect(view.ownerDocument.documentElement.dir).toBe('rtl');
    expect(editor.querySelector('h4')?.textContent?.trim()).toBe('تعديل الاستشارة');
    expect(editor.querySelector<HTMLTextAreaElement>('textarea[formControlName="note"]')?.dir).toBe(
      'auto'
    );
    expect(button('حفظ التغييرات', editor)).toBeDefined();
  });

  it('cancels the pending edit when navigating to another patient', () => {
    expectPage().flush(firstPage);
    fixture.detectChanges();
    button('Edit').click();
    fixture.detectChanges();
    changeField(editField('textarea'), 'Draft from the previous patient');
    button('Save changes').click();
    const update = expectUpdate(recent);

    fixture.componentRef.setInput('patientId', otherPatientId);
    fixture.detectChanges();
    expect(update.cancelled).toBe(true);
    expect(view.querySelector('app-patient-consultation-edit')).toBeNull();
    expectPage(0, otherPatientId).flush(emptyPage);
    fixture.detectChanges();
    expect(view.textContent).toContain('No consultations recorded.');
    expect(view.textContent).not.toContain('Consultation updated.');
    expect(view.textContent).not.toContain('Draft from the previous patient');
  });

  it('uses the English singular for one consultation', () => {
    expectPage().flush({ ...firstPage, content: [recent], totalElements: 1 });
    fixture.detectChanges();
    expect(view.querySelector('.count')?.textContent?.trim()).toBe('1 consultation');
  });
});
