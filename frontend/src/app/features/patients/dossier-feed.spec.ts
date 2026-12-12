import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Subject } from 'rxjs';
import { createDossierFeed } from './dossier-feed';

function setup() {
  const patient = signal('one');
  const requests: { patient: string; page: number; result: Subject<{
    items: { id: string }[]; page: number; totalPages: number; totalElements: number;
  }> }[] = [];
  const feed = TestBed.runInInjectionContext(() =>
    createDossierFeed(patient, (id, page) => {
      const result: (typeof requests)[number]['result'] = new Subject();
      requests.push({ patient: id, page, result });
      return result;
    })
  );
  TestBed.tick();
  const respond = (index: number, ids: string[], totalPages: number) => {
    const { page, result } = requests[index];
    result.next({ items: ids.map((id) => ({ id })), page, totalPages, totalElements: 5 });
    result.complete();
  };
  return { patient, requests, feed, respond };
}

describe('incremental dossier results', () => {
  it('requests consecutive pages only once and appends unique rows even across overlapping pages', () => {
    const { requests, feed, respond } = setup();
    feed.loadMore();
    expect(requests.map((r) => r.page)).toEqual([0]);
    respond(0, ['a', 'b'], 3);
    feed.loadMore();
    feed.loadMore();
    expect(feed.state().items).toEqual([{ id: 'a' }, { id: 'b' }]);
    respond(1, ['b', 'c', 'c'], 3);
    feed.loadMore();
    respond(2, ['d', 'e'], 3);
    feed.loadMore();
    expect(requests.map((r) => r.page)).toEqual([0, 1, 2]);
    expect(feed.state().items.map((r) => r.id)).toEqual(['a', 'b', 'c', 'd', 'e']);
    expect(feed.state().hasMore).toBe(false);
  });

  it('keeps earlier rows on a failed append and retries that exact page only on request', () => {
    const { requests, feed, respond } = setup();
    respond(0, ['a'], 2);
    feed.loadMore();
    requests[1].result.error(new Error());
    expect(feed.state()).toMatchObject({ items: [{ id: 'a' }], loading: false, error: true });
    feed.loadMore();
    expect(requests.length).toBe(2);
    feed.retry();
    expect(requests.map((r) => r.page)).toEqual([0, 1, 1]);
    respond(2, ['b'], 2);
    expect(feed.state().items.map((r) => r.id)).toEqual(['a', 'b']);
  });

  it('cancels stale pages on invalidation and never displays another patient’s results', () => {
    const { requests, feed, patient, respond } = setup();
    respond(0, ['a'], 2);
    feed.loadMore();
    feed.refresh();
    expect(requests[1].result.observed).toBe(false);
    respond(1, ['stale'], 2);
    respond(2, ['fresh'], 1);
    patient.set('two');
    expect(feed.state().items).toEqual([]);
    TestBed.tick();
    expect(requests[3]).toMatchObject({ patient: 'two', page: 0 });
    respond(3, ['b'], 1);
    expect(feed.state().items).toEqual([{ id: 'b' }]);
  });
});
