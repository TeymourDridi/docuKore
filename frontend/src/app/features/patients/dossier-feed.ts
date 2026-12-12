import { DestroyRef, computed, effect, inject, signal, untracked } from '@angular/core';
import { Observable, Subscription, take } from 'rxjs';

interface DossierPage<T> {
  readonly items: readonly T[];
  readonly page: number;
  readonly totalPages: number;
  readonly totalElements: number;
}

interface FeedState<T> {
  readonly items: readonly T[];
  readonly loading: boolean;
  readonly error: boolean;
  readonly hasMore: boolean;
  readonly totalElements: number;
}

/** A patient's server-paged list. A mutation restarts at zero because offsets may have shifted. */
export function createDossierFeed<C, T extends { readonly id: string }>(
  context: () => C,
  fetchPage: (context: C, page: number) => Observable<DossierPage<T>>
) {
  const key = computed(context);
  const initial: FeedState<T> = { items: [], loading: true, error: false, hasMore: false, totalElements: 0 };
  const snapshot = signal<{ key: C; data: FeedState<T> } | null>(null);
  const state = computed(() => {
    const current = snapshot();
    return current && Object.is(current.key, key()) ? current.data : initial;
  });
  const seen = new Set<string>();
  let nextPage = 0;
  let subscription: Subscription | undefined;
  inject(DestroyRef).onDestroy(() => subscription?.unsubscribe());

  function request(requestKey: C, previous: FeedState<T>) {
    const page = nextPage;
    const publish = (data: FeedState<T>) => snapshot.set({ key: requestKey, data });
    const failed = () => publish({ ...previous, loading: false, error: true });
    publish({ ...previous, loading: true, error: false });
    subscription = fetchPage(requestKey, page).pipe(take(1)).subscribe({
      next: (result) => {
        if (!Object.is(key(), requestKey)) return;
        if (result.page !== page) {
          failed();
          return;
        }
        const items = [...previous.items];
        for (const item of result.items) {
          if (!seen.has(item.id)) {
            seen.add(item.id);
            items.push(item);
          }
        }
        nextPage = page + 1;
        publish({ items, loading: false, error: false, hasMore: nextPage < result.totalPages, totalElements: result.totalElements });
      },
      error: () => { if (Object.is(key(), requestKey)) failed(); },
    });
  }

  function refresh() {
    subscription?.unsubscribe();
    seen.clear();
    nextPage = 0;
    request(key(), initial);
  }

  effect(() => {
    const currentKey = key();
    untracked(() => {
      const current = snapshot();
      if (!current || !Object.is(current.key, currentKey)) refresh();
    });
  });

  return {
    state,
    refresh,
    loadMore() {
      const previous = state();
      if (previous.hasMore && !previous.loading && !previous.error) request(key(), previous);
    },
    retry() {
      const previous = state();
      if (previous.error && !previous.loading) request(key(), previous);
    },
  };
}
