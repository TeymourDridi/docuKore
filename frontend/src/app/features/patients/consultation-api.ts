import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { RecordDeletionResult } from './patient-document.model';
import {
  Consultation,
  ConsultationPage,
  CreateConsultationRequest,
  UpdateConsultationRequest,
  emptyConsultationClinicalFields,
} from './consultation.model';
import { PatientId } from './patient.model';

const clinicalKeys = Object.keys(
  emptyConsultationClinicalFields
) as (keyof typeof emptyConsultationClinicalFields)[];

@Injectable({ providedIn: 'root' })
export class ConsultationApi {
  private readonly http = inject(HttpClient);

  listConsultations(patientId: PatientId, page = 0, size = 20): Observable<ConsultationPage> {
    return this.http.get<ConsultationPage>(this.consultationsUrl(patientId), {
      params: { page, size },
    });
  }

  createConsultation(
    patientId: PatientId,
    request: CreateConsultationRequest
  ): Observable<Consultation> {
    return this.http.post<Consultation>(this.consultationsUrl(patientId), request);
  }

  updateConsultation(
    patientId: PatientId,
    consultationId: Consultation['id'],
    request: UpdateConsultationRequest
  ): Observable<Consultation> {
    const body: UpdateConsultationRequest = {
      ...(request.consultationDate !== undefined && { consultationDate: request.consultationDate }),
      ...(request.note !== undefined && { note: request.note }),
      ...Object.fromEntries(
        clinicalKeys.flatMap((field) =>
          request[field] === undefined ? [] : [[field, request[field]]]
        )
      ),
    };
    return this.http.patch<Consultation>(
      `${this.consultationsUrl(patientId)}/${encodeURIComponent(consultationId)}`,
      body
    );
  }

  deleteConsultation(
    patientId: PatientId,
    consultationId: Consultation['id']
  ): Observable<RecordDeletionResult> {
    return this.http.delete<RecordDeletionResult>(
      `${this.consultationsUrl(patientId)}/${encodeURIComponent(consultationId)}`
    );
  }

  private consultationsUrl(patientId: PatientId): string {
    return `/api/patients/${encodeURIComponent(patientId)}/consultations`;
  }
}
