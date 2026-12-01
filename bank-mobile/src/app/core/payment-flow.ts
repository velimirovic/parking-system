import { Injectable, signal } from '@angular/core';
import { IpsPreview, IpsResult } from './api';

/**
 * Stanje jednog plaćanja između ekrana (skeniranje -> potvrda -> rezultat). Sadržaj QR koda se ne stavlja
 * u URL i ne čuva se van memorije aplikacije.
 */
@Injectable({ providedIn: 'root' })
export class PaymentFlow {
  readonly payload = signal<string | null>(null);
  readonly preview = signal<IpsPreview | null>(null);
  readonly result = signal<IpsResult | null>(null);

  scanned(payload: string, preview: IpsPreview) {
    this.payload.set(payload);
    this.preview.set(preview);
    this.result.set(null);
  }

  finished(result: IpsResult) {
    this.payload.set(null);
    this.preview.set(null);
    this.result.set(result);
  }

  reset() {
    this.payload.set(null);
    this.preview.set(null);
    this.result.set(null);
  }
}
