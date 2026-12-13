import { Component, inject, OnInit } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { money } from '../core/api';
import { PaymentFlow } from '../core/payment-flow';

/** M05 - ishod plaćanja. Stranica prodavca se sama osvežava kada banka obavesti PSP. */
@Component({
  selector: 'app-result',
  imports: [RouterLink],
  template: `
    <div class="screen">
      <header class="bar">
        <span class="wordmark" style="color: #ffffff; font-size: 17px">Maluvufy <em>Bank</em></span>
        <h1>Rezultat plaćanja</h1>
      </header>
      @if (flow.result(); as r) {
        <main class="body">
          <section class="card done" role="status">
            <span class="mark" [class.ok]="r.status === 'APPROVED'" aria-hidden="true">{{ r.status === 'APPROVED' ? '✓' : '×' }}</span>
            <h2>{{ r.status === 'APPROVED' ? 'Plaćanje je izvršeno' : 'Plaćanje nije izvršeno' }}</h2>
            <p>{{ r.message }}</p>
          </section>
          <section class="card">
            <div class="row"><span>Primalac</span><span>{{ r.recipientName }}</span></div>
            <div class="row"><span>Iznos</span><span class="mono">{{ money(r.amountRsd) }} RSD</span></div>
            <div class="row"><span>Sa računa</span><span class="mono">{{ r.payerAccount }}</span></div>
            <div class="row"><span>ID transakcije</span><span class="mono">{{ r.globalTransactionId }}</span></div>
          </section>
          @if (r.status === 'APPROVED') {
            <p class="muted">Stranica prodavca će prikazati potvrdu čim banka obavesti prodavca.</p>
          }
          <a class="btn" routerLink="/" style="margin-top: auto; text-decoration: none">Početna</a>
        </main>
      }
    </div>
  `,
  styles: `
    .done { align-items: flex-start; }
    .done h2 { margin: 4px 0 0; font-size: 22px; font-weight: 600; }
    .done p { margin: 0; color: var(--text-2); line-height: 1.5; }
    .mark { width: 44px; height: 44px; display: flex; align-items: center; justify-content: center; font-family: var(--mono); font-size: 20px; color: #fff; background: var(--err); }
    .mark.ok { background: var(--ok); }
  `,
})
export class Result implements OnInit {
  private readonly router = inject(Router);
  protected readonly flow = inject(PaymentFlow);
  protected readonly money = money;

  async ngOnInit() {
    if (!this.flow.result()) {
      await this.router.navigate(['/'], { replaceUrl: true });
    }
  }
}
