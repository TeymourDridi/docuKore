import {
  prescriptionFont,
  prescriptionFontCss,
  latinFonts,
  arabicFonts,
} from './prescription-fonts';
import { textStyle } from './prescription.model';

describe('prescription fonts', () => {
  it('offers independent script families with bundled fallbacks and preserves legacy fonts', () => {
    for (const font of latinFonts)
      expect(prescriptionFont({ ...textStyle, latinFont: font.id })).toContain('Noto Sans');
    for (const font of arabicFonts)
      expect(prescriptionFont({ ...textStyle, arabicFont: font.id }, 'ar')).toContain(
        'Noto Naskh Arabic'
      );
    expect(prescriptionFont({ ...textStyle, font: 'mono' })).toContain('monospace');
    expect(prescriptionFont({ ...textStyle, font: 'serif' })).toContain('Georgia');
    expect(prescriptionFont({ ...textStyle, latinFont: 'url(evil)' as never })).not.toContain(
      'evil'
    );
    expect(prescriptionFont({ ...textStyle, arabicFont: 'url(evil)' as never }, 'ar')).toBe(
      '"Noto Naskh Arabic", serif'
    );
  });
  it('resolves self-hosted faces relative to the installation base, including bold and Latin italics', () => {
    const css = prescriptionFontCss('https://example.invalid/installation/');
    expect(css).toContain('https://example.invalid/installation/assets/fontsource/');
    expect(css).toContain('noto-serif-latin-700-italic.woff2');
    expect(css).toContain('noto-naskh-arabic-arabic-700-normal.woff2');
    expect(css).toContain("font-family: 'Amiri'");
  });
});
