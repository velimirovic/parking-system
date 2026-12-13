import { Routes } from '@angular/router';

export const routes: Routes = [
  {
    // B01 - placanje karticom (PAYMENT_URL = /placanje/{PAYMENT_ID})
    path: 'placanje/:paymentId',
    title: 'Maluvufy Bank - plaćanje karticom',
    loadComponent: () =>
      import('./features/card-payment/card-payment').then((m) => m.CardPayment),
  },
  {
    // B02 - placanje IPS QR kodom (PAYMENT_URL = /ips/{PAYMENT_ID}), kupac placa mobilnom aplikacijom
    path: 'ips/:paymentId',
    title: 'Maluvufy Bank - IPS QR plaćanje',
    loadComponent: () => import('./features/qr-payment/qr-payment').then((m) => m.QrPayment),
  },
  {
    path: '**',
    title: 'Maluvufy Bank - stranica nije pronađena',
    loadComponent: () => import('./features/not-found').then((m) => m.NotFound),
  },
];
