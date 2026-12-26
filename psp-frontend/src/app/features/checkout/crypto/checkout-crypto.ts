import { Component, computed, DestroyRef, inject, input, OnInit, signal } from '@angular/core';
import { Router } from '@angular/router';
import { CryptoPayment } from '../../../core/models';
import { CheckoutApiService } from '../../../core/services/checkout-api.service';
import { copyToClipboard, errorMessage, money, problemOf } from '../../../shared/format';

const POLL_MS = 4000;

/**
 * Uplata kriptovalutom: adresa i tacan iznos za ovaj nalog, rok zakljucanog kursa i potvrde na mrezi.
 * Status cita iz crypto-plugin-a; kada je konacan, kupac ide na stranicu rezultata koja ga vraca prodavcu.
 */
@Component({
  selector: 'app-checkout-crypto',
  templateUrl: './checkout-crypto.html',
  styleUrls: ['../checkout.scss', './checkout-crypto.scss'],
})
export class CheckoutCrypto implements OnInit {
  private readonly api = inject(CheckoutApiService);
  private readonly router = inject(Router);

  /** ID transakcije iz rute /placanje/:id/kripto */
  readonly id = input.required<string>();

  protected readonly view = signal<CryptoPayment | null>(null);
  protected readonly notFound = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly copied = signal<string | null>(null);
  protected readonly money = money;

  private readonly now = signal(Date.now());
  private clockOffset = 0;
  private poll?: ReturnType<typeof setTimeout>;

  protected readonly secondsLeft = computed(() => {
    const v = this.view();
    if (!v) return 0;
    return Math.max(
      0,
      Math.floor((Date.parse(v.rateLockedUntil) - this.now() - this.clockOffset) / 1000),
    );
  });
  protected readonly left = computed(() => {
    const s = this.secondsLeft();
    return `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
  });
  /** Uplata koja jos ceka potvrde. */
  protected readonly deposit = computed(
    () => this.view()?.deposits.find((d) => d.status === 'SEEN') ?? null,
  );
  protected readonly wrongAmount = computed(() => {
    const d = this.deposit();
    return !!d && d.amountBtc !== this.view()?.amountBtc;
  });

  constructor() {
    const timer = setInterval(() => this.now.set(Date.now()), 1000);
    inject(DestroyRef).onDestroy(() => {
      clearInterval(timer);
      clearTimeout(this.poll);
    });
  }

  ngOnInit() {
    this.load();
  }

  protected async load() {
    clearTimeout(this.poll);
    try {
      const v = await this.api.crypto(this.id());
      this.clockOffset = Date.parse(v.serverTime) - Date.now();
      this.error.set(null);
      this.view.set(v);
      if (v.status !== 'PENDING') {
        this.router.navigate(['/placanje', this.id(), 'rezultat'], { replaceUrl: true });
        return;
      }
    } catch (e) {
      if (problemOf(e).status === 404) {
        this.notFound.set(true);
        return;
      }
      this.error.set(errorMessage(e));
    }
    this.poll = setTimeout(() => this.load(), POLL_MS);
  }

  protected async copy(value: string) {
    if (await copyToClipboard(value)) {
      this.copied.set(value);
      setTimeout(() => this.copied.set(null), 2000);
    }
  }
}
