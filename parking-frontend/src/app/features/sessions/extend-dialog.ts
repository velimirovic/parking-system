import { Component, inject, input, OnInit, output, signal } from '@angular/core';
import { ExtensionQuote, ParkingSession } from '../../core/models';
import { ParkingApi } from '../../core/services/parking-api.service';
import { durationLabel, errorMessage, money, newRequestId, problemOf, time } from '../../shared/format';

/**
 * Produzenje aktivne sesije: izbor dodatnog trajanja, obracun (server), placanje kroz PSP.
 * Novo vreme isteka vazi tek kada PSP potvrdi uplatu. Isti requestId za ceo dijalog, pa dvostruki klik
 * vraca isti nalog (specijalni slucaj 4); drugo produzenje dok je prvo u toku server odbija (slucaj 6).
 */
@Component({
  selector: 'app-extend-dialog',
  template: `
    <div class="backdrop" (click)="close()"></div>
    <section class="dialog" role="dialog" aria-modal="true" aria-labelledby="extend-title">
      <header class="dhead">
        <div>
          <span class="lbl light">Produženje parkinga</span>
          <h2 id="extend-title">{{ session().plate }} · {{ session().zoneName }}</h2>
        </div>
        <button type="button" class="x" (click)="close()" aria-label="Zatvori">×</button>
      </header>

      <div class="dbody">
        <div class="kv"><span>Trenutni kraj</span><span class="mono">{{ time(session().endsAt) }}</span></div>

        @if (quote(); as q) {
          @if (q.pendingPayment; as p) {
            <div class="alert warn" role="status">
              Produženje je već u toku (nalog <span class="mono">{{ p.merchantOrderId }}</span>).
              @if (p.redirectUrl) { Možete nastaviti to plaćanje. } @else { Čeka se konačan status plaćanja. }
            </div>
            @if (p.redirectUrl) {
              <a class="btn" [href]="p.redirectUrl">Nastavi plaćanje produženja</a>
            }
          } @else {
            <div class="lbl">Dodatno vreme</div>
            <div class="durs">
              @for (d of q.durations; track d.minutes) {
                <button type="button" class="opt" [class.sel]="d.minutes === duration()" [disabled]="!d.available || busy()"
                        (click)="pick(d.minutes)">
                  <span class="mono">+{{ durationLabel(d.minutes) }}</span>
                </button>
              }
            </div>

            <div class="checks">
              @for (c of q.checks; track c.code) {
                @if (c.state !== 'OK') {
                  <div class="check fail">{{ c.message }}</div>
                }
              }
              @if (q.valid) {
                <div class="kv"><span>Novi kraj</span><span class="mono">{{ time(q.newEndsAt) }}</span></div>
                <div class="kv"><span>Produženja</span><span class="mono">{{ q.extensionCount + 1 }} / {{ q.maxExtensions ?? '∞' }}</span></div>
                <div class="kv total"><span>Za plaćanje</span><span class="mono">{{ money(q.amount, q.currency) }}</span></div>
              }
            </div>

            @if (q.warning) {
              <div class="alert warn" role="note">{{ q.warning }}</div>
            }
            <p class="note">
              Vreme isteka se menja tek kada plaćanje bude potvrđeno. Ako plaćanje ne uspe ili ga otkažete,
              već plaćeno vreme ostaje isto.
            </p>
          }
        } @else if (!error()) {
          <p class="muted">Računamo cenu…</p>
        }

        @if (error()) {
          <div class="alert err" role="alert">{{ error() }}</div>
        }
      </div>

      <footer class="dfoot">
        <button type="button" class="btn outline" (click)="close()">Odustani</button>
        @if (quote(); as q) {
          @if (!q.pendingPayment) {
            <button type="button" class="btn" [disabled]="!q.valid || busy()" (click)="pay()">
              {{ busy() ? 'Preusmeravanje…' : 'Plati ' + money(q.amount, q.currency) }}
            </button>
          }
        }
      </footer>
    </section>
  `,
  styles: `
    :host { position: fixed; inset: 0; z-index: 50; display: flex; align-items: center; justify-content: center; padding: 16px; }
    .backdrop { position: absolute; inset: 0; background: rgb(16 41 43 / 45%); }
    .dialog { position: relative; width: min(460px, 100%); max-height: calc(100vh - 32px); overflow: auto;
      background: var(--surface); border: 1px solid var(--navy); display: flex; flex-direction: column; }
    .dhead { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; padding: 14px 20px;
      background: var(--navy); color: #fff; }
    .dhead h2 { margin: 2px 0 0; font-size: 17px; font-weight: 600; }
    .light { color: var(--navy-muted); }
    .x { background: none; border: 0; color: #fff; font-size: 24px; line-height: 1; cursor: pointer; padding: 0 4px; }
    .dbody { padding: 18px 20px; display: flex; flex-direction: column; gap: 14px; }
    .kv { display: flex; justify-content: space-between; gap: 12px; font-size: 14px; }
    .kv > span:first-child { color: var(--text-2); }
    .total { font-size: 16px; font-weight: 600; padding-top: 6px; border-top: 1px solid var(--line-soft); }
    .durs { display: grid; grid-template-columns: repeat(auto-fill, minmax(96px, 1fr)); gap: 8px; }
    .opt { height: 40px; border: 1px solid var(--line-input); background: var(--surface); color: var(--text);
      cursor: pointer; font-size: 14px; }
    .opt.sel { background: var(--navy); border-color: var(--navy); color: #fff; }
    .opt:disabled { opacity: 0.4; cursor: not-allowed; }
    .checks { display: flex; flex-direction: column; gap: 8px; padding: 12px 14px; background: var(--surface-alt);
      border: 1px solid var(--line-soft); }
    .check.fail { color: var(--err); font-size: 13px; line-height: 1.45; }
    .note { margin: 0; font-size: 12px; line-height: 1.5; color: var(--text-2); }
    .dfoot { display: flex; justify-content: flex-end; gap: 10px; padding: 14px 20px; border-top: 1px solid var(--line-soft); }
    .dbody > a.btn { text-decoration: none; align-self: flex-start; }
  `,
})
export class ExtendDialog implements OnInit {
  private readonly api = inject(ParkingApi);

  readonly session = input.required<ParkingSession>();
  readonly closed = output<boolean>();

  protected readonly quote = signal<ExtensionQuote | null>(null);
  protected readonly duration = signal(30);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);

  private requestId = newRequestId();

  protected readonly money = money;
  protected readonly time = time;
  protected readonly durationLabel = durationLabel;

  async ngOnInit() {
    await this.refresh();
    // podrazumevano trajanje: prvo dostupno
    const q = this.quote();
    if (q && !q.valid) {
      const first = q.durations.find((d) => d.available);
      if (first && first.minutes !== this.duration()) await this.pick(first.minutes);
    }
  }

  protected async pick(minutes: number) {
    this.duration.set(minutes);
    this.requestId = newRequestId();
    this.error.set(null);
    await this.refresh();
  }

  protected async pay() {
    const q = this.quote();
    if (!q || !q.valid || q.amount == null || this.busy()) return;
    this.busy.set(true);
    this.error.set(null);
    try {
      const res = await this.api.extendSession(this.session().id, {
        durationMinutes: this.duration(),
        expectedAmount: q.amount,
        requestId: this.requestId,
      });
      if (res.redirectUrl) {
        window.location.href = res.redirectUrl;
        return;
      }
      this.error.set('Nalog za produženje je kreiran, ali plaćanje nije moguće pokrenuti. Proverite status na pregledu.');
    } catch (e) {
      const problem = problemOf(e);
      this.error.set(errorMessage(e));
      if (problem.code === 'PRICE_CHANGED' || problem.code === 'RULE_VIOLATION' || problem.code === 'EXTENSION_IN_PROGRESS') {
        this.requestId = newRequestId();
        await this.refresh(false);
      }
      if (problem.code === 'PSP_REJECTED') this.requestId = newRequestId();
    }
    this.busy.set(false);
  }

  protected close() {
    if (!this.busy()) this.closed.emit(false);
  }

  private async refresh(clearError = true) {
    try {
      this.quote.set(await this.api.extensionQuote(this.session().id, this.duration()));
      if (clearError) this.error.set(null);
    } catch (e) {
      this.error.set(errorMessage(e));
    }
  }
}
