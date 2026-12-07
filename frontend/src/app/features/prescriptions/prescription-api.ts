import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { TranslationKey } from '../../i18n/translations';
import { PrescriptionDesignContext, PrescriptionLayout } from './prescription.model';

export const PRESCRIPTION_CONTEXT_HEADER = 'X-Prescription-Context';

export function prescriptionError(error: unknown, fallback: TranslationKey): TranslationKey {
  if (!(error instanceof HttpErrorResponse)) return fallback;
  const body: unknown = error.error;
  const code = body && typeof body === 'object' && 'code' in body ? body.code : null;
  if (error.status === 401) return 'sessionExpired';
  if (error.status === 403) return 'rxAccessDenied';
  if (error.status === 409 && code === 'CABINET_SELECTION_REQUIRED') return 'rxCabinetRequired';
  if (error.status === 409 && code === 'PRESCRIPTION_CONTEXT_CHANGED') return 'rxContextChanged';
  if (error.status === 400 && code === 'INVALID_INPUT') return 'rxInvalidDesign';
  if (error.status >= 500 && code === 'UNAVAILABLE') return 'rxStorageUnavailable';
  if ([0, 502, 503, 504].includes(error.status)) return 'rxServiceUnavailable';
  return fallback;
}

@Injectable({ providedIn: 'root' })
export class PrescriptionApi {
  private readonly http = inject(HttpClient);
  private readonly designUrl = '/api/prescriptions/design';

  getDesign() {
    return this.http.get<PrescriptionDesignContext>(this.designUrl);
  }

  openDesign() {
    return this.http.get<PrescriptionDesignContext>(this.designUrl, { observe: 'response' });
  }

  saveDesign(layout: PrescriptionLayout, context: string) {
    return this.http.put<PrescriptionDesignContext>(this.designUrl, layout, {
      headers: { [PRESCRIPTION_CONTEXT_HEADER]: context },
    });
  }

  allocateSerials(jobId: string, count: number) {
    return this.http.post<{ readonly serials: readonly string[] }>(
      `/api/prescriptions/print-jobs/${encodeURIComponent(jobId)}/serials`,
      { count }
    );
  }

  getConsultationContext(patientId: string, consultationId: string) {
    const patient = encodeURIComponent(patientId);
    const visit = encodeURIComponent(consultationId);
    return this.http.get<PrescriptionDesignContext>(
      `/api/patients/${patient}/consultations/${visit}/prescription-context`
    );
  }
}
