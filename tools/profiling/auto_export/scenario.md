# Auto-export SQLite SAF, scenario 1

Base applicativa PersonalHub 8a4e26f83eea6886beb51073872061d2a60ef3fe e
protocollo MegaVault 20e612498d71d4ad1a1fab38685324c73218b7dc.

Android 15 AOSP ATD x86_64 su Codex Cloud. Rilevare KVM prima dell'avvio.
Usare solo il pacchetto core di test con suffisso .qa71, sotto AVD privato.
La misura Android chiama DatabaseVault.snapshot, BackupFileProtection e il
publisher DocumentFile di produzione con il DocumentsProvider di QA. Il
fixture deriva dal test AutoExportRuntimeCostQaTest. Database Room con foto
People sintetiche, nell'ordine di 50, 150 e 500 MB decimali. Sono ammesse
piccole eccedenze per l'allocazione SQLite a pagine e il riempimento a lotti.
Ogni transazione alterna modifiche People e inserimenti Timer, con una riga
Quick Event immutabile nello stesso commit per controllare i prefissi esportati.

Per ciascuna dimensione, incrociare tre cadenze di scrittura durante il lavoro
(1 s, 250 ms e 50 ms) con baseline, SQLite in chiaro e SQLite age. Ripetizioni
separate e ordine delle varianti deterministico. La verifica in entrambi i
bracci controlla hash dello staging SAF e del canonico, poi decifra se
necessario e convalida il DB e il prefisso. Il file precedente resta fino alla
verifica. L'import esplicito su DB di prova è separato dai tempi comparativi.
I file di benchmark e le chiavi sintetiche vengono eliminati a fine prova.

Registrare tempo monotono, CPU del thread chiamante e /proc/thread-self/io
per fase, RSS campionato del processo e latenza di ogni transazione. La fase
snapshot contiene checkpoint, copia, fsync e la validazione già in
DatabaseVault.snapshot. Le verifiche SAF successive hanno contatori separati.
Il traffico logico rchar/wchar comprende richieste soddisfatte dalla cache.
I contatori read_bytes/write_bytes dipendono da filesystem, cache e writeback.
La misurazione esclude CPU e RAM di altri processi Android.

Riprodurre le otto politiche con replay.py, usando tempi end-to-end misurati
per ogni taglia, carico, protezione e ripetizione. Gli orari di commit sono
sintetici e indipendenti dall'arm. Carico leggero con azioni isolate e raffiche
da 5, moderato con raffiche da 12 e scritture ogni 4 s per 150 s, intensivo con
raffiche da 25 e due flussi in background fino a 300 s. Finestra di scrittura
780 s, follow-up fino a 960 s, un solo export in esecuzione. Il ritardo parte
dal commit e termina dopo la conferma del canonico. Le osservazioni pendenti
a 960 s sono censurate. L'export immediato in coda conta una pubblicazione
per commit anche se un'immagine successiva include già più commit. Le
politiche debounce accorpano i commit già catturati. Il cap si applica al
primo commit in attesa di uno snapshot e non interrompe un export attivo.
La simulazione attribuisce allo snapshot i commit visibili al suo avvio e
riusa la durata osservata nella ripetizione. Byte Drive potenziali uguali
alla somma dei payload completi dei canonici confermati entro la finestra.

La misura host di ripiego, se necessaria, usa snapshot SQLite WAL e age
ufficiale 1.3.2 con destinatario ML-KEM-768 + X25519. Serve a quantificare il
costo di riferimento Linux e non a certificare Kotlin, Android o SAF.

## Comandi

Dal checkout privato e dall'AVD verificato tramite il runbook
[Cloud](../../../docs/ANDROID_EMULATOR.md#codex-cloud), usare Java 21,
Gradle wrapper e `ANDROID_HOME` del task. Indicare il percorso privato
assoluto in `PERSONALHUB_QA_HISTORY_DB`.

```bash
./gradlew --no-daemon --console=plain --max-workers=2 \
  :core:database:assembleDebugAndroidTest -Ppersonalhub.cloudQa=true \
  -Ppersonalhub.coreQaSuffix=.qa71
apk=core/database/build/outputs/apk/androidTest/debug/database-debug-androidTest.apk
bash tools/profiling/auto_export/run_android.sh "$serial" "$apk" "$evidence/cost"
bash tools/profiling/auto_export/run_android.sh "$serial" "$apk" "$evidence/import" \
  -e mode live -e sizes 50
python3 -B tools/profiling/auto_export/replay.py "$evidence/cost/android.jsonl" "$evidence/android-tables"
python3 -B tools/profiling/auto_export/summarize.py "$evidence/cost/android.jsonl" "$evidence/android-tables"
```

Per una politica eseguita sul clock dell'AVD, usare un'altra directory,
`-e mode timed -e sizes 50 -e timedArm age -e quietMs 30000 -e capMs 120000`
e `-e commitScheduleMs` con gli offset separati da virgola. Il baseline usa
`timedArm baseline`. Zero indica export per commit con `quietMs` e assenza di
cap con `capMs`. Conservare il comando completo tra le prove. Le analisi
del replay e le misure Android su clock reale vanno lette separatamente.
Per Linux utilizzare `host.py --age ... --work-dir ... --output ...` e passare
quel JSONL ai medesimi aggregatori in una directory distinta.

Il confronto JVM con i componenti effettivi di PersonalHub usa Room e SQLite
nativo di Robolectric, `DatabaseVault.snapshot` e `BackupFileProtection`.
Ripete cinque volte ogni dimensione e verifica hash, schema e generazione.
L'ultima ripetizione importa il file da 500 MB con il vault del sandbox, riapre
il gate come dopo il riavvio richiesto dall'app e verifica la generazione
riletta. Il solo fsync della directory del sandbox è sostituito durante
l'import, come nelle prove Robolectric esistenti. Questo percorso non usa un
provider SAF Android. L'I/O nel CSV della prova JVM descrive le dimensioni
dei file per fase. I contatori completi di I/O e concorrenza della prova Linux
POSIX sono nel JSONL di `host.py`.

```bash
export PH_HOST_EXPORT_COST="$evidence/host-ph-stages.csv"
out=core/database/build/test-results/testDebugUnitTest
python3 -B tools/android_test_history.py run-junit \
  --environment 'Codex Cloud' --git-sha "$(git rev-parse HEAD)" \
  --report "$out/TEST-com.gernalix.personalhub.core.database.AutoExportHostCostTest.xml" \
  --log "$evidence/host-ph-junit.log" -- \
  ./gradlew --no-daemon --console=plain --max-workers=1 :core:database:testDebugUnitTest \
  --tests '*AutoExportHostCostTest'
```
