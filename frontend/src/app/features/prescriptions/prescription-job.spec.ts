import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { AuthService } from '../../auth/auth.service';
import { signal } from '@angular/core';
import { PrescriptionJob } from './prescription-job';
import { standardPrescription, type PrescriptionLayout } from './prescription.model';
import { buildPrintDocument } from './prescription-print';

describe('PrescriptionJob', () => {
  const account = signal<{ id: string } | null>(null);
  const context = { savedDesign: null, doctorFullName: 'Docteur Exemple' };
  beforeEach(() => {
    account.set({ id: 'doctor-one' });
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AuthService, useValue: { account } },
      ],
    });
  });
  afterEach(() => TestBed.inject(HttpTestingController).verify());

  it('allocates only for an explicit enabled preview and retains serials while toggling visibility', async () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/prescriptions/design').flush(context);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    const serialToggle = root.querySelector<HTMLInputElement>(
      'input[data-testid="include-serial"]'
    )!;
    expect(serialToggle).not.toBeNull();
    expect(serialToggle.checked).toBe(true);
    root.querySelector<HTMLButtonElement>('[data-testid="preview-job"]')!.click();
    http.expectOne('/api/prescriptions/design').flush(context);
    await Promise.resolve();
    const allocation = http.expectOne((request) => request.url.endsWith('/serials'));
    expect(allocation.request.method).toBe('POST');
    expect(allocation.request.body).toEqual({ count: 1 });
    allocation.flush({ serials: ['1-0000-0'] });
    await fixture.whenStable();
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial')?.textContent).toBe('1-0000-0');
    serialToggle.click();
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial')).toBeNull();
    serialToggle.click();
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial')?.textContent).toBe('1-0000-0');
    root.querySelector<HTMLButtonElement>('[data-testid="preview-job"]')!.click();
    http.expectOne('/api/prescriptions/design').flush(context);
    await fixture.whenStable();
    http.expectNone((request) => request.url.endsWith('/serials'));
  });

  it('does not allocate for disabled serial previews', async () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/prescriptions/design').flush(context);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    root.querySelector<HTMLInputElement>('input[data-testid="include-serial"]')!.click();
    root.querySelector<HTMLButtonElement>('[data-testid="preview-job"]')!.click();
    http.expectOne('/api/prescriptions/design').flush(context);
    await fixture.whenStable();
    http.expectNone((request) => request.url.endsWith('/serials'));
  });

  it('blocks invisible allocation for a saved layout without a serial element', async () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    const design = {
      ...standardPrescription(null),
      elements: standardPrescription(null).elements.filter((element) => element.type !== 'serial'),
    };
    const saved = { savedDesign: design, doctorFullName: null };
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/prescriptions/design').flush(saved);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    root.querySelector<HTMLButtonElement>('[data-testid="preview-job"]')!.click();
    http.expectOne('/api/prescriptions/design').flush(saved);
    await fixture.whenStable();
    fixture.detectChanges();
    expect(root.querySelector('[role=alert]')?.textContent).toContain('élément dynamique');
    http.expectNone((request) => request.url.endsWith('/serials'));
  });

  it('allocates consecutive batch values once and shows each selected sheet', async () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/prescriptions/design').flush(context);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    const quantity = root.querySelector<HTMLInputElement>('input[type=number]')!;
    quantity.value = '3';
    quantity.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    root.querySelector<HTMLButtonElement>('[data-testid="preview-job"]')!.click();
    http.expectOne('/api/prescriptions/design').flush(context);
    await Promise.resolve();
    const allocation = http.expectOne((request) => request.url.endsWith('/serials'));
    expect(allocation.request.body).toEqual({ count: 3 });
    allocation.flush({ serials: ['1-0000-0', '1-0000-1', '1-0000-2'] });
    await fixture.whenStable();
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial')?.textContent).toBe('1-0000-0');
    const next = root.querySelectorAll<HTMLButtonElement>('.rx-preview .rx-actions button')[1];
    next.click();
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial')?.textContent).toBe('1-0000-1');
    next.click();
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial')?.textContent).toBe('1-0000-2');
    http.expectNone((request) => request.url.endsWith('/serials'));
  });

  it('previews the requested blank quantity with the date off by default', () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.detectChanges();
    TestBed.inject(HttpTestingController).expectOne('/api/prescriptions/design').flush(context);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    expect(root.querySelector<HTMLInputElement>('input[type=checkbox]')?.checked).toBe(false);
    expect(root.querySelector('.rx-date')?.textContent).toBe('');
    const quantity = root.querySelector<HTMLInputElement>('input[type=number]')!;
    quantity.value = '3';
    quantity.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(root.querySelector('output')?.textContent).toContain('1 / 3');
    expect(root.querySelector('.rx-body')?.textContent).toBe('');

    quantity.value = '51';
    quantity.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(root.querySelector('output')).toBeNull();
    expect(root.querySelector<HTMLButtonElement>('.rx-fields button')?.disabled).toBe(true);

    quantity.value = '1.5';
    quantity.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(root.querySelector('output')).toBeNull();
    expect(root.querySelector<HTMLButtonElement>('.rx-fields button')?.disabled).toBe(true);
  });

  it('checks that the consultation is still available before handing the draft to print', async () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.componentRef.setInput('encounter', {
      patientId: 'patient',
      consultationId: 'visit',
      label: 'Fiction',
    });
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    const url = '/api/patients/patient/consultations/visit/prescription-context';
    http.expectOne(url).flush(context);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    // jsdom has no font-loading API or native print dialog.
    Object.defineProperty(document, 'fonts', {
      configurable: true,
      value: { ready: Promise.resolve() },
    });
    const append = vi.spyOn(document.body, 'append');
    try {
      root.querySelector<HTMLButtonElement>('.rx-fields button')!.click();
      http.expectOne(url).flush({}, { status: 404, statusText: 'Not Found' });
      await fixture.whenStable();
      fixture.detectChanges();
      expect(root.querySelector('.rx-page')).toBeNull();
      expect(root.querySelector('[role=alert]')).not.toBeNull();
      expect(append.mock.calls.flat().some((node) => node instanceof HTMLIFrameElement)).toBe(
        false
      );
    } finally {
      await Promise.resolve();
      append.mockRestore();
      Reflect.deleteProperty(document, 'fonts');
    }
  });

  it('updates a changed saved design and keeps the draft for review instead of printing it', async () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.componentRef.setInput('encounter', {
      patientId: 'patient',
      consultationId: 'visit',
      label: 'Fiction',
    });
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    const url = '/api/patients/patient/consultations/visit/prescription-context';
    http.expectOne(url).flush(context);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    const body = root.querySelector('textarea')!;
    body.value = 'Fictional draft';
    body.dispatchEvent(new Event('input'));
    root.querySelector<HTMLButtonElement>('.rx-fields button')!.click();
    http.expectOne(url).flush({ ...context, doctorFullName: 'Nouveau médecin fictif' });
    await fixture.whenStable();
    fixture.detectChanges();
    expect(root.querySelector('.rx-element')?.textContent).toBe('Nouveau médecin fictif');
    expect(root.querySelector('.rx-body')?.textContent).toBe('Fictional draft');
    expect(root.querySelector('[role=alert]')).not.toBeNull();
  });

  describe('Tunisian date in the generated print document', () => {
    const dateContent = '[data-rx-type=date] .rx-content';

    beforeEach(() => vi.setSystemTime(new Date(2026, 5, 4, 12)));
    afterEach(() => vi.useRealTimers());

    function openJob(savedDesign: PrescriptionLayout | null, consultation = false) {
      const fixture = TestBed.createComponent(PrescriptionJob);
      if (consultation) {
        fixture.componentRef.setInput('encounter', {
          patientId: 'patient',
          consultationId: 'visit',
          label: 'Fiction',
        });
      }
      fixture.detectChanges();
      const http = TestBed.inject(HttpTestingController);
      const url = consultation
        ? '/api/patients/patient/consultations/visit/prescription-context'
        : '/api/prescriptions/design';
      http.expectOne({ method: 'GET', url }).flush({ ...context, savedDesign });
      fixture.detectChanges();
      const root: HTMLElement = fixture.nativeElement;
      const checkbox = root.querySelector<HTMLInputElement>('input[type=checkbox]')!;
      function printPage() {
        fixture.detectChanges();
        const target = document.implementation.createHTMLDocument();
        expect(buildPrintDocument(target, root.querySelector<HTMLElement>('.rx-page')!, 1)).toBe(
          true
        );
        return target.body;
      }
      return { checkbox, http, printPage };
    }

    it('prints the default placeholder for a blank job and today for a consultation', () => {
      const blank = openJob(null);
      expect(blank.checkbox.checked).toBe(false);
      expect(blank.printPage().querySelector(dateContent)?.textContent).toBe('Date : ../../..');
      const consultation = openJob(null, true);
      expect(consultation.checkbox.checked).toBe(true);
      expect(consultation.printPage().querySelector(dateContent)?.textContent).toBe(
        'Date : 04/06/26'
      );
    });

    it('fills only the configured date value and never writes the toggled value to the design', () => {
      const base = standardPrescription(null);
      const authored = {
        ...base.elements[0],
        id: 'custom-date',
        type: 'date' as const,
        dateTemplate: true,
        text: 'Tunis, le ..-..-.... (signature)',
        style: { ...base.elements[0].style, align: 'right' as const, color: '#123456' },
      };
      const savedDesign = { ...base, elements: [authored] };
      const original = JSON.stringify(savedDesign);
      const { checkbox, http, printPage } = openJob(savedDesign);
      expect(printPage().querySelector(dateContent)?.textContent).toBe(authored.text);
      checkbox.click();
      const dated = printPage().querySelector<HTMLElement>('[data-rx-type=date]')!;
      expect(dated.querySelector('.rx-content')?.textContent).toBe(
        'Tunis, le 04-06-2026 (signature)'
      );
      expect(dated.style.textAlign).toBe('right');
      expect(dated.style.color).toBe('rgb(18, 52, 86)');
      checkbox.click();
      expect(printPage().querySelector(dateContent)?.textContent).toBe(authored.text);
      expect(JSON.stringify(savedDesign)).toBe(original);
      http.expectNone((request) => request.method === 'PUT');
    });

    it('does not invent a date if the element was removed or replaced with literal text', () => {
      const base = standardPrescription(null);
      const literal = {
        ...base.elements[0],
        type: 'date' as const,
        dateTemplate: true,
        text: 'Cachet',
      };
      const replaced = openJob({ ...base, elements: [literal] }, true);
      expect(replaced.printPage().querySelector(dateContent)?.textContent).toBe('Cachet');
      const removed = openJob({ ...base, elements: [] }, true);
      const page = removed.printPage();
      expect(page.querySelector(dateContent)).toBeNull();
      expect(page.querySelector('.rx-date')?.textContent).toBe('');
      expect(page.textContent).not.toContain('2026');
    });
  });

  it('previews a consultation draft with the date on and clears it on account change', () => {
    const fixture = TestBed.createComponent(PrescriptionJob);
    fixture.componentRef.setInput('encounter', {
      patientId: 'patient',
      consultationId: 'visit',
      label: 'Fiction',
    });
    fixture.detectChanges();
    const http = TestBed.inject(HttpTestingController);
    const url = '/api/patients/patient/consultations/visit/prescription-context';
    const layout = standardPrescription('Docteur Exemple');
    const savedDesign = {
      ...layout,
      dateSlot: { ...layout.dateSlot, enabled: true, text: 'Date :' },
    };
    const snapshot = JSON.stringify(savedDesign);
    http.expectOne(url).flush({ ...context, savedDesign });
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    const date = root.querySelector<HTMLInputElement>('input[type=checkbox]')!;
    expect(date.checked).toBe(true);
    expect(root.querySelector('.rx-date')?.textContent).not.toBe('');
    date.click();
    const body = root.querySelector('textarea')!;
    body.value = 'سطر\nFiction';
    body.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(root.querySelector('.rx-date')?.textContent).toBe('');
    expect(root.querySelector('.rx-body')?.textContent).toBe('سطر\nFiction');
    expect(JSON.stringify(savedDesign)).toBe(snapshot);
    http.expectNone((request) => request.method === 'PUT');
    account.set({ id: 'other' });
    fixture.detectChanges();
    http.expectOne(url).flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    fixture.detectChanges();
    expect(root.querySelector('.rx-page')).toBeNull();
    expect(root.querySelector('textarea')).toBeNull();
  });
});
