#!/usr/bin/env python3
"""
Test performansi 3: namerno spor endpoint parkinga na koji PSP salje status transakcije.

Dva klijenta PSP-a istovremeno zavrsavaju transakcije. Parking (MRC-00042) na webhook odgovara tek posle --delay
sekundi, a webshop (MRC-00043) odmah. Meri se koliko webshop ceka svoje obavestenje i koliko traje poziv PSP-a,
prvo bez sporog klijenta, pa sa njim. Na kraju parking ponovo postane brz i proverava se da je stiglo sve.

Primer (potrebni su Docker i pokrenut sistem):
  python scripts/slow_webhook_test.py
  python scripts/slow_webhook_test.py --count 500 --delay 10     # PSP prekida poziv posle 5 s i ponavlja ga

Transakcije se zavrsavaju odustajanjem kupca na checkout-u: webhook je isti, a banka ne ulazi u merenje.
Webhook adrese (i API kljuc webshop-a) se za vreme testa menjaju u bazi PSP-a i na kraju vracaju.
"""
import argparse
import hashlib
import json
import os
import secrets
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import psp_merchant  # noqa: E402
from crypto_payment_e2e import sql  # noqa: E402
from extension_e2e import PSP_URL, http, step, wait_for  # noqa: E402
from load_test import percentile  # noqa: E402

PORT = 9198
SLOW, FAST = "MRC-00042", "MRC-00043"
FAST_KEY = "sk_test_webshop_perf_" + secrets.token_hex(8)

received = {}          # merchant_order_id -> trenutak prvog prijema
delay = 0.0


class Webhook(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"  # veza ostaje otvorena, kao kod pravog servera klijenta

    def do_POST(self):
        order_id = json.loads(self.rfile.read(int(self.headers["Content-Length"])))["merchant_order_id"]
        if self.path == "/slow":
            time.sleep(delay)
        received.setdefault(order_id, time.time())
        try:
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()
        except OSError:
            pass  # PSP je odustao od cekanja

    def log_message(self, *args):
        pass


class Server(ThreadingHTTPServer):
    request_queue_size = 256
    daemon_threads = True


def finish_transaction(merchant, key):
    """Nalog koji kupac otkaze; vraca (broj naloga, trenutak zavrsetka, trajanje inicijalizacije u ms)."""
    order_id = "PERF-" + secrets.token_hex(8).upper()
    body = {"merchant_order_id": order_id, "amount": "120.00", "currency": "RSD",
            "merchant_timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")}
    raw = json.dumps(body, separators=(",", ":"))
    headers = {**psp_merchant.sign("POST", "/transactions", raw), "X-Merchant-Id": merchant, "X-Api-Key": key,
               "Content-Type": "application/json"}
    started = time.time()
    request = psp_merchant.urllib.request.Request(PSP_URL + "/transactions", raw.encode(), headers, method="POST")
    with psp_merchant.urllib.request.urlopen(request, timeout=60) as response:
        psp_id = json.loads(response.read())["psp_transaction_id"]
    elapsed = (time.time() - started) * 1000
    code, _ = http("POST", f"{PSP_URL}/checkout/{psp_id}/cancel", {})
    assert code == 200, code
    return order_id, time.time(), elapsed


def run_client(merchant, key, count, users):
    with ThreadPoolExecutor(users) as pool:
        return list(pool.map(lambda _: finish_transaction(merchant, key), range(count)))


def report(title, orders, seconds):
    wait_for(lambda: all(o[0] in received for o in orders), bool, seconds)
    waits = [max(0.0, received[o[0]] - o[1]) for o in orders if o[0] in received]
    calls = [o[2] for o in orders]
    print(f"{title:<34}{len(waits):>5}/{len(orders):<5}{percentile(waits, .5):>8.2f}{percentile(waits, .95):>8.2f}"
          f"{max(waits):>8.2f}{percentile(calls, .95):>12.0f}")
    return percentile(waits, .95), len(waits) == len(orders)


def undelivered(orders) -> int:
    ids = ",".join(f"'{o[0]}'" for o in orders)
    return int(sql(f"select count(*) from webhook_delivery d join psp_transaction t on t.id = d.transaction_id "
                   f"where t.merchant_order_id in ({ids}) and d.status <> 'DELIVERED'"))


def main() -> int:
    global delay
    parser = argparse.ArgumentParser(description="Spor endpoint parkinga i uticaj na drugog klijenta")
    parser.add_argument("--count", type=int, default=200, help="broj transakcija po klijentu")
    parser.add_argument("--users", type=int, default=10, help="istovremenih kupaca po klijentu")
    parser.add_argument("--delay", type=float, default=4, help="kasnjenje parkinga u sekundama")
    args = parser.parse_args()

    server = Server(("0.0.0.0", PORT), Webhook)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = os.environ.get("WEBHOOK_HOST", "http://host.docker.internal") + f":{PORT}"
    before = {}
    for code in (SLOW, FAST):
        columns = sql(f"select webhook_url, api_key_hash, webhook_secret_encrypted from merchant "
                      f"where merchant_id = '{code}'").split("|")
        before[code] = columns
    try:
        sql(f"update merchant set webhook_url = '{base}/slow' where merchant_id = '{SLOW}'")
        # webshop dobija poznat API kljuc i istu tajnu za potpis kao demo parking
        sql(f"update merchant set webhook_url = '{base}/fast', "
            f"api_key_hash = '{hashlib.sha256(FAST_KEY.encode()).hexdigest()}', "
            f"webhook_secret_encrypted = '{before[SLOW][2]}' where merchant_id = '{FAST}'")

        print(f"{'cekanje obavestenja [s]':<34}{'stiglo':>11}{'p50':>8}{'p95':>8}{'max':>8}{'API p95 ms':>12}")
        run_client(FAST, FAST_KEY, 20, 5)  # zagrevanje
        alone, _ = report("webshop, parking miruje", run_client(FAST, FAST_KEY, args.count, args.users), 60)

        delay = args.delay
        with ThreadPoolExecutor(1) as other:
            slow = other.submit(run_client, SLOW, psp_merchant.API_KEY, args.count, args.users)
            time.sleep(2)
            fast = run_client(FAST, FAST_KEY, args.count, args.users)
            loaded, complete = report(f"webshop, parking kasni {args.delay:g} s", fast, 120)
            slow = slow.result()
        print(f"{'parking u tom trenutku':<34}{sum(o[0] in received for o in slow):>5}/{len(slow)}")

        delay = 0
        report("parking, posle oporavka", slow, 180)
        print()
        step("Webshop je dobio sva obavestenja", complete)
        step("Spor parking ne usporava webshop", loaded < alone + 1, f"p95 {alone:.2f} s -> {loaded:.2f} s")
        step("PSP je sva obavestenja parkingu oznacio kao isporucena",
             wait_for(lambda: undelivered(slow), lambda n: n == 0, 60, 2) == 0)
        return 0
    finally:
        for code, (url, key_hash, secret) in before.items():
            sql(f"update merchant set webhook_url = '{url}', api_key_hash = '{key_hash}', "
                f"webhook_secret_encrypted = '{secret}' where merchant_id = '{code}'")


if __name__ == "__main__":
    sys.exit(main())
