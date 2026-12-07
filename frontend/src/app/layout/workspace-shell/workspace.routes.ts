import { inject } from '@angular/core';
import { RedirectCommand, ResolveFn, Router, Routes } from '@angular/router';
import { catchError, finalize, map, of } from 'rxjs';
import {
  TeamAccessInitial,
  WorkspaceTeamAccess,
  isTeamAccessDenied,
} from './workspace-team-access';

const resolveTeamAccess: ResolveFn<TeamAccessInitial> = () => {
  const router = inject(Router);
  const access = inject(WorkspaceTeamAccess);
  access.resolving.set(true);
  return access.loadMembers().pipe(
    map((members) => ({ members })),
    catchError((error: unknown) =>
      of(
        isTeamAccessDenied(error)
          ? new RedirectCommand(router.createUrlTree(['/workspace/patients']))
          : { error }
      )
    ),
    finalize(() => access.resolving.set(false))
  );
};

export const WORKSPACE_ROUTES: Routes = [
  { path: '', pathMatch: 'full', redirectTo: 'patients' },
  {
    path: 'prescriptions',
    loadChildren: () =>
      import('../../features/prescriptions/prescriptions.routes').then(
        (m) => m.PRESCRIPTIONS_ROUTES
      ),
  },
  {
    path: 'team-access',
    resolve: { teamAccessInitial: resolveTeamAccess },
    loadComponent: () => import('../../features/team-access/team-access').then((m) => m.TeamAccess),
  },
  {
    path: 'patients',
    loadChildren: () =>
      import('../../features/patients/patients.routes').then((m) => m.PATIENTS_ROUTES),
  },
  {
    path: 'appointments',
    loadChildren: () =>
      import('../../features/appointments/appointments.routes').then((m) => m.APPOINTMENTS_ROUTES),
  },
];
