import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';

export interface CabinetDeletionCapabilities {
  readonly canDeleteRecords: boolean;
  readonly canManageDeletionPermission: boolean;
}

@Injectable({ providedIn: 'root' })
export class CabinetDeletionApi {
  private readonly http = inject(HttpClient);

  capabilities(): Observable<CabinetDeletionCapabilities> {
    return this.http.get<CabinetDeletionCapabilities>('/api/cabinet/deletion-capabilities');
  }
}
