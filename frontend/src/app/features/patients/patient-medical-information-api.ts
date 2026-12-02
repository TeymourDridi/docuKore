import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { Language } from '../../i18n/translations';
import {
  AllergenType,
  CreateAllergyRequest,
  CreateConditionRequest,
  PatientAllergy,
  PatientCondition,
  PatientMedicalAlert,
  UpdateAllergyRequest,
  UpdateConditionRequest,
} from './patient-medical-information.model';
import { PatientId } from './patient.model';

const patientsUrl = '/api/patients';

@Injectable({ providedIn: 'root' })
export class PatientMedicalInformationApi {
  private readonly http = inject(HttpClient);

  listAllergies(patientId: PatientId): Observable<readonly PatientAllergy[]> {
    return this.http.get<readonly PatientAllergy[]>(`${this.patientUrl(patientId)}/allergies`);
  }

  createAllergy(patientId: PatientId, request: CreateAllergyRequest): Observable<PatientAllergy> {
    return this.http.post<PatientAllergy>(`${this.patientUrl(patientId)}/allergies`, request);
  }

  updateAllergy(
    patientId: PatientId,
    allergyId: PatientAllergy['id'],
    request: UpdateAllergyRequest
  ): Observable<PatientAllergy> {
    const body: UpdateAllergyRequest = {
      ...(request.allergenType !== undefined && { allergenType: request.allergenType }),
      ...(request.allergenName !== undefined && { allergenName: request.allergenName }),
      ...(request.reactionSeverity !== undefined && { reactionSeverity: request.reactionSeverity }),
      ...(request.reactionDescription !== undefined && {
        reactionDescription: request.reactionDescription,
      }),
      ...(request.onsetDate !== undefined && { onsetDate: request.onsetDate }),
      ...(request.notes !== undefined && { notes: request.notes }),
      ...(request.isActive !== undefined && { isActive: request.isActive }),
    };
    return this.http.patch<PatientAllergy>(
      `${this.patientUrl(patientId)}/allergies/${encodeURIComponent(allergyId)}`,
      body
    );
  }

  listConditions(patientId: PatientId): Observable<readonly PatientCondition[]> {
    return this.http.get<readonly PatientCondition[]>(`${this.patientUrl(patientId)}/conditions`);
  }

  createCondition(
    patientId: PatientId,
    request: CreateConditionRequest
  ): Observable<PatientCondition> {
    return this.http.post<PatientCondition>(`${this.patientUrl(patientId)}/conditions`, request);
  }

  updateCondition(
    patientId: PatientId,
    conditionId: PatientCondition['id'],
    request: UpdateConditionRequest
  ): Observable<PatientCondition> {
    const body: UpdateConditionRequest = {
      ...(request.conditionName !== undefined && { conditionName: request.conditionName }),
      ...(request.note !== undefined && { note: request.note }),
      ...(request.isActive !== undefined && { isActive: request.isActive }),
    };
    return this.http.patch<PatientCondition>(
      `${this.patientUrl(patientId)}/conditions/${encodeURIComponent(conditionId)}`,
      body
    );
  }

  deleteAllergy(patientId: PatientId, allergyId: PatientAllergy['id']): Observable<void> {
    return this.http.delete<void>(
      `${this.patientUrl(patientId)}/allergies/${encodeURIComponent(allergyId)}`
    );
  }

  deleteCondition(patientId: PatientId, conditionId: PatientCondition['id']): Observable<void> {
    return this.http.delete<void>(
      `${this.patientUrl(patientId)}/conditions/${encodeURIComponent(conditionId)}`
    );
  }

  listMedicalAlerts(patientId: PatientId): Observable<readonly PatientMedicalAlert[]> {
    return this.http.get<readonly PatientMedicalAlert[]>(
      `${this.patientUrl(patientId)}/medical-alerts`
    );
  }

  deleteMedicalAlert(patientId: PatientId, alertId: PatientMedicalAlert['id']): Observable<void> {
    return this.http.delete<void>(
      `${this.patientUrl(patientId)}/medical-alerts/${encodeURIComponent(alertId)}`
    );
  }

  suggestAllergenNames(
    type: AllergenType,
    query: string,
    language: Language
  ): Observable<readonly string[]> {
    return this.http.get<readonly string[]>(`${patientsUrl}/allergy-name-suggestions`, {
      params: { type, q: query, lang: language },
    });
  }

  suggestConditionNames(query: string, language: Language): Observable<readonly string[]> {
    return this.http.get<readonly string[]>(`${patientsUrl}/condition-name-suggestions`, {
      params: { q: query, lang: language },
    });
  }

  private patientUrl(patientId: PatientId): string {
    return `${patientsUrl}/${encodeURIComponent(patientId)}`;
  }
}
