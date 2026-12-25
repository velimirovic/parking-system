#!/usr/bin/env python3
"""
Provera specijalnih slucajeva na pokrenutom sistemu (docker compose up), bez pregledaca:

  1  promena iznosa             - nalog sa iznosom koji nije prikazana cena se odbija (PRICE_CHANGED)
  4  dvostruko placanje         - isti requestId vraca isti nalog; dva istovremena placanja istog QR koda -> jedno
  5  kasnjenje potvrde          - sesija se aktivira na osnovu potvrde PSP-a, ne redirect-a
  6  istovremeno produzenje     - dva paralelna zahteva za produzenje iste sesije -> jedan nalog, drugi 409
  7  istek tokom produzenja     - placanje odobreno posle isteka se ne primenjuje (refundacija, trag statusa)
  8  konkurentno placanje       - vise istovremenih placanja sa istog racuna ne prelazi raspolozivo stanje

Placanja idu IPS QR kodom kroz API mobilne aplikacije banke (kupac petar, za slucaj 8 jelena).
Slucaj 7 skracuje preostalo vreme sesije direktno u bazi parking sistema (docker exec), da se ne bi cekalo
na stvarni istek; --skip-late ga preskace.

Primer:
  py -3.13 scripts/special_cases_e2e.py
  py -3.13 scripts/special_cases_e2e.py --skip-late

Promenljive okruzenja: PARKING_URL (http://localhost:8081), PSP_URL, BANK_URL i one iz psp_merchant.py.
"""
import argparse
import json
import os
import random
import string
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from decimal import Decimal, ROUND_DOWN

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import psp_merchant  # noqa: E402  (potpisani pozivi merchant API-ja)

PARKING_URL = os.environ.get("PARKING_URL", "http://localhost:8081")
PSP_URL = os.environ.get("PSP_URL", "http://localhost:8082")
BANK_URL = os.environ.get("BANK_URL", "http://localhost:8083")
PARKING_DB_CONTAINER = os.environ.get("PARKING_DB_CONTAINER", "sep-parking-db-1")


def http(method, url, payload=None, token=None):
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    headers = {"Content-Type": "application/json"} if payload is not None else {}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as error:
        raw = error.read()
        try:
            return error.code, json.loads(raw or b"null")
        except json.JSONDecodeError:
            return error.code, raw.decode("utf-8", "replace")


def step(title, ok, detail=""):
    print(f"[{'OK' if ok else 'GRESKA'}] {title}" + (f" - {detail}" if detail else ""))
    if not ok:
        sys.exit(1)


def section(title):
    print(f"\n=== {title}")


def parallel(fns):
    """Pokrece funkcije istovremeno (barijera), vraca rezultate redom."""
    barrier = threading.Barrier(len(fns))

    def run(fn):
        barrier.wait()
        return fn()

    with ThreadPoolExecutor(len(fns)) as pool:
        return list(pool.map(run, fns))


# ---------------------------------------------------------------- placanje IPS QR kodom

class Bank:
    def __init__(self, user, password):
        code, login = http("POST", f"{BANK_URL}/mobile/auth/login", {"username": user, "password": password})
        step(f"Banka: prijava u mobilnu aplikaciju ({user})", code == 200, str(login)[:80] if code != 200 else "")
        self.token = login["token"]

    def available(self):
        _, me = http("GET", f"{BANK_URL}/mobile/me", token=self.token)
        account = me["accounts"][0]
        return Decimal(str(account["available"])), Decimal(str(account["reserved"]))

    def pay(self, payload):
        return http("POST", f"{BANK_URL}/mobile/ips/pay", {"payload": payload}, self.token)


def qr_payload(checkout_url):
    """Checkout PSP-a -> izbor QR -> stranica banke -> sadrzaj QR koda."""
    psp_id = checkout_url.rstrip("/").rsplit("/", 1)[-1]
    code, selected = http("POST", f"{PSP_URL}/checkout/{psp_id}/method", {"code": "QR"})
    step("PSP checkout: izbor IPS QR", code == 200, str(selected)[:120] if code != 200 else "")
    payment_id = selected["redirectUrl"].rsplit("/", 1)[-1]
    code, view = http("GET", f"{BANK_URL}/payments/{payment_id}/ips")
    step("Banka: QR kod", code == 200 and view.get("payload"), f"{view.get('amountRsd')} RSD")
    return view["payload"]


# ---------------------------------------------------------------- parking sistem

class Parking:
    def __init__(self, email, password):
        code, auth = http("POST", f"{PARKING_URL}/auth/login", {"email": email, "password": password})
        step(f"Parking: prijava ({email})", code == 200, "" if code == 200 else str(auth)[:120])
        self.token = auth["accessToken"]

    def call(self, method, path, payload=None):
        return http(method, PARKING_URL + path, payload, self.token)

    def wait_order(self, order_id, done, timeout=90):
        last = None
        for _ in range(timeout):
            _, last = self.call("POST", f"/sessions/orders/{order_id}/sync")
            if isinstance(last, dict) and done(last):
                return last
            time.sleep(1)
        return last


def new_plate():
    return f"NS {random.randint(100, 9999)}-{random.choice(string.ascii_uppercase)}{random.choice(string.ascii_uppercase)}"


def psql(sql):
    return subprocess.run(["docker", "exec", PARKING_DB_CONTAINER, "psql", "-U", "sep", "-d", "parking_db", "-tAc", sql],
                          capture_output=True, text=True, check=True).stdout.strip()


def main():
    parser = argparse.ArgumentParser(description="Provera specijalnih slucajeva")
    parser.add_argument("--email", default="marija.kovacevic@maluvufy.rs")
    parser.add_argument("--password", default="Parking-2026!")
    parser.add_argument("--skip-late", action="store_true", help="preskoci slucaj 7 (menja kraj sesije u bazi)")
    args = parser.parse_args()

    parking = Parking(args.email, args.password)
    petar = Bank("petar", "Kupac-2026!")

    code, zones = parking.call("GET", "/zones")
    zone = next((z for z in zones if z["extensionAllowed"] and z["chargingNow"] and z["active"]
                 and (z["maxExtensions"] is None or z["maxExtensions"] >= 2)), None)
    step("Zona koja se naplaćuje sada i dozvoljava produženje", zone is not None,
         zone and f"{zone['code']} {zone['name']}")
    code, vehicle = parking.call("POST", "/vehicles", {"plate": new_plate(), "brand": "Test", "model": "E2E"})
    step("Novo vozilo za test", code in (200, 201), vehicle.get("plate") if isinstance(vehicle, dict) else vehicle)

    duration = max(zone["minDurationMinutes"], 30)
    code, quote = parking.call("POST", "/sessions/quote",
                               {"zoneId": zone["id"], "vehicleId": vehicle["id"], "durationMinutes": duration})
    step("Obračun cene", code == 200 and quote["valid"], f"{quote.get('amount')} {quote.get('currency')}")

    # ---------------------------------------------------------- 1. promena iznosa
    section("1. Promena iznosa")
    request = {"zoneId": zone["id"], "vehicleId": vehicle["id"], "durationMinutes": duration,
               "expectedAmount": str(Decimal(str(quote["amount"])) - Decimal("1")), "requestId": str(uuid.uuid4())}
    code, problem = parking.call("POST", "/sessions", request)
    step("Nalog sa iznosom drugačijim od obračuna se ne kreira", code == 409 and problem.get("code") == "PRICE_CHANGED",
         problem.get("detail", "") if isinstance(problem, dict) else problem)

    # ---------------------------------------------------------- 4. dvostruki klik
    section("4. Dvostruko plaćanje")
    request = {**request, "expectedAmount": str(quote["amount"]), "requestId": str(uuid.uuid4())}
    a, b = parallel([lambda: parking.call("POST", "/sessions", request)] * 2)
    step("Dva istovremena zahteva sa istim requestId -> isti nalog",
         a[0] == b[0] == 201 and a[1]["merchantOrderId"] == b[1]["merchantOrderId"], a[1]["merchantOrderId"])
    order = a[1]
    payload = qr_payload(order["redirectUrl"])
    r1, r2 = parallel([lambda: petar.pay(payload)] * 2)
    statuses = sorted([r1[0], r2[0]])
    used = [r for r in (r1, r2) if r[0] == 409]
    step("Dva istovremena plaćanja istog QR koda -> jedno plaćanje",
         statuses == [200, 409] and used[0][1].get("code") == "ATTEMPT_USED",
         f"HTTP {statuses}")

    # ---------------------------------------------------------- 5. potvrda bez redirect-a
    section("5. Potvrda plaćanja bez povratka korisnika")
    result = parking.wait_order(order["merchantOrderId"], lambda o: o["session"]["status"] == "ACTIVE")
    step("Sesija aktivirana na osnovu potvrde PSP-a (webhook / provera statusa)",
         result and result["session"]["status"] == "ACTIVE",
         f"do {result['session']['endsAt'] if result else '-'}")
    session = result["session"]
    session_id = session["id"]
    ends_before = session["endsAt"]

    # ---------------------------------------------------------- 6. istovremeno produzenje
    section("6. Istovremeno produženje")
    ext = zone["durationStepMinutes"] * 2
    code, eq = parking.call("POST", f"/sessions/{session_id}/extensions/quote", {"durationMinutes": ext})
    step("Obračun produženja", code == 200 and eq["valid"],
         f"+{ext} min = {eq.get('amount')} {eq.get('currency')}, novi kraj {eq.get('newEndsAt')}")
    req_a = {"durationMinutes": ext, "expectedAmount": str(eq["amount"]), "requestId": str(uuid.uuid4())}
    req_b = {**req_a, "requestId": str(uuid.uuid4())}
    ra, rb = parallel([lambda: parking.call("POST", f"/sessions/{session_id}/extensions", req_a),
                       lambda: parking.call("POST", f"/sessions/{session_id}/extensions", req_b)])
    winner, loser = (ra, rb) if ra[0] == 201 else (rb, ra)
    win_req = req_a if winner is ra else req_b
    step("Dva paralelna produženja -> jedan nalog, drugi 409 EXTENSION_IN_PROGRESS",
         winner[0] == 201 and loser[0] == 409 and loser[1].get("code") == "EXTENSION_IN_PROGRESS",
         f"HTTP {ra[0]} / {rb[0]}")
    code, again = parking.call("POST", f"/sessions/{session_id}/extensions", win_req)
    step("Ponovljen zahtev (isti requestId) vraća isti nalog",
         code == 201 and again["merchantOrderId"] == winner[1]["merchantOrderId"], again.get("merchantOrderId"))
    _, current = parking.call("GET", f"/sessions/{session_id}")
    step("Dok plaćanje traje, kraj sesije je nepromenjen", current["endsAt"] == ends_before, current["endsAt"])

    payload = qr_payload(winner[1]["redirectUrl"])
    code, paid = petar.pay(payload)
    step("Plaćanje produženja", code == 200 and paid.get("status") == "APPROVED", paid.get("globalTransactionId"))
    result = parking.wait_order(winner[1]["merchantOrderId"], lambda o: o["paymentStatus"] == "SUCCESS"
                                and o["session"]["extensionCount"] == 1)
    expected_end = datetime.fromisoformat(ends_before.replace("Z", "+00:00")).timestamp() + ext * 60
    got_end = datetime.fromisoformat(result["session"]["endsAt"].replace("Z", "+00:00")).timestamp()
    step("Sesija produžena bez rupe (novi kraj = stari kraj + kupljeno)", abs(got_end - expected_end) < 1,
         result["session"]["endsAt"])
    _, detail = parking.call("GET", f"/sessions/{session_id}")
    events = [e["event"] for e in detail["statusLog"]]
    step("Trag statusa", "EXTENSION_REQUESTED" in events and "SESSION_EXTENDED" in events, " → ".join(events))

    # ---------------------------------------------------------- 7. istek tokom placanja produzenja
    if args.skip_late:
        print("\n(slučaj 7 preskočen)")
    else:
        section("7. Istek parkinga tokom plaćanja produženja")
        psql(f"update parking_session set ends_at = now() + interval '25 seconds' where id = '{session_id}'")
        _, s = parking.call("GET", f"/sessions/{session_id}")
        print(f"      (test: kraj sesije pomeren na {s['endsAt']})")
        code, eq = parking.call("POST", f"/sessions/{session_id}/extensions/quote", {"durationMinutes": ext})
        step("Upozorenje pri produženju neposredno pre isteka", code == 200 and eq["valid"] and eq["warning"],
             eq.get("warning"))
        code, late = parking.call("POST", f"/sessions/{session_id}/extensions",
                                  {"durationMinutes": ext, "expectedAmount": str(eq["amount"]),
                                   "requestId": str(uuid.uuid4())})
        step("Produženje započeto pre isteka", code == 201, late.get("merchantOrderId"))
        payload = qr_payload(late["redirectUrl"])
        print("      čekamo istek sesije (posao isteka radi na 30 s)…")
        for _ in range(90):
            _, s = parking.call("GET", f"/sessions/{session_id}")
            if s["status"] == "EXPIRED":
                break
            time.sleep(1)
        step("Sesija istekla dok plaćanje produženja nije završeno", s["status"] == "EXPIRED", s["closedAt"])
        code, paid = petar.pay(payload)
        step("Kupac plaća posle isteka (banka odobrava)", code == 200 and paid.get("status") == "APPROVED",
             paid.get("globalTransactionId"))
        result = parking.wait_order(late["merchantOrderId"], lambda o: o["paymentStatus"] == "SUCCESS")
        step("Produženje se ne primenjuje, uplata se vraća (refundacija)",
             result["refundStatus"] in ("REQUIRED", "REFUNDED") and result["session"]["status"] == "EXPIRED",
             result.get("refundReason"))
        _, detail = parking.call("GET", f"/sessions/{session_id}")
        events = [e["event"] for e in detail["statusLog"]]
        step("Trag statusa sadrži istek i odbijeno produženje",
             "SESSION_EXPIRED" in events and "EXTENSION_REJECTED_LATE" in events, " → ".join(events[-4:]))

    # ---------------------------------------------------------- 8. konkurentno placanje sa istog racuna
    section("8. Konkurentno plaćanje sa istog računa")
    jelena = Bank("jelena", "Kupac-2026!")
    available, reserved = jelena.available()
    print(f"      raspoloživo {available} RSD, rezervisano {reserved} RSD")
    if available < Decimal("10"):
        print("      jelena nema dovoljno sredstava za test - preskočeno")
    else:
        # 6 plaćanja po 40 % raspoloživog: tačno 2 moraju proći, ostala odbijena (51)
        amount = (available * Decimal("0.4")).quantize(Decimal("0.01"), rounding=ROUND_DOWN)
        payloads = []
        for _ in range(6):
            order_id = "LOAD-" + datetime.now().strftime("%H%M%S") + "-" + uuid.uuid4().hex[:6].upper()
            code, t = psp_merchant.call("POST", "/transactions", {
                "merchant_order_id": order_id,
                "merchant_timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
                "amount": str(amount), "currency": "RSD", "description": "Test konkurentnog plaćanja"})
            payloads.append(qr_payload(t["redirect_url"]))
        results = parallel([(lambda p=p: jelena.pay(p)) for p in payloads])
        approved = [r for r in results if r[0] == 200 and r[1].get("status") == "APPROVED"]
        declined = [r for r in results if r[0] == 200 and r[1].get("responseCode") == "51"]
        after_available, after_reserved = jelena.available()
        step("6 istovremenih plaćanja po " + str(amount) + " RSD -> odobrena tačno 2",
             len(approved) == 2 and len(declined) == 4, f"odobreno {len(approved)}, odbijeno (51) {len(declined)}")
        step("Stanje nije otišlo u minus i rezervisano je tačno koliko je odobreno",
             after_available >= 0 and after_reserved - reserved == amount * len(approved),
             f"raspoloživo {after_available}, rezervisano +{after_reserved - reserved}")

    print("\nSve provere su prošle.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
