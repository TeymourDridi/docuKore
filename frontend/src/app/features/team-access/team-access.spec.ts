import { DOCUMENT } from '@angular/common';
import { provideHttpClient, withInterceptors, withXsrfConfiguration } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { sessionInterceptor } from '../../auth/session.interceptor';
import { LanguageService } from '../../i18n/language.service';
import { TeamAccess } from './team-access';
import { TeamAccessMember } from './team-access-api';

const roster = '/api/cabinet/team/members';
const csrf = '/api/auth/csrf';
const write = `${roster}/member-one/read-write`;
const deletion = '/api/cabinet/deletion-permissions/member-one';
const member: TeamAccessMember = {
  membershipId: 'member-one',
  memberReference: 'reference-one',
  fullName: 'Fictional Member',
  role: 'MEMBER',
  effectiveAccess: 'NONE',
  deletionGranted: false,
  canDeleteRecords: false,
  canGrantReadWrite: true,
  canRevokeReadWrite: false,
  canGrantDeletion: false,
  canRevokeDeletion: false,
  readWriteManagementAvailable: true,
  deletionManagementAvailable: true,
};
const writer: TeamAccessMember = {
  ...member,
  effectiveAccess: 'READ_WRITE',
  canGrantReadWrite: false,
  canRevokeReadWrite: true,
  canGrantDeletion: true,
};
const delegated: TeamAccessMember = {
  ...writer,
  deletionGranted: true,
  canDeleteRecords: true,
  canGrantDeletion: false,
  canRevokeDeletion: true,
};
const inactiveGrant: TeamAccessMember = {
  ...member,
  effectiveAccess: 'READ',
  deletionGranted: true,
  canRevokeDeletion: true,
};

describe('Team & Access', () => {
  let http: HttpTestingController;
  let i18n: LanguageService;
  let document: Document;
  let fixture: ComponentFixture<TeamAccess>;
  let page: HTMLElement;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        provideHttpClient(
          withXsrfConfiguration({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' }),
          withInterceptors([sessionInterceptor])
        ),
        provideHttpClientTesting(),
      ],
    });
    http = TestBed.inject(HttpTestingController);
    i18n = TestBed.inject(LanguageService);
    document = TestBed.inject(DOCUMENT);
    i18n.select('en');
    fixture = TestBed.createComponent(TeamAccess);
    fixture.detectChanges();
    page = fixture.nativeElement;
  });

  afterEach(() => {
    http.verify();
    i18n.select('fr');
    document.cookie = 'XSRF-TOKEN=; Max-Age=0; Path=/';
  });

  function load(rows: readonly TeamAccessMember[]): void {
    http.expectOne({ method: 'GET', url: roster }).flush(rows);
    fixture.detectChanges();
  }

  function action(label: string, container: ParentNode = page): HTMLButtonElement {
    const button = Array.from(container.querySelectorAll('button')).find((element) =>
      element.textContent?.includes(label)
    );
    expect(button, `button containing ${label}`).toBeDefined();
    return button!;
  }

  function commit(url: string, granted: boolean): void {
    const request = http.expectOne({ method: 'PUT', url });
    expect(request.request.body).toEqual({ granted });
    request.flush(null, { status: 204, statusText: 'No Content' });
  }

  it('loads names, unique references, roles and all three effective access levels', () => {
    expect(page.querySelector('[role="status"]')?.textContent).toContain(
      i18n.text('teamAccessLoading')
    );
    load([
      member,
      {
        ...member,
        membershipId: 'member-two',
        memberReference: 'reference-two',
        effectiveAccess: 'READ',
      },
      {
        ...writer,
        membershipId: 'member-three',
        memberReference: 'reference-three',
        fullName: null,
      },
    ]);
    const rows = page.querySelectorAll('li');
    expect(rows).toHaveLength(3);
    expect(rows[0].textContent).toContain('Fictional Member');
    expect(rows[1].textContent).toContain('Fictional Member');
    expect(rows[2].querySelector('h2')?.textContent).toContain(
      i18n.text('teamAccessUnnamedMember')
    );
    [
      ['reference-one', 'teamAccessAccessNone'],
      ['reference-two', 'teamAccessAccessRead'],
      ['reference-three', 'teamAccessAccessReadWrite'],
    ].forEach(([reference, key], index) => {
      expect(rows[index].textContent).toContain(reference);
      expect(rows[index].querySelector('dd')?.textContent).toContain(
        i18n.text(
          key as 'teamAccessAccessNone' | 'teamAccessAccessRead' | 'teamAccessAccessReadWrite'
        )
      );
      expect(rows[index].textContent).toContain(i18n.text('teamAccessRoleMember'));
    });
    expect(action(i18n.text('teamAccessGrantReadWrite'), rows[1]).textContent).toContain(
      'reference-two'
    );
    action(i18n.text('teamAccessGrantReadWrite'), rows[1]).click();
    commit(`${roster}/member-two/read-write`, true);
    load([member]);
  });

  it('shows the same inherent rights without controls for two owners, even when management is unavailable', () => {
    const owner: TeamAccessMember = {
      ...delegated,
      role: 'OWNER',
      fullName: 'Fictional Owner',
      deletionGranted: false,
      canRevokeReadWrite: false,
      canRevokeDeletion: false,
      readWriteManagementAvailable: false,
      deletionManagementAvailable: false,
    };
    load([
      owner,
      {
        ...owner,
        membershipId: 'co-owner',
        memberReference: 'co-owner-ref',
        fullName: 'Fictional Co-owner',
        canDeleteRecords: false,
      },
    ]);
    const rows = page.querySelectorAll('li');
    expect(rows).toHaveLength(2);
    for (const row of rows) {
      expect(row.textContent).toContain(i18n.text('teamAccessRoleOwner'));
      expect(row.textContent).toContain(i18n.text('teamAccessDeletionOwnerInherent'));
      expect(row.querySelector('button')).toBeNull();
    }
    expect(rows[0].textContent).toContain(i18n.text('teamAccessDeletionActive'));
    expect(rows[1].textContent).toContain(i18n.text('teamAccessDeletionIneffective'));
  });

  it('locks duplicate writes and keeps the old effective access until the post-commit roster arrives', () => {
    load([member]);
    const grant = action(i18n.text('teamAccessGrantReadWrite'));
    grant.click();
    grant.click();
    fixture.detectChanges();
    expect(grant.getAttribute('aria-disabled')).toBe('true');
    expect(page.querySelector('dd')?.textContent).toContain(i18n.text('teamAccessAccessNone'));
    commit(write, true);
    fixture.detectChanges();
    expect(page.querySelector('dd')?.textContent).toContain(i18n.text('teamAccessAccessNone'));
    load([writer]);
    expect(page.querySelector('dd')?.textContent).toContain(i18n.text('teamAccessAccessReadWrite'));
    expect(page.querySelector('[role="status"]')?.textContent).toContain(
      i18n.text('teamAccessSaved')
    );
    action(i18n.text('teamAccessRevokeReadWrite')).click();
    commit(write, false);
    load([{ ...member, effectiveAccess: 'READ' }]);
    expect(page.querySelector('dd')?.textContent).toContain(i18n.text('teamAccessAccessRead'));
  });

  it('shows ineffective stored deletion after revoking Write and still lets an owner revoke it', async () => {
    load([writer]);
    action(i18n.text('teamAccessGrantDeletion')).click();
    commit(deletion, true);
    load([delegated]);
    action(i18n.text('teamAccessRevokeReadWrite')).click();
    commit(write, false);
    load([inactiveGrant]);
    const deletionDetails = page.querySelector(
      'section[aria-labelledby="deletion-label-member-one"] dl'
    )!;
    const deletionLabels = deletionDetails.querySelectorAll('dt');
    const deletionValues = deletionDetails.querySelectorAll('dd');
    expect(deletionLabels[0].textContent?.trim()).toBe(i18n.text('teamAccessEffectiveDeletion'));
    expect(deletionValues[0].textContent?.trim()).toBe(i18n.text('teamAccessDeletionIneffective'));
    expect(deletionLabels[1].textContent?.trim()).toBe(i18n.text('teamAccessDeletionGrant'));
    expect(deletionValues[1].textContent?.trim()).toBe(i18n.text('teamAccessDeletionGranted'));
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionGranted'));
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionIneffective'));
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionStoredInactiveHelp'));
    const revoke = action(i18n.text('teamAccessRevokeDeletion'));
    revoke.focus();
    revoke.click();
    commit(deletion, false);
    load([{ ...member, effectiveAccess: 'READ' }]);
    await fixture.whenStable();
    expect(document.activeElement).toBe(page.querySelector('li h2'));
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionNotGranted'));
    expect(page.textContent).not.toContain(i18n.text('teamAccessGrantDeletion'));
  });

  it('keeps the stored grant when Write returns and reports the server-confirmed effective status', () => {
    load([inactiveGrant]);
    action(i18n.text('teamAccessGrantReadWrite')).click();
    commit(write, true);
    load([delegated]);
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionActive'));
    expect(action(i18n.text('teamAccessRevokeDeletion'))).toBeTruthy();
    http.expectNone({ method: 'PUT', url: deletion });
  });

  it('reports loading failures safely and retries with GET only', () => {
    http
      .expectOne(roster)
      .flush({ message: 'private server detail' }, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(page.querySelector('[role="alert"]')?.textContent).toContain(
      i18n.text('teamAccessLoadError')
    );
    expect(page.textContent).not.toContain('private server detail');
    action(i18n.text('teamAccessRetry')).click();
    load([]);
    expect(page.textContent).toContain(i18n.text('teamAccessEmpty'));
    http.expectNone((request) => request.method === 'PUT');
  });

  it('distinguishes a failed refresh after commit and never replays the write', () => {
    load([member]);
    action(i18n.text('teamAccessGrantReadWrite')).click();
    commit(write, true);
    http.expectOne(roster).flush({}, { status: 503, statusText: 'Unavailable' });
    fixture.detectChanges();
    expect(page.querySelector('[role="alert"]')?.textContent).toContain(
      i18n.text('teamAccessSavedRefreshFailed')
    );
    expect(page.querySelector('li')).toBeNull();
    action(i18n.text('teamAccessRetry')).click();
    load([writer]);
    http.expectNone((request) => request.method === 'PUT');
  });

  it('refreshes CSRF and checks ownership after a rejected write without replaying it', async () => {
    load([member]);
    action(i18n.text('teamAccessGrantReadWrite')).click();
    http
      .expectOne(write)
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    document.cookie = 'XSRF-TOKEN=fictional-fresh-token; Path=/';
    http
      .expectOne({ method: 'GET', url: csrf })
      .flush(null, { status: 204, statusText: 'No Content' });
    load([member]);
    await fixture.whenStable();
    expect(page.querySelector('[role="alert"]')?.textContent).toContain(
      i18n.text('teamAccessCsrfError')
    );
    expect(document.activeElement).toBe(page.querySelector('[role="alert"]'));
    http.expectNone(write);

    action(i18n.text('teamAccessGrantReadWrite')).click();
    const retry = http.expectOne({ method: 'PUT', url: write });
    expect(retry.request.headers.get('X-XSRF-TOKEN')).toBe('fictional-fresh-token');
    retry.flush(null, { status: 204, statusText: 'No Content' });
    load([writer]);
  });

  it('removes controls and roster when a safe GET confirms loss of owner authority', () => {
    load([member]);
    action(i18n.text('teamAccessGrantReadWrite')).click();
    http
      .expectOne(write)
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    http.expectOne(csrf).flush(null, { status: 204, statusText: 'No Content' });
    http
      .expectOne(roster)
      .flush({ code: 'ACCESS_DENIED' }, { status: 403, statusText: 'Forbidden' });
    http.expectOne(csrf).flush(null, { status: 204, statusText: 'No Content' });
    fixture.detectChanges();
    expect(page.querySelector('[role="alert"]')?.textContent).toContain(
      i18n.text('teamAccessOwnerOnly')
    );
    expect(page.textContent).not.toContain('Fictional Member');
    expect(page.querySelector('button')).toBeNull();
    http.expectNone(csrf);
  });

  it('refreshes stale grant prerequisites without resubmitting', () => {
    load([writer]);
    action(i18n.text('teamAccessGrantDeletion')).click();
    http
      .expectOne(deletion)
      .flush(
        { code: 'DELETION_PERMISSION_NOT_GRANTABLE' },
        { status: 409, statusText: 'Conflict' }
      );
    load([member]);
    expect(page.querySelector('[role="alert"]')?.textContent).toContain(
      i18n.text('teamAccessStaleRoster')
    );
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionNeedsWrite'));
    http.expectNone(deletion);
  });

  it('indicates separate management outages without hiding effective deletion or allowing an unavailable write', () => {
    load([
      {
        ...delegated,
        readWriteManagementAvailable: false,
        canRevokeReadWrite: false,
        deletionManagementAvailable: false,
        canRevokeDeletion: false,
      },
    ]);
    expect(page.textContent).toContain(i18n.text('teamAccessReadWriteUnavailable'));
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionUnavailable'));
    expect(page.textContent).toContain(i18n.text('teamAccessDeletionActive'));
    expect(page.querySelector('li button')).toBeNull();
  });

  it('uses the exact localized deletion label and isolates references in an Arabic RTL document', () => {
    load([writer]);
    for (const [language, label] of [
      ['en', 'Delete patients and medical records'],
      ['fr', 'Supprimer les patients et les dossiers médicaux'],
      ['ar', 'حذف المرضى والسجلات الطبية'],
    ]) {
      i18n.select(language);
      fixture.detectChanges();
      expect(page.textContent).toContain(label);
      expect(document.documentElement.lang).toBe(language);
      expect(document.documentElement.dir).toBe(language === 'ar' ? 'rtl' : 'ltr');
      expect(page.querySelector('bdi[dir="ltr"]')?.textContent).toContain('reference-one');
      expect(action(i18n.text('teamAccessGrantDeletion')).textContent).toContain('reference-one');
    }
  });
});
