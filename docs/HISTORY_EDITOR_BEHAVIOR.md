# History: apertura degli editor e conservazione della ricerca

## Scegli la sezione History

| Se devi… | Leggi per intero | Controllo decisivo |
| --- | --- | --- |
| Ridurre il lavoro di una ricerca | [Pagine e stato](#requisito-esplicito-dellutente), [letture locali](#letture-storiche-locali-già-inizializzate) | Limite nella query, riuso nella stessa Activity, invalidazione corretta; non basta contare le righe mostrate. |
| Aprire o riaprire un editor | [Destinazione proprietaria](#destinazione-e-responsabilità-della-modifica), [aperture ripetute](#aperture-ripetute-della-stessa-voce), [prove](#prove-richieste) | Tap sul corpo, valore originale, Cancel e seconda apertura; Dettagli e Undo sono azioni diverse. |
| Gestire una prescrizione | [Legami People/Soldi](#collegamenti-della-prescrizione), [eventi e Records](#prescrizioni-eventi-e-records) | Cercare non scollega; mostrare un Record non inventa un evento passato. |
| Modificare WordPulse, tag o Risorse | [Intervallo](#wordpulse-modifica-dellintervallo-della-sessione), [tag](#tag-editor-dal-corpo-history), [Risorse](#risorse-collegate-alle-schede-note-link-e-documenti), secondo il tipo | L'owner valida e salva; l'identità resta stabile, conflitto e no-op non riscrivono i dati. |
| Annullare una modifica già salvata | [Cancel e Undo](#cancel-e-undo-locale-delle-modifiche), [archivio locale](#cronologia-locale-indipendente-dallattivazione-git); per assunzioni [owner Sostanze](#undo-delle-assunzioni) | Distinguere bozza da compensazione; nessuna inversa parziale del gruppo. |

Per Timer, seleziona il comando esatto: un esito verificato per uno
non estende le stesse garanzie a tutti gli altri.

| Se cambi… | Leggi | Confine da conservare |
| --- | --- | --- |
| Uno Stop o l'avvio ordinario | [Undo di avvio e Stop](#undo-ordinario-di-avvio-e-stop--ambito-e-prove) | Commit, ricevuta ed effetto Android sono distinti; un esito incerto non è reversibile per supposizione. |
| Uno Stop nella scheda Catene | [Arresto della catena](#arresto-di-una-catena-e-undo-del-collegamento) | Scollega la sequenza; non ferma il Timer o l'allarme del passo corrente. |
| Il salvataggio dello snapshot | [Revisioni dei campi](#revisioni-dei-campi-dello-snapshot-prerequisito-delle-transizioni-timer), [snapshot obsoleti](#salvataggi-da-snapshot-obsoleti) | Verifica revisione e database dentro la transazione; nessuna sovrascrittura dalla cache UI. |
| Nome/tag iniziali o creazione retrodatata | [Prima denominazione](#prima-denominazione-e-modifica-dei-tag-del-timer-attivo), [creazione già scaduta](#creazione-retrodatata-già-scaduta--compatibilità-ripristinata) | Distingui ON_START differito, scadenza silenziosa e richiesta di notifica non confermata. |
| Cancellazione di un Timer attivo | [Delete ordinario](#cancellazione-del-timer-ordinario-ancora-attivo) | Delete non è Stop; conserva identità e tag, non avanza la catena. |
| Risultato, durata o Undo di un Random Timer | [Cancel e OK](#random-cancel-della-risposta-non-conferma-il-risultato), [orario e storico](#random-modifica-dellorario-e-vecchie-voci-history) | La sola chiusura del dialogo non registra una risposta; le vecchie azioni senza ricevute non acquistano un Undo. |
| Avvio o modifica della definizione di una catena | [Avvio atomico](#avvio-catena-primo-passo-e-collegamento-atomici-undo-verificato), [definizioni](#definizioni-delle-catene-salvataggio-e-undo-di-dominio) | Sostituire il collegamento non ferma il Timer precedente; Purge non è Undo. |

I checkpoint di QA sono prove datate su artefatti precisi, non stato
dell'installazione di oggi. Per il trasporto dati ritirato e la preservazione
dello storico, vedi i confini della migrazione.

## Letture storiche locali già inizializzate

L'installazione dei metadati appartiene all'apertura Room, non a ogni chiamata
recent/detail/stats. Non ripristinare quei richiami nelle letture: oltre al lavoro
superfluo possono produrre notifiche di mutazione e attivare coordinatori di scrittura.
I dettagli storici preservati si leggono dall'archivio locale senza configurazione
o token Git. Un archivio corrotto o non coerente con l'identità dell'indice va rifiutato.
La prima ricostruzione di una proiezione statistica mancante resta distinta dal
riuso successivo; non si eliminano le statistiche per rendere una lettura artificiosamente
priva di scritture. Prove host1879 e native1881 e relativi limiti sono descritti in
BACKUP_PROTECTION.md. Le misure dirette su emulatore non
sostituiscono l'accettazione dell'interfaccia nell'APK finale sul Pixel.

## Cronologia locale indipendente dall'attivazione Git

Audit, History e feedback in primo piano non leggono più l'impostazione di
attivazione Git per mostrare il passato o risolvere un annullamento. La composizione
prova prima i proprietari Sostanze e Timer; core conserva il blocco contro inverse
generiche di Timer, compensazioni e gruppi già annullati. Per un gruppo storico
indicizzato devono essere presenti localmente TUTTI i payload: non si propone
un'inversa parziale o un ripiego su una sola Activity.

`MutationUndoTarget.Git` conserva temporaneamente il nome storico per i consumer,
ma dettagli e oggetti di questa inversa si leggono soltanto da ArchivedHistoryStore.
Un contenuto mancante viene segnalato, senza scaricarlo implicitamente dal repository.
L'esistenza della riga è solo un indizio economico per l'offerta: anteprima/applicazione
continuano a verificare integrità, identità, valori attuali e vincoli. Il collegamento
al commit remoto è stato rimosso dalla voce espansa; la provenienza locale resta.

Indice storico, payload, statistiche, marcatori Undo e registro delle patch già
applicate appartengono ai dati salvati. Copia di un profilo e importazione di un DB
devono conservarli insieme, non cancellarli o sostituirli con quelli del telefono
che esegue l'importazione. Resta separata la vecchia contabilità di trasporto,
ancora da ritirare. Prove e limiti in BACKUP_PROTECTION.md, checkpoint successivo
alla verifica nativa1881; questa modifica non è già installata sul Pixel.

## Requisito esplicito dell'utente

History globale e di modulo devono aprirsi rapidamente, conservare la ricerca già
completata e mostrare inizialmente gli ultimi 50 elementi o meno. Il pulsante per
proseguire carica ulteriori pagine di 50. Toccando il corpo di una voce, di qualunque
modulo, deve aprirsi il rispettivo prompt di modifica.

La riapertura nella stessa Activity riutilizza anche una richiesta pendente: il worker
appartiene al ViewModel, non alla composizione che lo attende. Chiudere la schermata non
giustifica riavviare la stessa lettura. Filtri, modalità, revisione e cursore separano
le richieste, così una modifica reale continua a invalidare i risultati. Le prove1568/
1574 e i limiti (inclusa la fine dell'Activity/processo e il rendering) sono documentati
in HISTORY_PERFORMANCE_20261114.md.

Il limite della pagina deve essere applicato nella query, prima di aggregare il lavoro
delle sorgenti. La sola presenza di 50 righe sullo schermo non prova che la query sia
limitata. Filtro, pagine già caricate e scorrimento devono essere riutilizzati quando
i dati pertinenti non cambiano. Le prove e i limiti di misura sono in
HISTORY_PERFORMANCE_20261114.md.

Se arriva un nuovo evento, la Cronologia continua a mostrare le pagine già
richieste mentre aggiorna in sottofondo la stessa profondità con i cursori
nuovi. Una modifica ai filtri o alla modalità riparte dalla prima pagina.

Anche i Records applicano filtri, cursore e limite nella singola sorgente prima
dell'unione; i moduli esclusi non entrano nella query. L'identità canonica mantiene
l'ordine a parità di timestamp, senza duplicati fra pagine. Gli indici temporali e
le eccezioni selettive per FTS/identità fanno parte di questo contratto prestazionale:
non rimuoverli per semplificare SQL senza ripetere le prove su archivio grande.
Il checkpoint Records nello stesso documento distingue query misurate e rendering
ancora da verificare, compresa la conservazione dei confini delle date delle prescrizioni.

## Destinazione e responsabilità della modifica

- Il corpo della voce apre l'editor dell'elemento canonico nel modulo proprietario.
  Il controllo **Dettagli** resta un'azione separata, così come **Undo**.
  Per le voci storiche senza riepilogo nell'indice, Dettagli legge il contenuto
  verificato dall'archivio locale soltanto quando la voce si espande. Mostra i
  valori prima e dopo per i campi descrittivi previsti. Le credenziali, gli
  oggetti e i valori tecnici restano fuori dal riepilogo.
- La modifica riguarda il dato del modulo: deve passare dai suoi controller/repository,
  dalle sue validazioni e dalle sue transazioni. Conserva gli eventi storici e aggiunge
  le nuove mutazioni. Non riscrivere il vecchio evento per ottenere l'effetto di un editor.
- La destinazione usa modulo, tipo e identità canonica effettivi. Non aprire un elemento
  diverso soltanto perché possiede lo stesso ID numerico locale o un titolo simile.
- Un elemento mancante deve essere riconosciuto come tale. Non ricrearlo automaticamente
  né considerare una ricerca senza risultati come prova dell'esistenza del dato.
- Ogni tipo di voce deve avere una destinazione verificata. Coperture prive di un editor
  reale o di una destinazione definita restano aperte: inviare `ACTION_EDIT` da solo non
  dimostra il completamento del requisito per tutti i moduli.

## Aperture ripetute della stessa voce

Una nuova apertura deve funzionare anche dopo aver annullato o salvato il precedente
editor della stessa identica voce. I marcatori locali di deep link già gestito non
devono consumare per sempre quella destinazione.

Il percorso corrente invia l'azione EDIT del contratto condiviso e un token di richiesta
solo per i target interni. Il token distingue due aperture, non rappresenta un nuovo
elemento e non modifica l'identità canonica. Le Activity dei moduli consegnano la nuova
richiesta a `ModuleHistoryHost`, che rinnova lo stato di navigazione/consumo del deep link.
Il semplice passaggio fra contenuto e History conserva invece lo stesso contenitore
di stato e la sessione di ricerca dell'Activity.

Il contratto `HubDeepLinkContract.isEditRequest` riconosce sia `Intent.ACTION_EDIT` sia
l'extra di azione condiviso. Gli altri ingressi di visualizzazione mantengono il proprio
comportamento: la destinazione concreta dell'editor resta responsabilità del modulo.

Per People, un ingresso diretto in modifica non richiede i permessi telefonici né il
setup dell'overlay chiamate. I permessi già concessi continuano a registrare il listener;
l'apertura normale del modulo conserva il percorso di configurazione. La richiesta
Android di quei permessi aveva intercettato l'apertura dell'editor nel test 1541.

## Dati da preservare nell'editor

- Inizializzare i campi dai valori originali. Per le assunzioni mostrare la dose totale
  nell'unità registrata e conservare il moltiplicatore delle ricevute storiche.
- Presentare date e ore leggibili, senza esporre epoch, chiavi locali o UUID come campi
  tecnici da compilare. Un salvataggio senza modifica del testo conserva la precisione
  originale, inclusi i millisecondi e i valori numerici non mostrati per esteso.
- Chiudere il form dopo un salvataggio riuscito. Gli errori effettivi del proprietario
  devono restare leggibili nel form; non far apparire riuscita una modifica rifiutata.
- Per scorte, modifica e rimborso delle assunzioni vale la decisione esplicita in
  [SUBSTANCES_STOCK_BEHAVIOR.md](SUBSTANCES_STOCK_BEHAVIOR.md): l'insufficienza della
  scorta consente di registrare il consumo e lascia l'inventario a zero.

## Prove richieste

Verificare il percorso reale dalla voce all'editor, i dati caricati, annullamento e nuova
apertura della stessa voce. I pulsanti Dettagli e Undo richiedono i propri controlli;
un tap su quei controlli non è un tap sul corpo della voce.

Distinguere prove di query, rendering, navigazione, salvataggio e installazione finale.
Le prove su un package QA nell'emulatore non attestano una modifica ai dati del Pixel.
La copertura operativa corrente e la prossima azione sono mantenute in
WORK_RESUMPTION_20261114.md.

## Checkpoint verificato il 2026-11-14

- People e Luoghi: tap dalla History reale all'editor del proprietario, verifica del
  nome originale, annullamento e apertura ripetuta della stessa voce dalla History
  del modulo. People non intercetta l'ingresso EDIT con un nuovo setup telefonico.
- Assunzioni: tap dalla History all'editor, quantità originale 2,5, data leggibile,
  salvataggio di quantità 20 con scorta a zero e precisione temporale invariata.
- Pulsanti: registrazione reale con scorta iniziale 0 e 0,5, dose richiesta 2; scorta
  finale zero e decremento effettivo 0/−0,5, senza ridurre l'assunzione registrata.
- Questi quattro casi Android passano nella ricevuta 1543 sul package QA/version 83
  nell'emulatore API 36. Suite di dominio 1534:10/10; contratto deep link 1535:10/10;
  regressione del permalink di un evento con transazione completa 1539:PASS.

I tentativi 1536/1540/1541/1542 restano nello storico, con i loro fallimenti. Il caso
People ha riprodotto una richiesta Android di permessi estranea all'editor; per gli
altri controlli il test distingue il corpo della voce dai pulsanti e attende la
stabilità del layout del comando Salva, senza chiudere forzatamente la tastiera.

La prescrizione ha una prova Android separata (1545:1/1): il collegamento canonico EDIT
apre il form proprietario con il nome e le 17 dosi residue originali; annullare conserva
l'intera prescrizione invariata. Quel checkpoint provava la sola route canonica; la
successiva prova completa da History e Records è descritta sotto. Il tentativo 1544
è fallito per un selettore del test ambiguo fra dialogo e
scheda sottostante; il test corretto limita i controlli al dialogo, senza modifiche runtime.
Timer, Soldi e contatori hanno ora prove del nuovo percorso descritte sotto;
WordPulse dispone ora del form descritto nella sezione dedicata; gli altri tipi non
coperti richiedono ancora il completamento delle rispettive destinazioni. Restano inoltre la
misura del rendering caldo, il percorso Records e la copertura Undo di dominio.



## Collegamenti della prescrizione

L'editor non chiede di digitare ID People o Soldi. Mostra il medico collegato e la
spesa disponibile, permette di cercare contatti People (almeno due caratteri) e di
scegliere le spese tramite il titolo o nome di un articolo esatto, secondo il contratto
di ricerca esistente. Le scelte Soldi mostrano titolo, importo e data. I risultati
rimangono limitati; non caricare l'intero archivio per costruire questi selettori.

Il testo di ricerca non è il collegamento: digitare, cancellare il testo o ottenere
zero risultati non scollega il dato già salvato. La scelta di un risultato sostituisce
il legame; **Scollega medico/spesa** lo rimuove soltanto quando si salva. Annullare
conserva la prescrizione originale. Se l'etichetta di un legame esistente non è
disponibile, mostrare il limite e conservarne l'identità; non cancellarlo per ripulire
un campo vuoto. La persistenza mantiene i riferimenti locali/canonici attraverso il
percorso proprietario e i trigger duali esistenti.

Prove sul nuovo APK QA/version83 (SHA256
`65330e196e9f79dca8dd47bd7bbcd6b7152d1d5368edcdd9e2f28889545c8f85`):
il caso di apertura/annullamento passa nella ricevuta1547; il caso completo dei legami
passa nella1548. Quest'ultimo verifica ricerca senza cambiamenti, rimozione esplicita,
nuova scelta da People/Soldi e uguaglianza dell'intera entità, compresi riferimenti
canonici e date. La selezione dei chip è asserita prima del salvataggio, dopo stabilità
del layout. Non è una prova di importazione o di migrazione dei dati reali.

Le suite1546 e1547 restano FAIL: la prima aveva selettori che includevano anche i
campi di ricerca, la seconda non aveva verificato l'acquisizione dei tap sui chip e
ha rilevato il legame mancante dopo il salvataggio. La1548 passa dopo l'attesa di
stabilità e il controllo selezionato, senza ulteriori cambiamenti al codice runtime;
non si deduce da questo una causa certa del precedente tap non acquisito.
Contesti/log privati: `context-8.json`/`prescription-links-1.log`,
`context-9.json`/`prescription-links-2.log`, `context-10.json`/`prescription-links-3.log`.

## Prescrizioni: eventi e Records

La cattura semantica delle prescrizioni registra creazione, modifica e cancellazione
nella stessa transazione SQLite del dato. L'evento conserva identità canonica e nome
della sostanza al momento dell'azione; non deve diventare un evento della sostanza
soltanto perché quest'ultima fornisce il nome. Gli aggiornamenti contengono i soli
campi funzionali cambiati; il salvataggio di valori uguali e gli aggiornamenti interni
dell'identità non devono creare nuove azioni umane.

I Records mostrano le prescrizioni correnti alla loro data di prescrizione, ricercabili
tramite il nome della sostanza. Una prescrizione già esistente diventa consultabile
come Record: non inventare un evento di creazione passato. Le nuove azioni producono
eventi da quando la cattura è installata; quelli preesistenti restano conservati.
Gli eventi di cancellazione mantengono nome e identità storici, ma non autorizzano a
ricreare automaticamente una prescrizione mancante. L'inclusione nella History non
dimostra né abilita da sola un Undo sicuro di dominio.

Prova Android1555:2/2 PASS su QA83/API36: tap del corpo dalla History globale,
annullamento e riapertura dalla History del modulo, quindi apertura dai Records dello
stesso elemento. Ogni editor mostra le 17 dosi residue originali e Cancel conserva
l'intera entità. La seconda prova conferma ancora conservazione, rimozione esplicita
e nuova selezione dei legami People/Soldi con la cattura attiva.

La cattura aggiuntiva richiede il manifest di apertura `v6-prescription-history`:
il primo tentativo Android1553, fallito, aveva mantenuto i metadati v5 e non aveva
installato la nuova sorgente. Non attribuire questo esito all'ordine dei trigger
canonici: il difetto verificato è nel rinnovo dei metadati, corretto senza riordinare
i trigger né cancellare dati. La regressione JVM1554 copre vecchio manifest coerente,
prescrizione preservata, assenza di eventi storici inventati e cattura del primo vero
aggiornamento. Gli altri34 casi JVM1549–1552 coprono eventi, query, validazione dei
trigger importati e presentazione. L'APK finale e il Pixel restano fuori da queste prove.

Artefatti privati sotto `history-editors/`: `context-12.json`,
`prescription-history-2.log`, `prescription-open-manifest.json`, `prescription-jvm-1/`.
L'APK applicativo provato ha SHA256
`7b78b23f543fb35c1d992fdcb344b4ca3b542adf3d15f16ee06b634f3dfc67fe`.
Il precedente fallimento resta in `context-11.json` e `prescription-history-1.log`.

## Timer, Soldi e contatori: prova del percorso History

Android1560:4/4 PASS su QA83/API36. Per ogni caso il test apre un evento effettivamente
catturato nella History globale, tocca il corpo della voce, controlla il campo originale
nell'editor proprietario, annulla e ripete dalla History del modulo dopo ricerca del
nome. Al termine confronta i dati memorizzati con quelli originali.

- Soldi: transazione sintetica da−42,35 EUR, titolo e identità esatti; uscire dal form
  conserva l'intera riga del libro contabile.
- Timer: sessione sintetica conclusa, titolo e intervallo originali invariati e nessuna
  cancellazione. La fixture inserisce soltanto una riga conclusa nel DB QA per verificare
  lettura/navigazione; non avvia un timer, non crea allarmi e non dimostra salvataggio,
  sincronizzazione dello SnapshotStore, runtime di un timer attivo o Undo di dominio.
- Since When e Countdown: entrambe le modalità raggiungono l'editor autonomo del
  contatore originale e conservano l'intera entità dopo le due aperture/annullamenti.
  La modalità Countdown resta distinta nell'elenco, con identità canonica condivisa
  `since_when/counter` secondo il contratto esistente.

Questi percorsi erano già collegati agli editor; non è stata introdotta una nuova
implementazione alternativa. I soli cambiamenti runtime sono marcatori UI stabili per
i controlli Android. CompileDebugKotlin e build QA passano. I dati sono sintetici nel
package QA; nessun accesso al Pixel, incremento NV o rilascio finale.

Artefatti privati: `history-editors/context-13.json`, `remaining-editors-1.log`.
APK provato SHA256 `a682fafd56e6370c4ae3c6dff944733a6c5eb667c60c403ee72ea31f2bf43511`.
La copertura qui descritta non estende automaticamente la prova a trasferimenti,
ricorrenze, quick event, altri tipi di entità o Records di tutti i moduli.
Le destinazioni non coperte e le misure del rendering caldo/Records restano aperte;
la successiva copertura WordPulse è descritta sotto.

## WordPulse: modifica dell'intervallo della sessione

Il precedente ingresso mostrava soltanto la sessione e i contesti collegati. Ora un
ingresso EDIT apre il form degli orari della sessione nel modulo WordPulse. Un ingresso
di visualizzazione conserva la navigazione precedente. Il form usa date leggibili,
non UUID o epoch da digitare, e conserva i millisecondi originali dei campi invariati.
Le nuove aperture interne usano il token di richiesta condiviso già descritto sopra.

Il repository WordPulse modifica esclusivamente `started_at_utc_ms`/`ended_at_utc_ms`
della sessione, in una transazione. Non riscrive parole, correzioni, tempi di digitazione,
punteggi o AppState. Un salvataggio uguale è privo di scritture ed eventi aggiuntivi.
Un elemento sparito non viene ricreato; se la sessione è cambiata nel frattempo,
il form segnala il conflitto e richiede una nuova apertura invece di sovrascriverla.

Questi sono vincoli dell'implementazione del proprietario, distinti dalla decisione
esplicita dell'utente sulle scorte:

- La fine non precede l'inizio; l'intervallo deve includere tutti i timestamp già
  registrati di parole, avvio/fine digitazione e correzioni di quella sessione.
- Una sessione attiva rimane attiva e non inizia nel futuro. Una conclusa rimane conclusa.
  Il form non assume la responsabilità del comando separato di avvio della nuova sessione
  né cambia l'identità della sessione corrente. I controlli si svolgono nella stessa
  transazione dell'aggiornamento; non si spostano i campioni per rendere valido l'intervallo.
- Gli errori rimangono nel form; la chiusura dopo Salva indica un risultato riuscito.

Creazione, modifica e cancellazione delle sessioni sono ora fatti semantici catturati
con il tipo canonico `wordpulse/word_session` e un titolo leggibile. Il manifest di
apertura è `v7-wordpulse-history`, verificato sul QA aggiornato: installa le nuove
sorgenti senza incrementare NV/schema Room o inventare eventi precedenti. Nei Records
il tipo canonico riceve l'etichetta leggibile di sessione di digitazione.

Prove: JVM1562:5/5 dominio,1563:2/2 manifest,1564:9/9 eventi,1565:9/9 validazione import;
compile e controllo architettura passano. Il primo tentativo1561 resta FAIL: la fixture
usava `ensureCurrentSession` su una sessione conclusa per provare il caso attivo.
È stata corretta usando il reale comando `startNewSession`, senza cambiare quel consumer.
Robolectric/test-core sono dipendenze di test già usate dal progetto, non nuove librerie
runtime o servizi di backup.

Android1566:1/1 PASS su QA83/API36: corpo History globale→form, annullamento e riapertura
dal modulo; intervallo che esclude un campione rifiutato con errore e dato invariato;
ampliamento valido salvato mantenendo parola/metriche e millisecondi della fine; nuovo
ingresso dai Records con valori salvati. Questa prova non certifica prestazioni, Undo
di dominio, sessioni di ogni tipo, dati del Pixel o un artefatto finale distribuito.

Artefatti privati sotto `history-editors/`: `context-14.json`, `wordpulse-editor-1.log`,
`wordpulse-open-manifest.json`, `wordpulse-jvm/` (incluso `first-failed.xml`).
APK provato SHA256 `8c25c61bea8daeb2cc6f428711775c7de06d6e84b219f4196c68f32ff925bb34`.

## Tag: editor dal corpo History

L'ingresso EDIT del tag prima selezionava soltanto la relativa pagina. Ora apre il form
del proprietario con nome, descrizione, icona e colore. La richiesta legge direttamente
il singolo tag; non attende l'intero elenco o i backlink per aprire il prompt. VIEW conserva
la pagina precedente. Un elemento mancante non viene ricreato; l'errore resta esplicito.
Lo stato di richiesta gestita è salvabile per il passaggio fra contenuto e History;
un nuovo token interno rinnova il contenitore, consentendo di riaprire la stessa voce.

`SharedTagEngine.editTag` salva i quattro campi in una sola transazione. Conserva identità,
namespace/tipo, creazione, flag, metadati d'uso correnti, collegamenti e alias. Il controllo
dei duplicati usa la normalizzazione e il namespace già adottati dal proprietario.
Una collisione non salva parzialmente gli altri campi. Un tag eliminato resta mancante;
campi modificabili cambiati dopo l'apertura producono conflitto anziché sovrascrittura.
Aggiornamenti concorrenti dei soli metadati d'uso vengono preservati. Un salvataggio
normalizzato uguale non riscrive la riga né aggiunge eventi. Non rinominare/eliminare alias
o assegnazioni per ottenere un risultato apparentemente coerente con il form.

Il precedente comando Edit del tag usa lo stesso form atomico. Rename rimane disponibile
come azione separata. Errori di salvataggio rimangono nel form; l'editor si chiude soltanto
su risultato Saved o annullamento. Queste sono regole d'implementazione del proprietario,
non nuove decisioni dell'utente paragonabili alla scelta esplicita sulle scorte.

PASS_LOCAL: compile, architettura e preflight delle API/consumer; JVM1589:5/5 copre
conservazione di identità/edge/alias/metadati d'uso, singolo evento per l'edit, duplicati,
conflitti, mancanza e no-op. Android1592:1/1 su QA83/API36 copre corpo History globale,
nome originale, annullamento e riapertura dal modulo, rifiuto senza scritture del nome
duplicato e salvataggio di nome/descrizione con relazioni/alias invariati.

Artefatti privati: `history-editors/tags/{engine.xml,context-1.json,native-1.log}`.
La prova successiva1595 passa lo stesso flusso con un'identità opaca contenente `/`,
`?` e `#`. Il target del tag codifica il segmento URI senza cambiare l'identità nel DB;
la regressione JVM1594:1/1 copre anche spazio e `+`, con frammento URI assente. Non
sanificare o sostituire l'ID in archivio per rendere funzionante il collegamento.
Evidenza finale `context-2.json`, `native-2.log`, `uri-identity.xml` nella stessa cartella.
APK QA verificato per il percorso UI/identità SHA256
`5d352d1dc1fa9ac2914d0a1fbe529dc92351cd42f0b5aa5347a7efc1100301cc`;
la precedente1592/`context-1.json` usa un tag UUID e conserva il suo artefatto distinto.
La successiva suite JVM1596:6/6 aggiunge la preservazione esatta di valori legacy
vuoti/spazi non modificati: aprire/salvare o cambiare la sola descrizione non normalizza
silenziosamente gli altri campi. Questa ulteriore foglia del salvataggio è verificata
con compile e test di dominio (`engine-final.xml`), dopo il precedente APK UI1595;
non è dichiarato un nuovo artefatto QA o finale distribuito per quella foglia.
Nessuna prova di Records dei tag, di ogni percorso Activity/rotazione o di Undo globale
è implicata. Altri tipi (incluse risorse e visite) e rendering completo rimangono aperti.
Pixel inutilizzato; emulatore canonico arrestato. Nessuna migrazione live o consegna finale.

## Risorse collegate alle schede: note, link e documenti

Si tratta delle Risorse condivise (`hub/resource`) associate alle schede tramite
i collegamenti comuni di PersonalHub, per esempio a un contatto o a un luogo. Non
è l'editor degli allegati privati di Soldi o di altri archivi con proprietari diversi.
La modifica conserva l'identità della Risorsa e quindi i suoi collegamenti alle schede.

- Una nota apre titolo locale e testo. Il testo conserva esattamente spazi e righe.
- Un normale link web apre titolo e indirizzo. Un nuovo indirizzo non valido impedisce
  l'intero salvataggio, compreso il titolo: nessun aggiornamento parziale.
- Un documento apre il solo titolo locale. Riferimento al file, tipo e metadati del
  permesso restano invariati; questo editor non sostituisce il file e non acquisisce
  o revoca permessi Android. Un permesso già perso non viene riparato implicitamente.
- Un riferimento Workflowy gestito resta legato all'integrazione: titolo locale
  modificabile, indirizzo protetto. Con integrazione disattivata resta nascosto.
- **Cancel scarta la bozza senza scrivere.** Salva senza variazioni non aggiunge
  eventi. Se la Risorsa è cambiata altrove o è scomparsa, non sovrascriverla o ricrearla.

Le modifiche alle Risorse ordinarie entrano nella cronologia semantica. I trigger
Workflowy preesistenti conservano esattamente il vecchio SQL, così le copie precedenti
restano riconosciute. Trigger complementari coprono le Risorse ordinarie, senza
duplicare le transizioni verso/da Workflowy. La revisione di apertura v9 installa
la copertura anche a NV invariato, senza inventare eventi antecedenti.

Prove del checkpoint: host 1608 (6 editor), 1609 (10 registro), 1610 (3 riapertura);
Android 1621 (1 flusso con tre tipi di Risorsa): apertura dal corpo della voce globale
e di modulo, riapertura dopo Cancel, scarto della bozza, salvataggio e conservazione
dell'identità. Il documento del test usa un riferimento sintetico: verifica i
metadati, non l'accesso a un provider reale o a file personali.

APK QA84 non minificato SHA256
`4e0f7e31120cee1a63b6748bc94600affc1969aac5df90309b513200f08b43d3`;
APK test `9d4453f364be2ae47fb5989a392b2acf8d478e8e423a9eeac681d127ab560071`.
Prove private: `backlog-20261114/history-editors/resources/context-1.json` e
`native-1.log`. Nessuna installazione sul Pixel o consegna finale.

## Cancel e Undo locale delle modifiche

Cancel scarta la bozza prima del salvataggio. Undo, nella cronologia o nell'avviso
immediato, compensa invece una modifica già salvata e conserva la registrazione
dell'azione originale e della compensazione. Non confondere i due percorsi.

Il percorso locale ora autorizza le modifiche ai metadati di tag e Risorse, senza
Git: nome/descrizione/icona/colore dei tag; titolo/testo/indirizzo delle Risorse.
Non autorizza creazioni, eliminazioni, archiviazioni, cambi di namespace/tipo/permesso
o gruppi contenenti tabelle non supportate. Una transazione deve essere interamente
autorizzata: vietato annullarne soltanto la parte più facile.

Il ripristino conserva identità, alias, assegnazioni, riferimenti ai file e permessi.
Controlla nuovamente i valori al clic, rifiuta sovrascritture di cambiamenti successivi
e invalida il vecchio contratto se sono cambiati tipo/namespace/permesso o se la
stessa identità è stata eliminata e ricreata. Collisioni dei nomi e altri conflitti
annullano tutto il tentativo, senza marcatori falsi di successo. La compensazione
non propone ricorsivamente un nuovo Undo. I controlli sulle modifiche successive
eseguono lavoro soltanto al clic, non durante il rendering di cinquanta righe.

La policy `LocalHistoryUndoEngine` deve restare distinta dall'inversore strutturale:
non estenderla automaticamente a tutte le tabelle. Timer ha stato runtime, People
conserva audit e cancellazione logica, le assunzioni hanno scorte e decrementi effettivi.
Le rispettive regole devono essere completate prima di dichiarare Undo globale
o rimuovere il trasporto Git Data. Le vecchie cronologie prive di payload locale
restano conservate e non acquistano capacità di annullamento inventate.

PASS_LOCAL: invocazione1633, suite1630 (6 dominio/gruppi/conflitti),1631 (15 tag,
comprendenti due casi Undo con alias/assegnazioni e collisione),1632 (1 disponibilità
UI senza anteprime Git). Compilazione/architettura PASS. Android1634:2/2, avviso
nota e cronologia documento con Git disattivato, nel package isolato QA84/API36.
Il documento usa un provider sintetico: non prova l'accesso a file personali.
APK QA non minificato SHA256
`d8db3d7418eb9c3ce799035a9b0cde4e0783b245209697b40d688195549956d3`;
APK test `92f154ba81fba9749818212671d8e6811d25fadcf1e232223d12045cad8ca700`.
Contesto/log privati: `backlog-20261114/local-undo/context-1.json`, `native-1.log`.
Nessun incremento NV, installazione Pixel o consegna finale.

## Undo delle assunzioni

La composizione HistoryUndoTargets inoltra tap/macro e modifiche alle regole
del modulo Sostanze tramite SubstancesHistoryUndo, senza dipendere da Git Data.
Per i contratti vincolanti di stock corrente, ammanchi, ricariche successive,
quantità/orari precedenti e prove leggere SUBSTANCES_STOCK_BEHAVIOR.md.
Una normale modifica e Undo della modifica hanno calcoli diversi: non unificarli
facendo consumare ricariche successive per un ammanco storico.
Undo dell'eliminazione delle assunzioni è ora documentato nel medesimo contratto
del modulo. Il completamento degli altri domini resta aperto.

## Timer: salvare valori invariati non è una nuova modifica

Le modifiche a sessioni e associazioni dei tag passano dal proprietario SessionCore
e dal suo repository. Il repository rilegge lo stato nella stessa transazione
di scrittura; non usa tag/orari letti prima di acquisire il writer.

- Titolo, tag e scadenza effettiva invariati: nessuna riscrittura di timestamp,
  nessuna rimozione/reinserzione dei tag, nessun nuovo evento o richiesta di
  esportazione dal repository. L'ordine degli elementi di un insieme di tag non
  rende diversa un'associazione.
- Rinomina con tag invariati: i collegamenti dei tag restano intatti.
- Aggiunta/rimozione di tag: si scrivono soltanto le differenze, non tutta la lista.
- Orari: il confronto usa la fine effettiva dopo i normali limiti del tag timed.
  Una richiesta oltre la stessa scadenza già applicata non crea una finta modifica.
- Sessione mancante/eliminata: nessuna nuova scrittura e nessun successo fittizio.

Il comando dell'editor non aggiunge SESSION_EDIT_META/TIME all'audit quando
la sessione effettiva non è cambiata. I veri cambiamenti continuano a essere
registrati. L'interfaccia pubblica SessionCore resta invariata e la normale
riconciliazione degli allarmi resta attiva, anche quando non occorre riscrivere
la sessione. Non eliminare quest'ultima confondendola con la creazione di eventi.

PASS_LOCAL: SessionRepositoryMutationTest1659:5,1661:6 e controllo finale del
controller1663:1 (invocazioni1660/1662/1664). Prove su SQLite/Room reale in
Robolectric: revisione, timestamp, journal locale e registro semantico invariati
per no-op; collegamenti conservati; delta reali dei tag; scadenze e righe mancanti;
comando editor con controllo positivo delle vere modifiche e dell'audit.
Compilazione dell'app PASS. Nessuna nuova prova nell'emulatore, consegna APK o
misura di latenza della UI è implicita. Undo Timer completo resta da realizzare
con gli effetti sul runtime e sugli snapshot; non collegare un inversore SQL
generico direttamente a tutti i pulsanti.

## Timer: Undo delle modifiche a sessioni concluse

Il percorso TimerHistoryUndo è ora composto nella History e nell'avviso immediato.
Autorizza gruppi completi prodotti dall'editor di sessioni concluse: titolo,
orari e differenze dei tag. Non interpreta automaticamente ogni scrittura delle
sessioni come un'intenzione utente reversibile. L'editor marca il proprio comando
con `timer_session_edit`; aggiornamenti automatici/derivati e vecchie registrazioni
prive di quella provenienza non entrano in questa policy locale. SessionCore
accetta il flag opzionale `userEdit`, con default compatibile per gli altri caller.

Il proprietario verifica stato concluso, gruppo interamente supportato, assenza
di versioni successive e coerenza dopo l'inverso con i tag/configurazione attuali.
Sessioni attive, stop che riaprirebbero una sessione, creazioni/eliminazioni e
effetti delle catene richiedono ancora le proprie regole. Un rifiuto dopo
l'inverso riporta indietro dati e marcatori, non lascia una compensazione parziale.
L'inversore strutturale resta dietro l'autorizzazione del dominio; non collegarlo
direttamente a qualunque evento.

La verifica legge soltanto i tag dal JSON persistito, senza migrazioni implicite
dello snapshot o effetti sul filesystem. Non ripristina tutto il vecchio JSON
per annullare una sessione: le tabelle delle sessioni sono la sorgente autorevole.
Dopo il commit, un segnale interno al package e non esportato chiede alla schermata
Timer aperta di rileggere le tabelle tramite il coordinamento esistente, aggiornando
stato runtime e riconciliazione degli allarmi. Non nasce un nuovo scheduler.
La cronologia/audit originale e la compensazione restano conservate.

PASS_LOCAL:1665:12 (sessioni/tag/orari, no-op precedenti, configurazione mutata o
malformata con rollback, versioni successive e casi attivi/derivati non autorizzati);
1667:1 (nessuna anteprima Git per il target Timer locale). Invocazioni1666/1668
PASS. App compile e architettura PASS.
Android1669:1/1 sul package QA84/API36: History→editor→rinomina→runtime nuovo
osservato→Undo dall'avviso→database e medesimo ViewModel ripristinati; JSON
dello snapshot invariato durante Undo. Il test osserva il ViewModel soltanto
nel codice instrumentation, senza API diagnostiche aggiunte al prodotto.
APK QA non minificato SHA256
`045344e89ac22101b56d134f2af7af24f0cace5d4b07f0a9512ee164d596d80a`;
APK test `c87fa5d7bf23d7875f69152b57d303a90fe9d81c999928b0e0f782b2b0d033e4`.
Prove private: `backlog-20261114/timer-history-undo/context-1.json`, `native-1.log`.
Nessuna prova di Undo di timer attivi o di hardware allarmi, nessuna consegna finale.
Il precedente fallback Git e le altre azioni Timer vanno ancora revisionati: la
policy locale appena verificata non dimostra la sicurezza di quei percorsi.

## Timer: nessun ripiego sul vecchio ripristino Git

Il normale Undo della History e del feedback prova prima il proprietario Timer.
Le modifiche agli editor delle sessioni concluse già autorizzate continuano a passare
da TimerHistoryUndo, con controllo del gruppo e aggiornamento del runtime.
Se il proprietario rifiuta un'azione Timer, il resolver generico non deve offrirle
un ripristino Git: una verifica SQL e delle chiavi esterne non dimostra che timer,
promemoria e catene siano tornati coerenti.

Anche gli ingressi Git precedenti (anteprima, singolo evento e intervallo per autore)
rifiutano il gruppo intero se contiene sessions, session_tags o snapshot. Il controllo
precede il caricamento dei payload Git e la creazione della copia di prova. Selezionare
un membro di un altro modulo nello stesso gruppo non aggira questa protezione.
I dati storici restano consultabili; questa protezione non li elimina e non completa
il successivo lavoro di conservazione/dismissione del trasporto Git.

Motivo concreto della copertura ancora aperta: il primo nome/tag assegnato a una
sessione attiva inizialmente vuota può emettere ON_START; lo stop emette ON_STOP e
può avanzare una catena o scartare una sessione breve secondo le impostazioni.
Non basta invertire una riga per annullare tali effetti. Start/stop, sessioni attive,
creazione/cancellazione e catene richiedono ancora le proprie politiche e prove.
Questo controllo non afferma che ogni tabella degli altri domini abbia già Undo sicuro.

Prove host con Room/SQLite: TimerGitRevertBoundaryTest1674, quattro casi PASS
(invocazione1675). Rifiuto prima dell'accesso a payload assenti, gruppo misto selezionato
dal membro ordinario, intervallo autore senza cambiamenti parziali, resolver semantico
con controllo positivo non-Timer. MutationEventStoreTest1671:11 e
LocalHistoryUndoEngineTest1672:6 PASS. Primo tentativo1670/1673 fallito per una fixture
semantica priva dei valori richiesti prima/dopo, corretta nel test. Compile app e
checkArchitectureBoundaries PASS (timer-git-boundary-compile-1.log). Nessuna nuova
prova Android, installazione o consegna è attestata da questi test host.


## Timer attivo: annullare una rinomina già nominata (2026-11-15)

TimerHistoryUndo ora accetta anche il cambio di titolo di una sessione tuttora
attiva, purché nome precedente e corrente siano entrambi non vuoti e il gruppo
cambi esclusivamente titolo/timestamp di aggiornamento. Il comando reale di edit
non emette ON_START per una sessione già nominata; la prima assegnazione a una
sessione vuota può farlo e resta esclusa. Niente cambi ai tag, orari, expected_end,
status di eliminazione o identità nel gruppo ammesso per questa policy attiva.

L'autorizzazione continua a coprire tutto il gruppo e respinge versioni successive.
La verifica dopo l'inverso richiede lo stesso stato attivo/concluso, tag/configurazione
validi e attesa temporale coerente. Una sessione fermata successivamente non può
essere riaperta annullando la vecchia rinomina. L'Undo non riscrive l'intero snapshot
né reinvoca il controller di avvio; usa il segnale interno esistente per rilettura e
riconciliazione del runtime. Lo start_ms non cambia e il timer non riparte da zero.

PASS_LOCAL1851:16 freschi (wrapper1852), inclusi rinomina attiva, primo nome escluso,
tag/orari e nome svuotato esclusi, stop successivo respinto, più le regressioni delle
sessioni concluse. Compile app e architettura PASS.1847 FAIL16 con un caso fallito e
1849 FAIL1 diagnostico sono conservati: il vecchio fixture no-op includeva la prima
migrazione di random_timer_runs nei contatori. Ora il fixture inizializza quel
namespace prima della misura; gli assert no-op restano e il prodotto non è stato
modificato per questo errore. La diagnostica distingue hub_preferences dalle sessioni.
Nessuna nuova prova UI/runtime su Android per questa estensione; serve nell'accettazione
finale. Start/stop, tag/orari attivi, cancellazioni e catene restano ancora aperti.


## Timer: ripristino di una sessione conclusa eliminata dall'utente (2026-11-15)

L'eliminazione esplicita passa `userEdit=true` da SessionOwnerCapsuleViewModel al
SessionCore e al repository, con provenienza `timer_session_delete` nella transazione.
I vecchi caller restano compatibili con default false. Scarto automatico di sessioni
brevi, stop e pulizie derivate non diventano cancellazioni reversibili per inferenza.
Il repository segnala se ha davvero eliminato una riga; ripetere l'eliminazione o
usare un ID assente non crea storia, generazioni o ulteriori effetti del core.

TimerHistoryUndo può ripristinare solo sessioni concluse ancora nello stato eliminato:
gruppo interamente di eliminazione utente, sola modifica a deleted_at_ms/updated_at_ms,
valore precedente non eliminato, stessa chiave e nessuna versione successiva. I tag
rimangono sulle stesse righe e l'identità canonica non cambia. La verifica respinge
configurazioni temporali/tag non più compatibili e non riapre timer attivi.

L'eliminazione utente conserva il binding Hub, anche senza membri, aggiornandone
il ciclo di vita tramite l'owner esistente. Questo è intenzionale: rimuoverlo come
“orfano” perderebbe l'identità necessaria all'annullamento. Dopo l'inverso, l'owner
Hub riattiva il binding nella STESSA transazione Room dei dati e dei marcatori Undo.
Il callback di verifica del bridge core è ora sospendibile per consentire questa
riconciliazione database tramite il suo owner, senza effetti Android prima del commit.
Un errore del binding lascia sessione eliminata, binding eliminato e marcatori intatti.
Ruoli, membri e collegamenti aggiunti/rimossi dall'utente non vengono riscritti.
Il vecchio percorso di cleanup automatico mantiene la sua policy di eliminazione.

PASS_LOCAL1853:23 Timer (sette nuovi casi più16 regressioni),1854:6 inversore locale,
1855:2 integrazione Hub/Timer/People/Luoghi (wrapper1856):31 casi freschi, zero skip.
Casi nuovi: identità/tag/stato concluso conservati, scarti automatici e sessioni attive
esclusi, ripetizione/assenti no-op, contesto con ruoli preservato, binding senza membri
preservato, errore di riattivazione atomico, configurazione mutata/versioni successive
respinte. API/consumer closure, compile app e architettura PASS. Nessuna nuova prova
Android o consegna per questo incremento: start/stop/catene e accettazione finale
all-branch sul Pixel restano aperti.


## Nomi delle impostazioni nella cronologia

Le etichette catturate per `hub_preferences`/`settings` sono chiavi interne, non
nomi inseriti dall'utente. Il riepilogo usa descrizioni leggibili per le impostazioni
conosciute (integrazione Workflowy, promemoria Sostanze, layout Home); una chiave
sconosciuta resta una generica modifica alle impostazioni, senza esporre il namespace.
Non sostituire questa regola con una trasformazione generica degli underscore:
un nome realmente inserito per un luogo o un altro oggetto deve restare identico.
Anche la presentazione dei vecchi payload nasconde namespace, chiave e JSON di
archiviazione delle preferenze. I dati registrati e la ricerca nei dati non vengono
riscritti; cambia soltanto il testo proiettato per la UI.

HubActivityPresentationTest1918:17 PASS, wrapper1919, compilazione app PASS.
La regressione include le due chiavi osservate nella cattura Android1917, una futura
chiave sconosciuta, i payload storici e un nome utente con underscore conservato.
Nessuna nuova installazione per questa sola correzione testuale: l'accettazione
visiva nell'APK finale sul Pixel resta distinta.


## Timer attivo: Undo dell'ora iniziale senza avvio/arresto

La precedente esclusione degli orari attivi è superata SOLO per una modifica utente
che lascia end_ms nullo e cambia start_ms, l'eventuale expected_end_ms derivato e
updated_at_ms. Il controller reale updateChronologySessionTimes emette ON_STOP solo
passando da end_ms nullo a un valore; il caso ammesso non esegue start/stop/catene.
Non va etichettato come rinomina né usato per autorizzare una transizione di stato.

L'inverso ripristina l'ora originale, mantiene la sessione attiva e verifica la
scadenza contro i tag correnti. Un successivo stop/edit o una configurazione timed
non più coerente respingono l'annullamento; dati e marcatori restano atomici.
Riaprire una sessione conclusa, primo nome, tag attivi, stop/start e catene non sono
autorizzati per somiglianza. Non viene riscritto lo snapshot per ripristinare l'orario.
Il broadcast esistente ricarica lo stesso runtime aperto e riconcilia l'allarme.

PASS_LOCAL1920:28 casi Timer, wrapper1921, zero skip. Nuovi casi: orario/scadenza timed
ripristinati, sessione senza nome, altro timer e snapshot conservati, ripetizione
respinta, successivo stop, configurazione cambiata con rollback e riapertura esclusa.
La vecchia prova negativa sull'orario è sostituita dalla nuova policy positiva;
la prova del nome svuotato rimane negativa. Compile app/architettura e QA assembly PASS.

Native1924 PASS su emulatore API36, QA20/app85 non minificata: controller reale →
nuovo orario e AlarmManager.nextAlarmClock → click del pulsante Undo reale → stesso
ViewModel già aperto, database e scadenza AlarmManager originali. Sessione attiva,
snapshot identico durante Undo e seconda inversa respinta. Clock Android e allarmi
non simulati; SCHEDULE_EXACT_ALARM concesso solo all'installazione QA20 posseduta.
1922/1923 restano FAIL: il pulsante transitorio spariva durante l'auto-idling Compose,
anche con il click semantico. La versione finale controlla soltanto il clock delle
animazioni Compose e usa il normale performClick, senza cambiare tempi del prodotto.
Non è una prova di durata/gesto dell'APK minificato sul Pixel.

Evidenza privata: ~/.local/state/personalhub-qa/backlog-20261114/timer-running-clock-native/.
App SHA256 e3c56f4dce2f258282ee2eebcee235d2e8cf9328a11c6c5a1ca1a35535410c8d;
test1924 SHA256 67d24b72232a486e55bd5f9c53360c568e8e6ddbbaed576178d4a1423abfc8be.
QA20 app/test rimossi dopo verifica hash; tre pacchetti preesistenti invariati.
Start/stop/catene, tag attivi e accettazione finale all-branch sul Pixel restano aperti.


## Revisioni dei campi dello snapshot: prerequisito delle transizioni Timer

La tabella locale hub_snapshot_field_revisions conserva identità e revisione dei
campi registrati dai rispettivi proprietari. Non è una cronologia alternativa né
una cache da cancellare: i futuri esiti di transizione potranno riferirsi a questi
token per riconoscere anche un campo cambiato e poi riportato allo stesso valore.
Backup, copia profilo e ripristino devono conservarli con i dati. La presenza dello
stesso valore attuale, da sola, non dimostra che nessuna azione sia intervenuta.

Room installa il registro e i tre trigger con il manifest interno v12; schema28 e
NV non cambiano. Nessuna installazione DDL durante letture/rendering della History.
Il writer Timer registra radice, activeChainRun e timeFenceRules nella transazione
esistente. Gli aggiornamenti degli altri campi non avanzano la revisione della
catena; cancellazione/reinserimento e JSON corrotto invalidano la conoscenza precedente.
La riparazione di tracker mancanti/alterati cambia l'identità dei token già presenti,
mentre la normale riapertura/reinstallazione dei metadati li conserva.

Il normale salvataggio Timer aggiorna ora la riga esistente invece di REPLACE:
REPLACE cancellava e reinseriva la riga e avrebbe simulato un reset del grafo a ogni
salvataggio. Restano la stessa transazione, la sincronizzazione delle identità degli
avvisi e il tracciamento della modifica. Il registro è escluso dai journal generici
di dominio e non crea una falsa azione utente o upload.

I backup schema28 precedenti senza il registro sono validi. Un registro presente ma
incompleto, con tracker alterati, identità/campi non validi o struttura diversa viene
rifiutato prima di sostituire dati. Le prove includono un vero snapshot esportato e
validato conservando identità e contatore.

PASS_LOCAL:57 casi distinti, zero skip:1925(8 revisioni),1930(16 validazione import),
1927(4 manifest),1928(29 Timer).1926 ripete i primi14 casi import, non conta come
copertura aggiuntiva; wrapper1929/1931. Consumer chiusi, compile app/architettura e
assemblaggio QA app/test PASS. Non completa ancora Undo di start/stop/catene:
servono gli esiti registrati dal proprietario e il blocco delle scritture da cache
obsolete prima di offrire l'inversa. Nessuna migrazione dei dati sul Pixel attestata.


Native1932 PASS, checkpoint12609a216eae5b13a6a8a75d8b12ad617578aa3a, emulatore API36
QA20/app85. Il test del controller reale/click Undo/runtime già aperto/AlarmManager
continua a passare e verifica che le revisioni di catena e avvisi siano presenti e
invariate durante Undo dell'orario. Non è una prova del comando chain-stop, ancora
non implementato. App SHA256 b042525b43c5be6a37d31af0d486e125f32d8e254ffc087294b9a001cda434d6;
test SHA256053d1bcd0a05f54c8706d3f1d18f34e0e5d76ab2e556ed4fc1a93156d442be76.
Evidenze private timer-snapshot-revisions-native/. Due soli pacchetti QA20 rimossi
dopo verifica degli hash, tre pacchetti preesistenti e relativi percorsi preservati.
Permesso allarmi esatti limitato al pacchetto rimosso; facade STOPPED. Pixel intatto.

### Salvataggi da snapshot obsoleti

I quattro writer runtime dello snapshot (ViewModel, widget, auto-consistenza e
riparazione dei nomi tag) usano ora una lettura con revisione reale della radice.
La verifica avviene anche dentro la transazione SQL del salvataggio: leggere e
confrontare il JSON prima di scrivere non basta. Il riferimento al database caricato
impedisce di riutilizzare una vecchia autorizzazione su un altro profilo o dopo
riapertura, anche con contatori copiati identici. Il risultato restituisce la
revisione della propria scrittura effettivamente confermata, mai una rilettura
successiva che potrebbe appartenere a un altro writer. Una transazione esterna
ancora aperta non può produrre una falsa ricevuta di commit.

Se il ViewModel è obsoleto, ricarica lo stato persistito e non ripristina la vecchia
copia in memoria sopra quella nuova. I comandi dei controller attendono il termine
del caricamento; una modifica esplicita rifiutata mostra che occorre ripeterla.
La manutenzione idempotente perde la corsa senza sovrascrivere gli altri dati e
senza dichiarare eseguita una patch non salvata.

Questa protezione non rende ancora atomici avvio/arresto/catene: le relative
scritture di sessione, regole e stato catena devono essere coordinate dal loro
proprietario prima di poter offrire Undo. Non eliminare la protezione per far
passare un comando composto né ripiegare su un'inversa SQL generica.

PASS_LOCAL:43 casi distinti (revisioni1938:9, repository1934:29, privacy1935:3,
widget1939:2); wrapper1937/1940 e compile/confini architetturali PASS.
Native1942 PASS, QA20/API36: una modifica esterna sintetica della catena sopravvive
al vero onPause/salvataggio in background; lo stesso ViewModel la ricarica e un
successivo salvataggio valido avanza la radice conservando la revisione della catena.
Non è una prova di chain-stop. Il primo tentativo1941 è FAIL: attendeva il marcatore
foreground azzerato dal caricamento iniziale; il test corretto usa un vero ciclo
pause/resume e attende il commit di preparazione. Evidenze private:
timer-snapshot-fence-native/context-2.json, instrumentation-2.log e proof-2.json.

La regressione nativa dell'orario ha inoltre riprodotto un difetto della riparazione
legacy: i tag di una sessione aperta vengono esportati con fine provvisoria “adesso”,
ma ciò non prova che la sessione sia conclusa. La riparazione cercava soltanto righe
chiuse e poteva crearne una seconda; compariva anche un ulteriore avviso di creazione
durante la prova Undo. Ora controlla nella stessa transazione le sessioni aperte e quelle
cancellate con medesimi inizio e titolo, lasciando quei record proiettati intatti.
Non disattivare questo controllo come se impedisse un recupero: evita duplicazioni
e resurrezioni da cache. Le vere sessioni storiche mancanti restano recuperabili.
Prove host1947(7 casi esistenti)+1948(3 casi DB reali Robolectric), wrapper1949 PASS;
1946 conserva il fallimento di compilazione iniziale del nuovo fixture.

Native1950 e1951 PASS sullo stesso APK corretto, QA20/API36: rispettivamente
controller reale → pulsante Undo in foreground → stesso runtime e scadenza allarme
originale, e salvataggio obsoleto → nuova catena preservata → reload → nuovo save
valido. Il test Undo attende il vero gate di caricamento (la prima schermata rapida
non basta) e aziona l'accessibilità del pulsante per evitare coordinate animate.
I fallimenti1943/1944/1945 restano conservati: comando anticipato al caricamento,
poi duplicazione legacy riprodotta sia con tocco sia con azione semantica.
Evidenze: timer-snapshot-fence-native/context-5.json, instrumentation-6/7.log,
proof-6/7.json e completion.json. App SHA256
b85d9facf99ac811aa904340b45165304537198e5062c7b01019a61e8db1e8a8;
test79227a1f5b845f1b1a79ca3181fe540fc425dedad15f949668ed98aba470b259.
Entrambe le installazioni QA20 rimosse dopo verifica degli hash; tre pacchetti
preesistenti e relativi percorsi preservati. Nessuna prova o installazione sul Pixel.

### Arresto di una catena e Undo del collegamento

“Stop” nella scheda Catene interrompe la sequenza automatica, lasciando attivo il
Timer del passo corrente e il suo allarme. È il contratto già esistente, ora
preservato esplicitamente: non modificarlo per fermare anche il Timer senza una
nuova richiesta dell'utente. Undo di questa azione ripristina soltanto il
collegamento della catena; non avvia né ferma sessioni e non emette avvisi esterni.

Il proprietario ChainRunTransitions modifica soltanto activeChainRun nel JSON
persistito, sotto DatabaseGate e dentro una transazione SQL che controlla la
revisione realmente caricata e l'identità del database. Registra nella stessa
transazione l'esito semantico timer.chain.stopped, con prima/dopo, revisione del
collegamento, revisione delle definizioni chains e stato/sequenza del journal della
sessione. Nessuna nuova tabella, coda o servizio. La cache UI non viene mutata prima
del commit e resta bloccata ai salvataggi finché il reload non ha pubblicato i dati.

L'inversa è del proprietario, senza fallback SQL generico: rivalida tutti i dati
nella propria transazione e registra timer.chain.restored con sorgente hub_undo.
Una modifica successiva del collegamento, della definizione o della sessione
invalida Undo anche se poi torna al valore iniziale. Una sessione conclusa o
cancellata non può essere ricollegata con questa inversa. Le altre modifiche allo
snapshot, inclusi i normali salvataggi in background, restano conservate. Lo stato
senza catena usa l'assenza del campo, come SnapshotStore.save: scrivere null esplicito
farebbe invece sembrare il successivo salvataggio ordinario un nuovo cambio di catena.

PASS_LOCAL:1952(10 transizioni),1953(29 repository),1954(9 fence),1956(7 testi History);
wrapper1955/1957, compile app/confini architetturali e build QA app/test PASS.
I test comprendono rollback di esito/inversa falliti, protezioni ABA, Timer concluso,
salvataggio ordinario successivo e rifiuto di una transazione esterna non confermata.
Native1958 PASS, emulatore API36/QA20: controller reale Stop → pulsante Undo in
foreground tramite accessibilità → stessa ViewModel riapre il collegamento;
sessione e AlarmManager restano identici. Una modifica indipendente sintetica
appUsageMs resta conservata nell'inversa e nel reload. Non è una prova di arresto
della sessione, avvio catena o avanzamento automatico, che restano aperti.
Evidenze private timer-chain-stop-native/context-1.json, instrumentation-1.log,
proof-1.json, installation-1.json e completion.json. App SHA256
19b5079f2ba5e129013a4ed7202a69002a75957853f89578fa9a9cd3c155106a;
test4e4e6948653d71efa3764996b9adb89708f4ea378f64034cb369bf715bb80df1.
Pacchetti QA20 rimossi dopo controllo degli hash; tre pacchetti preesistenti
preservati. Pixel non usato, nessuna consegna finale. L'apertura della nuova voce
History della catena nel suo editor deve ancora essere collegata/verificata.

### Voce History di una catena → editor ordinario

Le nuove voci semantiche timer.chain.stopped/restored aprono il normale
ChainEditorDialog toccando il corpo della voce oppure Open. L'evento rimane un
fatto storico; l'editor carica la definizione corrente della catena, anche quando
il nome è cambiato dopo quell'evento. Non usare il vecchio payload come modello da
riscrivere. Il percorso passa dall'API .hub.TimerChainHistoryRoute del proprietario,
con riferimento locale transitorio: non crea una falsa identità canonica condivisa
e non introduce un adapter globale o nuove tabelle. Riferimenti mancanti, eliminati,
malformati o con ID duplicati non vengono indovinati né ricreati.

La verifica del riferimento è una lettura pura, sotto DatabaseGate per l'intera
vita del cursore. Il gate di caricamento esistente espone ora il proprio stato
come StateFlow, mantenendo gli stessi lock e le stesse generazioni: l'editor
aspetta il caricamento autorevole, non la sola prima schermata veloce. Una catena
non più disponibile mostra un messaggio esplicito. Il dialogo ordinario conserva
la bozza soltanto localmente fino a Save; Cancel non modifica la definizione o la
sua revisione. Il salvataggio è disabilitato in sola lettura, anche nella normale UI.

PASS_LOCAL:1964(4 route, inclusa attesa del blocco di sostituzione),1960(10 transizioni),
1961(9 fence); wrapper1962/1965.1959 è la precedente versione a3 casi della stessa
suite route, non copertura ulteriore. Compile app, confini architetturali e QA build
app/test PASS. Nessuna nuova DDL/migrazione/NV/CI remota.
Native1966 PASS, QA20/API36: vero Stop del controller → sua voce History → tocco
del corpo → editor normale; draft modificato e cancellato lascia identici catena e
revisione; la stessa voce riaperta salva un nuovo nome e poi mostra quel nome
aggiornato conservando i passi e il Timer ancora attivo.1963 conserva il PASS
della versione precedente alla lettura interamente racchiusa nel gate.
Evidenze private timer-chain-editor-native/context-2.json, instrumentation-2.log,
proof-2.json, installation-2.json e completion.json. App SHA256
1b449f0b69271ce650e1b5739df226ea210e92e629a6881671c28854f1501018;
test2c4750b8129ac158a7a91faf169e9311180dabae7864cdf2e3ea5fbf7b409d76.
Rimossi soltanto app/test QA20 verificati per hash; tre pacchetti preesistenti
preservati. Pixel non usato. Questa prova non completa gli owner di avvio/arresto
sessione, le altre azioni di catena o l'accettazione finale su Pixel.

### Calcolo separato dagli effetti di avvio/arresto — preparazione, non Undo completo

TimeFenceTransitionPolicy usa lo stesso matcher degli avvisi correnti per calcolare
regole proposte e PlannedTimeFenceEffect senza I/O. Congela titolo, messaggio, tag,
nomi e orario; considera nell'ordine cooldown e regole una tantum già riservate dai
precedenti eventi del medesimo piano. Questo piano non prova che un avviso sia stato
inviato. AlertsCapsuleViewModel.deliverTimeFenceEffect emette il payload congelato,
senza rivalutare una regola già disabilitata dal commit e senza risalvarla.
Il suo true indica l'accettazione della chiamata di emissione, non l'esecuzione
delle azioni a valle in Tasker. Una chiamata che fallisce può avere effetti parziali:
il futuro proprietario deve registrare lo stato, non dedurre “nessun effetto”.

Il flusso corrente mantiene la sua regola: una consegna rifiutata non consuma la
regola una tantum, che può corrispondere al successivo evento della stessa chiamata.
Un piano transazionale invece assume che le emissioni elencate siano riservate;
il proprietario dovrà registrarne separatamente esito/pending/incertezza. Non usare
il piano come scorciatoia per ignorare un rifiuto o autorizzare Undo di vecchie
azioni prive di esito completo.

ChainTransitionPolicy calcola separatamente passo successivo/completamento e titolo
senza allocare sessioni. Il piano rigoroso rifiuta indici attivi non validi: va
valutato PRIMA di modificare la sessione nella futura transazione. Il vecchio
advanceOnSessionStop resta invariato, perché applicare una nuova validazione dopo
il suo stop non atomico potrebbe lasciare un'operazione a metà. I nomi dei passi
riusano già la funzione pura, conservando ordine dei tag, esclusione degli eliminati
e fallback esistenti.

PASS_LOCAL:1967(9 avvisi/payload/emissione),1968(5 avvisi esistenti),1969(3 duplicati),
1971(6 piani catena),1974(11 transizioni, incluso controller reale con DB Robolectric);
wrapper1970/1973/1975.1972 è la precedente esecuzione della stessa suite a11 casi,
non copertura aggiuntiva. Compile app/confini architetturali PASS. Il broadcast
Tasker è registrato da Robolectric, nessuna esecuzione reale del destinatario provata.
Nessun nuovo APK/device test/installazione. Avvio/arresto sessione non sono ancora
riuniti in una transazione né autorizzati per Undo da queste sole funzioni.

### Proprietario transazionale delle sessioni — solo persistenza, non ancora collegato alla UI

SessionTransitions.commit esegue avvio o arresto nella propria Room.withTransaction.
Verifica istanza del DB e revisione caricata dentro SQL, calcola e valida la catena
prima di chiudere la sessione, usa SessionRepository senza effetti Android e conferma
insieme sessioni/tag, collegamento della catena, stato delle regole e fatto semantico
con prima/dopo e riferimenti al journal completo. I riferimenti semantici della
sessione sono arricchiti con l'identità canonica reale nella stessa transazione.
Nessun AlarmManager, prompt o Tasker viene eseguito dal proprietario di persistenza.

Un arresto corto conserva la politica di scarto e può comunque avanzare la catena:
non genera ON_STOP per la sessione scartata, ma può generare ON_START per il passo
successivo. Il binding esistente viene conservato e segnato eliminato, senza
perdere l'identità necessaria alla futura inversa. La durata e il clamp alla
scadenza seguono i calcoli esistenti del repository; gli indici di catena e i tag
non validi sono rifiutati prima di scrivere.

Il token della radice viene avanzato anche se il JSON non cambia: una mutazione
delle sessioni rende obsoleta la vecchia proiezione in memoria. Non eliminare questa
invalidazione come aggiornamento superfluo. La ricevuta viene catturata dentro SQL
e restituita solo dopo il commit Room. Fallimento dell'esito, del binding o
cancellazione della coroutine annullano insieme righe, regole, catena, revisioni,
journal e generazione; una transazione esterna non confermata non ottiene ricevute.

Gli avvisi pianificati e il runtime sono registrati pending, non come inviati.
Le immagini prima/dopo includono solo i campi dello snapshot realmente modificati;
le definizioni di dipendenza conservano revisioni, senza duplicare l'intero grafo
in ogni evento. Questo codice non è ancora il percorso dei pulsanti interattivi:
mancano collegamento, emissione post-commit e registrazione del completamento.
Il solo evento pending non autorizza Undo, né il replay automatico di effetti esterni.

PASS_LOCAL1978:14 casi +1980:1 cancellazione durante riconciliazione Hub Context;
wrapper1979/1981.1976 ripete i primi14 prima dell'ultima riduzione dei payload e
delle asserzioni generazione/contesto, non conta come ulteriore copertura. Compile
app e confini architetturali PASS. DB Room/SQLite reali sotto Robolectric; nessuna
prova Android nativa, installazione sul Pixel o nuovo APK attestata da questo passo.

### Continuazione dopo il commit e rappresentazione delle sessioni

`SessionTransitionRuntime` aggiunge prove nel registro semantico esistente,
nello stesso gruppo del comando, senza nuova tabella, servizio o coda. Prima di
eseguire la riconciliazione dei promemoria salva `timer.runtime.attempted`;
solo al ritorno del callback atteso salva `timer.runtime.completed`. Il callback
deve attendere la riconciliazione effettiva, non limitarsi ad accodare un lavoro.
Ogni avviso ha un indice nel piano originario e un tentativo salvato prima
dell'emissione, seguito da `dispatched` oppure `declined` se l'esito è noto.
`dispatched` attesta accettazione dell'invio, non esecuzione confermata da Tasker.

Un tentativo senza esito resta incerto anche dopo eccezione, cancellazione o
fallimento della registrazione dell'esito: non viene ripetuto automaticamente.
Un secondo chiamante concorrente non esegue gli stessi callback. Prima di ogni
registrazione vengono verificati identità del database, revisione del grafo e
piano completo; prima dei callback viene verificata anche l'identità corrente.
I callback non sono eseguiti dentro una transazione SQLite. Le registrazioni
fanno avanzare la generazione per le copie di sicurezza senza alterare la revisione
del grafo. Nessuna assenza di audit è interpretata come assenza di effetti esterni.

La riga leggibile usa l'intenzione `timer.session.started/stopped`, con priorità
superiore ai fatti primitivi derivati, anche quando Stop avvia il passo successivo.
Una sessione breve scartata è descritta come tale. Le ricevute tecniche restano
consultabili in Audit e nel gruppo, senza aggiungere descrizioni tecniche alla riga
umana. Questo non abilita Undo: manca ancora l'inverso autorizzato delle sessioni.

PASS_LOCAL1989/1990:25 casi del proprietario e della continuazione, inclusi
concorrenza, cancellazione, rifiuto, esito incerto, fallimento della ricevuta,
database sostituito, revisione cambiata e piano incompleto. PASS_LOCAL1987/1988:
10 casi di presentazione.1984 registra un fallimento di compilazione della nuova
fixture Tag, corretto prima dei run1985 e1989. Compilazione app e confini PASS.
Queste sono prove host Robolectric, non prove native o consegna sul Pixel.
La continuazione esiste ma non è ancora collegata ai pulsanti interattivi.

### Collegamento ai comandi della schermata Now

La creazione ordinaria `NowCapsuleViewModel.createNewSession` passa ora da
`createRunningSession` al proprietario transazionale. Anche l'arresto usato dalla
schermata (`updateSessionTimes`, sessione aperta con nuovo termine) passa dal
proprietario; non esegue il precedente salvataggio separato di sessione, catena e
regole. I metodi diretti add/toggle usano lo stesso percorso. Il Random Timer,
la cancellazione e la prima modifica di nome/tag conservano ancora percorsi propri
e richiedono le rispettive politiche; non sono dichiarati coperti da questa modifica.

Il coordinatore riserva Loading e la versione caricata dalla UI sotto il gate
sincrono, poi rilascia quel lock prima di sospendersi su Room. Cancella e attende
prima il post-load, poi il refresh che quel lavoro potrebbe aver accodato.
Confronta versione precedente e nuovo caricamento abbinato ai dati: leggere una
versione recente non autorizza a salvare una vecchia schermata. Durante il comando
un reload esterno e markPersistenceReady non possono riaprire le scritture.
La verifica dell'identità del DB viene ripetuta sul dispatcher Main prima di
riconciliazione ed emissione, anche dopo un'attesa nel cambio di dispatcher.

Dopo il commit, la continuazione registra il tentativo, rilegge lo stato effettivo
senza pubblicare Ready e attende la riconciliazione dei promemoria. I partecipanti
al reload, che cancellano le code transitorie, sono avvisati PRIMA dell'emissione:
un avviso appena mostrato deve rimanere visibile. Ready viene pubblicato nel
finally del proprietario; nessuna sua pulizia successiva deve interferire con un
secondo comando appena partito. Un errore o una cancellazione rilegge i dati e
riconcilia i promemoria senza ripetere gli avvisi; preserva anche un prompt già
accettato quando un successivo invio diventa incerto. Il messaggio distingue un
salvataggio fallito da una sessione salvata con avvisi non interamente confermati.

La creazione restituisce al callback la riga realmente salvata, dopo il ripristino
dello stato della UI; non inventa una SessionUi se manca la riga. Una creazione
ordinaria senza nome e senza tag conserva intenzionalmente il comportamento
precedente: salva il timer, ma differisce ON_START fino alla prima modifica.
Il piano registra esplicitamente se l'evento iniziale era richiesto. Questa
decisione evita avvisi anticipati e non va interpretata come un evento perso.

PASS_LOCAL2006/2007/2008 (wrapper2009):8 prove MainViewModel/Now/controller,
25 prove del proprietario e delle ricevute,29 regressioni editor/Undo esistenti;
zero skip. Compilazione app e confini PASS.2005 conserva il fallimento di
compilazione per il riferimento al tipo del callback, corretto prima di2006.
PASS_NATIVE2010:APK QA20 non minificato, stessi hash verificati prima e dopo
l'installazione; invoca i metodi Now usati dalla schermata, verifica callback di
creazione, prompt realmente visibile, arresto con avanzamento della catena,
AlarmManager nativo e tre ricevute di invio. Prove private in
`timer-session-command-native` (context2, installation3, instrumentation3, proof3).
Il test non attesta un tap sul pulsante Compose, un'esecuzione Tasker confermata,
Undo di avvio/arresto o accettazione dell'APK finale sul Pixel.

La prova2000 copriva i metodi diretti add/toggle prima dell'ampliamento al percorso
Now;1999 aveva output test OK ma registro INCOMPLETE perché mancavano gli stati raw.
La ripetizione con gli stessi byte ha prodotto2000. Le prove non si sommano come
casi distinti. Il primo build nativo aveva un nome enum errato nella fixture,
corretto prima di installare. Undo di avvio/arresto rimane intenzionalmente chiuso.

### Undo ordinario di avvio e Stop — ambito e prove

`SessionTransitionUndo` autorizza ora l'inversa dei comandi ordinari conclusi.
Richiede il proprietario versione1, il piano completo e le ricevute ordinate:
runtime tentato/completato, ogni invio tentato/rifiutato e completamento finale.
Un avviso accettato, un tentativo incerto o una ricevuta mancante non diventano
«nessun effetto»: in questi casi non si offre un falso annullamento. Una scadenza
nativa già trascorsa viene rifiutata perché la sveglia potrebbe essere già suonata.
La disponibilità preliminare viene sempre verificata di nuovo nel clic, sotto transazione.

L'autorizzazione applicativa verifica le immagini delle righe prima/dopo contro il giornale
locale, le revisioni dei campi realmente posseduti e dell'associazione di catena,
la definizione della catena quando modificata, i tag validi e le scadenze compatibili.
Modifiche successive alla sessione o ai suoi tag, anche cambiate e poi riportate
al valore iniziale, invalidano l'inversa. Per catena e regole si usano anche i
contatori causali, non soltanto il valore JSON. L'app rilegge le righe correnti e
controlla il risultato effettivo delle scritture prima di registrare il successo.

L'inversa è di dominio: un avvio annullato e il passo successivo creato da uno Stop
diventano righe cancellate logicamente, con identità e tag conservati. Non sono
DELETE fisici: la presenza della storia impedisce il bootstrap di una vecchia copia
interna e conserva i riferimenti Hub Context. Lo Stop riapre la riga originaria,
ripristina l'associazione precedente ed eventualmente la prenotazione di un avviso
rifiutato. Si riscrivono solo i campi dello snapshot posseduti, su JSON corrente;
modifiche estranee e campi futuri delle regole restano preservati. Lifecycle dei
binding, marcatori del giornale, attività compensate e risultato semantico sono
nella stessa transazione. Errori, scritture ignorate o cancellazione del coroutine
prima del commit riportano tutto allo stato precedente. Non si autorizza un'altra
inversa della compensazione, né una seconda esecuzione dell'annullamento originario.

Dopo il commit si riconciliano i promemoria nativi senza emettere ON_START/ON_STOP
o Tasker. Il tentativo e il completamento dell'inversa sono registrati separatamente;
la sola modifica SQL non è dichiarata completamento Android. La schermata aperta
ricarica insieme sessioni, catena e regole con il segnale di transizione annullata,
preservando prompt estranei. Anche il reload interno dei nuovi comandi conserva
le code di avvisi precedenti: aggiorna la proiezione Quick Events senza richiamare
il callback generale che azzera i prompt. Il feedback dell'intenzione attende il
proprio completamento, invece di ripetersi per ogni ricevuta intermedia. La cronologia
dà priorità a «Cancelled session start» / «Resumed session» sui fatti SQL derivati.

I comandi interattivi di Timer aspettano il proprio turno prima della scrittura.
Il tocco sulla scheda attiva invia uno Stop dedicato e un secondo Stop sulla
stessa sessione lascia intatto l'orario di fine già salvato. La riconciliazione
degli allarmi usa le sessioni ancora attive, quelle già pianificate e quelle
coinvolte nel comando o in Undo. La lettura e il calcolo della proiezione delle
sessioni avvengono fuori dal thread UI, mentre il clock invalida solo le righe
visibili di Ora.

La prova `TimerInteractionLatencyPixelTest` confronta sul Pixel 8a due package
QA isolati con archivi sintetici di 32 e 4.096 sessioni concluse. Per ciascuna
dimensione registra quattro ripetizioni dei tempi dal tocco al risultato
visibile per avvio, apertura dell'editor, salvataggio e stop. I manifesti e
le misure restano nello [storico locale dei test](ANDROID_TEST_HISTORY.md#profiling-del-pixel).

PASS_LOCAL2023/2024:41 casi SessionTransitionsTest. PASS_LOCAL2019:11 integrazioni
MainViewModel/Now,2020:29 regressioni editor/Undo,2027/2028:12 casi di presentazione
e feedback. Totale93 casi distinti della selezione, zero skip; i run precedenti
2011/2013/2018 ripetono sottoinsiemi (34/38/40), non aggiungono copertura. Compilazione
app e confini PASS. La prima compilazione dell'inversa aveva un problema locale di
smart cast nella query del binding, corretto prima dei test.

PASS_NATIVE2029:due clic sul vero pulsante foreground Undo in una singola prova:
annullamento dell'avvio con cancellazione della sveglia, annullamento dello Stop con
ripristino della stessa sessione, del passo della catena, della scadenza e della VM
già aperta. Il passo successivo rimane come tombstone e non si può annullare due volte.
Prove private `timer-session-undo-native`, context/installation/instrumentation/proof3.
2025 e2026 restano FAIL registrati: il primo non avanzava il clock Compose dopo il
clic; il secondo selezionava due pulsanti durante la transizione fra Snackbar.
La fixture ora avanza i frame e seleziona il pulsante sotto il testo dell'intenzione
specifica. Nessun timeout o durata UI dell'app è stato allungato per far passare la prova.
APK QA20 non minificato e immutabile durante il run; nessuna accettazione Pixel o
consegna finale attestata. Random Timer, prima modifica di nome/tag e cancellazione
in esecuzione richiedono ancora le proprie politiche complete.

### Prima denominazione e modifica dei tag del Timer attivo

La limitazione precedente sulla prima modifica di nome/tag è ora superata per i
comandi ordinari Now/session editor. Nome, associazioni dei tag, scadenza derivata,
prenotazione ON_START e intenzione `timer.session.edited` sono salvati insieme dal
proprietario SessionTransitions. Una sessione inizialmente senza nome e senza tag
emette ON_START soltanto alla prima denominazione/assegnazione; rinomine e cambi
di tag successivi non ripetono quell'evento. Un salvataggio identico non scrive,
salvo che debba concludere una scadenza già trascorsa.

Il proprietario versione2 dichiara esplicitamente sia la scadenza derivata sia
l'eventuale richiesta di notifica nativa; campi mancanti restano stato sconosciuto.
Una modifica che porta la scadenza nel passato conclude nella stessa transazione
la sessione all'ora prevista. Conserva il comportamento della riconciliazione
esistente: niente ON_STOP né avanzamento della catena per questa scadenza automatica.
La notifica viene richiesta soltanto dopo il commit, con tentativo ed esito della
richiesta registrati. L'API Android non restituisce conferma di consegna: il registro
indica `unconfirmed`, non un avviso ritirabile. Non si ripete un tentativo incerto.

Se il tag prevede NONE, la conclusione è invece dichiaratamente silenziosa, senza
tentativo di notifica. Può essere annullata quando nessun altro effetto è accettato
o incerto e la sessione originaria è ancora ripristinabile con scadenza futura.
Undo ripristina la stessa riga, nome, tag e scadenza, senza creare un nuovo timer o
riemettere ON_START. Verifica di nuovo ricevute, giornale, revisioni e stato corrente
nella transazione del clic; un prompt già accettato non diventa annullabile soltanto
perché successivamente chiuso. I prompt estranei restano nella VM aperta.

Non chiamare una mutazione repository identica dentro una transazione proprietaria:
un figlio che termina senza successo può invalidare silenziosamente il commit
esterno. Il proprietario evita quel no-op e verifica la presenza durabile del
proprio esito prima di restituire la ricevuta. Un rollback annidato non può essere
riportato come salvataggio riuscito. Inoltre programmazione e cancellazione delle
sveglie di sessione sono serializzate: cancellare un PendingIntent fra la sua
creazione e la registrazione lasciava una sveglia orfana nel servizio Android.

PASS_LOCAL2045-2048, wrapper2049:52 proprietario/runtime/inversa,15 integrazioni
Now/VM,29 regressioni editor,13 presentazione,109 casi distinti, zero skip.
2052/2053, wrapper2054:15 integrazioni e5 riconciliazione dopo la correzione dello
scheduler; non sommare i15 ripetuti come copertura nuova. Compilazione app/confini
e assemblaggio QA app/test PASS.2038/2039 conservano il fallimento sul rollback
annidato del no-op scaduto; corretto e verificato anche con un figlio artificiale
che invalida la transazione senza lanciare errore.

PASS_NATIVE2051:tre pulsanti Undo in foreground, prima denominazione con prompt
reale non annullabile, notifica Android effettivamente osservata per la scadenza,
conclusione silenziosa e ripristino del timer lungo con sveglia originale.2050
resta FAIL: dati e ricevute Undo ripristinati, ma vecchia sveglia Android orfana
impediva il controllo finale. Stessa fixture e attese, nuovo APK con scheduler
serializzato:2051 PASS.2037 provava una versione precedente con due Undo e non è
accettazione dei byte attuali. Prove private `timer-session-metadata-native`,
context/installation/instrumentation/proof3, QA20 non minificato v85. Pacchetti QA20
rimossi verificandone gli hash; tre installazioni preesistenti conservate. Nessun
Pixel né APK finale. Random Timer, cancellazione in esecuzione e altri comandi
catena restano da completare. La creazione retrodatata con scadenza già trascorsa
richiede ancora una verifica di compatibilità dedicata: questo controllo della
modifica dei tag non la certifica.

### Creazione retrodatata già scaduta — compatibilità ripristinata

La verifica dedicata2055/2056 ha riprodotto il problema indicato sopra: la creazione
Now con un tag temporizzato e un inizio abbastanza remoto rimaneva aperta dopo Ready.
SessionTransitions Start distingue ora l'ora iniziale della sessione dall'ora del
comando. Prenotazione delle regole e cooldown usano l'ora del comando, come il
percorso precedente alla conversione atomica. Se la durata è già trascorsa, inserisce
e conclude la riga all'ora prevista nella stessa transazione; callback e schermata
ricevono lo stato già concluso. Nessun ON_STOP/avanzamento di catena viene aggiunto.

Il proprietario Start versione3 dichiara `start_expiry` e `native_completion`, anche
quando null. La notifica NORMAL/ALARM segue il commit e resta un invio non confermato
dall'API, quindi non si propone un falso Undo. Con NONE, senza altri effetti accettati
o incerti, Undo annulla la creazione conservando la riga conclusa come tombstone;
non riapre una sessione già scaduta. Le vecchie registrazioni Start versione1 continuano
a usare i controlli originali. Le future scadenze che passano dopo il commit restano
affidate alla riconciliazione temporale ordinaria. La History descrive correttamente
la conclusione invece di presentarla come timer tuttora in corso.

PASS_LOCAL2057-2060, wrapper2061:56 proprietario,18 integrazioni,29 regressioni,14
presentazione.2063/2064:57 proprietario dopo l'aggiunta della compatibilità con vecchi
Start versione1. Totale118 casi distinti selezionati, zero skip. App compile/confini
e assemblaggio QA PASS.2055/2056 restano FAIL della riproduzione prima della correzione.
PASS_NATIVE2062:creazione Now di due timer retrodatati, entrambi già conclusi nel
callback; vera notifica NORMAL non annullabile; vero pulsante Undo della creazione
silenziosa, tombstone senza riapertura e nessuna sveglia pendente. Prove private
`timer-backdated-start-native`, context/installation/instrumentation/proof/completion1,
QA20 v85 non minificato. Pacchetti di questa prova rimossi e tre preesistenti preservati;
emulatore fermato tramite facade. Nessun test sul Pixel o nuovo APK finale distribuito.

### Cancellazione del Timer ordinario ancora attivo

DeleteRunning è ora un comando SessionTransitions con proprietario versione4 e
policy esplicita `soft_delete_without_stop_or_advance`. Conserva la distinzione
fra Delete e Stop del percorso Now/cronologia: nessun ON_STOP, nessuna regola
consumata, nessun passo successivo creato. Se la sessione è quella corrente della
catena, rimuove nella stessa transazione il collegamento attivo, evitando un
riferimento a un timer cancellato. Questa è la policy applicativa di cancellazione;
non è una richiesta di cambiare il significato del pulsante Stop.

Riga e tag sono conservati come cancellazione logica, così come identità e collegamenti
Hub; cambia il lifecycle del binding senza eliminarlo. L'esito semantico rispetta
il contratto degli eventi deleted (before presente, after assente); l'immagine fisica
della riga cancellata resta nella prova di dominio. Dati, campo catena, lifecycle,
giornale, revisioni ed esito sono atomici. Anche una scrittura apparentemente riuscita
che un trigger annulla viene rifiutata prima di restituire una ricevuta falsa.
La cancellazione della sveglia segue il commit e precede il completamento del comando.

Undo ripristina la stessa riga attiva, i tag, la scadenza e l'eventuale collegamento
di catena. Controlla ricevute complete, stato delle righe, giornale e revisioni,
definizione della catena e validità attuale dei tag/scadenze. Un'altra associazione
o definizione modificata e poi ripristinata invalida l'autorizzazione causale.
Una scadenza nel frattempo trascorsa non viene riaperta. Nessun ON_START/ON_STOP
viene riemesso. Dopo l'inversa, la sveglia e la VM già aperta sono riconciliate.
Il percorso esistente per cancellazioni di sessioni concluse rimane separato.

Il vecchio Snackbar di Quick Start chiamava Delete presentandolo come Undo
dell'avvio, senza verificarne gli avvisi già prodotti. Ora Quick Start usa il
feedback condiviso del proprietario: offre Undo solo quando l'avvio è effettivamente
reversibile. Anche l'API diretta deleteSession inoltra al medesimo proprietario,
senza il vecchio Stop+Delete implicito. Questo non certifica ancora Random Timer.

PASS_LOCAL2071-2074, wrapper2075:63 proprietario,19 integrazioni reali VM/Now,
29 regressioni editor,14 presentazione.2076/2077:64 proprietario dopo l'aggiunta del
trigger che annulla la cancellazione. Totale126 casi distinti selezionati, zero skip.
Compile app, confini e assemblaggio QA PASS.2065/2066/2069 conservano il primo
fallimento sul contratto dell'evento deleted, corretto nel produttore senza allentare
MutationEventStore.2070 conserva il comando errato che combinava testDebugUnitTest
e testBuildType=qa; nessun XML precedente è stato importato come nuova prova.

PASS_NATIVE2078:metodo Now di cancellazione e vero pulsante foreground Undo;
verifica stessa riga/VM, catena senza avanzamento e sveglia Android rimossa e poi
ripristinata all'identica scadenza, nessun avviso/regola ON_STOP. Prove private
`timer-running-deletion-native`, context/installation/instrumentation/proof/completion1,
QA20 non minificato v85. Pacchetti di prova rimossi verificandone gli hash, tre
installazioni preesistenti conservate, emulatore fermato via facade. Nessun Pixel
né APK finale. Random Timer richiede ancora un proprietario completo per i propri
metadati/risposta/scadenza: non dedurne la copertura dall'Undo del timer ordinario.

### Random Timer — durata conservata, proprietario completo ancora aperto

La riproduzione2079/2080 ha dimostrato due perdite della scadenza: una modifica dei
metadati ricavava la durata dai tag, mentre una modifica/conclusione dell'orario la
azzerava se non esisteva un tag temporizzato. Ora il repository riconosce dal namespace
database `random_timer_runs` la durata scelta e la conserva. Cambiare l'inizio sposta
la scadenza della stessa durata; concludere oltre la scadenza chiude all'ora prevista.
Il controllo sul numero di tag temporizzati resta valido, ma quei tag non sostituiscono
la durata casuale. La conclusione automatica conserva il risultato ancora da rispondere.

Le letture interne del proprietario e dell'idoneità Undo usano il database ricevuto,
senza inizializzare preferenze legacy durante la verifica. Un'appartenenza malformata
o un run riconosciuto senza durata valida impediscono la modifica senza riscrivere
righe, giornale o contatori. Il percorso atomico di modifica nome/tag conserva lo
stesso override e, se già scaduto, pianifica la normale notifica Random anche senza
un tag temporizzato; non cerca un tag inesistente né converte la scadenza in null.

Questo è un prerequisito, non il completamento del proprietario Random. L'inversa
ordinaria non include ancora metadati del run e risposta: ora rifiuta anche l'offerta
preliminare, evitando un pulsante che poi fallisce al clic. Questa protezione va
sostituita con l'inversa Random effettiva prima di dichiarare il lavoro completo;
non è la soluzione finale richiesta. Creazione atomica, risposta e relativa causalità,
gestione della cancellazione e verifica nativa specifica restano aperte. Anche il
percorso generico delle vecchie modifiche/conclusioni va verificato per Random.

PASS_LOCAL2086-2089, wrapper2090:65 proprietario,35 repository,20 integrazioni VM/Now,
3 isolamento profili,123 casi distinti della selezione, zero skip. Compile app e
confini PASS.2083/2085 conservano una prova con aspettativa errata sulla sveglia host:
in assenza del permesso exact alarm il fallback esistente usa AlarmClock; la prova
corretta verifica la stessa scadenza casuale senza cambiare la policy Android.
Nessuna nuova prova nativa, installazione o consegna Pixel in questo checkpoint.

### Random Timer — creazione atomica e Undo della creazione

StartRandom usa ora SessionTransitions, proprietario versione5. Riga, durata casuale,
stato iniziale non risposto, giornale ed esito sono una sola transazione. Conserva il
comportamento precedente di Random: nessun ON_START, nessuna regola consumata. La
verifica sotto writer impedisce un secondo Random ancora attivo e rifiuta collisioni
con un'identità già presente. Il callback restituisce la riga realmente salvata dopo
la riconciliazione Android; non costruisce più una riga fittizia come ripiego.

Il namespace hub_preferences/random_timer_runs è già catturato dal giornale locale
generato sulle tabelle di dominio. Non introdurre un secondo contatore o nuovi trigger
per questo caso: le sequenze originali forniscono la causalità anche per cambiamenti
SQL riportati al valore iniziale. Il proprietario verifica l'unica mutazione attesa
del namespace, chiave tipizzata, payload prima/dopo e immagine effettiva. Se manca la
registrazione, il comando non può restituire una ricevuta di salvataggio riuscito.
Le scritture saveRun leggono e aggiornano l'insieme degli ID sotto la stessa transazione.

Undo della creazione è disponibile solo prima della scadenza e con ricevute runtime
complete. Ripristina il namespace precedente e cancella logicamente la nuova riga,
conservandone identità/storia. Un'altra modifica allo stesso namespace, anche se poi
annullata nei valori, invalida l'inversa; namespace diversi restano preservati. Controllo
del giornale e dell'immagine corrente si ripetono nella transazione del clic. Un errore
nel ripristino delle preferenze riporta indietro anche la riga e i marcatori Undo.
Il runtime cancella la sveglia e aggiorna la stessa VM dopo il commit dell'inversa.

Una creazione già scaduta salva direttamente la conclusione all'ora prevista, conserva
la domanda ancora da rispondere e richiede la notifica NORMAL dopo il commit. La
richiesta rimane un effetto non confermato dall'API, senza falso Undo. Il debounce
riconosce lo stesso avvio, senza respingere un nuovo avvio diverso subito dopo Undo;
il vincolo di un solo Random attivo resta nel proprietario SQL.

PASS_LOCAL2102-2105, wrapper2106:73 proprietario,22 integrazioni,35 regressioni repository,
14 presentazione.2107/2108 ripetono22 integrazioni con nuovo avvio immediato dopo Undo;
2109/2110 portano il proprietario a74 includendo un ripristino namespace ignorato da
un trigger. Totale145 casi distinti selezionati, zero skip. Compile app/confini e
assemblaggio QA PASS.2093/2094 e diagnostici2098/2100 conservano il primo rifiuto
dell'inversa perché il suo validatore non ammetteva ancora la riga hub_preferences;
corretto ammettendo soltanto il namespace/payload di creazione provati. Nessuna policy
di import/backup o metadato di schema è stato cambiato per risolverlo.

PASS_NATIVE2111:creazione Now con durata1 nota solo alla fixture, vera sveglia osservata
in AlarmManager, pulsante Undo in foreground e sveglia cancellata; nuova creazione
retrodatata già conclusa, notifica Android osservata, vera domanda con durata nascosta
prima dell'invio, inserimento risposta→Save→risultato→OK. La conferma compare nel
giornale del namespace e la domanda non resta pendente. Il test non prova Cancel.
Prove private `random-timer-creation-native`, context/installation/instrumentation/
proof/completion1, QA20 non minificato v85. Pacchetti propri rimossi dopo controllo hash,
tre installazioni preesistenti preservate; emulatore fermato tramite facade, Pixel non usato.

Creazione/Undo sono ora coperti; modifica, eliminazione, orario e vecchie registrazioni
Random necessitano ancora della policy specifica prima di rimuovere le altre protezioni.
Resta inoltre da correggere il Cancel del risultato: il callback attuale chiama
markAnswered come OK. Questa è evidenza del codice esistente, non una decisione
dell'utente da conservare: Cancel deve chiudere la bozza senza modifiche persistenti.

### Random: Cancel della risposta non conferma il risultato

L'apertura di Timer considera solo l'ultima sessione conclusa visibile.
Una sessione ordinaria più recente impedisce di riproporre un esito Random
precedente. Cancel, Back e dismiss registrano sul dispositivo la chiusura del
dialogo per quel profilo e quella conclusione, anche alla riapertura di Timer.
Il risultato resta senza risposta nel database e il giornale rimane invariato.
Una conclusione diversa dopo Undo può aprire un nuovo dialogo.

**Fonte corrente:** [RandomTimerStore](../feature/multitimetracker/src/main/java/com/example/multitimetracker/RandomTimerStore.kt)
e [NowScreen](../feature/multitimetracker/src/main/java/com/example/multitimetracker/capsules/now/ui/NowScreen.kt).
La chiusura è locale al dispositivo, ma sopravvive alla riapertura di Timer
per la stessa conclusione. Non equivale a `answered` nel database.

**Checkpoint storico:** la prova nativa sotto esercitava il comportamento
precedente in cui la chiusura era solo in memoria. Non usarla per affermare
che oggi il dialogo ricompare alla ricreazione della schermata.

La correzione del punto precedente è ora verificata. Cancel, Back e dismiss del
dialogo passano allo stesso callback locale: la domanda viene esclusa solo dalla
schermata corrente, senza chiamare markAnswered. Durata, riga conclusa, preferenze
Random e relativo giornale restano invariati. La bozza viene scartata. Ricreando
la schermata la domanda ancora non risposta è nuovamente disponibile, con campo
vuoto; la rinuncia non deve diventare una conferma persistente per impedirne il ritorno.
La sospensione locale è legata all'istanza del database, evitando di riusare gli ID
di una schermata per un altro database/profilo. Non si salva nelle preferenze.

Save calcola il risultato nella bozza del dialogo; OK conferma che è stato gestito
e registra answered nel namespace esistente. La prova nativa2112 inserisce una
risposta provvisoria, preme il vero Cancel e verifica immagine del namespace e
sequenza del suo giornale identiche, nonché riga e domanda ancora pendenti.
Ricrea l'Activity, verifica la bozza vuota, poi completa risposta→Save→risultato→OK
con il nuovo cambiamento nel giornale. Include le regressioni native di creazione,
Undo, sveglia reale e conclusione retrodatata; è un solo run, non casi aggiuntivi da
sommare alla selezione host145 precedente. Back/dismiss condividono il callback ma
non sono stati azionati separatamente in questa prova; nessuna prova multi-profilo
runtime viene dedotta dal solo controllo della chiave di memoria.

Compile app/confini e assemblaggio QA PASS. Prove private
`random-timer-result-cancel-native`, context/installation/instrumentation/proof/completion1,
QA20 v85 non minificato. Hash installati verificati, pacchetti propri rimossi e tre
installazioni preesistenti preservate. Emulatore fermato via facade; nessun Pixel né
APK finale. Restano le altre policy Random di modifica, eliminazione e orario.


### Random in esecuzione: Undo di nome/tag, cancellazione e Stop

SessionTransitions versione6 conserva la semantica delle operazioni1/2/4, ma
acquisisce anche immagine e limite del giornale del namespace Random. Non scrive
preferenze soltanto per acquisirne la proprietà. Runtime e inversa verificano la
chiave canonica, la sequenza precedente alla propria transazione, la stessa immagine
e l'assenza di cambiamenti successivi nello stesso namespace. Anche una modifica
poi riportata al valore iniziale invalida Undo; scritture in altri namespace no.
Le versioni ordinarie precedenti e la creazione Random versione5 restano distinte.

Nome/tag conservano la durata Random, anche se il tag ha un'altra durata. Delete
conserva durata/risposta e identità, cancella logicamente la riga e scollega la
catena senza Stop né avanzamento. Stop conserva lo stato Random; l'inversa può
ripristinare anche la catena e rimuovere il passo successivo creato dalla stessa
operazione. Tutte le protezioni esistenti su revisioni, righe, definizioni ed effetti
restano attive. Undo non riapre una scadenza trascorsa né annulla un effetto esterno
già consegnato o incerto. Rispondere al risultato rende il precedente Undo non
applicabile, anche se la risposta viene poi riportata allo stato iniziale.

Il rinvio locale su Cancel è ora legato all'immagine precisa del risultato, non
al solo ID: Cancel dopo Stop, Undo di Stop e una nuova conclusione devono mostrare
nuovamente la domanda. Nessuna scrittura di answered o del giornale su Cancel.

PASS_LOCAL2113–2115, wrapper2116:83 casi owner,22 integrazioni reali VM,35 repository,
140 complessivi senza skip. Coprono anche risposta cambiata e ripristinata, scritture
SQL nel namespace, chiave non canonica/limite futuro, cancellazione già scaduta,
identità Hub, catena, no-op e cambiamento fra commit e runtime. Compile app,
confini architetturali e assemblaggio app/test QA PASS.

PASS_NATIVE2118, RandomTimerLiveUndoDeviceTest: pulsanti Undo reali dopo nome/tag,
Delete e Stop, stessa riga/durata, allarme NORMAL verificato tramite dumpsys e
ripristinato/cancellato, namespace e relativa sequenza invariati; vero Cancel poi
Undo e secondo Stop riaprono la domanda. Il primo tentativo2117 è FAIL: il test
inviava la seconda modifica dopo il ripristino SQL ma prima dell'aggiornamento VM.
La versione corretta attende anche la riga ripristinata nel VM, senza timeout maggiori.
Non è evidenza di un secondo comando accettato e perso: nel giornale non era presente.

Prove private random-timer-live-undo-native, context/installation/instrumentation/
proof/completion2. QA20 v85 non minificato, app SHA
ad47f37e65d2aadf9fa94dfd873ec2bcc023b176c34dcb90bb731f487cfa3e8b,
test SHA52c63bf1f5955a7c0da5c48abd409812bedfa54bd0601eebda45040416b10e52.
Hash installati verificati prima della rimozione dei soli pacchetti propri;
le tre installazioni preesistenti sono preservate. Nessun uso del Pixel o APK finale.
Restano aperte modifiche di orario Random, policy dell'inversa sulle vecchie entry
History e il resto del Goal; questa accettazione non li sostituisce.


### Random: modifica dell'orario e vecchie voci History

L'editor esistente modifica già l'inizio di una sessione ancora aperta tramite una
transazione di riga, conservando l'override Random. Quel percorso non richiede un
secondo proprietario nuovo: TimerHistoryUndo ora usa la durata Random anche nella
verifica della riga ripristinata, invece di confrontarla con la durata del tag.
DefaultSessionCore programma inoltre un allarme NORMAL per Random anche quando il
tag associato ha stile ALARM; non trasformare questo comportamento intenzionale
nella sveglia del tag. Il fallback della piattaforma in assenza del permesso per
allarmi esatti resta distinto e invariato.

Per le voci senza contesto owner, lo stato Random al momento della modifica è
ricostruito dall'ultima immagine precedente nel giornale delle preferenze. Devono
essere provati appartenenza e immagine attuali identiche, senza cambiamenti dello
stesso namespace dalla modifica in poi. Anche la rimozione dell'appartenenza o una
risposta poi ripristinata invalidano Undo. In caso di storico parziale senza prova
precedente non si inventa un'ancora al momento del click. Le normali operazioni
non Random non diventano operazioni Random per questa verifica.

Sono supportati l'orario ancora aperto (se entrambe le scadenze restano future),
le modifiche di titolo/tag/orario delle sessioni concluse e la loro cancellazione
logica, con durata e risposta intatte. Restano esclusi Stop/reopen legacy senza
ricevute degli effetti, prima assegnazione del nome in esecuzione e altre forme
prive della prova richiesta; i comandi moderni già coperti usano il loro owner.
Queste limitazioni sono una descrizione della prova disponibile, non lavori
riavviati o una falsa attestazione che le vecchie operazioni siano reversibili.
Un ulteriore cambiamento della riga/tag, anche poi ripristinato, invalida l'inversa
Random già nell'offerta. Il controllo viene ripetuto nella transazione di Undo.

PASS_LOCAL2119–2121/wrapper2122:42 repository,83 owner,22 integrazione,147 casi senza
skip. Inclusi orario Random attivo, titolo/tag/orario/Delete conclusi con answered
preservato, risposta cambiata e ripristinata, appartenenza rimossa, preferenze altrui,
modifica di riga ripristinata, scadenza passata/Stop non provato e storico incompleto.
Compile app/confini e assemblaggio QA PASS.

PASS_NATIVE2123 estende RandomTimerLiveUndoDeviceTest: vera modifica dell'orario
tramite Now, scadenza/allarme NORMAL spostati malgrado tag ALARM, vero Undo dalla
notifica in primo piano, stessa riga e scadenza/allarme originali, snapshot immutato
durante Undo e marcatori storici applicati. Include regressioni metadata/Delete/
Stop/Cancel. Non prova il ripristino di un vecchio Stop privo di ricevute.
Prove private random-clock-legacy-native context/installation/instrumentation/
proof/completion1. QA20 v85 non minificato, app SHA
6d772baaf4ca43fb2523e087a99cff45a1b0a416ed8f8146a53af2fed5852a20,
test SHAcfdc8e260dc7a84e979317ff8efaf67ca56a48146e865906e7b58f1a7c96b2ef.
Hash propri verificati prima della rimozione, tre package/path preesistenti intatti,
emulatore fermato dalla facade. Nessun Pixel, integrazione main o APK finale.


### Avvio catena: primo passo e collegamento atomici, Undo verificato

ChainsCapsuleViewModel.startChain passa ora al coordinatore transazionale esistente.
Start con chainId usa owner versione7: sceglie nome/tag dal primo passo della catena
caricata, valida i tag, inserisce la sessione, assegna activeChainRun e prenota gli
eventuali avvisi ON_START nella stessa transazione. Non pubblica una cache ottimistica
e non chiama più il salvataggio dell'intero snapshot dopo aver creato la sessione.
La riconciliazione di allarmi, UI e avvisi avviene dopo il commit, con le ricevute
esistenti; un esito incerto non viene ripetuto automaticamente.

Avviare una nuova catena mentre un'altra è collegata conserva il comportamento
precedente: il timer precedente continua e viene sostituito soltanto il collegamento.
Non aggiungere uno Stop implicito. Undo rimuove logicamente solo la nuova sessione e
ripristina l'eventuale collegamento precedente, purché la relativa sessione sia ancora
identica, aperta, non cancellata e non scaduta, senza successivi cambiamenti di riga/tag
anche poi riportati indietro. Il suo stato e la sequenza del giornale sono acquisiti
con il comando. Una definizione/associazione modificata invalida Undo anche dopo un
ripristino degli stessi valori. Se prima non esisteva un collegamento, Undo rimuove
il campo come il salvataggio ordinario; non inventa una catena o un timer precedente.

Il feedback e la voce History sono quelli dell'avvio del primo timer, con il suo
normale riferimento all'editor della sessione. Non si fabbrica un secondo CHAIN_START
indipendente: il vecchio logUserEvent del bridge era già inerte. Stop della catena
mantiene la voce e la route proprie già documentate. Undo dell'avvio non annulla
avvisi accettati, tentati/incerti o una sveglia già scaduta; gli avvisi esplicitamente
rifiutati consentono il ripristino atomico della regola riservata dal comando.

PASS_LOCAL2125:23 integrazioni e2126:11 chain-run;2128/wrapper2129:91 owner,125 casi
selezionati senza skip.2124/wrapper2127 conservano un fallimento nella preparazione
synthetic di un test: SnapshotStore.save impediva correttamente il calo chains1→0.
Il test prepara ora il riferimento mancante senza rimuovere dati tramite quel
salvataggio e le definizioni invalide tramite SQL solo nel fixture. Nessuna protezione
applicativa indebolita. Coperti creazione/collegamento, Undo con e senza precedente,
ABA di definizione/sessione precedente, avvisi rifiutati/accettati, tag/riferimenti
invalidi e rollback dopo fallimento dell'esito owner. Compile app/confini e QA build PASS.

PASS_NATIVE2130 TimerChainStartUndoDeviceTest, controller reale, prima sveglia osservata,
vero pulsante Undo, stessa ViewModel torna alla precedente associazione/sessione,
nuova sessione rimossa e sveglia cancellata, modifica indipendente appUsageMs preservata.
Prove private chain-start-owner-native context/installation/instrumentation/proof/
completion1. QA20 v85 non minificato, app SHA
4281cebf5fb5688430c481e0718f11a029ba7d573c41eb9525057a8c09fdd0af,
test SHAe86ac1e7ac66be315609bffa3e24c08cc8460b0fc41f91d6ec7b988f0a9ff2c1.
Hash verificati prima della rimozione dei soli pacchetti propri, tre package/path
preesistenti preservati; Pixel non usato. Questa prova non completa creazione/modifica/
eliminazione/ripristino delle definizioni di catena o tutti gli altri ingressi legacy.


### Definizioni delle catene: salvataggio e Undo di dominio

Create/Update/Delete/Restore e Purge/PurgeDeleted passano da ChainDefinitionTransitions
attraverso il gate del coordinatore. Definizione, eventuale scollegamento ed evento
History sono confermati nella stessa transazione. La schermata viene ricaricata dai
dati confermati; non si modifica prima la cache per poi salvare tutto il grafo.
I salvataggi identici e i riferimenti mancanti non producono scritture/eventi.
Nome/tag/link dei passi e proprietà non riconosciute della definizione sono conservati;
le proprietà non riconosciute dei passi mantenuti restano nella rispettiva posizione.
I tag nuovi/ripristinati devono ancora esistere ed essere attivi.

Delete scollega una catena attiva senza fermarne il timer. Anche Update che rimuove
il passo attualmente collegato scollega la catena, conservando il timer; non lascia
un indice fuori dalla definizione. Undo può ripristinare il collegamento solo quando
sessione, giornale della sessione, definizione e associazione sono ancora compatibili,
con sessione aperta/non cancellata e scadenza futura se presente. Non invia ON_STOP,
non avanza e non riavvia timer. Un successivo cambiamento, anche poi ripristinato,
invalida l'inversa. Gli altri campi dello snapshot restano conservati.

Il controllo usa le revisioni esistenti dei campi chains/activeChainRun: una successiva
modifica anche di un'altra definizione rende non disponibile la precedente inversa
che ripristinerebbe quel campo intero. Non sovrascrivere modifiche successive per
farla passare. Non esistono nuove code, tabelle o contatori per le catene.
Undo della creazione mantiene la nuova definizione come eliminata logicamente,
con lo stesso ID: non rimuove la sua identità e non riusa quel numero. L'allocazione
considera anche gli ID nel registro degli eventi; una rimozione definitiva successiva
non consente di associare una vecchia voce History a una futura catena diversa.
Purge e PurgeDeleted restano esplicitamente non annullabili e limitati alle definizioni
già eliminate, seguendo le conferme della UI esistente. Nessun dato utente è stato
rimosso durante queste verifiche: i casi Purge usano solo dati sintetici QA.

Gli eventi definition_created/definition_deleted mantengono prima/dopo completi;
non cambiare le regole generali di MutationEventStore per accettarli come i generici
created/deleted, che richiedono rispettivamente before/after null. I testi History
sono leggibili e non mostrano i payload. Anche Undo dell'avvio start_chain usa ora
la dicitura di avvio annullato, anziché ripresa di una sessione fermata.

PASS_LOCAL2141/wrapper2142:11 casi definizioni;2136:15 presentazione,wrapper2137 PASS.
2135 era la versione a10 casi prima della prova del salvataggio ordinario.2132:11 chain-run
e2133:23 integrazione restano regressioni del primo comando.2131/wrapper2134 FAIL
conserva6 casi prima della correzione del contratto degli eventi, senza deroghe al
registro. Il secondo comando multi-task ha eseguito anche ulteriori test feature
perché --tests era associato all'ultimo task app; esecuzione terminale PASS, nessuna
seconda esecuzione concorrente. Non sommare report vecchi come nuovi casi mirati.
2139/wrapper2140 FAIL conserva la nuova regressione che ha dimostrato il cambio
apparente di definizione dopo un normale salvataggio. La forma canonica ora rispetta
ordine dei campi e assenza di deletedAtMs nullo di SnapshotStore, conservando le chiavi
non riconosciute. La versione a11 casi prova Create/Delete/Restore seguiti da save normale.
Compile app/confini e assemblaggio app/test QA PASS.

PASS_NATIVE2144 TimerChainDefinitionUndoDeviceTest: veri comandi controller e pulsanti
Undo per nome, Delete attiva, Create e Restore; timer/sveglia identici, associazione
ripristinata, modifica indipendente appUsageMs preservata, creazione annullata mantiene
la definizione eliminata; Purge del solo nuovo elemento sintetico non offre Undo.
Prove private chain-definition-native context/installation/instrumentation/proof/
completion3. QA20 v85 non minificato, app SHA
2bab2b9c1839bd06d0c2fc39a5de880ed9dbebfe90782d841d6f698ac499cc33,
test SHA10bcbafe1b6ed206c834f6f3a7cb227f8b7726b58354401a75e6da9d8a979ecd.
Hash propri verificati prima della rimozione, tre package/path preesistenti preservati.
Pixel non usato. Restano audit degli ingressi legacy e accettazione finale integrata.

La prima prova nativa2138 precedeva la normalizzazione canonica.2143 conserva un FAIL
sull'ultima lettura della sveglia dopo Purge: il dump Android successivo riportava
la stessa scadenza, durante la riconciliazione asincrona del reload.2144 richiede anche
la sveglia con scadenza corretta in ogni attesa, senza timeout maggiori. Nessun cambio
alla logica allarmi per mascherare la prova; gli hash sopra sono quelli dell'ultima
app e del test effettivamente verificati. Emulatore fermato dalla facade.


### Audit degli ingressi legacy di avanzamento (2026-11-15)

Ricerca letterale mirata nell'intero codice Kotlin app/core/feature/contracts/benchmark:
stopSessionWithPolicies compare soltanto nella propria dichiarazione. Il suo unico
richiamo ad advanceChainOnSessionStop attraversa il ponte MainViewModel verso
ChainsCapsuleViewModel.advanceOnSessionStop; quest'ultimo ha inoltre una chiamata
esplicita nel test storico ChainRunTransitionsTest. Non sono stati individuati altri
consumer di produzione, neppure cercando i nomi senza parentesi per le stringhe.

I percorsi attuali toggle/Stop e modifica dell'orario che conclude una sessione
chiamano stopSessionAtomically, implementato dal coordinatore con SessionTransitions.Stop:
chiusura, avanzamento e regole sono già nel medesimo owner, con le prove documentate.
Non trattare quindi il solo helper legacy privo di chiamanti come un avanzamento
corrente ancora da implementare/testare su dispositivo. Nessun codice rimosso o
comportamento cambiato da questo audit. Un futuro nuovo chiamante dovrebbe usare il
confine atomico attuale, senza riattivare il vecchio write→dispatch→persist separato.
