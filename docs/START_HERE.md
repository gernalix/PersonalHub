# PersonalHub: documenti da leggere

Leggi interamente [AGENTS.md](../AGENTS.md) e questo indice. Poi segui le
righe applicabili: leggi per intero le sezioni collegate, non i manuali
interi né lo storico estraneo. Verifica prima SHA e worktree. Una
bozza locale, un risultato QA e un APK effettivamente installato sono
stati distinti.

Per ogni verifica di codice segui i [controlli su GitHub Actions](AGENT_WORKFLOWS.md#controlli-della-capsula-di-progetto).
Le istruzioni storiche per avviare test sul computer non si applicano più.

| Se devi… | Apri queste sezioni | Non confondere… |
| --- | --- | --- |
| Localizzare o cambiare codice, API o moduli | [Flusso e confini](AGENT_WORKFLOWS.md#operating-flow-and-architecture), [capsule](CAPSULE_BOUNDARIES.md#boundary-model) | Mappa di orientamento e codice effettivo. |
| Modificare testo nell'app | [Lingua](AGENT_WORKFLOWS.md#app-language) | Inglese dell’app e contenuti esterni o dell’utente. |
| Eseguire test sul dispositivo | [QA e scelta del target](AGENT_WORKFLOWS.md#android-testing-qa-and-devices), [storico delle prove](ANDROID_TEST_HISTORY.md) | Build, test sul target e semplice stato ADB. |
| Verificare il percorso Timer → Since When o una visita manuale Places | [Selezione e prova con Codex](ANDROID_JOURNEYS.md#scegli-il-percorso), [registrazione](ANDROID_TEST_HISTORY.md#journey-con-android-cli) | Journey facoltativo su QA sintetica e test automatico mirato. Il pulsante Run di Studio può installare l'app. |
| Confrontare proposte grafiche in Compose prima di modificare l'app | [Anteprime di progetto](ANDROID_JOURNEYS.md#confronta-le-proposte-grafiche) | Immagini locali, galleria di Studio e modifica approvata sono passaggi distinti. |
| Preparare il QA Android su GitHub Actions | [Target](AGENT_WORKFLOWS.md#device-choice-and-targeting), [sicurezza dei test](ANDROID_EMULATOR.md#connected-test-target-safety) | Disponibilità del runner, esito Android e prova hardware. |
| Preparare benchmark o test strumentali | [Protezione del pacchetto reale](DESTRUCTIVE_TEST_GUARDRAIL.md#safe-target-before-instrumentation) | Un pacchetto QA e il pacchetto reale; una build può sostituire o rimuovere quest’ultimo. |
| Profilare o rileggere una traccia | [Profiling del Pixel](ANDROID_TEST_HISTORY.md#profiling-del-pixel) | Avvio misurato e piena funzionalità. |
| Preparare o consegnare un APK | [NV, firma e rilascio](AGENT_WORKFLOWS.md#nv-packaging-and-release) | APK QA, artefatto finale e ricezione Telegram verificata. |
| Modificare dati, import o schema | [Dati e schema](AGENT_WORKFLOWS.md#data-schema-and-upgrade-behavior), [autorità dei dati](ARCHITECTURE.md#data-authority-and-remote-copy-contract) | Profilo attivo, archivio Android delle notifiche e copia di backup. |
| Recuperare dati dallo storico Git o capire la proiezione Obsidian | [Formato storico Git](GIT_DATA_HISTORY.md), [specifica storica Obsidian](OBSIDIAN_ARCHIVE.md) | Riferimenti per recupero, non servizi PH da riattivare. |
| Diagnosticare promemoria o storico notifiche | [Pianificazione di Alerts](ALERTS.md#scheduling-and-recovery) o [archivio Android](NOTIFICATIONS.md), secondo il caso | Configurazione, consegna al sistema, raccolta e visibilità. |
| Leggere o correggere dati via ADB/Fedora | [Data Bridge](DATA_BRIDGE.md#agenti-web-desktop-e-cli) | Capacità del client e autorizzazione della singola scrittura. |
| Ritrovare una decisione precedente | [Memoria del progetto](PROJECT_MEMORY.md), solo il capitolo pertinente | Decisione vigente e vecchio stato di un task. |
| Cambiare Substances o History | [Scorte e Undo](SUBSTANCES_STOCK_BEHAVIOR.md#scegli-il-percorso-scorte-o-undo) o [indice History: query, editor o Undo](HISTORY_EDITOR_BEHAVIOR.md#scegli-la-sezione-history), solo il comportamento interessato | Esito funzionale e valore di un vecchio benchmark. |
| Cambiare tag, filtri o collegamenti | [Indice tag e facet](TAGS_FACETS_LINKS.md#read-by-task) | Etichette, filtri salvati ed entità restano concetti separati. |
| Modificare identità o link | [Registry canonico](CANONICAL_IDENTITIES.md#authority-and-coverage), [URI](deep-links-v1.md#select-the-route) | Un alias sa risolvere una vecchia identità; non riscrive il passato. |
| Verificare duplicati Luoghi o campi People | [Merge su copia](PLACES_CANONICAL_IDENTITY.md#verifica-di-una-fusione) o [campi personalizzati](PEOPLE_CUSTOM_FIELDS.md#obiettivo-e-contratto) | Dati ambigui e vecchie prove di release non autorizzano modifiche live. |
| Cambiare transazioni, scontrini o foto Soldi | [Righe per pagamento](SOLDI_TRANSACTIONS_CARDS.md), [foto e backup](FINANCE_PHOTOS.md#current-storage-contract) | Un prodotto acquistato non è un secondo addebito; un riferimento non prova che la foto sia nel backup. |
| Diagnosticare Gmail, banca o spedizioni | [Acquisizione](GMAIL_RECONCILIATION.md#acquisizione-e-revisione), [riconciliazione](GMAIL_RECONCILIATION.md#riconciliazione), [parser spedizioni](SHIPMENTS_V1.md#gmail-e-corrieri) | Leggere posta, proporre una corrispondenza e modificare il saldo sono azioni diverse. |
| Preparare la distribuzione Play | [Controlli della variante Play](PLAY_STORE_RELEASE.md#choose-the-release-check) e [dichiarazioni](PLAY_DATA_SAFETY.md) | Build, test, invio e accettazione Console non sono lo stesso risultato. |
| Esplorare un export SAF su Fedora | [Ingresso Explorer](../explorer/README.md#scegli-la-verifica) | Snapshot in sola lettura rispetto all'app; non è lo stato live del Pixel. |

Nel primo aggiornamento utile indica sezioni lette, un vincolo concreto
e le eventuali fonti indispensabili mancanti. Non attestare la lettura
dell'intera guida se hai letto soltanto una sezione.

## Verifiche e passaggi di consegne

| Se devi… | Apri la sezione |
| --- | --- |
| Verificare codice pubblico e workflow | [Configurazione e controlli](../README.md#checks) e [sicurezza](../SECURITY.md) |
| Capire l’effetto di un problema Google su Luoghi, distanza in bici o Gmail | [Dipendenze Google](GOOGLE_DEPENDENCIES_HANDOFF.md) |
