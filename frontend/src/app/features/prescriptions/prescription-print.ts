import { prescriptionFontCss } from './prescription-fonts';

export const prescriptionPaperCss = `
.rx-page { position: relative; box-sizing: border-box; width: 148mm; height: 210mm;
  background: white; color: black; overflow: hidden; }
.rx-element, .rx-date, .rx-body { position: absolute; box-sizing: border-box;
  white-space: pre-wrap; overflow-wrap: anywhere; unicode-bidi: plaintext; }
.rx-date, .rx-body { left: 8mm; right: 8mm; }
.rx-element { unicode-bidi: isolate; }
`;

const printCss = `${prescriptionPaperCss}
@page { size: A5 portrait; margin: 0; }
html, body { margin: 0; padding: 0; }
.rx-page { print-color-adjust: exact; -webkit-print-color-adjust: exact; }
.rx-resize-handle, .rx-selection-handle { display: none !important; }
.rx-selected { outline: none !important; }
.rx-page + .rx-page { break-before: page; }
`;

export function copyQuantity(value: number | null): number | null {
  return value !== null && Number.isSafeInteger(value) && value >= 1 ? value : null;
}

function canConstructJob(source: HTMLElement, count: number): boolean {
  const nodes = 1 + source.querySelectorAll('*').length;
  return copyQuantity(count) !== null && count <= Math.floor(50_000 / nodes);
}

export function buildPrintDocument(
  target: Document,
  source: HTMLElement,
  count: number,
  serials?: readonly string[]
): boolean {
  if (!canConstructJob(source, count) || (serials !== undefined && serials.length !== count))
    return false;
  target.title = 'Prescription';
  const css = target.createElement('style');
  css.textContent = prescriptionFontCss(source.ownerDocument.baseURI) + printCss;
  target.head.append(css);
  const pages = target.createDocumentFragment();
  for (let i = 0; i < count; i++) {
    const page = target.importNode(source, true);
    page
      .querySelectorAll('.rx-resize-handle, .rx-selection-handle')
      .forEach((handle) => handle.remove());
    page
      .querySelectorAll('.rx-selected')
      .forEach((element) => element.classList.remove('rx-selected'));
    page.querySelectorAll<HTMLElement>('.rx-serial').forEach((element) => {
      if (serials) (element.querySelector('.rx-content') ?? element).textContent = serials[i];
      else element.remove();
    });
    pages.append(page);
  }
  target.body.replaceChildren(pages);
  return true;
}

export function paperFits(page: HTMLElement): boolean {
  const date = page.querySelector<HTMLElement>('.rx-date');
  const body = page.querySelector<HTMLElement>('.rx-body');
  if (!date || !body) return false;
  const paper = page.getBoundingClientRect();
  const marginX = (paper.width * 8) / 148;
  const marginY = (paper.height * 8) / 210;
  // Deliberate overlap (borders, shapes, text) is legal in the free-form designer.
  // Overflow and out-of-printable-page geometry are not.
  const handles = Array.from(
    page.querySelectorAll<HTMLElement>('.rx-resize-handle, .rx-selection-handle')
  );
  const displays = handles.map((handle) => ({
    value: handle.style.getPropertyValue('display'),
    priority: handle.style.getPropertyPriority('display'),
  }));
  try {
    handles.forEach((handle) => handle.style.setProperty('display', 'none', 'important'));
    return Array.from(page.querySelectorAll<HTMLElement>('.rx-element, .rx-date, .rx-body')).every(
      (element) => {
        const box = element.getBoundingClientRect();
        return (
          box.left >= paper.left + marginX - 1 &&
          box.top >= paper.top + marginY - 1 &&
          box.right <= paper.right - marginX + 1 &&
          box.bottom <= paper.bottom - marginY + 1 &&
          element.scrollWidth <= element.clientWidth + 1 &&
          element.scrollHeight <= element.clientHeight + 1
        );
      }
    );
  } finally {
    handles.forEach((handle, index) => {
      const display = displays[index];
      if (display.value) handle.style.setProperty('display', display.value, display.priority);
      else handle.style.removeProperty('display');
    });
  }
}

export type PrintResult = 'ready' | 'overflow' | 'tooLarge' | 'unavailable' | 'cancelled';

export async function printPrescription(
  source: HTMLElement,
  count: number,
  signal: AbortSignal,
  serials?: readonly string[]
): Promise<PrintResult> {
  const document = source.ownerDocument;
  await document.fonts.ready;
  if (signal.aborted || !source.isConnected) return 'cancelled';
  if (!paperFits(source)) return 'overflow';
  if (!canConstructJob(source, count)) return 'tooLarge';
  const frame = document.createElement('iframe');
  frame.title = 'Prescription';
  frame.tabIndex = -1;
  frame.setAttribute('aria-hidden', 'true');
  frame.style.cssText = 'position:fixed;left:-10000px;top:0;width:148mm;height:210mm;border:0';
  document.body.append(frame);
  const target = frame.contentDocument;
  const view = frame.contentWindow;
  if (!target || !view) {
    frame.remove();
    return 'unavailable';
  }
  const dispose = () => {
    frame.remove();
    signal.removeEventListener('abort', dispose);
  };
  signal.addEventListener('abort', dispose, { once: true });
  try {
    if (!buildPrintDocument(target, source, count, serials)) {
      dispose();
      return 'tooLarge';
    }
    target.body.getBoundingClientRect();
    await target.fonts.ready;
    if (signal.aborted || !source.isConnected) {
      dispose();
      return 'cancelled';
    }
    if (!Array.from(target.querySelectorAll<HTMLElement>('.rx-page')).every(paperFits)) {
      dispose();
      return 'overflow';
    }
    view.addEventListener('afterprint', dispose, { once: true });
    view.print();
    return 'ready';
  } catch {
    dispose();
    return 'unavailable';
  }
}
