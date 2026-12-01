import { Component, computed, DestroyRef, inject, OnInit, signal } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { Account, MobileApi, money, problemOf } from '../core/api';
import { PaymentFlow } from '../core/payment-flow';

/**
 * M04 - potvrda plaćanja. Prikazuje šta piše u QR kodu (primalac, račun, iznos u RSD, svrha, poziv na broj)
 * i račun prijavljenog korisnika sa kog se plaća. Dugme se zaključava posle prvog dodira, a banka i sama
 * dozvoljava samo jedan pokušaj po QR kodu.
 */
@Component({
  selector: 'app-confirm',
  imports: [RouterLink],
  template: `
    <div class="screen">
      <header class="bar">
        <a class="back" routerLink="/skeniraj" aria-label="Nazad">‹ Nazad</a>
        <h1>Potvrda plaćanja</h1>
      </header>
      @if (flow.preview(); as p) {
        <main class="body">
          <section class="card sum">
            <span class="lbl">Iznos</span>
            <span class="mono big">{{ money(p.amountRsd) }} <small>RSD</small></span>
            @if (p.originalCurrency !== 'RSD') {
              <span class="muted mono">= {{ money(p.originalAmount) }} {{ p.originalCurrency }} po kursu {{ p.exchangeRate }}</span>
            }
          </section>

          <section class="card">
            <div class="row"><span>Primalac</span><span>{{ p.recipientName }}</span></div>
            <div class="row"><span>Račun primaoca</span><span class="mono">{{ p.recipientAccount }}</span></div>
            @if (p.purpose) {
              <div class="row"><span>Svrha</span><span>{{ p.purpose }}</span></div>
            }
            <div class="row"><span>Šifra plaćanja</span><span class="mono">{{ p.paymentCode }}</span></div>
            @if (p.reference) {
              <div class="row"><span>Poziv na broj</span><span class="mono">{{ p.reference.slice(0, 2) }} {{ p.reference.slice(2) }}</span></div>
            }
            <div class="row"><span>Kod važi još</span><span class="mono">{{ left() }}</span></div>
          </section>

          <label class="fld">
            <span class="lbl">Plaćam sa računa</span>
            <select class="in mono" [value]="account()" (change)="account.set($any($event.target).value)" [disabled]="busy()">
              @for (a of accounts(); track a.accountNumber) {
                <option [value]="a.accountNumber">{{ a.accountNumber }} · {{ money(a.available) }} {{ a.currency }}</option>
              }
            </select>
          </label>

          @if (error()) {
            <div class="alert err" role="alert">{{ error() }}</div>
          }
          @if (secondsLeft() === 0) {
            <div class="alert warn" role="alert">QR kod je istekao. Pokrenite plaćanje ponovo kod prodavca.</div>
          }

          <div class="actions">
            <button type="button" class="btn" [disabled]="!canPay()" (click)="pay()">
              {{ busy() ? 'Plaćanje…' : 'Plati ' + money(p.amountRsd) + ' RSD' }}
            </button>
            <a class="btn ghost" routerLink="/">Odustani</a>
          </div>
        </main>
      }
    </div>
  `,
  styles: `
    .sum { align-items: flex-start; }
    .big { font-size: 34px; font-weight: 500; letter-spacing: -0.02em; }
    .big small { font-size: 16px; }
    select.in { appearance: auto; }
    .actions { margin-top: auto; display: flex; flex-direction: column; gap: 10px; }
    .actions a { text-decoration: none; }
  `,
})
export class Confirm implements OnInit {
  private readonly api = inject(MobileApi);
  private readonly router = inject(Router);
  protected readonly flow = inject(PaymentFlow);

  protected readonly accounts = signal<Account[]>([]);
  protected readonly account = signal<string | null>(null);
  protected readonly busy = signal(false);
  protected readonly done = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly money = money;

  private readonly now = signal(Date.now());
  private readonly clockOffset: number;

  protected readonly secondsLeft = computed(() => {
    const p = this.flow.preview();
    if (!p) return 0;
    return Math.max(0, Math.floor((Date.parse(p.expiresAt) - (this.now() + this.clockOffset)) / 1000));
  });
  protected readonly left = computed(() => {
    const s = this.secondsLeft();
    return `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
  });
  protected readonly canPay = computed(
    () => !!this.account() && this.secondsLeft() > 0 && !this.busy() && !this.done(),
  );

  constructor() {
    const p = this.flow.preview();
    this.clockOffset = p ? Date.parse(p.serverTime) - Date.now() : 0;
    const timer = setInterval(() => this.now.set(Date.now()), 1000);
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
  }

  async ngOnInit() {
    if (!this.flow.preview()) {
      await this.router.navigate(['/skeniraj'], { replaceUrl: true });
      return;
    }
    try {
      const profile = await this.api.me();
      this.accounts.set(profile.accounts);
      this.account.set(profile.accounts[0]?.accountNumber ?? null);
    } catch (e) {
      this.error.set(problemOf(e).detail);
    }
  }

  protected async pay() {
    const payload = this.flow.payload();
    if (!this.canPay() || !payload) return;
    this.busy.set(true);
    this.error.set(null);
    try {
      const result = await this.api.pay(payload, this.account());
      this.done.set(true);
      this.flow.finished(result);
      await this.router.navigate(['/rezultat'], { replaceUrl: true });
    } catch (e) {
      const problem = problemOf(e);
      this.error.set(problem.detail);
      // iskorišćen ili istekao kod se ne može ponovo platiti
      if (problem.code === 'ATTEMPT_USED' || problem.code === 'PAYMENT_EXPIRED') this.done.set(true);
    } finally {
      this.busy.set(false);
    }
  }
}
