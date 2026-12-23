# PH Explorer

Dashboard web locale per esplorare esportazioni SAF di PersonalHub. Il progetto segue il catalogo e gli schemi Room nello stesso repository pubblico. Requisiti e criteri di accettazione sono in [REQUIREMENTS.md](REQUIREMENTS.md). Il servizio usa il Python globale di Fedora, SQLite, Starlette, Uvicorn, Jinja2, RapidFuzz e Pillow.

## Scegli la verifica

- [Import e selezione snapshot](#avvio-su-fedora): una copia SAF verificata
  non è il database live e non prova la presenza degli allegati esterni.
- [Ripetere il collaudo](ACCEPTANCE.md#ripetere-la-verifica) su GitHub Actions con fixture sintetiche. Tieni separati
  export autorizzato e prova di navigazione; il checkpoint del 19 novembre
  non certifica l'installazione di oggi.
- [Manutenzione e accesso](#collaudo-e-manutenzione): runtime e asset Fedora
  hanno un ciclo distinto dagli APK Android. Mantieni l'accesso remoto privato.

## Avvio su Fedora

Dalla radice di PersonalHub:

```sh
python3 -m explorer.app import "/percorso/export.db"
python3 -m explorer.app serve
```

Aprire <http://127.0.0.1:8784/>. L’unità utente `explorer/ph-explorer.service` avvia lo stesso server. L’importazione è manuale al ricevimento di ogni nuovo export. Le schede già aperte restano sullo snapshot selezionato. Il collegamento canonico dalla pagina di un record segue l’export corrente.

Le copie, gli indici derivati e il puntatore corrente risiedono in `~/.local/share/ph-explorer` (0700). Per usare un archivio separato impostare `PH_EXPLORER_STATE` sia all’importazione sia all’avvio. Ogni import controlla intestazione, dimensione, hash Room, tabelle e colonne previste, integrità SQLite e numero di violazioni FK. Un export con journal o WAL laterale viene rifiutato. Le violazioni FK sono segnalabili anche su un DB fisicamente integro. Una nuova versione Room richiede il relativo file di schema nel repository. Il confronto non certifica la presenza di immagini esterne o di archivi separati.

## Architettura

SQLite espone tabelle e schede attraverso una sola applicazione ASGI. PH fornisce il catalogo `docs/DATABASE_RELATIONS.json`, le identità canoniche e gli schemi storici. Il servizio valida l'host HTTP e ascolta sul loopback, con log delle richieste disabilitati. Tutte le destinazioni dei collegamenti sono locali. I valori ricercati e le chiavi possono comparire nella cronologia del proprio browser. Le ricerche salvate risiedono nel browser.

Datasette è stato valutato per template, FK native e plugin. Il launcher installato su Fedora non importa il pacchetto globale e il checkout datasette5 è destinato a un altro archivio. Snapshot multipli con link persistenti, semantica PH e contesto comune tra viste sono gestiti direttamente nel servizio. Di SQLite GUI Analyzer vengono usati due moduli Python indipendenti dalla UI, per interpretare l'intestazione fisica. Origine, revisione e licenza si trovano in `vendor/analyzer`. L’Explorer non effettua carving dei dati cancellati.

## Collaudo e manutenzione

La [checklist delle 30 funzioni](ACCEPTANCE.md) registra prove, copertura e limiti sullo snapshot reale. Le cinque milestone hanno portato allo storage verificato, al percorso ricerca → cella → scheda, alle viste analitiche, al confronto storico e al collaudo desktop/mobile. Il primo checkpoint remoto del 19 novembre è `f55951a4`. Il workflow pubblico [PH Explorer](../.github/workflows/explorer.yml) esegue soltanto test sintetici, inclusa la mappa in Chrome con richieste esterne bloccate. Gli export, le configurazioni locali e il servizio personale rimangono su Fedora.

Per ricostruire un indice mancante per lo snapshot corrente, eseguire `python3 -m explorer.app index`. Una normale importazione lo costruisce automaticamente. Durante la costruzione si può già consultare lo snapshot. Per ripristinare come corrente un export precedentemente verificato, importare di nuovo quel file. Le altre copie e i collegamenti fissati rimangono disponibili.

FEU usa il suo timer utente e il provider `ph_explorer` integrato in `gernalix/fedora-external-updater` al commit `27d3035e`. Il provider legge i pin dell’Analyzer e dei sei pacchetti web, controlla gli upstream e interroga OSV per le versioni npm. Il confronto del 19 novembre ha segnalato leaflet.heat 1.0.1 e d3-hierarchy 3.1.3. Il 23 novembre 2026 gli asset sono stati aggiornati rispettivamente a 1.0.1 e 3.1.3, verificando i digest npm e superando i 31 test locali dell’Explorer, incluso il collaudo browser offline. Gli asset e i file di licenza sono in `static/atlas`, con origine, versione e integrità in [upstream.json](static/atlas/upstream.json).

| Runtime Fedora in uso | Versione della prova | Fonte | Licenza |
|---|---|---|---|
| Python | 3.15.2 | python.org | Python-2.0.1 |
| SQLite | 3.53.4 | sqlite.org | Dominio pubblico / blessing |
| Starlette | 1.8.0 | starlette.dev | BSD-3-Clause |
| Uvicorn | 0.40.0 | uvicorn.org | BSD-3-Clause |
| Jinja2 | 3.1.6 | palletsprojects.com | BSD-3-Clause |
| RapidFuzz | 3.14.5 | github.com/rapidfuzz/RapidFuzz | MIT |
| Pillow | 12.3.0 | python-pillow.github.io | MIT-CMU, RPM Fedora MIT |

Gli RPM sono gestiti dal canale Fedora già monitorato da FEU. Gli aggiornamenti degli asset vendorizzati passano per un worktree isolato, verifica digest/licenze e collaudo della checklist. Il rollback del codice consiste nel revert del commit di aggiornamento attraverso il single-writer, suite PH Explorer su GitHub Actions e riavvio dell’unità utente. Snapshot e cache hanno un ciclo separato. Non serve un rilascio Android.

Il servizio installato usa `systemctl --user start ph-explorer.service`. La verifica di stato è `systemctl --user is-active ph-explorer.service`. Per il Pixel, attivare Tailscale sul telefono e aprire il nome HTTPS di Fedora sulla porta privata 8443. La configurazione installata è consultabile con `tailscale serve status`. Il servizio utente `ph-explorer-pixel.service` usa un socket Unix nella directory privata del runtime. Accetta richieste da Serve solo se il protocollo è HTTPS, il nome richiesto coincide con quello configurato e la LocalAPI di tailscaled associa l’indirizzo di origine allo StableID autorizzato. Le richieste Funnel vengono rifiutate. Lo StableID e il nome HTTPS sono in `~/.config/ph-explorer/pixel.env`. La sostituzione del telefono richiede un nuovo abbinamento esplicito.

Per revocare l’accesso remoto, rimuovere la sola regola con `tailscale serve --https=8443 off` e arrestare l’unità con `systemctl --user disable --now ph-explorer-pixel.service`. Il servizio desktop rimane utilizzabile. Android permette una VPN attiva alla volta: per consultare l’archivio da rete mobile deve essere attiva Tailscale.
