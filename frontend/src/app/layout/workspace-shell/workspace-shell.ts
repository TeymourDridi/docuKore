import {
  Component,
  DestroyRef,
  ElementRef,
  OnDestroy,
  computed,
  effect,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { authError } from '../../auth/auth-errors';
import { CabinetDeletionAccess } from '../../features/deletion-permissions/cabinet-deletion-access';
import { LanguageService } from '../../i18n/language.service';
import { TranslationKey } from '../../i18n/translations';
import { WorkspaceTeamAccess } from './workspace-team-access';

@Component({
  selector: 'app-workspace-shell',
  imports: [RouterLink, RouterLinkActive, RouterOutlet],
  providers: [CabinetDeletionAccess],
  templateUrl: './workspace-shell.html',
  styleUrl: './workspace-shell.scss',
})
export class WorkspaceShell implements OnDestroy {
  protected readonly i18n = inject(LanguageService);
  protected readonly teamAccess = inject(WorkspaceTeamAccess);
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);
  protected readonly accountName = computed(
    () =>
      this.auth.account()?.fullName || this.auth.account()?.username || this.i18n.text('account')
  );
  protected readonly busy = signal(false);
  protected readonly error = signal<TranslationKey | null>(null);
  private readonly header = viewChild<ElementRef<HTMLElement>>('header');
  protected readonly headerHeight = signal<string | null>(null);

  constructor() {
    // Routed sticky panels need the real height when this header wraps.
    effect((cleanup) => {
      const header = this.header()?.nativeElement;
      if (!header || typeof ResizeObserver === 'undefined') return;
      const observer = new ResizeObserver(() => this.headerHeight.set(`${header.offsetHeight}px`));
      observer.observe(header);
      cleanup(() => observer.disconnect());
    });
    // Start the independent clinical deletion capability check for patient routes.
    inject(CabinetDeletionAccess);
    this.teamAccess.checkOwnership().pipe(takeUntilDestroyed()).subscribe();
  }

  ngOnDestroy(): void {
    this.teamAccess.resetOwnership();
  }

  protected retryTeamAccess(): void {
    this.teamAccess.checkOwnership().pipe(takeUntilDestroyed(this.destroyRef)).subscribe();
  }

  protected logout(): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.error.set(null);
    this.auth
      .logout()
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        finalize(() => this.busy.set(false))
      )
      .subscribe({
        next: () => {
          void this.router.navigateByUrl('/login');
        },
        error: (error: unknown) => {
          this.error.set(authError(error));
        },
      });
  }
}
