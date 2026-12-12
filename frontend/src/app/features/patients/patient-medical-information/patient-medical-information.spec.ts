import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { supplyNativeDialogMethods } from '../record-deletion-dialog/native-dialog.testing';
import { PatientMedicalInformation } from './patient-medical-information';

const patientId = '11111111-1111-4111-8111-111111111111';
const conditionsUrl = `/api/patients/${patientId}/conditions`;
const allergiesUrl = `/api/patients/${patientId}/allergies`;
const recorded = {
  patientId,
  isActive: true,
  createdAt: '2025-01-01T00:00:00Z',
  updatedAt: '2025-01-01T00:00:00Z',
};
const condition = {
  ...recorded,
  id: '22222222-2222-4222-8222-222222222222',
  conditionName: 'Fictional condition A',
  note: 'Fictional note',
};
const allergy = {
  ...recorded,
  id: '33333333-3333-4333-8333-333333333333',
  allergenType: 'FOOD',
  allergenName: 'Fictional allergen A',
  reactionSeverity: 'UNKNOWN',
  reactionDescription: 'Fictional reaction',
  onsetDate: '2020-02-29',
  notes: 'Fictional legacy notes',
  verifiedBy: null,
  verifiedAt: null,
};

describe('Patient medical information', () => {
  let fixture: ComponentFixture<PatientMedicalInformation>;
  let http: HttpTestingController;
  let root: HTMLElement;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    TestBed.inject(LanguageService).select('en');
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
    TestBed.inject(LanguageService).select('fr');
  });

  function init(kind: 'allergy' | 'condition', rows: object[] = []): void {
    fixture = TestBed.createComponent(PatientMedicalInformation);
    fixture.componentRef.setInput('kind', kind);
    fixture.componentRef.setInput('patientId', patientId);
    root = fixture.nativeElement;
    fixture.detectChanges();
    http
      .expectOne({ method: 'GET', url: kind === 'allergy' ? allergiesUrl : conditionsUrl })
      .flush(rows);
    fixture.detectChanges();
  }

  function click(label: string, within = root): void {
    const button = Array.from(within.querySelectorAll('button')).find(
      (item) =>
        item.firstChild?.textContent?.trim() === label || item.getAttribute('aria-label') === label
    );
    if (!button) throw new Error(`Button not found: ${label}`);
    button.click();
    fixture.detectChanges();
  }

  function openDetails(): void {
    const details = root.querySelector<HTMLDetailsElement>('details.entry-details')!;
    if (!details.open) details.querySelector('summary')!.click();
    fixture.detectChanges();
  }

  function lines(): HTMLElement[] {
    return Array.from(root.querySelectorAll('form fieldset'));
  }

  function enter(name: string, value: string, row = 0): void {
    const control = lines()[row].querySelector<HTMLInputElement | HTMLSelectElement>(
      `[name="${name}"]`
    );
    if (!control) throw new Error(`Field not found: ${name}`);
    control.value = value;
    control.dispatchEvent(
      new Event(control.tagName === 'SELECT' ? 'change' : 'input', { bubbles: true })
    );
    fixture.detectChanges();
  }

  function name(row = 0): HTMLInputElement {
    return lines()[row].querySelector<HTMLInputElement>('[role="combobox"]')!;
  }

  function enterName(value: string, row = 0): void {
    const input = name(row);
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  it.each(['allergy', 'condition'] as const)(
    'deletes a saved inactive %s without discarding a draft or a sibling',
    (kind) => {
      supplyNativeDialogMethods();
      const item = kind === 'allergy' ? allergy : condition;
      const url = kind === 'allergy' ? allergiesUrl : conditionsUrl;
      const sibling = { ...item, id: '44444444-4444-4444-8444-444444444444' };
      init(kind, [{ ...item, isActive: false }, sibling]);
      expect(root.querySelector('button.danger-outline')).toBeNull();
      fixture.componentRef.setInput('canDeleteRecords', true);
      fixture.detectChanges();
      click(kind === 'allergy' ? 'Add an allergy' : 'Add a chronic condition');
      enterName('Fictional draft');
      openDetails();
      const history = root.querySelector<HTMLDetailsElement>('details.inactive-history')!;
      history.open = true;
      click('Delete permanently', history);
      const dialog = root.querySelector('dialog')!;
      click('Delete permanently', dialog);
      const write = http.expectOne({ method: 'DELETE', url: `${url}/${item.id}` });
      expect(write.request.body).toBeNull();
      expect(root.querySelectorAll('li.entry')).toHaveLength(2);
      write.flush(null, { status: 204, statusText: 'No Content' });
      fixture.detectChanges();
      expect(root.querySelectorAll('li.entry')).toHaveLength(1);
      expect(name().value).toBe('Fictional draft');
      expect(root.textContent).toContain('Record permanently deleted');
      http.expectOne({ method: 'GET', url }).flush([sibling]);
      fixture.detectChanges();
      expect(root.querySelectorAll('li.entry')).toHaveLength(1);
    }
  );

  it('labels each active allergy with its recorded severity and keeps detailed history available', () => {
    const severities = ['UNKNOWN', 'MILD', 'MODERATE', 'SEVERE', 'LIFE_THREATENING'];
    init(
      'allergy',
      severities.map((reactionSeverity, index) => ({
        ...allergy,
        id: String(index),
        reactionSeverity,
      }))
    );
    const labels = root.querySelectorAll<HTMLElement>('.active-summary [data-severity]');
    expect(Array.from(labels, (label) => label.dataset['severity'])).toEqual(severities);
    expect(Array.from(labels, (label) => label.textContent)).toEqual(
      ['Unknown', 'Mild', 'Moderate', 'Severe', 'Life-threatening'].map((value) =>
        expect.stringContaining(value)
      )
    );
    const first = labels[0];
    expect(first.textContent).toContain('Allergen type: Food');
    expect(first.textContent).toContain('Severity: Unknown');
    expect(Array.from(first.querySelectorAll('strong'), (node) => node.textContent)).toEqual([
      allergy.allergenName,
      allergy.reactionDescription,
    ]);
    const details = root.querySelector<HTMLDetailsElement>('details.entry-details')!;
    expect(details.open).toBe(false);
    details.querySelector('summary')!.click();
    expect(details.open).toBe(true);
    expect(details.querySelectorAll('li.entry')).toHaveLength(5);
    http.expectNone({ method: 'GET', url: allergiesUrl });
  });

  it('shows a French denial without removing the allergy or disabling its reversible deactivation', () => {
    supplyNativeDialogMethods();
    init('allergy', [allergy]);
    fixture.componentRef.setInput('canDeleteRecords', true);
    fixture.detectChanges();
    openDetails();
    click('Delete permanently');
    const dialog = root.querySelector('dialog')!;
    click('Delete permanently', dialog);
    http
      .expectOne({ method: 'DELETE', url: `${allergiesUrl}/${allergy.id}` })
      .flush({ message: 'private failure details' }, { status: 403, statusText: 'Forbidden' });
    TestBed.inject(LanguageService).select('fr');
    fixture.detectChanges();
    expect(dialog.querySelector('[role="alert"]')?.textContent).toContain(
      'Vous n’avez pas l’autorisation'
    );
    expect(dialog.textContent).not.toContain('private failure details');
    click('Annuler', dialog);
    expect(root.querySelector('li.entry')?.textContent).toContain(allergy.allergenName);
    expect(
      Array.from(root.querySelectorAll<HTMLButtonElement>('li.entry button')).find((button) =>
        button.textContent?.includes('Désactiver')
      )?.disabled
    ).toBe(false);
    http.expectNone({ method: 'GET', url: allergiesUrl });
  });

  it('creates a manually entered condition, preserving internal spaces and showing the persisted response', () => {
    init('condition');
    click('Add a chronic condition');
    expect(root.querySelector('input[type="date"]')).toBeNull();
    enterName('  Fictional  condition A  ');
    click('Save');
    const request = http.expectOne({ method: 'POST', url: conditionsUrl });
    expect(request.request.body).toEqual({ conditionName: 'Fictional  condition A' });
    click('Save');
    http.expectNone({ method: 'POST', url: conditionsUrl });
    request.flush(
      { ...condition, conditionName: 'Fictional persisted condition' },
      { status: 201, statusText: 'Created' }
    );
    fixture.detectChanges();
    expect(root.querySelector('.active-summary')?.textContent).toContain(
      'Fictional persisted condition'
    );
    expect(root.textContent).not.toContain('Fictional  condition A');
    http
      .expectOne({ method: 'GET', url: conditionsUrl })
      .flush([{ ...condition, conditionName: 'Fictional persisted condition' }]);
  });

  it('keeps independent allergy dates and retries only unsaved lines after a partial failure', () => {
    init('allergy');
    click('Add an allergy');
    enterName('Fictional allergen A');
    enter('allergenType', 'FOOD');
    enter('onsetDate', '2020-02-29');
    lines()[0].querySelector<HTMLButtonElement>('button.add-line')!.click();
    fixture.detectChanges();
    enterName('Fictional allergen B', 1);
    enter('allergenType', 'DRUG', 1);
    enter('onsetDate', '2021-03-14', 1);
    click('Save');
    const first = http.expectOne({ method: 'POST', url: allergiesUrl });
    expect(first.request.body).toEqual({
      allergenType: 'FOOD',
      allergenName: 'Fictional allergen A',
      reactionSeverity: 'UNKNOWN',
      onsetDate: '2020-02-29',
    });
    first.flush(allergy, { status: 201, statusText: 'Created' });
    const second = http.expectOne({ method: 'POST', url: allergiesUrl });
    expect(second.request.body).toEqual({
      allergenType: 'DRUG',
      allergenName: 'Fictional allergen B',
      reactionSeverity: 'UNKNOWN',
      onsetDate: '2021-03-14',
    });
    second.flush({ message: 'Internal error' }, { status: 500, statusText: 'Error' });
    http.expectOne({ method: 'GET', url: allergiesUrl }).flush([allergy]);
    fixture.detectChanges();
    expect(root.textContent).toContain('Fictional allergen A');
    expect(root.textContent).not.toContain('Internal error');
    expect(lines()).toHaveLength(1);
    expect(name().value).toBe('Fictional allergen B');
    expect(lines()[0].querySelector<HTMLInputElement>('input[type="date"]')?.value).toBe(
      '2021-03-14'
    );

    click('Save');
    const retry = http.expectOne({ method: 'POST', url: allergiesUrl });
    expect(retry.request.body).toEqual(second.request.body);
    const saved = { ...allergy, id: '44444444-4444-4444-8444-444444444444', ...retry.request.body };
    retry.flush(saved, { status: 201, statusText: 'Created' });
    http.expectNone({ method: 'POST', url: allergiesUrl });
    http.expectOne({ method: 'GET', url: allergiesUrl }).flush([saved, allergy]);
    fixture.detectChanges();
    expect(lines()).toHaveLength(0);
    expect(root.textContent).toContain('Fictional allergen B');
  });

  it('refreshes suggestions after a creation without resubmitting the saved name', () => {
    vi.useFakeTimers();
    try {
      init('condition');
      click('Add a chronic condition');
      enterName('Fictional condition A');
      lines()[0].querySelector<HTMLButtonElement>('button.add-line')!.click();
      fixture.detectChanges();
      name(1).focus();
      enterName('Fict', 1);
      vi.advanceTimersByTime(180);
      const suggestion = '/api/patients/condition-name-suggestions?q=Fict&lang=en';
      http.expectOne(suggestion).flush([]);
      click('Save');
      http.expectOne({ method: 'POST', url: conditionsUrl }).flush(condition);
      const unsaved = http.expectOne({ method: 'POST', url: conditionsUrl });
      expect(unsaved.request.body).toEqual({ conditionName: 'Fict' });
      unsaved.flush(null, { status: 500, statusText: 'Error' });
      http.expectOne({ method: 'GET', url: conditionsUrl }).flush([condition]);
      fixture.detectChanges();
      name().focus();
      vi.advanceTimersByTime(180);
      http.expectOne(suggestion).flush([condition.conditionName]);
      fixture.detectChanges();
      expect(root.querySelector('[role="option"]')?.textContent?.trim()).toBe(
        condition.conditionName
      );
      http.expectNone({ method: 'POST', url: conditionsUrl });
    } finally {
      vi.useRealTimers();
    }
  });

  it('does not offer creation when the section cannot be read', () => {
    fixture = TestBed.createComponent(PatientMedicalInformation);
    fixture.componentRef.setInput('kind', 'condition');
    fixture.componentRef.setInput('patientId', patientId);
    root = fixture.nativeElement;
    fixture.detectChanges();
    http.expectOne({ method: 'GET', url: conditionsUrl }).flush(null, {
      status: 403,
      statusText: 'Forbidden',
    });
    fixture.detectChanges();
    expect(root.querySelector('[role="alert"]')?.textContent).toContain(
      'You do not have access to this medical information.'
    );
    expect(root.textContent).not.toContain('Add a chronic condition');
  });

  it('shows a safe denial and keeps the draft after a forbidden write', () => {
    init('condition');
    click('Add a chronic condition');
    enterName('Fictional condition A');
    click('Save');
    http
      .expectOne({ method: 'POST', url: conditionsUrl })
      .flush({ message: 'Internal permission details' }, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(root.querySelector('[role="alert"]')?.textContent).toContain(
      'You do not have permission to save this change.'
    );
    expect(root.textContent).not.toContain('Internal permission details');
    expect(name().value).toBe('Fictional condition A');
  });

  it('can remove an unsaved line without sending it', () => {
    init('condition');
    click('Add a chronic condition');
    enterName('Fictional retained condition');
    lines()[0].querySelector<HTMLButtonElement>('button.add-line')!.click();
    fixture.detectChanges();
    expect(name(1).value).toBe('');
    enterName('Fictional discarded condition', 1);
    lines()[1].querySelector<HTMLButtonElement>('button.remove-line')!.click();
    fixture.detectChanges();
    expect(lines()).toHaveLength(1);
    expect(name().value).toBe('Fictional retained condition');
    http.expectNone({ method: 'POST', url: conditionsUrl });
  });

  it('prefills allergy details and uses PATCH null only for an explicitly cleared date', () => {
    init('allergy', [allergy]);
    openDetails();
    click('Edit');
    expect(name().value).toBe(allergy.allergenName);
    expect(lines()[0].querySelector<HTMLInputElement>('input[type="date"]')?.value).toBe(
      '2020-02-29'
    );
    enter('onsetDate', '');
    enter('reactionSeverity', 'MILD');
    click('Save');
    const update = http.expectOne({ method: 'PATCH', url: `${allergiesUrl}/${allergy.id}` });
    expect(update.request.body).toEqual({ onsetDate: null, reactionSeverity: 'MILD' });
    const saved = { ...allergy, onsetDate: null, reactionSeverity: 'MILD' };
    update.flush(saved);
    http.expectOne({ method: 'GET', url: allergiesUrl }).flush([saved]);
    fixture.detectChanges();
    const summary = root.querySelector('.active-summary [data-severity="MILD"]');
    expect(summary?.textContent).toContain('Fictional reaction');
    expect(root.textContent).not.toContain('Fictional legacy notes');
    expect(root.querySelector('time[datetime="2020-02-29"]')).toBeNull();
  });

  it('patches a changed condition name without changing an untouched note', () => {
    init('condition', [condition]);
    openDetails();
    click('Edit');
    expect(name().value).toBe(condition.conditionName);
    enterName('Fictional renamed condition');
    click('Save');
    const update = http.expectOne({ method: 'PATCH', url: `${conditionsUrl}/${condition.id}` });
    expect(update.request.body).toEqual({ conditionName: 'Fictional renamed condition' });
    const saved = { ...condition, conditionName: 'Fictional renamed condition' };
    update.flush(saved);
    http.expectOne({ method: 'GET', url: conditionsUrl }).flush([saved]);
    fixture.detectChanges();
    const summary = root.querySelector('.active-summary')!;
    expect(Array.from(summary.querySelectorAll('strong'), (node) => node.textContent)).toEqual([
      saved.conditionName,
      condition.note,
    ]);
    expect(summary.querySelector('[data-severity]')).toBeNull();
    expect(summary.textContent).not.toContain('Severity');
    expect(root.querySelector('.entry-text strong')?.textContent).toBe(condition.note);
  });

  it('retains deactivated records in collapsible history and can activate them again', () => {
    init('condition', [condition]);
    openDetails();
    click('Deactivate');
    const deactivate = http.expectOne({ method: 'PATCH', url: `${conditionsUrl}/${condition.id}` });
    expect(deactivate.request.body).toEqual({ isActive: false });
    const inactive = { ...condition, isActive: false };
    deactivate.flush(inactive);
    http.expectOne({ method: 'GET', url: conditionsUrl }).flush([inactive]);
    fixture.detectChanges();
    expect(root.querySelector('.active-summary')).toBeNull();
    const history = root.querySelector<HTMLDetailsElement>('details.inactive-history')!;
    expect(history.open).toBe(false);
    expect(history.textContent).toContain(condition.conditionName);
    history.open = true;
    click('Activate', history);
    const activate = http.expectOne({ method: 'PATCH', url: `${conditionsUrl}/${condition.id}` });
    expect(activate.request.body).toEqual({ isActive: true });
    activate.flush(condition);
    http.expectOne({ method: 'GET', url: conditionsUrl }).flush([condition]);
    fixture.detectChanges();
    expect(root.querySelector('details.inactive-history')).toBeNull();
    expect(root.querySelector('.active-summary')?.textContent).toContain(condition.conditionName);
  });

  it('rejects space-only names and translates field validation while retaining the draft', () => {
    init('condition');
    click('Add a chronic condition');
    enterName('  \u0085 ');
    click('Save');
    expect(name().getAttribute('aria-invalid')).toBe('true');
    http.expectNone({ method: 'POST', url: conditionsUrl });
    enterName('Fictional condition A');
    TestBed.inject(LanguageService).select('ar');
    fixture.detectChanges();
    expect(document.documentElement.dir).toBe('rtl');
    expect(root.querySelector('h2')?.textContent?.trim()).toBe('الأمراض المزمنة');
    expect(name().value).toBe('Fictional condition A');
  });

  it('localizes rejected fields and preserves entered data for a retry', () => {
    init('condition');
    click('Add a chronic condition');
    enterName('Fictional condition A');
    click('Save');
    http
      .expectOne({ method: 'POST', url: conditionsUrl })
      .flush(
        { code: 'INVALID_INPUT', fieldErrors: { conditionName: 'Internal rejected value' } },
        { status: 400, statusText: 'Bad Request' }
      );
    fixture.detectChanges();
    expect(name().getAttribute('aria-invalid')).toBe('true');
    expect(root.textContent).not.toContain('Internal rejected value');
    expect(name().value).toBe('Fictional condition A');
    enterName('Fictional condition B');
    expect(name().getAttribute('aria-invalid')).not.toBe('true');
  });
});
