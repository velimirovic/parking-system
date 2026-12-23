import { computed, inject, Injectable, signal } from '@angular/core';
import { ParkingNotification } from '../models';
import { AuthService } from './auth.service';
import { ParkingApi } from './parking-api.service';

const POLL_EVERY_MS = 15_000;

type BrowserPermission = NotificationPermission | 'unsupported';

/**
 * Obavestenja o isteku parkinga. Server ih zakazuje i salje u izabrano vreme; aplikacija ih preuzima
 * periodicno i novo obavestenje prikazuje u zaglavlju, a uz dozvolu korisnika i kao obavestenje pregledaca.
 */
@Injectable({ providedIn: 'root' })
export class NotificationsService {
  private readonly api = inject(ParkingApi);
  private readonly auth = inject(AuthService);

  readonly items = signal<ParkingNotification[]>([]);
  readonly unread = signal(0);
  /** Obavestenje koje je upravo stiglo i jos vazi (iskace ispod zaglavlja). */
  private readonly toastId = signal<string | null>(null);
  /** Sesija koju korisnik upravo produzava - za nju obavestenje ne iskace preko obracuna. */
  readonly extendingSession = signal<string | null>(null);
  readonly toast = computed(() => {
    const n = this.items().find((i) => i.id === this.toastId());
    return n && n.current && !n.read && n.sessionId !== this.extendingSession() ? n : null;
  });
  readonly browserPermission = signal<BrowserPermission>(
    typeof Notification === 'undefined' ? 'unsupported' : Notification.permission,
  );

  private timer: ReturnType<typeof setInterval> | null = null;
  private known: Set<string> | null = null;

  start() {
    if (this.timer) return;
    this.refresh();
    this.timer = setInterval(() => this.refresh(), POLL_EVERY_MS);
  }

  /** Pri odjavi: sledeci korisnik u istom tabu ne sme videti tudja obavestenja. */
  stop() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    this.known = null;
    this.toastId.set(null);
    this.items.set([]);
    this.unread.set(0);
  }

  async refresh() {
    if (!this.auth.isLoggedIn()) return;
    try {
      const res = await this.api.notifications();
      if (!this.timer) return; // odjava dok je zahtev bio u toku
      const known = this.known;
      // pri prvom ucitavanju iskace samo neprocitano obavestenje koje jos vazi
      const fresh = res.items.find((n) => !n.read && n.current && !known?.has(n.id));
      this.items.set(res.items);
      this.unread.set(res.unread);
      this.known = new Set(res.items.map((n) => n.id));
      if (fresh) {
        this.toastId.set(fresh.id);
        if (known) this.showInBrowser(fresh);
      }
    } catch {
      // nedostupan server: sledeca provera pokusava ponovo
    }
  }

  async markRead(id?: string) {
    this.items.update((list) => list.map((n) => (!id || n.id === id ? { ...n, read: true } : n)));
    this.unread.set(this.items().filter((n) => !n.read).length);
    try {
      await this.api.markNotificationsRead(id);
    } catch {
      this.refresh();
    }
  }

  async enableBrowser() {
    if (typeof Notification === 'undefined') return;
    this.browserPermission.set(await Notification.requestPermission());
  }

  private showInBrowser(n: ParkingNotification) {
    if (this.browserPermission() !== 'granted' || !document.hidden) return;
    try {
      const shown = new Notification('Parking uskoro ističe', { body: n.message, tag: n.id });
      shown.onclick = () => window.focus();
    } catch {
      // neki mobilni pregledaci dozvoljavaju obavestenja samo iz service worker-a
    }
  }
}
