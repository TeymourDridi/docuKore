import { ArabicFont, LatinFont, PaperStyle } from './prescription.model';

export const latinFonts: readonly { id: LatinFont; label: string }[] = [
  { id: 'arial', label: 'Arial' },
  { id: 'times-new-roman', label: 'Times New Roman' },
  { id: 'calibri', label: 'Calibri' },
  { id: 'georgia', label: 'Georgia' },
  { id: 'verdana', label: 'Verdana' },
  { id: 'tahoma', label: 'Tahoma' },
  { id: 'noto-sans', label: 'Noto Sans' },
  { id: 'noto-serif', label: 'Noto Serif' },
];
export const arabicFonts: readonly { id: ArabicFont; label: string }[] = [
  { id: 'arial', label: 'Arial' },
  { id: 'tahoma', label: 'Tahoma' },
  { id: 'traditional-arabic', label: 'Traditional Arabic' },
  { id: 'noto-naskh-arabic', label: 'Noto Naskh Arabic' },
  { id: 'noto-sans-arabic', label: 'Noto Sans Arabic' },
  { id: 'amiri', label: 'Amiri' },
];
const families: Record<LatinFont | ArabicFont, string> = {
  arial: 'Arial',
  'times-new-roman': '"Times New Roman"',
  calibri: 'Calibri',
  georgia: 'Georgia',
  verdana: 'Verdana',
  tahoma: 'Tahoma',
  'traditional-arabic': '"Traditional Arabic"',
  'noto-sans': '"Noto Sans"',
  'noto-serif': '"Noto Serif"',
  'noto-naskh-arabic': '"Noto Naskh Arabic"',
  'noto-sans-arabic': '"Noto Sans Arabic"',
  amiri: 'Amiri',
};

/** Only allowlisted families reach CSS. Licensed system fonts always have a bundled fallback. */
export function prescriptionFont(style: PaperStyle, script: 'fr' | 'ar' = 'fr'): string {
  const id = script === 'ar' ? style.arabicFont : style.latinFont;
  if (id && Object.hasOwn(families, id)) {
    return `${families[id]}, ${script === 'ar' ? '"Noto Naskh Arabic", serif' : '"Noto Sans", sans-serif'}`;
  }
  if (script === 'ar' && style.arabicFont) return '"Noto Naskh Arabic", serif';
  if (style.font === 'mono') return '"Courier New", monospace';
  if (style.font === 'serif')
    return 'Georgia, "Times New Roman", "Noto Serif", "Noto Naskh Arabic", serif';
  return 'Arial, Tahoma, "Noto Sans", "Noto Naskh Arabic", sans-serif';
}

/** Shared by the canvas and isolated print document; no CDN requests or remote patient data. */
export function prescriptionFontCss(baseURI: string): string {
  return [
    ['noto-sans', 'Noto Sans', 'latin', true],
    ['noto-serif', 'Noto Serif', 'latin', true],
    ['noto-naskh-arabic', 'Noto Naskh Arabic', 'arabic', false],
    ['noto-sans-arabic', 'Noto Sans Arabic', 'arabic', false],
    ['amiri', 'Amiri', 'arabic', true],
  ]
    .flatMap(([id, family, subset, italic]) =>
      [400, 700].flatMap((weight) =>
        (italic ? ['normal', 'italic'] : ['normal']).map((style) => {
          const url = new URL(
            `assets/fontsource/${id}/files/${id}-${subset}-${weight}-${style}.woff2`,
            baseURI
          );
          return `@font-face { font-family: '${family}'; font-weight: ${weight}; font-style: ${style}; font-display: block; src: url('${url.href}') format('woff2'); }`;
        })
      )
    )
    .join('\n');
}
