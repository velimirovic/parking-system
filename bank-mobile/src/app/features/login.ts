import { Component, inject, input, signal } from '@angular/core';
import { Router } from '@angular/router';
import { MobileApi, problemOf } from '../core/api';
import { Session } from '../core/session';

/** M01 - prijava klijenta banke. */
@Component({
  selector: 'app-login',
  template: `
    <div class="screen">
      <header class="bar">
        <h1><span class="wordmark" style="color: #ffffff">Maluvufy <em>Bank</em></span></h1>
      </header>
      <form class="body" (submit)="$event.preventDefault(); submit()" novalidate>
        <div class="hero">
          <span class="lbl">Mobilno bankarstvo</span>
          <h2>Prijava</h2>
          <p class="muted">Plaćajte IPS QR kodom direktno sa svog računa.</p>
        </div>

        @if (expired()) {
          <div class="alert warn" role="status">Sesija je istekla. Prijavite se ponovo.</div>
        }

        <label class="fld">
          <span class="lbl">Korisničko ime</span>
          <input class="in" name="username" autocomplete="username" autocapitalize="none" spellcheck="false"
                 [value]="username()" (input)="username.set($any($event.target).value)" [disabled]="busy()" />
        </label>
        <label class="fld">
          <span class="lbl">Lozinka</span>
          <input class="in" type="password" name="password" autocomplete="current-password"
                 [value]="password()" (input)="password.set($any($event.target).value)" [disabled]="busy()" />
        </label>

        @if (error()) {
          <div class="alert err" role="alert">{{ error() }}</div>
        }

        <button type="submit" class="btn" [disabled]="busy() || !username() || !password()">
          {{ busy() ? 'Prijava…' : 'Prijavi se' }}
        </button>
        <p class="muted demo">Demo nalozi: <span class="mono">petar</span>, <span class="mono">jelena</span>,
          <span class="mono">milos</span> · lozinka <span class="mono">Kupac-2026!</span></p>
      </form>
    </div>
  `,
  styles: `
    .hero { padding: 24px 0 8px; }
    .hero h2 { margin: 6px 0 4px; font-size: 28px; font-weight: 600; }
    .hero p { margin: 0; }
    .demo { margin-top: auto; line-height: 1.6; }
  `,
})
export class Login {
  private readonly api = inject(MobileApi);
  private readonly session = inject(Session);
  private readonly router = inject(Router);

  /** ?istekla=1 kada je interceptor odjavio korisnika */
  readonly istekla = input<string>();

  protected readonly username = signal('');
  protected readonly password = signal('');
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly expired = () => !!this.istekla() && !this.error();

  protected async submit() {
    if (!this.username() || !this.password() || this.busy()) return;
    this.busy.set(true);
    this.error.set(null);
    try {
      const login = await this.api.login(this.username().trim(), this.password());
      this.password.set('');
      this.session.start(login);
      await this.router.navigate(['/'], { replaceUrl: true });
    } catch (e) {
      this.error.set(problemOf(e).detail);
      this.password.set('');
    } finally {
      this.busy.set(false);
    }
  }
}
