import { AfterViewInit, Component, ElementRef, inject, OnDestroy, signal, viewChild } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import jsQR from 'jsqr';
import { MobileApi, Problem, problemOf } from '../core/api';
import { PaymentFlow } from '../core/payment-flow';

/** Najveća širina kadra koji se dekodira - dovoljno za QR kod, a brzo i na slabijem telefonu. */
const FRAME_WIDTH = 640;
const IMAGE_WIDTH = 1600;

/**
 * M03 - IPS "Skeniraj i plati". QR kod se čita kamerom telefona (jsQR nad kadrovima videa), sa slike
 * (npr. snimak ekrana) ili ručnim unosom teksta koda. Pročitan kod banka proverava po NBS standardu
 * pre nego što se prikaže ekran za potvrdu.
 */
@Component({
  selector: 'app-scan',
  imports: [RouterLink],
  template: `
    <div class="screen">
      <header class="bar">
        <a class="back" routerLink="/" aria-label="Nazad">‹ Nazad</a>
        <h1>Skeniraj i plati</h1>
      </header>
      <main class="body">
        <div class="viewport" [class.off]="camera() !== 'on'">
          <video #video playsinline muted aria-label="Prikaz kamere"></video>
          @if (camera() === 'on') {
            <span class="frame" aria-hidden="true"></span>
          } @else {
            <p class="cam-msg">{{ cameraMessage() }}</p>
          }
        </div>
        <p class="muted hint">
          @if (busy()) {
            Proveravamo QR kod…
          } @else if (camera() === 'on') {
            Usmerite kameru na IPS QR kod na stranici prodavca.
          } @else {
            Učitajte sliku QR koda ili unesite njegov tekst.
          }
        </p>

        @if (error(); as e) {
          <div class="alert err" role="alert">
            {{ e.detail }}
            @if (e.errors?.length) {
              <ul>
                @for (msg of e.errors; track msg) {
                  <li>{{ msg }}</li>
                }
              </ul>
            }
          </div>
          @if (camera() === 'on') {
            <button type="button" class="btn ghost" (click)="resume()">Skeniraj ponovo</button>
          }
        }

        <label class="btn ghost file">
          <input type="file" accept="image/*" (change)="onFile($event)" [disabled]="busy()" />
          Učitaj sliku QR koda
        </label>

        <details class="manual" [open]="camera() === 'unavailable'">
          <summary>Unesi tekst QR koda</summary>
          <textarea class="in mono" rows="4" placeholder="K:PR|V:01|C:1|R:…" [value]="manual()"
                    (input)="manual.set($any($event.target).value)" [disabled]="busy()"></textarea>
          <button type="button" class="btn" [disabled]="busy() || !manual().trim()" (click)="check(manual())">Proveri kod</button>
        </details>
      </main>
    </div>
  `,
  styles: `
    .viewport { position: relative; aspect-ratio: 1; background: #000; overflow: hidden; display: flex; align-items: center; justify-content: center; }
    .viewport.off { background: var(--surface-alt); border: 1px dashed var(--line); }
    .viewport.off video { display: none; }
    video { width: 100%; height: 100%; object-fit: cover; }
    .frame { position: absolute; inset: 18%; border: 3px solid #fff; box-shadow: 0 0 0 999px rgb(0 0 0 / 35%); }
    .cam-msg { margin: 0; padding: 24px; text-align: center; color: var(--text-2); line-height: 1.5; }
    .hint { margin: 0; text-align: center; }
    .file { position: relative; }
    .file input { position: absolute; inset: 0; opacity: 0; cursor: pointer; }
    .manual summary { cursor: pointer; color: var(--text-2); font-size: 14px; padding: 4px 0; }
    .manual textarea { height: auto; padding: 12px; font-size: 13px; margin: 10px 0; resize: vertical; }
  `,
})
export class Scan implements AfterViewInit, OnDestroy {
  private readonly api = inject(MobileApi);
  private readonly flow = inject(PaymentFlow);
  private readonly router = inject(Router);
  private readonly video = viewChild.required<ElementRef<HTMLVideoElement>>('video');

  protected readonly camera = signal<'starting' | 'on' | 'unavailable'>('starting');
  protected readonly cameraMessage = signal('Pokrećemo kameru…');
  protected readonly busy = signal(false);
  protected readonly error = signal<Problem | null>(null);
  protected readonly manual = signal('');

  private stream: MediaStream | null = null;
  private frame = 0;
  private paused = false;
  private destroyed = false;
  private readonly canvas = document.createElement('canvas');

  async ngAfterViewInit() {
    await this.startCamera();
  }

  ngOnDestroy() {
    this.destroyed = true;
    this.stopCamera();
  }

  private async startCamera() {
    if (!window.isSecureContext || !navigator.mediaDevices?.getUserMedia) {
      this.unavailable('Kamera je dostupna samo preko HTTPS veze (npm run start:lan) ili na localhost-u.');
      return;
    }
    try {
      this.stream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: 'environment' } },
        audio: false,
      });
      if (this.destroyed) {
        this.stopCamera();
        return;
      }
      const video = this.video().nativeElement;
      video.srcObject = this.stream;
      await video.play();
      this.camera.set('on');
      this.frame = requestAnimationFrame(this.tick);
    } catch (e) {
      const name = e instanceof DOMException ? e.name : '';
      this.unavailable(
        name === 'NotAllowedError'
          ? 'Pristup kameri nije dozvoljen. Dozvolite kameru u podešavanjima pregledača.'
          : name === 'NotFoundError'
            ? 'Uređaj nema kameru.'
            : 'Kamera nije dostupna.',
      );
    }
  }

  private unavailable(message: string) {
    this.camera.set('unavailable');
    this.cameraMessage.set(message);
  }

  private stopCamera() {
    cancelAnimationFrame(this.frame);
    this.stream?.getTracks().forEach((t) => t.stop());
    this.stream = null;
  }

  /** Čita jedan kadar videa; posle pročitanog koda skeniranje se pauzira dok banka ne odgovori. */
  private readonly tick = () => {
    if (this.destroyed || this.paused) return;
    const video = this.video().nativeElement;
    if (video.readyState >= HTMLMediaElement.HAVE_ENOUGH_DATA && video.videoWidth > 0) {
      const text = this.decode(video, video.videoWidth, video.videoHeight, FRAME_WIDTH, false);
      if (text) {
        this.check(text);
        return;
      }
    }
    this.frame = requestAnimationFrame(this.tick);
  };

  protected async onFile(event: Event) {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (!file) return;
    try {
      const bitmap = await createImageBitmap(file);
      const text = this.decode(bitmap, bitmap.width, bitmap.height, IMAGE_WIDTH, true);
      bitmap.close();
      if (text) this.check(text);
      else this.error.set({ status: 0, detail: 'Na slici nije pronađen QR kod.' });
    } catch {
      this.error.set({ status: 0, detail: 'Sliku nije moguće pročitati.' });
    }
  }

  private decode(source: CanvasImageSource, width: number, height: number, maxWidth: number, both: boolean) {
    const scale = Math.min(1, maxWidth / width);
    const w = Math.round(width * scale);
    const h = Math.round(height * scale);
    this.canvas.width = w;
    this.canvas.height = h;
    const ctx = this.canvas.getContext('2d', { willReadFrequently: true });
    if (!ctx) return null;
    ctx.drawImage(source, 0, 0, w, h);
    const image = ctx.getImageData(0, 0, w, h);
    const code = jsQR(image.data, w, h, { inversionAttempts: both ? 'attemptBoth' : 'dontInvert' });
    return code?.data ? code.data : null;
  }

  /** Banka proverava kod (NBS IPS pravila, nalog prodavca, iznos) pre ekrana za potvrdu. */
  protected async check(payload: string) {
    if (this.busy()) return;
    this.paused = true;
    this.busy.set(true);
    this.error.set(null);
    navigator.vibrate?.(60);
    try {
      const preview = await this.api.preview(payload.trim());
      this.flow.scanned(payload.trim(), preview);
      await this.router.navigate(['/potvrda']);
    } catch (e) {
      this.error.set(problemOf(e));
    } finally {
      this.busy.set(false);
    }
  }

  protected resume() {
    this.error.set(null);
    this.paused = false;
    if (this.camera() === 'on') this.frame = requestAnimationFrame(this.tick);
  }
}
