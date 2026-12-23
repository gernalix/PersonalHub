# Journey di PersonalHub

> **Verifiche di codice** — Segui i [workflow GitHub Actions](../README.md#checks)
> anche per i test mirati. I comandi locali e gli esempi Cloud sotto sono
> riferimenti tecnici storici. Non avviare build, test o AVD sul computer.
> Mantieni privati i dati e le prove personali. Restano valide le protezioni
> per l’uso del dispositivo reale quando richiesto.

## Scegli il percorso

Usa un Journey quando serve osservare come si passa da una schermata all'altra.
Per la logica di un DAO, un calcolo o una regressione di prestazioni resta sui
test mirati JUnit, Room, Compose, benchmark o Perfetto. I due percorsi sono
facoltativi. Esiti e limiti del pilota.

| Se cambia | XML da leggere in ordine | Verifica complementare già disponibile |
|---|---|---|
| Timer, Events, origine del contatore Since When | [Evento e contatore](../app/src/journeysTest/timer-event-since-when.journey.xml) | `QuickEventRelatedPersistenceDeviceTest#templateFieldsEntryValuesAndMacroActionsPersist` controlla il salvataggio dei dati degli eventi. |
| Places, stato della visita e visite recenti | [Visita manuale](../app/src/journeysTest/places-manual-visit.journey.xml) | Per la scheda attiva e la ricerca usa [anteprime e test host](#places-dopo-la-scelta-grafica). `PlacesEmulatorQaDeviceTest#homeManualCheckInChoosesPlaceAndPersistsBothTimestampsWithoutGps` verifica i due orari immessi insieme e la sessione. |

Per cercare i casi usa `git ls-files 'app/src/journeysTest/*.journey.xml'`.
Una richiesta sufficiente per Codex è «Verifica la modifica alla visita manuale
con il Journey Places pertinente e registra anche un eventuale fallimento».
La richiesta di prova non estende le autorizzazioni ai dispositivi.

### Prerequisiti e comportamento di Studio

- Parti da [scelta del target](AGENT_WORKFLOWS.md#device-choice-and-targeting),
  [protezione dei dati](DESTRUCTIVE_TEST_GUARDRAIL.md#safe-target-before-instrumentation)
  e [controllo dell'emulatore](ANDROID_EMULATOR.md). Qui si usa solo un AVD
  Fedora autorizzato per il task, nuovo spazio dati, nessun account o dato reale.
  Non ripiegare sul Pixel.
- Servono Android SDK con `adb`, `apkanalyzer`, `sqlite3` nell'immagine Android,
  Bash, Python 3, `jq`, [Android CLI](https://developer.android.com/tools/agents/android-cli)
  e la skill ufficiale `android-skills:android-cli` per Codex. Verifica con
  `android --no-metrics --version`, `codex plugin list --marketplace android-skills`
  e `codex login status`. Se la skill è già attiva nel plugin evita una seconda
  installazione. Il login dell'agente basta per le operazioni locali provate.
- [Studio Rabbit 3](https://developer.android.com/studio/gemini/journeys) usa
  file XML nel modulo app, con nome, descrizione e azioni. Nessuna suite AGP da
  aggiungere. **Evita Run Journey di Studio per PH.** Può compilare, distribuire
  alla destinazione selezionata e avviare un emulatore. Nemmeno `android run`,
  Gradle `connected*` o un XML vincolano da soli il target QA.
- Con [Android CLI](https://developer.android.com/tools/agents/android-cli/journeys)
  l'agente legge l'XML ed esegue un'azione per volta dal terminale. Nella
  versione provata non esiste `android journey run`. Il gate prepara o verifica
  il bersaglio. Nessuna AI è incorporata nell'app.

### Prima di interagire

Usa una shell Bash dedicata con il worktree come directory corrente.
Prepara l'APK una volta da un commit pulito. Se hai già una copia immutabile
verificata usa il suo SHA sorgente. Per il solo Journey non serve l'APK di
strumentazione. Per confrontare anche un test Android aggiungi
`:app:assembleQaAndroidTest` nella stessa invocazione e il corrispondente
`--test-apk` al gate. Rispetta la [procedura di build](AGENT_WORKFLOWS.md#android-testing-qa-and-devices).

```bash
set -euo pipefail
umask 077
mkdir -p "$HOME/.local/share/personalhub-qa"
SESSION=$(mktemp -d "$HOME/.local/share/personalhub-qa/journey.XXXXXXXX")
SCENARIO=places-manual-visit  # oppure timer-event-since-when
XML_SHA=$(git rev-parse HEAD)
test -z "$(git status --porcelain)"
git show "$XML_SHA:app/src/journeysTest/$SCENARIO.journey.xml"
APK_COMMIT=$XML_SHA
./gradlew --no-daemon --console=plain --max-workers=3 :app:assembleQa \
  -Ppersonalhub.testBuildType=qa -Ppersonalhub.cloudQa=true -Ppersonalhub.cloudQaX86=true
install -m 400 app/build/outputs/apk/qa/app-qa.apk "$SESSION/app-qa.apk"
```

Prosegui in questa shell dedicata e mantieni il lock fino alla chiusura. Se il
controller trova un'istanza esistente fermati senza toccarla. Esamina sempre
l'esito di `start` e conserva la ricevuta. Chiudi anche se la prova fallisce.

```bash
exec 9>>/tmp/personalhub-cloud-avd.lock
flock -n 9
python3 -B tools/android_emulator_control.py status > "$SESSION/before.json"
jq -e '.status == "stopped"' "$SESSION/before.json"
export PERSONALHUB_EMULATOR_DATA_DIR="$SESSION/userdata"
mkdir -m 700 "$PERSONALHUB_EMULATOR_DATA_DIR"
python3 -B tools/android_emulator_control.py start --timeout 180 > "$SESSION/start.json"
S=$(jq -er 'select(.status=="ok" and .avd_started=="Pixel_8a") |
    .target | select(.kind=="emulator") | .serial' "$SESSION/start.json")
trap 'python3 -B tools/android_emulator_control.py stop --timeout 60 > "$SESSION/stop.json" || echo "Verificare lo stop" >&2
      python3 -B tools/android_emulator_control.py status > "$SESSION/after.json"
      jq -e ".status == \"stopped\"" "$SESSION/after.json"' EXIT
PKG=com.gernalix.personalhub.qa
gate=(python3 -B tools/android_connected_test_gate.py journey --serial "$S"
      --apk "$SESSION/app-qa.apk" --apk-commit "$APK_COMMIT")
"${gate[@]}" --install > "$SESSION/target.json"
RUN=$(mktemp -d "$SESSION/$SCENARIO.XXXXXXXX")
printf 'SESSION=%s RUN=%s XML_SHA=%s SCENARIO=%s\n' "$SESSION" "$RUN" "$XML_SHA" "$SCENARIO"
adb -s "$S" shell am start -W -n "$PKG/com.gernalix.personalhub.MainActivity"
```

Il gate controlla il processo e la sua immagine privata, il seriale, l'utente,
il pacchetto, la versione e i byte installati. Rifiuta i telefoni e qualunque
presenza dell'app di produzione. `--install` è solo per la prima installazione
su spazio nuovo, senza sostituzione. `"${gate[@]}"` senza quel flag verifica
soltanto. Un esito diverso da zero blocca la prova. Non disinstallare app, non
cancellare dati preesistenti e non salvare credenziali. Attendi la Home
pronta. Verifica che non ci siano dati del caso o una visita attiva.

### Esecuzione e prove

1. Leggi la skill, fissa l'ora di partenza e segui il singolo XML da Home.
   Conferma che l'app in primo piano appartenga alla QA prima di ogni interazione
   o cattura. Per i popup verifica il pacchetto proprietario della finestra.
   Concedi zero permessi. Al primo accesso a Timer scegli *Not now*.
   Se compaiono dati reali o una finestra inattesa fermati prima di acquisirli.
2. Usa `android --no-metrics layout --device="$S" --flat --output="$RUN/layout-N.json"`
   con un nome nuovo per ogni lettura. Cerca il testo e lo stato del controllo
   nella finestra giusta. Usa `adb -s "$S" shell input tap X Y` con il centro appena
   letto. Controlla il focus prima di digitare e la tastiera prima di chiuderla.
   Non riprodurre vecchie coordinate. Se fallisce solo la lettura per un orologio
   di sistema in movimento, ripeti la lettura con `--no-idle`, senza ripetere il tocco.
3. A ogni *Verify* osserva l'immagine oltre al layout. Esempio al passo 5 di Places,
   `android --no-metrics screen capture --device="$S" --output="$RUN/step-05.png"`.
   Un errore dell'app conclude il tentativo. Un impedimento esterno senza prova
   conclusiva produce `INCOMPLETE`. Registra anche i passi rimasti ineseguiti.
4. Per Places dopo la verifica 11 salva il risultato della query in `open.json`
   e dopo la 18 in `oracle.json`. Per Timer esegui solo la query finale dopo
   la 12. Le query Places e Timer
   leggono esclusivamente conteggi e confronti sui nomi sintetici. Non estrarre il DB.

```bash
# STEP è il numero della verifica appena conclusa. Conserva la prima prova.
case "$SCENARIO/$STEP" in
  places-manual-visit/11) sql=places; proof=open ;;
  places-manual-visit/18) sql=places; proof=oracle ;;
  timer-event-since-when/12) sql=timer; proof=oracle ;;
  *) exit 2 ;;
esac
test ! -e "$RUN/$proof.json"
adb -s "$S" shell run-as "$PKG" sqlite3 -readonly -json databases/personalhub.db \
  < "tools/fixtures/journeys/$sql.sql" > "$RUN/$proof.json"
```

5. Registra la durata in millisecondi e la valutazione. Conserva i percorsi e gli
   SHA stampati. Esci dalla shell dedicata appena concluso l'ultimo controllo
   sul dispositivo. Verifica `stop.json` e `after.json` prima di considerarlo libero.
6. Salva `commands.log` e `report.md` nel formato della skill `android-cli`.
   Titolo `# Journey: <nome XML>`, poi `## Results` e un'intestazione
   `### Action: <testo originale> ✅` per ogni passo riuscito, ❌ se fallito
   o senza simbolo se non valutato. Aggiungi `- **Commands**:` con i comandi
   oppure `- **Comment**:` con l'osservazione. Per le verifiche usa anche
   `- **Screenshot**: stato`, con il numero corretto a due cifre.
7. Riprendi i percorsi e gli SHA per [registrare il risultato nello storico](ANDROID_TEST_HISTORY.md#journey-con-android-cli).
   Per un nuovo tentativo isolato prepara dati nuovi, senza riusare prove o
   modificare il tentativo precedente. Per aggiungere un caso usa un XML nello
   stesso percorso con un'azione per riga e verifiche che iniziano con
   `Verify ` o `Check ` in inglese, aggiorna la
   tabella e mantieni allineati i controlli dati quando il caso li richiede.

## Confronta le proposte grafiche

[Explore UI design options](https://developer.android.com/studio/releases#2026.2.3)
è la galleria della finestra Agent di Studio. Il progetto può essere usato per
compilare proposte in memoria e confrontarle prima di accettare una modifica.
Il collegamento [ACP](https://developer.android.com/blog/posts/build-your-way-use-any-ai-agent-of-your-choice-in-android-studio)
comprende Codex, Claude Agent e Antigravity. Questo da solo non dimostra che
ogni agente esponga la galleria. In questa sessione Desktop/CLI la galleria
non era accessibile. Progress UI si attiva in Studio per attività complesse
e non aggiunge un controllo da terminale. Nessun monitor supplementare.

Per una prova riproducibile da Codex usa [Compose Preview di Android CLI](https://developer.android.com/tools/agents/android-cli/commands/preview_render).
Il campione Places usa Material 3, `HubTheme`,
`HubSearchField` e luoghi inventati. Confronta la visita in primo piano e la
ricerca in primo piano, a parità di stato e dimensioni. È una prova statica,
senza rete applicativa, AVD o installazione. La prima esecuzione può scaricare
strumenti. La variante `:app@qa` disabilita i test unitari richiesti per le
risorse di Layoutlib. Usa `:app@debug` in un worktree isolato, senza modificare
Gradle e senza creare una versione da distribuire.

```bash
(
  set -euo pipefail
  umask 077
  mkdir -p "$HOME/.local/share/personalhub-qa"
  out=$(mktemp -d "$HOME/.local/share/personalhub-qa/preview.XXXXXXXX")
  source_file=tools/fixtures/journeys/PlacesOptions.kt
  dir=app/src/debug/java/com/gernalix/personalhub/designstudy
  mkdir -p "$dir"
  file="$dir/PlacesOptions.kt"
  (set -C; cat "$source_file" > "$file")
  trap 'if cmp -s "$file" "$source_file"; then rm -- "$file"; fi' EXIT
  android --no-metrics preview render :app@debug --component-tree --format=json \
    --output="$out" --fqn=com.gernalix.personalhub.designstudy.PlacesOptionsKt.VisitFirst \
    --fqn=com.gernalix.personalhub.designstudy.PlacesOptionsKt.SearchFirst \
    -- --max-workers=3 --no-configuration-cache > "$out/results.json"
  jq -er 'select(.success and (.results|length)==2) | .results[].imagePath' "$out/results.json"
)
```

Confronta entrambi i PNG e i rispettivi alberi dei componenti. Controlla
testi lunghi, pulsanti, ordine di lettura e contenuto visibile. Per Context
varia la posizione dei collegamenti, per Soldi quella dei filtri rispetto alle
transazioni, per History quella dei comandi di modifica e Undo. Varia un
elemento per volta usando sempre dati inventati. Presenta le opzioni,
attendi la scelta e implementa soltanto quella approvata. Verifica il diff
e separa la successiva prova funzionale dal confronto grafico.

### Prova interattiva dei valori ricorrenti

Per verificare le schermate complete usa `LinkedValuesGalleryTest#prepareForReview`
solo nella variante QA isolata abilitata dal test su AVD autorizzata. Segui
[la procedura per l'emulatore](ANDROID_EMULATOR.md) e il registro delle prove.
La preparazione richiede un profilo di test vuoto e popola dati inventati.
Ogni spesa ha almeno due prodotti. Le assegnazioni rispettano i vocabolari
esistenti. Quando un tipo di record non ammette tag, `LinkedGalleryInitializer`
li fornisce soltanto alla vista della demo. Il codice della variante ordinaria
non carica il profilo dimostrativo.

Per il confronto A/B mantieni separati i pacchetti QA e i rispettivi test.
Conserva APK e impronte locali di A prima di installare B. Controlla il nome di
ciascun pacchetto e il relativo profilo sintetico. La versione A si chiama
**PersonalHub Test** e B **PersonalHub B**. Il confronto non incrementa NV.
La [tabella dei campi](TAGS_FACETS_LINKS.md#expanded-preview-b) descrive le differenze.

Dalla Home controlla People, Timer (Now, Events, Chains e Alerts), Places
(compresi Visits e Routes and check-ins), Substances (Home,
Stock, Prescriptions e Interactions), Finance (Transactions, prodotti e Cards),
Shipments, Sex, Notifications (archivio, Conversations e PH reminders), History,
Since when e Countdown. Verifica liste, campi espansi, selezioni condivise e
ritorno ai record. Durante la prova personale sospendi tap automatici, installazioni
e riavvii. Registra le approvazioni per modulo separatamente dai test automatici.
In B apri anche una singola spedizione e verifica corriere, ordine, storico e
passaggio alla modifica. Da Finance seleziona il giorno e scorri i gruppi di
risultati fino ai prodotti. In Timer controlla che il dominio condiviso apra
le catene corrette anche quando una sessione è attiva. Prova il ritorno alla
scheda iniziale dopo ogni selezione. Nei risultati di una giornata richiudi
Shipments e Timer separatamente e apri di nuovo Shipments. In Events controlla
i comandi rapidi e la voce Related events nel menu. In Substances verifica
gli intervalli prima e dopo, le scorte in mg e la quantità media nella stessa
unità. La preparazione di B corregge soltanto le scorte degli esempi iniziali
rimasti integri nel pacchetto di prova. Il codice resta nei test strumentali.

La suite `LinkedValuesEmulatorTest` usa uno scenario distinto per verificare
anche il passaggio da due record a uno e il ritorno a due.

### Anteprima B separata su Pixel

Solo su richiesta esplicita per la prova personale, genera **PersonalHub B**
con `./gradlew :app:assemblePreviewB -Ppersonalhub.previewB=true --no-configuration-cache`.
La variante arm64 usa il proprio pacchetto `com.gernalix.personalhub.previewb`.
Il primo avvio genera e verifica gli stessi esempi della galleria nel suo
archivio privato. Il caricamento dei tag dimostrativi riguarda solo il profilo
iniziale. Le build ordinarie non contengono il generatore. I test su emulatore
conservano i controlli di hardware e identità originali.

Verifica il manifest finale, firma e impronta. Segui le regole del Pixel in
[AGENT_WORKFLOWS](AGENT_WORKFLOWS.md#pixel-access-and-apk-installation).
Con il seriale fisico verificato in `ANDROID_SERIAL` e proprietario attivo usa
`python3 tools/android_pixel_apk.py install --preview-b --timeout 150`.
Questo percorso consente solo una prima installazione per il proprietario.
L'app dimostrativa non richiede Internet, chiamate o posizione e non registra
un servizio di ascolto delle notifiche. Non sostituire né cancellare installazioni
preesistenti. Confronta gli UID, l'impronta di entrambi gli APK e lo stato
della protezione del dispositivo, poi apri la demo dal suo launcher. Solo
l'arrivo alla Home dopo il primo caricamento attesta la verifica degli esempi.
Lascia la demo aperta per la prova personale e termina il controllo remoto.
NV e consegna della versione definitiva restano separati.

### Places dopo la scelta grafica

L'opzione A mette la visita in corso sopra la ricerca. Per rivedere la
schermata effettiva usa le [anteprime di debug](../feature/luoghi/src/debug/java/com/gernalix/luoghi/ui/home/PlacesHomePreview.kt).
Chiamano `HomeScreen` con dati inventati. La destinazione `:app@debug`
fornisce già `ComposeViewAdapter` anche per queste funzioni della feature.
Con `:feature:luoghi@debug` la compilazione è riuscita ma il rendering è
fallito per l'assenza di questa classe. Controlla l'esito JSON e le immagini.

```bash
(
  set -euo pipefail
  umask 077
  mkdir -p "$HOME/.local/share/personalhub-qa"
  out=$(mktemp -d "$HOME/.local/share/personalhub-qa/places.XXXXXXXX")
  screen=com.gernalix.luoghi.ui.home.PlacesHomePreviewKt
  android --no-metrics preview render :app@debug --component-tree --format=json \
    --output="$out" --fqn="$screen.VisitInProgress" --fqn="$screen.CheckedOut" \
    --fqn="$screen.LongVisitName" -- --max-workers=3 --no-configuration-cache > "$out/results.json"
  jq -er 'select(.success and (.results|length)==3) | .results[] | .imagePath, .componentTreePath' "$out/results.json"
)
```

Controlla la visita in corso e lo stato dopo l'uscita a 390 dp, poi il nome
lungo con tema scuro e testo al 130% a 320 dp. Entrambi i comandi devono
precedere la ricerca anche quando vanno a capo. La durata resta leggibile
nell'elenco. Per verificare le interazioni senza occupare un dispositivo,
esegui il test [LuoghiLinkNavigationTest](../feature/luoghi/src/test/java/com/gernalix/luoghi/LuoghiLinkNavigationTest.kt)
selezionando `activeVisitPrecedesSearchAndOpensHistoryEvenWhenFilteredOut`
tramite [run-junit](ANDROID_TEST_HISTORY.md). Il test filtra l'elenco su un
altro luogo, verifica la permanenza della visita e apre la cronologia.
