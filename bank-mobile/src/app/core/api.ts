import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { inject, Injectable } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { environment } from '../../environments/environment';

export interface LoginResponse {
  token: string;
  fullName: string;
  username: string;
  idleMinutes: number;
}

export interface Account {
  accountNumber: string;
  currency: string;
  balance: number;
  reserved: number;
  available: number;
}

export interface Profile {
  fullName: string;
  username: string;
  accounts: Account[];
}

export interface Transaction {
  globalTransactionId: string;
  type: 'CARD' | 'QR' | 'REFUND';
  status: 'RESERVED' | 'DECLINED' | 'REFUNDED';
  responseCode: string;
  payeeName: string;
  amount: number;
  currency: string;
  debitAmount: number | null;
  debitCurrency: string | null;
  cardLast4: string | null;
  createdAt: string;
}

/** Šta piše u skeniranom IPS QR kodu i na koji nalog prodavca se odnosi. */
export interface IpsPreview {
  recipientName: string;
  recipientAccount: string;
  amountRsd: number;
  paymentCode: string;
  purpose: string | null;
  reference: string | null;
  originalAmount: number;
  originalCurrency: string;
  exchangeRate: number;
  expiresAt: string;
  serverTime: string;
}

export interface IpsResult {
  status: 'APPROVED' | 'DECLINED';
  responseCode: string;
  message: string;
  globalTransactionId: string;
  amountRsd: number;
  recipientName: string;
  payerAccount: string;
}

export interface Problem {
  status: number;
  detail: string;
  code?: string;
  errors?: string[];
}

/** API banke za mobilnu aplikaciju (/mobile/**). Token dodaje authInterceptor. */
@Injectable({ providedIn: 'root' })
export class MobileApi {
  private readonly http = inject(HttpClient);
  private readonly api = `${environment.apiUrl}/mobile`;

  login(username: string, password: string) {
    return firstValueFrom(this.http.post<LoginResponse>(`${this.api}/auth/login`, { username, password }));
  }

  logout() {
    return firstValueFrom(this.http.post<void>(`${this.api}/auth/logout`, {}));
  }

  me() {
    return firstValueFrom(this.http.get<Profile>(`${this.api}/me`));
  }

  transactions() {
    return firstValueFrom(this.http.get<Transaction[]>(`${this.api}/transactions`));
  }

  preview(payload: string) {
    return firstValueFrom(this.http.post<IpsPreview>(`${this.api}/ips/preview`, { payload }));
  }

  pay(payload: string, accountNumber: string | null) {
    return firstValueFrom(this.http.post<IpsResult>(`${this.api}/ips/pay`, { payload, accountNumber }));
  }
}

export function problemOf(error: unknown): Problem {
  if (error instanceof HttpErrorResponse) {
    if (error.error && typeof error.error === 'object' && 'detail' in error.error) {
      return { ...(error.error as Problem), status: error.status };
    }
    if (error.status === 0 || error.status >= 502) {
      return { status: error.status, detail: 'Banka trenutno nije dostupna. Proverite vezu i pokušajte ponovo.' };
    }
  }
  return { status: 0, detail: 'Došlo je do greške. Pokušajte ponovo.' };
}

const moneyFormat = new Intl.NumberFormat('sr-Latn-RS', { minimumFractionDigits: 2, maximumFractionDigits: 2 });

export function money(value: number): string {
  return moneyFormat.format(value);
}
