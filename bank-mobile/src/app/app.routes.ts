import { Routes } from '@angular/router';
import { authGuard } from './core/session';

export const routes: Routes = [
  {
    path: 'prijava',
    title: 'Maluvufy Bank - prijava',
    loadComponent: () => import('./features/login').then((m) => m.Login),
  },
  {
    path: '',
    canActivate: [authGuard],
    children: [
      {
        path: '',
        title: 'Maluvufy Bank - pregled računa',
        loadComponent: () => import('./features/home').then((m) => m.Home),
      },
      {
        // IPS "Skeniraj i plati": kamera, slika QR koda ili ručni unos
        path: 'skeniraj',
        title: 'Maluvufy Bank - skeniraj i plati',
        loadComponent: () => import('./features/scan').then((m) => m.Scan),
      },
      {
        path: 'potvrda',
        title: 'Maluvufy Bank - potvrda plaćanja',
        loadComponent: () => import('./features/confirm').then((m) => m.Confirm),
      },
      {
        path: 'rezultat',
        title: 'Maluvufy Bank - rezultat plaćanja',
        loadComponent: () => import('./features/result').then((m) => m.Result),
      },
    ],
  },
  { path: '**', redirectTo: '' },
];
