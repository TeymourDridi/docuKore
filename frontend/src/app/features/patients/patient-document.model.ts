import { Instant, PatientId } from './patient.model';

export const documentCategories = [
  'PRIOR_RECORD',
  'LAB_RESULT',
  'IMAGING',
  'REPORT',
  'OTHER',
] as const;
export type DocumentCategory = (typeof documentCategories)[number];
export type DocumentScope = 'all' | 'general' | 'consultation';

/** A declaration for the reservation only; the server validates the original bytes. */
export function documentTypeFromName(name: string): string {
  switch (/\.([^.]+)$/.exec(name)?.[1].toLowerCase()) {
    case 'pdf':
      return 'application/pdf';
    case 'png':
      return 'image/png';
    case 'jpg':
    case 'jpeg':
      return 'image/jpeg';
    default:
      return '';
  }
}
export interface PatientDocument {
  readonly id: string;
  readonly patientId: PatientId;
  readonly consultationId: string | null;
  readonly originalFilename: string;
  readonly mediaType: string;
  readonly fileSizeBytes: number;
  readonly sha256: string;
  readonly uploadedAt: Instant;
  readonly uploadedBy: string;
  readonly category: DocumentCategory;
  readonly active: boolean;
}
export interface PatientDocumentPage {
  readonly items: readonly PatientDocument[];
  readonly page: number;
  readonly size: number;
  readonly totalElements: number;
  readonly totalPages: number;
}
export interface DocumentQuery {
  readonly scope: DocumentScope;
  readonly consultationId?: string;
  readonly category?: DocumentCategory;
  readonly excludedCategory?: DocumentCategory;
  readonly inactive: boolean;
  readonly page: number;
}
export interface DocumentDeletionStatus {
  readonly id: string;
  readonly patientId: PatientId;
  readonly consultationId: string | null;
  readonly targetKind: string;
  readonly state: string;
  readonly remainingDocuments: number;
  readonly failureCategory: string | null;
  readonly statusUrl: string;
}

/** 204 completes synchronously; a JSON body represents an accepted, durable operation. */
export type RecordDeletionResult = DocumentDeletionStatus | null | void;
