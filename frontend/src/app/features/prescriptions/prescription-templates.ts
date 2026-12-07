import {
  defaultPrescriptionDateText,
  PaperElement,
  PaperStyle,
  PrescriptionLayout,
} from './prescription.model';

// Preview context only: neither value is copied into a saved layout element.
export const prescriptionGalleryDoctor = 'Dr Inès Exemple';
export const prescriptionGalleryBody =
  'Espace d’écriture — illustration uniquement.\n\nNotes fictives, sans contenu clinique.';

const classicStyle: PaperStyle = {
  font: 'serif',
  latinFont: 'times-new-roman',
  arabicFont: 'amiri',
  size: 9,
  align: 'left',
  spacing: 1.5,
  color: '#203b61',
};
const cabinetStyle: PaperStyle = {
  font: 'serif',
  latinFont: 'georgia',
  arabicFont: 'noto-naskh-arabic',
  size: 8.5,
  align: 'left',
  spacing: 1.5,
  color: '#165b47',
};
const modernStyle: PaperStyle = {
  font: 'sans',
  latinFont: 'arial',
  arabicFont: 'noto-sans-arabic',
  size: 8.5,
  align: 'left',
  spacing: 1.5,
  color: '#334155',
};

function element(
  id: string,
  text: string,
  language: 'fr' | 'ar',
  x: number,
  y: number,
  width: number,
  height: number,
  style: PaperStyle,
  type: PaperElement['type'] = 'text'
): PaperElement {
  return {
    id,
    type,
    text,
    language,
    direction: language === 'ar' ? 'rtl' : 'ltr',
    x,
    y,
    width,
    height,
    style: { ...style, align: language === 'ar' ? 'right' : style.align },
  };
}

function qualifications(
  language: 'fr' | 'ar',
  lines: readonly string[],
  x: number,
  y: number,
  width: number,
  step: number,
  height: number,
  style: PaperStyle
): PaperElement[] {
  return lines.map((text, index) =>
    element(
      `qualification-${language}-${index + 1}`,
      text,
      language,
      x,
      y + index * step,
      width,
      height,
      style
    )
  );
}

function layout(elements: readonly PaperElement[], style: PaperStyle): PrescriptionLayout {
  return {
    elements,
    // This legacy slot also establishes the start of the free writing area.
    // The separately editable date element is populated only by runtime context.
    dateSlot: {
      enabled: false,
      text: '',
      x: 44,
      y: 60,
      width: 60,
      height: 7,
      direction: 'auto',
      style: { ...style, size: 10, align: 'center' },
    },
    bodyStyle: { ...style, size: 12, spacing: 1.6, color: '#17202b' },
  };
}

function classic(): PrescriptionLayout {
  return layout(
    [
      element(
        'doctor-fr',
        '',
        'fr',
        8,
        8,
        49,
        8,
        { ...classicStyle, size: 13, bold: true },
        'doctor'
      ),
      element(
        'doctor-ar',
        '',
        'ar',
        91,
        8,
        49,
        8,
        { ...classicStyle, size: 13, bold: true },
        'doctor'
      ),
      element(
        'serial',
        '',
        'fr',
        60,
        10,
        28,
        6,
        { ...classicStyle, size: 9, align: 'center' },
        'serial'
      ),
      ...qualifications(
        'fr',
        [
          'Docteur en médecine',
          'Diplôme universitaire — exemple',
          'Formation complémentaire — exemple',
          'Pratique médicale privée',
        ],
        8,
        19,
        60,
        7,
        6,
        classicStyle
      ),
      ...qualifications(
        'ar',
        [
          'دكتوراه في الطب',
          'شهادة جامعية — مثال',
          'تكوين تكميلي — مثال',
          'ممارسة الطب بالقطاع الخاص',
        ],
        80,
        19,
        60,
        7,
        6,
        classicStyle
      ),
      {
        ...element(
          'date',
          defaultPrescriptionDateText,
          'fr',
          44,
          60,
          60,
          7,
          { ...classicStyle, size: 10, align: 'center' },
          'date'
        ),
        dateTemplate: true,
      },
      element(
        'footer-rule',
        '',
        'fr',
        8,
        182,
        132,
        1,
        { ...classicStyle, lineWidth: 0.2 },
        'hline'
      ),
      element('address-fr', 'Adresse : 12, rue de l’exemple\n1000 Tunis', 'fr', 8, 185, 62, 10, {
        ...classicStyle,
        size: 8,
      }),
      element('address-ar', 'العنوان: ١٢، نهج المثال\n١٠٠٠ تونس', 'ar', 78, 185, 62, 10, {
        ...classicStyle,
        size: 8,
      }),
      element('phone-fr', 'Tél. : +216 00 000 000', 'fr', 8, 196, 62, 5, {
        ...classicStyle,
        size: 8,
      }),
      element('phone-ar', 'الهاتف: +216 00 000 000', 'ar', 78, 196, 62, 5, {
        ...classicStyle,
        size: 8,
      }),
    ],
    classicStyle
  );
}

function cabinet(): PrescriptionLayout {
  return layout(
    [
      element(
        'identity-frame',
        '',
        'fr',
        8,
        8,
        132,
        47,
        { ...cabinetStyle, color: '#b5cbbd', backgroundColor: '#fffdf7', lineWidth: 0.3 },
        'rectangle'
      ),
      element(
        'identity-accent',
        '',
        'fr',
        10,
        12,
        1,
        36,
        { ...cabinetStyle, lineWidth: 0.7 },
        'vline'
      ),
      element(
        'doctor-fr',
        '',
        'fr',
        15,
        13,
        54,
        8,
        { ...cabinetStyle, size: 12, bold: true },
        'doctor'
      ),
      element(
        'doctor-ar',
        '',
        'ar',
        79,
        13,
        55,
        8,
        { ...cabinetStyle, size: 12, bold: true },
        'doctor'
      ),
      ...qualifications(
        'fr',
        [
          'Cabinet médical privé',
          'Docteur en médecine',
          'Formation universitaire — exemple',
          'Consultations sur rendez-vous',
        ],
        15,
        23,
        54,
        6.5,
        6,
        cabinetStyle
      ),
      ...qualifications(
        'ar',
        ['عيادة طبية خاصة', 'دكتوراه في الطب', 'تكوين جامعي — مثال', 'عيادات بموعد مسبق'],
        79,
        23,
        55,
        6.5,
        6,
        cabinetStyle
      ),
      element('serial', '', 'fr', 15, 49, 35, 5, { ...cabinetStyle, size: 8 }, 'serial'),
      element(
        'date',
        '',
        'fr',
        44,
        60,
        60,
        7,
        { ...cabinetStyle, size: 10, align: 'center' },
        'date'
      ),
      element(
        'footer-rule',
        '',
        'fr',
        8,
        181,
        132,
        1,
        { ...cabinetStyle, color: '#a8bfb0', lineWidth: 0.4 },
        'hline'
      ),
      element(
        'address-fr',
        'Adresse : 8, avenue de l’exemple\n2000 Le Bardo',
        'fr',
        12,
        185,
        60,
        10,
        { ...cabinetStyle, size: 8 }
      ),
      element('address-ar', 'العنوان: ٨، شارع المثال\n٢٠٠٠ باردو', 'ar', 78, 185, 58, 10, {
        ...cabinetStyle,
        size: 8,
      }),
      element('phone-fr', 'Tél. : +216 00 000 000', 'fr', 12, 196, 60, 5, {
        ...cabinetStyle,
        size: 8,
      }),
      element('phone-ar', 'الهاتف: +216 00 000 000', 'ar', 78, 196, 58, 5, {
        ...cabinetStyle,
        size: 8,
      }),
    ],
    cabinetStyle
  );
}

function modern(): PrescriptionLayout {
  return layout(
    [
      element(
        'identity-accent',
        '',
        'fr',
        8,
        8,
        1,
        39,
        { ...modernStyle, lineWidth: 0.8 },
        'vline'
      ),
      element(
        'doctor-fr',
        '',
        'fr',
        14,
        8,
        60,
        8,
        { ...modernStyle, size: 13, bold: true },
        'doctor'
      ),
      element(
        'doctor-ar',
        '',
        'ar',
        86,
        11,
        54,
        8,
        { ...modernStyle, size: 12, bold: true },
        'doctor'
      ),
      ...qualifications(
        'fr',
        [
          'Cabinet de médecine privée',
          'Docteur en médecine',
          'Diplôme universitaire — exemple',
          'Accueil sur rendez-vous',
        ],
        14,
        19,
        60,
        6.5,
        6,
        modernStyle
      ),
      ...qualifications(
        'ar',
        ['عيادة طب خاص', 'دكتوراه في الطب', 'شهادة جامعية — مثال', 'الاستقبال بموعد مسبق'],
        86,
        22,
        54,
        6.5,
        6,
        modernStyle
      ),
      element(
        'serial',
        '',
        'fr',
        14,
        48,
        35,
        6,
        { ...modernStyle, size: 8, color: '#64748b' },
        'serial'
      ),
      element(
        'date',
        '',
        'fr',
        44,
        60,
        60,
        7,
        { ...modernStyle, size: 10, align: 'center' },
        'date'
      ),
      element(
        'footer-rule',
        '',
        'fr',
        14,
        183,
        126,
        1,
        { ...modernStyle, color: '#94a3b8', lineWidth: 0.2 },
        'hline'
      ),
      element('address-fr', 'Adresse : 24, rue de l’exemple\n3000 Sfax', 'fr', 14, 186, 60, 10, {
        ...modernStyle,
        size: 8,
      }),
      element('address-ar', 'العنوان: ٢٤، نهج المثال\n٣٠٠٠ صفاقس', 'ar', 82, 186, 58, 10, {
        ...modernStyle,
        size: 8,
      }),
      element('phone-fr', 'Tél. : +216 00 000 000', 'fr', 14, 197, 60, 5, {
        ...modernStyle,
        size: 8,
      }),
      element('phone-ar', 'الهاتف: +216 00 000 000', 'ar', 82, 197, 58, 5, {
        ...modernStyle,
        size: 8,
      }),
    ],
    modernStyle
  );
}

export const prescriptionModels = [
  {
    id: 'classic',
    nameKey: 'rxModelClassic',
    descriptionKey: 'rxModelClassicDescription',
    create: classic,
  },
  {
    id: 'cabinet',
    nameKey: 'rxModelCabinet',
    descriptionKey: 'rxModelCabinetDescription',
    create: cabinet,
  },
  {
    id: 'modern',
    nameKey: 'rxModelModern',
    descriptionKey: 'rxModelModernDescription',
    create: modern,
  },
] as const satisfies readonly {
  readonly id: string;
  readonly nameKey: string;
  readonly descriptionKey: string;
  readonly create: () => PrescriptionLayout;
}[];
