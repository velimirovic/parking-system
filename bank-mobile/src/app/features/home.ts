import { DatePipe } from '@angular/common';
import { Component, inject, OnInit, signal } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { MobileApi, money, Profile, problemOf, Transaction } from '../core/api';
import { PaymentFlow } from '../core/payment-flow';
import { Session } from '../core/session';

/** M02 - početni ekran: računi, "Skeniraj i plati" i poslednja plaćanja. */
@Component({
  selector: 'app-home',
  imports: [RouterLink, DatePipe],
  template: `
    <div class="screen">
      <header class="bar">
        <span class="wordmark" style="color: #ffffff; font-size: 17px">Maluvufy <em>Bank</em></span>
        <h1>{{ session.current()?.fullName }}</h1>
        <button type="button" class="link" (click)="logout()">Odjava</button>
      </header>
      <main class="body">
        @if (error()) {
          <div class="alert err" role="alert">{{ error() }}</div>
        }
        @for (a of profile()?.accounts ?? []; track a.accountNumber) {
          <section class="card acc">
            <span class="lbl">Tekući račun</span>
            <span class="mono">{{ a.accountNumber }}</span>
            <span class="lbl" style="margin-top: 8px">Raspoloživo</span>
            <span class="mono big">{{ money(a.available) }} <small>{{ a.currency }}</small></span>
            @if (a.reserved > 0) {
              <span class="muted">Rezervisano: <span class="mono">{{ money(a.reserved) }} {{ a.currency }}</span></span>
            }
          </section>
        }

        <a class="btn scan" routerLink="/skeniraj" (click)="flow.reset()">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
            <path d="M3 8V3h5M16 3h5v5M21 16v5h-5M8 21H3v-5" /><rect x="8" y="8" width="8" height="8" />
          </svg>
          Skeniraj i plati
        </a>

        <section class="card">
          <span class="lbl">Poslednja plaćanja</span>
          @for (t of transactions(); track t.globalTransactionId) {
            <div class="tx">
              <div>
                <div>{{ t.payeeName }}</div>
                <div class="muted">{{ t.createdAt | date: 'dd.MM.yyyy. HH:mm' }} · {{ t.type === 'REFUND' ? 'povraćaj' : t.type === 'QR' ? 'IPS QR' : 'kartica *' + t.cardLast4 }}</div>
              </div>
              <div class="amt">
                <div class="mono" [class.declined]="t.status === 'DECLINED'">
                  {{ t.type === 'REFUND' ? '+' : '−' }}{{ money(t.debitAmount ?? t.amount) }} {{ t.debitCurrency ?? t.currency }}
                </div>
                <div class="muted">{{ t.status === 'DECLINED' ? 'odbijeno' : t.status === 'REFUNDED' ? 'vraćeno' : 'rezervisano' }}</div>
              </div>
            </div>
          } @empty {
            <p class="muted" style="margin: 0">Još nema plaćanja.</p>
          }
        </section>
      </main>
    </div>
  `,
  styles: `
    .acc { background: var(--navy); color: #fff; border-color: var(--navy); }
    .acc .lbl, .acc .muted { color: var(--navy-muted); }
    .big { font-size: 30px; font-weight: 500; letter-spacing: -0.02em; }
    .big small { font-size: 15px; }
    .scan { height: 64px; font-size: 18px; text-decoration: none; }
    .tx { display: flex; justify-content: space-between; gap: 12px; padding: 10px 0; border-top: 1px solid var(--line-soft); font-size: 14px; }
    .amt { text-align: right; white-space: nowrap; }
    .declined { text-decoration: line-through; color: var(--text-3); }
  `,
})
export class Home implements OnInit {
  private readonly api = inject(MobileApi);
  private readonly router = inject(Router);
  protected readonly session = inject(Session);
  protected readonly flow = inject(PaymentFlow);

  protected readonly profile = signal<Profile | null>(null);
  protected readonly transactions = signal<Transaction[]>([]);
  protected readonly error = signal<string | null>(null);
  protected readonly money = money;

  async ngOnInit() {
    try {
      const [profile, transactions] = await Promise.all([this.api.me(), this.api.transactions()]);
      this.profile.set(profile);
      this.transactions.set(transactions);
    } catch (e) {
      const problem = problemOf(e);
      if (problem.status !== 401) this.error.set(problem.detail);
    }
  }

  protected async logout() {
    try {
      await this.api.logout();
    } catch {
      /* sesija se svejedno briše lokalno */
    }
    this.session.clear();
    this.flow.reset();
    await this.router.navigate(['/prijava'], { replaceUrl: true });
  }
}
