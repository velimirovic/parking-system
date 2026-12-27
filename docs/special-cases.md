# Obrada specijalnih slučajeva

Za svaki slučaj tabela navodi gde problem nastaje, koja komponenta ga rešava i kojim mehanizmom. Mehanizmi važe
za sve načine plaćanja (kartica i IPS QR), jer parking sistem i PSP Core ne zavise od metode, a oba plugin-a
imaju isti ugovor (`POST /payments`, `GET /payments/{id}`, rezultat na `/internal/plugins/{CODE}/results`).
Kriptovaluta koristi isti ugovor, a razlike (nema banke, uplata se prati na mreži) su u
[crypto-payment.md](crypto-payment.md).

Provera na pokrenutom sistemu: `py -3.13 scripts/special_cases_e2e.py` (slučajevi 1, 4, 5, 6, 7 i 8).
Pravila produženja su pokrivena i testovima `ExtensionRulesTest` i `ExtensionOutcomeTest` u `parking-service`.

| # | Slučaj | Gde nastaje | Komponenta | Mehanizam |
|---|---|---|---|---|
| 1 | Promena iznosa | između obračuna i plaćanja; izmena koda / odgovora | parking, PSP, plugin-i, banka | `expectedAmount` mora biti jednak ceni koju server izračuna (`409 PRICE_CHANGED`); parking proverava iznos koji PSP vrati pri inicijalizaciji i u potvrdi (`AMOUNT_MISMATCH` → nema aktivacije, refundacija ako je naplaćeno); PSP i plugin-i porede iznos, valutu i STAN iz rezultata banke; banka odbija QR kod sa izmenjenim iznosom ili računom (`409 QR_MISMATCH`), a iznos na formi se ne menja |
| 2 | Servis nije dostupan | bilo koji korak posle inicijalizacije | svi | parking: nalog ostaje `INIT`, isti `requestId` ga šalje ponovo; periodična provera statusa na PSP-u. **PSP Core: `PendingTransactionChecker` sam pita plugin (`GET /payments/{id}`) za PENDING transakcije bez rezultata** (novo). Plugin: provera statusa kod banke po MERCHANT_ID + STAN + PSP_TIMESTAMP i ponavljanje slanja Core-u. Banka: ponavljanje obaveštenja. PSP: webhook outbox u istoj DB transakciji |
| 3 | Kupac greškom odustane | zatvoren tab, prekid veze | PSP, plugin-i, parking | kod (forma, QR) ima rok i ističe; plugin dobija konačan status proverom kod banke; **PSP posle roka checkout-a sam zatvara INIT transakciju kao EXPIRED i šalje webhook** (novo); vozilo je blokirano samo do roka plaćanja; status se usklađuje bez korisnika |
| 4 | Dvostruko plaćanje | dvostruki klik, dva taba, dva telefona | parking, PSP, banka | isti `requestId` vraća isti nalog (jedinstven `(user_id, idempotency_key)`, zaključavanje vozila / sesije); **istovremeni ponovljeni zahtevi više ne dobijaju `409 CONCURRENT_UPDATE`** (ispravljeno, red transakcije se zaključava pre upisa rezultata PSP-a); PSP izbor metode pod lock-om vraća isti URL; banka: jedan pokušaj po formi / QR kodu (atomski `UPDATE`) |
| 5 | Kašnjenje potvrde | webhook izgubljen ili spor, korisnik se ne vrati | parking | sesija se aktivira samo na osnovu potvrde PSP-a; webhook + periodična provera (`PaymentReconciliationJob`) + provera na zahtev stranice statusa idu kroz isti `PaymentOutcomeService`; kasna uspešna potvrda zatvorenog naloga → refundacija |
| 6 | Istovremeno produženje | dva taba / klika za istu sesiju | parking | `SELECT … FOR UPDATE` na redu sesije serijalizuje zahteve; drugi vidi otvoreno produženje i dobija `409 EXTENSION_IN_PROGRESS`; delimični jedinstveni indeks `ux_payment_open_extension` (najviše jedno otvoreno produženje po sesiji) je garancija i za više instanci |
| 7 | Istek tokom plaćanja produženja | potvrda stigne posle isteka | parking | pravilo ispod; svi prelazi (`SESSION_EXPIRED`, `SESSION_EXTENDED_AFTER_EXPIRY`, `EXTENSION_REJECTED_LATE`, `REFUND_REQUIRED`) ostaju u `session_status_log` |
| 8 | Konkurentno plaćanje sa / na isti račun | više plaćanja istovremeno | banka | rezervacija uslovnim `UPDATE`-om (`balance - reserved >= iznos`) u jednoj naredbi – nema „pročitaj pa upiši”, pa paralelna plaćanja ne mogu da odu u minus; ograničenje `chk_account_available` u bazi; račun prodavca se ne menja pri kupovini (kupovina se završava rezervacijom), pa istovremena plaćanja na isti račun nemaju konflikt ni izgubljeno ažuriranje |

## Produženje parking sesije

Produženje je nova kupovina i nova platna transakcija (`purpose = EXTENSION`), povezana sa postojećom sesijom.

- `POST /sessions/{id}/extensions/quote` `{durationMinutes}` – pravila i iznos (ništa ne kreira);
- `POST /sessions/{id}/extensions` `{durationMinutes, expectedAmount, requestId}` – nalog i inicijalizacija na
  PSP-u, vraća `redirectUrl` kao i kupovina.

Pre inicijalizacije se proverava: sesija je `ACTIVE` i nije istekla, produženje je dozvoljeno u zoni, broj
produženja < `max_extensions`, ukupno trajanje ≤ `max_total_minutes`, korak trajanja, ceo dodatni period je u
radnom vremenu naplate i nema drugog produženja u toku. Kupuje se period **od trenutnog kraja sesije**
(`period_starts_at`), pa je cena ista bez obzira na to kada stigne potvrda.

Dok plaćanje traje, kraj sesije se ne menja. Neuspešno, otkazano ili isteklo plaćanje produženja ne menja
plaćeno vreme (u tragu ostaje `EXTENSION_PAYMENT_FAILED/EXPIRED/ERROR`).

### Pravilo za kasnu potvrdu (slučaj 7)

**Odlučuje trenutak kada je banka odobrila plaćanje (ACQUIRER_TIMESTAMP), a ne trenutak kada potvrda stigne.**

| Odobreno | Status sesije kada stigne potvrda | Ishod |
|---|---|---|
| pre isteka | `ACTIVE` | produženo, novi kraj = stari kraj + kupljeno (`SESSION_EXTENDED`) |
| pre isteka | `EXPIRED` (posao isteka je stigao prvi) | vraća se u `ACTIVE`, kraj bez rupe (`SESSION_EXTENDED_AFTER_EXPIRY`) |
| pre isteka | `EXPIRED`, a vozilo već ima novu aktivnu sesiju | ne primenjuje se, refundacija (sesije se ne smeju preklapati) |
| posle isteka | bilo koji | ne primenjuje se, sesija ostaje `EXPIRED` (`EXTENSION_REJECTED_LATE`), refundacija istim načinom plaćanja |

Obrazloženje: korisnik koji je platio dok je parking još važio bio je sve vreme pokriven, pa mu se vreme nastavlja
bez rupe i kada je potvrda spora (webhook kasni, PSP nije bio dostupan). Plaćanje odobreno posle isteka kupuje
period koji je počinjao u prošlosti – takvo produženje bi „pokrilo” vreme u kom vozilo nije bilo plaćeno, pa se
ne primenjuje i novac se vraća (izvršenje povraćaja: [session-extension.md](session-extension.md)). Vreme odobrenja se ograničava na [kreiranje naloga, sada], pa pogrešan sat banke
ne može da pomeri ishod. Ako je do isteka ostalo manje od 10 minuta, obračun korisnika upozorava na ovo pravilo.

```mermaid
sequenceDiagram
    actor K as Korisnik
    participant PS as parking-service
    participant J as SessionExpiryJob
    participant PSP as PSP
    participant B as Banka

    K->>PS: POST /sessions/{id}/extensions (pre isteka)
    PS->>PS: lock sesije, pravila zone, nema drugog produženja
    PS->>PS: transakcija EXTENSION, period_starts_at = kraj sesije
    PS->>PSP: POST /transactions
    PSP-->>K: checkout → banka (kartica / QR)
    Note over PS: kraj sesije se ne menja dok plaćanje traje
    alt kraj sesije prođe pre potvrde
        J->>PS: ACTIVE → EXPIRED (SESSION_EXPIRED)
    end
    K->>B: plaćanje
    B-->>PSP: status, ACQUIRER_TIMESTAMP
    PSP->>PS: webhook (ili provera statusa)
    PS->>PS: lock transakcije i sesije
    alt odobreno ≤ kraj sesije
        PS->>PS: kraj += trajanje; EXPIRED → ACTIVE ako je već istekla
    else odobreno > kraj sesije
        PS->>PS: EXTENSION_REJECTED_LATE, REFUND_REQUIRED
    end
```

Posao isteka i primena potvrde ne mogu da se pregaze: potvrda drži `FOR UPDATE` na sesiji, a posao isteka
koristi optimističko zaključavanje (`@Version`) i ponavlja pokušaj.

## PSP: provera statusa kod plugin-a (slučaj 2)

Plugin šalje rezultat Core-u i ponavlja dok ga Core ne potvrdi. Ako se rezultat ipak izgubi (Core je pao posle
prijema, podaci plugin-a vraćeni iz rezerve…), transakcija bi ostala PENDING. Zato Core svakih 20 s:

- uzima PENDING transakcije bez promene duže od 60 s, a proverava svaku najviše jednom u 60 s
  (`FOR UPDATE SKIP LOCKED`, pa više instanci PSP-a ne proverava istu transakciju);
- poziva `GET {plugin}/payments/{psp_transaction_id}` (HMAC potpis kao za `POST /payments`, prazno telo);
- konačan rezultat primenjuje kroz isti `PluginResultService` kao obaveštenje plugin-a – svejedno je šta stigne
  prvo, a iznos i valuta se proveravaju i ovde;
- ako plugin ne poznaje plaćanje ni 30 min posle roka, transakcija se zatvara kao `ERROR`;
- INIT transakcije posle roka checkout-a zatvara kao `EXPIRED` i šalje webhook klijentu.

Proba: zaustaviti `psp-service`, platiti, u `qr_plugin.qr_payment` postaviti `core_notified_at` (plugin „misli”
da je rezultat isporučen), pokrenuti `psp-service` – u logu se pojavi „zatvorena proverom statusa kod plugin-a”.

## Slučaj 8 – kako se proverava

`special_cases_e2e.py` napravi 6 plaćanja po 40 % raspoloživog stanja kupca `jelena` i plati ih istovremeno:
odobrena su tačno 2, ostala dobijaju kod `51`, raspoloživo stanje nije negativno, a rezervisano je poraslo tačno
za zbir odobrenih. Svih 6 plaćanja ide na isti račun prodavca.
