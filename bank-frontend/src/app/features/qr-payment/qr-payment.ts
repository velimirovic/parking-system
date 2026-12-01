import { Component, computed, DestroyRef, inject, input, OnInit, signal } from '@angular/core';
import { amount, IpsView, PaymentApi, problemOf } from '../../core/payment-api';

const POLL_MS = 3000;
const REDIRECT_DELAY_MS = 3000;

type Outcome = { ok: boolean; title: string; text: string };

/**
 * B02 - stranica banke sa IPS QR kodom (PAYMENT_URL za QR plaćanje).
 *
 * Kupac skenira kod mobilnom aplikacijom banke i plaća sa svog računa; ova stranica samo prikazuje kod i
 * prati status zahteva. Kada banka zatvori zahtev (plaćeno, odbijeno, isteklo), kupac se vraća na PSP.
 * Iznos u dinarima i kurs su zaključani u banci pri kreiranju zahteva i ne mogu se menjati.
 */
@Component({
  selector: 'app-qr-payment',
  templateUrl: './qr-payment.html',
  styleUrls: ['../card-payment/card-payment.scss', './qr-payment.scss'],
})
export class QrPayment implements OnInit {
  private readonly api = inject(PaymentApi);

  readonly paymentId = input.required<string>();

  protected readonly view = signal<IpsView | null>(null);
  protected readonly notFound = signal(false);
  protected readonly loadError = signal<string | null>(null);
  protected readonly outcome = signal<Outcome | null>(null);
  protected readonly returnUrl = signal<string | null>(null);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly copied = signal(false);
  protected readonly offline = signal(false);

  private readonly now = signal(Date.now());
  private clockOffset = 0;
  private poll?: ReturnType<typeof setInterval>;
  private redirect?: ReturnType<typeof setTimeout>;

  protected readonly amount = amount;

  protected readonly secondsLeft = computed(() => {
    const v = this.view();
    if (!v) return 0;
    return Math.max(0, Math.floor((Date.parse(v.expiresAt) - (this.now() + this.clockOffset)) / 1000));
  });
  protected readonly left = computed(() => {
    const s = this.secondsLeft();
    return `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
  });
  protected readonly rate = computed(() => {
    const v = this.view();
    return v ? new Intl.NumberFormat('sr-Latn-RS', { maximumFractionDigits: 4 }).format(v.exchangeRate) : '';
  });

  constructor() {
    const timer = setInterval(() => this.now.set(Date.now()), 1000);
    inject(DestroyRef).onDestroy(() => {
      clearInterval(timer);
      clearInterval(this.poll);
      clearTimeout(this.redirect);
    });
  }

  async ngOnInit() {
    try {
      const v = await this.api.ips(this.paymentId());
      this.clockOffset = Date.parse(v.serverTime) - Date.now();
      this.view.set(v);
      if (v.status === 'CREATED' && v.payload) {
        this.poll = setInterval(() => this.checkStatus(), POLL_MS);
      } else {
        this.finish(v.status, v.responseCode, v.resultUrl, false);
      }
    } catch (e) {
      const problem = problemOf(e);
      if (problem.status === 404) this.notFound.set(true);
      else this.loadError.set(problem.detail);
    }
  }

  /** Status se proverava na banci; preusmerenje kupca ne zavisi od mobilne aplikacije. */
  private async checkStatus() {
    try {
      const status = await this.api.view(this.paymentId());
      this.offline.set(false);
      if (status.status !== 'CREATED') {
        // zatvoren zahtev vise ne prikazuje QR kod - ucitaj ponovo zbog koda odgovora
        const v = await this.api.ips(this.paymentId());
        this.view.set(v);
        this.finish(v.status, v.responseCode, v.resultUrl, true);
      }
    } catch {
      this.offline.set(true);
    }
  }

  private finish(status: IpsView['status'], code: string | null, url: string | null, auto: boolean) {
    clearInterval(this.poll);
    this.outcome.set(outcomeOf(status, code));
    this.returnUrl.set(url);
    if (auto && url) {
      this.redirect = setTimeout(() => window.location.assign(url), REDIRECT_DELAY_MS);
    }
  }

  protected async copyPayload() {
    const payload = this.view()?.payload;
    if (!payload) return;
    try {
      await navigator.clipboard.writeText(payload);
      this.copied.set(true);
      setTimeout(() => this.copied.set(false), 2000);
    } catch {
      this.copied.set(false);
    }
  }

  protected async cancel() {
    if (this.busy()) return;
    const back = this.returnUrl();
    if (back) {
      window.location.assign(back);
      return;
    }
    this.busy.set(true);
    clearInterval(this.poll);
    try {
      const result = await this.api.cancel(this.paymentId());
      window.location.assign(result.redirectUrl);
    } catch (e) {
      const problem = problemOf(e);
      if (problem.resultUrl) {
        // kupac je u medjuvremenu platio na telefonu ili je kod istekao - vazi stvarni ishod
        window.location.assign(problem.resultUrl);
      } else {
        this.error.set(problem.detail);
        this.busy.set(false);
        this.poll = setInterval(() => this.checkStatus(), POLL_MS);
      }
    }
  }

  protected returnNow() {
    const url = this.returnUrl();
    if (url) window.location.assign(url);
  }
}

function outcomeOf(status: IpsView['status'], code: string | null): Outcome {
  switch (status) {
    case 'COMPLETED':
      return { ok: true, title: 'Plaćanje je primljeno', text: 'Banka je potvrdila uplatu sa vašeg računa.' };
    case 'EXPIRED':
      return { ok: false, title: 'QR kod je istekao', text: 'Plaćanje nije izvršeno i ništa nije naplaćeno.' };
    default:
      return {
        ok: false,
        title: 'Plaćanje nije izvršeno',
        text:
          code === '51'
            ? 'Na računu nema dovoljno sredstava.'
            : code === '17'
              ? 'Plaćanje je otkazano.'
              : 'Banka je odbila plaćanje.',
      };
  }
}
