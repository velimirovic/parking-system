#!/usr/bin/env python3
"""
Provera placanja kriptovalutom na pokrenutom sistemu, bez novcanika i bez cekanja na blokove:

  parking / klijent PSP-a -> PSP (izbor metode CRYPTO) -> crypto-plugin -> mreza -> PSP Core -> webhook -> parking

Umesto testnet4 skripta glumi mrezu (isti HTTP API kao mempool.space) i sama "uplacuje" i "rudari" blokove.
Pokriva tacan iznos, dupli klik, nedostupnu mrezu, pogresan iznos, uplatu posle roka, dve uplate i refundaciju.

Primer (potrebni su Docker i pokrenut sistem):
  python scripts/crypto_payment_e2e.py

Skripta na pocetku pokrene crypto-plugin sa laznom mrezom, a na kraju ga vrati na testnet4. Ne pokretati dok
traje pravo kripto placanje: plugin ga za to vreme ne vidi. Rok kursa se pomera direktno u bazi PSP-a.
"""
import hashlib
import json
import os
import secrets
import sys
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import psp_merchant  # noqa: E402
from extension_e2e import PSP_URL, Driver, compose, http, step, wait_for  # noqa: E402

PLUGIN_URL = os.environ.get("CRYPTO_PLUGIN_URL", "http://localhost:9104")
PORT = 9199
SENDER = "tb1qp0we5epypgj4acd2c4au58045ruud2pd6heuee"
SENDER_SCRIPT = "00140bdd9a64240a255ee1aac57bca1df5a0f9c6a82d"


class Chain:
    """Lazna mreza: transakcije u memoriji, blok nastaje kada ga test zatrazi."""

    def __init__(self):
        self.height, self.txs, self.down = 1000, {}, False

    def pay(self, address, sats) -> str:
        txid = secrets.token_hex(32)
        self.txs[txid] = {"address": address, "sats": sats, "block": None, "seen": int(time.time()), "raw": None}
        return txid

    def mine(self):
        self.height += 1
        for tx in self.txs.values():
            tx["block"] = tx["block"] or self.height

    def broadcast(self, raw: str) -> str:
        """Prima povracaj plugin-a: 1 ulaz, 1 izlaz, segwit. Isti ulaz ne moze da se potrosi dvaput."""
        data = bytes.fromhex(raw)
        assert data[4:6] == b"\x00\x01" and data[6] == 1, "ocekivana segwit transakcija sa jednim ulazom"
        spent, vout = data[7:39][::-1].hex(), int.from_bytes(data[39:43], "little")
        out = 7 + 36 + 1 + data[43] + 4
        assert data[out] == 1, "ocekivan jedan izlaz"
        sats = int.from_bytes(data[out + 1:out + 9], "little")
        end = out + 10 + data[out + 9]
        assert vout == 0 and spent in self.txs, "trosi nepoznatu uplatu"
        assert not any(t.get("spent") == spent for t in self.txs.values()), "uplata je vec vracena"
        stripped = data[:4] + data[6:end] + data[-4:]
        txid = hashlib.sha256(hashlib.sha256(stripped).digest()).digest()[::-1].hex()
        self.txs[txid] = {"address": None, "script": data[out + 10:end].hex(), "sats": sats, "block": None,
                          "seen": int(time.time()), "spent": spent}
        return txid

    def returned(self, txid):
        return next((t for t in self.txs.values() if t.get("spent") == txid), None)

    @staticmethod
    def status(tx):
        return {"confirmed": True, "block_height": tx["block"], "block_time": tx["seen"]} if tx["block"] \
            else {"confirmed": False}

    def get(self, path, query):
        if path == "/rates":
            return {"data": {"currency": "BTC", "rates": {"RSD": "8371916.32725", "EUR": "71261.51"}}}
        if path == "/api/blocks/tip/height":
            return self.height
        if path == "/api/v1/fees/recommended":
            return {"fastestFee": 1, "halfHourFee": 1, "hourFee": 1, "economyFee": 1, "minimumFee": 1}
        if path == "/api/v1/transaction-times":
            tx = self.txs.get(query["txId[]"][0])
            return [tx["seen"] if tx and not tx["block"] else 0]
        if path.startswith("/api/address/"):
            return [{"txid": txid, "status": self.status(tx),
                     "vin": [{"prevout": {"scriptpubkey_address": SENDER}}],
                     "vout": [{"scriptpubkey_address": tx["address"], "value": tx["sats"]}]}
                    for txid, tx in list(self.txs.items()) if tx["address"] == path.split("/")[3]]
        if path.startswith("/api/tx/") and path.split("/")[3] in self.txs:
            return self.status(self.txs[path.split("/")[3]])
        return None


CHAIN = Chain()


class Handler(BaseHTTPRequestHandler):
    def reply(self, code, body: str):
        self.send_response(code)
        self.end_headers()
        self.wfile.write(body.encode())

    def do_GET(self):
        url = urlparse(self.path)
        if CHAIN.down:
            return self.reply(503, "mreza nije dostupna")
        value = CHAIN.get(url.path, parse_qs(url.query))
        return self.reply(404, "nije nadjeno") if value is None else self.reply(200, json.dumps(value))

    def do_POST(self):
        raw = self.rfile.read(int(self.headers["Content-Length"])).decode()
        try:
            self.reply(200, CHAIN.broadcast(raw))
        except AssertionError as e:
            self.reply(400, str(e))

    def log_message(self, *args):
        pass


def sql(query: str) -> str:
    return compose("exec", "-T", "psp-db", "psql", "-U", "sep", "-d", "psp_db", "-qAt", "-c", query)


def view(psp_id) -> dict:
    return http("GET", f"{PLUGIN_URL}/public/payments/{psp_id}")[1]


def wait_view(psp_id, accept, seconds=40) -> dict:
    return wait_for(lambda: view(psp_id), accept, seconds)


def choose_crypto(psp_id) -> str:
    code, selected = http("POST", f"{PSP_URL}/checkout/{psp_id}/method", {"code": "CRYPTO"})
    if code != 200:
        raise RuntimeError(f"Izbor metode nije uspeo: {code} {selected}")
    return selected["redirectUrl"]


def order(amount="120.00", currency="RSD") -> tuple[str, str, dict]:
    """Nalog direktno kod PSP-a sa izabranom kriptovalutom; vraca (MERCHANT_ORDER_ID, PSP id, podaci za uplatu)."""
    order_id = "PRK-" + datetime.now().strftime("%Y%m%d") + "-" + secrets.token_hex(3).upper()
    _, tx = psp_merchant.call("POST", "/transactions", {
        "merchant_order_id": order_id, "amount": amount, "currency": currency,
        "merchant_timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")})
    choose_crypto(tx["psp_transaction_id"])
    return order_id, tx["psp_transaction_id"], view(tx["psp_transaction_id"])


def sats(v) -> int:
    return round(float(v["amountBtc"]) * 1e8)


def psp_status(order_id, accept, seconds=40) -> dict:
    return wait_for(lambda: psp_merchant.call("GET", f"/transactions/{order_id}")[1],
                    lambda t: t["status"] in accept, seconds)


def check_returned(title, txid, paid):
    """Plugin salje povracaj; posle bloka ga belezi kao zavrsen."""
    tx = wait_for(lambda: CHAIN.returned(txid), bool, 50)
    step(title, tx is not None and tx["script"] == SENDER_SCRIPT and 0 < paid - tx["sats"] < 200,
         f"vraceno {tx['sats']} od {paid} sat" if tx else "povracaj nije poslat")
    CHAIN.mine()


def run():
    print("\n--- Parking: aktiviranje sesije")
    zone = next(z for z in Driver().call("GET", "/zones")[1] if z["code"] == "Z3")["id"]
    driver = Driver()
    base = {"zoneId": zone, "vehicleId": driver.vehicle, "locationId": None, "durationMinutes": 120}
    quote = driver.call("POST", "/sessions/quote", base)[1]
    _, created = driver.call("POST", "/sessions", {**base, "expectedAmount": quote["amount"],
                                                   "requestId": secrets.token_hex(8)})
    psp_id = created["redirectUrl"].rstrip("/").rsplit("/", 1)[-1]
    url = choose_crypto(psp_id)
    v = view(psp_id)
    step("Kupac dobija adresu, iznos i QR kod", v["address"].startswith("tb1q") and v["qrCode"].startswith("data:image"),
         f"{v['amount']} {v['currency']} = {v['amountBtc']} BTC")
    step("Dupli klik vraca istu adresu", choose_crypto(psp_id) == url and view(psp_id)["address"] == v["address"])

    txid = CHAIN.pay(v["address"], sats(v))
    seen = wait_view(psp_id, lambda x: x["deposits"])
    step("Uplata bez potvrde ne aktivira sesiju", seen["status"] == "PENDING" and seen["deposits"][0]["confirmations"] == 0
         and driver.session(created["sessionId"])["status"] == "PENDING_PAYMENT")
    CHAIN.down = True
    CHAIN.mine()
    time.sleep(12)
    step("Nedostupna mreza ne menja placanje", view(psp_id)["status"] == "PENDING")
    CHAIN.down = False
    session = wait_for(lambda: driver.session(created["sessionId"]), lambda s: s["status"] == "ACTIVE", 60)
    paid = driver.order(created["merchantOrderId"])
    step("Posle potvrde sesija je aktivna, a hes je sacuvan u parkingu",
         session["status"] == "ACTIVE" and txid in json.dumps([session, paid]), txid[:16] + "…")

    print("\n--- Refundacija placenog naloga")
    order_id, psp_id, v = order()
    txid = CHAIN.pay(v["address"], sats(v))
    second = CHAIN.pay(v["address"], sats(v))
    CHAIN.mine()
    step("Placeno", psp_status(order_id, ["SUCCESS"])["status"] == "SUCCESS")
    accepted = view(psp_id)["deposits"]
    kept = next(d["txid"] for d in accepted if d["status"] == "ACCEPTED")
    extra = second if kept == txid else txid
    check_returned("Druga uplata za isti nalog se vraca", extra, sats(v))
    step("Prihvacena uplata se ne vraca bez zahteva", CHAIN.returned(kept) is None)
    codes = [psp_merchant.call("POST", f"/transactions/{order_id}/refund", {"reason": "e2e"})[0] for _ in range(2)]
    step("Zahtev za refundaciju, ponovljen dvaput", codes[0] == 202 and codes[1] in (200, 202), codes)
    check_returned("Uplata je vracena posiljaocu", kept, sats(v))
    step("PSP: transakcija je REFUNDED", psp_status(order_id, ["REFUNDED"], 120)["status"] == "REFUNDED")

    print("\n--- Pogresan iznos")
    order_id, _, v = order("9.99", "EUR")
    txid = CHAIN.pay(v["address"], sats(v) - 1)
    CHAIN.mine()
    step("Placanje je odbijeno", psp_status(order_id, ["FAILED"])["status"] == "FAILED")
    check_returned("Pogresan iznos je vracen", txid, sats(v) - 1)

    print("\n--- Uplata posle roka")
    order_id, psp_id, v = order()
    sql(f"update crypto_plugin.crypto_payment set rate_locked_until = now() - interval '1 minute' "
        f"where transaction_id = '{psp_id}'")
    step("Placanje je isteklo", psp_status(order_id, ["EXPIRED"])["status"] == "EXPIRED")
    txid = CHAIN.pay(v["address"], sats(v))
    CHAIN.mine()
    # posle isteka se adresa proverava na 5 min; ovde se provera ubrzava
    sql(f"update crypto_plugin.crypto_payment set next_check_at = now() where transaction_id = '{psp_id}'")
    check_returned("Zakasnela uplata je vracena", txid, sats(v))
    step("Zakasnela uplata ne menja status", psp_status(order_id, ["EXPIRED"], 1)["status"] == "EXPIRED")

    print("\n--- Premali iznos")
    _, tx = psp_merchant.call("POST", "/transactions", {
        "merchant_order_id": "PRK-" + secrets.token_hex(6).upper(), "amount": "5.00", "currency": "RSD",
        "merchant_timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")})
    code, problem = http("POST", f"{PSP_URL}/checkout/{tx['psp_transaction_id']}/method", {"code": "CRYPTO"})
    step("Iznos manji od najmanjeg na mrezi se odbija", code == 422 and problem["code"] == "METHOD_REJECTED")


def main() -> int:
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    fake = f"http://host.docker.internal:{PORT}"
    os.environ.update(CRYPTO_MEMPOOL_URL=fake, CRYPTO_RATES_URL=fake + "/rates")
    try:
        compose("up", "-d", "--no-deps", "crypto-plugin")
        wait_for(healthy, bool, 60)
        run()
        print("\nSve provere su prosle.")
        return 0
    finally:
        del os.environ["CRYPTO_MEMPOOL_URL"], os.environ["CRYPTO_RATES_URL"]
        compose("up", "-d", "--no-deps", "crypto-plugin")


def healthy() -> bool:
    try:
        return http("GET", f"{PLUGIN_URL}/actuator/health")[0] == 200
    except OSError:
        return False


if __name__ == "__main__":
    sys.exit(main())
