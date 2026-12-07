import { TestBed } from '@angular/core/testing';
import { PrescriptionPaper } from './prescription-paper';
import { standardPrescription } from './prescription.model';
import { prescriptionModels } from './prescription-templates';
import { buildPrintDocument } from './prescription-print';

describe('PrescriptionPaper', () => {
  it('renders independent fonts without breaking Arabic diacritics or mixed-script runs', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const initial = standardPrescription(null);
    const text = 'د. سَلْمَى — Docteur Exemple +216 20 000 000';
    fixture.componentRef.setInput('layout', {
      ...initial,
      elements: [
        {
          ...initial.elements[4],
          text,
          style: {
            ...initial.elements[4].style,
            latinFont: 'georgia',
            arabicFont: 'amiri',
            bold: true,
            italic: true,
          },
        },
      ],
    });
    fixture.detectChanges();
    const element: HTMLElement = fixture.nativeElement.querySelector('.rx-element');
    expect(element.dir).toBe('rtl');
    expect(element.textContent).toBe(text);
    expect(element.style.fontFamily).toContain('Amiri');
    const runs = Array.from(element.querySelectorAll<HTMLElement>('.rx-content span'));
    expect(runs.find((run) => run.textContent?.includes('Docteur'))?.style.fontFamily).toContain(
      'Georgia'
    );
    expect(runs.find((run) => run.textContent?.includes('سَلْمَى'))?.style.fontFamily).toContain(
      'Amiri'
    );
    expect(element.querySelector('bdi')?.textContent).toBe('+216 20 000 000');
    expect(element.style.fontWeight).toBe('700');
    expect(element.style.fontStyle).toBe('italic');
  });

  it('applies both script fonts to a legacy date prefix and preserves them in print', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const layout = standardPrescription(null);
    fixture.componentRef.setInput('layout', {
      ...layout,
      dateSlot: {
        ...layout.dateSlot,
        enabled: undefined,
        text: 'تُونِس — Tunis :',
        direction: 'rtl',
        style: { ...layout.dateSlot.style, latinFont: 'georgia', arabicFont: 'amiri' },
      },
    });
    fixture.componentRef.setInput('date', '24 juin 2026');
    fixture.detectChanges();
    const page: HTMLElement = fixture.nativeElement.querySelector('.rx-page');
    const checkDate = (root: ParentNode) => {
      const date = root.querySelector<HTMLElement>('.rx-date')!;
      expect(date.textContent).toBe('تُونِس — Tunis : 24 juin 2026');
      expect(date.dir).toBe('rtl');
      const runs = Array.from(date.querySelectorAll<HTMLElement>('.rx-content span'));
      expect(runs.find((run) => run.textContent?.includes('تُونِس'))?.style.fontFamily).toContain(
        'Amiri'
      );
      expect(runs.find((run) => run.textContent?.includes('Tunis'))?.style.fontFamily).toContain(
        'Georgia'
      );
    };
    checkDate(page);
    const printed = document.implementation.createHTMLDocument();
    expect(buildPrintDocument(printed, page, 1)).toBe(true);
    checkDate(printed);
    fixture.componentRef.setInput('date', null);
    fixture.detectChanges();
    expect(page.querySelector('.rx-date')?.textContent).toBe('');
  });

  it('reserves body space before every model footer and preserves that limit in print', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    fixture.componentRef.setInput('body', Array(18).fill('Fiction').join('\n'));
    for (const model of prescriptionModels) {
      const layout = model.create();
      fixture.componentRef.setInput('layout', layout);
      fixture.detectChanges();
      const page: HTMLElement = fixture.nativeElement.querySelector('.rx-page');
      const body = page.querySelector<HTMLElement>('.rx-body')!;
      const footerTop = Math.min(
        ...layout.elements.filter((element) => element.y > 100).map((element) => element.y)
      );
      expect(parseFloat(body.style.height)).toBeGreaterThan(90);
      expect(parseFloat(body.style.top) + parseFloat(body.style.height)).toBeLessThan(footerTop);
      expect(body.textContent).toBe(Array(18).fill('Fiction').join('\n'));
      const printed = document.implementation.createHTMLDocument();
      expect(buildPrintDocument(printed, page, 1)).toBe(true);
      expect(printed.querySelector<HTMLElement>('.rx-body')?.style.height).toBe(body.style.height);
    }
  });

  it('does not reserve body space for decorative frames but follows a moved footer', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const layout = standardPrescription(null);
    const decoration = {
      ...layout.elements[0],
      id: 'frame',
      type: 'rectangle',
      y: 100,
      height: 90,
      text: '',
    };
    fixture.componentRef.setInput('layout', { ...layout, elements: [decoration] });
    fixture.detectChanges();
    const body: HTMLElement = fixture.nativeElement.querySelector('.rx-body');
    expect(parseFloat(body.style.top) + parseFloat(body.style.height)).toBe(202);
    fixture.componentRef.setInput('layout', {
      ...layout,
      elements: [
        decoration,
        { ...layout.elements[0], id: 'footer', y: 160, text: 'Contact fictif' },
      ],
    });
    fixture.detectChanges();
    expect(parseFloat(body.style.top) + parseFloat(body.style.height)).toBe(158);
  });

  it('renders only designed dates, preserves prefixes and leaves authored static text alone', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const initial = standardPrescription(null);
    fixture.componentRef.setInput('layout', {
      ...initial,
      elements: [
        { ...initial.elements[0], id: 'static', text: 'Date : ../../..' },
        { ...initial.elements[0], id: 'dynamic', type: 'date', text: 'Tunis, le : ../../..' },
      ],
    });
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    expect(root.querySelector('[data-rx-id="element:static"]')?.textContent).toBe(
      'Date : ../../..'
    );
    expect(root.querySelector('[data-rx-id="element:dynamic"]')?.textContent).toBe('');
    fixture.componentRef.setInput('date', '24 juin 2026');
    fixture.componentRef.setInput('dateDay', new Date(2026, 5, 24));
    fixture.detectChanges();
    expect(root.querySelector('[data-rx-id="element:dynamic"]')?.textContent).toBe(
      'Tunis, le : ../../.. 24 juin 2026'
    );
    expect(root.querySelector('.rx-date')?.textContent).toBe('');
    fixture.componentRef.setInput('date', null);
    fixture.detectChanges();
    expect(root.querySelector('[data-rx-id="element:dynamic"]')?.textContent).toBe('');
  });
  it('keeps the physical bilingual header order and renders the default date element', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    fixture.componentRef.setInput('layout', standardPrescription('Docteur Exemple'));
    fixture.nativeElement.dir = 'rtl';
    fixture.detectChanges();

    const paper: HTMLElement = fixture.nativeElement.querySelector('.rx-page');
    const fr = paper.querySelector<HTMLElement>('.rx-element[lang="fr"]')!;
    const ar = paper.querySelector<HTMLElement>('.rx-element[lang="ar"]')!;
    expect(paper.dir).toBe('ltr');
    expect([fr.lang, fr.dir, fr.style.left, fr.textContent]).toEqual([
      'fr',
      'ltr',
      '8mm',
      'Docteur Exemple',
    ]);
    expect([ar.lang, ar.dir, ar.style.left, ar.style.textAlign]).toEqual([
      'ar',
      'rtl',
      '76mm',
      'right',
    ]);
    expect(ar.style.top).toBe(fr.style.top);
    expect(paper.querySelector('.rx-date')?.textContent).toBe('');
    const date = paper.querySelector('[data-rx-type=date] .rx-content');
    expect(date?.textContent).toBe('Date : ../../..');
    fixture.componentRef.setInput('dateDay', new Date(2026, 5, 4));
    fixture.detectChanges();
    expect(date?.textContent).toBe('Date : 04/06/26');
    expect(paper.querySelector('.rx-body')?.textContent).toBe('');
  });

  it('preserves the exact name seed and isolates a grouped phone number inside Arabic text', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const layout = standardPrescription('  Docteur Exemple  ');
    const number = '+216 20 000 000';
    const label = `الهاتف: ${number}`;
    fixture.componentRef.setInput('layout', {
      ...layout,
      elements: layout.elements.map((entry) =>
        entry.id === 'ar-3' ? { ...entry, text: label } : entry
      ),
    });
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    expect(root.querySelector('.rx-element[lang=fr]')?.textContent).toBe('  Docteur Exemple  ');
    const phone = Array.from(root.querySelectorAll('.rx-element[lang=ar]')).at(-1);
    expect(phone?.textContent).toBe(label);
    expect(phone?.querySelector('bdi[dir=ltr]')?.textContent).toBe(number);
  });

  it('places the body below the tallest allowed date line', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const layout = standardPrescription(null);
    fixture.componentRef.setInput('layout', {
      ...layout,
      dateSlot: { ...layout.dateSlot, style: { ...layout.dateSlot.style, size: 22, spacing: 2 } },
    });
    fixture.componentRef.setInput('date', '24 juin 2026');
    fixture.componentRef.setInput('body', 'Fiction');
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    const body = root.querySelector<HTMLElement>('.rx-body')!;
    // The fixture starts at 46 mm; 44 typographic points span about 15.52 mm.
    expect(parseFloat(body.style.top)).toBeGreaterThan(61.52);
  });

  it('renders dynamic values, explicit direction, shapes and typography without a serial fallback', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const layout = standardPrescription(null);
    const kinds = ['text', 'doctor', 'date', 'serial', 'hline', 'vline', 'rectangle', 'ellipse'];
    fixture.componentRef.setInput('layout', {
      ...layout,
      elements: kinds.map((type, index) => ({
        id: type,
        type,
        text:
          type === 'serial'
            ? 'MUST NOT PRINT'
            : type === 'doctor' || type === 'date'
              ? ''
              : '<b>Literal</b>',
        language: 'ar',
        direction: 'ltr',
        x: 8,
        y: 8 + index * 15,
        width: 40,
        height: 10,
        style: {
          ...layout.bodyStyle,
          font: 'mono',
          bold: true,
          italic: true,
          color: '#123456',
          backgroundColor: '#eeeeee',
          lineWidth: 0.7,
        },
      })),
      dateSlot: { ...layout.dateSlot, x: 65, y: 175, width: 60, height: 10, direction: 'rtl' },
    });
    fixture.componentRef.setInput('doctor', 'Docteur Dynamique');
    fixture.componentRef.setInput('date', '24 juin 2026');
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    expect(root.querySelector('[data-rx-type=serial]')).toBeNull();
    expect(root.textContent).not.toContain('MUST NOT PRINT');
    expect(root.querySelector('[data-rx-type=doctor]')?.textContent).toBe('Docteur Dynamique');
    expect(root.querySelector('[data-rx-type=date]')?.textContent).toBe('24 juin 2026');
    const text = root.querySelector<HTMLElement>('[data-rx-type=text]')!;
    expect(text.dir).toBe('ltr');
    expect(text.textContent).toBe('<b>Literal</b>');
    expect(text.querySelector('b')).toBeNull();
    expect(text.style.height).toBe('10mm');
    expect(text.style.fontFamily).toContain('monospace');
    expect(text.style.fontWeight).toBe('700');
    expect(text.style.fontStyle).toBe('italic');
    expect(text.style.color).toBe('rgb(18, 52, 86)');
    expect(text.style.backgroundColor).toBe('rgb(238, 238, 238)');
    for (const type of ['hline', 'vline', 'rectangle', 'ellipse']) {
      const shape = root.querySelector<HTMLElement>(`[data-rx-type=${type}]`)!;
      expect(shape).not.toBeNull();
      expect(shape.textContent?.trim()).toBe('');
      expect(shape.querySelector<HTMLElement>('.rx-shape')?.style.borderColor).toContain(
        'rgb(18, 52, 86)'
      );
    }
    expect(
      root.querySelector<HTMLElement>('[data-rx-type=ellipse] .rx-shape')?.style.borderRadius
    ).toBe('50%');
    expect(
      root.querySelector<HTMLElement>('[data-rx-type=ellipse] .rx-shape')?.style.backgroundColor
    ).toBe('rgb(238, 238, 238)');
    expect(root.querySelector<HTMLElement>('[data-rx-type=ellipse]')?.style.backgroundColor).toBe(
      'transparent'
    );
    expect(root.querySelector<HTMLElement>('.rx-date')?.style.left).toBe('65mm');
    expect(root.querySelector<HTMLElement>('.rx-date')?.style.width).toBe('60mm');
    expect(root.querySelector('.rx-date')?.getAttribute('dir')).toBe('rtl');
    expect(root.querySelector('.rx-resize-handle')).toBeNull();
    fixture.componentRef.setInput('serial', '00042');
    fixture.detectChanges();
    expect(root.querySelector('.rx-serial .rx-content')?.textContent).toBe('00042');
    fixture.componentRef.setInput('serial', null);
    fixture.componentRef.setInput('editable', true);
    fixture.componentRef.setInput('selected', 'element:serial');
    fixture.detectChanges();
    expect(root.querySelector('[data-rx-type=serial] .rx-content')?.textContent).toBe('N°');
    expect(root.querySelector('[data-rx-type=serial]')?.classList.contains('rx-selected')).toBe(
      true
    );
    expect(root.querySelectorAll('[data-rx-type=serial] .rx-resize-handle')).toHaveLength(8);
    fixture.componentRef.setInput('editable', false);
    fixture.detectChanges();
    expect(root.querySelector('.rx-selected')).toBeNull();
    expect(root.querySelector('.rx-resize-handle')).toBeNull();
    expect(root.querySelector('[data-rx-type=serial]')).toBeNull();
  });

  it('includes a serial in the upper default design without changing legacy text fields', () => {
    const layout = standardPrescription('Docteur Exemple');
    expect(layout.elements[0].text).toBe('Docteur Exemple');
    const serial = layout.elements.find(
      (element) => 'type' in element && element.type === 'serial'
    );
    expect(serial).toBeDefined();
    expect(serial!.y).toBeLessThan(layout.dateSlot.y);
    expect(serial!.text).toBe('');
  });

  it('renders authored lines literally and displays only the supplied date', () => {
    const fixture = TestBed.createComponent(PrescriptionPaper);
    const legacy = standardPrescription(null);
    fixture.componentRef.setInput('layout', {
      ...legacy,
      dateSlot: { ...legacy.dateSlot, enabled: undefined },
    });
    fixture.componentRef.setInput('date', '24 juin 2026');
    fixture.componentRef.setInput('body', 'سطر أول\n<b>Fiction</b>');
    fixture.detectChanges();
    const root: HTMLElement = fixture.nativeElement;
    expect(root.querySelector('.rx-date')?.textContent).toBe('24 juin 2026');
    expect(root.querySelector('.rx-body')?.textContent).toBe('سطر أول\n<b>Fiction</b>');
    expect(root.querySelector('b')).toBeNull();
    expect(root.querySelector('.rx-body')?.getAttribute('dir')).toBe('auto');
  });
});
