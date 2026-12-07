import { Component, ElementRef, computed, inject, input, output } from '@angular/core';
import { prescriptionFont, prescriptionFontCss } from './prescription-fonts';
import { LanguageService } from '../../i18n/language.service';
import { PaperElement, PaperStyle, PrescriptionLayout } from './prescription.model';
import { prescriptionPaperCss } from './prescription-print';

export interface PaperGeometry {
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}
export interface PaperManipulation {
  readonly selection: string | null;
  readonly geometry?: PaperGeometry;
}
type Handle = 'nw' | 'n' | 'ne' | 'e' | 'se' | 's' | 'sw' | 'w';
interface Gesture {
  readonly selection: string;
  readonly pointerId: number;
  readonly clientX: number;
  readonly clientY: number;
  readonly scaleX: number;
  readonly scaleY: number;
  readonly geometry: PaperGeometry;
  readonly handle?: Handle;
}

export function paperTextHeight(style: PaperStyle, text = ''): number {
  return Math.max(
    1,
    (style.size * style.spacing * 25.4 * Math.max(1, text.split('\n').length)) / 72
  );
}

@Component({
  selector: 'app-prescription-paper',
  templateUrl: './prescription-paper.html',
  styles: [
    prescriptionPaperCss,
    `
      .rx-page.rx-editable :is(.rx-element, .rx-date) {
        cursor: move;
        touch-action: none;
      }
      .rx-page.rx-editable .rx-body {
        pointer-events: none;
      }
      .rx-body-sample {
        position: absolute;
        inset: 0;
        overflow: hidden;
        pointer-events: none;
      }
      .rx-selected {
        outline: 2px solid #1d4ed8;
        outline-offset: 1px;
        box-shadow: 0 0 0 1px white;
      }
      .rx-resize-handle {
        position: absolute;
        width: 12px;
        height: 12px;
        padding: 0;
        border: 1px solid #1d4ed8;
        background: white;
        z-index: 2;
        transform: translate(-50%, -50%);
        touch-action: none;
      }
      @media print {
        .rx-selected {
          outline: none;
          box-shadow: none;
        }
        .rx-resize-handle,
        .rx-body-sample {
          display: none;
        }
      }
    `,
  ],
  host: {
    '(document:pointermove)': 'move($event)',
    '(document:pointerup)': 'finish($event)',
    '(document:pointercancel)': 'finish($event)',
    '(window:blur)': 'cancel()',
  },
})
export class PrescriptionPaper {
  readonly layout = input.required<PrescriptionLayout>();
  readonly date = input<string | null>(null);
  readonly dateDay = input<Date | null>(null);
  readonly body = input('');
  readonly bodySample = input('');
  readonly serial = input<string | null>(null);
  readonly doctor = input<string | null>(null);
  /** Gallery-only context; editable doctor elements otherwise use their configured literal first. */
  readonly doctorArabic = input<string | null>(null);
  readonly editable = input(false);
  readonly selected = input<string | null>(null);
  readonly manipulation = output<PaperManipulation>();
  protected readonly i18n = inject(LanguageService);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private gesture: Gesture | null = null;
  protected readonly handles: readonly Handle[] = ['nw', 'n', 'ne', 'e', 'se', 's', 'sw', 'w'];

  protected readonly hasAuthoredDate = computed(() =>
    this.layout().elements.some((element) => element.type === 'date' && element.dateTemplate)
  );

  protected readonly bodyTop = computed(() => {
    const { y, height, style } = this.layout().dateSlot;
    return Math.min(201, y + Math.max(11, (height ?? paperTextHeight(style)) + 2));
  });

  protected readonly bodyHeight = computed(() => {
    const top = this.bodyTop();
    // Text and horizontal separators below the body origin reserve footer space.
    // Frames and other background shapes may deliberately surround the writing area.
    const footerTop = this.layout()
      .elements.filter(
        (element) =>
          element.y >= top &&
          element.x < 140 &&
          element.x + element.width > 8 &&
          this.visible(element) &&
          (element.type === 'hline' || (!this.shape(element) && this.value(element).trim() !== ''))
      )
      .reduce((bottom, element) => Math.min(bottom, element.y - 2), 202);
    return Math.max(0, footerTop - top);
  });

  protected value(element: PaperElement): string {
    switch (element.type) {
      case 'doctor':
        return (
          element.text ||
          (element.language === 'ar' ? (this.doctorArabic() ?? this.doctor()) : this.doctor()) ||
          ''
        );
      case 'date':
        return element.dateTemplate
          ? this.authoredDateValue(element.text)
          : this.dateValue(element.text);
      case 'serial':
        return this.serial() ?? (this.editable() ? 'N°' : '');
      default:
        return this.shape(element) ? '' : element.text;
    }
  }

  protected visible(element: PaperElement): boolean {
    return element.type !== 'serial' || this.serial() !== null || this.editable();
  }

  protected shape(element: PaperElement): boolean {
    return ['hline', 'vline', 'rectangle', 'ellipse'].includes(element.type ?? 'text');
  }

  protected parts(element: PaperElement): string[] {
    const text = this.value(element);
    return element.language === 'ar'
      ? text.split(/(\+?\p{Nd}+(?:[  .-]+\p{Nd}+)+|\+\p{Nd}+)/u)
      : [text];
  }

  protected readonly font = prescriptionFont;

  constructor() {
    const document = this.host.nativeElement.ownerDocument;
    if (!document.querySelector('style[data-rx-fonts]')) {
      const style = document.createElement('style');
      style.dataset['rxFonts'] = '';
      style.textContent = prescriptionFontCss(document.baseURI);
      document.head.append(style);
    }
  }

  private authoredDateValue(text: string): string {
    const day = this.dateDay();
    if (day === null) return text;
    const twoDigits = (value: number) => String(value).padStart(2, '0');
    // Replace one day/month/year placeholder, leaving all surrounding text literal.
    return text.replace(/(?<!\.)\.\.([/-])\.\.\1(\.{2}|\.{4})(?!\.)/u, (_, separator, year) =>
      [
        twoDigits(day.getDate()),
        twoDigits(day.getMonth() + 1),
        year.length === 2 ? twoDigits(day.getFullYear() % 100) : String(day.getFullYear()),
      ].join(separator)
    );
  }

  protected dateValue(prefix = ''): string {
    return this.date() ? `${prefix}${prefix && !/\s$/u.test(prefix) ? ' ' : ''}${this.date()}` : '';
  }

  protected script(part: string, fallback: 'fr' | 'ar'): 'fr' | 'ar' {
    return /\p{Script=Arabic}/u.test(part)
      ? 'ar'
      : /\p{Script=Latin}/u.test(part)
        ? 'fr'
        : fallback;
  }

  protected runs(part: string): string[] {
    // Keep Arabic words/diacritics/joiners together; never split shaping runs into letters.
    return part
      .split(/([\p{Script=Arabic}\p{M}‌‍]+(?:[\s\p{P}\p{N}]+[\p{Script=Arabic}\p{M}‌‍]+)*)/u)
      .filter(Boolean);
  }

  protected handleX(handle: Handle): number {
    return handle.includes('w') ? 0 : handle.includes('e') ? 100 : 50;
  }

  protected handleY(handle: Handle): number {
    return handle.includes('n') ? 0 : handle.includes('s') ? 100 : 50;
  }

  protected pick(event: Event, selection: string | null): void {
    if (!this.editable()) return;
    event.stopPropagation();
    this.manipulation.emit({ selection });
  }

  protected start(event: PointerEvent, selection: string, handle?: Handle): void {
    if (!this.editable() || event.button !== 0) return;
    event.preventDefault();
    event.stopPropagation();
    const page = this.host.nativeElement.querySelector<HTMLElement>('.rx-page');
    const box = page?.getBoundingClientRect();
    if (!box?.width || !box.height) return;
    const geometry = this.geometry(selection);
    if (!geometry) return;
    this.manipulation.emit({ selection });
    this.gesture = {
      selection,
      pointerId: event.pointerId,
      clientX: event.clientX,
      clientY: event.clientY,
      scaleX: 148 / box.width,
      scaleY: 210 / box.height,
      geometry,
      handle,
    };
  }

  protected move(event: PointerEvent): void {
    const gesture = this.gesture;
    if (!gesture || !this.editable() || gesture.pointerId !== event.pointerId) return;
    event.preventDefault();
    const dx = (event.clientX - gesture.clientX) * gesture.scaleX;
    const dy = (event.clientY - gesture.clientY) * gesture.scaleY;
    const original = gesture.geometry;
    const clamp = (value: number, min: number, max: number) => Math.min(max, Math.max(min, value));
    let { x, y, width, height } = original;
    if (!gesture.handle) {
      x = clamp(x + dx, 8, 140 - width);
      y = clamp(y + dy, 8, 202 - height);
    } else {
      const right = x + width;
      const bottom = y + height;
      if (gesture.handle.includes('w')) {
        x = clamp(x + dx, 8, right - 1);
        width = right - x;
      }
      if (gesture.handle.includes('n')) {
        y = clamp(y + dy, 8, bottom - 1);
        height = bottom - y;
      }
      if (gesture.handle.includes('e')) width = clamp(width + dx, 1, 140 - x);
      if (gesture.handle.includes('s')) height = clamp(height + dy, 1, 202 - y);
    }
    const round = (value: number) => Math.round(value * 100) / 100;
    this.manipulation.emit({
      selection: gesture.selection,
      geometry: { x: round(x), y: round(y), width: round(width), height: round(height) },
    });
  }

  protected finish(event: PointerEvent): void {
    if (this.gesture?.pointerId === event.pointerId) this.gesture = null;
  }

  protected cancel(): void {
    this.gesture = null;
  }

  protected key(event: KeyboardEvent, selection: string): void {
    if (!this.editable()) return;
    if (event.key === 'Escape') {
      this.pick(event, null);
      return;
    }
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      this.pick(event, selection);
      return;
    }
    const geometry = this.geometry(selection);
    const delta = event.shiftKey ? 5 : 1;
    if (!geometry || !['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(event.key))
      return;
    event.preventDefault();
    event.stopPropagation();
    this.manipulation.emit({
      selection,
      geometry: {
        ...geometry,
        x: Math.min(
          140 - geometry.width,
          Math.max(
            8,
            geometry.x +
              (event.key === 'ArrowLeft' ? -delta : event.key === 'ArrowRight' ? delta : 0)
          )
        ),
        y: Math.min(
          202 - geometry.height,
          Math.max(
            8,
            geometry.y + (event.key === 'ArrowUp' ? -delta : event.key === 'ArrowDown' ? delta : 0)
          )
        ),
      },
    });
  }

  private geometry(selection: string): PaperGeometry | null {
    if (selection === 'date') {
      const slot = this.layout().dateSlot;
      return {
        x: slot.x ?? 8,
        y: slot.y,
        width: slot.width ?? 132,
        height: slot.height ?? paperTextHeight(slot.style),
      };
    }
    const element = this.layout().elements.find((entry) => selection === `element:${entry.id}`);
    if (!element) return null;
    const node = Array.from(
      this.host.nativeElement.querySelectorAll<HTMLElement>('[data-rx-id]')
    ).find((entry) => entry.dataset['rxId'] === selection);
    const pageHeight =
      this.host.nativeElement.querySelector('.rx-page')?.getBoundingClientRect().height ?? 0;
    const measured = pageHeight
      ? ((node?.getBoundingClientRect().height ?? 0) * 210) / pageHeight
      : 0;
    return {
      x: element.x,
      y: element.y,
      width: element.width,
      height: element.height ?? (measured || paperTextHeight(element.style, this.value(element))),
    };
  }
}
