import { Component, DestroyRef, inject, signal } from '@angular/core';
import { Router } from '@angular/router';
import { ParkingNotification } from '../../core/models';
import { NotificationsService } from '../../core/services/notifications.service';
import { shortDateTime, time } from '../format';

/** Zvono u zaglavlju: lista obavestenja o isteku, uz produzenje parkinga ako ga zona dozvoljava. */
@Component({
  selector: 'app-notification-bell',
  template: `
    <button
      type="button"
      class="bell-btn"
      [attr.aria-expanded]="open()"
      [attr.aria-label]="service.unread() ? 'Obaveštenja, nepročitanih: ' + service.unread() : 'Obaveštenja'"
      (click)="toggle()"
    >
      <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
        <path d="M6 16V11a6 6 0 0 1 12 0v5l1.5 2.5h-15zM10 21h4" />
      </svg>
      @if (service.unread()) {
        <span class="count mono">{{ service.unread() }}</span>
      }
    </button>

    @if (open()) {
      <section class="list" aria-label="Obaveštenja">
        <div class="hd"><span>Obaveštenja</span></div>
        @for (n of service.items(); track n.id) {
          <div class="item">
            <span class="title">{{ n.current ? 'Parking uskoro ističe' : 'Parking je isticao u ' + time(n.sessionEndsAt) }}</span>
            <span class="text">{{ n.message }}</span>
            <span class="foot">
              <span class="mono muted">{{ shortDateTime(n.sentAt) }}</span>
              @if (n.canExtend) {
                <button type="button" class="ib" (click)="extend(n)">Produži parking</button>
              }
            </span>
          </div>
        } @empty {
          <div class="empty">Još nema obaveštenja.</div>
        }
      </section>
    } @else if (service.toast(); as n) {
      <section class="toast" role="alert">
        <span class="title">Parking uskoro ističe</span>
        <span class="text">{{ n.message }}</span>
        <span class="toast-actions">
          @if (n.canExtend) {
            <button type="button" class="btn sm" (click)="extend(n)">Produži parking</button>
          }
          <button type="button" class="ib" (click)="service.markRead(n.id)">U redu</button>
        </span>
      </section>
    }
  `,
  styles: `
    :host {
      position: relative;
      display: block;
    }
    .bell-btn {
      width: 34px;
      height: 34px;
      border: 0;
      background: transparent;
      color: #ffffff;
      display: flex;
      align-items: center;
      justify-content: center;
      cursor: pointer;
      position: relative;
    }
    .count {
      position: absolute;
      top: 0;
      right: 0;
      min-width: 16px;
      height: 16px;
      padding: 0 4px;
      background: var(--warn-bg);
      color: var(--warn);
      font-size: 11px;
      font-weight: 600;
      line-height: 16px;
      text-align: center;
    }
    .list,
    .toast {
      position: absolute;
      right: 0;
      top: 44px;
      z-index: 10;
      width: min(360px, calc(100vw - 32px));
      background: var(--surface);
      border: 1px solid var(--navy);
      box-shadow: 0 10px 24px rgba(19, 90, 94, 0.12);
    }
    .list {
      max-height: 420px;
      overflow-y: auto;
    }
    .item,
    .toast {
      display: flex;
      flex-direction: column;
      gap: 4px;
      padding: 12px 16px;
    }
    .item + .item {
      border-top: 1px solid var(--line-soft);
    }
    .toast {
      border-color: var(--warn-line);
      background: var(--warn-bg);
      gap: 6px;
    }
    .title {
      font-size: 14px;
      font-weight: 600;
    }
    .text {
      font-size: 13px;
      line-height: 1.45;
      color: var(--text-2);
    }
    .foot {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      min-height: 34px;
      font-size: 12px;
    }
    .toast-actions {
      display: flex;
      gap: 8px;
      margin-top: 6px;
    }
    .btn.sm {
      height: 34px;
      padding: 0 14px;
      font-size: 13px;
    }
  `,
})
export class NotificationBell {
  protected readonly service = inject(NotificationsService);
  private readonly router = inject(Router);
  protected readonly open = signal(false);

  protected readonly time = time;
  protected readonly shortDateTime = shortDateTime;

  constructor() {
    this.service.start();
    inject(DestroyRef).onDestroy(() => this.service.stop());
  }

  protected toggle() {
    this.open.set(!this.open());
    if (this.open() && this.service.unread()) this.service.markRead();
  }

  protected extend(n: ParkingNotification) {
    this.open.set(false);
    this.service.markRead(n.id);
    this.router.navigate(['/pregled'], { queryParams: { produzi: n.sessionId } });
  }
}
