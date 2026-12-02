import { HttpErrorResponse } from '@angular/common/http';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  Injector,
  afterNextRender,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute } from '@angular/router';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import {
  TeamAccessInitial,
  WorkspaceTeamAccess,
  isTeamAccessDenied,
} from '../../layout/workspace-shell/workspace-team-access';
import { EffectiveAccess, TeamAccessApi, TeamAccessMember } from './team-access-api';

type Permission = 'read-write' | 'deletion';
type Pending = 'teamAccessLoading' | 'teamAccessSaving' | 'teamAccessRefreshing';

@Component({
  selector: 'app-team-access',
  templateUrl: './team-access.html',
  styleUrl: './team-access.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class TeamAccess {
  protected readonly i18n = inject(LanguageService);
  private readonly api = inject(TeamAccessApi);
  private readonly workspace = inject(WorkspaceTeamAccess, { optional: true });
  private readonly destroyRef = inject(DestroyRef);
  private readonly injector = inject(Injector);
  private readonly heading = viewChild.required<ElementRef<HTMLHeadingElement>>('heading');
  private readonly alert = viewChild<ElementRef<HTMLParagraphElement>>('alert');
  protected readonly members = signal<readonly TeamAccessMember[] | null>(null);
  protected readonly pending = signal<Pending | null>(null);
  protected readonly error = signal<TranslationKey | null>(null);
  protected readonly saved = signal(false);
  protected readonly accessLabel: Record<EffectiveAccess, TranslationKey> = {
    NONE: 'teamAccessAccessNone',
    READ: 'teamAccessAccessRead',
    READ_WRITE: 'teamAccessAccessReadWrite',
  };

  constructor() {
    const initial = inject(ActivatedRoute, { optional: true })?.snapshot.data[
      'teamAccessInitial'
    ] as TeamAccessInitial | undefined;
    if (!initial) this.readRoster('teamAccessLoading');
    else if ('members' in initial) this.members.set(initial.members);
    else {
      this.error.set(readError(initial.error, 'teamAccessLoadError'));
      this.focusAfterRender();
    }
  }

  protected reload(): void {
    if (this.pending()) return;
    this.saved.set(false);
    this.error.set(null);
    this.readRoster('teamAccessRefreshing', undefined, false, true);
  }

  protected update(member: TeamAccessMember, permission: Permission, granted: boolean): void {
    if (this.pending() || member.role !== 'MEMBER' || !this.members()?.includes(member)) return;
    const available =
      permission === 'read-write'
        ? member.readWriteManagementAvailable &&
          (granted ? member.canGrantReadWrite : member.canRevokeReadWrite)
        : member.deletionManagementAvailable &&
          (granted ? member.canGrantDeletion : member.canRevokeDeletion);
    if (!available) return;

    this.pending.set('teamAccessSaving');
    this.saved.set(false);
    this.error.set(null);
    const request =
      permission === 'read-write'
        ? this.api.setReadWrite(member.membershipId, granted)
        : this.api.setDeletion(member.membershipId, granted);
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: () => this.readRoster('teamAccessRefreshing', undefined, true, { member, permission }),
      error: (error: unknown) => {
        // CSRF and authorization failures share a 403. Only the safe roster read can confirm lost access.
        const key = writeError(error);
        this.readRoster('teamAccessRefreshing', key, false);
      },
    });
  }

  private readRoster(
    pending: Pending,
    writeError?: TranslationKey,
    committed = false,
    focus?: true | { member: TeamAccessMember; permission: Permission }
  ): void {
    this.pending.set(pending);
    (this.workspace?.loadMembers() ?? this.api.members())
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          this.members.set(members);
          this.pending.set(null);
          this.saved.set(committed);
          this.error.set(writeError ?? null);
          if (writeError || focus) this.focusAfterRender(focus);
        },
        error: (error: unknown) => {
          this.members.set(null);
          this.pending.set(null);
          this.error.set(
            readError(error, committed ? 'teamAccessSavedRefreshFailed' : 'teamAccessLoadError')
          );
          if (pending !== 'teamAccessLoading') this.focusAfterRender();
        },
      });
  }

  private focusAfterRender(
    focus?: true | { member: TeamAccessMember; permission: Permission }
  ): void {
    afterNextRender(
      {
        write: () => {
          const heading = this.heading().nativeElement;
          if (this.error()) {
            this.alert()?.nativeElement.focus();
            return;
          }
          if (!focus || focus === true) {
            heading.focus();
            return;
          }
          const document = heading.ownerDocument;
          const id = focus.member.membershipId;
          const control = document.getElementById(`${focus.permission}-${id}`);
          if (document.activeElement === document.body || document.activeElement === control) {
            (control ?? document.getElementById(`team-member-${id}`) ?? heading).focus();
          }
        },
      },
      { injector: this.injector }
    );
  }
}

function readError(error: unknown, fallback: TranslationKey): TranslationKey {
  if (error instanceof HttpErrorResponse) {
    if (error.status === 401) return 'teamAccessSessionExpired';
    if (isTeamAccessDenied(error)) return 'teamAccessOwnerOnly';
    if (error.status === 409 && error.error?.code === 'CABINET_SELECTION_REQUIRED')
      return 'teamAccessCabinetSelection';
  }
  return fallback;
}

function writeError(error: unknown): TranslationKey {
  if (error instanceof HttpErrorResponse) {
    switch (error.error?.code) {
      case 'CABINET_SELECTION_REQUIRED':
        return 'teamAccessCabinetSelection';
      case 'MEMBERSHIP_NOT_FOUND':
      case 'DELETION_PERMISSION_NOT_GRANTABLE':
        return 'teamAccessStaleRoster';
      case 'READ_WRITE_MANAGEMENT_UNAVAILABLE':
        return 'teamAccessReadWriteUnavailable';
      case 'DELETION_UNAVAILABLE':
        return 'teamAccessDeletionUnavailable';
    }
    if (error.status === 403) return 'teamAccessCsrfError';
    if (error.status === 401) return 'teamAccessSessionExpired';
  }
  return 'teamAccessSaveError';
}
