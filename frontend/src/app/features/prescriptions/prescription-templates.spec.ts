import {
  prescriptionGalleryBody,
  prescriptionGalleryDoctor,
  prescriptionModels,
} from './prescription-templates';
import { PaperElement, PaperStyle } from './prescription.model';

const shapes = new Set(['hline', 'vline', 'rectangle', 'ellipse']);

function textHeight(style: PaperStyle, lines: number): number {
  return (style.size * style.spacing * 25.4 * lines) / 72;
}

function requiredElement(elements: readonly PaperElement[], id: string): PaperElement {
  const element = elements.find((entry) => entry.id === id);
  if (!element) throw new Error(`Missing template element: ${id}`);
  return element;
}

describe('prescription gallery models', () => {
  it('offers exactly the three translated, populated A5 designs', () => {
    expect(
      prescriptionModels.map(({ id, nameKey, descriptionKey }) => ({
        id,
        nameKey,
        descriptionKey,
      }))
    ).toEqual([
      { id: 'classic', nameKey: 'rxModelClassic', descriptionKey: 'rxModelClassicDescription' },
      { id: 'cabinet', nameKey: 'rxModelCabinet', descriptionKey: 'rxModelCabinetDescription' },
      { id: 'modern', nameKey: 'rxModelModern', descriptionKey: 'rxModelModernDescription' },
    ]);
    for (const model of prescriptionModels) {
      const { elements } = model.create();
      expect(elements.length).toBeGreaterThan(8);
      expect(elements.length).toBeLessThanOrEqual(24);
      expect(
        elements.filter((element) => element.type === 'text' && element.text.trim()).length
      ).toBeGreaterThanOrEqual(6);
      expect(new Set(elements.map(({ id }) => id)).size).toBe(elements.length);
    }
  });

  it('keeps French physically left and Arabic physically right regardless of UI direction', () => {
    for (const model of prescriptionModels) {
      const { elements } = model.create();
      const french = requiredElement(elements, 'doctor-fr');
      const arabic = requiredElement(elements, 'doctor-ar');
      expect([french.type, french.language, french.direction, french.style.align]).toEqual([
        'doctor',
        'fr',
        'ltr',
        'left',
      ]);
      expect([arabic.type, arabic.language, arabic.direction, arabic.style.align]).toEqual([
        'doctor',
        'ar',
        'rtl',
        'right',
      ]);
      expect(french.x + french.width).toBeLessThanOrEqual(arabic.x);
      const frenchContact = requiredElement(elements, 'address-fr');
      const arabicContact = requiredElement(elements, 'address-ar');
      expect(frenchContact.x + frenchContact.width).toBeLessThanOrEqual(arabicContact.x);
      expect([frenchContact.direction, arabicContact.direction]).toEqual(['ltr', 'rtl']);
    }
  });

  it('composes a classic serif header with four qualification lines per side and a central serial', () => {
    const { elements } = prescriptionModels[0].create();
    const french = requiredElement(elements, 'doctor-fr');
    const arabic = requiredElement(elements, 'doctor-ar');
    const serial = requiredElement(elements, 'serial');
    expect(french.style.font).toBe('serif');
    expect(french.style.latinFont).toBe('times-new-roman');
    expect(arabic.style.arabicFont).toBe('amiri');
    expect(serial.x).toBeGreaterThanOrEqual(french.x + french.width);
    expect(serial.x + serial.width).toBeLessThanOrEqual(arabic.x);
    expect(serial.x + serial.width / 2).toBe(74);
    expect(serial.y).toBeLessThan(20);
    for (const language of ['fr', 'ar']) {
      const qualifications = elements.filter((element) =>
        element.id.startsWith(`qualification-${language}-`)
      );
      expect(qualifications.length).toBe(4);
      expect(qualifications.every(({ text }) => text.trim().length > 0)).toBe(true);
    }
    const separator = requiredElement(elements, 'footer-rule');
    expect(separator.type).toBe('hline');
    expect(separator.y).toBeGreaterThanOrEqual(180);
    expect(separator.style.lineWidth).toBeLessThanOrEqual(0.3);
  });

  it('uses genuinely distinct geometry, decoration, color and font choices', () => {
    const layouts = prescriptionModels.map((model) => model.create());
    expect(
      new Set(
        layouts.map(({ elements }) =>
          JSON.stringify(elements.map(({ x, y, width, height }) => [x, y, width, height]))
        )
      ).size
    ).toBe(3);
    expect(
      new Set(
        layouts.map(({ elements }) =>
          JSON.stringify(
            elements.filter((element) => shapes.has(element.type ?? '')).map(({ type }) => type)
          )
        )
      ).size
    ).toBe(3);
    expect(
      new Set(layouts.map(({ elements }) => requiredElement(elements, 'doctor-fr').style.latinFont))
        .size
    ).toBe(3);
    expect(
      new Set(layouts.map(({ elements }) => requiredElement(elements, 'doctor-fr').style.color))
        .size
    ).toBe(3);
    expect(layouts[1].elements.some(({ type }) => type === 'rectangle')).toBe(true);
    expect(requiredElement(layouts[1].elements, 'doctor-fr').style.color).toBe('#165b47');
    expect(requiredElement(layouts[2].elements, 'doctor-fr').style.font).toBe('sans');
    expect(requiredElement(layouts[2].elements, 'doctor-fr').width).not.toBe(
      requiredElement(layouts[2].elements, 'doctor-ar').width
    );
  });

  it('stores the date placeholder only in the classic model and keeps gallery samples separate', () => {
    expect(prescriptionGalleryDoctor).toBe('Dr Inès Exemple');
    expect(prescriptionGalleryBody).toContain('illustration');
    for (const model of prescriptionModels) {
      const layout = model.create();
      expect(layout.elements.filter(({ type }) => type === 'doctor').length).toBe(2);
      expect(layout.elements.filter(({ type }) => type === 'serial').length).toBe(1);
      expect(layout.elements.filter(({ type }) => type === 'date').length).toBe(1);
      for (const element of layout.elements.filter(
        ({ type }) => type === 'doctor' || type === 'serial'
      )) {
        expect(element.text).toBe('');
      }
      const date = requiredElement(layout.elements, 'date');
      expect(date.text).toBe(model.id === 'classic' ? 'Date : ../../..' : '');
      expect(date.style.align).toBe('center');
      expect(date.x + date.width / 2).toBe(74);
      expect(layout.dateSlot.enabled).toBe(false);
      expect(layout.dateSlot.text).toBe('');
      expect(layout.dateSlot.y).toBe(60);
      const serialized = JSON.stringify(layout);
      expect(serialized).not.toContain(prescriptionGalleryDoctor);
      expect(serialized).not.toContain(prescriptionGalleryBody);
      expect(serialized).not.toMatch(/JJ\/MM|DD\/MM|Ordonnance|Diagnostic|Cachet/i);
    }
  });

  it('fits every editable element inside the A5 margins with adequate explicit text heights', () => {
    for (const model of prescriptionModels) {
      const layout = model.create();
      for (const element of layout.elements) {
        expect(element.x).toBeGreaterThanOrEqual(8);
        expect(element.y).toBeGreaterThanOrEqual(8);
        expect(element.width).toBeGreaterThan(0);
        expect(element.height).toBeDefined();
        expect(element.height!).toBeGreaterThan(0);
        expect(element.x + element.width).toBeLessThanOrEqual(140);
        expect(element.y + element.height!).toBeLessThanOrEqual(202);
        expect(element.style.size).toBeGreaterThanOrEqual(8);
        expect(element.style.size).toBeLessThanOrEqual(22);
        expect(element.style.spacing).toBeGreaterThanOrEqual(1);
        expect(element.style.spacing).toBeLessThanOrEqual(2);
        if (!shapes.has(element.type ?? '')) {
          expect(element.height!).toBeGreaterThanOrEqual(
            textHeight(element.style, element.text.split('\n').length)
          );
          if (element.language === 'ar') {
            expect(element.style.spacing).toBeGreaterThanOrEqual(1.4);
            expect(element.style.spacing).toBeLessThanOrEqual(1.7);
          }
        }
      }
    }
  });

  it('keeps bilingual contacts below 180 mm and reserves an unstructured handwriting area', () => {
    for (const model of prescriptionModels) {
      const { elements } = model.create();
      for (const language of ['fr', 'ar']) {
        const address = requiredElement(elements, `address-${language}`);
        const phone = requiredElement(elements, `phone-${language}`);
        expect(address.y).toBeGreaterThanOrEqual(180);
        expect(phone.y).toBeGreaterThanOrEqual(180);
        expect(address.text).toContain(language === 'fr' ? 'exemple' : 'مثال');
        expect(phone.text).toContain('+216 00 000 000');
      }
      expect(elements.filter(({ y, height }) => y < 180 && y + height! > 74)).toEqual([]);
    }
  });

  it('returns independent layouts, element arrays, elements and nested styles on every call', () => {
    for (const model of prescriptionModels) {
      const first = model.create();
      const second = model.create();
      expect(first).toEqual(second);
      expect(first).not.toBe(second);
      expect(first.elements).not.toBe(second.elements);
      for (let index = 0; index < first.elements.length; index++) {
        expect(first.elements[index]).not.toBe(second.elements[index]);
        expect(first.elements[index].style).not.toBe(second.elements[index].style);
      }
      const styles = [
        ...first.elements.map(({ style }) => style),
        first.dateSlot.style,
        first.bodyStyle,
      ];
      expect(new Set(styles).size).toBe(styles.length);
      Object.assign(first.elements[0], { text: 'Modification fictive' });
      Object.assign(first.elements[0].style, { size: 22 });
      Object.assign(first.dateSlot, { y: 120 });
      Object.assign(first.dateSlot.style, { color: '#ff0000' });
      Object.assign(first.bodyStyle, { spacing: 2 });
      expect(model.create()).toEqual(second);
    }
  });
});
