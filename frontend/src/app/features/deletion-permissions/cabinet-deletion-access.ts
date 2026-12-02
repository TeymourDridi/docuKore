import { Injectable, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { CabinetDeletionApi, CabinetDeletionCapabilities } from './cabinet-deletion-api';

/** Scoped to the authenticated workspace; a capability only controls UI visibility. */
@Injectable()
export class CabinetDeletionAccess {
  private readonly capabilities = signal<CabinetDeletionCapabilities | null>(null);
  readonly canDeleteRecords = computed(() => this.capabilities()?.canDeleteRecords === true);

  constructor() {
    inject(CabinetDeletionApi)
      .capabilities()
      .pipe(takeUntilDestroyed())
      .subscribe({
        next: (capabilities) => this.capabilities.set(capabilities),
        error: () => this.capabilities.set(null),
      });
  }
}
