import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { vi } from 'vitest';
import { AuthService } from '../../auth/auth.service';
import { signal } from '@angular/core';
import { LanguageService } from '../../i18n/language.service';
import { PrescriptionDesigner } from './prescription-designer';
import { standardPrescription } from './prescription.model';

describe('PrescriptionDesigner', () => {
  it('previews every Latin font with the realistic sample and its actual family', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const picker = root.querySelector<HTMLElement>('[data-rx-font-picker="latin"]')!;
    expect(picker).not.toBeNull();
    expect(picker.querySelector('details')?.open).toBe(false);
    const families = [
      ['arial', 'Arial'],
      ['times-new-roman', 'Times New Roman'],
      ['calibri', 'Calibri'],
      ['georgia', 'Georgia'],
      ['verdana', 'Verdana'],
      ['tahoma', 'Tahoma'],
      ['noto-sans', 'Noto Sans'],
      ['noto-serif', 'Noto Serif'],
    ];
    expect(picker.querySelectorAll('button[data-rx-font]')).toHaveLength(families.length);
    for (const [id, family] of families) {
      const option = picker.querySelector<HTMLButtonElement>(`[data-rx-font="${id}"]`)!;
      const sample = option.querySelector<HTMLElement>('.rx-font-sample')!;
      expect(option.type).toBe('button');
      expect(option.textContent).toContain(family);
      expect(sample.textContent).toBe('Dr Mohamed Triki — Spécialiste');
      expect(sample.lang).toBe('fr');
      expect(sample.dir).toBe('ltr');
      expect(sample.style.fontFamily.split(',')[0].replaceAll('"', '')).toBe(family);
    }
    expect(document.querySelector('style[data-rx-fonts]')?.textContent).toContain(
      'assets/fontsource/noto-serif/files/noto-serif-latin-400-normal.woff2'
    );
    http.expectNone((request) => request.method === 'PUT');
  });

  it('previews every Arabic font as intact RTL text with its actual family', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const picker = root.querySelector<HTMLElement>('[data-rx-font-picker="arabic"]')!;
    expect(picker).not.toBeNull();
    const families = [
      ['arial', 'Arial'],
      ['tahoma', 'Tahoma'],
      ['traditional-arabic', 'Traditional Arabic'],
      ['noto-naskh-arabic', 'Noto Naskh Arabic'],
      ['noto-sans-arabic', 'Noto Sans Arabic'],
      ['amiri', 'Amiri'],
    ];
    expect(picker.querySelectorAll('button[data-rx-font]')).toHaveLength(families.length);
    for (const [id, family] of families) {
      const sample = picker.querySelector<HTMLElement>(`[data-rx-font="${id}"] .rx-font-sample`)!;
      expect(sample.textContent).toBe('الدكتور محمد التريكي — الاختصاص');
      expect(sample.lang).toBe('ar');
      expect(sample.dir).toBe('rtl');
      expect(sample.childElementCount).toBe(0);
      expect(sample.style.fontFamily.split(',')[0].replaceAll('"', '')).toBe(family);
    }
    expect(document.querySelector('style[data-rx-fonts]')?.textContent).toContain(
      'assets/fontsource/amiri/files/amiri-arabic-400-normal.woff2'
    );
  });

  it('selects preview fonts independently and restores their selected state after saving', () => {
    const { fixture, root, http } = render();
    const initial = standardPrescription('Fictional doctor');
    http.expectOne({ method: 'GET', url }).flush({ ...design, savedDesign: initial }, response);
    fixture.detectChanges();
    const latin = root.querySelector<HTMLElement>('[data-rx-font-picker="latin"]')!;
    const arabic = root.querySelector<HTMLElement>('[data-rx-font-picker="arabic"]')!;
    expect(latin).not.toBeNull();
    expect(arabic).not.toBeNull();
    latin.querySelector<HTMLButtonElement>('[data-rx-font="noto-serif"]')!.click();
    fixture.detectChanges();
    expect(root.querySelector<HTMLSelectElement>('[formcontrolname=latinFont]')?.value).toBe(
      'noto-serif'
    );
    expect(root.querySelector<HTMLSelectElement>('[formcontrolname=arabicFont]')?.value).toBe('');
    expect(latin.querySelector('[aria-pressed=true]')?.getAttribute('data-rx-font')).toBe(
      'noto-serif'
    );
    expect(latin.querySelector('[aria-pressed=true]')?.textContent).toContain('✓');
    arabic.querySelector<HTMLButtonElement>('[data-rx-font="amiri"]')!.click();
    fixture.detectChanges();
    expect(arabic.querySelectorAll('[aria-pressed=true]')).toHaveLength(1);
    expect(arabic.querySelector('[aria-pressed=true]')?.getAttribute('data-rx-font')).toBe('amiri');
    expect(latin.querySelector<HTMLElement>('summary .rx-font-sample')?.style.fontFamily).toContain(
      'Noto Serif'
    );
    expect(
      arabic.querySelector<HTMLElement>('summary .rx-font-sample')?.style.fontFamily
    ).toContain('Amiri');
    // The retained native dropdown and the preview buttons share the same form control.
    input(root, 'latinFont', 'georgia');
    fixture.detectChanges();
    expect(latin.querySelectorAll('[aria-pressed=true]')).toHaveLength(1);
    expect(latin.querySelector('[aria-pressed=true]')?.getAttribute('data-rx-font')).toBe(
      'georgia'
    );
    expect(root.querySelector<HTMLSelectElement>('[formcontrolname=arabicFont]')?.value).toBe(
      'amiri'
    );
    expect(initial.elements[0].style.latinFont).toBeUndefined();
    http.expectNone((request) => request.method === 'PUT');
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const request = http.expectOne({ method: 'PUT', url });
    const stored = request.request.body;
    expect(stored.elements[0].style).toMatchObject({ latinFont: 'georgia', arabicFont: 'amiri' });
    expect(JSON.stringify(stored)).not.toContain('Mohamed Triki');
    expect(JSON.stringify(stored)).not.toContain('محمد التريكي');
    request.flush({ ...design, savedDesign: stored });
    fixture.detectChanges();
    fixture.destroy();
    const reopened = render();
    reopened.http
      .expectOne({ method: 'GET', url })
      .flush({ ...design, savedDesign: stored }, response);
    reopened.fixture.detectChanges();
    for (const [script, id] of [
      ['latin', 'georgia'],
      ['arabic', 'amiri'],
    ]) {
      expect(
        reopened.root
          .querySelector(`[data-rx-font-picker="${script}"] [aria-pressed=true]`)
          ?.getAttribute('data-rx-font')
      ).toBe(id);
    }
    input(reopened.root, 'latinFont', '');
    reopened.fixture.detectChanges();
    expect(
      reopened.root.querySelector('[data-rx-font-picker="latin"] [aria-pressed=true]')
    ).toBeNull();
    expect(
      reopened.root.querySelector<HTMLSelectElement>('[formcontrolname=arabicFont]')?.value
    ).toBe('amiri');
    reopened.http.expectNone((pending) => pending.method === 'PUT');
  });

  it('switches all three models as drafts, saves only explicitly and reopens the customized design', () => {
    const { fixture, root, http } = render();
    const saved = standardPrescription('Previously saved');
    http.expectOne({ method: 'GET', url }).flush({ ...design, savedDesign: saved }, response);
    fixture.detectChanges();
    const cards = root.querySelectorAll<HTMLElement>('.rx-model-card');
    expect(cards).toHaveLength(3);
    for (const card of cards) {
      expect(card.querySelector('.rx-model-miniature')?.textContent).toContain('Dr Inès Exemple');
      expect(card.querySelector('.rx-model-miniature')?.textContent).toContain('إيناس');
      card.querySelector<HTMLButtonElement>('[data-rx-model]')!.click();
      fixture.detectChanges();
      expect(root.querySelector('.rx-page-scroll [data-rx-type=doctor]')?.textContent).toBe(
        'Docteur Exemple'
      );
      http.expectNone((request) => request.method === 'PUT');
    }
    expect(saved.elements[0].text).toBe('Previously saved');
    root.querySelector<HTMLElement>('.rx-page-scroll [data-rx-type=doctor]')!.click();
    fixture.detectChanges();
    input(root, 'latinFont', 'noto-serif');
    input(root, 'arabicFont', 'amiri');
    input(root, 'text', 'Custom doctor');
    fixture.detectChanges();
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const request = http.expectOne({ method: 'PUT', url });
    const stored = request.request.body;
    expect(
      stored.elements.find((element: { id: string }) => element.id === 'doctor-fr').style
    ).toMatchObject({ latinFont: 'noto-serif', arabicFont: 'amiri' });
    expect(JSON.stringify(stored)).not.toContain('Dr Inès Exemple');
    expect(JSON.stringify(stored)).not.toContain('إيناس');
    request.flush({ ...design, savedDesign: stored });
    fixture.detectChanges();
    fixture.destroy();
    const reopened = render();
    reopened.http
      .expectOne({ method: 'GET', url })
      .flush({ ...design, savedDesign: stored }, response);
    reopened.fixture.detectChanges();
    reopened.root.querySelector<HTMLElement>('.rx-page-scroll [data-rx-type=doctor]')!.click();
    reopened.fixture.detectChanges();
    expect(
      reopened.root.querySelector<HTMLSelectElement>('[formcontrolname=latinFont]')?.value
    ).toBe('noto-serif');
    expect(
      reopened.root.querySelector<HTMLSelectElement>('[formcontrolname=arabicFont]')?.value
    ).toBe('amiri');
    expect(reopened.root.querySelector('.rx-page-scroll [data-rx-type=doctor]')?.textContent).toBe(
      'Custom doctor'
    );
  });

  it('keeps different per-element script fonts while changing selection', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    input(root, 'latinFont', 'georgia');
    input(root, 'arabicFont', 'amiri');
    fixture.detectChanges();
    root.querySelector<HTMLElement>('[data-rx-id="element:ar-0"]')!.click();
    fixture.detectChanges();
    input(root, 'latinFont', 'arial');
    input(root, 'arabicFont', 'noto-naskh-arabic');
    fixture.detectChanges();
    root.querySelector<HTMLElement>('[data-rx-id="element:fr-0"]')!.click();
    fixture.detectChanges();
    expect(root.querySelector<HTMLSelectElement>('[formcontrolname=latinFont]')?.value).toBe(
      'georgia'
    );
    expect(root.querySelector<HTMLSelectElement>('[formcontrolname=arabicFont]')?.value).toBe(
      'amiri'
    );
    expect(
      root.querySelector<HTMLElement>('[data-rx-id="element:ar-0"]')?.style.fontFamily
    ).toContain('Noto Naskh Arabic');
  });
  const url = '/api/prescriptions/design';
  const design = { savedDesign: null, doctorFullName: 'Docteur Exemple' };
  const response = { headers: { 'X-Prescription-Context': 'fictional-context' } };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AuthService, useValue: { account: signal({ id: 'doctor' }) } },
      ],
    });
    TestBed.inject(LanguageService).select('en');
  });

  afterEach(() => {
    TestBed.inject(HttpTestingController).verify();
    TestBed.inject(LanguageService).select('fr');
  });

  function render() {
    const fixture = TestBed.createComponent(PrescriptionDesigner);
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    return { fixture, root, http: TestBed.inject(HttpTestingController) };
  }

  function button(root: ParentNode | null, label: string) {
    return Array.from(root?.querySelectorAll('button') ?? []).find(
      (el) => el.textContent?.trim() === label
    );
  }

  it('opens and closes saved-design print options in the workspace without losing the draft', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const editor = root.querySelector('textarea')!;
    editor.value = 'Unsaved fictional edit';
    editor.dispatchEvent(new Event('input'));
    fixture.detectChanges();

    const action = button(root.querySelector('header'), 'Print blank prescriptions');
    expect(action).toBeDefined();
    action!.click();
    fixture.detectChanges();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const options = root.querySelector<HTMLElement>('section.rx-workspace app-prescription-job')!;
    expect(options).not.toBeNull();
    const quantity = options.querySelector<HTMLInputElement>('input[type=number]')!;
    quantity.value = '3';
    quantity.dispatchEvent(new Event('input'));
    const date = options.querySelector<HTMLInputElement>('input[type=checkbox]')!;
    expect(date.checked).toBe(false);
    date.click();
    fixture.detectChanges();
    expect(options.querySelector('output')?.textContent).toContain('1 / 3');
    expect(options.querySelector('.rx-date')?.textContent).toBe('');
    expect(options.querySelector('.rx-element')?.textContent).toBe('Docteur Exemple');
    expect(button(options, 'Print')?.disabled).toBe(false);
    button(options, 'Close')!.click();
    fixture.detectChanges();

    expect(root.querySelector('app-prescription-job')).toBeNull();
    expect(root.querySelector('textarea')?.value).toBe('Unsaved fictional edit');
    expect(root.querySelector('.rx-element')?.textContent).toBe('Unsaved fictional edit');
    http.expectNone(url);
  });

  function input(root: ParentNode, name: string, value: string) {
    const control = root.querySelector<HTMLInputElement | HTMLSelectElement>(
      `[formcontrolname=${name}]`
    )!;
    control.value = value;
    control.dispatchEvent(new Event(control.tagName === 'SELECT' ? 'change' : 'input'));
  }

  function pointer(target: EventTarget, type: string, x: number, y: number) {
    const event = new MouseEvent(type, { bubbles: true, clientX: x, clientY: y, button: 0 });
    Object.defineProperty(event, 'pointerId', { value: 1 });
    target.dispatchEvent(event);
  }

  it('keeps the preview outside the property scroller and provides two-way jumps without losing edits', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const properties = root.querySelector('.rx-properties');
    const preview = root.querySelector('.rx-designer-preview');
    expect(properties?.querySelector('[formcontrolname=size]')).not.toBeNull();
    expect(properties?.querySelector('.rx-page')).toBeNull();
    expect(preview?.querySelector('.rx-page')).not.toBeNull();
    expect(properties?.querySelector('button[type=submit]')).toBeNull();

    input(root, 'text', 'Fictional draft');
    fixture.detectChanges();
    button(root, 'Go to A5 preview')!.click();
    expect(document.activeElement).toBe(preview?.querySelector('h3'));
    expect(preview?.querySelector('.rx-element .rx-content')?.textContent).toBe('Fictional draft');
    button(preview, 'Go to editing')!.click();
    expect(document.activeElement).toBe(root.querySelector('.rx-editor-heading'));
    expect(root.querySelector('textarea')?.value).toBe('Fictional draft');
    http.expectNone({ method: 'PUT', url });
  });

  it('accounts for the controls above the editor and fits the paper to the available width', () => {
    let notifyResize!: ResizeObserverCallback;
    const observe = vi.fn();
    const disconnect = vi.fn();
    vi.stubGlobal(
      'ResizeObserver',
      class {
        constructor(callback: ResizeObserverCallback) {
          notifyResize = callback;
        }
        observe = observe;
        disconnect = disconnect;
      }
    );
    try {
      const { fixture, root, http } = render();
      http.expectOne({ method: 'GET', url }).flush(design, response);
      fixture.detectChanges();
      const workspace = root.querySelector<HTMLElement>('.rx-designer-grid')!;
      const paper = workspace.querySelector<HTMLElement>('.rx-page-scroll')!;
      const bounds = vi.spyOn(workspace, 'getBoundingClientRect');
      bounds.mockReturnValue({ ...workspace.getBoundingClientRect(), top: 160 });
      expect(observe).toHaveBeenCalledWith(paper);
      const size = { contentRect: { width: 280, height: 200 } } as ResizeObserverEntry;
      notifyResize([size], {} as ResizeObserver);
      fixture.detectChanges();
      expect(workspace.style.getPropertyValue('--rx-workspace-start')).toBe('160px');
      expect(Number(paper.style.getPropertyValue('--rx-width-scale'))).toBeCloseTo(0.5);
      fixture.destroy();
      expect(disconnect).toHaveBeenCalledOnce();
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it.each(['rectangle', 'hline'])('shows only applicable properties for a %s', (type) => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    expect(root.querySelector('[formcontrolname=latinFont]')).not.toBeNull();
    expect(root.querySelector('[formcontrolname=spacing]')?.closest('details')?.open).toBe(false);
    root.querySelector<HTMLButtonElement>(`[data-rx-add=${type}]`)!.click();
    fixture.detectChanges();
    for (const name of ['text', 'latinFont', 'size', 'direction', 'language', 'align']) {
      expect(root.querySelector(`[formcontrolname=${name}]`)).toBeNull();
    }
    expect(root.querySelector('[formcontrolname=lineWidth]')).not.toBeNull();
    expect(root.querySelector('input[type=color][formcontrolname=color]')).not.toBeNull();
    expect(root.querySelector('[formcontrolname=width]')).not.toBeNull();
    input(root, 'color', '#123456');
    input(root, 'lineWidth', '1.5');
    fixture.detectChanges();
    const shape = root.querySelector<HTMLElement>(`.rx-selected[data-rx-type=${type}] .rx-shape`);
    expect(shape?.style.borderColor).toBe('rgb(18, 52, 86)');
    expect(shape?.style.borderTopWidth).toBe('1.5mm');
    http.expectNone({ method: 'PUT', url });
  });

  it('renders draft typography and color immediately and restores the controls on reselection', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const first = root.querySelector<HTMLElement>('.rx-page-scroll [data-rx-id="element:fr-0"]')!;
    const second = root.querySelector<HTMLElement>('.rx-page-scroll [data-rx-id="element:fr-1"]')!;
    for (const [name, value] of [
      ['latinFont', 'georgia'],
      ['size', '14'],
      ['align', 'center'],
      ['spacing', '1.6'],
      ['color', '#123456'],
    ]) {
      input(root, name, value);
      fixture.detectChanges();
    }
    expect(first.querySelector<HTMLElement>('.rx-content span')?.style.fontFamily).toContain(
      'Georgia'
    );
    expect(first.style.fontSize).toBe('14pt');
    expect(first.style.textAlign).toBe('center');
    expect(first.style.lineHeight).toBe('1.6');
    expect(first.style.color).toBe('rgb(18, 52, 86)');
    expect(first.getAttribute('aria-pressed')).toBe('true');
    second.click();
    fixture.detectChanges();
    expect(first.getAttribute('aria-pressed')).toBe('false');
    expect(second.classList.contains('rx-selected')).toBe(true);
    expect(root.querySelector('select')?.value).toBe('element:fr-1');
    expect(root.querySelector<HTMLSelectElement>('[formcontrolname=latinFont]')?.value).not.toBe(
      'georgia'
    );
    first.click();
    fixture.detectChanges();
    expect(root.querySelector('select')?.value).toBe('element:fr-0');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=size]')?.value).toBe('14');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=spacing]')?.value).toBe('1.6');
    http.expectNone({ method: 'PUT', url });
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const save = http.expectOne({ method: 'PUT', url });
    expect(save.request.body.elements[0].style).toMatchObject({
      latinFont: 'georgia',
      size: 14,
      align: 'center',
      spacing: 1.6,
      color: '#123456',
    });
    save.flush({ ...design, savedDesign: save.request.body });
  });

  it('shows a live body-style sample without saving its text', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const picker = root.querySelector('select')!;
    picker.value = 'body';
    picker.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    input(root, 'size', '15');
    fixture.detectChanges();
    const body = root.querySelector<HTMLElement>('.rx-page-scroll .rx-body.rx-selected');
    const sample = body?.querySelector('.rx-body-sample');
    expect(body?.style.fontSize).toBe('15pt');
    expect(sample?.textContent).toContain('Prescription text');
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const save = http.expectOne({ method: 'PUT', url });
    expect(save.request.body.bodyStyle.size).toBe(15);
    expect(JSON.stringify(save.request.body)).not.toContain('Prescription text');
    save.flush({ ...design, savedDesign: save.request.body });
  });

  it('selects by click and drags/resizes in physical mm over the full page under RTL', () => {
    const { fixture, root, http } = render();
    const initial = standardPrescription(null);
    http.expectOne({ method: 'GET', url }).flush(
      {
        ...design,
        savedDesign: {
          ...initial,
          elements: [{ ...initial.elements[0], x: 20, y: 80, width: 40, height: 12 }],
        },
      },
      response
    );
    fixture.detectChanges();
    root.dir = 'rtl';
    const page = root.querySelector<HTMLElement>('.rx-page')!;
    page.getBoundingClientRect = () => ({
      x: 100,
      y: 50,
      left: 100,
      top: 50,
      width: 296,
      height: 420,
      right: 396,
      bottom: 470,
      toJSON: () => ({}),
    });
    const element = page.querySelector<HTMLElement>('[data-rx-id="element:fr-0"]')!;
    expect(element).not.toBeNull();
    element.click();
    fixture.detectChanges();
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=y]')?.value).toBe('80');
    pointer(element, 'pointerdown', 140, 210);
    pointer(document, 'pointermove', 180, 250);
    fixture.detectChanges();
    expect(element.style.left).toBe('40mm');
    expect(element.style.top).toBe('100mm');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=x]')?.value).toBe('40');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=y]')?.value).toBe('100');
    pointer(document, 'pointerup', 180, 250);
    const handle = page.querySelector<HTMLElement>('[data-rx-resize=se]')!;
    expect(handle).not.toBeNull();
    pointer(handle, 'pointerdown', 260, 274);
    pointer(document, 'pointermove', 2000, 2000);
    fixture.detectChanges();
    expect(element.style.width).toBe('100mm');
    expect(element.style.height).toBe('102mm');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=width]')?.value).toBe('100');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=height]')?.value).toBe('102');
    pointer(document, 'pointerup', 2000, 2000);
    pointer(element, 'pointerdown', 180, 250);
    pointer(document, 'pointermove', -1000, -1000);
    pointer(document, 'pointerup', -1000, -1000);
    fixture.detectChanges();
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=x]')?.value).toBe('8');
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=y]')?.value).toBe('8');
    page.click();
    fixture.detectChanges();
    expect(page.querySelector('.rx-selected')).toBeNull();
  });

  it('shows the editable Tunisian date placeholder in the standard and classic drafts', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const date = () => root.querySelector('.rx-page-scroll [data-rx-type=date] .rx-content');
    expect(date()?.textContent).toBe('Date : ../../..');
    expect(root.querySelector<HTMLElement>('.rx-page-scroll .rx-date')?.style.pointerEvents).toBe(
      'none'
    );
    root.querySelector<HTMLButtonElement>('[data-rx-model=classic]')!.click();
    fixture.detectChanges();
    expect(date()?.textContent).toBe('Date : ../../..');
    http.expectNone({ method: 'PUT', url });
  });

  it('saves and reopens the full text, position and typography of a customized date element', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const selector = '.rx-page-scroll [data-rx-type=date]';
    root.querySelector<HTMLElement>(selector)!.click();
    fixture.detectChanges();
    expect(root.querySelector('textarea')?.value).toBe('Date : ../../..');
    const text = 'Tunis, le ..-..-....';
    for (const [name, value] of [
      ['text', text],
      ['x', '52'],
      ['y', '49'],
      ['latinFont', 'georgia'],
      ['size', '12'],
      ['color', '#123456'],
      ['align', 'right'],
    ]) {
      input(root, name, value);
    }
    fixture.detectChanges();
    expect(root.querySelector(`${selector} .rx-content`)?.textContent).toBe(text);
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const save = http.expectOne({ method: 'PUT', url });
    const stored = save.request.body;
    expect(stored.elements).toContainEqual(
      expect.objectContaining({
        type: 'date',
        text,
        x: 52,
        y: 49,
        style: expect.objectContaining({
          latinFont: 'georgia',
          size: 12,
          color: '#123456',
          align: 'right',
        }),
      })
    );
    save.flush({ ...design, savedDesign: stored });
    fixture.destroy();
    const reopened = render();
    reopened.http
      .expectOne({ method: 'GET', url })
      .flush({ ...design, savedDesign: stored }, response);
    reopened.fixture.detectChanges();
    const restored = reopened.root.querySelector<HTMLElement>(selector)!;
    expect(restored.querySelector('.rx-content')?.textContent).toBe(text);
    expect([
      restored.style.left,
      restored.style.top,
      restored.style.fontSize,
      restored.style.textAlign,
    ]).toEqual(['52mm', '49mm', '12pt', 'right']);
    expect(restored.style.fontFamily).toContain('Georgia');
    expect(restored.style.color).toBe('rgb(18, 52, 86)');
  });

  it('saves the standard design with the date element removed', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const selector = '.rx-page-scroll [data-rx-type=date]';
    root.querySelector<HTMLElement>(selector)!.click();
    fixture.detectChanges();
    root.querySelector<HTMLButtonElement>('[data-rx-action=delete]')!.click();
    fixture.detectChanges();
    expect(root.querySelector(selector)).toBeNull();
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const save = http.expectOne({ method: 'PUT', url });
    expect(save.request.body.elements).not.toContainEqual(
      expect.objectContaining({ type: 'date' })
    );
    save.flush({ ...design, savedDesign: save.request.body });
  });

  it('moves the legacy date slot and preserves it plus new element style on save and reopen', () => {
    const { fixture, root, http } = render();
    const initial = standardPrescription('Docteur Exemple');
    http.expectOne({ method: 'GET', url }).flush({ ...design, savedDesign: initial }, response);
    fixture.detectChanges();
    root.querySelector<HTMLElement>('.rx-date')!.click();
    fixture.detectChanges();
    input(root, 'x', '35');
    input(root, 'y', '170');
    input(root, 'width', '90');
    input(root, 'height', '10');
    input(root, 'direction', 'rtl');
    fixture.detectChanges();
    root.querySelector<HTMLElement>('[data-rx-id="element:fr-0"]')!.click();
    fixture.detectChanges();
    input(root, 'y', '100');
    input(root, 'height', '15');
    input(root, 'font', 'mono');
    input(root, 'direction', 'rtl');
    input(root, 'color', '#123456');
    root.querySelector<HTMLInputElement>('[formcontrolname=bold]')!.click();
    root.querySelector<HTMLInputElement>('[formcontrolname=italic]')!.click();
    fixture.detectChanges();
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const save = http.expectOne({ method: 'PUT', url });
    expect(save.request.body.dateSlot).toMatchObject({
      x: 35,
      y: 170,
      width: 90,
      height: 10,
      direction: 'rtl',
    });
    expect(save.request.body.elements[0]).toMatchObject({
      language: 'fr',
      y: 100,
      height: 15,
      direction: 'rtl',
      style: { font: 'mono', bold: true, italic: true, color: '#123456' },
    });
    save.flush({ ...design, savedDesign: save.request.body });
    fixture.detectChanges();
    expect(root.querySelector<HTMLInputElement>('[formcontrolname=y]')?.value).toBe('100');
    fixture.destroy();
    const reopened = render();
    reopened.http
      .expectOne({ method: 'GET', url })
      .flush({ ...design, savedDesign: save.request.body }, response);
    reopened.fixture.detectChanges();
    expect(reopened.root.querySelector<HTMLInputElement>('[formcontrolname=height]')?.value).toBe(
      '15'
    );
    expect(reopened.root.querySelector<HTMLInputElement>('[formcontrolname=bold]')?.checked).toBe(
      true
    );
    button(reopened.root, 'Use standard template')!.click();
    reopened.fixture.detectChanges();
    expect(reopened.root.querySelector<HTMLInputElement>('[formcontrolname=y]')?.value).toBe('8');
    expect(reopened.root.querySelector('[data-rx-type=serial] .rx-content')?.textContent).toBe(
      'N°'
    );
  });

  it('adds each supported shape or dynamic field, duplicates and deletes without altering the original', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    for (const type of ['hline', 'vline', 'rectangle', 'ellipse', 'doctor', 'date', 'serial']) {
      root.querySelector<HTMLButtonElement>(`[data-rx-add=${type}]`)!.click();
      fixture.detectChanges();
      expect(root.querySelector(`.rx-selected[data-rx-type=${type}]`)).not.toBeNull();
    }
    const before = root.querySelectorAll('.rx-element').length;
    root.querySelector<HTMLButtonElement>('[data-rx-action=duplicate]')!.click();
    fixture.detectChanges();
    expect(root.querySelectorAll('.rx-element')).toHaveLength(before + 1);
    root.querySelector<HTMLButtonElement>('[data-rx-action=delete]')!.click();
    fixture.detectChanges();
    expect(root.querySelectorAll('.rx-element')).toHaveLength(before);
    expect(root.querySelector('.rx-element')?.textContent).toContain('Docteur Exemple');
  });

  it('does not save geometry outside the printable page or incomplete dimensions', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    for (const [name, value] of [
      ['y', '203'],
      ['y', '80'],
      ['height', ''],
    ]) {
      input(root, name, value);
      fixture.detectChanges();
      if (name === 'y' && value === '80') continue;
      root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
      fixture.detectChanges();
      http.expectNone({ method: 'PUT', url });
      expect(root.querySelector('[role=alert]')).not.toBeNull();
    }
  });

  it.each([
    [401, 'AUTHENTICATION_FAILED', 'Your session has expired.'],
    [403, 'ACCESS_DENIED', 'Only an active practice owner can access the prescription design.'],
    [409, 'CABINET_SELECTION_REQUIRED', 'Choose a practice'],
    [500, 'UNAVAILABLE', 'Prescription storage is currently unavailable.'],
    [502, null, 'Could not reach the prescription service.'],
  ])('shows a distinct load error for HTTP %i', (status, code, message) => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush({ code }, { status, statusText: 'Failure' });
    fixture.detectChanges();
    expect(root.querySelector('[role=alert]')?.textContent).toContain(message);
    expect(root.querySelector('textarea')).toBeNull();
    expect(button(root, 'Print blank prescriptions')?.disabled).toBe(true);
  });

  it('rejects a response without the context header and recovers on deliberate retry', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design);
    fixture.detectChanges();
    expect(root.querySelector('[role=alert]')?.textContent).toContain('editing context is missing');
    expect(root.querySelector('textarea')).toBeNull();
    button(root, 'Try again')!.click();
    fixture.detectChanges();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    expect(root.querySelector('[role=alert]')).toBeNull();
    expect(root.querySelector('textarea')?.value).toBe('Docteur Exemple');
  });

  it('uses the account name, previews edits and retains them when save fails', () => {
    const { fixture, root, http } = render();
    http.expectOne({ method: 'GET', url }).flush(design, response);
    fixture.detectChanges();
    const editor = root.querySelector('textarea')!;
    expect(editor.value).toBe('Docteur Exemple');
    editor.value = 'Docteur Fiction';
    editor.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(root.querySelector('.rx-element')?.textContent).toBe('Docteur Fiction');
    const size = root.querySelector<HTMLInputElement>('input[formcontrolname=size]')!;
    size.value = '';
    size.dispatchEvent(new Event('input'));
    const slot = root.querySelector('select')!;
    slot.value = 'date';
    slot.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    slot.value = 'element:fr-0';
    slot.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(root.querySelector('textarea')?.value).toBe('Docteur Fiction');
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const save = http.expectOne({ method: 'PUT', url });
    expect(save.request.body.elements[0].text).toBe('Docteur Fiction');
    expect(save.request.headers.get('X-Prescription-Context')).toBe('fictional-context');
    save.flush({ code: 'UNAVAILABLE' }, { status: 500, statusText: 'Internal Server Error' });
    fixture.detectChanges();
    expect(root.querySelector('textarea')?.value).toBe('Docteur Fiction');
    expect(root.querySelector('[role=alert]')?.textContent).toContain(
      'Prescription storage is currently unavailable.'
    );
    root.querySelector<HTMLButtonElement>('button[type=submit]')!.click();
    const retry = http.expectOne({ method: 'PUT', url });
    expect(retry.request.body).toEqual(save.request.body);
    retry.flush({ ...design, savedDesign: save.request.body });
    fixture.detectChanges();
    expect(root.querySelector('[role=alert]')).toBeNull();
    expect(root.querySelector('[role=status]')?.textContent).toContain('Design saved.');
  });
});
