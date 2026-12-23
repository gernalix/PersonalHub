# MASTER GOAL — PersonalHub Universal SQLite Explorer

**Specifica e piano originali, non un task da rilanciare.** Per architettura
installata, avvio e manutenzione usa [README](README.md#scegli-la-verifica);
per copertura e limiti usa [ACCEPTANCE](ACCEPTANCE.md). Datasette era un
candidato, non un prerequisito. Il modello, le deleghe e le istruzioni Git
delle milestone sono storici e non prevalgono sui protocolli correnti.

Per cambiare un comportamento vai a [ricerca](#a-ricerca-universale),
[relazioni](#b-relazioni-e-navigazione-ipertestuale),
[media](#decisione-sui-media) o [integrità](#7-integrità-privacy-e-sicurezza).
L'Explorer non migra né altera il database originale.

## 0. Missione

Progetta, implementa, testa e consegna **PH Explorer**, un sistema universale per esplorare, cercare, visualizzare e analizzare l'intero database SQLite esportato tramite SAF da PersonalHub.

L'obiettivo è trasformare il database in una **memoria personale ipertestuale, interattiva e completamente navigabile**, anziché costringere l'utente a consultare singolarmente tabelle SQL.

L'esperienza dovrebbe combinare le caratteristiche migliori di:

- Wikipedia: pagine dei record con collegamenti bidirezionali.
- Google Photos: galleria universale delle immagini.
- Google Maps: luoghi e visite rappresentati geograficamente.
- Un database browser: tabelle, query, filtri, foreign key e schema.
- Un motore di ricerca: ricerca globale e risultati direttamente navigabili.
- Un sistema di analisi dati: grafici, statistiche, timeline e visualizzazioni interattive.

**Requisito fondamentale: UNA SOLA DASHBOARD.**

L'utente non deve aprire Datasette, SQLite GUI Analyzer e altre applicazioni per utilizzare le diverse funzionalità.

I programmi open source possono essere utilizzati internamente come librerie, motori o sorgenti di codice, ma l'interfaccia finale deve essere unica e coerente.

PH Explorer dovrà essere utilizzabile:

1. Su Fedora, tramite browser.
2. Sul Pixel, tramite browser, quando sarà configurato un accesso remoto sicuro.
3. Senza AI, API commerciali obbligatorie, pubblicità o abbonamenti.

**Questo è un incarico di implementazione effettiva, non soltanto di progettazione.**

Procedi attraverso milestone incrementali, con verifiche e checkpoint Git durevoli. Non fermarti dopo aver prodotto un piano.

---

## 1. Preflight e regole del progetto

Prima di modificare file o avviare processi:

1. Verifica la revisione remota corrente di `gernalix/MegaVault`, `refs/heads/master`.
2. Leggi la sezione "Protocol resolution" di `ai/META_INFRASTRUCTURE.md`.
3. Consulta soltanto le sezioni pertinenti di `ai/MEGAVAULT_PROTOCOL.md` e `ai/personalhubdoc.md`.
4. Verifica il repository remoto corrente `gernalix/PersonalHub`.
5. Leggi `AGENTS.md` e soltanto le sezioni pertinenti di `docs/AGENT_WORKFLOWS.md`.
6. Consulta `.codex/CODE_MAP.tsv` per localizzare i componenti, senza scansioni indiscriminate.
7. Leggi `docs/PROJECT_MEMORY.md`, `docs/DATABASE_RELATIONS.json`, `docs/DATABASE_RELATIONS.md` e `docs/CANONICAL_IDENTITIES.md` per le parti utili al progetto.
8. Individua l'ultimo database PH esportato tramite SAF e disponibile su Fedora. Verifica integrità, versione dello schema e completezza prima di utilizzarlo.
9. Controlla i tool, i servizi e gli eventuali lavori già esistenti per evitare duplicazioni e conflitti.

Usa i documenti correnti come fonte normativa, non le vecchie chat o memorie.

Rispetta il single-writer, le protezioni dei repository, le procedure di backup e lo stato dei lavori concorrenti.

Non utilizzare GitHub Actions. Test, build e integrazione devono avvenire su Fedora.

Non creare nuovi Pn, Batch, C2/C3, orchestratori o scheduler paralleli.

### Confine del lavoro

PH Explorer è un progetto complementare a PersonalHub Android.

Non modificare l'APK, lo schema live Android o le procedure di installazione se non strettamente necessario e autorizzato dal requisito.

Valuta se utilizzare un repository esistente oppure un repository indipendente, applicando la politica corrente di MegaVault: non creare automaticamente repository remoti duplicati.

---

## 2. Delega autonoma e ottimizzazione dei modelli

**Agente principale: GPT-6.2 Astra, ragionamento High.**

Sei responsabile dell'intero master goal e sei autorizzato a delegare autonomamente sottocompiti ai subagenti nativi di Codex.

Per ciascuna attività decidi autonomamente:

- Se svolgerla direttamente o delegarla.
- Quale modello GPT assegnare al subagente.
- Quale livello di ragionamento assegnare.
- Se un'attività può procedere indipendentemente dalle altre.
- Quando verificare e integrare il risultato.

Ottimizza il rapporto fra qualità, tempo e quota consumata.

### Politica di selezione

Usa modelli e ragionamenti meno costosi quando il lavoro è semplice e ben delimitato.

Esempi orientativi:

| Tipo di lavoro | Configurazione indicativa |
|---|---|
| Architettura complessa e decisioni strutturali | Astra High o Extra High |
| Implementazione difficile e debugging | Astra High |
| Componenti semplici e ben specificati | Sol Medium |
| Ricerche brevi, controlli meccanici e documentazione | Sol Low o Medium |
| Test complessi e verifica dell'integrazione | Astra Medium o High |

Questa tabella **non è una configurazione rigida**: scegli il modello e il ragionamento appropriati al singolo sottocompito.

### Requisiti verificabili

Nel test `PH_DESKTOP_ROUTING_PROBE_20261119` è stato confermato che ChatGPT Desktop può creare subagenti con configurazioni differenti, applicate effettivamente:

- Agente principale: `gpt-6.2-astra` / `high`.
- Subagente semplice: `gpt-6.2-sol` / `low`.
- Subagente complesso: `gpt-6.2-astra` / `high`.

Utilizza i parametri nativi `model` e `reasoning_effort` nella creazione dei subagenti.

Non limitarti a descrivere la configurazione desiderata nel prompt del subagente.

Non dichiarare applicato un modello se l'effettivo utilizzo non è verificabile.

**L'utente non deve selezionare manualmente modelli o livelli per ciascuna attività.**

La delega deve avvenire per tua iniziativa, quando conveniente. Non è necessario delegare sempre.

Mantieni un solo writer per ciascun repository, database o componente condiviso. Usa worktree isolati quando il parallelismo è realmente utile e sicuro.

I subagenti devono restituire risultati verificabili; la responsabilità finale di integrazione e consegna rimane dell'agente principale.

Non introdurre nuovi sistemi di orchestrazione per realizzare questa politica.

---

## 3. Architettura desiderata

Valuta prioritariamente gli strumenti open source già disponibili.

### 3.1 Datasette

Candidato principale come infrastruttura web della dashboard.

Sfrutta, quando possibile:

- Navigazione SQLite.
- Pagine dei record.
- Filtri e query.
- Plugin.
- Template personalizzati.
- Relazioni e backlink.
- Integrazione con visualizzazioni web.

### 3.2 SQLite GUI Analyzer

Repository upstream:

https://github.com/akhil-dara/sqlite-gui-analyzer

Esamina le componenti effettivamente riutilizzabili per:

- Ricerca globale.
- Analisi dei BLOB.
- Navigazione delle relazioni.
- Timeline.
- Query builder.
- Visualizzazione dello schema.
- Analisi forense.

Evita di incorporare l'intera interfaccia Tkinter nella dashboard web.

Riutilizza invece motori Python, algoritmi e componenti separabili.

Non creare un fork pesantemente modificato se le funzionalità necessarie possono essere integrate attraverso moduli esterni.

### 3.3 PH Semantic Adapter

Realizza un componente Python condiviso che interpreti correttamente la semantica del database PH.

Deve gestire:

- Schema e tipi delle colonne.
- Identità canoniche.
- Foreign key dichiarate.
- Relazioni logiche non dichiarate.
- Riferimenti tipizzati.
- Riferimenti contenuti in JSON.
- Backlink.
- Timestamp e formati dei valori.
- Nomi leggibili delle entità.
- Record eliminati o mancanti.
- Collegamenti persistenti fra esportazioni.

Utilizza `DATABASE_RELATIONS.json` come sorgente del catalogo, senza duplicare manualmente le relazioni.

Mantieni le regole di interpretazione separate dal codice dei visualizzatori.

### 3.4 Altre librerie

Valuta Leaflet o MapLibre per le mappe, librerie Python per immagini e deduplicazione, librerie per grafici e componenti open source per la visualizzazione dei grafi.

Cerca prima soluzioni esistenti.

Preferisci librerie mature, ben mantenute, con licenza compatibile e interfacce documentate.

Non introdurre dipendenze quando una soluzione già presente è sufficiente.

### 3.5 Interfaccia unica

PH Explorer deve offrire una sola interfaccia con:

- Ricerca globale sempre accessibile.
- Navigazione tabelle e record.
- Galleria immagini.
- Mappe Places.
- Timeline.
- Relazioni e grafi.
- Statistiche e grafici.
- Schema explorer.
- Query builder.
- Analisi tecnica e forense, quando integrabile.

Le diverse sezioni devono condividere link, filtri, identità dei record e navigazione.

**L'utente deve percepire un solo programma, non un insieme di applicazioni scollegate.**

---

## 4. Funzionalità obbligatorie

### A. Ricerca universale

**1. Ricerca globale**

Cerca una stringa in tutte le tabelle e colonne pertinenti dell'intero database, senza richiedere di conoscere preventivamente il modulo o la tabella.

**2. Salto preciso al record originale**

Cliccando su un risultato:

- Apri automaticamente la tabella d'origine.
- Scorri fino alla riga corrispondente.
- Porta la cella trovata in primo piano.
- Evidenzia visivamente la cella.
- Mantieni un collegamento per tornare ai risultati.

Questo comportamento deve funzionare anche con tabelle grandi, filtrate o ordinate.

**3. Ricerca avanzata**

Supporta condizioni combinabili con AND, OR e NOT e filtri per modulo, tabella, colonna, valore, data, tipo e altri criteri.

**4. Ricerca fuzzy**

Supporta refusi, accenti, varianti testuali e corrispondenze approssimative, distinguendole dalle corrispondenze esatte.

**5. Trova questo valore ovunque**

Dal menu contestuale di una cella, cerca quel valore nell'intero DB.

Distingui relazioni attendibili dalle semplici coincidenze.

**6. Ricerche salvate**

Permetti di salvare query e filtri come viste virtuali riutilizzabili, aggiornate automaticamente quando viene caricato un nuovo snapshot.

### B. Relazioni e navigazione ipertestuale

**7. Foreign key cliccabili**

Le celle che rappresentano FK devono essere cliccabili.

Quando possibile, mostra un nome leggibile anziché un ID tecnico.

**8. Backlink automatici**

Ogni record deve mostrare tutti i record che lo referenziano, attraverso relazioni dirette dichiarate e relazioni semantiche attendibili.

**9. Pagina enciclopedica del record**

Crea una pagina dedicata a ogni record, comprendente proprietà, collegamenti, immagini, cronologia e riferimenti in entrata.

**10. Grafo interattivo**

Visualizza record e relazioni come nodi e collegamenti, con espansione progressiva, zoom e navigazione.

**11. Percorsi fra record**

Dato un record A e un record B, trova eventuali percorsi di collegamento verificabili.

Mostra attraverso quali tabelle e relazioni passa il collegamento.

**12. Link persistenti**

Permetti di copiare un collegamento a qualsiasi record e utilizzarlo anche in Workflowy.

Privilegia le identità canoniche persistenti. Non basarti soltanto sul `rowid`, che può cambiare tra esportazioni.

I link devono gestire anche record eliminati, alias e identità non più risolvibili.

### C. Navigazione temporale

**13. Timeline universale**

Raccogli su una cronologia unica gli eventi di tutti i moduli PH, distinguendoli per provenienza.

**14. Pagina del giorno**

Selezionando una data, mostra tutti gli eventi e record pertinenti a quella giornata, ordinati temporalmente e raggruppabili per modulo.

**15. Timeline parallele**

Mostra timeline sincronizzate per confrontare, per esempio, Timer, WordPulse, Places, Soldi e Sostanze.

**16. Calendario heatmap**

Visualizza un calendario annuale con intensità proporzionale a una metrica selezionabile: eventi, parole, ore, visite, spese ecc.

**17. Macchina del tempo**

Confronta due snapshot del database per individuare record aggiunti, modificati e scomparsi.

Usa identità stabili e dichiara quando la comparazione non è attendibile.

**18. Cronologia del record**

Mostra le modifiche storiche di un record, con valori precedenti e successivi, timestamp e provenienza, nei limiti dei dati effettivamente disponibili.

Non confondere la cronologia delle modifiche con il recupero forense di versioni precedenti.

### D. Immagini e occupazione del database

**19. Galleria universale**

Mostra tutte le immagini incorporate nel DB, indipendentemente dalla tabella o dal modulo di origine.

Ogni immagine deve rimandare al record che la contiene o la possiede.

**20. Galleria contestuale**

Filtra le immagini per modulo, record, luogo, data, persona e altre relazioni disponibili.

**21. Deduplicazione**

Individua immagini binariamente identiche e visivamente simili, distinguendo chiaramente i due casi.

**22. Contabilità dei media**

Mostra:

- Dimensione di ogni immagine in KB/MB.
- Numero e dimensione totale per tabella.
- Numero e dimensione totale per modulo.
- Totale delle immagini del database.
- Percentuali sul totale dei media.
- Percentuali sulla dimensione complessiva del DB.

**23. Mappa dello spazio occupato**

Crea una treemap interattiva che mostri il contributo di tabelle, indici, BLOB e altre strutture alla dimensione complessiva del DB.

Distingui spazio fisico SQLite e dimensione logica dei contenuti, senza sommare categorie che si sovrappongono.

**24. Ispettore intelligente delle celle**

Presenta automaticamente valori tecnici in forma comprensibile:

- Timestamp come date leggibili.
- Importi monetari nel formato corretto.
- JSON espandibili.
- Immagini visualizzabili.
- BLOB riconosciuti.
- Durate con unità appropriate.

Conserva sempre la possibilità di vedere il valore SQLite originale.

### Decisione sui media

**Tutte le immagini di PH dovranno essere contenute direttamente nel database SQLite.**

Nell'architettura finale non devono essere necessari riferimenti a immagini esterne.

La migrazione delle immagini nel DB è però un'attività distinta e fuori scope.

Non modificarla durante questo incarico.

L'Explorer deve funzionare correttamente sugli snapshot disponibili, indicare chiaramente eventuali immagini non presenti e diventare automaticamente completo quando la migrazione sarà stata realizzata.

Nessun supporto a video o audio è richiesto.

### E. Esplorazione avanzata

**25. Mappa geografica dei Places**

Mostra i luoghi PH su una mappa interattiva con marker cliccabili.

**26. Atlante dello schema**

Visualizza tabelle, colonne, PK, FK, backlink, tipi, descrizioni e collegamenti come una struttura navigabile.

**27. Query builder visuale**

Permetti di costruire query e JOIN senza scrivere SQL, mostrando anche la query generata.

Le JOIN automatiche devono basarsi su relazioni attendibili.

**28. Grafici e tabelle pivot**

Permetti di creare grafici, aggregazioni, raggruppamenti e tabelle pivot selezionando dati e colonne.

**29. Analisi delle anomalie**

Individua FK orfane, relazioni inconsistenti, timestamp anomali, duplicati e altre anomalie verificabili.

**30. Esplorazione casuale**

Aggiungi una modalità che permetta di scoprire casualmente record, luoghi, vecchi eventi e collegamenti interessanti, sempre con accesso ai dati originali.

---

## 5. Places Map — Specifiche dettagliate

Questa è una delle sezioni principali di PH Explorer.

### Visualizzazione

Mostra ogni Place dotato di coordinate valide su una mappa.

Ogni luogo deve avere un marker cliccabile.

Il click apre una scheda con nome, categoria, numero di visite, ultima visita e altri metadati disponibili.

Dalla scheda deve essere possibile aprire:

- La pagina del luogo.
- La riga originale della tabella Places.
- Tutte le visite collegate.
- Eventuali transazioni o altri record collegati.

### Dimensione proporzionale alle visite

**Più un luogo è stato visitato, più grande deve apparire il relativo marker.**

Preferisci cerchi proporzionali, con dimensionamento visivo configurabile.

Per esempio, una scala basata su `sqrt(numero_visite)` può rendere l'area dei cerchi proporzionale alla frequenza evitando dimensioni eccessive.

Gestisci separatamente luoghi con zero visite, luoghi mai visitati e luoghi con dati incompleti.

### Funzioni aggiuntive

- Filtri temporali.
- Dimensioni dei marker aggiornate quando cambia il periodo.
- Colori per categoria.
- Ricerca e centratura su un luogo.
- Cluster automatici.
- Heatmap.
- Elenco dei luoghi più frequentati.
- Confronto di frequenze fra periodi diversi.
- Eventuali percorsi e animazioni cronologiche, soltanto quando i dati disponibili li supportano.

Usa librerie cartografiche open source.

Non imporre servizi commerciali, account esterni o API a pagamento.

Rispetta le condizioni dei provider di map tiles e valuta il supporto a mappe locali quando utile.

---

## 6. Esperienza utente

La dashboard deve essere realmente utilizzabile, non una semplice dimostrazione tecnica.

Requisiti:

- Interfaccia responsive per Fedora e Pixel.
- Tema chiaro e scuro.
- Ricerca accessibile da ogni sezione.
- Navigazione coerente fra tabelle, record, grafi, immagini e mappe.
- Breadcrumb e pulsante Indietro.
- Collegamenti copiabili.
- Filtri chiari e ripristinabili.
- Operazioni lunghe eseguite senza bloccare l'interfaccia.
- Paginazione o virtualizzazione quando necessarie.
- Indicatori espliciti per risultati parziali o dati mancanti.
- Nomi e formati leggibili, evitando ID tecnici quando non necessari.

Non implementare sistemi grafici complessi se una libreria esistente soddisfa già il requisito.

---

## 7. Integrità, privacy e sicurezza

PH Explorer deve essere **read-only rispetto ai database originali di PH**.

Non deve:

- Modificare dati originali.
- Eseguire migrazioni automatiche.
- Correggere record.
- Eliminare tabelle, righe o viste.
- Applicare VACUUM.
- Cambiare vincoli SQLite.
- Alterare file SAF originali.

Eventuali cache, indici di ricerca, annotazioni e impostazioni devono essere conservati separatamente.

Usa snapshot SQLite coerenti, verifica l'integrità e conserva l'ultima copia valida.

Ogni vista deve identificare chiaramente lo snapshot utilizzato.

L'aggiornamento dello snapshot deve essere atomico e non deve distruggere la navigazione in corso.

L'accesso web deve restare locale su Fedora per default.

Non esporre la dashboard pubblicamente senza autenticazione e protezioni adeguate.

L'accesso dal Pixel fuori casa deve funzionare soltanto quando esiste una configurazione sicura. Non aprire indiscriminatamente porte su Internet.

Nessun caricamento di dati personali su servizi AI o infrastrutture di terze parti.

Non includere dati personali, segreti o contenuti del DB nei log di sviluppo.

---

## 8. Aggiornamenti e manutenzione tramite FEU

PH Explorer deve essere mantenibile nel tempo.

Riutilizza il sistema FEU già installato su Fedora.

Per ogni componente open source integrato:

1. Registra sorgente upstream, versione e licenza.
2. Tieni traccia degli aggiornamenti importanti e delle correzioni di sicurezza.
3. Valuta la compatibilità con gli altri componenti.
4. Esegui test di regressione prima dell'aggiornamento.
5. Conserva una strategia di rollback.
6. Evita di aggiornare indiscriminatamente tutte le dipendenze solo perché disponibili.

Le personalizzazioni devono sopravvivere agli aggiornamenti upstream senza richiedere continuamente merge manuali complessi.

Preferisci quindi plugin e adattatori separati anziché modifiche invasive agli upstream.

Non creare un secondo sistema di aggiornamento o scheduler quando FEU può già soddisfare l'esigenza.

L'aggiornamento di PH Explorer non deve richiedere una nuova versione dell'APK PersonalHub.

---

## 9. Piano di implementazione

Procedi per milestone, iniziando dall'esame delle soluzioni già esistenti.

### Milestone 1 — Fondamenta

- Verifica dei repository e dei protocolli.
- Valutazione concreta di Datasette, SQLite GUI Analyzer e altre librerie.
- Scelta dell'architettura.
- PH Semantic Adapter.
- Caricamento sicuro degli snapshot.
- Prima dashboard unificata.
- Test iniziali.

### Milestone 2 — MVP utilizzabile

- Ricerca globale.
- Salto alla riga e cella evidenziata.
- FK e backlink.
- Pagine dei record.
- Galleria immagini incorporate.
- Contabilità delle immagini.
- Mappa Places con marker proporzionali alle visite.

A questo punto deve esistere un prodotto già concretamente utile su Fedora.

### Milestone 3 — Esplorazione avanzata

- Timeline universale.
- Pagine giornaliere.
- Grafi dei record.
- Query builder.
- Atlante dello schema.
- Grafici e pivot.
- Treemap dello spazio.
- Filtri e ricerche salvate.

### Milestone 4 — Funzionalità complete

- Ricerca fuzzy.
- Confronto fra snapshot.
- Cronologia dei record.
- Percorsi fra entità.
- Analisi delle anomalie.
- Deduplicazione delle immagini.
- Modalità esplorazione casuale.
- Funzioni avanzate della mappa.
- Tutte le funzionalità residue della checklist.

### Milestone 5 — Consolidamento e consegna

- Test funzionali e di regressione.
- Test di navigazione su snapshot realistici.
- Verifica delle prestazioni.
- Controlli di sicurezza.
- Verifica dei link persistenti.
- Controlli sugli aggiornamenti upstream.
- Integrazione FEU.
- Documentazione.
- Consegna del sistema completo.

Le milestone sono confini di verifica, non nuovi task manager o orchestratori.

Non sono obbligatori commit per ogni singola microattività: usa checkpoint Git durevoli quando c'è lavoro coerente e verificato da preservare.

---

## 10. Gestione del lavoro lungo

Questo master goal è troppo ampio per dipendere esclusivamente dalla memoria della conversazione.

Usa Git come stato canonico ricostruibile.

Mantieni nel repository:

- Obiettivo e requisiti.
- Checklist delle 30 funzionalità.
- Stato di ciascuna milestone.
- Decisioni architetturali verificate.
- Componenti upstream scelti.
- Test eseguiti e risultati.
- Funzionalità completate.
- Problemi residui.
- Prossima azione precisa.

Un checkpoint durevole richiede commit e push verificati.

Non usare stash, commit soltanto locali, vecchie chat o registri paralleli come unica memoria dello stato.

Prima di scrivere verifica che nessun altro agente sia responsabile degli stessi file o componenti.

Delega attività indipendenti quando vantaggioso, ma non permettere modifiche concorrenti e incompatibili alla medesima area.

Non duplicare build, test o processi già in corso.

Non usare GitHub Actions né creare PR come coda di lavoro.

Se incontri un blocco reale, documentalo con precisione e continua con le parti indipendenti e sicure.

Non interrompere il master goal per chiedere conferma su decisioni tecniche reversibili e ordinarie.

Non avviare operazioni distruttive, esposizioni pubbliche o modifiche ai dati personali senza le autorizzazioni necessarie.

---

## 11. Criteri di accettazione

Il master goal è completo soltanto quando:

1. Esiste una sola dashboard operativa.
2. La ricerca globale individua i dati e permette il salto preciso al record originale.
3. Le relazioni dichiarate e quelle semantiche documentate sono navigabili bidirezionalmente.
4. Le identità persistenti funzionano quando supportate dai dati.
5. Ogni record ha una pagina consultabile e collegabile.
6. Le immagini incorporate sono esplorabili universalmente.
7. La contabilità dei media e dello spazio è corretta e verificata.
8. La mappa Places mostra marker proporzionali alle visite, cliccabili e collegati ai record originali.
9. Le funzionalità temporali, grafiche e analitiche concordate funzionano.
10. Tutte le 30 funzionalità sono implementate e testate oppure i limiti residui sono esplicitamente documentati, senza falsi PASS.
11. Nessun database originale viene modificato.
12. I test sulle prestazioni sono eseguiti con dati realistici.
13. La dashboard è utilizzabile su Fedora.
14. L'accesso dal Pixel è verificato quando è disponibile una configurazione sicura, oppure dichiarato come residuo separato.
15. Gli strumenti upstream possono essere aggiornati senza perdere le personalizzazioni.
16. FEU gestisce correttamente gli aggiornamenti previsti.
17. Codice, documentazione, test e stato Git corrispondono alla consegna effettiva.

I test su dati fittizi non sostituiscono automaticamente quelli su uno snapshot reale.

Non dichiarare PASS sulla sola base del codice scritto.

Distingui codice completato, test PASS_LOCAL, commit, push, installazione o avvio operativo e consegna.

---

## 12. Comportamento iniziale e output

**Non limitarti a riscrivere questo documento o produrre una roadmap.**

Inizia con un preflight mirato.

Poi fornisci un resoconto sintetico contenente:

- Architettura scelta.
- Strumenti upstream effettivamente riutilizzabili.
- Funzionalità già esistenti e funzionalità realmente da implementare.
- Stima aggiornata dopo l'ispezione del codice.
- Prima milestone da eseguire.

Avvia quindi l'implementazione concreta.

Usa autonomamente i subagenti con modelli e ragionamenti appropriati, senza chiedere all'utente di gestire le deleghe.

Evita aggiornamenti narrativi inutilmente frequenti. Comunica risultati sostanziali, decisioni che cambiano l'architettura, verifiche importanti e blocchi reali.

Quando una milestone è verificata, preserva il risultato con commit e push.

Alla conclusione consegna:

- Dashboard funzionante.
- Modalità di avvio.
- Posizione del codice.
- Stato delle 30 funzionalità.
- Risultati dei test.
- Stato dell'integrazione FEU.
- Eventuali limiti residui, senza dichiarazioni di completamento non dimostrate.

## Principio guida

**Massimo riuso dell'open source, minimo codice personalizzato, una sola interfaccia, dati SQLite originali intatti, navigazione completa e nessuna dipendenza obbligatoria dall'AI.**

L'agente principale deve occuparsi autonomamente di architettura, delega, implementazione, integrazione, verifiche e consegna, preservando continuamente lo stato del progetto tramite Git.