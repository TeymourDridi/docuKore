import { Routes } from '@angular/router';

export const PATIENTS_ROUTES: Routes = [
  {
    path: '',
    pathMatch: 'full',
    loadComponent: () => import('./patient-list/patient-list').then((m) => m.PatientList),
  },
  {
    path: ':patientId',
    loadComponent: () => import('./patient-detail/patient-detail').then((m) => m.PatientDetail),
  },
];
