import { Routes } from '@angular/router';

export const routes: Routes = [
  {
    // B01 - placanje karticom (PAYMENT_URL = /placanje/{PAYMENT_ID})
    path: 'placanje/:paymentId',
    title: 'SEP Banka — plaćanje karticom',
    loadComponent: () =>
      import('./features/card-payment/card-payment').then((m) => m.CardPayment),
  },
  {
    // B02 - placanje IPS QR kodom (PAYMENT_URL = /ips/{PAYMENT_ID}), kupac placa mobilnom aplikacijom
    path: 'ips/:paymentId',
    title: 'SEP Banka — IPS QR plaćanje',
    loadComponent: () => import('./features/qr-payment/qr-payment').then((m) => m.QrPayment),
  },
  {
    path: '**',
    title: 'SEP Banka',
    loadComponent: () => import('./features/not-found').then((m) => m.NotFound),
  },
];
