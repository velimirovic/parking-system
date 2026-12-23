#!/usr/bin/env python3
"""
Test opterecenja celog toka placanja na pokrenutom sistemu. Svaki virtuelni korisnik ima svoje vozilo i aktivnu
sesiju, pa u petlji produzava parking karticom:

  obracun -> nalog (parking -> PSP) -> izbor metode (PSP -> plugin -> banka) -> placanje u banci -> cekanje potvrde

Posle opterecenja proverava ispravnost podataka: broj produzenja, trajanje, period i iznos svake sesije moraju se
poklopiti sa uspesnim transakcijama, i nijedan nalog ne sme ostati bez konacnog statusa.

Primer:
  python scripts/load_test.py                       # stepenice 5, 15 i 30 korisnika po 15 s
  python scripts/load_test.py --stages 50 --seconds 60

Kupac u banci je isti za sve (demo kartica), pa se rezervacije na tom racunu izvrsavaju jedna za drugom.
"""
import argparse
import os
import statistics
import sys
import threading
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from extension_e2e import CARD_OK, Driver, open_payment, sql, submit_card  # noqa: E402


class Metrics:
    def __init__(self):
        self.lock = threading.Lock()
        self.times = defaultdict(list)
        self.errors = Counter()

    def measure(self, name, action, ok):
        start = time.perf_counter()
        try:
            result = action()
            error = None if ok(result) else str(result)[:140]
        except Exception as e:  # mrezna greska je rezultat merenja, ne razlog za prekid
            result, error = None, f"{type(e).__name__}: {e}"[:140]
        with self.lock:
            self.times[name].append((time.perf_counter() - start) * 1000)
            if error:
                self.errors[(name, error)] += 1
        return None if error else result


def percentile(values, p):
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(len(ordered) * p))]


def extend_once(driver: Driver, session_id: str, m: Metrics) -> bool:
    started = time.perf_counter()
    path = f"/sessions/{session_id}/extensions"
    quote = m.measure("1 obracun", lambda: driver.call("POST", path + "/quote", {"durationMinutes": 15}),
                      lambda r: r[0] == 200 and r[1]["valid"])
    if not quote:
        return False
    order = m.measure("2 nalog (parking+PSP)", lambda: driver.extend(session_id, 15, quote[1]["amount"]),
                      lambda r: r[0] == 201 and r[1]["redirectUrl"])
    if not order:
        return False
    payment = m.measure("3 izbor metode (PSP+plugin+banka)", lambda: open_payment(order[1]["redirectUrl"], "CARD"), bool)
    if not payment:
        return False
    paid = m.measure("4 placanje u banci", lambda: submit_card(payment, CARD_OK), lambda r: r["status"] == "APPROVED")
    if not paid:
        return False
    confirmed = m.measure("5 cekanje potvrde", lambda: driver.wait_order(
        order[1]["merchantOrderId"], lambda o: o["paymentStatus"] not in ("INIT", "PENDING"), 60),
        lambda o: o["paymentStatus"] == "SUCCESS" and o["refundStatus"] is None)
    if confirmed:
        with m.lock:
            m.times["CEO TOK"].append((time.perf_counter() - started) * 1000)
    return bool(confirmed)


def run_stage(users, seconds: int) -> Metrics:
    m = Metrics()
    end = time.time() + seconds

    def worker(user):
        driver, session_id = user
        while time.time() < end:
            if not extend_once(driver, session_id, m):
                time.sleep(0.5)

    start = time.time()
    with ThreadPoolExecutor(len(users)) as pool:
        list(pool.map(worker, users))
    elapsed = time.time() - start
    done, failed = len(m.times["CEO TOK"]), sum(m.errors.values())
    print(f"\n=== {len(users)} istovremenih korisnika: {done} placenih produzenja za {elapsed:.0f} s "
          f"({done / elapsed:.1f}/s), gresaka: {failed}")
    print(f"{'korak [ms]':<36}{'broj':>6}{'prosek':>9}{'p50':>8}{'p95':>8}{'p99':>8}{'max':>8}")
    for name in sorted(m.times):
        v = m.times[name]
        if v:
            print(f"{name:<36}{len(v):>6}{statistics.mean(v):>9.0f}{percentile(v, .5):>8.0f}{percentile(v, .95):>8.0f}"
                  f"{percentile(v, .99):>8.0f}{max(v):>8.0f}")
    for (name, error), count in m.errors.most_common(5):
        print(f"  GRESKA x{count} [{name}] {error}")
    return m


def inconsistent_sessions(ids: str) -> list:
    rows = sql(f"""
        select s.id, s.extension_count, count(t.*) filter (where t.purpose = 'EXTENSION' and t.status = 'SUCCESS'),
               s.duration_minutes = sum(t.duration_minutes) filter (where t.status = 'SUCCESS')
               and s.ends_at = s.starts_at + make_interval(mins => s.duration_minutes)
               and s.amount = sum(t.amount) filter (where t.status = 'SUCCESS'),
               count(t.*) filter (where t.status in ('INIT', 'PENDING'))
        from parking_session s join payment_transaction t on t.session_id = s.id
        where s.id in ({ids}) group by s.id""").splitlines()
    return [r for r in rows if r.split("|")[1] != r.split("|")[2] or r.split("|")[3] != "t" or r.split("|")[4] != "0"]


def main() -> int:
    parser = argparse.ArgumentParser(description="Test opterecenja produzenja parkinga")
    parser.add_argument("--stages", default="5,15,30", help="broj istovremenih korisnika po stepenici")
    parser.add_argument("--seconds", type=int, default=15, help="trajanje jedne stepenice")
    args = parser.parse_args()
    stages = [int(s) for s in args.stages.split(",")]

    zone = next(z for z in Driver().call("GET", "/zones")[1] if z["code"] == "Z3")["id"]

    def prepare(_):
        driver = Driver()
        return driver, driver.park(zone, 60)["id"]

    print(f"Priprema {max(stages)} korisnika sa aktivnom sesijom...")
    with ThreadPoolExecutor(5) as pool:
        users = list(pool.map(prepare, range(max(stages))))

    failed = sum(sum(run_stage(users[:n], args.seconds).errors.values()) for n in stages)
    bad = inconsistent_sessions(",".join(f"'{sid}'" for _, sid in users))
    print(f"\n[{'OK' if not bad else 'GRESKA'}] Podaci {len(users)} sesija se poklapaju sa uspesnim transakcijama")
    for row in bad[:5]:
        print("  ", row)
    print(f"[{'OK' if not failed else 'GRESKA'}] Neuspesnih zahteva: {failed}")
    return 1 if bad or failed else 0


if __name__ == "__main__":
    sys.exit(main())
