import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { firstValueFrom } from 'rxjs';
import { PatientMedicalInformationApi } from './patient-medical-information-api';
import {
  CreateAllergyRequest,
  PatientAllergy,
  PatientCondition,
  UpdateAllergyRequest,
} from './patient-medical-information.model';

const patientId = '9ac9da9d-c4a4-4d50-96bf-ea16001299c3';
const allergyId = '1b8f39a3-9dbf-4ea7-9e2e-7c29f5952c6a';
const conditionId = 'b71eb3de-5f62-418f-894b-48dc02398a14';
const allergiesUrl = `/api/patients/${patientId}/allergies`;
const conditionsUrl = `/api/patients/${patientId}/conditions`;
const createdAt = '2026-03-25T09:12:31.235870Z';
const allergy: PatientAllergy = {
  id: allergyId,
  patientId,
  allergenType: 'FOOD',
  allergenName: 'Peanut',
  reactionSeverity: 'UNKNOWN',
  reactionDescription: null,
  onsetDate: null,
  isActive: true,
  notes: null,
  verifiedBy: null,
  verifiedAt: null,
  createdAt,
  updatedAt: createdAt,
};
const condition: PatientCondition = {
  id: conditionId,
  patientId,
  conditionName: 'Asthma',
  note: null,
  isActive: true,
  createdAt,
  updatedAt: createdAt,
};

describe('PatientMedicalInformationApi', () => {
  let api: PatientMedicalInformationApi;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    api = TestBed.inject(PatientMedicalInformationApi);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('gets the patient-scoped allergy array', async () => {
    const result = firstValueFrom(api.listAllergies(patientId));
    http.expectOne({ method: 'GET', url: allergiesUrl }).flush([allergy]);
    expect(await result).toEqual([allergy]);
  });

  it('posts allergy details with a date-only onset and returns the saved allergy', async () => {
    const body: CreateAllergyRequest = {
      allergenType: 'FOOD',
      allergenName: 'Peanut',
      reactionSeverity: 'UNKNOWN',
      reactionDescription: null,
      onsetDate: '2026-03-24',
      notes: 'Fictional allergy note',
    };
    const result = firstValueFrom(api.createAllergy(patientId, body));
    const request = http.expectOne({ method: 'POST', url: allergiesUrl });
    expect(request.request.body).toStrictEqual(body);
    const saved = { ...allergy, onsetDate: '2026-03-24', notes: 'Fictional allergy note' };
    request.flush(saved, { status: 201, statusText: 'Created' });
    expect(await result).toEqual(saved);
  });

  it('patches editable allergy fields while preserving explicit clears and false', async () => {
    const changes: UpdateAllergyRequest = {
      allergenType: 'DRUG',
      allergenName: 'Penicillin',
      reactionSeverity: 'MILD',
      reactionDescription: null,
      onsetDate: null,
      notes: null,
      isActive: false,
    };
    const result = firstValueFrom(api.updateAllergy(patientId, allergyId, changes));
    const request = http.expectOne({ method: 'PATCH', url: `${allergiesUrl}/${allergyId}` });
    expect(request.request.body).toStrictEqual(changes);
    const saved = { ...allergy, ...changes, updatedAt: '2026-03-25T10:54:13Z' };
    request.flush(saved);
    expect(await result).toEqual(saved);
  });

  it('encodes allergy PATCH path segments and propagates HTTP errors', async () => {
    const result = firstValueFrom(
      api.updateAllergy('patient/id', 'allergy?#', {
        onsetDate: null,
        reactionDescription: undefined,
      })
    );
    const request = http.expectOne({
      method: 'PATCH',
      url: '/api/patients/patient%2Fid/allergies/allergy%3F%23',
    });
    expect(request.request.body).toStrictEqual({ onsetDate: null });
    const error = { code: 'PATIENT_ALLERGY_NOT_FOUND' };
    request.flush(error, { status: 404, statusText: 'Not Found' });
    await expect(result).rejects.toMatchObject({ status: 404, error });
  });

  it('gets the patient-scoped condition array', async () => {
    const result = firstValueFrom(api.listConditions(patientId));
    http.expectOne({ method: 'GET', url: conditionsUrl }).flush([condition]);
    expect(await result).toEqual([condition]);
  });

  it('posts a condition without an optional note and returns the saved condition', async () => {
    const result = firstValueFrom(api.createCondition(patientId, { conditionName: 'Asthma' }));
    const request = http.expectOne({ method: 'POST', url: conditionsUrl });
    expect(request.request.body).toStrictEqual({ conditionName: 'Asthma' });
    request.flush(condition, { status: 201, statusText: 'Created' });
    expect(await result).toEqual(condition);
  });

  it('patches a condition name, clears its note and deactivates it', async () => {
    const changes = { conditionName: 'Seasonal asthma', note: null, isActive: false };
    const result = firstValueFrom(api.updateCondition(patientId, conditionId, changes));
    const request = http.expectOne({ method: 'PATCH', url: `${conditionsUrl}/${conditionId}` });
    expect(request.request.body).toStrictEqual(changes);
    const saved = { ...condition, ...changes, updatedAt: '2026-03-25T10:54:13Z' };
    request.flush(saved);
    expect(await result).toEqual(saved);
  });

  it('queries cabinet-scoped allergen names by type, language and query', async () => {
    const result = firstValueFrom(api.suggestAllergenNames('FOOD', 'lait & œuf', 'fr'));
    const request = http.expectOne(
      (req) => req.method === 'GET' && req.url === '/api/patients/allergy-name-suggestions'
    );
    expect(request.request.params.keys().sort()).toEqual(['lang', 'q', 'type']);
    expect(request.request.params.get('type')).toBe('FOOD');
    expect(request.request.params.get('lang')).toBe('fr');
    expect(request.request.params.get('q')).toBe('lait & œuf');
    request.flush(['Lait & œuf']);
    expect(await result).toEqual(['Lait & œuf']);
  });

  it('queries cabinet-scoped condition names without an allergen type or patient ID', async () => {
    const result = firstValueFrom(api.suggestConditionNames('', 'ar'));
    const request = http.expectOne(
      (req) => req.method === 'GET' && req.url === '/api/patients/condition-name-suggestions'
    );
    expect(request.request.params.keys().sort()).toEqual(['lang', 'q']);
    expect(request.request.params.get('lang')).toBe('ar');
    expect(request.request.params.get('q')).toBe('');
    request.flush([]);
    expect(await result).toEqual([]);
  });
});
