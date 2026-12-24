# PersonalHub — catalogo delle relazioni e navigazione indipendente

**Fonte machine-readable:** [`DATABASE_RELATIONS.json`](DATABASE_RELATIONS.json). **Verifica:** `python3 tools/check_database_relations.py`. Contratto documentale v1, collegato allo **schema Room 30**. Questo documento non modifica lo schema, i dati o l'applicazione.

## Perché esiste

Il file SQLite esportato deve potersi esplorare senza installare PH o leggerne il codice. Un valore che rappresenta un riferimento dovrebbe condurre al record di destinazione e, in direzione inversa, ai record che fanno riferimento a quell'entità. Il catalogo distingue i collegamenti verificabili tramite `PRAGMA foreign_key_list` dai collegamenti semantici che SQLite non può dichiarare direttamente.

**Autorità:** `PersonalHubDatabase` + schema JSON Room sono l'autorità per nomi, colonne e FK SQL. `canonical-identities.json` classifica le identità persistenti. Questo manifesto è il contratto documentale delle **relazioni**, non una seconda autorità di scrittura o migrazione. La classificazione semantica va aggiornata quando cambiano i modelli di dominio.

## Copertura verificata

| Elemento | Schema / catalogo |
|---|---:|
| Tabelle Room inventariate con PK e colonne | 104 |
| Foreign key SQLite native (navigabili automaticamente dai client che le supportano) | 70 |
| Collegamenti diretti fra chiavi univoche **senza** FK SQL | 38 |
| Riferimenti dipendenti da tipo/namespace/tabella | 15 |
| Contenitori o colonne con riferimenti JSON / payload | 35 |
| Percorsi di riferimento identificati *dentro* `snapshot.json` | 16 |
| Tabelle runtime opzionali catalogate | 17 |
| FK aggiuntive delle tabelle runtime opzionali (allegati e conteggi dei check-in) | 3 |

Le **70 + 39 = 109** relazioni dirette costituiscono un sottoinsieme misurabile: **70/109 = 64,22%** sono rappresentate da vere FK SQL. **Non** è la percentuale di *tutte* le relazioni possibili di PH: JSON, cronologia storica, riferimenti a entità cancellate o esterne e archivi ausiliari non hanno un denominatore numerico comparabile.

### Strati del manifesto

Per Workflowy il profilo conserva il registro in `hub_preferences` nei namespace `workflowy.index.v3.*`. La cache `workflowy_export_links` permette di aprire gli originali da PH. Entrambi seguono il backup del profilo. Gli identificativi remoti non sono chiavi di record PH. I collegamenti richiedono la verifica del profilo attivo e della generazione della credenziale locale. La chiave API resta fuori dal database.

| Proprietà JSON | Funzione | Navigazione |
|---|---|---|
| `room_tables` | Inventario completo di ogni tabella, PK e colonna Room | Elenco e row page |
| `sqlite_foreign_keys` | FK effettive dichiarate in Room/SQLite | Link e backlink nativi |
| `logical_foreign_keys` | Riferimenti diretti verso PK/chiave univoca senza vincolo SQL | Richiede metadata/link resolver esterno |
| `typed_references` | Coppie tipo+ID o tabella+chiave locale | Resolver per tipo, poi backlink filtrati |
| `embedded_references` | Colonne JSON, payload di cronologia e identità virtuali | Estrazione JSON con compatibilità di versione |
| `snapshot_json_links` | Percorsi concreti nel grafo JSON Timer | Navigazione dentro il documento, non FK SQL |
| `reviewed_columns` | Identità proprie, namespace, correlazioni, riferimenti a provider, falsi positivi | Non creare falsi backlink |
| `runtime_tables` / `generated_table_families` | Tabelle di supporto, backup, indici FTS | Esplorazione tecnica, non automaticamente domain entities |

### Esempi: da un modulo all'altro

- **Soldi:** `finance_transactions.personId → contacts.id`, `finance_transactions.recurrenceId → finance_recurrences.id`, `finance_recurrences.placeId → places.uuid`. I link fra transazioni, conti, prodotti e scontrini già dotati di FK restano elencati separatamente fra le 70 relazioni native.
  Per **Banks**, `hub_preferences[namespace='soldi.banking.v1'].json.reconciliation.account_links` contiene riferimenti `ID bancario esterno → finance_accounts.id` (semantici, non FK SQL). Se l'account locale manca dopo un ripristino, PH lo ricrea preservando l'ID precedentemente associato ove possibile; se non era mai collegato, genera un ID locale stabile e salva il mapping. Le risposte originali restano separate nel namespace `soldi.banking.raw.v1.*`: non sono transazioni del libro mastro `finance_transactions`. Un account bancario multivaluta richiede ancora collegamenti espliciti, perché il conto contabile ha una sola valuta. L'array `transaction_ids` nella risposta raw collega ogni riga originale al corrispondente ID opaco di Banks. Le mappe `accepted_suggestions` e `matched_transactions` risolvono il movimento contabile, quando esiste. La carta osservata si identifica tramite banca e ultime cifre, con conflitti conservati per la revisione.
- **Spedizioni:** il documento `hub_preferences[namespace='shipments.v1'].json` lega `shipments[].orderId → orders[].id` e `shipments[].placeId → places.uuid`. Ordini e spedizioni hanno ID UUID stabili interni al profilo. `orders[].payments[] → finance_transactions.uuid` e `orders[].products[] → finance_line_items.uuid` risolvono collegamenti a Soldi. Stato, consegna stimata e scadenza possono puntare all’evento di provenienza nella cronologia del pacco. Sono riferimenti semantici con destinazioni facoltative. Le chiavi di `notified[]` e `attemptedReminders[]` iniziano con l’ID della spedizione. Per `pickup` la versione rimanda all’evento di disponibilità. Un tentativo può restare senza conferma.
- **Sesso:** `sex_encounters.partner_id → contacts.public_id` e `luogo_id → places.uuid` sono FK native facoltative. `timer_session_id → sessions.canonical_id` è un riferimento logico per preservare il collegamento alla sessione anche se la proiezione Timer viene ricostruita. I tre riferimenti storici non confermati restano stringhe; le bozze in `hub_preferences[namespace='sesso.draft.v1']` hanno riferimenti JSON documentati.
- **People:** `contact_custom_field_definitions.owner_contact_id → contacts.id` (NULL = universale); `contact_fields.custom_definition_id → contact_custom_field_definitions.id` (NULL = campo standard). Ogni valore ha il proprio contatto, una definizione stabile e timestamp indipendenti; nessuna duplicazione delle definizioni universali o riga vuota obbligatoria.
- **Luoghi:** `check_in_attempts.selected_place_id → places.uuid` e `matched_place_id → places.uuid`; `place_links.owner_id` richiede `owner_app` + `owner_type`. `place_events.session_uuid` è un identificatore di gruppo, **non** un FK verso `sessions` (Timer).
  Nel log geofence `place_uuid` identifica un luogo salvato o un suo alias. Le vecchie copie possono contenere segnali virtuali `osm:*` senza luogo corrispondente.
  `places.archived` distingue Saved da Archive. Le visite e la loro provenienza restano in `place_events` anche dopo l’archiviazione. Ogni evento associato protegge il luogo dall’eliminazione. La pulizia esplicita rimuove i precedenti marcatori di collezione, le sole associazioni tecniche dell’importatore, i metadati del catalogo e i segnali virtuali. Conserva le disattivazioni individuali con `USER_OPT_OUT`.
  La tabella derivata `place_check_in_counts` usa `place_id → places.uuid` come chiave primaria e FK con cancellazione a cascata. Ogni luogo ha un totale `check_ins` inizializzato dai record `CHECK_IN` di `place_events`. I trigger aggiornano il totale nella stessa transazione di inserimenti, modifiche, cancellazioni e fusioni. Le vecchie copie prive della tabella e dei trigger restano compatibili.
  Il documento `hub_preferences[namespace='places.geofence.learning.v1'].json` conserva `zones[].placeId → places.uuid` e `exitHold.placeId → places.uuid`; `exitHold.sessionUuid` identifica il gruppo degli eventi Luoghi della visita riaperta. Le zone sono locali al luogo e al profilo, orfane e non applicate se il luogo non esiste più. Nessun nuovo vincolo SQLite o schema.
  Le chiavi degli oggetti `hub_preferences[namespace='places.automatic-tags.v1'].json` e `hub_preferences[namespace='places.automatic-radius.v1'].json` corrispondono a `places.uuid` nello stesso profilo. Il primo conserva le proposte considerate, incluse quelle rimosse manualmente. Il secondo conserva l’ultimo raggio automatico o zero per una scelta manuale.
- **Sostanze:** `intake_events.prescription_id → prescriptions.id`; `prescriptions.doctor_contact_id → contacts.id`, `finance_transaction_id → finance_transactions.id`.
- **WordPulse:** `correction_events.original_word_entry_id → word_entries.id`; sessione corrente e correzioni si collegano a `wordpulse_sessions.id`.
- **Timer:** collegamenti tra quick events, template, macro, valori e sessioni; i tag puntano però a `snapshot.json.tags[].id`, non a `hub_tags.id`. Le catene e molte entità Timer persistono anche nel JSON versionato. Nelle righe `mutation_events` con sorgente `timer_expiry_runtime`, `entity_id` registra il valore locale di `sessions.id` alla scadenza. Correlare le fasi tramite `transaction_id` nello stesso profilo. Verificare scadenza e revisione prima di associare una riga corrente.
- **Hub e cronologia:** `hub_entity_bindings.canonical_id → hub_entities.canonical_id`; `hub_entities.local_table` + `local_key` puntano a tabelle diverse. `hub_activity_log.source_table` + `source_row_key` può riferirsi a una riga storica ormai cancellata.

L’evento `timer.alert.trash_purged` in `mutation_events` collega `context_json.field_epoch` e `field_revision` alla riga `timeFenceRules` di `hub_snapshot_field_revisions`. Il controllo di integrità accetta il passaggio a zero avvisi se la revisione corrisponde allo svuotamento confermato e l’evento registra zero avvisi residui.

**Fusione Luoghi:** `places.uuid` del luogo conservato resta stabile; il vecchio UUID è registrato in `hub_entity_aliases.alias_canonical_id → canonical_id` con lifecycle `MERGED`. Il nome alternativo resta in `place_aliases`, i collegamenti di dominio in `place_links`. Eventi, tag, contesti, riferimenti Soldi, regole e geofence vengono riallocati nella stessa transazione; gli snapshot storici conservano gli ID originali e Undo risolve l’alias. I conflitti non risolvibili senza perdita di dati bloccano la fusione. Le cache percorso non vengono riutilizzate.

Gli identificativi `canonical_id` delle righe di dominio **non sono automaticamente foreign key**: rappresentano anche l'identità propria della riga. Si possono usare per trovare il suo record in `hub_entities` senza pretendere che ogni ID sia un vincolo SQLite. Analogamente, ID esterni (provider, modelli di analisi, URI originali) non vanno confusi con chiavi relazionali interne.

## Confronto con un'esportazione reale (18 novembre 2026)

Lettura **solo strutturale, in sola lettura** di `personalhub-2026-11-18-1619.db` su Fedora, senza estrarre valori personali:

| Oggetto osservato | Numero |
|---|---:|
| Tabelle totali | 178 |
| Tabelle Room v28 | 102 |
| Tabelle ausiliarie non Room | 76 |
| Di cui tabelle/ombre FTS4 per History | 65 |
| Altre tabelle tecniche non Room (inclusi `room_master_table`, `android_metadata`) | 11 |
| Viste SQLite | 20 |
| FK SQL complessive effettivamente presenti | 66 |

Le viste includono **11** `export_*_utc_z` interrogabili per i timestamp UTC e **9** vecchie `v_health_*` **non interrogabili**, perché referenziano tabelle Health assenti. Il catalogo le registra come evidenza storica, non le considera relazioni funzionanti né le elimina. Anche lo stato della singola esportazione non equivale a quello di ogni installazione futura.

Nel JSON Timer del campione alcune relazioni sono orfane: `quickEventEntries[].templateId` corrisponde a un template in **608 casi su 609**; `quickEventFieldValues[].entryId` corrisponde a un evento in **410 su 413**. Un esploratore deve rendere leggibili questi collegamenti mancanti, non nascondere i record o inventare una destinazione. Questi conteggi riguardano il solo campione, non una garanzia applicativa.

La tabella runtime `notification_history` registra soltanto eventi delle notifiche emesse da PH. `emission_id` è una correlazione interna; `entity_kind` e `entity_id` sono riferimenti storici facoltativi, senza FK né associazioni inferite. L'archivio delle altre app rimane separato.

L'archivio ausiliario **`notifications.sqlite`** è un database separato, con proprie identità e mapping verso contatti PH: non è incluso nelle 178 tabelle del file principale. Viene nominato nella sezione `auxiliary_databases` del manifesto, senza attribuirgli falsi vincoli SQL cross-file.

## Navigazione nei valori ricorrenti

La proiezione `HubValueIndex` ricostruisce le associazioni in memoria. Mantiene
le identità canoniche, distingue i campi personalizzati per definizione e
deduplica i percorsi verso lo stesso record. I riferimenti locali delle righe
prodotto, delle variazioni di scorta e dei dati contenuti in JSON restano nel
rispettivo ambito. L'uguaglianza di due nomi o dei testi di due notifiche non
crea un collegamento personale. Restano invariati schema 30, chiavi esterne,
dati esportati e assegnazioni di tag. Vedi [le regole di visualizzazione](TAGS_FACETS_LINKS.md#linked-values-in-records).

## Come esplorare con Datasette

1. Aprire l'esportazione SQLite in **sola lettura**. Le 70 FK SQL dello schema corrente danno già una base di link e backlink automatici sulle tabelle originali.
2. Caricare `logical_foreign_keys` come relazioni **di presentazione**, senza trasformarle automaticamente in vincoli SQLite: la compatibilità con valori storici, tombstone e politiche di cancellazione va verificata prima di qualsiasi migrazione.
3. Risolvere i `typed_references` tramite la coppia tipo+ID o il registro canonico; per i collegamenti JSON usare un parser specifico della versione. Nei casi senza target, mostrare il valore originale e l'assenza del record.
4. Le viste per lettura umana non ereditano normalmente le FK delle tabelle sottostanti: serviranno metadata o un plugin Datasette per ottenere backlink anche da tali viste. **Nessun plugin Datasette è stato implementato da questo catalogo.**

La vecchia integrazione Datasette nell'app è ritirata (`ARCHITECTURE.md`). Questa proposta non la ripristina e non introduce servizi, plugin o dipendenze runtime in PH.

## Mantenimento e test

Le foto di una riga acquistata usano `finance_attachments.kind = PHOTO_ITEM:<finance_line_items.uuid>` e devono appartenere alla stessa transazione della riga. È un riferimento semantico, non una FK: la scrittura conserva l'UUID nel riordino e rimuove l'allegato quando la riga viene rimossa. Le foto storiche della transazione non vengono attribuite ai prodotti. I BLOB restano nelle tabelle runtime `personalhub_backup_finance_files` e `personalhub_backup_finance_chunks`; lo schema Room resta alla versione 30.

```bash
python3 tools/check_database_relations.py
python3 tools/check_database_relations.py --snapshot /percorso/alla/copia/esportata.db
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tools -p 'test_database_relations.py'
```

Il controllo fallisce se una tabella, PK, colonna, FK o versione Room non corrisponde al manifesto, se una nuova colonna che sembra contenere un ID non è stata classificata, se una relazione diretta punta a una chiave non univoca o se manca il file sorgente dichiarato per una tabella runtime. Le classificazioni semantiche sono **curate manualmente a partire dai contratti di PH**; il test non dimostra che qualsiasi futura codifica JSON nascosta sia stata scoperta. I nuovi campi senza convenzione nominale devono essere dichiarati esplicitamente dai proprietari dei rispettivi moduli.

**Confine di sicurezza:** l'audit è read-only. Non applicare automaticamente `ALTER TABLE`, FK reali, `DROP VIEW`, conversioni o correzioni alla copia dell'utente. Un eventuale cambiamento dello schema Android richiede migrazione esterna validata e backup, secondo `DATABASE_SCHEMA_UPGRADES.md`.
