import {
  buildPrintDocument,
  copyQuantity,
  paperFits,
  printPrescription,
} from './prescription-print';

function fittingPaper(): HTMLElement {
  const page = document.createElement('article');
  page.className = 'rx-page';
  page.innerHTML =
    '<div class="rx-date"></div><div class="rx-body"></div><div class="rx-element rx-serial"><span class="rx-content">9-9999-9</span></div>';
  return page;
}

function mockPaperMeasurements(): void {
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (
    this: HTMLElement
  ) {
    return this.classList.contains('rx-page')
      ? new DOMRect(0, 0, 1480, 2100)
      : new DOMRect(80, 80, 300, 50);
  });
  vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(300);
  vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockReturnValue(50);
  vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get').mockReturnValue(50);
}

describe('prescription print document', () => {
  it('preserves script typography, RTL text and local font faces in the same print renderer', () => {
    const source = fittingPaper();
    const text = document.createElement('div');
    text.className = 'rx-element';
    text.dir = 'rtl';
    text.lang = 'ar';
    text.style.cssText =
      'font-family: Amiri; font-size: 14pt; font-weight: 700; font-style: italic; text-align: right; left: 80mm; top: 20mm';
    text.textContent = 'سَلْمَى — Fiction';
    source.append(text);
    const target = document.implementation.createHTMLDocument();
    expect(buildPrintDocument(target, source, 1)).toBe(true);
    const printed = target.querySelector<HTMLElement>('[lang=ar]')!;
    expect(printed.textContent).toBe(text.textContent);
    expect(printed.dir).toBe('rtl');
    expect(printed.style.cssText).toBe(text.style.cssText);
    expect(target.head.textContent).toContain('Noto Naskh Arabic');
    expect(target.head.textContent).toContain('amiri-arabic-700-normal.woff2');
    expect(target.head.textContent).toContain('size: A5 portrait');
    expect(target.head.textContent).not.toContain('fonts.googleapis');
  });
  afterEach(() => {
    vi.restoreAllMocks();
    document.querySelectorAll('.rx-page, iframe').forEach((element) => element.remove());
    Reflect.deleteProperty(document, 'fonts');
  });

  it('ignores selection handles when measuring content and restores their display', () => {
    const page = fittingPaper();
    mockPaperMeasurements();
    const selected = page.querySelector<HTMLElement>('.rx-element')!;
    const handle = document.createElement('button');
    handle.className = 'rx-resize-handle';
    selected.append(handle);
    vi.spyOn(HTMLElement.prototype, 'scrollWidth', 'get').mockImplementation(function (
      this: HTMLElement
    ) {
      return this.querySelector<HTMLElement>('.rx-resize-handle')?.style.display === '' ? 305 : 300;
    });
    expect(paperFits(page)).toBe(true);
    expect(handle.style.display).toBe('');
    Object.defineProperty(selected, 'scrollWidth', { value: 320 });
    expect(paperFits(page)).toBe(false);
    expect(handle.style.display).toBe('');
  });

  it('rejects body text exceeding its reserved footer space before constructing a print job', async () => {
    const page = fittingPaper();
    document.body.append(page);
    mockPaperMeasurements();
    vi.spyOn(HTMLElement.prototype, 'scrollWidth', 'get').mockReturnValue(300);
    const body = page.querySelector<HTMLElement>('.rx-body')!;
    body.style.height = '108mm';
    body.textContent = Array(18).fill('Fiction').join('\n');
    Object.defineProperties(body, {
      clientHeight: { value: 1080 },
      scrollHeight: { value: 1220 },
    });
    Object.defineProperty(document, 'fonts', {
      configurable: true,
      value: { ready: Promise.resolve() },
    });
    expect(await printPrescription(page, 1, new AbortController().signal)).toBe('overflow');
    expect(document.querySelector('iframe')).toBeNull();
    expect(body.textContent).toBe(Array(18).fill('Fiction').join('\n'));
  });

  it('validates every rendered batch sheet after replacing its serial before printing', async () => {
    const page = fittingPaper();
    document.body.append(page);
    mockPaperMeasurements();
    vi.spyOn(HTMLElement.prototype, 'scrollWidth', 'get').mockReturnValue(300);
    Object.defineProperty(document, 'fonts', {
      configurable: true,
      value: { ready: Promise.resolve() },
    });
    const nativePrint = vi.fn();
    const append = document.body.append.bind(document.body);
    vi.spyOn(document.body, 'append').mockImplementation((...nodes) => {
      append(...nodes);
      for (const node of nodes) {
        if (!(node instanceof HTMLIFrameElement)) continue;
        const target = node.contentDocument!;
        Object.defineProperty(target, 'fonts', {
          configurable: true,
          value: { ready: Promise.resolve() },
        });
        node.contentWindow!.print = nativePrint;
        const replace = target.body.replaceChildren.bind(target.body);
        vi.spyOn(target.body, 'replaceChildren').mockImplementation((...children) => {
          replace(...children);
          target
            .querySelectorAll<HTMLElement>('.rx-page, .rx-element, .rx-date, .rx-body')
            .forEach((element) => {
              element.getBoundingClientRect = () =>
                element.classList.contains('rx-page')
                  ? new DOMRect(0, 0, 1480, 2100)
                  : new DOMRect(80, 80, 300, 50);
              Object.defineProperties(element, {
                clientWidth: { value: 300 },
                clientHeight: { value: 50 },
                scrollHeight: { value: 50 },
                scrollWidth: {
                  get: () =>
                    element.classList.contains('rx-serial') && element.textContent === '10-0000-0'
                      ? 320
                      : 300,
                },
              });
            });
        });
      }
    });
    expect(
      await printPrescription(page, 2, new AbortController().signal, ['9-9999-9', '10-0000-0'])
    ).toBe('overflow');
    expect(nativePrint).not.toHaveBeenCalled();
    expect(document.querySelector('iframe')).toBeNull();
  });
  it('accepts positive whole quantities and rejects invalid quantities', () => {
    for (const value of [1, 3, 50, 51]) expect(copyQuantity(value)).toBe(value);
    for (const value of [null, 0, -1, 1.5, NaN, Infinity]) {
      expect(copyQuantity(value)).toBeNull();
    }
  });

  it('builds exactly the requested pages from only the selected paper', () => {
    const source = document.createElement('article');
    source.className = 'rx-page';
    source.textContent = 'نص <b>fictif</b>';
    const isolated = document.implementation.createHTMLDocument();
    expect(buildPrintDocument(isolated, source, 3)).toBe(true);
    expect(isolated.querySelectorAll('.rx-page')).toHaveLength(3);
    expect(isolated.body.textContent).toBe('نص <b>fictif</b>'.repeat(3));
    expect(isolated.querySelector('b')).toBeNull();
    expect(isolated.querySelector('style')?.textContent).toContain('size: A5 portrait');
    expect(isolated.querySelector('style')?.textContent).toContain('.rx-page + .rx-page');
  });

  it('uses the allocated serial for each sheet without changing the preview or saved design', () => {
    const source = document.createElement('article');
    source.className = 'rx-page';
    const serial = document.createElement('span');
    serial.className = 'rx-serial';
    serial.textContent = '1-0000-0';
    source.append(serial);
    const isolated = document.implementation.createHTMLDocument();
    expect(buildPrintDocument(isolated, source, 3, ['1-0000-0', '1-0000-1', '1-0000-2'])).toBe(
      true
    );
    expect(Array.from(isolated.querySelectorAll('.rx-serial'), (node) => node.textContent)).toEqual(
      ['1-0000-0', '1-0000-1', '1-0000-2']
    );
    expect(serial.textContent).toBe('1-0000-0');
  });

  it('rejects mismatched allocation counts rather than duplicating serials', () => {
    const source = document.createElement('article');
    const isolated = document.implementation.createHTMLDocument();
    expect(buildPrintDocument(isolated, source, 3, ['1-0000-0'])).toBe(false);
    expect(isolated.body.children).toHaveLength(0);
  });

  it('rejects a document too large to construct before allocating sheets', () => {
    const source = document.createElement('article');
    source.className = 'rx-page';
    const isolated = document.implementation.createHTMLDocument();
    expect(buildPrintDocument(isolated, source, Number.MAX_SAFE_INTEGER)).toBe(false);
    expect(isolated.body.children).toHaveLength(0);
  });
});
