# Luoghi — identità canonica e duplicati

La ricerca, i check-in e le statistiche usano l’identità del luogo salvato.
Il modulo funziona anche senza servizi remoti.

## Comportamento

- L’utente salva i nuovi luoghi. La dismissione dell’importatore rimuove i suoi identificativi esterni con il [Data Bridge](DATA_BRIDGE.md). I luoghi visitati mantengono UUID, provenienza e visite. L’archiviazione esclude il luogo dai nuovi rilevamenti.
- I nomi alternativi restano ricercabili in place_aliases. La creazione manuale non sovrascrive i campi di un luogo corrispondente: avvisa che esiste già.
- Da Luoghi → Unisci luoghi, si possono esaminare candidati vicini, confermare tutte le coppie ad alta affidabilità isolate o scegliere manualmente due luoghi e il nome da conservare. Niente fusioni transitive o fusioni silenziose basate soltanto sulla distanza.
- Prima di scrivere: verifica di staleness, conflitti e backup privato verificato. Il batch è transazionale; gli eventi mantengono event_uuid, session_uuid e timestamp. Il vecchio UUID diventa alias canonico; collegamenti, tag, contesti, riferimenti finanziari, alert e geofence seguono la destinazione. Gli audit originali restano storici. Le cache percorso sono invalidabili.
- Foto diverse, raggi incompatibili, configurazioni geofence incompatibili, catene finanziarie incompatibili, collisioni dei contatori o visite identiche su entrambe le identità bloccano la relativa fusione. Non eliminare eventi per far passare un controllo.
- Per il grafo di persistenza, vedere DATABASE_RELATIONS.md e il manifesto JSON; per l'implementazione, PlaceIdentity, PlaceMergeService e PlaceCanonicalMerge.

## Verifica di una fusione

Leggi prima [comportamento](#comportamento), poi verifica una copia coerente:
identità degli eventi e sessioni, timestamp, alias, link, foreign key e integrità.
I casi ambigui restano da decidere; un match geografico non autorizza la fusione.
Per lo schema, usa [il catalogo delle relazioni](DATABASE_RELATIONS.md).

## Verifica della dismissione

La suite `PlacesImportRetirementTest` copre il trasferimento in archivio,
la protezione delle visite e la rimozione dei soli riferimenti tecnici.
Gli scenari usano fixture sintetiche sul runner GitHub.

## Accettazione

Le prove seguenti sono checkpoint datati della release 94, non stato
dell'installazione di oggi. I blocchi intermedi sono superati dalla chiusura
della release riportata in fondo.

Test host: PlaceIdentityTest, GoogleTimelineImportTest, PlaceCanonicalMergeTest, PlaceMergeServiceTest, PlaceTagsLifecycleTest, PlaceSearchTest. Compilazione app e relazione del database richieste prima dell'integrazione. Il collaudo del Pixel e la correzione dei dati reali sono separati: nessun PASS del dispositivo senza una verifica effettiva. NV non cambia per il checkpoint di sviluppo.

La prova con un export reale deve usare una copia coerente, mai il database originale. Verificare cardinalità e identità degli eventi, link, foreign key, registry e integrity_check prima/dopo. I dati privati e le prove del dispositivo restano fuori da Git.

Checkpoint sviluppo 2026-11-24, Fedora, base a39d7675443e3a67b5f83d23c15a3c8f11155568:
- [x] Matching, alias, protezione creazione manuale, servizio transazionale, UI e catalogo relazioni.
- [x] :app:compileDebugKotlin, exit 0.
- [x] Sei suite JUnit, 19/19, storico QA run 3403 (report 3397–3402), exit 0; checkArchitectureBoundaries PASS.
- [x] Catalogo relazioni e quattro test Python PASS_LOCAL; prova SQL su copia coerente, registry e FK senza errori.
- [ ] Integrazione/release dal main corrente; QA del medesimo APK minificato e firmato; uso della funzione sul dataset effettivo.
Checkpoint codice verificato: 4b788f1421b5caf7deb28ff367a88c7a7cddb4e2 pubblicato su fix/places-canonical-identity. Integrazione BLOCKED: il reference-transaction hook del checkout canonico rifiuta il fast-forward locale e propone repo-task finish, vietato dal protocollo PH attuale. Il tentativo abortito non ha spostato main; ripristinati soltanto i 21 percorsi identici al tree del task, con index/worktree verificati puliti.
Next action: risolvere tramite owner autorizzato il conflitto fra protezione single-writer e percorso locale senza Actions/PR; poi integrare il commit verificato, coordinare un solo NV finale e il Pixel. Nessuna installazione o mutazione dei dati reali prima del gate.

Ripresa: il writer github-autosync alla revisione remota 2d0109432892bdccb826f326c411f4686c30c498 implementa ora finish locale sotto lock, senza PR o Actions. La regola specialistica è stata allineata a questo percorso verificato. Il checkpoint di codice 4b788f14 resta immutato; integrazione e distribuzione richiedono ancora le rispettive prove.

Release 94: codice integrato in 7e228ad3 (PASS_LOCAL); NV incrementato una sola volta. APK minificato e firmato costruito da 4483d11f16a57f6e6a560d9eaffe9aa2fa33fe18, SHA256 25dd7373cb3f2e2b4dae66e90c2c5b9ecfac6fd6222ffc2d925ad3a4ac3a26b1; firma identica a v93, 12081 classi offuscate. Build exit 0; QA Pixel, fusione effettiva, backup post e consegna ancora da verificare.

Chiusura release 94: PASS su Pixel fisico con lo stesso SHA256 dell’APK congelato. Avvio Home e Luoghi riuscito (storico QA 3406–3407: misure di avvio, non test funzionali). Verifica funzionale nativa: messaggio di aggiornamento, apertura Unisci luoghi, revisione e conferma delle sole coppie ad alta affidabilità; risultato confrontato con i backup cifrati prima/dopo, tutti i membri del manifest e gli hash verificati, schema 28, integrity_check e foreign_key_check OK, identificativi, sessioni, orari degli eventi e link conservati, alias canonici risolti. Dati, backup e prove dettagliate sono conservati privatamente su Fedora, non in Git. Le coppie ambigue rimangono da valutare esplicitamente. Notifiche Pixel pre/post riuscite. APK identico pubblicato nella release privata personalhub-dev-apk; digest remoto verificato, link Telegram consegnato. Nessun ulteriore incremento NV, nessuna GitHub Action.
