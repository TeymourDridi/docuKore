import { Location } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { provideLocationMocks } from '@angular/common/testing';
import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { By } from '@angular/platform-browser';
import { NavigationEnd, provideRouter, Router } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { Subject, filter, finalize, firstValueFrom, of, throwError } from 'rxjs';
import { vi } from 'vitest';
import { AuthService } from '../../../auth/auth.service';
import { LanguageService } from '../../../i18n/language.service';
import { WorkspaceTeamAccess } from '../../../layout/workspace-shell/workspace-team-access';
import { CabinetDeletionAccess } from '../../deletion-permissions/cabinet-deletion-access';
import { PrescriptionApi } from '../../prescriptions/prescription-api';
import { supplyNativeDialogMethods } from '../record-deletion-dialog/native-dialog.testing';
import { ConsultationApi } from '../consultation-api';
import {
  Consultation,
  ConsultationPage,
  emptyConsultationClinicalFields,
} from '../consultation.model';
import { DossierScrollEnd } from '../dossier-scroll-end';
import { PatientApi } from '../patient-api';
import { PatientDocumentApi } from '../patient-document-api';
import { PatientMedicalInformationApi } from '../patient-medical-information-api';
import { PatientDetail, PatientPage } from '../patient.model';
import { PATIENTS_ROUTES } from '../patients.routes';

const directoryUrl = '/workspace/patients';
const patient: PatientDetail = {
  id: '11111111-1111-4111-8111-111111111111',
  patientNumber: 'P-000123',
  firstName: 'Fictional',
  familyName: 'Example',
  phone: '+442079460000',
  dateOfBirth: '1988-02-29',
  initialNote: 'First fictional line.\nSecond fictional line. <b>Plain text</b>',
  createdAt: '2024-06-16T00:01:00.123456Z',
};
const otherPatient: PatientDetail = {
  ...patient,
  id: '22222222-2222-4222-8222-222222222222',
  patientNumber: 'P-000124',
  firstName: 'Another',
  phone: null,
  dateOfBirth: null,
  initialNote: null,
};
const patientUrl = `${directoryUrl}/${patient.id}`;
const otherPatientUrl = `${directoryUrl}/${otherPatient.id}`;
const consultationFormSelector = 'app-patient-consultation-create form';
const consultationDateInput = '2024-06-15T09:00';
const consultationNote = 'Fictional consultation note';
const createdConsultation: Consultation = {
  ...emptyConsultationClinicalFields,
  id: '55555555-5555-4555-8555-555555555555',
  patientId: patient.id,
  consultationDate: new Date(consultationDateInput).toISOString(),
  note: consultationNote,
  createdAt: '2024-06-16T00:01:00Z',
  updatedAt: '2024-06-16T00:01:00Z',
};
const directory: PatientPage = {
  content: [patient, otherPatient],
  page: 0,
  size: 20,
  totalElements: 2,
  totalPages: 1,
};
const impact = {
  consultations: 1,
  allergies: 2,
  conditions: 3,
  medicalAlerts: 4,
  documents: 3,
  documentBytes: 987,
  incompleteUploads: 2,
  confirmationToken: 'first-token',
};
const emptyHistory: ConsultationPage = {
  content: [],
  page: 0,
  size: 20,
  totalElements: 0,
  totalPages: 0,
};

function httpError(status: number) {
  return throwError(() => new HttpErrorResponse({ status, error: { message: 'Internal detail' } }));
}

describe('Patient detail', () => {
  const getPatient = vi.fn<PatientApi['getPatient']>();
  const listPatients = vi.fn<PatientApi['listPatients']>();
  const updatePatient = vi.fn<PatientApi['updatePatient']>();
  const getDeletionImpact = vi.fn<PatientApi['getDeletionImpact']>();
  const deletePatient = vi.fn<PatientApi['deletePatient']>();
  const listMedicalAlerts = vi.fn<PatientMedicalInformationApi['listMedicalAlerts']>();
  const canDeleteRecords = signal(false);
  const canManageTeam = signal(false);
  const getConsultationContext = vi.fn<PrescriptionApi['getConsultationContext']>();
  const listConsultations = vi.fn<ConsultationApi['listConsultations']>();
  const createConsultation = vi.fn<ConsultationApi['createConsultation']>();
  const listAllergies = vi.fn<PatientMedicalInformationApi['listAllergies']>();
  const listConditions = vi.fn<PatientMedicalInformationApi['listConditions']>();

  beforeEach(() => {
    getPatient.mockReset().mockReturnValue(of(patient));
    listPatients.mockReset().mockReturnValue(of(directory));
    updatePatient.mockReset().mockReturnValue(of(patient));
    getDeletionImpact.mockReset().mockReturnValue(of(impact));
    deletePatient.mockReset().mockReturnValue(of(undefined));
    listMedicalAlerts.mockReset().mockReturnValue(of([]));
    canDeleteRecords.set(false);
    canManageTeam.set(false);
    getConsultationContext.mockReset().mockReturnValue(of({ savedDesign: null, doctorFullName: 'Fictional doctor' }));
    listConsultations.mockReset().mockReturnValue(of(emptyHistory));
    createConsultation.mockReset();
    listAllergies.mockReset().mockReturnValue(of([]));
    listConditions.mockReset().mockReturnValue(of([]));
    TestBed.configureTestingModule({
      providers: [
        provideRouter([{ path: 'workspace/patients', children: PATIENTS_ROUTES }]),
        provideLocationMocks(),
        {
          provide: PatientDocumentApi,
          useValue: {
            list: () => of({ items: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
          },
        },
        { provide: CabinetDeletionAccess, useValue: { canDeleteRecords } },
        {
          provide: PatientApi,
          useValue: { getPatient, listPatients, updatePatient, getDeletionImpact, deletePatient },
        },
        { provide: ConsultationApi, useValue: { listConsultations, createConsultation } },
        {
          provide: PatientMedicalInformationApi,
          useValue: { listAllergies, listConditions, listMedicalAlerts },
        },
      ],
    });
    TestBed.inject(LanguageService).select('en');
  });

  afterEach(() => TestBed.inject(LanguageService).select('fr'));

  it('offers scheduling only from a loaded record using a UUID-only agenda URL', async () => {
    const harness = await RouterTestingHarness.create(patientUrl);
    const link = view(harness).querySelector<HTMLAnchorElement>(
      'a[href^="/workspace/appointments"]'
    );
    expect(link?.textContent).toContain('Schedule appointment');
    expect(link?.getAttribute('href')).toBe(`/workspace/appointments?patientId=${patient.id}`);
    expect(link?.getAttribute('href')).not.toContain(patient.firstName);
    expect(link?.getAttribute('href')).not.toContain(patient.phone!);
    expect(view(harness).textContent).not.toContain('Appointment saved');
    getPatient.mockReturnValue(httpError(404));
    await harness.navigateByUrl(otherPatientUrl);
    expect(view(harness).querySelector('a[href^="/workspace/appointments"]')).toBeNull();
  });

  it('gates deletion, focuses cancel first, and closes without writing', async () => {
    supplyNativeDialogMethods();
    const harness = await RouterTestingHarness.create(patientUrl);
    expect(view(harness).querySelector('button.danger-outline')).toBeNull();
    expect(listMedicalAlerts).not.toHaveBeenCalled();
    canDeleteRecords.set(true);
    harness.detectChanges();
    const trigger = view(harness).querySelector<HTMLButtonElement>('button.danger-outline')!;
    trigger.click();
    harness.detectChanges();
    const dialog = view(harness).querySelector('dialog')!;
    const cancel = dialog.querySelector('button')!;
    expect(dialog.open).toBe(true);
    expect(listMedicalAlerts).toHaveBeenCalledExactlyOnceWith(patient.id);
    expect(document.activeElement).toBe(cancel);
    expect(dialog.textContent).toContain(patient.patientNumber);
    expect(dialog.textContent).toContain('contact history');
    expect(dialog.textContent).toContain('Stored medical alerts');
    expect(deletePatient).not.toHaveBeenCalled();
    cancel.click();
    harness.detectChanges();
    expect(view(harness).querySelector('dialog')).toBeNull();
    expect(document.activeElement).toBe(trigger);
    expect(deletePatient).not.toHaveBeenCalled();
  });

  it.each([
    { status: 409, code: 'DELETION_CONFIRMATION_STALE' },
    { status: 428, code: 'DELETION_CONFIRMATION_REQUIRED' },
  ])(
    'requires a fresh confirmation after HTTP $status before returning to the directory',
    async ({ status, code }) => {
      supplyNativeDialogMethods();
      canDeleteRecords.set(true);
      getDeletionImpact
        .mockReturnValueOnce(of(impact))
        .mockReturnValueOnce(of({ ...impact, consultations: 9, confirmationToken: 'new-token' }));
      deletePatient.mockReturnValueOnce(
        throwError(
          () => new HttpErrorResponse({ status, error: { code, message: 'private token detail' } })
        )
      );
      listPatients.mockReturnValue(of({ ...directory, content: [otherPatient], totalElements: 1 }));
      const harness = await RouterTestingHarness.create(patientUrl);
      const confirm = () => view(harness).querySelector<HTMLButtonElement>('dialog button.danger')!;
      view(harness).querySelector<HTMLButtonElement>('button.danger-outline')!.click();
      harness.detectChanges();
      confirm().click();
      harness.detectChanges();
      expect(getDeletionImpact.mock.calls).toEqual([[patient.id], [patient.id]]);
      expect(deletePatient.mock.calls).toEqual([[patient.id, 'first-token']]);
      expect(view(harness).querySelector('dialog [role="alert"]')?.textContent).toContain(
        'Review the updated'
      );
      expect(view(harness).querySelector('dialog')?.textContent).not.toContain(
        'private token detail'
      );
      expect(document.activeElement?.textContent).toContain('Cancel');
      await expectRoute(harness, () => confirm().click(), directoryUrl, 'app-patient-list');
      expect(deletePatient.mock.calls).toEqual([
        [patient.id, 'first-token'],
        [patient.id, 'new-token'],
      ]);
      expect(listPatients).toHaveBeenCalledOnce();
      expect(view(harness).querySelector('[role="status"]')?.textContent).toContain(
        'Patient record permanently deleted'
      );
    }
  );

  it.each([
    ['en', 'This patient cannot be deleted because appointment history exists.'],
    ['fr', 'Ce patient ne peut pas être supprimé car un historique de rendez-vous existe.'],
    ['ar', 'لا يمكن حذف هذا المريض لوجود سجل مواعيد.'],
  ] as const)(
    'localizes appointment history conflicts in %s without replaying deletion',
    async (language, message) => {
      supplyNativeDialogMethods();
      canDeleteRecords.set(true);
      TestBed.inject(LanguageService).select(language);
      deletePatient.mockReturnValueOnce(
        throwError(
          () =>
            new HttpErrorResponse({
              status: 409,
              error: { code: 'PATIENT_HAS_APPOINTMENTS', message: 'Private dependency detail' },
            })
        )
      );
      const harness = await RouterTestingHarness.create(patientUrl);
      view(harness).querySelector<HTMLButtonElement>('button.danger-outline')!.click();
      harness.detectChanges();
      view(harness).querySelector<HTMLButtonElement>('dialog button.danger')!.click();
      harness.detectChanges();
      const alert = view(harness).querySelector<HTMLElement>('dialog [role="alert"]')!;
      expect(alert.textContent).toContain(message);
      expect(document.activeElement).toBe(alert);
      expect(view(harness).querySelector<HTMLDialogElement>('dialog')?.open).toBe(true);
      expect(view(harness).textContent).not.toContain('Private dependency detail');
      expect(deletePatient).toHaveBeenCalledExactlyOnceWith(patient.id, 'first-token');
      expect(getDeletionImpact).toHaveBeenCalledOnce();
      expect(listPatients).not.toHaveBeenCalled();
    }
  );

  it('discards a pending deletion preview on patient navigation, including in Arabic', async () => {
    supplyNativeDialogMethods();
    canDeleteRecords.set(true);
    const pending = new Subject<typeof impact>();
    const cancelled = vi.fn();
    getDeletionImpact.mockReturnValueOnce(pending.pipe(finalize(cancelled)));
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(of(otherPatient));
    const harness = await RouterTestingHarness.create(patientUrl);
    TestBed.inject(LanguageService).select('ar');
    harness.detectChanges();
    view(harness).querySelector<HTMLButtonElement>('button.danger-outline')!.click();
    harness.detectChanges();
    expect(document.documentElement.dir).toBe('rtl');
    expect(view(harness).querySelector('dialog')?.textContent).toContain('إلغاء');
    expect(view(harness).querySelector<HTMLButtonElement>('dialog button.danger')!.disabled).toBe(
      true
    );
    await harness.navigateByUrl(otherPatientUrl);
    expect(cancelled).toHaveBeenCalledOnce();
    pending.next(impact);
    harness.detectChanges();
    expect(view(harness).querySelector('dialog')).toBeNull();
    expect(view(harness).textContent).toContain(`${otherPatient.firstName} ${otherPatient.familyName}`);
    expect(deletePatient).not.toHaveBeenCalled();
  });

  it('keeps the medical sections, consultations, original scans and general documents in reading order', async () => {
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    const headings = Array.from(page.querySelectorAll('h2'), (heading) =>
      heading.textContent?.trim()
    );
    expect(headings).toEqual([
      'Allergies',
      'Chronic conditions',
      'Consultation history',
      'Original paper record',
      'Documents',
    ]);
    expect(page.querySelector('[role="tablist"], [role="tabpanel"], aside')).toBeNull();
    expect(page.querySelector('.active-summary')).toBeNull();
    expect(page.querySelector('[role="alert"]')).toBeNull();
    const header = page.querySelector('header.record-overview')!;
    const slot = header.querySelector('.anatomy-slot');
    expect(slot?.textContent).toContain('Anatomical view coming later');
    expect(slot?.querySelector('button, img, svg, canvas')).toBeNull();

    const topActions = () =>
      Array.from(header.querySelectorAll('a, button'), (action) => action.textContent?.trim());
    expect(topActions()).toEqual(['Schedule appointment']);
    canDeleteRecords.set(true);
    harness.detectChanges();
    expect(topActions()).toEqual(['Schedule appointment', 'Delete patient record']);
  });

  it('jumps within the dossier without routing, reloading or discarding an in-progress consultation', async () => {
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    const nav = page.querySelector('nav')!;
    expect(Array.from(nav.querySelectorAll('button'), (action) => action.textContent?.trim())).toEqual([
      'Consultations',
      'Documents',
      'Edit information',
    ]);
    click(harness, 'New consultation');
    const note = consultationField(harness, 'note');
    note.value = 'Fictional unfinished consultation';
    note.dispatchEvent(new Event('input', { bubbles: true }));
    for (const [action, id] of [
      ['Documents', 'patient-documents'],
      ['Consultations', 'patient-consultations'],
    ]) {
      const target = page.querySelector<HTMLElement>(`#${id}`)!;
      target.scrollIntoView = vi.fn();
      click(harness, action);
      expect(document.activeElement).toBe(target);
      expect(target.scrollIntoView).toHaveBeenCalledWith({ block: 'start' });
    }
    expect(consultationField(harness, 'note')).toBe(note);
    expect(note.value).toBe('Fictional unfinished consultation');
    expect(TestBed.inject(Router).url).toBe(patientUrl);
    expect(listConsultations).toHaveBeenCalledExactlyOnceWith(patient.id, 0);
    expect(getPatient).toHaveBeenCalledExactlyOnceWith(patient.id);
  });

  it('summarizes only active clinical records for a reader, without a second fetch or stored alerts', async () => {
    const base = {
      patientId: patient.id,
      createdAt: patient.createdAt,
      updatedAt: patient.createdAt,
    };
    const allergy = {
      ...base,
      id: 'a',
      isActive: true,
      allergenType: 'FOOD' as const,
      allergenName: 'Example food',
      reactionSeverity: 'LIFE_THREATENING' as const,
      reactionDescription: 'Example reaction',
      onsetDate: null,
      notes: null,
      verifiedAt: null,
      verifiedBy: null,
    };
    const condition = {
      ...base,
      id: 'c',
      isActive: true,
      conditionName: 'Example condition',
      note: null,
    };
    listAllergies.mockReturnValue(
      of([allergy, { ...allergy, id: 'b', isActive: false, allergenName: 'Inactive food' }])
    );
    listConditions.mockReturnValue(
      of([
        condition,
        { ...condition, id: 'd', isActive: false, conditionName: 'Inactive condition' },
      ])
    );
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    const summaries = page.querySelectorAll('.active-summary');
    expect(summaries).toHaveLength(2);
    for (const label of ['Example food', 'Food', 'Life-threatening', 'Example reaction']) {
      expect(summaries[0].textContent).toContain(label);
    }
    expect(summaries[0].textContent).not.toContain('Inactive food');
    expect(summaries[1].textContent).toContain(condition.conditionName);
    expect(summaries[1].textContent).not.toContain('Inactive condition');
    expect(summaries[1].querySelector('[data-severity]')).toBeNull();
    const language = TestBed.inject(LanguageService);
    language.select('fr');
    harness.detectChanges();
    expect(summaries[0].textContent).toContain('Risque vital');
    language.select('ar');
    harness.detectChanges();
    expect(summaries[0].textContent).toContain('تهدد الحياة');
    expect(summaries[0].textContent).toContain(allergy.allergenName);
    expect(listAllergies).toHaveBeenCalledExactlyOnceWith(patient.id);
    expect(listConditions).toHaveBeenCalledExactlyOnceWith(patient.id);
    expect(listMedicalAlerts).not.toHaveBeenCalled();
    expect(page.querySelector('button.danger-outline')).toBeNull();
  });

  it('cancels medical reads and waits for the next patient to be confirmed on navigation', async () => {
    const oldRecords = new Subject<[]>();
    const nextDetail = new Subject<PatientDetail>();
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(nextDetail);
    listAllergies.mockReturnValueOnce(oldRecords);
    const harness = await RouterTestingHarness.create(patientUrl);
    expect(oldRecords.observed).toBe(true);
    expect(listConditions).toHaveBeenCalledExactlyOnceWith(patient.id);

    await harness.navigateByUrl(otherPatientUrl);
    expect(oldRecords.observed).toBe(false);
    expect(view(harness).querySelector('app-patient-medical-information')).toBeNull();
    expect(listAllergies).toHaveBeenCalledExactlyOnceWith(patient.id);
    expect(listConditions).toHaveBeenCalledExactlyOnceWith(patient.id);

    nextDetail.next(otherPatient);
    harness.detectChanges();
    expect(listAllergies).toHaveBeenLastCalledWith(otherPatient.id);
    expect(listConditions).toHaveBeenLastCalledWith(otherPatient.id);
    expect(view(harness).querySelectorAll('app-patient-medical-information')).toHaveLength(2);
  });

  function view(harness: RouterTestingHarness): HTMLElement {
    return harness.routeNativeElement!;
  }

  async function expectRoute(
    harness: RouterTestingHarness,
    navigate: () => void,
    url: string,
    selector: string
  ): Promise<void> {
    const router = TestBed.inject(Router);
    const navigation = firstValueFrom(
      router.events.pipe(filter((event) => event instanceof NavigationEnd))
    );
    navigate();
    await navigation;
    harness.detectChanges();
    expect(router.url).toBe(url);
    expect(harness.routeNativeElement?.matches(selector)).toBe(true);
  }

  function button(harness: RouterTestingHarness, label: string): HTMLButtonElement {
    const match = Array.from(view(harness).querySelectorAll('button')).find(
      (candidate) => candidate.textContent?.trim() === label
    );
    if (!match) throw new Error(`Button not found: ${label}`);
    return match;
  }

  function click(harness: RouterTestingHarness, label: string): void {
    button(harness, label).click();
    harness.detectChanges();
  }

  function field(
    harness: RouterTestingHarness,
    name: string
  ): HTMLInputElement | HTMLTextAreaElement {
    const match = view(harness).querySelector<HTMLInputElement | HTMLTextAreaElement>(
      `[name="${name}"]`
    );
    if (!match) throw new Error(`Field not found: ${name}`);
    return match;
  }

  function enter(harness: RouterTestingHarness, name: string, value: string): void {
    const input = field(harness, name);
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    harness.detectChanges();
  }

  function consultationField(
    harness: RouterTestingHarness,
    name: 'consultationDate' | 'note'
  ): HTMLInputElement | HTMLTextAreaElement {
    const match = view(harness).querySelector<HTMLInputElement | HTMLTextAreaElement>(
      `${consultationFormSelector} [formControlName="${name}"]`
    );
    if (!match) throw new Error(`Consultation field not found: ${name}`);
    return match;
  }

  function submitConsultation(harness: RouterTestingHarness): void {
    for (const [name, value] of [
      ['consultationDate', consultationDateInput],
      ['note', consultationNote],
    ] as const) {
      const input = consultationField(harness, name);
      input.value = value;
      input.dispatchEvent(new Event('input', { bubbles: true }));
    }
    harness.detectChanges();
    click(harness, 'Save consultation');
  }

  function fieldError(harness: RouterTestingHarness, name: string): string | undefined {
    const errorId = field(harness, name).getAttribute('aria-describedby');
    return errorId ? view(harness).querySelector(`#${errorId}`)?.textContent?.trim() : undefined;
  }

  async function openEdit(url = patientUrl): Promise<RouterTestingHarness> {
    const harness = await RouterTestingHarness.create(url);
    click(harness, 'Edit information');
    return harness;
  }

  it('shows the patient name, raw phone, date of birth and plain-text note, without record metadata', async () => {
    const phone = ' 22  34 56 78 ';
    getPatient.mockReturnValue(of({ ...patient, phone }));
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);

    expect(getPatient).toHaveBeenCalledExactlyOnceWith(patient.id);
    expect(listPatients).not.toHaveBeenCalled();
    expect(page.querySelector('h1')?.textContent?.trim()).toBe('Patient record');
    const identity = page.querySelector('.patient-identity')!;
    expect(Array.from(identity.querySelectorAll('dd'), (field) => field.textContent?.trim())).toEqual([
      `${patient.firstName} ${patient.familyName}`,
      phone.trim(),
      'February 29, 1988',
      patient.initialNote,
    ]);
    expect(identity.querySelector('.patient-phone')?.textContent).toBe(phone);
    expect(page.querySelector('header.record-overview')?.textContent).not.toContain(patient.patientNumber);
    expect(identity.textContent).not.toContain('Date created');
    expect(page.querySelector('h1')?.getAttribute('tabindex')).toBe('-1');
    expect(page.querySelector('.patient-name bdi')?.textContent?.trim()).toBe(
      `${patient.firstName} ${patient.familyName}`
    );
    expect(page.querySelectorAll('.patient-name')).toHaveLength(1);
    expect(page.querySelector('dd b')).toBeNull();
    expect(Array.from(page.querySelectorAll('time'), (time) => time.dateTime)).toEqual([
      patient.dateOfBirth,
    ]);
  });

  it('shows consultation history after loading the patient', async () => {
    const detail = new Subject<PatientDetail>();
    getPatient.mockReturnValue(detail);
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);

    expect(page.querySelector('app-patient-consultation-history')).toBeNull();
    expect(listConsultations).not.toHaveBeenCalled();

    detail.next(patient);
    detail.complete();
    harness.detectChanges();

    const history = page.querySelector('app-patient-consultation-history');
    expect(history).not.toBeNull();
    expect(
      page.querySelector('dl')!.compareDocumentPosition(history!) & Node.DOCUMENT_POSITION_FOLLOWING
    ).not.toBe(0);
    expect(listConsultations).toHaveBeenCalledExactlyOnceWith(patient.id, 0);
  });

  it('allows creating a consultation only after confirming the patient and submits its UUID', async () => {
    const detail = new Subject<PatientDetail>();
    getPatient.mockReturnValue(detail);
    createConsultation.mockReturnValue(of(createdConsultation));
    const harness = await RouterTestingHarness.create(patientUrl);

    expect(view(harness).textContent).not.toContain('New consultation');
    expect(view(harness).querySelector(consultationFormSelector)).toBeNull();
    expect(createConsultation).not.toHaveBeenCalled();

    detail.next(patient);
    detail.complete();
    harness.detectChanges();
    expect(view(harness).textContent).toContain(`${patient.firstName} ${patient.familyName}`);
    click(harness, 'New consultation');
    submitConsultation(harness);

    expect(createConsultation).toHaveBeenCalledExactlyOnceWith(patient.id, {
      consultationDate: expect.stringMatching(
        new RegExp(`^${consultationDateInput}:00[+-]\\d{2}:\\d{2}$`)
      ),
      note: consultationNote,
    });
    expect(new Date(createConsultation.mock.calls[0][1].consultationDate).toISOString()).toBe(
      createdConsultation.consultationDate
    );
  });

  it('cancels a pending consultation save on navigation and waits for the replacement patient', async () => {
    const pendingSave = new Subject<Consultation>();
    const saveCancelled = vi.fn();
    const nextDetail = new Subject<PatientDetail>();
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(nextDetail);
    createConsultation.mockReturnValue(pendingSave.pipe(finalize(saveCancelled)));
    const harness = await RouterTestingHarness.create(patientUrl);
    click(harness, 'New consultation');
    submitConsultation(harness);
    expect(createConsultation).toHaveBeenCalledTimes(1);
    expect(saveCancelled).not.toHaveBeenCalled();

    await harness.navigateByUrl(otherPatientUrl);

    expect(saveCancelled).toHaveBeenCalledTimes(1);
    expect(view(harness).textContent).not.toContain('New consultation');
    expect(view(harness).querySelector(consultationFormSelector)).toBeNull();

    nextDetail.next(otherPatient);
    nextDetail.complete();
    harness.detectChanges();
    expect(view(harness).textContent).toContain(`${otherPatient.firstName} ${otherPatient.familyName}`);
    expect(view(harness).querySelector(consultationFormSelector)).toBeNull();
    click(harness, 'New consultation');

    pendingSave.next(createdConsultation);
    pendingSave.complete();
    harness.detectChanges();

    expect(consultationField(harness, 'note').value).toBe('');
    expect(consultationField(harness, 'consultationDate').value).not.toBe(consultationDateInput);
    expect(view(harness).textContent).not.toContain(consultationNote);
    expect(createConsultation).toHaveBeenCalledTimes(1);
    expect(listConsultations.mock.calls).toEqual([
      [patient.id, 0],
      [otherPatient.id, 0],
    ]);
  });

  it('preserves the consultation page while hiding it through an edit and same-patient refresh', async () => {
    const refresh = new Subject<PatientDetail>();
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(refresh);
    const consultation: Consultation = {
      ...emptyConsultationClinicalFields,
      id: '33333333-3333-4333-8333-333333333333',
      patientId: patient.id,
      consultationDate: '2024-06-15T09:00:00Z',
      note: 'Fictional consultation on the second page',
      createdAt: '2024-06-15T09:05:00Z',
      updatedAt: '2024-06-15T09:05:00Z',
    };
    listConsultations
      .mockReturnValueOnce(
        of({
          ...emptyHistory,
          content: Array.from({ length: 20 }, (_, index) => ({
            ...consultation,
            id: `44444444-4444-4444-8444-${String(index).padStart(12, '0')}`,
            note: 'Fictional consultation on the first page',
          })),
          totalElements: 21,
          totalPages: 2,
        })
      )
      .mockReturnValueOnce(
        of({ ...emptyHistory, content: [consultation], page: 1, totalElements: 21, totalPages: 2 })
      );
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    const scrollEnd = harness.routeDebugElement!
      .query(By.css('app-patient-consultation-history'))
      .query(By.directive(DossierScrollEnd));
    expect(scrollEnd).not.toBeNull();
    scrollEnd.triggerEventHandler('dossierScrollEnd');
    harness.detectChanges();
    const history = page.querySelector('app-patient-consultation-history')!;
    expect(history.textContent).toContain(consultation.note);

    click(harness, 'Edit information');
    expect(history.closest('[hidden]')).not.toBeNull();
    enter(harness, 'firstName', 'Revised');
    click(harness, 'Save changes');
    expect(getPatient.mock.calls).toEqual([[patient.id], [patient.id]]);
    expect(page.querySelector('app-patient-consultation-history')).toBe(history);
    expect(history.closest('[hidden]')).not.toBeNull();

    refresh.next({ ...patient, firstName: 'Revised' });
    refresh.complete();
    harness.detectChanges();

    expect(page.querySelector('app-patient-consultation-history')).toBe(history);
    expect(history.closest('[hidden]')).toBeNull();
    expect(history.textContent).toContain(consultation.note);
    expect(listConsultations.mock.calls).toEqual([
      [patient.id, 0],
      [patient.id, 1],
    ]);
  });

  it.each([404, 500])(
    'does not request consultation history when the detail fails (%i)',
    async (status) => {
      getPatient.mockReturnValue(httpError(status));
      const harness = await RouterTestingHarness.create(patientUrl);

      expect(view(harness).querySelector('app-patient-consultation-history')).toBeNull();
      expect(listConsultations).not.toHaveBeenCalled();
    }
  );

  it('clears consultation history if the same-patient refresh fails', async () => {
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(httpError(500));
    const harness = await openEdit();
    expect(view(harness).querySelector('app-patient-consultation-history')).not.toBeNull();

    enter(harness, 'firstName', 'Revised');
    click(harness, 'Save changes');

    expect(view(harness).querySelector('app-patient-consultation-history')).toBeNull();
    expect(listConsultations).toHaveBeenCalledExactlyOnceWith(patient.id, 0);
  });

  it('cancels the old consultation request and waits for the next patient detail before requesting history', async () => {
    const historyResponse = new Subject<ConsultationPage>();
    const historyCancelled = vi.fn();
    const nextDetail = new Subject<PatientDetail>();
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(nextDetail);
    listConsultations.mockReturnValueOnce(historyResponse.pipe(finalize(historyCancelled)));
    const harness = await RouterTestingHarness.create(patientUrl);
    const priorHistory = view(harness).querySelector('app-patient-consultation-history');
    expect(priorHistory).not.toBeNull();
    expect(historyCancelled).not.toHaveBeenCalled();

    await harness.navigateByUrl(otherPatientUrl);

    expect(historyCancelled).toHaveBeenCalledTimes(1);
    expect(view(harness).querySelector('app-patient-consultation-history')).toBeNull();
    expect(listConsultations).toHaveBeenCalledExactlyOnceWith(patient.id, 0);

    nextDetail.next(otherPatient);
    nextDetail.complete();
    harness.detectChanges();

    const nextHistory = view(harness).querySelector('app-patient-consultation-history');
    expect(nextHistory).not.toBeNull();
    expect(nextHistory).not.toBe(priorHistory);
    expect(listConsultations.mock.calls).toEqual([
      [patient.id, 0],
      [otherPatient.id, 0],
    ]);
  });

  it('shows neutral placeholders for nullable fields without fabricating any data', async () => {
    getPatient.mockReturnValue(of(otherPatient));
    const harness = await RouterTestingHarness.create(otherPatientUrl);
    const page = view(harness);
    const values = Array.from(page.querySelectorAll('dd'), (field) => field.textContent?.trim());
    expect(values).toEqual([
      `${otherPatient.firstName} ${otherPatient.familyName}`,
      'Not provided',
      'Not provided',
      'Not provided',
    ]);
    expect(page.querySelector('time')).toBeNull();
  });

  it('shows loading without rendering patient fields until the API responds', async () => {
    const response = new Subject<PatientDetail>();
    getPatient.mockReturnValue(response);
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);

    expect(page.querySelector('[role="status"]')?.textContent).toContain('Loading patient record');
    expect(page.querySelector('dl')).toBeNull();
    response.next(patient);
    response.complete();
    harness.detectChanges();
    expect(page.textContent).toContain(`${patient.firstName} ${patient.familyName}`);
    expect(page.querySelector('[role="status"]')).toBeNull();
    expect(getPatient).toHaveBeenCalledTimes(1);
  });

  it('clears the previous patient on ID change and ignores late results for another patient', async () => {
    const firstResponse = new Subject<PatientDetail>();
    const otherResponse = new Subject<PatientDetail>();
    getPatient.mockReturnValueOnce(firstResponse).mockReturnValueOnce(otherResponse);
    const harness = await RouterTestingHarness.create(patientUrl);
    firstResponse.next(patient);
    harness.detectChanges();
    expect(view(harness).textContent).toContain(`${patient.firstName} ${patient.familyName}`);

    await harness.navigateByUrl(otherPatientUrl);
    firstResponse.next(patient);
    harness.detectChanges();
    expect(view(harness).querySelector('[role="status"]')).not.toBeNull();
    expect(view(harness).textContent).not.toContain(`${patient.firstName} ${patient.familyName}`);

    otherResponse.next(otherPatient);
    otherResponse.complete();
    firstResponse.complete();
    harness.detectChanges();
    expect(view(harness).textContent).toContain(`${otherPatient.firstName} ${otherPatient.familyName}`);
    expect(view(harness).textContent).not.toContain(`${patient.firstName} ${patient.familyName}`);
    expect(getPatient.mock.calls).toEqual([[patient.id], [otherPatient.id]]);
  });

  it('shows a localized not-found state with a working directory link and no retry or record', async () => {
    getPatient.mockReturnValue(httpError(404));
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    expect(page.querySelector('[role="alert"]')?.textContent).toContain('Patient not found');
    expect(page.textContent).not.toContain('Internal detail');
    expect(page.querySelector('dl, button')).toBeNull();
    const back = page.querySelector<HTMLAnchorElement>(`a[href="${directoryUrl}"]`)!;
    expect(back.textContent?.trim()).toBe('Back to the patient directory');
    await expectRoute(harness, () => back.click(), directoryUrl, 'app-patient-list');
  });

  it('shows not found without calling the API for a URL that does not contain a patient UUID', async () => {
    const harness = await RouterTestingHarness.create(`${directoryUrl}/..%2Fpatients`);
    expect(view(harness).querySelector('[role="alert"]')?.textContent).toContain(
      'Patient not found'
    );
    expect(getPatient).not.toHaveBeenCalled();
  });

  it('shows a safe error and retries the same ID only when requested', async () => {
    getPatient.mockReturnValueOnce(httpError(500));
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    expect(page.querySelector('[role="alert"]')?.textContent).toContain(
      'The patient record could not be loaded.'
    );
    expect(page.textContent).not.toContain('Internal detail');
    expect(page.querySelector('dl')).toBeNull();
    expect(getPatient).toHaveBeenCalledTimes(1);
    const retry = page.querySelector('button')!;
    expect(retry.textContent?.trim()).toBe('Try again');
    retry.click();
    harness.detectChanges();
    expect(getPatient.mock.calls).toEqual([[patient.id], [patient.id]]);
    expect(page.querySelector('[role="alert"]')).toBeNull();
    expect(page.textContent).toContain(`${patient.firstName} ${patient.familyName}`);
  });

  it('opens the selected patient by name and supports browser back and forward', async () => {
    getPatient.mockReturnValue(of(otherPatient));
    TestBed.inject(Router).setUpLocationChangeListener();
    const harness = await RouterTestingHarness.create(directoryUrl);
    const links = view(harness).querySelectorAll<HTMLAnchorElement>('tbody a');
    expect(Array.from(links, (link) => link.getAttribute('href'))).toEqual([
      patientUrl,
      otherPatientUrl,
    ]);
    expect(links[1].textContent?.trim()).toBe(otherPatient.firstName);
    await expectRoute(harness, () => links[1].click(), otherPatientUrl, 'app-patient-detail');
    expect(getPatient).toHaveBeenCalledExactlyOnceWith(otherPatient.id);
    expect(view(harness).textContent).toContain(`${otherPatient.firstName} ${otherPatient.familyName}`);
    expect(view(harness).querySelector(`a[href="${directoryUrl}"]`)).not.toBeNull();

    const location = TestBed.inject(Location);
    await expectRoute(harness, () => location.back(), directoryUrl, 'app-patient-list');
    await expectRoute(harness, () => location.forward(), otherPatientUrl, 'app-patient-detail');
    expect(getPatient.mock.calls).toEqual([[otherPatient.id], [otherPatient.id]]);
  });

  it('updates text and date display in French and Arabic without refetching', async () => {
    const language = TestBed.inject(LanguageService);
    language.select('fr');
    const harness = await RouterTestingHarness.create(patientUrl);
    const page = view(harness);
    expect(page.querySelector('h1')?.textContent?.trim()).toBe('Dossier patient');
    expect(page.querySelector('.anatomy-slot')?.textContent).toContain('Vue anatomique à venir');
    expect(page.querySelector('time')?.textContent?.trim()).toBe('29 février 1988');

    language.select('ar');
    harness.detectChanges();
    expect(document.documentElement.dir).toBe('rtl');
    expect(page.querySelector('h1')?.textContent?.trim()).toBe('ملف المريض');
    expect(page.querySelector('.anatomy-slot')?.textContent).toContain('العرض التشريحي');
    expect(page.querySelector('time')?.textContent?.trim()).toBe(
      new Intl.DateTimeFormat('ar', {
        dateStyle: 'long',
        calendar: 'gregory',
        timeZone: 'UTC',
      }).format(new Date('1988-02-29'))
    );
    expect(page.querySelector('time')?.dateTime).toBe('1988-02-29');
    expect(getPatient).toHaveBeenCalledTimes(1);
  });

  it('opens with the current values and discards edits on cancel without reloading', async () => {
    const harness = await openEdit();
    await harness.fixture.whenStable();
    expect(document.activeElement).toBe(field(harness, 'firstName'));
    expect(field(harness, 'firstName').labels?.[0].textContent).toContain('First name');
    for (const name of [
      'firstName',
      'familyName',
      'phone',
      'dateOfBirth',
      'initialNote',
    ] as const) {
      expect(field(harness, name).value).toBe(patient[name]);
    }

    enter(harness, 'firstName', 'Unsaved');
    click(harness, 'Cancel');
    expect(view(harness).querySelector('form')).toBeNull();
    expect(view(harness).querySelector('dl')?.textContent).toContain(patient.firstName);
    expect(document.activeElement).toBe(button(harness, 'Edit information'));
    expect(updatePatient).not.toHaveBeenCalled();
    expect(getPatient).toHaveBeenCalledTimes(1);

    click(harness, 'Edit information');
    expect(field(harness, 'firstName').value).toBe(patient.firstName);
  });

  it.each(['', '   '])('rejects missing or whitespace-only names (%j)', async (value) => {
    const harness = await openEdit();
    enter(harness, 'firstName', value);
    enter(harness, 'familyName', value);
    click(harness, 'Save changes');
    expect(fieldError(harness, 'firstName')).toBe('This field is required.');
    expect(fieldError(harness, 'familyName')).toBe('This field is required.');
    expect(field(harness, 'firstName').getAttribute('aria-invalid')).toBe('true');
    expect(updatePatient).not.toHaveBeenCalled();
  });

  it('enforces the backend length and birth date limits before saving', async () => {
    const harness = await openEdit();
    enter(harness, 'firstName', 'A'.repeat(256));
    enter(harness, 'familyName', 'B'.repeat(256));
    enter(harness, 'phone', ` ${'1'.repeat(254)} `);
    enter(harness, 'dateOfBirth', '9999-12-31');
    enter(harness, 'initialNote', 'N'.repeat(10_001));
    click(harness, 'Save changes');
    expect(fieldError(harness, 'firstName')).toContain('255');
    expect(fieldError(harness, 'familyName')).toContain('255');
    expect(fieldError(harness, 'phone')).toContain('255');
    expect(fieldError(harness, 'dateOfBirth')).toContain('future');
    expect(fieldError(harness, 'initialNote')).toContain('10,000');
    expect(updatePatient).not.toHaveBeenCalled();
  });

  it('sends only changed fields, trimming names without altering a date or multiline note', async () => {
    const harness = await openEdit();
    enter(harness, 'firstName', '  Revised  ');
    enter(harness, 'familyName', ` ${patient.familyName} `);
    enter(harness, 'phone', ' +44 (20) 7946-0010 ');
    enter(harness, 'dateOfBirth', '2000-02-29');
    enter(harness, 'initialNote', '  First line\n\nSecond line  ');
    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenCalledExactlyOnceWith(patient.id, {
      firstName: 'Revised',
      phone: ' +44 (20) 7946-0010 ',
      dateOfBirth: '2000-02-29',
      initialNote: '  First line\n\nSecond line  ',
    });
  });

  it('preserves the stored phone literal and sends a change to its outside spacing alone', async () => {
    const phone = '  +44 (20) 7946-0000  ';
    getPatient.mockReturnValue(of({ ...patient, phone }));
    const harness = await openEdit();
    expect(field(harness, 'phone').value).toBe(phone);
    enter(harness, 'phone', phone);
    click(harness, 'Save changes');
    expect(updatePatient).not.toHaveBeenCalled();

    enter(harness, 'phone', phone.trim());
    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenCalledExactlyOnceWith(patient.id, { phone: phone.trim() });
  });

  it('clears previously populated optional fields with explicit nulls', async () => {
    const harness = await openEdit();
    enter(harness, 'phone', '');
    enter(harness, 'dateOfBirth', '');
    enter(harness, 'initialNote', '');
    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenCalledExactlyOnceWith(patient.id, {
      phone: null,
      dateOfBirth: null,
      initialNote: null,
    });
  });

  it('omits an initially null birth date and other unchanged optional fields', async () => {
    getPatient.mockReturnValue(of(otherPatient));
    const harness = await openEdit(otherPatientUrl);
    expect(field(harness, 'dateOfBirth').value).toBe('');
    enter(harness, 'dateOfBirth', '2000-02-29');
    enter(harness, 'dateOfBirth', '');
    enter(harness, 'phone', '  ');
    enter(harness, 'initialNote', '  \n  ');
    enter(harness, 'familyName', '  Revised  ');
    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenCalledExactlyOnceWith(otherPatient.id, {
      familyName: 'Revised',
    });
  });

  it('omits an unchanged note even when the textarea normalizes its line endings', async () => {
    getPatient.mockReturnValue(
      of({ ...patient, initialNote: 'Fictional first line\r\nSecond line' })
    );
    const harness = await openEdit();
    expect(field(harness, 'initialNote').value).toBe('Fictional first line\nSecond line');
    enter(harness, 'familyName', 'Revised');
    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenCalledExactlyOnceWith(patient.id, { familyName: 'Revised' });
  });

  it('does not send a no-op PATCH even if a name was padded or the values were edited and restored', async () => {
    const harness = await openEdit();
    click(harness, 'Save changes');
    enter(harness, 'firstName', 'Temporary');
    enter(harness, 'firstName', `  ${patient.firstName}  `);
    click(harness, 'Save changes');
    expect(updatePatient).not.toHaveBeenCalled();
    expect(getPatient).toHaveBeenCalledTimes(1);
  });

  it('blocks duplicate submissions and reloads the record only after PATCH confirmation', async () => {
    const patch = new Subject<PatientDetail>();
    const refresh = new Subject<PatientDetail>();
    updatePatient.mockReturnValue(patch);
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(refresh);
    const harness = await openEdit();
    enter(harness, 'firstName', 'Submitted');
    click(harness, 'Save changes');
    const page = view(harness);
    expect(page.querySelector('form')?.getAttribute('aria-busy')).toBe('true');
    expect(button(harness, 'Saving…').disabled).toBe(true);
    page.querySelector('form')?.dispatchEvent(new Event('submit', { cancelable: true }));
    expect(updatePatient).toHaveBeenCalledExactlyOnceWith(patient.id, { firstName: 'Submitted' });
    expect(getPatient).toHaveBeenCalledTimes(1);
    expect(page.textContent).not.toContain('Patient information saved.');

    patch.next({ ...patient, firstName: 'PATCH response' });
    patch.complete();
    harness.detectChanges();
    expect(page.querySelector('form, dl')).toBeNull();
    expect(page.textContent).toContain('Loading patient record');
    expect(getPatient.mock.calls).toEqual([[patient.id], [patient.id]]);

    refresh.next({ ...patient, firstName: 'Fresh record' });
    refresh.complete();
    harness.detectChanges();
    expect(page.querySelector('dl')?.textContent).toContain('Fresh record');
    expect(page.textContent).not.toContain('PATCH response');
    expect(page.textContent).not.toContain('Submitted');
    expect(page.querySelector('[role="status"]')?.textContent).toContain(
      'Patient information saved.'
    );
  });

  it('keeps entered values on failure and allows saving the same changes again', async () => {
    updatePatient.mockReturnValueOnce(httpError(500));
    const harness = await openEdit();
    enter(harness, 'phone', '+49 (30) 1234-5678');
    enter(harness, 'initialNote', 'Fictional line\nAnother line');
    click(harness, 'Save changes');
    expect(view(harness).querySelector('[role="alert"]')?.textContent).toContain(
      'Patient information could not be saved.'
    );
    expect(view(harness).textContent).not.toContain('Internal detail');
    expect(field(harness, 'phone').value).toBe('+49 (30) 1234-5678');
    expect(field(harness, 'initialNote').value).toBe('Fictional line\nAnother line');
    expect(getPatient).toHaveBeenCalledTimes(1);

    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenCalledTimes(2);
    expect(updatePatient.mock.calls[1]).toEqual(updatePatient.mock.calls[0]);
    expect(view(harness).querySelector('form')).toBeNull();
    expect(getPatient).toHaveBeenCalledTimes(2);
  });

  it('localizes backend validation errors and clears a field error when the field is edited', async () => {
    updatePatient.mockReturnValueOnce(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 400,
            error: {
              code: 'INVALID_INPUT',
              fieldErrors: { phone: 'Raw phone error', extra: 'Private detail' },
            },
          })
      )
    );
    const harness = await openEdit();
    enter(harness, 'phone', 'Invalid phone');
    click(harness, 'Save changes');
    expect(fieldError(harness, 'phone')).toContain('Enter a valid phone number');
    expect(view(harness).textContent).not.toMatch(/Raw phone error|Private detail/);
    expect(field(harness, 'phone').value).toBe('Invalid phone');
    expect(getPatient).toHaveBeenCalledTimes(1);
    enter(harness, 'phone', '+33 1 23 45 67 89');
    expect(fieldError(harness, 'phone')).toBeUndefined();
    click(harness, 'Save changes');
    expect(updatePatient).toHaveBeenLastCalledWith(patient.id, { phone: '+33 1 23 45 67 89' });
  });

  it('localizes the edit form in French and Arabic and keeps input on language switch', async () => {
    const language = TestBed.inject(LanguageService);
    language.select('fr');
    const harness = await RouterTestingHarness.create(patientUrl);
    click(harness, 'Modifier les informations');
    expect(field(harness, 'firstName').labels?.[0].textContent).toContain('Prénom');
    enter(harness, 'phone', '12345');
    language.select('ar');
    harness.detectChanges();
    expect(document.documentElement.dir).toBe('rtl');
    expect(field(harness, 'firstName').labels?.[0].textContent).toContain('الاسم الأول');
    expect(field(harness, 'phone').getAttribute('dir')).toBe('ltr');
    expect(field(harness, 'phone').value).toBe('12345');
    expect(getPatient).toHaveBeenCalledTimes(1);
  });

  it('does not carry a pending edit or its result to another patient on route change', async () => {
    const patch = new Subject<PatientDetail>();
    updatePatient.mockReturnValue(patch);
    getPatient.mockReturnValueOnce(of(patient)).mockReturnValueOnce(of(otherPatient));
    const harness = await openEdit();
    enter(harness, 'firstName', 'Old draft');
    click(harness, 'Save changes');
    await harness.navigateByUrl(otherPatientUrl);
    patch.next(patient);
    patch.complete();
    harness.detectChanges();
    expect(view(harness).querySelector('form')).toBeNull();
    expect(view(harness).textContent).not.toMatch(/Old draft|Patient information saved/);
    expect(getPatient.mock.calls).toEqual([[patient.id], [otherPatient.id]]);
    click(harness, 'Edit information');
    expect(field(harness, 'firstName').value).toBe(otherPatient.firstName);
  });
});
