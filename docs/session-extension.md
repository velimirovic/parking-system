# Produženje sesije, obaveštenja o isteku i refundacija

Produženje je **nova kupovina i nova platna transakcija** (`purpose = EXTENSION`, svoj `MERCHANT_ORDER_ID`) vezana
za postojeću parking sesiju. Uspešno plaćanje pomera vreme isteka te sesije; neuspešno, otkazano ili isteklo
plaćanje ne menja već plaćeno vreme. Pravila za paralelne zahteve i za istek tokom plaćanja (specijalni slučajevi 6 i 7)
su u [special-cases.md](special-cases.md).

| Paket u `parking-service` | Uloga |
|---|---|
| `extension` | pravila i obračun (`ExtensionRules`), kreiranje naloga (`ExtensionCreationService`), primena potvrđenog plaćanja (`ExtensionApplier`) |
| `notification` | zakazivanje (`NotificationScheduler`), slanje (`NotificationJob`) i pregled obaveštenja |
| `refund` | izvršenje povraćaja preko PSP-a (`RefundJob`, `RefundService`) |

## API

| Metoda i putanja | Opis |
|---|---|
| `POST /sessions/{id}/extensions/quote` | `{durationMinutes}` → dodatni iznos, novi kraj, provere pravila, ponuđena trajanja i eventualno započeto plaćanje (`pendingPayment`) |
| `POST /sessions/{id}/extensions` | `{durationMinutes, expectedAmount, requestId}` → nalog i `redirectUrl` (isti odgovor kao `POST /sessions`) |
| `GET /notifications` | poslednja obaveštenja i broj nepročitanih |
| `POST /notifications/{id}/read`, `POST /notifications/read` | označavanje jednog / svih kao pročitanih |

Greške produženja: `422 RULE_VIOLATION`, `409 PRICE_CHANGED`, `409 EXTENSION_IN_PROGRESS`, `503 PSP_UNAVAILABLE`.

## Provere pre inicijalizacije plaćanja

1. sesija je `ACTIVE` i vreme isteka nije prošlo (gleda se sat, ne samo status);
2. zona dozvoljava produženje i broj produženja nije iskorišćen;
3. ukupno trajanje sesije ostaje u granicama zone, a dodatno vreme je u koraku zone;
4. dodatni period je ceo u vremenu naplate;
5. ne postoji drugo produženje čije plaćanje traje.

Dodatni iznos se računa **od trenutnog vremena isteka**, istim obračunom kao kupovina (`ZonePricing`), pa produženje
preko granice dve tarife ima tačnu cenu. Prikazan iznos je iznos koji se šalje na plaćanje: ako se u međuvremenu
promenio, server vraća `PRICE_CHANGED` i nalog se ne kreira.

## Tok produženja

```mermaid
sequenceDiagram
    actor K as Korisnik
    participant PF as parking-frontend
    participant PS as parking-service
    participant PSP as PSP
    participant B as Banka

    PS->>PS: NotificationJob: isteklo notify_at → obaveštenje SENT
    PF->>PS: GET /notifications (svakih 15 s)
    PF-->>K: „Parking uskoro ističe” (vozilo, zona/lokacija, vreme isteka)
    K->>PF: Produži parking (otvara dijalog na pregledu)
    PF->>PS: POST /sessions/{id}/extensions/quote
    PS-->>PF: iznos, novi kraj, provere
    K->>PF: Nastavi na plaćanje
    PF->>PS: POST /sessions/{id}/extensions (requestId, expectedAmount)
    PS->>PS: zaključavanje sesije, provere, transakcija EXTENSION (INIT)
    PS->>PSP: POST /transactions (HMAC)
    PSP-->>PS: redirect_url
    PS-->>PF: redirectUrl
    K->>PSP: izbor metode i plaćanje
    PSP->>B: PAYMENT_ID …
    B-->>PSP: APPROVED, ACQUIRER_TIMESTAMP
    PSP->>PS: webhook SUCCESS
    PS->>PS: ends_at += trajanje, extension_count++, amount += iznos
    PS->>PS: zakazano obaveštenje se pomera na novo vreme isteka
    PS-->>PF: „Parking je produžen do HH:mm”
```

## Paralelni zahtevi i istek tokom plaćanja

Dva zahteva sa istim `requestId` (dvostruki klik) vraćaju isti nalog, a drugi zahtev dok plaćanje traje dobija
`409 EXTENSION_IN_PROGRESS`. Ako sesija istekne tokom plaćanja, odlučuje trenutak kada je banka odobrila plaćanje
(`ACQUIRER_TIMESTAMP`). Pravilo, obrazloženje i dijagram su u [special-cases.md](special-cases.md). Za obaveštenja i
refundaciju to znači:

| Ishod | Obaveštenje | Uplata |
|---|---|---|
| produženo (i kada je sesija vraćena `EXPIRED → ACTIVE`) | zakazuje se za novi kraj | ostaje naplaćena |
| produženo, ali je i novi kraj već prošao | ne šalje se | ostaje naplaćena |
| odobreno posle isteka, ili vozilo već ima novu sesiju | zakazano se otkazuje | vraća se kupcu |

Događaji refundacije u `session_status_log`: `REFUND_REQUIRED`, `REFUND_COMPLETED`, `REFUND_FAILED`.

## Obaveštenja o isteku

- Za svaku aktivnu sesiju postoji najviše jedno zakazano obaveštenje (`session_notification`, status `SCHEDULED`),
  sa vremenom slanja `kraj − izabrani broj minuta` (podrazumevano 5, menja se na ekranu P06).
- Uspešno produženje **pomera isto obaveštenje** na novi kraj. Promena podešavanja važi i za sesije u toku.
- `NotificationJob` na svakih 10 s preuzima dospela obaveštenja (`FOR UPDATE SKIP LOCKED`, pa više instanci ne šalje
  isto obaveštenje dvaput). Pre slanja proverava da li je sesija još aktivna i da li se kraj promenio.
- Poruka sadrži vozilo, zonu, lokaciju i vreme isteka. Prikazuje se u zaglavlju aplikacije, sa dugmetom „Produži
  parking” ako je produženje dozvoljeno, a uz dozvolu korisnika i kao obaveštenje pregledača.
- **Ograničenje:** aplikacija preuzima obaveštenja dok je otvorena u nekom tabu. Slanje e-pošte, SMS-a ili push
  poruke kada je aplikacija zatvorena nije implementirano.

## Refundacija

Pokreće se kada je naplata uspela, a usluga nije realizovana: sesija nije aktivirana, nije produžena, ili je potvrda
stigla za već zatvoren nalog. Novac se vraća **istim načinom plaćanja**, uvek u punom iznosu; iznos ne šalje
klijent, nego ga PSP uzima iz originalne transakcije.

```mermaid
sequenceDiagram
    participant PS as parking-service
    participant PSP as PSP Core
    participant PL as plugin metode
    participant B as Banka

    PS->>PS: transakcija refund_status = REQUIRED
    loop RefundJob, dok ne dobije konačan odgovor (15 s, 30 s … 30 min)
        PS->>PSP: POST /transactions/{merchant_order_id}/refund
        PSP-->>PS: 202 PENDING (ponovljen zahtev: 200, ista refundacija)
    end
    loop RefundDispatcher, dok plugin ne odgovori konačno
        PSP->>PL: POST /refunds
        PL->>B: POST /payment-requests/refund (MERCHANT_ID, STAN, PSP_TIMESTAMP)
        B->>B: oslobađanje rezervacije u valuti računa kupca
        B-->>PL: REFUNDED, GLOBAL_TRANSACTION_ID povraćaja
        PL-->>PSP: COMPLETED
    end
    PSP->>PSP: transakcija REFUNDED
    PSP->>PS: webhook REFUND_SUCCESS
    PS->>PS: refund_status = REFUNDED, REFUND_COMPLETED
```

Svaki korak je idempotentan, pa ponavljanje posle ispada ne vraća novac dvaput:

| Sloj | Zaštita |
|---|---|
| parking-service | šalje samo za `REQUIRED`; ponovljena potvrda je `DUPLICATE` |
| PSP Core | jedna refundacija po transakciji (jedinstven indeks) |
| plugin | sačuvana oznaka povraćaja vraća isti odgovor bez poziva banke |
| banka | zaključan zahtev za plaćanje i jedinstven indeks za `REFUND` po plaćanju |

Trajno odbijen povraćaj prelazi u `FAILED` (`REFUND_FAILED` u tragu) i zahteva ručnu obradu; korisnik na stranici
statusa vidi da se obrati podršci. Nedostupnost servisa nije odbijanje: zahtev ostaje na čekanju i ponavlja se.

## Provera

```bash
python scripts/extension_e2e.py
```

Skripta na pokrenutom sistemu prolazi kroz pravila, obaveštenja, 10 paralelnih zahteva, odbijenu karticu, oba ishoda
specijalnog slučaja 7 i povraćaj dok banka ne radi. Vreme isteka pomera direktno u bazi da se ne bi čekao pravi
istek, a `parking-service`, plugin-ove i `bank-service` na kratko zaustavlja.
