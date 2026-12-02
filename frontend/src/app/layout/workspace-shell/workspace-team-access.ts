import { HttpErrorResponse } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { Observable, catchError, defer, finalize, map, of, shareReplay, tap } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { TeamAccessApi, TeamAccessMember } from '../../features/team-access/team-access-api';

export type TeamAccessInitial = { members: readonly TeamAccessMember[] } | { error: unknown };

export function isTeamAccessDenied(error: unknown): boolean {
  return (
    error instanceof HttpErrorResponse &&
    error.status === 403 &&
    error.error?.code === 'ACCESS_DENIED'
  );
}

/** Shares a pending roster request; only the access result is retained for the workspace sidebar. */
@Injectable()
export class WorkspaceTeamAccess {
  private readonly api = inject(TeamAccessApi);
  private readonly auth = inject(AuthService);
  private readonly access = signal<{ accountId: string; owner: boolean } | null>(null);
  private inFlight?: { accountId: string; request: Observable<readonly TeamAccessMember[]> };

  readonly canManageTeam = computed(() => {
    const access = this.access();
    return access?.owner === true && access.accountId === this.auth.account()?.id;
  });
  readonly resolving = signal(false);
  readonly ownershipError = signal(false);
  readonly checkingOwnership = signal(false);

  checkOwnership(): Observable<void> {
    return defer(() => {
      if (
        this.checkingOwnership() ||
        (!this.ownershipError() && this.access()?.accountId === this.auth.account()?.id)
      )
        return of(undefined);
      this.checkingOwnership.set(true);
      this.ownershipError.set(false);
      return this.loadMembers().pipe(
        map(() => undefined),
        catchError(() => of(undefined)),
        finalize(() => this.checkingOwnership.set(false))
      );
    });
  }

  loadMembers(): Observable<readonly TeamAccessMember[]> {
    return defer(() => {
      const accountId = this.auth.account()?.id;
      if (!accountId) throw new Error('No workspace account');
      if (this.inFlight?.accountId === accountId) return this.inFlight.request;

      const request = this.api.members().pipe(
        tap({
          next: () => {
            if (this.auth.account()?.id !== accountId) throw new Error('Workspace account changed');
            this.access.set({ accountId, owner: true });
            this.ownershipError.set(false);
          },
          error: (error: unknown) => {
            if (this.auth.account()?.id === accountId) {
              if (isTeamAccessDenied(error)) {
                this.access.set({ accountId, owner: false });
                this.ownershipError.set(false);
              } else {
                // A temporary failure is unknown ownership, not a confirmed non-owner result.
                this.ownershipError.set(true);
              }
            }
          },
        }),
        finalize(() => {
          if (this.inFlight?.request === request) this.inFlight = undefined;
        }),
        shareReplay({ bufferSize: 1, refCount: true })
      );
      this.inFlight = { accountId, request };
      return request;
    });
  }

  resetOwnership(): void {
    this.access.set(null);
    this.ownershipError.set(false);
  }
}
