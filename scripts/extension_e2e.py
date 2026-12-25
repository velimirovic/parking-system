#!/usr/bin/env python3
"""
Provera produzenja parking sesije, obavestenja o isteku i refundacije na pokrenutom sistemu:

  parking API -> PSP -> card/qr plugin -> banka -> plugin -> PSP -> webhook -> parking

Pokriva i specijalne slucajeve: paralelni zahtevi za produzenje, istek sesije dok traje placanje
(potvrda kasni / placeno prekasno), odbijena kartica i nedostupna banka tokom refundacije.

Primer (potrebni su Docker i pokrenut sistem; skripta na kratko zaustavlja parking-service i bank-service):
  python scripts/extension_e2e.py

Vreme isteka se u bazi parkinga pomera direktno (docker compose exec parking-db psql), da se ne bi cekao pravi
istek. Promenljive okruzenja: PARKING_URL (http://localhost:8081), COMPOSE_PROJECT_NAME i one iz ostalih skripti.
"""
import os
import secrets
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from qr_payment_e2e import BANK_URL, PSP_URL, http, step  # noqa: E402

PARKING_URL = os.environ.get("PARKING_URL", "http://localhost:8081")
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PASSWORD = "Parking-2026!"
CARD_OK = {"pan": "4111 1111 1111 1111", "expiry": "12/29", "securityCode": "123", "cardHolderName": "PETAR PETROVIC"}
CARD_WRONG_CVV = {**CARD_OK, "securityCode": "999"}


def compose(*args: str) -> str:
    result = subprocess.run(["docker", "compose", *args], cwd=REPO, capture_output=True, text=True, encoding="utf-8")
    if result.returncode != 0:
        raise RuntimeError(result.stderr)
    return result.stdout.strip()


def sql(query: str) -> str:
    return compose("exec", "-T", "parking-db", "psql", "-U", "sep", "-d", "parking_db", "-qAt", "-c", query)


def wait_for(read, accept, seconds=60, every=0.5):
    end = time.time() + seconds
    value = read()
    while not accept(value) and time.time() < end:
        time.sleep(every)
        value = read()
    return value


def when(iso: str) -> datetime:
    return datetime.fromisoformat(iso.replace("Z", "+00:00"))


class Driver:
    """Novi korisnik parkinga sa jednim vozilom."""

    def __init__(self):
        code, body = http("POST", f"{PARKING_URL}/auth/register", {
            "firstName": "Test", "lastName": "Vozač", "email": f"e2e-{secrets.token_hex(5)}@example.com",
            "phone": "+381601234567", "password": PASSWORD})
        if code != 201:
            raise RuntimeError(f"Registracija nije uspela: {code} {body}")
        self.token = body["accessToken"]
        code, vehicle = self.call("POST", "/vehicles", {
            "plate": f"NS {secrets.randbelow(900) + 100}-{''.join(secrets.choice('ABCDEFGH') for _ in range(2))}",
            "brand": "Test", "model": None, "makeDefault": True})
        if code != 201:
            raise RuntimeError(f"Vozilo nije dodato: {code} {vehicle}")
        self.vehicle = vehicle["id"]

    def call(self, method, path, payload=None):
        return http(method, PARKING_URL + path, payload, self.token)

    def park(self, zone_id, minutes=60) -> dict:
        """Kupovina parkinga karticom; vraca aktivnu sesiju."""
        base = {"zoneId": zone_id, "vehicleId": self.vehicle, "locationId": None, "durationMinutes": minutes}
        _, quote = self.call("POST", "/sessions/quote", base)
        code, order = self.call("POST", "/sessions", {**base, "expectedAmount": quote["amount"],
                                                      "requestId": secrets.token_hex(8)})
        if code != 201:
            raise RuntimeError(f"Sesija nije kreirana: {code} {order}")
        pay_by_card(order["redirectUrl"])
        session = wait_for(lambda: self.session(order["sessionId"]), lambda s: s["status"] == "ACTIVE")
        if session["status"] != "ACTIVE":
            raise RuntimeError(f"Sesija nije aktivirana: {session}")
        return session

    def session(self, session_id) -> dict:
        return self.call("GET", f"/sessions/{session_id}")[1]

    def quote(self, session_id, minutes) -> dict:
        return self.call("POST", f"/sessions/{session_id}/extensions/quote", {"durationMinutes": minutes})[1]

    def extend(self, session_id, minutes, amount=None, request_id=None):
        amount = amount if amount is not None else self.quote(session_id, minutes)["amount"]
        return self.call("POST", f"/sessions/{session_id}/extensions", {
            "durationMinutes": minutes, "expectedAmount": amount, "requestId": request_id or secrets.token_hex(8)})

    def order(self, order_id) -> dict:
        return self.call("GET", f"/sessions/orders/{order_id}")[1]

    def wait_order(self, order_id, accept, seconds=90) -> dict:
        return wait_for(lambda: self.order(order_id), accept, seconds)


def open_payment(redirect_url: str, method: str) -> str:
    """Kupac na checkout-u PSP-a bira metodu; vraca PAYMENT_ID banke."""
    psp_id = redirect_url.rstrip("/").rsplit("/", 1)[-1]
    code, selected = http("POST", f"{PSP_URL}/checkout/{psp_id}/method", {"code": method})
    if code != 200:
        raise RuntimeError(f"Izbor metode nije uspeo: {code} {selected}")
    return selected["redirectUrl"].rsplit("/", 1)[-1]


def submit_card(payment_id: str, card=None) -> dict:
    return http("POST", f"{BANK_URL}/payments/{payment_id}", card or CARD_OK)[1]


def pay_by_card(redirect_url: str, card=None) -> dict:
    return submit_card(open_payment(redirect_url, "CARD"), card)


def pay_by_qr(redirect_url: str, token: str) -> dict:
    payment_id = open_payment(redirect_url, "QR")
    _, view = http("GET", f"{BANK_URL}/payments/{payment_id}/ips")
    return http("POST", f"{BANK_URL}/mobile/ips/pay", {"payload": view["payload"]}, token)[1]


def bank_token() -> str:
    return http("POST", f"{BANK_URL}/mobile/auth/login", {"username": "petar", "password": "Kupac-2026!"})[1]["token"]


def reserved(token: str) -> float:
    return sum(a["reserved"] for a in http("GET", f"{BANK_URL}/mobile/me", token=token)[1]["accounts"])


def set_expiry(session_id: str, seconds_from_now: float):
    """Pomera vreme isteka sesije i zakazanog obavestenja (kao da je sesija ranije kupljena)."""
    sql(f"""with t as (select date_trunc('second', now()) + interval '{seconds_from_now} seconds' as e)
            update parking_session set ends_at = t.e, starts_at = t.e - make_interval(mins => duration_minutes)
            from t where id = '{session_id}';
            update session_notification n set session_ends_at = s.ends_at,
              notify_at = s.ends_at - make_interval(mins => u.notify_before_minutes)
            from parking_session s join app_user u on u.id = s.user_id
            where s.id = n.session_id and n.session_id = '{session_id}' and n.status = 'SCHEDULED';
            update payment_transaction t set period_starts_at = s.ends_at from parking_session s
            where s.id = t.session_id and s.id = '{session_id}' and t.purpose = 'EXTENSION'
              and t.status in ('INIT', 'PENDING')""")


def events(session: dict) -> list:
    return [e["event"] for e in session["statusLog"]]


def main() -> int:
    zones = {z["code"]: z for z in http("GET", f"{PARKING_URL}/zones", token=Driver().token)[1]}
    zone = zones["Z3"]["id"]  # naplata 0-24 h, produzenja nisu ogranicena

    print("\n--- Pravila i obracun")
    a = Driver()
    s = a.park(zone)
    q = a.quote(s["id"], 30)
    step("Obracun: dozvoljeno, novi kraj = stari kraj + 30 min",
         q["valid"] and when(q["newEndsAt"]) - when(s["endsAt"]) == timedelta(minutes=30), f"{q['amount']} {q['currency']}")
    code, p = a.extend(s["id"], 30, amount=1)
    step("Pogresan iznos se odbija", code == 409 and p["code"] == "PRICE_CHANGED")
    code, p = a.extend(s["id"], 20, amount=20)
    step("Trajanje van koraka zone se odbija", code == 422 and p["code"] == "RULE_VIOLATION", p["detail"])
    code, _ = Driver().call("POST", f"/sessions/{s['id']}/extensions/quote", {"durationMinutes": 30})
    step("Tudja sesija nije dostupna", code == 404)
    sql(f"update parking_session set zone_id = {zones['Z0']['id']} where id = '{s['id']}'")
    code, p = a.extend(s["id"], 30, amount=30)
    step("Zona bez produzenja se odbija", code == 422, p["detail"])
    sql(f"update parking_session set zone_id = {zone} where id = '{s['id']}'")

    print("\n--- Obavestenje o isteku")
    code, _ = a.call("PUT", "/auth/me/preferences", {"notifyBeforeMinutes": 60})
    notes = wait_for(lambda: a.call("GET", "/notifications")[1], lambda n: n["unread"] == 1, 30)
    step("Promena vremena obavestenja vazi za sesiju u toku", code == 200 and notes["unread"] == 1,
         notes["items"][0]["message"] if notes["items"] else "nema")
    step("Iz obavestenja se moze pokrenuti produzenje", notes["items"][0]["canExtend"])
    a.call("PUT", "/auth/me/preferences", {"notifyBeforeMinutes": 5})
    other = Driver().call("POST", f"/notifications/{notes['items'][0]['id']}/read")[0]
    unread = a.call("GET", "/notifications")[1]["unread"]
    code, _ = a.call("POST", f"/notifications/{notes['items'][0]['id']}/read")
    all_read, _ = a.call("POST", "/notifications/read")
    step("Oznacavanje kao procitano radi samo za svoja obavestenja", unread == 1 and code < 300 and all_read < 300
         and a.call("GET", "/notifications")[1]["unread"] == 0, f"tudje: {other}, svoje: {code}, sva: {all_read}")

    print("\n--- Specijalni slucaj 6: paralelni zahtevi za produzenje")
    with ThreadPoolExecutor(10) as pool:
        request_id = secrets.token_hex(8)
        same = list(pool.map(lambda _: a.extend(s["id"], 30, q["amount"], request_id), range(10)))
    orders = {b.get("merchantOrderId") for _, b in same}
    step("10 istovremenih zahteva sa istim requestId daje jedan nalog", len(orders) == 1 and all(c == 201 for c, _ in same), orders)
    code, p = a.extend(s["id"], 60, amount=60)
    step("Novi zahtev se odbija dok je placanje u toku", code == 409 and p["code"] == "EXTENSION_IN_PROGRESS")

    print("\n--- Uspesno produzenje")
    first = same[0][1]
    pay_by_card(first["redirectUrl"])
    o = a.wait_order(first["merchantOrderId"], lambda x: x["paymentStatus"] == "SUCCESS")
    after = o["session"]
    step("Kraj postojece sesije je pomeren za 30 min", when(after["endsAt"]) - when(s["endsAt"]) == timedelta(minutes=30)
         and after["id"] == s["id"] and after["extensionCount"] == 1, f"{s['endsAt']} -> {after['endsAt']}")
    step("Ukupan iznos sesije ukljucuje produzenje", abs(after["amount"] - s["amount"] - q["amount"]) < 0.001,
         f"{s['amount']} + {q['amount']} = {after['amount']}")
    planned = sql(f"select session_ends_at = '{after['endsAt']}', notify_at = '{after['endsAt']}'::timestamptz - "
                  f"interval '5 min' from session_notification where session_id = '{s['id']}' and status = 'SCHEDULED'")
    step("Obavestenje je zakazano za novo vreme isteka", planned == "t|t", planned)
    step("Staro obavestenje vise ne vazi", not a.call("GET", "/notifications")[1]["items"][0]["current"])

    print("\n--- Neuspesno placanje produzenja")
    _, bad = a.extend(s["id"], 15)
    pay_by_card(bad["redirectUrl"], CARD_WRONG_CVV)
    o = a.wait_order(bad["merchantOrderId"], lambda x: x["paymentStatus"] == "FAILED")
    step("Placeno vreme ostaje nepromenjeno", o["paymentStatus"] == "FAILED" and o["session"]["status"] == "ACTIVE"
         and o["session"]["endsAt"] == after["endsAt"], events(o["session"])[-1])

    print("\n--- Specijalni slucaj 7: placeno pre isteka, potvrda stize posle isteka")
    b = Driver()
    s = b.park(zone)
    _, late = b.extend(s["id"], 30)
    payment = open_payment(late["redirectUrl"], "CARD")
    compose("stop", "-t", "2", "parking-service")
    set_expiry(s["id"], 4)
    end = when(sql(f"select to_char(ends_at at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') "
                   f"from parking_session where id = '{s['id']}'"))
    paid = submit_card(payment)
    time.sleep(max(0.0, (end - datetime.now(timezone.utc)).total_seconds()) + 1)
    sql(f"update parking_session set status = 'EXPIRED', closed_at = ends_at where id = '{s['id']}'")
    compose("start", "parking-service")
    wait_for(lambda: _alive(), bool, 90, 1)
    o = b.wait_order(late["merchantOrderId"], lambda x: x["paymentStatus"] == "SUCCESS", 120)
    step("Produzenje vazi, istekla sesija je ponovo aktivna", paid["status"] == "APPROVED" and o["refundStatus"] is None
         and o["session"]["status"] == "ACTIVE" and when(o["session"]["endsAt"]) == end + timedelta(minutes=30)
         and "SESSION_EXTENDED_AFTER_EXPIRY" in events(o["session"]),
         o["session"]["statusLog"][-1]["note"])

    print("\n--- Specijalni slucaj 7: placeno posle isteka (kartica) -> refundacija")
    token = bank_token()
    c = Driver()
    s = c.park(zone)
    before = reserved(token)
    _, over = c.extend(s["id"], 30)
    payment = open_payment(over["redirectUrl"], "CARD")
    set_expiry(s["id"], -1)
    expired_end = sql(f"select ends_at from parking_session where id = '{s['id']}'")
    submit_card(payment)
    step("Banka je rezervisala iznos produzenja", reserved(token) > before, f"{before} -> {reserved(token)}")
    o = c.wait_order(over["merchantOrderId"], lambda x: x["refundStatus"] == "REFUNDED")
    step("Sesija nije produzena", sql(f"select ends_at from parking_session where id = '{s['id']}'") == expired_end,
         o["refundReason"])
    step("Iznos je vracen na racun kupca", o["refundStatus"] == "REFUNDED" and reserved(token) == before,
         f"rezervisano {reserved(token)}")
    step("Trag: REFUND_REQUIRED, zatim REFUND_COMPLETED",
         [e for e in events(o["session"]) if e.startswith("REFUND")] == ["REFUND_REQUIRED", "REFUND_COMPLETED"])

    print("\n--- Refundacija IPS QR placanja dok banka ne radi")
    d = Driver()
    s = d.park(zone)
    before = reserved(token)
    _, qr = d.extend(s["id"], 30)
    set_expiry(s["id"], -1)
    compose("stop", "-t", "2", "card-plugin", "qr-plugin")
    compose("start", "qr-plugin")
    wait_for(lambda: http_alive("http://localhost:9102/actuator/health"), bool, 60, 1)
    paid = pay_by_qr(qr["redirectUrl"], token)
    d.wait_order(qr["merchantOrderId"], lambda x: x["refundStatus"] is not None, 60)
    compose("stop", "-t", "2", "bank-service")
    time.sleep(8)
    pending = d.order(qr["merchantOrderId"])["refundStatus"]
    compose("start", "bank-service", "card-plugin")
    wait_for(lambda: http_alive(f"{BANK_URL}/actuator/health"), bool, 90, 1)
    o = d.wait_order(qr["merchantOrderId"], lambda x: x["refundStatus"] == "REFUNDED", 120)
    token = bank_token()
    step("Refundacija je izvrsena cim se banka vratila", paid["status"] == "APPROVED" and o["refundStatus"] == "REFUNDED"
         and reserved(token) == before, f"dok banka ne radi: {pending}, posle: {o['refundStatus']}, metoda "
         f"{o['paymentMethod']}")

    print("\nSve provere su prosle.")
    return 0


def _alive() -> bool:
    return http_alive(f"{PARKING_URL}/actuator/health")


def http_alive(url: str) -> bool:
    try:
        return http("GET", url)[0] == 200
    except OSError:
        return False


if __name__ == "__main__":
    sys.exit(main())
