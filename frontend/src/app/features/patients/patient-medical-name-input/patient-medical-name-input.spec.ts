import { Component, signal, viewChild } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { FormControl } from '@angular/forms';
import { Observable, Subject, of, throwError } from 'rxjs';
import { vi } from 'vitest';
import { LanguageService } from '../../../i18n/language.service';
import { Language } from '../../../i18n/translations';
import { PatientMedicalNameInput } from './patient-medical-name-input';

@Component({
  imports: [PatientMedicalNameInput],
  template: `
    <app-patient-medical-name-input
      inputId="fictional-name"
      label="Name"
      [control]="control"
      [error]="error()"
      [busy]="busy()"
      [lookupEnabled]="lookupEnabled()"
      [lookup]="lookup"
      [scope]="scope()"
      [revision]="revision()"
    />
    <button type="button">Next field</button>
  `,
})
class MedicalNameHost {
  readonly control = new FormControl('', { nonNullable: true });
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly lookupEnabled = signal(true);
  readonly scope = signal('first');
  readonly revision = signal(0);
  readonly lookup = vi.fn<(query: string, language: Language) => Observable<readonly string[]>>();
  readonly nameInput = viewChild.required(PatientMedicalNameInput);
}

describe('PatientMedicalNameInput', () => {
  let fixture: ComponentFixture<MedicalNameHost>;
  let host: MedicalNameHost;
  let view: HTMLElement;
  let textbox: HTMLInputElement;
  let i18n: LanguageService;

  beforeEach(() => {
    vi.useFakeTimers();
    TestBed.configureTestingModule({ imports: [MedicalNameHost] });
    i18n = TestBed.inject(LanguageService);
    i18n.select('en');
    fixture = TestBed.createComponent(MedicalNameHost);
    host = fixture.componentInstance;
    host.lookup.mockReturnValue(of([]));
    view = fixture.nativeElement;
    fixture.detectChanges();
    textbox = view.querySelector<HTMLInputElement>('[role="combobox"]')!;
  });

  afterEach(() => {
    fixture.destroy();
    i18n.select('fr');
    vi.useRealTimers();
  });

  function focus(): void {
    host.nameInput().focus();
    fixture.detectChanges();
  }

  function type(value: string): void {
    textbox.value = value;
    textbox.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function waitForLookup(): void {
    vi.advanceTimersByTime(180);
    fixture.detectChanges();
  }

  function options(): HTMLElement[] {
    return Array.from(view.querySelectorAll<HTMLElement>('[role="option"]'));
  }

  function optionText(): (string | undefined)[] {
    return options().map((option) => option.textContent?.trim());
  }

  function press(key: string, isComposing = false): KeyboardEvent {
    const event = new KeyboardEvent('keydown', {
      key,
      isComposing,
      bubbles: true,
      cancelable: true,
    });
    textbox.dispatchEvent(event);
    fixture.detectChanges();
    return event;
  }

  it('focuses the labelled input and describes the supplied translated error', () => {
    focus();
    expect(document.activeElement).toBe(textbox);
    expect(textbox.labels?.[0].textContent?.trim()).toBe('Name');
    expect(textbox.getAttribute('aria-invalid')).toBeNull();

    host.error.set('Fictional validation error');
    fixture.detectChanges();
    const errorId = textbox.getAttribute('aria-describedby');
    expect(textbox.getAttribute('aria-invalid')).toBe('true');
    expect(view.querySelector(`#${errorId}`)?.textContent?.trim()).toBe(
      'Fictional validation error'
    );
  });

  it('debounces from the first nonblank character and preserves unselected free text', () => {
    focus();
    type('   ');
    waitForLookup();
    expect(host.lookup).not.toHaveBeenCalled();

    type('  Z ');
    vi.advanceTimersByTime(179);
    expect(host.lookup).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    fixture.detectChanges();
    expect(host.lookup).toHaveBeenCalledExactlyOnceWith('Z', 'en');
    expect(press('Enter').defaultPrevented).toBe(false);
    expect(host.control.value).toBe('  Z ');
    expect(textbox.value).toBe('  Z ');
  });

  it('shows localized loading, no-result and error feedback without changing the text', () => {
    const pending = new Subject<readonly string[]>();
    host.lookup.mockReturnValueOnce(pending).mockReturnValueOnce(throwError(() => new Error()));
    i18n.select('ar');
    focus();
    type('Z');
    waitForLookup();
    expect(view.querySelector('[role="status"]')?.textContent?.trim()).toBe(
      i18n.text('medicalSuggestionsLoading')
    );
    pending.next([]);
    pending.complete();
    fixture.detectChanges();
    expect(view.querySelector('[role="status"]')?.textContent?.trim()).toBe(
      i18n.text('medicalSuggestionsEmpty')
    );

    type('Zo');
    waitForLookup();
    expect(view.querySelector('[role="status"]')?.textContent?.trim()).toBe(
      i18n.text('medicalSuggestionsError')
    );
    expect(host.control.value).toBe('Zo');
    expect(textbox.getAttribute('aria-expanded')).toBe('false');
  });

  it('ignores Unicode-only queries and keeps meaningful spaces on a saved label', () => {
    const savedName = ' Zeta';
    host.lookup.mockReturnValue(of([savedName]));
    focus();
    type('\u0085 ');
    waitForLookup();
    expect(host.lookup).not.toHaveBeenCalled();

    type('Z');
    waitForLookup();
    options()[0].click();
    expect(textbox.value).toBe(savedName);
  });

  it('removes blank and case-insensitive duplicate options and caps the ordered results', () => {
    host.lookup.mockReturnValue(
      of([' ', 'Zeta', 'zETA', 'Zed', 'Zen', 'Zil', 'Zim', 'Zin', 'Zip', 'Ziq', 'Zir'])
    );
    focus();
    type('Z');
    waitForLookup();

    expect(optionText()).toEqual(['Zeta', 'Zed', 'Zen', 'Zil', 'Zim', 'Zin', 'Zip', 'Ziq']);
    expect(textbox.getAttribute('aria-expanded')).toBe('true');
    expect(textbox.getAttribute('aria-controls')).toBe(view.querySelector('[role="listbox"]')?.id);
  });

  it('cancels obsolete timers and requests and clears old results as soon as the query changes', () => {
    const old = new Subject<readonly string[]>();
    host.lookup.mockReturnValueOnce(old).mockReturnValueOnce(of(['Zylan']));
    focus();
    type('Z');
    vi.advanceTimersByTime(90);
    type('Ze');
    vi.advanceTimersByTime(90);
    expect(host.lookup).not.toHaveBeenCalled();
    vi.advanceTimersByTime(90);
    expect(host.lookup).toHaveBeenCalledExactlyOnceWith('Ze', 'en');
    old.next(['Zeta']);
    fixture.detectChanges();
    expect(optionText()).toEqual(['Zeta']);

    type('Zy');
    expect(old.observed).toBe(false);
    expect(optionText()).toEqual([]);
    old.next(['Zed']);
    waitForLookup();
    expect(optionText()).toEqual(['Zylan']);
  });

  it('requeries the current text for a new scope, language and revision instead of reusing results', () => {
    const outdated = new Subject<readonly string[]>();
    const firstLanguage = new Subject<readonly string[]>();
    host.lookup
      .mockReturnValueOnce(outdated)
      .mockReturnValueOnce(firstLanguage)
      .mockReturnValueOnce(of(['سيمورا']))
      .mockReturnValueOnce(of(['سيمورا', 'سيموران']));
    focus();
    type('Z');
    waitForLookup();
    outdated.next(['Zeta']);
    fixture.detectChanges();
    host.scope.set('second');
    fixture.detectChanges();
    expect(outdated.observed).toBe(false);
    expect(optionText()).toEqual([]);
    waitForLookup();
    expect(host.lookup).toHaveBeenLastCalledWith('Z', 'en');

    firstLanguage.next(['Zeta II']);
    fixture.detectChanges();
    press('ArrowDown');
    i18n.select('ar');
    expect(press('Enter').defaultPrevented).toBe(false);
    expect(firstLanguage.observed).toBe(false);
    expect(host.control.value).toBe('Z');
    waitForLookup();
    expect(host.lookup).toHaveBeenLastCalledWith('Z', 'ar');
    expect(optionText()).toEqual(['سيمورا']);

    host.revision.update((value) => value + 1);
    fixture.detectChanges();
    expect(optionText()).toEqual([]);
    waitForLookup();
    expect(optionText()).toEqual(['سيمورا', 'سيموران']);
  });

  it('refreshes a focused field on a new revision even after the popup was dismissed', () => {
    host.lookup.mockReturnValueOnce(of(['Zeta'])).mockReturnValueOnce(of(['Zeta', 'Zed']));
    focus();
    type('Z');
    waitForLookup();
    press('Escape');
    expect(optionText()).toEqual([]);

    host.revision.update((value) => value + 1);
    fixture.detectChanges();
    waitForLookup();
    expect(optionText()).toEqual(['Zeta', 'Zed']);
  });

  it('cancels results while busy and does not requery after blur', () => {
    const pending = new Subject<readonly string[]>();
    host.lookup.mockReturnValueOnce(pending).mockReturnValueOnce(of(['Zeta']));
    focus();
    type('Z');
    waitForLookup();
    host.busy.set(true);
    fixture.detectChanges();
    expect(textbox.readOnly).toBe(true);
    expect(pending.observed).toBe(false);
    expect(optionText()).toEqual([]);
    waitForLookup();
    expect(host.lookup).toHaveBeenCalledTimes(1);

    host.busy.set(false);
    fixture.detectChanges();
    waitForLookup();
    expect(textbox.readOnly).toBe(false);
    expect(optionText()).toEqual(['Zeta']);
    view.querySelector('button')?.focus();
    host.revision.update((value) => value + 1);
    fixture.detectChanges();
    waitForLookup();
    expect(optionText()).toEqual([]);
    expect(host.lookup).toHaveBeenCalledTimes(2);
    expect(host.control.value).toBe('Z');
  });

  it('keeps the text editable while lookup is disabled for an unselected type', () => {
    host.lookupEnabled.set(false);
    fixture.detectChanges();
    focus();
    type('Z');
    waitForLookup();
    expect(textbox.readOnly).toBe(false);
    expect(host.control.value).toBe('Z');
    expect(host.lookup).not.toHaveBeenCalled();

    host.lookupEnabled.set(true);
    fixture.detectChanges();
    waitForLookup();
    expect(host.lookup).toHaveBeenCalledExactlyOnceWith('Z', 'en');
  });

  it('uses arrow keys to highlight options and commits only the active option on Enter', () => {
    host.lookup.mockReturnValue(of(['Zeta', 'Zed', 'Zyan']));
    focus();
    type('Z');
    waitForLookup();
    expect(textbox.getAttribute('aria-activedescendant')).toBeNull();
    expect(press('ArrowDown').defaultPrevented).toBe(true);
    expect(press('ArrowDown').defaultPrevented).toBe(true);
    expect(press('ArrowUp').defaultPrevented).toBe(true);
    expect(textbox.getAttribute('aria-activedescendant')).toBe(options()[0].id);
    expect(options()[0].getAttribute('aria-selected')).toBe('true');
    expect(document.activeElement).toBe(textbox);
    expect(host.control.value).toBe('Z');
    expect(press('Enter').defaultPrevented).toBe(true);
    expect(host.control.value).toBe('Zeta');
    expect(host.control.dirty).toBe(true);
    expect(textbox.value).toBe('Zeta');
    expect(textbox.getAttribute('aria-expanded')).toBe('false');
    waitForLookup();
    expect(host.lookup).toHaveBeenCalledTimes(1);
  });

  it('does not capture IME key events and cancels suggestions while composing or dismissing', () => {
    host.lookup.mockReturnValue(of(['Zeta']));
    focus();
    type('Z');
    waitForLookup();
    press('ArrowDown');
    for (const key of ['ArrowDown', 'Enter', 'Escape']) {
      expect(press(key, true).defaultPrevented).toBe(false);
    }
    expect(host.control.value).toBe('Z');
    textbox.dispatchEvent(new Event('compositionstart', { bubbles: true }));
    fixture.detectChanges();
    expect(optionText()).toEqual([]);
    type('Za');
    waitForLookup();
    expect(host.lookup).toHaveBeenCalledTimes(1);
    textbox.dispatchEvent(new Event('compositionend', { bubbles: true }));
    fixture.detectChanges();
    waitForLookup();
    expect(host.lookup).toHaveBeenLastCalledWith('Za', 'en');

    expect(press('Escape').defaultPrevented).toBe(true);
    expect(optionText()).toEqual([]);
    expect(host.control.value).toBe('Za');
    expect(press('Escape').defaultPrevented).toBe(false);
  });

  it.each(['mouse', 'touch'])(
    'keeps focus on a %s option press and selects on click',
    (pointerType) => {
      host.lookup.mockReturnValue(of(['Zeta', 'Zed']));
      focus();
      type('Z');
      waitForLookup();
      const option = options()[1];
      const press = new PointerEvent('pointerdown', {
        pointerType,
        bubbles: true,
        cancelable: true,
      });
      option.dispatchEvent(press);
      expect(press.defaultPrevented).toBe(true);
      option.click();
      fixture.detectChanges();
      expect(document.activeElement).toBe(textbox);
      expect(host.control.value).toBe('Zed');
      expect(optionText()).toEqual([]);
    }
  );
});
