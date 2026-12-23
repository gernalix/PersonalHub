# PersonalHub Data Bridge

Il bridge collega la CLI Fedora al database interno del profilo attivo sul
Pixel. PersonalHub applica le modifiche attraverso i proprietari dei dati e
le registra nella cronologia locale esistente. L'app continua a funzionare
anche quando Fedora, 1Password o ChatGPT sono irraggiungibili.

## Prima attivazione

Il punto di ingresso Fedora è `~/.local/bin/ph-data-bridge`, collegato al
client `tools/ph_data_bridge.py` del checkout canonico. Il comando usa ADB,
OpenSSL e il lettore 1Password su Fedora. La funzionalità è disponibile nella
distribuzione locale a partire dalla versione 104.

1. Su Fedora, esegui `ph-data-bridge pair` e annota l'impronta mostrata.
2. Sul Pixel apri PersonalHub → Impostazioni → Data Bridge. Confronta
   l'impronta, scegli se consentire anche le modifiche e premi **Autorizza
   accesso permanente**. La chiave pubblica proposta resta disponibile per 15
   minuti o fino alla chiusura del processo. Se serve, `ph-data-bridge
   public-key` mostra la chiave pubblica da incollare nella stessa schermata.
3. Su Fedora, esegui `ph-data-bridge status`. La risposta conferma versione
   del protocollo, schema, profilo e permessi effettivi.

La schermata permette di passare a sola lettura e di revocare la chiave.
L'autorizzazione vale solo per il profilo attivo durante l'attivazione.
Cambio profilo e sostituzione del database passano per le barriere esistenti di
PersonalHub. La chiave pubblica resta nelle impostazioni locali del dispositivo
attraverso gli aggiornamenti e i riavvii, fuori dai backup. Dopo un riavvio del
Pixel valgono lo sblocco Android iniziale e la disponibilità dell'ADB già
autorizzato. Fedora usa la connessione USB o Wireless Debugging già disponibile.

## Agenti Web, Desktop e CLI

ChatGPT Web seleziona il dispositivo **fedora** in Remote Desktop Commander
ed esegue `~/.local/bin/ph-data-bridge status` con `start_process`.
Desktop e Codex CLI usano lo stesso comando nel terminale locale. L'output è
un oggetto JSON con `ok` e `data`, oppure con `ok: false` ed `error`.
Lo stdout può contenere dati personali per le letture esplicitamente
richieste. Conservali solo se necessario all'operazione.

Per i comandi parametrici, passa un oggetto JSON su stdin. Con RDC usa un
processo separato e, per dati sensibili, passa il corpo con un pipe protetto
o con l'input del processo. Conserva solo l'identificativo dell'operazione nei
log dell'agente. Prima di ogni modifica, individua i record richiesti, verifica
le revisioni con una lettura, prova `preview` e rispetta l'autorizzazione
corrente dell'utente. L'autorizzazione del client sul Pixel concede capacità
tecniche al client. La scelta dei dati da cambiare resta all'utente.

Per assegnare ogni informazione al suo campo nativo e controllare la copertura
delle azioni prima di scrivere, segui le [mappature per l’executor](DATA_BRIDGE_MAPPINGS.md).
Per individuare tabelle, chiavi e colonne esatte, usa lo [schema dei moduli](DATA_BRIDGE_MODULE_SCHEMA.md).

| Comando | Input JSON su stdin | Risultato |
| --- | --- | --- |
| `status` | — | Connessione, schema, permessi e profilo |
| `schema` | — | Entità, colonne, chiavi, collegamenti e argomenti delle azioni supportate |
| `search` | `entity`, facoltativi `q`, `field` + `equals`, `after`, `limit` | Record e revisioni, fino a 50 per pagina. `after` è la chiave dell'ultimo record, come stringa |
| `places_review` | nessuno | Conteggi e revisioni di luoghi e visite, indici dismessi e numero di candidati all’archiviazione |
| `read` | `entity`, `key` | Record, revisione e relazioni dirette con i relativi record. Luoghi include anche `graph_revision` |
| `preview` | `id`, `changes` | Simulazione sul database interno con rollback. Gli ID delle righe create in anteprima sono provvisori |
| `apply` | Identico all'input di `preview` | Commit atomico, ricevuta History e readback |
| `latest` | — | Ultima operazione bridge ancora attiva, o `not_found` |
| `receipt` | `id` | Identificativo History, origine, timestamp, righe e colonne modificate, eventuale Undo |
| `verify` | `id` | Confronta i valori registrati al commit con quelli attuali nel DB |
| `undo` | `id` nuovo, `operation` originale | Invoca l'inverso locale esistente se applicabile e restituisce la ricevuta della compensazione |

`id` è un UUID in minuscolo scelto dall'agente. In caso di timeout o
disconnessione dopo l'invio, consulta `receipt` e ritenta solo con lo stesso
`id` e lo stesso corpo logico. Cambiare il payload conservando il medesimo
`id` restituisce `id_conflict`. Se la revisione è vecchia, rileggi il record
e ripeti l'anteprima con un nuovo ID. Gli esiti `busy`, `timeout` e
`indeterminate` sono recuperabili senza duplicare la modifica.

Codici di uscita. `0` successo. `2` richiesta invalida o azione non
disponibile. `3` problema di chiave, permesso, profilo o bridge disabilitato.
`4` trasporto indisponibile o esito incerto. `5` conflitto o vincolo di
dominio. `6` dato o ricevuta assente. `7` verifica fallita.

## Geofence Diagnostics (read-only)

`geofence_history` is a private-distribution, authenticated, profile-scoped
read command. It accepts `kind` (`coverage`, `transition`, `notification`, `visit`),
optional `from_ms`, `to_ms` (epoch milliseconds, inclusive), `q` (place name
or UUID), `before` (opaque cursor returned by the prior page), and
`limit` (1–50, default 10). Responses are byte-bounded; use `next_before`
to continue. No write permission or database modification is required.

```bash
printf '%s' '{"kind":"notification","q":"Example place","limit":10}' | ph-data-bridge geofence_history
```

The `visit` page reads saved check-ins and check-outs in the last 30 days
from the active profile, including visits saved by earlier versions. It uses
event time and the current place name. Each row has `event_at_ms`, `event_type`,
`origin` (MANUAL, AUTOMATIC, CONFIRMED, IMPORTED or OTHER), `missed_check_in`,
place name and ID. Notes, coordinates and raw provider text stay private.
The totals `missed_check_ins`, `automatic_check_ins`, `manual_check_outs` and
`automatic_check_outs` cover the entire matching range and repeat on each page.
Every saved manual check-in counts as a miss, including a manual visit with
both endpoints. The check-out is classified independently. Undo and edits
are reflected on refresh. The journal's file size and damage fields only apply
to the other three kinds. Use the returned cursor unchanged with the same
filter. The Visits section in Geofence diagnostics uses this same projection.

For coverage at a particular instant, use equal from/to timestamps and inspect
the row at that instant or `coverage_before_range`. Acknowledged rows include
the entire selected place set and technical fence. ATTEMPT/UNKNOWN are not
proof of platform membership. The returned baseline describes the last
retained observation, not an independently queried live Play Services list.
Notifications include post attempt/acknowledgment, chosen answer and whether it
was applied, dismissal, automatic cancellation, or expiry with no observed
answer. A post acknowledgment is not proof the user saw the notification.
Automatic visits have `prompt_type` AUTO_CHECK_IN/AUTO_CHECK_OUT,
`visit_recorded=true`, and an event-bound Undo response. RECORDED/EXPIRED/
DISMISSED/CANCELLED describe the automatic notice lifecycle, not reversal of
the saved visit; UNDONE requires an applied Undo. Transition outcomes include
automatic decisions, overlap preferences, local learned exclusions and exit
holds. The diagnostic files are not Room tables or part of automatic backups.
The learned rules themselves are profile-local canonical SQLite preferences
(`places.geofence.learning.v1`), not inferred from diagnostic retention.
Retention is up to 30 days or 32 MiB per profile, pruned on access; evidence
before installation or before the retained range is unavailable. Access via the
existing bridge still requires the Pixel's authorized transport and grant.

## Mutazioni disponibili

- `finance.set_amount` corregge l'importo a libro mastro di una transazione
  ordinaria. La chiave è `finance_transactions.uuid`. Passa `revision` e
  `amount` come stringa decimale, ad esempio `"-21.50"`. L'operazione conserva
  prodotti, allegati e collegamenti. Trasferimenti e ricorrenze richiedono i
  rispettivi editor.
- `people.create` importa un contatto con `name` e `note` facoltativa.
  `people.save_local_field` crea o aggiorna un campo personalizzato generico
  locale. Usa `key` con il `public_id` del contatto, `revision`, `title`
  ed eventuali `definition`, `value`, `description`. Per cancellare il
  campo, usa `people.delete_local_field` con `key`, `revision` e
  `definition`. I campi universali e i collegamenti conservano le proprie
  procedure People.
- `timer.set_closed_times` aggiorna `start_ms` e `end_ms` di una sessione
  chiusa senza scadenza, con `key` uguale a `sessions.canonical_id` e
  `revision`. Le sessioni in corso, con scadenza o con effetti Timer
  pendenti richiedono il percorso interattivo che li possiede.
- `places.merge` conserva il luogo `key` e incorpora `source`. Passa
  `revision`, `source_revision` e `graph_revision` dalla lettura live.
  Usa un'operazione dedicata. Il proprietario Luoghi controlla i conflitti e
  conserva il backup privato pre-fusione. Fusioni con alert o geofence attivi
  richiedono il percorso Luoghi interattivo. La fusione aggiorna gli alias
  canonici e i riferimenti del modulo. L'inverso automatico della fusione
  non è disponibile.

- `places.retire_imports` è un'azione esclusiva per smantellare gli indici di
  importazione senza eliminare luoghi o visite. Verifica prima il profilo,
  l'elenco completo dei luoghi con `search` e il risultato di `places_review`.
  Controlla che `catalog_retired` confermi l’assenza di preferenze e file
  del catalogo. Fermati se `unvisited_imports` è diverso da zero. Questi casi richiedono un
  esame separato prima di rimuovere i collegamenti di origine.
  Fornisci `profile`, `revision` dalla lettura e `archive` con i soli UUID
  approvati, distinti e ordinati, da zero a 300. Il luogo da archiviare deve
  avere origine e collegamento Google, almeno un evento, nessuna precedente
  scelta di collezione e risultare attivo. Un link su un luogo personale
  non lo rende importato.
  Sia `preview` sia `apply` verificano lo stato e provano l'operazione su una
  copia di DatabaseVault. Controlla le chiavi e gli effetti nell'anteprima.
  Sono consentiti solo il flag `archived`, le rimozioni indicate da `remove`
  e la conservazione delle regole disabilitate tramite `USER_OPT_OUT`.
  Confronta `places_revision` (campi escluso il flag) ed `events_revision`
  prima e dopo. Riusa ID e contenuto per `apply`. Conserva il riferimento
  privato `pre_retirement_backup` e verifica `receipt` e `verify`. In caso
  di timeout leggi la ricevuta prima di qualsiasi altra azione. Non c’è
  annullamento automatico. Il recupero richiede il backup verificato.

Una richiesta `apply` accetta da 1 a 16 azioni compatibili. Il bridge
rifiuta azioni su moduli privi di un adapter. L'importazione strutturata usa
gli stessi adapter in batch atomici. Gli allegati e i dettagli delle carte
restano fuori dalla superficie di lettura. I valori precedenti e successivi
rimangono nel giornale locale di PH. L'Undo verifica riferimenti e stato
corrente prima di compensare.

## Trasporto e credenziale

Un provider Android protetto da `android.permission.DUMP` accetta il
bootstrap solo dall'UID Android della shell ADB. Il provider crea un socket
Unix Android per una richiesta. Fedora lo raggiunge via ADB e un socket in una
directory privata sotto `/run/user`. La sessione termina dopo la risposta o
allo scadere dei limiti. Nessun listener TCP, processo di polling o servizio
aggiuntivo. Il trasporto ADB usa la connessione già autorizzata. Ogni richiesta
firma una sfida casuale e il payload completo con ECDSA P-256. Le operazioni
persistono nel giornale Room e possono essere rilette dopo una disconnessione.
Il bridge usa i segnali esistenti di commit, invalidazione Room e auto-export
SAF. L'export SAF resta una copia.

SAF e PH Explorer leggono copie. Tailscale è utile per PH Explorer e altri
servizi Fedora, ma non dà accesso al database privato Android. Un server di
rete Android aggiungerebbe una porta e un ciclo di vita da mantenere. La CLI
usa direttamente il trasporto locale. RDC esegue la stessa CLI e non serve
un adapter MCP aggiuntivo.

La CLI usa il riferimento 1Password `FEDORA_PERSONALHUB_DATA_BRIDGE` nel runtime
Fedora dell’utente autorizzato. Il campo `CLIENT_KEY_PKCS8_B64` contiene la
chiave client. `op-credential` lo rilegge per ogni richiesta. OpenSSL riceve
la chiave tramite un descriptor effimero. Nessun file chiave persistente su
Fedora e nessun segreto sul Pixel. Per ruotare l'identità, revoca sul Pixel,
ruota il campo nel vault seguendo la procedura 1Password, poi ripeti
l'autorizzazione iniziale. La build Play omette l'endpoint e la sua
impostazione.
