import { Routes } from '@angular/router';
import { authGuard } from './core/session';

export const routes: Routes = [
  {
    path: 'prijava',
    title: 'SEP Banka — prijava',
    loadComponent: () => import('./features/login').then((m) => m.Login),
  },
  {
    path: '',
    canActivate: [authGuard],
    children: [
      {
        path: '',
        title: 'SEP Banka',
        loadComponent: () => import('./features/home').then((m) => m.Home),
      },
      {
        // IPS "Skeniraj i plati": kamera, slika QR koda ili ručni unos
        path: 'skeniraj',
        title: 'SEP Banka — skeniraj i plati',
        loadComponent: () => import('./features/scan').then((m) => m.Scan),
      },
      {
        path: 'potvrda',
        title: 'SEP Banka — potvrda plaćanja',
        loadComponent: () => import('./features/confirm').then((m) => m.Confirm),
      },
      {
        path: 'rezultat',
        title: 'SEP Banka — rezultat plaćanja',
        loadComponent: () => import('./features/result').then((m) => m.Result),
      },
    ],
  },
  { path: '**', redirectTo: '' },
];
