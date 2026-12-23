# Memoria PersonalHub

Il codice di PersonalHub è pubblico. Le verifiche GitHub Actions usano runner
ospitati e fixture sintetiche. Non pubblicare dati personali, log di dispositivi
reali, segreti, indirizzi di servizi privati o APK di distribuzione personale.

Per ogni login o credenziale, anche se deleghi, segui [1Password in MegaVault](https://github.com/gernalix/MegaVault/blob/master/ai/MEGAVAULT_PROTOCOL.md#ingresso-operativo-per-ogni-login).

## Lingua di PersonalHub

L’inglese è l’unica lingua dell’app. La regola vale per ogni testo fornito da PersonalHub, nelle risorse, nel codice e nei suoi contenuti integrati. Conservare i dati dell’utente, gli identificatori stabili e la compatibilità con gli input esistenti.

## Data Bridge dal rilascio 104

Il [Data Bridge](DATA_BRIDGE.md) usa un client Fedora autorizzato nel profilo
attivo. PersonalHub esegue le scritture tramite i proprietari dei dati e
riusa History, Undo e SAF. Il bridge parte disabilitato. Il consenso
permanente del client e l’autorizzazione della singola modifica rimangono
due decisioni dell’utente. Le funzioni manuali restano disponibili.

## Architettura dei dati — piano definitivo e ritiro del trasporto

La decisione del 14 novembre 2026
sostituisce Git Data con cronologia locale e backup completi cifrabili tramite lo
switch sempre modificabile. SQLite operativo resta in chiaro; DriveSync è il
trasporto previsto, senza nuove API Google nell'APK. Git resta per il codice.

Nel ramo di completamento è stato rimosso il servizio Git dei dati, insieme a client
HTTP, configurazione/token UI, revision restore, confronti remoti e proposte/PR dati.
I due vecchi nomi Worker restano come terminazioni compatibili senza rete/retry,
protetti dalla minificazione: non sono un servizio da riattivare o cancellare alla cieca.
L'avvio richiede la cancellazione dei due job prima del recupero del DB, anche senza aprire una Activity.
Controlli locali, provenienza, Undo e registri storici restano; le vecchie code di
eventi contengono payload da preservare, non cache da svuotare.

Il controllo di avvio vale anche per i receiver di ripristino Luoghi/Sostanze e Timer: un database incompatibile deve restare intatto, senza tentare Room. Il timbro di una verifica precedente non sostituisce il controllo dello schema reale. Prove native e limiti sono documentati in BACKUP_PROTECTION.md.

Questa è una modifica del codice, non una migrazione già avvenuta sul Pixel. Non
eliminare repository/copie originali o credenziali prima della verifica prevista.
Stato, prove e residui: BACKUP_PROTECTION.md e
WORK_RESUMPTION_20261114.md.

## Campi input e password manager Android

PersonalHub esclude dal completamento automatico Android i campi ordinari,
compresi quelli mascherati. L'unica eccezione è la chiave privata richiesta
per il ripristino di un backup cifrato o per l'importazione della cronologia
cifrata. La relativa finestra espone al provider Android quel campo come
password esistente. La scelta dei suggerimenti disponibili resta al provider.

I dialoghi Compose hanno una finestra separata e passano da `HubInputDialog`
o `HubInputAlertDialog`. L'Activity continua a escludere i suoi campi anche
quando è aperto il dialogo della chiave. In quel caso il provider può aprire
la propria schermata per sbloccarsi. Il dialogo cancella la sessione Autofill
e azzera il campo quando si chiude o si conferma l'operazione. Mantieni la
mascheratura, la digitazione normale e i suggerimenti indirizzi di Luoghi.

Il campo di acquisizione di WordPulse usa il tipo tastiera password visibile
per sopprimere i suggerimenti della tastiera durante la digitazione. La
scelta è intenzionale. Il campo dichiara separatamente che non accetta
Autofill. Il filtro contestuale usa `HubInputAlertDialog` affinché anche la
sua casella di ricerca erediti l'esclusione nella finestra separata.

## Metadati causali dello snapshot

Il registro hub_snapshot_field_revisions conserva revisioni locali dei campi e va
preservato nei backup/profili. Non cancellarlo come cache e non ricostruire una
vecchia autorizzazione Undo soltanto dall’uguaglianza del valore corrente. Un tracker
riparato dopo possibili scritture non osservate invalida i token precedenti. Questo
prerequisito non equivale al completamento delle transizioni Timer. Contratto e
prove: HISTORY_EDITOR_BEHAVIOR.md.

I writer runtime dello snapshot devono conservare la revisione della lettura e
verificarla nella transazione SQL, includendo l'identità del database caricato.
Su conflitto il ViewModel ricarica i dati reali: ripristinare la vecchia cache
resusciterebbe modifiche annullate o catene già cambiate. La ricevuta deve derivare
dal proprio commit, non da una rilettura successiva. Nessuna ricevuta anticipata
da transazioni annidate. Questa protezione è un prerequisito, non la prova che
Undo di avvio/arresto/catene sia completo. Vedi HISTORY_EDITOR_BEHAVIOR.md.

Stop di una catena lascia attivo il Timer corrente e il suo allarme: interrompe
soltanto la sequenza. L'Undo di chain-stop ripristina quel collegamento soltanto
quando la relativa revisione, le definizioni e la sessione non sono cambiate.
Non trasformarlo in un arresto della sessione né sostituirlo con un'inversa SQL
generica. Esito e collegamento devono essere confermati nella stessa transazione;
la UI viene aggiornata dopo il commit. Prove e limiti in HISTORY_EDITOR_BEHAVIOR.md.

Le voci History delle catene aprono l'editor ordinario della definizione corrente,
non il vecchio payload storico. Cancel non salva la bozza. Il riferimento locale
passa dall'API del proprietario TimerChainHistoryRoute, senza inventare un'identità
canonica globale; il prompt attende il gate di caricamento reale. Contratto e prove
in HISTORY_EDITOR_BEHAVIOR.md.

## Repository pubblico e verifiche — 23 dicembre 2026

Il repository `gernalix/PersonalHub` pubblica il codice con una nuova
cronologia. Le vecchie PR, le prove personali, le esecuzioni precedenti e
gli APK restano privati. La decisione del 23 dicembre supera il precedente
vincolo di visibilità privata e autorizza GitHub Actions per questo progetto.

Usa Git per l’integrazione serializzata. Mantieni separati i risultati di
Fedora, Cloud e GitHub Actions. Per ogni workflow verifica lo SHA e l’esito
dei job. Il codice pubblico non deve contenere dati di produzione o credenziali.
Per le prove del dispositivo e la consegna valgono i controlli dedicati.
Non unire, importare o pubblicare ref dallo storico privato.

## Scelta del target Android — 10 dicembre 2026

La decisione del 18 novembre 2026 che riservava tutti i collaudi al Pixel è superata. Per il QA ordinario, l’[ordine operativo](AGENT_WORKFLOWS.md#device-choice-and-targeting) parte da Codex Cloud per le prove host, prosegue con l’emulatore interno o un target cloud autorizzato e usa Fedora come ripiego. La preferenza richiede prove di operatività per lo scenario. Il Pixel personale serve per le verifiche che lo richiedono e per l’installazione finale con il coordinamento previsto. L’APK definitivo segue i controlli di NV, firma e immutabilità già in uso.

## Timer attivo — prima denominazione, tag e conclusione silenziosa

Nome/tag del Timer ordinario sono ora un comando atomico con la relativa prenotazione
ON_START, emessa solo alla prima identificazione della sessione senza nome/tag.
Rinominare o cambiare tag dopo quella prima volta non ripete ON_START. Undo ripristina
la stessa sessione e la sua scadenza quando gli effetti lo consentono. Una scadenza
con notifica richiesta resta non annullabile; NONE è invece una conclusione nota come
silenziosa e può ripristinare il timer originario ancora valido. Non trasformare
NONE in invio incerto, né confondere un prompt accettato con un effetto annullabile.
Giornale, ricevute esplicite, controlli causali e riconciliazione nativa restano
obbligatori. Un rollback annidato non deve produrre una ricevuta di commit riuscito;
programmazione/cancellazione delle sveglie sono serializzate contro token orfani.
Contratto, prove PASS_LOCAL e prova emulatore2051 in HISTORY_EDITOR_BEHAVIOR.md.
Creazione retrodatata già scaduta, Random Timer e cancellazione attiva non sono
certificati da questa modifica; nessuna consegna finale Pixel è implicita.

La successiva verifica dedicata ha risolto anche la creazione ordinaria retrodatata
già scaduta: riga conclusa all'ora prevista prima del callback/Ready, regole valutate
all'ora del comando. Il nuovo Start versione3 dichiara la scadenza e gli effetti;
NONE permette di annullare la creazione con tombstone, senza riaprirla. Notifiche
richieste restano non annullabili. Vecchi Start versione1 ancora supportati.
Prove118 casi locali e nativa2062 nel contratto History; Random Timer/cancellazione
attiva e consegna finale Pixel restano fuori da questa accettazione.

La cancellazione attiva del Timer ordinario ha ora un proprietario versione4 e
Undo di dominio: riga/tag/identità conservati, sveglia cancellata dopo commit,
catena corrente scollegata senza avanzare né inviare ON_STOP. Undo ripristina lo
stesso timer e la catena soltanto se righe, revisioni, definizioni e scadenza restano
compatibili. Il vecchio Undo di Quick Start basato su Delete è stato sostituito
dal feedback condiviso con ricevute degli effetti. Contratto e126 casi locali più
prova nativa2078 in HISTORY_EDITOR_BEHAVIOR.md. Random Timer e restante Goal non
sono completati da questa accettazione.

Random Timer conserva ora la durata casuale nelle modifiche di nome/tag/orario e
nella conclusione automatica, invece di ricalcolarla dai tag o perderla. Un run
riconosciuto senza durata valida rifiuta la modifica. Questa correzione non completa
creazione/risposta/Undo Random: la protezione temporanea dell'inversa ordinaria non
deve diventare la soluzione finale. Contratto,123 prove locali e lavoro restante in
HISTORY_EDITOR_BEHAVIOR.md e WORK_RESUMPTION_20261114.md.

StartRandom versione5 salva atomicamente timer e durata/stato iniziale. Undo della
creazione usa il giornale locale esistente di hub_preferences, ripristina i run
precedenti e cancella la nuova riga logicamente, senza riusarne l'identità. Niente
nuovi trigger/contatori per Random: la cattura del namespace esisteva già. Cambiamenti
successivi allo stesso namespace, anche riportati indietro, invalidano Undo. Prova
nativa2111 e145 casi locali nel contratto History. Le altre policy Random restano
aperte, incluso Cancel del risultato: il vecchio callback che segna answered anche
su Cancel non è una decisione utente da preservare; serve annullamento senza scritture.

Cancel del risultato Random ora scarta la bozza e rinvia la domanda soltanto nella
schermata corrente, senza answered o mutazioni del suo giornale. La domanda torna
vuota ricreando la schermata; solo OK dopo il risultato conferma la gestione.
Prova nativa2112 nel contratto History. Non reintrodurre markAnswered su Cancel
per evitare che una domanda non confermata torni disponibile.


Random owner versione6 copre ora nome/tag, cancellazione attiva e Stop con Undo
specifico e prova causale del namespace già journaled, senza nuove scritture per
acquisirne la proprietà. Non sostituire la durata Random con quella del tag.
Cancel rinvia il risultato preciso: dopo Undo dello Stop e nuova conclusione la
domanda deve tornare.140 casi locali e prova nativa2118 nel contratto History;
il tentativo2117 fallito è conservato e spiegato. Restano orario/vecchia History
Random e il Goal complessivo, inclusa consegna finale Pixel, ancora aperti.


Undo dell'orario Random attivo e delle vecchie modifiche/Delete conclusi usa ora
l'override Random e la prova storica del namespace, conservando answered. Nessuna
ancora inventata al momento dell'annullamento: cambiamenti successivi (anche poi
ripristinati), appartenenza rimossa o prova precedente mancante impediscono Undo.
La modifica dell'orario conserva lo stile NORMAL Random anche con tag ALARM.
147 casi locali e prova nativa2123 nel contratto History. Vecchi Stop/reopen senza
ricevute non sono dichiarati reversibili; il Goal complessivo resta aperto.


Avvio catena ora usa owner Timer versione7: primo passo, activeChainRun e riserva
ON_START nella stessa transazione, con runtime successivo al commit. Una nuova
catena sostituisce il collegamento senza fermare il timer precedente, come prima.
Undo ripristina il precedente soltanto se sessione/definizione/associazione e relativi
journal restano compatibili; avvisi accettati/incerti impediscono l'inversa. Voce e
feedback sono dell'avvio del primo timer.125 casi locali e prova nativa2130 nel
contratto History. Definizioni delle catene e Goal complessivo restano aperti.


Le definizioni delle catene usano ora ChainDefinitionTransitions per Create/Update/
Delete/Restore/Purge: commit unico e reload, senza cache ottimistica. Delete o rimozione
del passo corrente scollegano senza Stop del timer. Undo usa revisioni chains/run e,
se ricollega, immagine e giornale del timer ancora valido. Modifiche successive, anche
ripristinate, impediscono Undo. La creazione annullata lascia una definizione eliminata;
gli ID storici non vengono riusati dopo Purge. Purge resta non annullabile e limitato
alle definizioni già eliminate. Contratto e prove2141/2136/2144 in HISTORY_EDITOR_BEHAVIOR.
Nessun dato utente cancellato: native QA soltanto su installazione sintetica propria.

Le definizioni modificate seguono il formato canonico di SnapshotStore (ordine dei
campi, deletedAtMs assente se nullo): un normale salvataggio successivo non deve
invalidare Undo senza un vero cambiamento. Regressione dedicata nella suite a11 casi.


## Principio di prodotto trasversale — Spedizioni V1, 24 novembre 2026

Decisione esplicita dell’utente: PersonalHub non deve obbligare ad acquistare AI,
utilizzare API di inferenza o utilizzare un chatbot per accedere a qualsiasi modulo.
Ogni funzione essenziale deve rimanere eseguibile anche manualmente, compresi
inserimento e modifica dei dati. AI e automazioni sono potenziamenti opzionali,
mai prerequisiti o esclusività funzionali. I loro risultati restano verificabili
e correggibili dall’utente.

Spedizioni applica il principio con CRUD manuale, parser deterministici e Parser
Packs JSON dichiarativi importabili. Il chatbot può aiutare a generarli, ma
nessun chatbot è richiesto; vedi `docs/SHIPMENTS_V1.md`.


## Motore Alert unificato — 24 novembre 2026

Decisione esplicita: Alert e promemoria devono condividere un solo motore
operativo in `:core:alerts` (`HubAlertEngine`), con coordinamento unico
all'avvio, cambio profilo, reboot e cambio orario tramite `app/AlertRuntime`.
La Home Avvisi deve mostrare Timer, Places, Soldi, Spedizioni e Sostanze;
i moduli producono solo la regola specifica e verificano il proprio stato
prima della consegna. Vietati nuovi scheduler generici indipendenti.
Compatibilità: Timer conserva le identità esatte/AlarmClock/Undo nel suo
adapter; Places resta event-driven e mantiene il cooldown. Dettagli e
responsabilità in `docs/ALERTS.md`. Consegna Android verificata soltanto
sull'AVD isolato, non sull'installazione personale.


## Catalogo locale, raggi e scelta della visita del 14 dicembre 2026

Places → Public permette di cercare i luoghi dell’area di Copenaghen. I
[dati pubblici](../core/location/ADDRESSES.md) includono punti, contorni
quando disponibili e indirizzi. L’apertura della mappa resta affidata a OsmAnd.
La ricerca prova prima i dati locali. I due consensi per aggiornare il catalogo
e usare Google Places sono indipendenti e disattivati all’origine.

Le regole dei tag si applicano a tutti i luoghi salvati. Il raggio deriva
dall’estensione rilevata oppure dalla tipologia. I vecchi valori mancanti o
pari al precedente default di 75 m possono essere adattati. Le nuove scelte
manuali, anche a 75 m, prevalgono. Per i contorni disponibili il rilevamento
verifica la posizione rispetto al bordo tenendo conto della precisione.

Nella versione privata il riconoscimento dei luoghi pubblici richiede i
permessi e le visite automatiche. Condivide il limite Android con i luoghi
personali. Una sosta attendibile e univoca può creare il luogo e la visita.
Quando serve conferma, la notifica apre l’elenco completo dei candidati.
Scegliere un luogo o confermare “Save and check in”
registra la visita all’ora della rilevazione. “None of these” la rifiuta.
Aggiungere un luogo direttamente dal catalogo resta indipendente dalle visite.

## Ingressi manuali e affidabilità del geofence

Decisione del 15 dicembre 2026. Ogni check-in manuale salvato conta come
un mancato rilevamento, anche se retrodatato o effettuato prima della
permanenza prevista. L’origine si legge per singolo evento. Un check-out
automatico successivo non cancella il mancato ingresso. Le conferme di
proposte del geofence, le importazioni e le origini sconosciute restano
distinte. Gli arrivi automatici tardivi richiedono un confronto degli orari.
Questa classificazione diagnostica lascia invariato il conteggio delle
visite per scegliere fra luoghi sovrapposti.

## Scelta automatica fra luoghi sovrapposti

Decisione del 14 dicembre 2026. Con le visite automatiche attive, se più
luoghi sono compatibili con la posizione, PersonalHub usa quello con il
maggior numero di check-in passati. Conta ogni check-in salvato nel profilo,
anche se importato, confermato da una notifica o privo di coordinate.
Una parità al primo posto o l’assenza di visite richiede una scelta.
Restano validi i controlli di permanenza, precisione, esclusione e Annulla.
I totali per luogo sono persistenti e aggiornati nella transazione della
visita. La modalità di conferma esplicita resta disponibile.

## Geofence di Luoghi attivo per impostazione predefinita

La versione privata attiva il rilevamento per i luoghi salvati, anche dopo un
import dalla cronologia. Il controllo generale, i permessi Android e le scelte
individuali continuano a determinare la registrazione effettiva. Un luogo
archiviato o senza coordinate valide resta fuori dalla registrazione. Il
ripristino completa le configurazioni mancanti e riattiva i vecchi valori
disabilitati privi di un opt-out dimostrabile. Da questa modifica il salvataggio
di una disattivazione individuale registra `USER_OPT_OUT` insieme alla
configurazione nella stessa transazione. Il backup e il ripristino conservano
il marcatore nel registro geofence esistente.

Play Services offre al massimo 100 zone simultanee. Oltre il limite, PH assegna
uno slot a un perimetro di aggiornamento e fino a 99 ai luoghi, dando precedenza
alla visita aperta e poi alla distanza dal bordo del luogo. L'uscita dal
perimetro aggiorna la selezione con la posizione dell'evento. Senza una
posizione iniziale, il lavoro di ripristino ritenta con backoff e le
impostazioni mostrano la copertura parziale. Un'area con più luoghi vicini
degli slot disponibili può lasciare temporaneamente luoghi fuori dalla
selezione. Il rinnovo usa eventi di Play Services e un fix su richiesta per
l'ancoraggio iniziale.

## Places, ricerche Maps e rinnovo di zona

L'azione di import Places accetta anche Google Takeout **My Activity → Maps** in
JSON. Crea un luogo con geofence logicamente attivo quando la ricerca indica un
pin nelle coordinate del link. Il centro della mappa, il contesto della ricerca
(`locationInfos`) e il solo nome non identificano un punto da monitorare.
L'import mantiene backup e deduplicazione e non genera eventi di visita. I
record Timeline con visite continuano a seguire il percorso precedente.

Oltre 100 luoghi eleggibili, 99 slot sono per i luoghi e uno per il macro-geofence.
Il raggio obiettivo è 1 km. Si accorcia fino a 200 m in prossimità delle zone
escluse, con 300–600 m di anticipo in base all'incertezza del fix. Uno scarto
di 100 m favorisce l'assegnazione già in uso quando le distanze sono simili. La
visita aperta precede comunque la classifica. Solo i geofence aggiunti,
rimossi o modificati sono aggiornati in Play Services.

All'EXIT del macro si applica il fix più recente disponibile. All'avvio, dopo
modifiche del catalogo o se il fix di uscita è obsoleto, si usa prima la cache e
poi una singola richiesta in modalità bilanciata con timeout. In assenza di una
posizione utile, WorkManager riprova con backoff da due minuti. In aree molto
dense e durante spostamenti più rapidi della consegna dei segnali Android, un
luogo può restare fuori dagli slot fino al prossimo rinnovo. La UI mostra il
conteggio del monitoraggio. Le prove AVD verificano eventi e registrazioni,
senza misurare il consumo del dispositivo fisico.

- [Google My Activity: formato di esportazione](https://developers.google.com/data-portability/schema-reference/my_activity)
- [Android: geofence ampi e rinnovo dei geofence locali](https://developer.android.com/develop/sensors-and-location/location/battery/scenarios#long_running_background_location_updates_tied_to_geographical_areas)
