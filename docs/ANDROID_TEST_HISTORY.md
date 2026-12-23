# Storico dei test PersonalHub

> **Verifiche di codice** — Segui i [workflow GitHub Actions](../README.md#checks)
> anche per i test mirati. I comandi locali e gli esempi Cloud sotto sono
> riferimenti tecnici storici. Non avviare build, test o AVD sul computer.
> Mantieni privati i dati e le prove personali. Restano valide le protezioni
> per l’uso del dispositivo reale quando richiesto.

Il database dedicato locale è
`~/.local/share/personalhub-qa/test-history.sqlite3`, separato dai dati dell'app,
da MegaVault e da Git. Non richiede servizi. Il file nasce con permessi 0600.

In cloud, `PERSONALHUB_QA_HISTORY_DB` seleziona lo stesso archivio SQLite per
JUnit e instrumentation. Imposta un percorso assoluto in uno spazio privato
autorizzato che sopravvive all’istanza quando disponibile. Con uno spazio
effimero conserva un export SQLite tramite l’API `sqlite3.Connection.backup`
in un archivio privato autorizzato e verifica il readback. Pubblica in Git solo
il riepilogo verificabile con SHA, ambiente, comandi, codici d’uscita, esiti e
hash delle prove. Tieni il database e i log completi fuori da Git.

Da questo lavoro, conservare gli esiti dei test Android ricorrenti con
`tools/android_connected_test_gate.py --history-context CONTEXT.json
--history-log EVIDENCE.log -- ...`. Restano obbligatori selezione e verifica del
target, isolamento QA e notifiche pre/post per sessioni esclusive Pixel.

Il contesto JSON contiene esclusivamente metadati non segreti: `device_kind`,
`device_model`, `android_api`, `app_id`, `app_version`, `variant`, `apk_sha256`,
`test_apk_sha256`. Calcolare gli hash sui file esatti installati; non associare
risultati vecchi all'APK corrente. Il gate registra anche crash, esiti parziali
e fallimenti e conserva il proprio codice d'uscita. Un errore di registrazione
non trasforma il risultato in PASS.

Per il cloud, aggiungi `environment` e `git_sha` al contesto di instrumentation
e usa `--environment` e `--git-sha` sul runner JUnit. Con `adb ... instrument -w -r`
il gate restituisce 3 se il log registrato non contiene una prova completa.

Per una nuova esecuzione JUnit host usare una sola invocazione, con gli XML
esatti attesi e un log nuovo (ripetere `--report` per più suite):

```bash
python3 tools/android_test_history.py run-junit \
  --report core/database/build/test-results/testDebugUnitTest/TEST-com.gernalix.personalhub.core.database.HubActivityRegisterTest.xml \
  --log /tmp/ph-junit-unique-run.log \
  -- ./gradlew :core:database:testDebugUnitTest --tests '*HubActivityRegisterTest' --quiet --console=plain
```

Scegliere ogni volta un percorso di log nuovo nella directory privata delle
prove: un file già presente viene preservato e il comando non parte. Il runner
esegue il comando una sola volta, confronta identità e timestamp degli XML prima
e dopo, registra i risultati nuovi e una riga `junit-run` per l'invocazione.
Mostra i nomi dei test falliti/saltati senza copiare valori delle asserzioni
nello storico. Un errore di compilazione resta FAIL anche senza XML, con il
codice d'uscita originale. Gli XML mancanti, invalidi o invariati non certificano
una nuova esecuzione: dopo un comando riuscito il gate restituisce INCOMPLETE
(codice 3). Gli esiti riutilizzati da Gradle/cache restano distinti dai test
nuovamente eseguiti; non forzare un rerun salvo che serva realmente nuova prova.
Una suite nuova riuscita può restare PASS quando un altro task fallisce, ma
la riga dell'invocazione sarà FAIL. Non concatenare Gradle e l'importazione
manuale basandosi soltanto su `exists()`: può importare XML precedenti o
produrre un secondo errore dopo un fallimento di compilazione.

Il gate instrumentation richiede contesto JSON valido e log nuovo come coppia;
li verifica prima della discovery del dispositivo. Prepararli prima di
installare, interrompere la sequenza se l'installazione non riesce e verificare
lo spazio disponibile sul target senza cancellare dati per recuperarlo.

Per importare evidenze già esistenti (non per attestare una nuova build):

```bash
python3 tools/android_test_history.py instrumentation --source LOG --device-kind pixel --device-model 'Google Pixel 8a' --android-api 37 --app-id com.gernalix.personalhub.qa --app-version 69 --variant qa-unminified --apk APK --test-apk TEST_APK
python3 tools/android_test_history.py am-start --source LOG --module places --device-kind pixel --app-id com.gernalix.personalhub.qa --apk APK
python3 tools/android_test_history.py junit --source TEST-CLASS.xml --device-kind host
python3 tools/android_test_history.py unittest --source PYTHON-TESTS.log --device-kind host
python3 tools/android_test_history.py summary
```

Usare la versione effettiva del test, non copiare il 69 dell'esempio.
Per JUnit host non inventare un'identità APK. Reimportare la stessa evidenza è
idempotente; una nuova esecuzione, anche con esito e testo identici, resta una
misura distinta grazie al timestamp del file. Il timestamp salvato è quello
dell'evidenza, non un orario di avvio del test presunto.
I log Python unittest senza dettaglio dei casi sono registrati come risultato
di suite, con il conteggio dichiarato nel contesto e la durata complessiva;
non vengono inventati nomi o durate dei singoli test.

Le tabelle sono `runs`, `test_results` e `measurements`; la vista
`startup_history` espone le misure per modulo, build e dispositivo. Esempio:

```sql
SELECT module, app_version, variant, device_model, phase, metric,
       count(*) AS samples, round(avg(value), 1) AS mean_ms,
       min(value) AS best_ms, max(value) AS worst_ms
FROM startup_history
GROUP BY module, app_version, variant, apk_sha256, device_model, phase, metric;
```

Le suite instrumentation conservano anche il tempo complessivo dichiarato dal
runner (`test_suite_duration`, ambito `@suite`), inclusi i tentativi falliti se
il runner ha prodotto una durata. Questo tempo comprende l’esecuzione dei test
e delle loro attese; non è un tempo di avvio del modulo.

`am start -W` produce `activity_total_time` e `activity_wait_time` in millisecondi,
con fase COLD/WARM/HOT riportata da Android. Lo stato `MEASURED` certifica la
lettura dei tempi, non il corretto funzionamento o la piena disponibilità del
contenuto del modulo. Non mescolare build QA non minificate e APK finali,
dispositivi, fasi o dataset diversi nelle comparazioni. Per analisi approfondite
resta disponibile il benchmark Macrobenchmark/Perfetto già presente nel repo.

Lo storico salva hash e percorso dell'evidenza, nomi/esiti dei test e durate
misurate. Non contiene log completi, notifiche, messaggi privati, credenziali o
valori estratti dalle asserzioni fallite. Non modifica gli esiti precedenti:
una correzione genera una nuova esecuzione.

For the six public module shortcuts on the already installed final APK, run
`tools/android_shortcut_alias_smoke.py --serial <verified-serial> --apk <frozen-apk> --already-installed --evidence-dir <new-private-directory>`
inside the required physical-device notification window. The installed SHA256 must match
before launches; no install or runtime-permission grant is performed. Raw launch
evidence and automatic per-module SQLite measurements retain the actual device,
Android API, installed version and APK hash. A measured start does not certify the
module's full functional behavior. A timeout cannot pass solely because Android
printed an Activity name. The output uses `ALIASES_TARGET` for either physical or
emulated targets.

## Journey con Android CLI

Per scegliere il caso e preparare l'AVD segui [Journey di PersonalHub](ANDROID_JOURNEYS.md#scegli-il-percorso).
Ogni tentativo ha una directory privata nuova. Usa il JSON del gate verificato
come base per `run.json`. Mantieni `apk_commit`, versione, SHA-256, modello,
API, seriale, ambiente e pacchetto. `git_sha` identifica il commit dell'XML
eseguito, che può differire dalla sorgente dell'APK. Se il progetto è cambiato
durante la prova usa lo SHA fissato **prima** di iniziare.

```bash
# Imposta queste variabili dai dati osservati. RUN contiene le prove di un solo tentativo.
set -euo pipefail
umask 077
test ! -e "$RUN/run.json"
jq --arg scenario "$SCENARIO" --arg sha "$XML_SHA" --arg provider "$PROVIDER" \
   --arg model "$MODEL" --arg status "$STATUS" --argjson ms "$DURATION_MS" \
   'del(.test_apk_sha256) + {scenario:$scenario,git_sha:$sha,provider:$provider,
    model:$model,status:$status,duration_ms:$ms}' "$SESSION/target.json" > "$RUN/run.json"
```

Prima dell'importazione aggiungi, se misurati, `font_scale`, `tokens` (totale
comprensivo della cache), `cached_input_tokens`, `token_scope` (`run` per
contabilità dedicata, `session_window` per differenza dei contatori di una
conversazione) e `cost_usd` solo per un costo accertato. Lascia assenti i
valori ignoti. Nessun testo libero dei passi o contenuto di immagini entra
in SQLite. Il percorso di `run.json` e le impronte dei file in
`context_json.evidence` permettono di verificarli sul computer che li conserva.
Importa il manifesto completo una sola volta.

```bash
python3 -B tools/android_test_history.py journey --source "$RUN/run.json"
```

Usa `PASS`, `FAIL` o `INCOMPLETE` anche quando un tentativo si interrompe.
Con contesto valido il comando registra il risultato e restituisce 0, 2 o 3
rispettivamente. Un controllo dati negativo o un passo fallito prevalgono su
un successo dichiarato. Prove mancanti, immagini troncate o istruzioni
discordanti impediscono il successo. Un manifesto invalido o un errore
di lettura restituiscono 3 **senza** ricevuta valida. Conserva le prove e
correggi i metadati verificabili prima di importare di nuovo. Non modificare
un tentativo per farlo passare. Per rileggere il risultato usa lo stesso
database QA ed esamina lo stato complessivo oltre ai singoli passi.

```sql
SELECT id, status, json_extract(context_json, '$.scenario') AS scenario,
       json_extract(context_json, '$.git_sha') AS git_sha, app_version,
       json_extract(context_json, '$.duration_ms') AS ms, source_path
FROM runs WHERE category='journey' ORDER BY id DESC LIMIT 10;
```

## Verifica di riferimento: ripristino Timer e avatar People

**Stato:** verificato su AVD isolato Android 16, release firmata v104; storico QA 3671. Non è un collaudo del Pixel né delle release successive.

- **Timer dopo riavvio:** nessuna notifica osservata prima del primo sblocco; una notifica sul canale standard dopo lo sblocco, senza riaprire PersonalHub. Per riprodurre, osservare separatamente prima dello sblocco, dopo lo sblocco e prima dell’avvio dell’app. L’orario esatto di emissione e la visibilità sulla schermata di blocco restano non verificati.
- **Avatar People:** due immagini sintetiche verificate in lista e nel dettaglio, inclusa la rotazione EXIF e il ritorno alla lista. Per una regressione, riusare i due percorsi con immagini sintetiche. Non estendere il risultato ad altre densità o dispositivi.

## Profiling del Pixel

Il master è l’unico writer della sessione. Usa lo stesso database locale
`~/.local/share/personalhub-qa/test-history.sqlite3` per ogni analisi, anche
senza skill o senza campioni validi. Conserva in una nuova directory privata
sotto `~/.local/share/personalhub-qa/profiling/` un manifesto JSON per tentativo,
la copia dello scenario eseguito, gli script, i risultati e le tracce. Usa
permessi 0700 per la directory. Limita la raccolta a ciò che serve alla misura.
Le tracce e i dati del telefono rimangono fuori da Git.

Congela lo scenario prima del test. `tools/profiling/module_cycle_v1.py`
apre nell’ordine Timer e WordPulse sul Pixel verificato, tre volte ciascuno,
con ritorno a HOME fra le aperture e una finestra finale in background. Eseguilo
solo nella finestra esclusiva autorizzata e notificata, con il seriale verificato.
La fase di avvio è quella riportata da Android per ogni singola apertura.
Qualunque modifica alla sequenza o alle attese richiede una nuova versione.

Importa con `python3 tools/profiling/history.py /percorso/manifest.json`.
Il master raccoglie nel manifesto questi campi.

| Campo | Significato |
|---|---|
| session_id, experiment, arm, status, observed_at_utc | Identità unica del tentativo, gruppo, braccio, stato e ora UTC osservata. Stati MEASURED, PARTIAL, FAILED, INCONCLUSIVE. |
| device, app_id, app_version, variant, apk_sha256 | Device con kind, model, api, android. Identità e hash dell’APK installato. |
| reference_commit, apk_commit, model, reasoning, skill, skill_revision | Revisione sorgente di riferimento, commit di build se provato, configurazione dell’agente e revisione della skill effettivamente usata. |
| scenario | Oggetto con name, version intero e file della definizione congelata. Cambi di contenuto richiedono una nuova versione. |
| conditions, findings | Oggetti JSON. Registrare condizioni iniziali e finali, strumenti, interferenze, anomalie, misure verificate, inferenze e ipotesi aperte. |
| evidence | Elenco dei file relativi alla directory del manifesto, inclusi scenario, tracce, SQL e risultati. |
| samples | Array con metric, unit, value, tool, phase, repetition, evidence, note. Per dati mancanti usare null e spiegazione. |

La migrazione additiva `tools/profiling/001.sql` affianca lo schema QA v1:
`profile_sessions.run_id` collega la sessione a `runs` e la coppia scenario/versione
identifica la definizione immutabile in `profile_scenarios`. Ogni sessione ha più
campioni in `profile_samples` e file in `profile_evidence` con percorso assoluto,
dimensione e SHA-256. Il campione punta a un file della stessa sessione.
Rieseguire lo stesso import è idempotente. Per rettificare un risultato, conserva
l’originale e crea un nuovo tentativo collegato. L’importatore rifiuta modifiche
ai file di una sessione già registrata.

Per ogni metrica documenta il contatore sorgente, l’unità, la finestra, il
denominatore e l’eventuale formula nella nota o nell’evidenza. Conserva i valori
per ripetizione. PSS attribuisce proporzionalmente le pagine condivise e si
esprime in KiB. Il tempo CPU è un tempo di esecuzione, convertibile in percento
di un core solo con una durata osservata. Frame janky, deadline mancate e frame
persi richiedono contatori distinti. TotalTime e WaitTime di ActivityManager
misurano fasi dell’avvio in ms. Un trend PSS su pochi cicli è un indizio e
richiede prove di ritenzione per diagnosticare un leak.

Prima di migrare, e per i backup successivi, usa l’API SQLite online, ad
esempio `sqlite3 "$DB" ".backup '$NUOVA_COPIA'"` con umask 077 e un percorso
nuovo in una directory privata. Per poter ripristinare anche le prove copia
l’albero privato dei manifesti e delle evidenze, preservando la posizione
relativa e i percorsi registrati. Verifica sulla copia `PRAGMA integrity_check`,
`PRAGMA foreign_key_check`, conteggi delle sessioni e SHA-256 dei file. Conserva
il backup prima di nuove importazioni. Per un ripristino di prova usa una
directory isolata e ricostruisci la corrispondenza con i percorsi originali.

Controllo in sola lettura sul database in uso o su una copia (i file delle prove
devono essere accessibili ai percorsi registrati):

```bash
python3 tools/profiling/verify.py --db "$DB" --experiment "$ESPERIMENTO"
# Prova di ripristino leggendo esclusivamente le evidenze della copia
python3 tools/profiling/verify.py --db "$COPIA_DB" --experiment "$ESPERIMENTO" \
  --relocate "$RADICE_PROVE_ORIGINALE" "$RADICE_PROVE_RIPRISTINATA"
```

Per leggere i singoli valori con le relative condizioni:

```sql
SELECT r.observed_at_utc, p.arm, r.status, s.phase, s.repetition, s.metric,
       s.value, s.unit, s.tool, s.evidence, s.note
FROM profile_sessions p JOIN runs r ON r.id = p.run_id
LEFT JOIN profile_samples s ON s.run_id = p.run_id
WHERE p.experiment = :experiment
ORDER BY r.id, s.ordinal;
```

Le ricette A e ricette B
del confronto del 23 novembre 2026 conservano sorgenti di acquisizione, filtri
e query dei due agenti. Le copie testuali sostituiscono l’indirizzo ADB privato
con `<VERIFIED_PIXEL_SERIAL>`. I byte originali, l’output e gli hash sono nello
storico privato. Il percorso `/work` nelle ricette era la directory di evidenza
isolata del singolo agente e `/protocol` conteneva lo scenario comune. Lo
script del braccio A chiudeva la cattura energia cercando la riga di comando
di Perfetto. Per nuove acquisizioni usa esclusivamente il PID della sessione
avviata. La traccia energia di quel tentativo era vuota.
