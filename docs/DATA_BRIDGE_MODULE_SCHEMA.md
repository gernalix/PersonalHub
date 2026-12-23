# Data Bridge — schema dei moduli

Parti dall'intento nel [template dell’executor](DATA_BRIDGE_MAPPINGS.md), quindi
usa questa mappa per risolvere modulo, entità, campo, chiave e relazioni.
Applica la modifica solo se `ph-data-bridge schema` pubblica un'azione che
copre l'intero intento sul profilo attivo. Le tabelle Room descrivono il
modello interno. Le proiezioni di lettura e le azioni autorizzate dipendono
dalla build installata.

## Ricavare lo schema esatto

L'[indice JSON per modulo](DATA_BRIDGE_MODULES.json) assegna ogni tabella Room
a un ambito funzionale e identifica gli archivi speciali. Per una tabella,
usa la voce `database.entities` dell'export Room puntato da
[DATABASE_RELATIONS.json](DATABASE_RELATIONS.json) alla chiave
`room_schema_path`. Lì trovi l'oggetto completo con `fields`
(`columnName`, `affinity`, `notNull` e default quando dichiarato),
`primaryKey`, `indices`, `foreignKeys` e `createSql`. Il manifesto delle
relazioni completa Room con chiavi logiche, riferimenti tipizzati,
riferimenti incorporati nel JSON, metadati runtime e tabelle generate.
Per una relazione, verifica il tipo della chiave e individua il record
effettivo da entrambi i lati. Per esempio, un ID locale di People, il suo
`public_id` e un ID canonico di Hub hanno contratti distinti.

Da Fedora, nella radice di un checkout PH, il comando seguente stampa il
contratto di un modulo a partire dai file versionati. Sostituisci `timer`
con una qualsiasi chiave in `modules`.

```bash
python3 - timer <<'PY'
import json
import sys
from pathlib import Path

modules = json.loads(Path("docs/DATA_BRIDGE_MODULES.json").read_text())["modules"]
manifest = json.loads(Path("docs/DATABASE_RELATIONS.json").read_text())
room = json.loads(Path(manifest["room_schema_path"]).read_text())["database"]
module = modules[sys.argv[1]]
tables = set(module["tables"])
if "room_json" in module:
    tables.add(module["room_json"]["table"])
for field in ("version", "identityHash"):
    expected = manifest["room_schema_version" if field == "version" else "room_identity_hash"]
    if room[field] != expected:
        raise SystemExit(f"Room and relation manifest disagree on {field}")
entities = {entity["tableName"]: entity for entity in room["entities"]}
edges = {
    key: [edge for edge in manifest[key] if edge["source"] in tables or edge.get("target") in tables]
    for key in ("sqlite_foreign_keys", "logical_foreign_keys", "typed_references", "embedded_references")
}
result = {
    "room_version": room["version"],
    "module": module,
    "entities": [entities[table] for table in sorted(tables)],
    "relations": edges,
}
if sys.argv[1] == "timer":
    result["snapshot_json_links"] = manifest["snapshot_json_links"]
if sys.argv[1] == "infrastructure":
    for key in ("runtime_tables", "runtime_sql_foreign_keys", "generated_table_families"):
        result[key] = manifest[key]
print(json.dumps(result, indent=2, ensure_ascii=False))
PY
```

Confronta `status.schema_version` con `room_version`. Se differiscono,
consulta l'export Room della versione riportata dal dispositivo e dai
precedenza allo `schema` live per chiavi, colonne e azioni del bridge.
In `search` il filtro riguarda una colonna proiettata. Dopo `search`
rileggi la chiave pubblicata e verifica la revisione e le relazioni.
L'indice indica le chiavi del bridge, che a volte differiscono dalla
primary key Room. Per richieste su più moduli, unisci le loro mappature
risolvendo i riferimenti secondo il manifesto.

## Destinazioni per modulo

### People

- Il record base è `contacts` (`id` locale, `public_id` per il bridge).
  I valori nativi stanno in `contact_fields.value`, selezionati da
  `contact_id` e `field_type`. Usa il [catalogo dei tipi People](DATA_BRIDGE_MAPPINGS.md#people).
  Indirizzi testuali e indirizzi riferiti a Places usano il percorso People
  appropriato. Il riferimento al luogo segue il contratto di `source`.
- Titolo, tipo e proprietario di un campo personalizzato stanno in
  `contact_custom_field_definitions`. Il valore si collega tramite
  `contact_fields.custom_definition_id`. Un campo locale generico ha
  `kind = GENERIC` e `owner_contact_id` del contatto.
- Tag, ricerche salvate, iniziative, collegamenti di messaggistica e foto
  seguono le rispettive entità dell'indice. L'editor People gestisce i campi
  nativi, le relazioni, l'archiviazione e l'eliminazione.

### Soldi

- Una spesa, entrata o correzione individua `finance_transactions.uuid`.
  Mappa importo in `amount`, valuta in `currency`, data in `occurredAt`,
  conto tramite `accountId`, titolo tramite `titleId`, luogo tramite
  `placeId`, persona tramite la relazione People e testo libero in `notes`.
  Risolvi i riferimenti nelle tabelle proprietarie.
- Per un acquisto con righe, usa `finance_line_items.transactionId`,
  `name`, `quantity`, `unitPrice` e il riferimento facoltativo
  `productId`. Distingui la riga acquistata da `finance_products`.
  Catena e negozio seguono `finance_chains` e `finance_stores`.
- Trasferimenti collegano due transazioni tramite `finance_transfers`.
  Regole ricorrenti e singole eccezioni appartengono rispettivamente a
  `finance_recurrences` e `finance_recurrence_overrides`. Carte,
  allegati, tag, macro e oggetti posseduti hanno entità dedicate. Gli indici
  foto sono derivati. Per scritture diverse dall'importo ordinario usa
  l'editor Soldi della relativa entità.

### Timer

- In `sessions`, usa `canonical_id` per il bridge e `id` per le
  relazioni locali. Titolo, inizio, fine e scadenza programmata sono
  `title`, `start_ms`, `end_ms`, `expected_end_ms`.
  «Cambia l'orario» riguarda la sessione selezionata e il significato
  dell'estremo indicato. Calcola i timestamp con il fuso pertinente.
- L'evento registrato è `quick_event_entries`, con data in `timestamp_ms` e
  parametri in `quick_event_entry_field_values`. Template, definizioni,
  macro, ordinamento e tag seguono le proprie tabelle. I tag Timer hanno
  namespace distinti per Now, Events e Since When.
- Stato oggetto di compatibilità Timer, tra cui task, tag legacy e catene,
  va risolto con `snapshot.json` e `snapshot_json_links`. Il proprietario
  Timer gestisce snapshot, cronologia ed effetti. Il bridge modifica solo
  gli estremi di sessioni supportate.

### Places

- Usa `places.uuid` per identificare il luogo. Nome breve, indirizzo,
  latitudine/longitudine, raggio e note corrispondono a `nickname`,
  `address`, `lat`/`lon`, `radius_m` e `notes`.
  Preferisci l'UUID a una corrispondenza solo testuale.
- Un check-in/check-out è un evento di `place_events` con `place_id`,
  `session_uuid`, `event_type` e `timestamp`. Tentativi d'identificazione,
  geofence, alias, collegamenti e tag restano nelle entità dedicate.
  Metadati geocodificati e distanze memorizzate sono calcolati dal modulo.
- `archived=1` identifica l’archivio. Anche un singolo evento impedisce
  l’eliminazione del luogo. `places_review` e `places.retire_imports`
  consentono la rimozione verificata degli indici di importazione dismessi
  e l’archiviazione dei soli luoghi approvati. Vedi [Data Bridge](DATA_BRIDGE.md).
- `places.merge` modifica la topologia. Distingui la direzione (conserva
  `key`, incorpora `source`) e controlla i riferimenti. In presenza di
  geofence o alert attivi usa il percorso interattivo.

### Substances

- Nome, tipo, scorta e unità appartengono a `substances`. «Ho assunto»
  crea un'assunzione `intake_events` legata tramite `substance_id`,
  con `timestamp_ms`, `dose` e `dose_unit`. Lascia al modulo il calcolo
  di quantità e delta di scorta. Una correzione di inventario appartiene
  a `stock_adjustments`, con `delta` nell'unità di scorta e nota di
  motivazione quando richiesta.
- Una ricetta appartiene a `prescriptions`. Quantità, date, frequenza e
  promemoria hanno campi dedicati. I riferimenti a medico e transazione
  seguono il manifesto. Interazioni e macro usano rispettivamente
  `interaction_rules`/`interaction_targets` e `macros`/`macro_items`.
  Esegui le modifiche con il proprietario Substances.

### WordPulse

- Parola acquisita in `word_entries.original_word`, sessione in
  `wordpulse_sessions`, correzione attraverso `correction_events` e
  campo `original_word_entry_id`. Gli orari con suffisso `_utc_ms`
  sono epoch ms. Le sessioni non hanno una colonna Room `title`.
- Le misure di digitazione sono campi acquisiti. Una prova di vigilanza è
  un record di `pvt_results`, con tempi, conteggi e indicatori calcolati.
  Usa i flussi nativi per registrazione, correzione ed eliminazione.

### Shipments

- Nel JSON `shipments.v1`, registra un identificativo in
  `shipments[].tracking[]` e il corriere in `carrier`. Usa `title` per il
  nome, `eta` per il giorno di consegna previsto, `deadline` per il
  termine del ritiro, `pickupCode` per il codice, `placeId` per l'UUID
  Places del punto di ritiro, `link` per l'URL e `reminders` per gli avvisi.
  Tracking e codici restano stringhe. Gli eventi conservano la provenienza.
- L'ordine collegato è `orderId` verso `orders[].id`. Pagamento e
  prodotto sono riferimenti distinti negli array `payments` e `products`
  (UUID di transazione e di riga Soldi). Il codec è elencato nell'indice.
  Usa Shipments per scrivere, con le regole del modulo per campi manuali,
  parser e promemoria.

### Sesso

- L'incontro è `sex_encounters`. Usa `inizio`/`fine` per i tempi,
  `partner_id` per la persona, `luogo_id` per il luogo e
  `timer_session_id` per la sessione. Risolvi ciascuna chiave tramite
  il manifesto. Le risposte corrispondono ai campi condizionali del form.
  Consulta l'asset indicato nell'indice per ID, tipi e condizioni.
  Il wizard valida ogni creazione, aggiornamento o rimozione.

### Notifications e Unified Conversations

- Il payload di una notifica appartiene a `events` nell'archivio
  `notifications.sqlite`. Contenuto, identità e appartenenza a una
  conversazione seguono `messages`, `identities`, `conversations` e
  `message_sources`. Per associazioni a People usa `people_mappings`
  con profilo, persona, tipo di destinazione e ID. Le DDL esatte sono nelle
  sorgenti dell'archivio indicate nell'indice. L'app gestisce acquisizione,
  normalizzazione e associazioni.

### Since When e Countdown

- Entrambi usano `since_when_counters`. Il tipo è `mode`, il nome
  `title`, le unità di visualizzazione `display_units_json`.
  `initial_timestamp` è l'inizio di Since When e il bersaglio del
  Countdown. L'eventuale fine di un intervallo è `end_timestamp`.
  Associa tag e sorgenti dal relativo editor, rispettando il namespace e
  il tipo di identità.

### Alerts, tag, Context, risorse, impostazioni e History

- Regola, trigger, tipo di bersaglio, stato, messaggio e cooldown vanno in
  `alert_rules`. I bersagli per tag Places seguono
  `alert_place_tag_targets`. Risolvi il dominio prima di selezionare un ID
  e usa il proprietario della regola.
- I tag condivisi sono `hub_tags`. Namespace, nome, gerarchia e
  assegnazioni restano distinti. `hub_tag_assignments` collega un
  `target_binding_id` alla relativa entità. Per un contesto usa
  `hub_contexts`, `hub_context_members` e l'eventuale tipo con i propri
  campi. Un allegato, URL o nota collegata va in `hub_resources` con
  `kind`, `title`, `value` e il relativo collegamento del modulo.
- Per Settings e Workflowy parti dal proprietario in
  [.codex/CODE_MAP.tsv](../.codex/CODE_MAP.tsv). Le preferenze portabili
  condividono `hub_preferences` e distinguono i payload con `namespace`.
  Per indici, cache, journal, backup, History e identificativi tecnici
  usa le funzioni del proprietario. Per annullare una modifica bridge
  usa la relativa ricevuta nel flusso Undo.

## Mantenimento

Se cambia la struttura Room, aggiorna il catalogo delle relazioni e
l'assegnazione delle nuove tabelle nell'indice JSON. Per una modifica
della superficie bridge aggiorna l'indice, la mappa d'intenti e gli esempi
insieme ai corrispondenti `BridgeRead` e `BridgeOperations`.
