# Plaćanje kriptovalutom

Kupac plaća Bitcoin-om na testnoj mreži **testnet4**. Umesto banke, spoljni sistem je blockchain: niko ne šalje
obaveštenje o uplati, pa `crypto-plugin` za svako plaćanje pravi posebnu adresu i sam proverava mrežu.

| Komponenta | Uloga |
|---|---|
| `crypto-plugin` (:9104, šema `crypto_plugin` u `psp-db`) | PSP plugin metode `CRYPTO`: adresa, kurs, praćenje uplata, rezultat ka Core-u, povraćaj |
| `psp-frontend` → `/placanje/{id}/kripto` | adresa, tačan iznos, QR kod (BIP21), odbrojavanje i potvrde |
| `mempool.space/testnet4` | uplate na adresu, broj potvrda, naknada, slanje povraćaja |
| `api.coinbase.com` | cena 1 BTC u valuti naloga, u realnom vremenu (bez API ključa) |

## Podešavanje

```bash
openssl rand -hex 32     # upisati u .env kao CRYPTO_WALLET_SEED
docker compose up -d --build crypto-plugin psp-frontend
```

Bez `CRYPTO_WALLET_SEED` plugin se ne pokreće, a ostale metode rade. Vrednost namerno nema razvojnu zamenu: ko je
ima, može da potroši sve uplate. Ako se promeni, ranije uplate više ne mogu da se refundiraju.

Klijent u PSP portalu samo uključuje metodu. Plugin mu daje sopstvenu granu novčanika
(BIP84, `m/84'/1'/{klijent}'/0/{plaćanje}`), pa su uplate parkinga odvojene od ostalih klijenata.

## Tok

```mermaid
sequenceDiagram
    actor K as Kupac
    participant PSP as PSP Core
    participant CR as crypto-plugin
    participant FX as Kursna lista
    participant NET as testnet4

    K->>PSP: izbor metode CRYPTO
    PSP->>CR: POST /payments (HMAC)
    CR->>FX: cena BTC
    CR->>CR: nova adresa, iznos u sat (naviše), kurs zaključan do 15 min
    CR-->>PSP: PENDING, adresa stranice
    PSP-->>K: stranica sa adresom, iznosom i QR kodom
    K->>NET: uplata iz novčanika
    loop na 10 s
        CR->>NET: uplate na adresu, visina lanca
    end
    alt tačan iznos viđen u roku i potvrđen
        CR->>PSP: SUCCESS, globalTransactionId = txid
        PSP->>PSP: webhook → parking aktivira sesiju
    else pogrešan iznos
        CR->>PSP: FAILED
        CR->>NET: povraćaj pošiljaocu
    else nema uplate u roku
        CR->>PSP: EXPIRED
    end
```

`txid` se čuva u pluginu (`crypto_deposit`), PSP-u (`psp_transaction.global_transaction_id`) i parkingu
(`payment_transaction.global_transaction_id`), pa se uplata može pratiti od naloga do mreže i nazad.

## Pravila za uplatu

| Uplata | Plaćanje | Novac |
|---|---|---|
| tačan iznos, viđen u roku | `SUCCESS` posle `CRYPTO_CONFIRMATIONS` potvrda (podrazumevano 1), i ako blok stigne posle roka | ostaje |
| pogrešan iznos | `FAILED` | vraća se |
| posle roka | ostaje `EXPIRED` | vraća se |
| druga uplata za isti nalog | ostaje `SUCCESS` | druga se vraća |

**Odlučuje trenutak kada je uplata prvi put viđena na mreži**, a ne kada je potvrđena. On se šalje kao
ACQUIRER_TIMESTAMP, pa za kripto važi isto pravilo za istek tokom produženja kao za karticu i QR
([special-cases.md](special-cases.md)). Posledica: plaćeno vreme teče i dok se čeka blok (oko 10 min).

## Povraćaj

Refundacija koju traži PSP i vraćanje neprihvaćenih uplata koriste isti mehanizam (`DepositReturner`):

1. potpisana transakcija se upiše u bazu **pre slanja**;
2. šalje se uvek ista transakcija, dok je mreža ne potvrdi. Isti izlaz se na mreži može potrošiti samo jednom, pa se
   novac ne može vratiti dvaput;
3. Core za to vreme dobija `PENDING`, a `COMPLETED` tek posle potvrde.

Naknada mreže (oko 110 sat) se odbija od vraćenog iznosa. PSP i parking beleže povraćaj punog iznosa naloga.

## Specijalni slučajevi

| # | Slučaj | Mehanizam |
|---|---|---|
| 1 | promena iznosa | iznos se računa na serveru i poredi sa uplatom u sat; Core dodatno poredi iznos i valutu naloga |
| 2 | mreža, plugin ili Core nisu dostupni | plaćanje se ne menja dok provera ne uspe; rezultat se šalje dok ga Core ne potvrdi; Core pita `GET /payments/{id}`. Posle zastoja vreme uplate se uzima sa mreže, pa kupac ne gubi rok |
| 3 | kupac zatvori stranicu | uplata se prati na serveru; bez uplate plaćanje ističe |
| 4 | dvostruko plaćanje | dupli klik vraća istu adresu; druga uplata se vraća |
| 5 | potvrda kasni | parking proverava status na PSP-u, isto kao za ostale metode |
| 8 | više plaćanja istovremeno | svako plaćanje ima svoju adresu; redovi se zakupljuju (`FOR UPDATE SKIP LOCKED`) |

Slučajevi 6 i 7 se rešavaju u parkingu i ne zavise od načina plaćanja.

## Provera

Pravo plaćanje: u novčanik koji podržava testnet4 (npr. Sparrow) uzeti test novčiće sa
https://mempool.space/testnet4/faucet, pokrenuti plaćanje i skenirati QR kod.

Bez novčanika i čekanja na blokove (skripta glumi mrežu):

```bash
python scripts/crypto_payment_e2e.py
```

## Ograničenja

- Najmanji iznos je 546 sat (oko 46 RSD po kursu od 8,4 miliona RSD); manje iznose mreža ne prenosi ili ih nije moguće vratiti.
- Povraćaj ide na adresu prvog ulaza uplate. Ako je kupac platio sa menjačnice, to je adresa menjačnice.
- Završena plaćanja se prate još 24 h; uplata posle toga se ne vraća sama.
- Uplata koju mreža nikad ne potvrdi ostavlja plaćanje na čekanju dok je mreža ne odbaci.
