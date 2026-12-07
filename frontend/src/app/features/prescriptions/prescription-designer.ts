import {
  Component,
  DestroyRef,
  ElementRef,
  computed,
  effect,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { toSignal, takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule } from '@angular/forms';
import { AuthService } from '../../auth/auth.service';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import {
  PRESCRIPTION_CONTEXT_HEADER,
  PrescriptionApi,
  prescriptionError,
} from './prescription-api';
import { PrescriptionJob } from './prescription-job';
import { PaperManipulation, PrescriptionPaper, paperTextHeight } from './prescription-paper';
import { paperFits } from './prescription-print';
import {
  formatPrescriptionDate,
  PaperElement,
  PaperElementType,
  PaperDirection,
  PaperStyle,
  PrescriptionLayout,
  standardPrescription,
  textStyle,
} from './prescription.model';

import { latinFonts, arabicFonts, prescriptionFont } from './prescription-fonts';
import {
  prescriptionModels,
  prescriptionGalleryDoctor,
  prescriptionGalleryBody,
} from './prescription-templates';

const elementLabels = ['rxName', 'rxSpecialty', 'rxAddress', 'rxTelephone'] as const;
interface DesignScope {
  account: string | undefined;
  revision: number;
}

type Selection = 'date' | 'body' | `element:${string}`;
type DesignResult =
  | { scope: DesignScope; status: 'ready'; token: string }
  | { scope: DesignScope; status: 'error'; error: TranslationKey };

@Component({
  selector: 'app-prescription-designer',
  imports: [ReactiveFormsModule, PrescriptionPaper, PrescriptionJob],
  templateUrl: './prescription-designer.html',
  styleUrls: ['./prescription-workspace.scss', './prescription-designer.scss'],
})
export class PrescriptionDesigner {
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(PrescriptionApi);
  private readonly auth = inject(AuthService);
  private readonly workspace = viewChild<ElementRef<HTMLElement>>('workspace');
  private readonly paper = viewChild<ElementRef<HTMLElement>>('paper');
  protected readonly workspaceStart = signal<string | null>(null);
  protected readonly previewScale = signal(1);
  protected readonly revision = signal(0);
  private readonly scope = computed(() => ({
    account: this.auth.account()?.id,
    revision: this.revision(),
  }));
  private readonly loaded = signal<DesignResult | null>(null);
  protected readonly printOptionsOpen = signal(false);
  protected readonly context = computed(() => {
    const result = this.loaded();
    return result?.scope === this.scope() ? result : null;
  });
  private fullName: string | null = null;
  private nextId = 0;
  protected readonly base = signal<PrescriptionLayout>(standardPrescription(null));
  protected readonly selection = signal<Selection>('element:fr-0');
  protected readonly saving = signal(false);
  protected readonly message = signal<TranslationKey | null>(null);
  protected readonly date = computed(() =>
    formatPrescriptionDate(new Date(), this.i18n.language())
  );
  protected readonly latinFonts = latinFonts.map((font) => ({
    ...font,
    family: prescriptionFont({ ...textStyle, latinFont: font.id }, 'fr'),
  }));
  protected readonly arabicFonts = arabicFonts.map((font) => ({
    ...font,
    family: prescriptionFont({ ...textStyle, arabicFont: font.id }, 'ar'),
  }));
  protected readonly font = prescriptionFont;
  protected readonly latinFontSample = 'Dr Mohamed Triki — Spécialiste';
  protected readonly arabicFontSample = 'الدكتور محمد التريكي — الاختصاص';
  protected readonly models = prescriptionModels.map((model) => ({
    ...model,
    preview: model.create(),
  }));
  protected readonly galleryDoctor = prescriptionGalleryDoctor;
  protected readonly galleryBody = prescriptionGalleryBody;
  protected readonly gallerySerial = new Intl.NumberFormat('en', {
    useGrouping: false,
    minimumIntegerDigits: 5,
  }).format(1);
  protected loadModel(id: string): void {
    if (this.saving()) return;
    const model = prescriptionModels.find((model) => model.id === id);
    if (model) {
      this.open(model.create());
      this.message.set('rxModelDraft');
    }
  }
  protected readonly palette = [
    '#000000',
    '#475569',
    '#1e3a8a',
    '#166534',
    '#991b1b',
    '#92400e',
    '#ffffff',
  ];
  protected readonly tools: readonly { type: PaperElementType; label: TranslationKey }[] = [
    { type: 'text', label: 'rxAdd' },
    { type: 'hline', label: 'rxAddLine' },
    { type: 'vline', label: 'rxAddVerticalLine' },
    { type: 'rectangle', label: 'rxAddRectangle' },
    { type: 'ellipse', label: 'rxAddEllipse' },
    { type: 'doctor', label: 'rxAddDoctor' },
    { type: 'date', label: 'rxAddDate' },
    { type: 'serial', label: 'rxAddSerial' },
  ];
  protected readonly selectedType = computed(
    () =>
      this.base().elements.find((element) => this.selection() === `element:${element.id}`)?.type ??
      'text'
  );
  protected readonly shapeSelected = computed(() =>
    ['hline', 'vline', 'rectangle', 'ellipse'].includes(this.selectedType())
  );
  protected readonly canvasSelection = signal<string | null>('element:fr-0');

  protected jumpTo(heading: HTMLElement): void {
    heading.focus({ preventScroll: true });
    heading.scrollIntoView?.({ block: 'start' });
  }
  protected readonly editor = new FormGroup({
    text: new FormControl('', { nonNullable: true }),
    dateEnabled: new FormControl(false, { nonNullable: true }),
    latinFont: new FormControl<NonNullable<PaperStyle['latinFont']> | ''>('', {
      nonNullable: true,
    }),
    arabicFont: new FormControl<NonNullable<PaperStyle['arabicFont']> | ''>('', {
      nonNullable: true,
    }),
    language: new FormControl<'fr' | 'ar'>('fr', { nonNullable: true }),
    x: new FormControl<number | null>(8),
    y: new FormControl<number | null>(8),
    width: new FormControl<number | null>(64),
    height: new FormControl<number | null>(6),
    direction: new FormControl<PaperDirection>('ltr', { nonNullable: true }),
    bold: new FormControl(false, { nonNullable: true }),
    italic: new FormControl(false, { nonNullable: true }),
    color: new FormControl('#000000', { nonNullable: true }),
    backgroundColor: new FormControl('transparent', { nonNullable: true }),
    lineWidth: new FormControl<number | null>(0.3),
    font: new FormControl<PaperStyle['font']>('sans', { nonNullable: true }),
    size: new FormControl<number | null>(11),
    align: new FormControl<PaperStyle['align']>('left', { nonNullable: true }),
    spacing: new FormControl<number | null>(1.3),
  });
  private readonly edits = toSignal(this.editor.valueChanges, {
    initialValue: this.editor.getRawValue(),
  });
  protected readonly fontPreviewStyle = computed(() => {
    const { font, latinFont, arabicFont } = this.edits();
    return {
      ...textStyle,
      font: font ?? textStyle.font,
      latinFont: latinFont || undefined,
      arabicFont: arabicFont || undefined,
    };
  });
  protected readonly layout = computed(() => {
    const base = this.base();
    const selection = this.selection();
    const {
      text,
      dateEnabled,
      latinFont,
      arabicFont,
      language,
      x,
      y,
      width,
      height,
      direction,
      font,
      size,
      align,
      spacing,
      bold,
      italic,
      color,
      backgroundColor,
      lineWidth,
    } = this.edits();
    const style = (previous: PaperStyle): PaperStyle => ({
      ...previous,
      latinFont: latinFont || undefined,
      arabicFont: arabicFont || undefined,
      font: font ?? previous.font,
      align: align ?? previous.align,
      size: size ?? previous.size,
      spacing: spacing ?? previous.spacing,
      bold: bold ?? previous.bold,
      italic: italic ?? previous.italic,
      color: color ?? previous.color,
      backgroundColor:
        backgroundColor === 'transparent'
          ? undefined
          : (backgroundColor ?? previous.backgroundColor),
      lineWidth: lineWidth ?? previous.lineWidth,
    });
    if (selection === 'body') return { ...base, bodyStyle: style(base.bodyStyle) };
    if (selection === 'date') {
      return {
        ...base,
        dateSlot: {
          ...base.dateSlot,
          enabled: dateEnabled,
          text: text || undefined,
          x: x ?? base.dateSlot.x,
          y: y ?? base.dateSlot.y,
          width: width ?? base.dateSlot.width,
          height:
            height === paperTextHeight(base.dateSlot.style) && base.dateSlot.height === undefined
              ? undefined
              : (height ?? base.dateSlot.height),
          direction: direction ?? base.dateSlot.direction,
          style: style(base.dateSlot.style),
        },
      };
    }
    return {
      ...base,
      elements: base.elements.map((element) =>
        selection === `element:${element.id}`
          ? {
              ...element,
              text: text ?? '',
              language: language ?? element.language,
              x: x ?? element.x,
              y: y ?? element.y,
              width: width ?? element.width,
              height:
                height === paperTextHeight(element.style, element.text) &&
                element.height === undefined
                  ? undefined
                  : (height ?? element.height),
              direction: direction ?? element.direction,
              style: style(element.style),
            }
          : element
      ),
    };
  });

  constructor() {
    effect((cleanup) => {
      const workspace = this.workspace()?.nativeElement;
      const preview = this.paper()?.nativeElement;
      if (!workspace || !preview || typeof ResizeObserver === 'undefined') return;
      const observer = new ResizeObserver(([entry]) => {
        // Reserve the controls above the workspace even before the page has been scrolled.
        this.workspaceStart.set(
          `${Math.ceil(workspace.getBoundingClientRect().top + window.scrollY)}px`
        );
        const { width } = entry.contentRect;
        const paperWidth = 148 * (96 / 25.4);
        this.previewScale.set(width > 0 ? Math.min(1, width / paperWidth) : 1);
      });
      observer.observe(preview);
      cleanup(() => observer.disconnect());
    });

    effect((cleanup) => {
      const scope = this.scope();
      this.saving.set(false);
      this.message.set(null);
      this.printOptionsOpen.set(false);
      if (!scope.account) return;
      const request = this.api.openDesign().subscribe({
        next: ({ body, headers }) => {
          const token = headers.get(PRESCRIPTION_CONTEXT_HEADER);
          if (!body || !token?.trim()) {
            this.loaded.set({ scope, status: 'error', error: 'rxMissingContext' });
            return;
          }
          this.fullName = body.doctorFullName;
          this.open(body.savedDesign ?? standardPrescription(this.fullName));
          this.loaded.set({ scope, status: 'ready', token });
        },
        error: (error: unknown) =>
          this.loaded.set({
            scope,
            status: 'error',
            error: prescriptionError(error, 'rxUnavailable'),
          }),
      });
      cleanup(() => request.unsubscribe());
    });
  }

  protected elementLabel(element: PaperElement): string {
    const standard = /^(fr|ar)-([0-3])$/.exec(element.id);
    const tool = this.tools.find((entry) => entry.type === element.type);
    const text = standard
      ? this.i18n.text(elementLabels[Number(standard[2])])
      : this.i18n.text(tool?.label ?? 'rxText');
    return `${element.language.toUpperCase()} — ${text}${!standard && element.text ? `: ${element.text.slice(0, 24)}` : ''}`;
  }

  protected choose(value: string): void {
    const layout = this.layout();
    const element = layout.elements.find(({ id }) => value === `element:${id}`);
    if (value === 'date' || value === 'body' || element) {
      this.select(layout, element ? `element:${element.id}` : value === 'date' ? 'date' : 'body');
    }
  }

  protected retry(): void {
    this.revision.update((value) => value + 1);
  }

  protected reset(): void {
    this.open(standardPrescription(this.fullName));
    this.message.set(null);
  }

  protected add(type: PaperElementType = 'text'): void {
    const layout = this.layout();
    if (layout.elements.length >= 24) return;
    const id = this.uniqueId(layout, type);
    const element: PaperElement = {
      id,
      type,
      text: '',
      language: 'fr',
      direction: 'ltr',
      x: 8,
      y: 65,
      width: type === 'vline' ? 2 : 64,
      height:
        type === 'hline'
          ? 2
          : type === 'vline' || type === 'rectangle' || type === 'ellipse'
            ? 25
            : 8,
      style: { ...textStyle, color: '#000000', lineWidth: 0.3 },
    };
    this.select({ ...layout, elements: [...layout.elements, element] }, `element:${id}`);
  }

  protected duplicate(): void {
    const layout = this.layout();
    const original = layout.elements.find(
      (element) => this.selection() === `element:${element.id}`
    );
    if (!original || layout.elements.length >= 24) return;
    const id = this.uniqueId(layout, original.type ?? 'text');
    const element = {
      ...original,
      id,
      x: Math.min(140 - original.width, original.x + 3),
      y: Math.min(
        202 - (original.height ?? paperTextHeight(original.style, original.text)),
        original.y + 3
      ),
    };
    this.select({ ...layout, elements: [...layout.elements, element] }, `element:${id}`);
  }

  protected manipulate(event: PaperManipulation): void {
    if (this.saving()) return;
    if (event.selection === null) {
      this.canvasSelection.set(null);
      return;
    }
    this.choose(event.selection);
    if (event.geometry) this.editor.patchValue(event.geometry);
  }

  protected color(field: 'color' | 'backgroundColor', value: string): void {
    this.editor.controls[field].setValue(value);
  }

  protected readonly doctorName = () => this.fullName;

  private uniqueId(layout: PrescriptionLayout, prefix: string): string {
    let id: string;
    do {
      id = `${prefix}-${++this.nextId}`;
    } while (layout.elements.some((element) => element.id === id));
    return id;
  }

  protected remove(): void {
    const layout = this.layout();
    const elements = layout.elements.filter(
      (element) => this.selection() !== `element:${element.id}`
    );
    this.open({ ...layout, elements });
  }

  protected save(): void {
    const state = this.context();
    if (this.saving() || state?.status !== 'ready') return;
    const layout = this.layout();
    const page = this.paper()?.nativeElement.querySelector<HTMLElement>('.rx-page');
    const validColor = (color: string | undefined) =>
      color === undefined || /^#[0-9a-f]{6}$/i.test(color);
    const valid = (style: PaperStyle) =>
      Number.isFinite(style.size) &&
      style.size >= 8 &&
      style.size <= 22 &&
      Number.isFinite(style.spacing) &&
      style.spacing >= 1 &&
      style.spacing <= 2 &&
      (style.lineWidth === undefined ||
        (Number.isFinite(style.lineWidth) && style.lineWidth > 0 && style.lineWidth <= 5)) &&
      validColor(style.color) &&
      validColor(style.backgroundColor);
    const geometryValid = (x: number, y: number, width: number, height: number) =>
      [x, y, width, height].every(Number.isFinite) &&
      x >= 8 &&
      y >= 8 &&
      width >= 1 &&
      height >= 1 &&
      x + width <= 140 &&
      y + height <= 202;
    const slot = layout.dateSlot;
    const numeric = this.editor.getRawValue();
    if (
      !geometryValid(
        slot.x ?? 8,
        slot.y,
        slot.width ?? 132,
        slot.height ?? paperTextHeight(slot.style)
      ) ||
      !valid(layout.bodyStyle) ||
      !valid(slot.style) ||
      layout.elements.some(
        (e) =>
          !geometryValid(e.x, e.y, e.width, e.height ?? paperTextHeight(e.style, e.text)) ||
          e.text.length > 1000 ||
          !valid(e.style)
      ) ||
      numeric.size === null ||
      numeric.spacing === null ||
      numeric.lineWidth === null ||
      (this.selection() !== 'body' &&
        [numeric.x, numeric.y, numeric.width, numeric.height].some((value) => value === null))
    ) {
      this.message.set('rxInvalidDesign');
      return;
    }
    if (!page || !paperFits(page)) {
      this.message.set('rxOverflow');
      return;
    }
    const scope = this.scope();
    this.saving.set(true);
    this.message.set(null);
    this.api
      .saveDesign(layout, state.token)
      .pipe(takeUntilDestroyed(this.lifetime))
      .subscribe({
        next: (result) => {
          if (scope !== this.scope()) return;
          if (result.savedDesign) this.select(result.savedDesign, this.selection());
          this.saving.set(false);
          this.message.set('rxSaved');
        },
        error: (error: unknown) => {
          if (scope !== this.scope()) return;
          this.saving.set(false);
          this.message.set(prescriptionError(error, 'rxSaveError'));
        },
      });
  }

  private readonly lifetime = inject(DestroyRef);

  private open(layout: PrescriptionLayout): void {
    this.select(layout, layout.elements.length ? `element:${layout.elements[0].id}` : 'date');
  }

  private select(layout: PrescriptionLayout, selection: Selection): void {
    this.base.set(layout);
    this.selection.set(selection);
    this.canvasSelection.set(selection);
    const element = layout.elements.find(({ id }) => selection === `element:${id}`);
    const style =
      element?.style ?? (selection === 'body' ? layout.bodyStyle : layout.dateSlot.style);
    this.editor.setValue({
      text: element?.text ?? (selection === 'date' ? (layout.dateSlot.text ?? '') : ''),
      dateEnabled: layout.dateSlot.enabled !== false,
      latinFont: style.latinFont ?? '',
      arabicFont: style.arabicFont ?? '',
      language: element?.language ?? 'fr',
      x: element?.x ?? layout.dateSlot.x ?? 8,
      y: element?.y ?? layout.dateSlot.y,
      width: element?.width ?? layout.dateSlot.width ?? 132,
      height: element
        ? (element.height ?? paperTextHeight(style, element.text))
        : (layout.dateSlot.height ?? paperTextHeight(style)),
      direction: element
        ? (element.direction ?? (element.language === 'ar' ? 'rtl' : 'ltr'))
        : (layout.dateSlot.direction ?? 'ltr'),
      font: style.font,
      size: style.size,
      align: style.align,
      spacing: style.spacing,
      bold: style.bold ?? false,
      italic: style.italic ?? false,
      color: style.color ?? '#000000',
      backgroundColor: style.backgroundColor ?? 'transparent',
      lineWidth: style.lineWidth ?? 0.3,
    });
  }
}
