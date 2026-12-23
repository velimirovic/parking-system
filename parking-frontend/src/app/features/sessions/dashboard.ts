import { Component, computed, DestroyRef, effect, inject, input, OnInit, signal } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { ExtendDialog } from './extend-dialog';
import { ParkingSession, PaymentRow } from '../../core/models';
import { AuthService } from '../../core/services/auth.service';
import { NotificationsService } from '../../core/services/notifications.service';
import { ParkingApi } from '../../core/services/parking-api.service';
import {
  countdown,
  errorMessage,
  greeting,
  longDate,
  methodLabel,
  money,
  paymentBadge,
  PURPOSE_LABEL,
  shortDateTime,
  time,
} from '../../shared/format';

interface SessionCard {
  session: ParkingSession;
  remainingMs: number;
  pct: number;
  expiringSoon: boolean;
  paymentOpen: boolean;
  /** placanje produzenja je u toku (vreme isteka se menja tek posle potvrde) */
  extensionPending: boolean;
}

/** P02 - pregled: aktivne sesije sa odbrojavanjem, nalozi koji cekaju placanje, poslednja placanja. */
@Component({
  selector: 'app-dashboard',
  imports: [RouterLink, ExtendDialog],
  templateUrl: './dashboard.html',
  styleUrl: './dashboard.scss',
})
export class Dashboard implements OnInit {
  private readonly api = inject(ParkingApi);
  private readonly router = inject(Router);
  private readonly notifications = inject(NotificationsService);
  protected readonly auth = inject(AuthService);

  /** ?produzi=<id sesije>: otvara dijalog produzenja (iz obavestenja o isteku ili posle neuspelog placanja) */
  readonly produzi = input<string>();

  protected readonly sessions = signal<ParkingSession[]>([]);
  protected readonly payments = signal<PaymentRow[]>([]);
  protected readonly loading = signal(true);
  protected readonly error = signal<string | null>(null);
  protected readonly now = signal(Date.now());
  /** sesija za koju je otvoren dijalog produzenja */
  protected readonly extending = signal<ParkingSession | null>(null);

  protected readonly today = longDate();
  protected readonly hello = greeting();

  protected readonly cards = computed<SessionCard[]>(() => {
    const now = this.now();
    const notifyMs = (this.auth.user()?.notifyBeforeMinutes ?? 5) * 60_000;
    return this.sessions()
      .map((s) => {
        const end = Date.parse(s.endsAt);
        const start = Date.parse(s.startsAt);
        const remainingMs = Math.max(0, end - now);
        const total = Math.max(1, end - start);
        const expires = s.lastPayment?.paymentExpiresAt ? Date.parse(s.lastPayment.paymentExpiresAt) : null;
        return {
          session: s,
          remainingMs,
          pct: Math.max(2, Math.min(100, Math.round((remainingMs / total) * 100))),
          expiringSoon: s.status === 'ACTIVE' && remainingMs <= notifyMs,
          paymentOpen: !!s.lastPayment?.redirectUrl && (expires === null || expires > now),
          extensionPending:
            s.status === 'ACTIVE' &&
            s.lastPayment?.purpose === 'EXTENSION' &&
            (s.lastPayment.status === 'INIT' || s.lastPayment.status === 'PENDING'),
        };
      })
      // sesija kojoj je isteklo vreme nestaje sa pregleda (istorija je cuva)
      .filter((c) => c.session.status !== 'ACTIVE' || c.remainingMs > 0);
  });

  /** Najranije isticanje medju sesijama koje uskoro isticu (traka upozorenja). */
  protected readonly expiring = computed(() =>
    this.cards()
      .filter((c) => c.expiringSoon)
      .sort((a, b) => a.remainingMs - b.remainingMs)[0] ?? null,
  );

  protected readonly money = money;
  protected readonly time = time;
  protected readonly countdown = countdown;
  protected readonly shortDateTime = shortDateTime;
  protected readonly methodLabel = methodLabel;
  protected readonly paymentBadge = paymentBadge;
  protected readonly PURPOSE_LABEL = PURPOSE_LABEL;

  constructor() {
    const tick = setInterval(() => this.now.set(Date.now()), 1000);
    // osvezavanje podataka (potvrda placanja, istek) bez ponovnog ucitavanja stranice
    const refresh = setInterval(() => this.load(false), 30_000);
    inject(DestroyRef).onDestroy(() => {
      clearInterval(tick);
      clearInterval(refresh);
      this.notifications.extendingSession.set(null);
    });
    effect(() => {
      const id = this.produzi();
      if (!id || this.loading()) return;
      const session = this.sessions().find((s) => s.id === id && s.status === 'ACTIVE');
      if (session) this.extend(session);
      this.router.navigate([], { queryParams: { produzi: null }, queryParamsHandling: 'merge', replaceUrl: true });
    });
  }

  ngOnInit() {
    this.load(true);
  }

  protected minutesLeft(ms: number): string {
    return `${Math.max(1, Math.ceil(ms / 60_000))} min`;
  }

  protected extensionsLabel(s: ParkingSession): string {
    if (!s.extensionAllowed) return 'Nije dozvoljeno';
    return `${s.extensionCount} / ${s.maxExtensions ?? '∞'}`;
  }

  protected extend(s: ParkingSession) {
    this.extending.set(s);
    this.notifications.extendingSession.set(s.id); // obavestenje ne iskace preko dijaloga
  }

  protected closeExtend() {
    this.extending.set(null);
    this.notifications.extendingSession.set(null);
    this.load(false);
  }

  protected continuePayment(s: ParkingSession) {
    const url = s.lastPayment?.redirectUrl;
    if (url) window.location.href = url;
  }

  private async load(initial: boolean) {
    try {
      const [sessions, payments] = await Promise.all([this.api.currentSessions(), this.api.recentPayments(5)]);
      this.sessions.set(sessions);
      this.payments.set(payments);
      this.error.set(null);
    } catch (e) {
      if (initial) this.error.set(errorMessage(e));
    } finally {
      this.loading.set(false);
    }
  }
}
