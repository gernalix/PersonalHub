# PersonalHub — ingresso Codex Desktop e CLI

Il codice di PersonalHub è pubblico. Ogni verifica di codice, inclusi build,
lint, test, emulatori e controlli degli strumenti, va eseguita solo su
GitHub Actions con runner ospitati e fixture sintetiche. Questa regola
sostituisce le istruzioni locali precedenti in tutti i documenti del progetto.
Usa un ramo `task/**` e segui i [controlli della capsula](docs/AGENT_WORKFLOWS.md#controlli-della-capsula-di-progetto).
Su Fedora cura sorgenti e Git e leggi i risultati con `python3 -B tools/github_checks.py`.
Non avviare verifiche locali o in Codex Cloud se Actions manca o fallisce. Non pubblicare dati personali, log di dispositivi
reali, segreti, indirizzi di servizi privati o APK di distribuzione personale.

Accetta richieste naturali; Pn/Batch, C2/C3 e i master prompt sono solo storico, non nuovi strumenti operativi. Rispetta le istruzioni globali Codex e i vincoli verificati del progetto senza copiarli qui. Nessun nuovo orchestratore. Un writer per ambito; branch/worktree isolati quando altri task scrivono nello stesso repository.

## Regole essenziali (sempre)

- English is the only supported app language. Follow [App language](docs/AGENT_WORKFLOWS.md#app-language) for all user-facing text.

- `gernalix/PersonalHub` pubblica solo codice e materiale verificato. L’integrazione con Git resta serializzata. Non usare PR come coda, auto-merge o repo-integrator. Mantieni separati lo storico privato e le prove personali. Vedi `docs/PROJECT_MEMORY.md`.

- Principio PH permanente: ogni modulo deve restare integralmente utilizzabile senza AI, chatbot, chiavi API per servizi AI o abbonamenti AI; l’inserimento/modifica manuale e il controllo dei propri dati devono sempre essere disponibili. L’AI è soltanto un ausilio facoltativo. Decisione e ambito in `docs/PROJECT_MEMORY.md`.
- Alert e promemoria: riutilizza `:core:alerts` (`HubAlertEngine`, `HubAlarmPlatform`) e il coordinatore di ciclo di vita `app/AlertRuntime`; nessun nuovo motore di pianificazione, receiver di ripristino duplicato o schedulatore trasversale nelle feature. Le regole restano nel modulo; preserva gli adapter specializzati di Timer (exact/AlarmClock/Undo) e gli eventi Places. Contratto e limiti: `docs/ALERTS.md`.
- Parti dal modulo o componente pertinente. Consulta prima .codex/CODE_MAP.tsv per localizzare il codice e, se necessario, solo i percorsi collegati; niente ricerche indiscriminate. Modifiche e test mirati; niente refactor fuori richiesta.
- Mantieni i confini modulari e la singola base dati personalhub.db. Conserva sempre backup e rollback prima di importazioni o modifiche potenzialmente distruttive. Non reintrodurre DB di feature o migrazioni Room storiche: una build APK non migra i dati live.
- Il [QA Android](docs/AGENT_WORKFLOWS.md#device-choice-and-targeting) usa l’emulatore effimero di Actions. Riserva il Pixel alle sole prove reali richieste e all’installazione finale. Verifica l’identità ADB e rispetta notifiche pre/post e coordinamento per l’uso esclusivo.
- `NV.txt` governa `versionCode` e `versionName`. Aumenta NV di 1 per **ogni nuova versione integrata in `main`**, anche senza APK. Prepara il numero sul candidato a partire dall’ultimo `main` e verifica lo stesso SHA prima e dopo l’integrazione. Se `main` avanza, ricalcola il numero e verifica il nuovo candidato. Le prove e le correzioni della stessa versione conservano il numero. L'APK finale deve essere verificato, minificato, firmato e poi immutabile: test, installazione e pubblicazione devono usare lo stesso identico artefatto. Non dichiarare installazione o consegna senza prova del dispositivo/destinatario.
- Ogni APK definitivo va sempre allegato al canale Telegram **Personal Hub** configurato sul computer autorizzato dopo i controlli di rilascio. Verifica nel canale la presenza del file prima di chiudere la consegna. Per percorso d'invio e verifica segui [NV, packaging and release](docs/AGENT_WORKFLOWS.md#nv-packaging-and-release).
- Rispetta le procedure esistenti per Kotlin API, Gradle, test strumentali, dati e rilascio quando pertinenti. Verifica lo stato di un’esecuzione prima di ripeterla. Usa prove prodotte nell’ambiente autorizzato e rispetta le protezioni Git.
- A fine attività Git pubblicata e verificata, esegui mv-git-finalize --project personalhub una volta. Se segnala blocchi, riporta soltanto il residuo reale. Non purificare globalmente.

## Caricamento mirato

Leggi integralmente l'[indice del progetto](docs/START_HERE.md), poi solo le
sezioni che corrispondono al task. Per modifiche a Room, FK, identità, riferimenti
cross-modulo, JSON o tabelle runtime restano obbligatori
[il contratto](docs/DATABASE_RELATIONS.md), [il manifesto](docs/DATABASE_RELATIONS.json)
e il controllo delle relazioni nel workflow Architecture.

- Data Bridge: prima di tradurre una richiesta in una modifica ai dati, applica il [template e le mappature per modulo](docs/DATA_BRIDGE_MAPPINGS.md).
- Substances (pulsanti, scorte, modifica e Undo): leggi [docs/SUBSTANCES_STOCK_BEHAVIOR.md](docs/SUBSTANCES_STOCK_BEHAVIOR.md), che conserva le decisioni funzionali esplicite dell'utente e i test da mantenere.
- History (ricerche, paginazione e apertura editor): consulta [docs/HISTORY_EDITOR_BEHAVIOR.md](docs/HISTORY_EDITOR_BEHAVIOR.md) e le prove collegate prima di cambiare questi comportamenti.

Per i soli vincoli specialistici sovra-progetto, leggi ai/personalhubdoc.md del commit corrente verificato di gernalix/MegaVault insieme alle sole sezioni pertinenti di ai/META_INFRASTRUCTURE.md e ai/MEGAVAULT_PROTOCOL.md; per task PH ordinari non caricare l’intera MegaVault. Lo storico e le memorie non dimostrano lo stato attuale.

Concludi con risultato, prove pertinenti e blocchi residui, distinguendo codice, test, merge, installazione e consegna.

Per ogni sessione di profiling di PersonalHub, il master registra anche tentativi falliti, parziali o inconclusivi nello storico SQLite QA esistente. Congela prima lo scenario e conserva le prove private secondo [Storico dei test](docs/ANDROID_TEST_HISTORY.md#profiling-del-pixel).
