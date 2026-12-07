import { Routes } from '@angular/router';

export const PRESCRIPTIONS_ROUTES: Routes = [
  {
    path: 'design',
    loadComponent: () => import('./prescription-designer').then((m) => m.PrescriptionDesigner),
  },
  { path: 'blank', pathMatch: 'full', redirectTo: 'design' },
];
