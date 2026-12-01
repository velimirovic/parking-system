import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject, Injectable, signal } from '@angular/core';
import { CanActivateFn, Router } from '@angular/router';
import { catchError, throwError } from 'rxjs';
import { LoginResponse } from './api';

const KEY = 'sep-bank-session';

interface StoredSession {
  token: string;
  fullName: string;
}

/**
 * Sesija prijavljenog klijenta. Token se čuva u sessionStorage (briše se zatvaranjem aplikacije/taba),
 * a banka ga poništava posle 15 min neaktivnosti.
 */
@Injectable({ providedIn: 'root' })
export class Session {
  readonly current = signal<StoredSession | null>(read());

  start(login: LoginResponse) {
    const value = { token: login.token, fullName: login.fullName };
    try {
      sessionStorage.setItem(KEY, JSON.stringify(value));
    } catch {
      /* privatni režim: sesija važi samo dok je stranica otvorena */
    }
    this.current.set(value);
  }

  clear() {
    try {
      sessionStorage.removeItem(KEY);
    } catch {
      /* nema čega da se obriše */
    }
    this.current.set(null);
  }
}

function read(): StoredSession | null {
  try {
    const raw = sessionStorage.getItem(KEY);
    return raw ? (JSON.parse(raw) as StoredSession) : null;
  } catch {
    return null;
  }
}

export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const session = inject(Session);
  const router = inject(Router);
  const token = session.current()?.token;
  const request = token ? req.clone({ setHeaders: { Authorization: `Bearer ${token}` } }) : req;
  return next(request).pipe(
    catchError((error: unknown) => {
      if (error instanceof HttpErrorResponse && error.status === 401 && !req.url.endsWith('/auth/login')) {
        // sesija je istekla ili je opozvana - nazad na prijavu
        session.clear();
        router.navigate(['/prijava'], { queryParams: { istekla: 1 } });
      }
      return throwError(() => error);
    }),
  );
};

export const authGuard: CanActivateFn = () => {
  const session = inject(Session);
  return session.current() ? true : inject(Router).createUrlTree(['/prijava']);
};
