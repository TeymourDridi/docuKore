import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';

export type EffectiveAccess = 'NONE' | 'READ' | 'READ_WRITE';

export interface TeamAccessMember {
  readonly membershipId: string;
  readonly memberReference: string;
  readonly fullName: string | null;
  readonly role: 'OWNER' | 'MEMBER';
  readonly effectiveAccess: EffectiveAccess;
  readonly deletionGranted: boolean;
  readonly canDeleteRecords: boolean;
  readonly canGrantReadWrite: boolean;
  readonly canRevokeReadWrite: boolean;
  readonly canGrantDeletion: boolean;
  readonly canRevokeDeletion: boolean;
  readonly readWriteManagementAvailable: boolean;
  readonly deletionManagementAvailable: boolean;
}

const membersUrl = '/api/cabinet/team/members';

@Injectable({ providedIn: 'root' })
export class TeamAccessApi {
  private readonly http = inject(HttpClient);

  members(): Observable<readonly TeamAccessMember[]> {
    return this.http.get<readonly TeamAccessMember[]>(membersUrl);
  }

  setReadWrite(membershipId: string, granted: boolean): Observable<void> {
    return this.http.put<void>(`${membersUrl}/${encodeURIComponent(membershipId)}/read-write`, {
      granted,
    });
  }

  setDeletion(membershipId: string, granted: boolean): Observable<void> {
    return this.http.put<void>(
      `/api/cabinet/deletion-permissions/${encodeURIComponent(membershipId)}`,
      {
        granted,
      }
    );
  }
}
