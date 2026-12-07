export type PaperElementType =
  'text' | 'doctor' | 'date' | 'serial' | 'hline' | 'vline' | 'rectangle' | 'ellipse';
export type PaperDirection = 'ltr' | 'rtl' | 'auto';

export type LatinFont =
  | 'arial'
  | 'times-new-roman'
  | 'calibri'
  | 'georgia'
  | 'verdana'
  | 'tahoma'
  | 'noto-sans'
  | 'noto-serif';
export type ArabicFont =
  'arial' | 'tahoma' | 'traditional-arabic' | 'noto-naskh-arabic' | 'noto-sans-arabic' | 'amiri';

export interface PaperStyle {
  readonly font: 'sans' | 'serif' | 'mono';
  readonly latinFont?: LatinFont;
  readonly arabicFont?: ArabicFont;
  readonly bold?: boolean;
  readonly italic?: boolean;
  readonly color?: string;
  readonly backgroundColor?: string;
  readonly lineWidth?: number;
  readonly size: number;
  readonly align: 'left' | 'center' | 'right';
  readonly spacing: number;
}

export interface PaperElement {
  readonly id: string;
  readonly type?: PaperElementType;
  readonly height?: number;
  readonly direction?: PaperDirection;
  readonly text: string;
  /** Date elements opt in to replacing an authored placeholder rather than appending to a prefix. */
  readonly dateTemplate?: boolean;
  readonly language: 'fr' | 'ar';
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly style: PaperStyle;
}

export interface PrescriptionLayout {
  readonly elements: readonly PaperElement[];
  readonly dateSlot: {
    /** Missing means active for pre-9.8.3 saved layouts. */
    readonly enabled?: boolean;
    readonly text?: string;
    readonly x?: number;
    readonly y: number;
    readonly width?: number;
    readonly height?: number;
    readonly direction?: PaperDirection;
    readonly style: PaperStyle;
  };
  readonly bodyStyle: PaperStyle;
}

export interface PrescriptionDesignContext {
  readonly savedDesign: PrescriptionLayout | null;
  readonly doctorFullName: string | null;
}

export const textStyle: PaperStyle = { font: 'sans', size: 11, align: 'left', spacing: 1.3 };
export const defaultPrescriptionDateText = 'Date : ../../..';

export function standardPrescription(fullName: string | null): PrescriptionLayout {
  const elements = (['fr', 'ar'] as const).flatMap((language) =>
    [0, 1, 2, 3].map((index): PaperElement => ({
      id: `${language}-${index}`,
      text: language === 'fr' && index === 0 && fullName?.trim() ? fullName : '',
      language,
      x: language === 'fr' ? 8 : 76,
      y: 8 + index * 9,
      width: 64,
      style: {
        ...textStyle,
        size: index === 0 ? 13 : 11,
        align: language === 'fr' ? 'left' : 'right',
      },
    }))
  );
  return {
    elements: [
      ...elements,
      {
        id: 'serial',
        type: 'serial',
        text: '',
        language: 'fr',
        direction: 'ltr',
        x: 8,
        y: 41,
        width: 38,
        height: 5,
        style: { ...textStyle, size: 10 },
      },
      {
        id: 'date',
        type: 'date',
        dateTemplate: true,
        text: defaultPrescriptionDateText,
        language: 'fr',
        x: 44,
        y: 46,
        width: 60,
        height: 7,
        style: { ...textStyle, align: 'center' },
      },
    ],
    dateSlot: { enabled: false, y: 46, style: { ...textStyle, align: 'center' } },
    bodyStyle: { ...textStyle, size: 12, spacing: 1.5 },
  };
}

export function formatPrescriptionDate(day: Date | null, language: string): string | null {
  return day === null
    ? null
    : new Intl.DateTimeFormat(language, {
        dateStyle: 'medium',
        calendar: 'gregory',
      }).format(day);
}
