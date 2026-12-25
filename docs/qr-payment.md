# Plaćanje IPS QR kodom

Tok je isti kao kod [plaćanja karticom](card-payment.md) (koraci 1–3, 5 i 6 iz specifikacije). Razlikuje se samo
korak 4: banka umesto forme za karticu prikazuje IPS QR kod, a kupac ga skenira mobilnom aplikacijom banke i
plaća sa svog računa.

```
Kupac ─► Parking ─► PSP Core ─► checkout (:4201, "IPS QR kod") ─► qr-plugin (:9102) ─► Banka (:8083)
                                                                                         │ method = QR
        stranica banke sa QR kodom (:4202/ips/PAY-…) ◄──────────── PAYMENT_URL ──────────┘
        mobilna aplikacija (:4203): prijava ─► skeniranje ─► provera koda ─► potvrda ─► rezervacija sredstava
        Banka ─► qr-plugin (/bank/notifications)  +  qr-plugin aktivno proverava status kod banke
        qr-plugin ─► PSP Core (/internal/plugins/QR/results) ─► webhook klijentu ; stranica banke ─► PSP ─► klijent
```

## Komponente

| Komponenta | Uloga |
|---|---|
| `qr-plugin` (:9102, šema `qr_plugin` u `psp-db`) | PSP plugin metode `QR` (registrovan u tabeli `payment_method`). Šalje banci zahtev iz tabele 2 sa `method: "QR"`, čuva STAN, iznos u RSD i kurs, prati konačan status i javlja ga Core-u. |
| `bank-service` | Preračun u RSD, generator i validator IPS QR koda, stranica sa kodom, API mobilne aplikacije. |
| `bank-frontend` → `/ips/{PAYMENT_ID}` | Prikazuje QR kod i prati status. Kada banka zatvori zahtev, vraća kupca na PSP. |
| `bank-mobile` (:4203) | Mobilna aplikacija banke kupca (Angular PWA): prijava, skeniranje kamerom, potvrda, istorija plaćanja. |

## Banka

**Zahtev PSP-a** – isti `POST /payment-requests` kao za karticu, sa dodatnim poljem `"method": "QR"`. Banka:

1. preračunava iznos u dinare po svojoj kursnoj listi (NBS IPS podržava samo RSD) i **zaključava kurs** u zahtevu;
2. dodeljuje poziv na broj po modelu 97 (`RO`), jedinstven po zahtevu;
3. generiše sadržaj QR koda i vraća `payment_url` = `{base}/ips/{PAYMENT_ID}`, `qr_amount_rsd` i `exchange_rate`.

Isti `merchant_id + stan + psp_timestamp` vraća već kreiran zahtev (i isti QR kod), kao kod kartice.

**Kursna lista u realnom vremenu.** Banka preuzima srednji kurs sa `open.er-api.com` (bez API ključa, podesivo:
`EXCHANGE_RATES_URL`). Osvežava ga na 30 min, a pre svakog QR zahteva i ako je stariji od 60 min. Ako API nije
dostupan, koristi se poslednji upisan kurs (`exchange_rate.source` čuva izvor). Isti kurs koristi i plaćanje
karticom u stranoj valuti. `BANK_EXCHANGE_RATES_ENABLED=false` isključuje preuzimanje.

### Sadržaj QR koda (NBS IPS)

```
K:PR|V:01|C:1|R:160000000012345654|N:Maluvufy Parking d.o.o.|I:RSD1464,38|SF:221|S:Kupovina PAY-7KQ2-…|RO:97…
```

| Oznaka | Vrednost | Pravilo koje validator proverava |
|---|---|---|
| `K` | `PR` | obavezno; PR, PT, PK ili EK |
| `V` | `01` | obavezno; verzija 01 |
| `C` | `1` | obavezno; UTF-8 |
| `R` | račun prodavca | obavezno; tačno 18 cifara, kontrolni broj mod 97 |
| `N` | naziv prodavca | obavezno; najviše 70 znakova, najviše 3 reda |
| `I` | `RSD` + iznos | obavezno za PR; decimalni zarez, najviše 2 decimale, > 0 |
| `P` | platilac | opciono; najviše 70 znakova |
| `SF` | `221` | obavezno; 3 cifre, počinje sa 1 ili 2 (221 = promet robe i usluga) |
| `S` | `Kupovina PAY-…` | opciono; najviše 35 znakova, jedan red |
| `RO` | `97` + poziv na broj | opciono; model (2 cifre) + do 23 znaka; za model 97 kontrolni broj |

Validator proverava i redosled oznaka, ponovljene i nepoznate oznake i završni `|`. Generator nikad ne izdaje
kod koji validator ne prihvata. Implementacija i testovi su u `bank-service/src/main/java/com/sep/bank/ips/`.
Kod je ispravan IPS „Skeniraj i plati” kod: mBanking aplikacija bilo koje banke ga prepoznaje kao nalog za
uplatu na račun prodavca. Plaćanje ipak može da se završi samo preko SEP banke, jer zahtev postoji samo kod nje.
Slika koda (SVG) se generiše u banci (ZXing).

### Plaćanje iz mobilne aplikacije

| Endpoint | Opis |
|---|---|
| `POST /mobile/auth/login` | prijava klijenta banke; vraća token |
| `POST /mobile/auth/logout` | poništava token |
| `GET /mobile/me` | računi i raspoloživo stanje |
| `GET /mobile/transactions` | poslednja plaćanja (kartica i IPS) |
| `POST /mobile/ips/preview` | `{payload}` – provera skeniranog koda pre potvrde |
| `POST /mobile/ips/pay` | `{payload, accountNumber}` – plaćanje sa računa prijavljenog korisnika |

Provere pri plaćanju:

1. kod mora proći NBS validaciju (`400 INVALID_QR` sa spiskom grešaka);
2. zahtev se pronalazi po pozivu na broj iz polja `RO` (`404 QR_NOT_FOUND` ako nije nalog SEP banke);
3. račun (`R`) i iznos (`I`) iz koda moraju biti isti kao u zahtevu. Izmenjen kod se odbija (`409 QR_MISMATCH`) i
   ne troši pokušaj (specijalni slučaj 1);
4. jedan QR kod = jedan pokušaj, zauzima se istim atomskim `UPDATE`-om kao forma za karticu. Dupli dodir ili drugi
   telefon dobijaju `409 ATTEMPT_USED` (specijalni slučaj 4), a istekao kod `410 PAYMENT_EXPIRED`;
5. plaća se sa računa **prijavljenog korisnika**. Sredstva se rezervišu uslovnim `UPDATE`-om
   (`balance - reserved >= iznos`), pa paralelna plaćanja sa istog računa ne mogu da odu u minus (specijalni slučaj 8);
   ako sredstava nema, kod odgovora je `51` i zahtev se zatvara.

Posle commit-a banka javlja rezultat qr-plugin-u (`notify_url`), sa ponavljanjem ako plugin nije dostupan. PSP-u
se vraćaju iznos i valuta porudžbine (npr. EUR), pa Core proverava isti iznos kao pri inicijalizaciji. Iznos u
dinarima i kurs su u `bank_transaction.debit_amount` / `exchange_rate`.

**Prijava (PCI DSS 8):** BCrypt lozinke, ista poruka za nepostojećeg korisnika i pogrešnu lozinku, zaključavanje
posle 5 neuspešnih pokušaja na 30 min. Token ima 256 bita, u bazi je samo njegov SHA-256, a sesija ističe posle
15 min neaktivnosti (najkasnije 12 h).

## qr-plugin – provera konačnog statusa

Kupac plaća na telefonu, ne na stranici koju PSP prati, pa plugin ne zavisi samo od obaveštenja banke:

- dok je QR kod otvoren, plugin svakih 10 s proverava status kod banke (`GET /payment-requests/status` po
  MERCHANT_ID + STAN + PSP_TIMESTAMP);
- posle isteka koda proverava na 60 s, dok banka ne vrati konačan status (`EXPIRED` kada forma istekne);
- obaveštenje banke i provera statusa idu kroz isti idempotentan kod, pa je svejedno šta stigne prvo;
- STAN, iznos i valuta iz rezultata moraju se poklapati sa poslatim, inače je ishod `ERROR`;
- rezultat se Core-u šalje ponovo dok ga Core ne potvrdi.

Povraćaj (`POST /refunds`) šalje banci na `POST /payment-requests/refund` i čuva oznaku povraćaja, pa se ponovljen
zahtev Core-a ne izvršava dvaput. Banka oslobađa tačno rezervisan iznos u valuti računa kupca
(vidi [session-extension.md](session-extension.md#refundacija)).

Stranica banke (`/ips/…`) svake 3 s proverava status zahteva i, kada se zatvori, vraća kupca na PSP rezultat.
Parking sistem sesiju aktivira isključivo na osnovu webhook-a ili provere statusa, kao kod kartice.

## Konfiguracija klijenta u PSP-u

Pretplata na metodu `QR` traži `bankMerchantId` (MERCHANT_ID kod banke, isti kao za karticu). Račun i naziv
primaoca banka uzima za taj MERCHANT_ID. Demo parking klijent je podešen na `BNK-PSP-007781`.

> Baza PSP-a napravljena pre ove izmene ima staru QR konfiguraciju (`accountNumber`, `recipientName`). U PSP
> portalu (Metode i integracija → IPS QR kod) treba upisati `MERCHANT_ID kod banke` = `BNK-PSP-007781`, ili
> pokrenuti sistem iz početka (`docker compose down -v`).

## Mobilna aplikacija

- Docker: http://localhost:4203 (na računaru kamera radi na `localhost`-u).
- Na telefonu kamera radi samo preko HTTPS-a. Pokrenuti `cd bank-mobile && npm install && npm run start:lan`
  (Angular dev server sa samopotpisanim sertifikatom na `0.0.0.0:4203`, `/api` se prosleđuje na `localhost:8083`),
  pa na telefonu otvoriti `https://<IP-računara>:4203` i prihvatiti upozorenje o sertifikatu. Aplikacija može da se
  doda na početni ekran (PWA manifest).
- Bez kamere: „Učitaj sliku QR koda” (npr. snimak ekrana) ili „Unesi tekst QR koda” (tekst se kopira sa stranice
  banke, „Sadržaj QR koda”).

Demo kupci (lozinka `Kupac-2026!`): `petar` (50.000 RSD), `milos` (20.000 RSD), `jelena` (100 RSD, za odbijanje
zbog nedovoljno sredstava).

## Proba celog toka

```bash
docker compose up -d --build
python scripts/psp_merchant.py init --amount 12.50 --currency EUR
```

Otvoriti `redirect_url`, izabrati „IPS QR kod”, pa kod skenirati u aplikaciji http://localhost:4203 (ili sa
telefona). Isti tok bez pregledača, sa proverama specijalnih slučajeva:

```bash
python scripts/qr_payment_e2e.py --amount 12.50 --currency EUR
python scripts/qr_payment_e2e.py --user jelena       # nedovoljno sredstava -> FAILED
```
