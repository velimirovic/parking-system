#!/usr/bin/env python3
"""
Provera celog toka placanja IPS QR kodom (bez pregledaca i telefona):

  klijent PSP-a -> PSP (izbor metode QR) -> qr-plugin -> banka (QR kod) -> mobilna aplikacija (API) -> placanje
  -> banka obavestava qr-plugin -> PSP Core -> status transakcije SUCCESS

Usput proverava i specijalne slucajeve: neispravan QR kod, izmenjen iznos u kodu i drugo placanje istog koda.

Primer:
  python scripts/qr_payment_e2e.py --amount 12.50 --currency EUR
  python scripts/qr_payment_e2e.py --user jelena          # nedovoljno sredstava -> FAILED

Promenljive okruzenja: PSP_URL (http://localhost:8082), BANK_URL (http://localhost:8083) i one iz psp_merchant.py.
"""
import argparse
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import psp_merchant  # noqa: E402  (potpisani pozivi merchant API-ja)

PSP_URL = os.environ.get("PSP_URL", "http://localhost:8082")
BANK_URL = os.environ.get("BANK_URL", "http://localhost:8083")


def http(method: str, url: str, payload=None, token: str | None = None):
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    headers = {"Content-Type": "application/json"} if payload is not None else {}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as error:
        raw = error.read()
        try:
            return error.code, json.loads(raw or b"null")
        except json.JSONDecodeError:
            return error.code, raw.decode("utf-8", "replace")


def step(title: str, ok: bool, detail=""):
    print(f"[{'OK' if ok else 'GRESKA'}] {title}" + (f" - {detail}" if detail else ""))
    if not ok:
        sys.exit(1)


def main() -> int:
    parser = argparse.ArgumentParser(description="Provera toka placanja IPS QR kodom")
    parser.add_argument("--amount", default="12.50")
    parser.add_argument("--currency", default="EUR")
    parser.add_argument("--user", default="petar", help="kupac u banci (petar, jelena, milos)")
    parser.add_argument("--password", default="Kupac-2026!")
    args = parser.parse_args()

    # 1. klijent PSP-a inicijalizuje transakciju
    order_id = "PRK-" + datetime.now().strftime("%Y%m%d") + "-" + secrets.token_hex(3).upper()
    code, tx = psp_merchant.call("POST", "/transactions", {
        "merchant_order_id": order_id,
        "merchant_timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
        "amount": args.amount,
        "currency": args.currency,
        "description": "Parking · IPS QR test",
    })
    step("PSP: inicijalizacija transakcije", code in (200, 201), f"{order_id}, {args.amount} {args.currency}")
    psp_id = tx["psp_transaction_id"]

    # 2. kupac na checkout-u bira IPS QR
    code, selected = http("POST", f"{PSP_URL}/checkout/{psp_id}/method", {"code": "QR"})
    step("PSP checkout: izbor metode QR", code == 200, json.dumps(selected, ensure_ascii=False))
    redirect = selected["redirectUrl"]
    step("Preusmerenje na stranicu banke sa QR kodom", "/ips/PAY-" in redirect, redirect)
    payment_id = redirect.rsplit("/", 1)[-1]

    # dupli klik na checkout-u vraca isti QR kod
    code, again = http("POST", f"{PSP_URL}/checkout/{psp_id}/method", {"code": "QR"})
    step("Dupli izbor metode vraca isti QR kod", code == 200 and again["redirectUrl"] == redirect)

    # 3. stranica banke
    code, view = http("GET", f"{BANK_URL}/payments/{payment_id}/ips")
    step("Banka: QR kod", code == 200 and view["payload"] and view["qrImage"].startswith("data:image/svg+xml"),
         f"{view.get('amountRsd')} RSD (kurs {view.get('exchangeRate')})")
    payload = view["payload"]
    print("      " + payload)

    # 4. mobilna aplikacija
    code, login = http("POST", f"{BANK_URL}/mobile/auth/login", {"username": args.user, "password": args.password})
    step("Mobilna aplikacija: prijava", code == 200, login.get("fullName", login) if isinstance(login, dict) else login)
    token = login["token"]

    code, _ = http("GET", f"{BANK_URL}/mobile/me")
    step("Bez tokena nema pristupa", code == 401)

    code, problem = http("POST", f"{BANK_URL}/mobile/ips/preview", {"payload": "K:PR|V:01|C:1|R:123"}, token)
    step("Neispravan QR kod se odbija (validator)", code == 400 and problem.get("code") == "INVALID_QR",
         "; ".join(problem.get("errors", []))[:120])

    amount_field = next(f for f in payload.split("|") if f.startswith("I:"))
    tampered = payload.replace(amount_field, "I:RSD1,00")
    code, problem = http("POST", f"{BANK_URL}/mobile/ips/pay", {"payload": tampered}, token)
    step("Izmenjen iznos u QR kodu se odbija", code == 409 and problem.get("code") == "QR_MISMATCH")

    code, preview = http("POST", f"{BANK_URL}/mobile/ips/preview", {"payload": payload}, token)
    step("Pregled pre placanja", code == 200, f"{preview.get('recipientName')}, {preview.get('amountRsd')} RSD")

    code, result = http("POST", f"{BANK_URL}/mobile/ips/pay", {"payload": payload}, token)
    step("Placanje iz mobilne aplikacije", code == 200, f"{result.get('status')} {result.get('responseCode')} "
         f"{result.get('globalTransactionId')}")
    expected = "SUCCESS" if result["status"] == "APPROVED" else "FAILED"

    code, problem = http("POST", f"{BANK_URL}/mobile/ips/pay", {"payload": payload}, token)
    step("Drugo placanje istog koda se odbija", code == 409 and problem.get("code") == "ATTEMPT_USED")

    # 5. banka -> qr-plugin -> PSP Core: konacan status
    status = None
    for _ in range(30):
        code, current = psp_merchant.call("GET", f"/transactions/{order_id}")
        status = current.get("status")
        if status not in ("INIT", "PENDING"):
            break
        time.sleep(1)
    step("PSP: konacan status transakcije", status == expected,
         f"{status}, metoda {current.get('payment_method')}, GTX {current.get('global_transaction_id')}")

    code, page = http("GET", f"{BANK_URL}/payments/{payment_id}/ips")
    step("Stranica banke vise ne prikazuje QR kod i vraca kupca na PSP",
         code == 200 and page["payload"] is None and page["resultUrl"], page.get("status"))

    http("POST", f"{BANK_URL}/mobile/auth/logout", {}, token)
    code, _ = http("GET", f"{BANK_URL}/mobile/me", token=token)
    step("Odjava ponistava token", code == 401)
    print("\nSve provere su prosle.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
