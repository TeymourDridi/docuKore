import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Subject, filter, switchMap } from 'rxjs';
import {
  DocumentCategory,
  DocumentDeletionStatus,
  DocumentQuery,
  documentTypeFromName,
  PatientDocument,
  PatientDocumentPage,
} from './patient-document.model';

/** Transient invalidation only: mounted views of the same patient reload their own filtered pages. */
@Injectable({ providedIn: 'root' })
export class PatientDocumentChanges {
  private readonly patients = new Subject<string>();

  forPatient(patientId: string) {
    return this.patients.pipe(filter((patient) => patient === patientId));
  }

  notify(patientId: string): void {
    this.patients.next(patientId);
  }
}

@Injectable({ providedIn: 'root' })
export class PatientDocumentApi {
  private readonly http = inject(HttpClient);
  private base(patientId: string): string {
    return `/api/patients/${encodeURIComponent(patientId)}`;
  }
  list(patientId: string, query: DocumentQuery) {
    return this.http.get<PatientDocumentPage>(`${this.base(patientId)}/documents`, {
      params: {
        scope: query.scope,
        inactive: query.inactive,
        page: query.page,
        size: 20,
        ...(query.consultationId ? { consultationId: query.consultationId } : {}),
        ...(query.category ? { category: query.category } : {}),
        ...(query.excludedCategory ? { excludedCategory: query.excludedCategory } : {}),
      },
    });
  }
  upload(
    patientId: string,
    file: File,
    requestId: string,
    category: DocumentCategory,
    consultationId: string | null
  ) {
    const uploadsUrl = `${this.base(patientId)}/documents/uploads`;
    return this.http
      .post<{ uploadId: string }>(uploadsUrl, {
        requestId,
        originalFilename: file.name,
        declaredMediaType: file.type || documentTypeFromName(file.name),
        declaredSizeBytes: file.size,
        category,
        consultationId,
      })
      .pipe(
        switchMap(({ uploadId }) =>
          this.http.put<PatientDocument>(
            `${uploadsUrl}/${encodeURIComponent(uploadId)}/content`,
            file,
            { headers: { 'Content-Type': 'application/octet-stream' } }
          )
        )
      );
  }
  patch(patientId: string, id: string, patch: { category?: DocumentCategory; active?: boolean }) {
    return this.http.patch<PatientDocument>(
      `${this.base(patientId)}/documents/${encodeURIComponent(id)}`,
      patch
    );
  }
  contentUrl(patientId: string, id: string): string {
    return `${this.base(patientId)}/documents/${encodeURIComponent(id)}/content`;
  }
  downloadUrl(patientId: string, id: string): string {
    return `${this.base(patientId)}/documents/${encodeURIComponent(id)}/download`;
  }
  deleteDocument(patientId: string, documentId: string) {
    return this.http.delete<DocumentDeletionStatus>(
      `${this.base(patientId)}/documents/${encodeURIComponent(documentId)}`
    );
  }
  deletionStatus(patientId: string, operationId: string) {
    return this.http.get<DocumentDeletionStatus>(
      `${this.base(patientId)}/deletion-operations/${encodeURIComponent(operationId)}`
    );
  }
  retryDeletion(patientId: string, operationId: string) {
    return this.http.post<DocumentDeletionStatus>(
      `${this.base(patientId)}/deletion-operations/${encodeURIComponent(operationId)}/retry`,
      {}
    );
  }
}
