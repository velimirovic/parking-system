# Test opterećenja

`scripts/load_test.py` opterećuje ceo tok plaćanja, a ne pojedinačan servis. Svaki virtuelni korisnik ima aktivnu
sesiju i u petlji je produžava karticom: obračun → nalog (parking → PSP) → izbor metode (PSP → plugin → banka) →
plaćanje u banci → čekanje potvrde (webhook).

```bash
python scripts/load_test.py                       # stepenice 5, 15 i 30 korisnika po 15 s
python scripts/load_test.py --stages 50 --seconds 60
```

Posle opterećenja skripta proverava i podatke: za svaku sesiju broj produženja, trajanje, period i iznos moraju
odgovarati uspešnim transakcijama, i nijedan nalog ne sme ostati bez konačnog statusa.

## Nalazi i izmene (22.12.2026)

Merenje je rađeno lokalno: ceo sistem u Docker Desktop-u (16 logičkih procesora, 16 GB), po jedna instanca servisa,
stepenice od 15 s. Skripta radi na istom računaru, pa brojevi služe za poređenje pre/posle, a ne kao kapacitet
produkcije.

| Istovremenih korisnika | Pre izmena | Bez dodatne DB konekcije za audit | + brži webhook dispečer |
|---|---|---|---|
| 5 | 2,4/s, bez grešaka | 2,5/s | nije mereno |
| 15 | **0,1/s**, 12 isteklih zahteva | 7,2/s, bez grešaka | 15,3/s, bez grešaka |
| 30 | **0/s**, PSP blokiran | 9,0/s, bez grešaka | 24,5/s, bez grešaka |
| 60 | nije mereno | nije mereno | 31,1/s, bez grešaka |

Vrednosti su plaćena i potvrđena produženja u sekundi. Sa 60 korisnika ceo tok traje 1,9 s (p50), odnosno 2,4 s (p95),
od čega je najveći deo čekanje potvrde.

1. **Iscrpljen skup DB konekcija u PSP-u.** Promena statusa transakcije je držala jednu konekciju, a audit zapis je
   (`REQUIRES_NEW`) tražio drugu. Sa 10 istovremenih zahteva sve konekcije su bile zauzete i svi su čekali jedni
   druge do isteka od 30 s. Audit promene transakcije se sada upisuje u istoj DB transakciji
   (`AuditService.recordInTransaction`). Neuspele prijave i dalje idu u posebnoj, jer moraju ostati zabeležene.
   Lanac hash-eva je posle paralelnog opterećenja ostao neprekinut.
2. **Ograničen webhook dispečer.** Slao je najviše 20 webhook-ova na 2 s, pa je to bila gornja granica od oko 10
   plaćanja u sekundi. Sada proverava na 500 ms, a posle pune serije odmah nastavlja.
3. **Paralelni zahtevi za isti nalog** (dvostruki klik) dobijali su `409 CONCURRENT_UPDATE` umesto istog naloga.
   Upis odgovora PSP-a sada zaključava red transakcije.
4. **Beskonačno ponavljanje obaveštenja banke.** Plugin je na ponovljeno obaveštenje o završenom plaćanju odgovarao
   `404`, pa je banka slala ponovo. Sada ga potvrđuje.

## Poznata ograničenja

- PSP drži DB konekciju dok plugin otvara plaćanje u banci (izbor metode). Ako je banka spora, a ne nedostupna,
  istovremeni izbori metode mogu zauzeti ceo skup od 10 konekcija.
- Upis audit loga je serijalizovan na nivou celog PSP-a (jedan lanac hash-eva), pa ostaje gornja granica i kada se
  doda više instanci.
- Svi test korisnici plaćaju istom karticom, pa se rezervacije na tom računu izvršavaju jedna za drugom.
- Nije mereno: više instanci servisa, dugotrajno opterećenje (sati) i plaćanje IPS QR kodom pod opterećenjem.

Merenja u tabeli su rađena pre spajanja sa dijalogom za produženje sa `main` grane. Posle spajanja, na zagrejanom
sistemu: 15 korisnika 17,1/s, 60 korisnika 28,1/s, bez grešaka. Odmah posle pokretanja je sporije (60 korisnika
20,7/s), pa pre merenja treba pustiti jedan probni krug.

Ovo nije zamena za scenarije iz specifikacije. Još treba pripremiti: 2000+ istovremenih kupovina karticom,
preopterećenje PSP-a od strane jednog klijenta uz normalan rad drugog, spor endpoint parkinga i otkaz jedne instance
PSP-a, pa banke, sa proverom da nema izgubljenih transakcija ni dvostruke naplate.
