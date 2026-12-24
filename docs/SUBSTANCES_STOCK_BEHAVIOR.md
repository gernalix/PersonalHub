# Substances: pulsanti, scorte e annullamento

## Scegli il percorso scorte o Undo

Prima leggi la [decisione vincolante sulle scorte](#decisione-funzionale-esplicita-dellutente).
Poi leggi il percorso pertinente per intero:

| Se devi… | Apri | Non confondere |
| --- | --- | --- |
| Registrare un tap con scorta insufficiente | [Dose, quantità e decremento](#significato-dei-dati-ed-esempi) | La quantità registrata resta intera; solo il decremento si ferma a zero scorta. |
| Confermare un tap dal widget | [Widget e storico](#widget-e-storico) | La conferma richiede una nuova assunzione e la sua voce in History. |
| Modificare un'assunzione | [Modifica da History](#modifica-da-history-e-coerenza-dellinventario) | Un cambio di sola data mantiene il decremento originario. |
| Annullare un tap, una macro, una modifica o una cancellazione | [Tap/macro](#history-e-avviso-immediato-annullare-un-tap-o-una-macro-registrati), [modifica](#undo-delle-modifiche-quantitàorari-precedenti-scorta-attuale), [cancellazione](#undo-delle-eliminazioni-stessa-ricevuta-effetti-effettivamente-restituiti) | Undo usa gli effetti effettivi sul saldo corrente, con il gruppo completo; non è lo stesso comando dell'editor. |
| Gestire una prescrizione senza piano giornaliero | [Frequenza e registrazione](#prescrizioni-e-pulsanti-senza-piano-giornaliero) | Assenza di piano non blocca un tap e non autorizza promemoria inventati. |

## Decisione funzionale esplicita dell'utente

Il 14 novembre 2026 l'utente ha stabilito e ribadito:

> Deve essere possibile usare un pulsante anche se la sua scorta è insufficiente:
> in quel caso la scorta resterà semplicemente zero.

Questo è il comportamento richiesto del prodotto. Una scorta a zero o inferiore alla
dose **permette la registrazione dell'assunzione**. Il consumo richiesto viene registrato
per intero; soltanto il decremento dell'inventario è limitato alla quantità disponibile.
La scorta risultante ha come minimo zero.

Un agente che interviene su pulsanti, scorte, History, modifica o Undo deve leggere
questa decisione prima di cambiare quei percorsi. Per sostituire questa regola serve
una nuova decisione esplicita dell'utente. Evitare di introdurre una richiesta di
ricaricare la scorta prima del tap o un blocco basato sulla sola disponibilità.

## Widget e storico

Il widget mostra «T added» solo dopo aver riletto l'assunzione di quel tocco
e la voce `substances.intake.created` con la stessa identità. Il controllo
avviene anche dentro la transazione. Se manca una delle due scritture, vengono
annullati anche il movimento della scorta e il decremento della prescrizione.
Una scorta che resta a zero è compatibile con un'assunzione valida.

**Manage intakes** seleziona la sostanza prima di limitare i risultati, con
50 voci per pagina. Le [prove di aggiornamento](../README.md#widget-upgrades)
controllano la stessa assunzione in questa schermata, nella History di Substances
e in quella generale, anche dopo aver riavviato il processo.

## Significato dei dati ed esempi

Dal 19 dicembre 2026 il tap rapido registra la dose abituale. **Custom dose**
apre **Dose (mg)** con quel valore modificabile per una sola assunzione.
Accetta valori positivi con virgola o punto. Annullare lascia invariati i dati.
Le sostanze storiche con un'altra unità mantengono la loro unità. Ogni conferma
registra una sola assunzione e scala una sola dose dalla prescrizione, senza
cambiare il dosaggio predefinito.

`dose` è la dose per unità del pulsante; `quantity` è il numero di unità registrate.
Il consumo richiesto è `dose × quantity`. `applied_stock_delta` conserva invece il
**decremento effettivo della scorta**, con segno negativo o zero. Questi valori hanno
scopi diversi e devono restare distinti, soprattutto per il rimborso durante Undo.

| Scorta prima | Dose | Quantità | Consumo registrato | Decremento effettivo | Scorta dopo |
|---:|---:|---:|---:|---:|---:|
| 0 | 2 | 1 | 2 | 0 | 0 |
| 0,5 | 2 | 1 | 2 | −0,5 | 0 |
| 5 | 2 | 3 | 6 | −5 | 0 |
| 5 | 2 | 1 | 2 | −2 | 3 |

L'assunzione non viene troncata alla scorta disponibile e non viene scartata.
La sola insufficienza della scorta non disabilita né nasconde il pulsante.
Restano distinti i controlli già previsti per quantità/unità valide, archiviazione,
duplicazioni, pianificazione e interazioni. Gli aggiustamenti manuali di inventario
hanno un contratto separato: questa decisione non autorizza scorte negative.

## Modifica da History e coerenza dell'inventario

Il percorso di modifica dell'assunzione usa la stessa regola di disponibilità:

1. Restituisce all'inventario soltanto il decremento effettivo della versione precedente.
2. Registra per intero la nuova dose richiesta e calcola la scorta con minimo zero.
3. Memorizza il nuovo decremento effettivo, necessario a una successiva modifica o a Undo.

L'editor, lo storico e i collegamenti usano la dose totale. Per una vecchia riga
da 2 mg × 2,5 l'editor mostra 5 mg. Se si inseriscono 10 mg, mantiene il
moltiplicatore 2,5 e salva 4 mg per unità. I dati precedenti restano leggibili.

Con 50 mg disponibili dopo un tap da 2 mg la scorta è 48 mg. Modificare la dose
a 40 mg lascia 10 mg. Aumentarla a 80 mg lascia zero, con decremento effettivo
di 50 mg. Ridurla a 4 mg porta la scorta a 46 mg e il decremento a 4 mg.
Eliminare/annullare quest'ultima assunzione ripristina 50, senza creare inventario fittizio.

Una modifica della sola data conserva il decremento originale: non deve consumare una
ricarica successiva per coprire una vecchia insufficienza. Un salvataggio senza modifiche
non crea nuove mutazioni o movimenti di scorta. I campi dell'editor mantengono la quantità
originale e i millisecondi originali quando il testo non viene cambiato; la data è mostrata
in formato leggibile. Gli altri errori effettivi restano visibili nell'editor.

## Undo ed eliminazione

Il rimborso usa `−applied_stock_delta`, non il consumo richiesto. Dopo un tap da 2 con
soli 0,5 disponibili, annullare restituisce 0,5; dopo un tap con scorta zero restituisce
zero. Si conserva così la storia di quanto è stato registrato e di quanto inventario
è stato realmente decrementato. Eventuali ricariche successive restano nell'inventario.

## Owner e prove da mantenere

- [Repository e transazioni](../feature/sostanze/src/main/java/com/gernalix/sostanze/data/SostanzeRepository.kt):
  `recordIntake`, `recordChosenDose`, `editIntakeDoseIfUnchanged`, `undoIntakes` e `deleteIntake`.
- [Motore dei pulsanti](../feature/sostanze/src/main/java/com/gernalix/sostanze/domain/SostanzeEngine.kt):
  `doseState`; disponibilità dell'azione indipendente dalla sola scorta.
- [UI e form](../feature/sostanze/src/main/java/com/gernalix/sostanze/ui/SostanzeApp.kt):
  `DoseActionButton`, `IntakeEditDialog` e [campo dose](../feature/sostanze/src/main/java/com/gernalix/sostanze/ui/IntakeDoseField.kt).
- [Test di dominio](../feature/sostanze/src/test/java/com/gernalix/sostanze/SostanzeCampaignTest.kt):
  scorta zero/insufficiente, quantità completa, modifiche ripetute, rimborso effettivo,
  ricariche successive e salvataggio senza modifiche.
- [Test Android](../app/src/androidTest/java/com/gernalix/personalhub/HistoryEntryEditorDeviceTest.kt):
  dose personalizzata, annullamento, tap rapido con scorta 0 e 0,5 ed editor da History.

Prove del checkpoint 2026-11-14: suite di dominio 10/10 PASS_LOCAL (ricevuta QA 1534).
La prima esecuzione Android 1536 conferma il tap reale in entrambi i casi di scorta.
La successiva 1543 passa 4/4 casi: pulsanti reali, editor dell'assunzione da History,
apertura ripetuta People e Luoghi con verifica dei valori. Il caso dell'assunzione
modifica una quantità da 2,5 a 20 con soli 20 disponibili: quantità 20 registrata,
decremento effettivo−20, scorta zero e millisecondi originali conservati.
Queste prove non attestano ancora il completamento degli editor di tutti gli altri tipi.

Il Pixel non è stato usato, non è stato distribuito un APK finale e non è stata eseguita
una migrazione dei dati live. Lo stato della consegna va verificato separatamente dal
contratto funzionale descritto qui.

## Annullamento atomico dei gruppi e scorta corrente

L'annullamento di più assunzioni non deve ignorare una voce mancante e dichiarare
comunque successo. Tutte le voci richieste e le rispettive sostanze devono essere
presenti; unità e valori di scorta/decremento devono permettere un rimborso valido.
La verifica precede le scritture e l'intero gruppo usa una transazione.

Il percorso protetto `undoIntakesIfUnchanged` confronta ogni assunzione con la
versione attesa e rifiuta voci modificate/eliminate, inclusi riferimenti di
prescrizione diventati mancanti o incoerenti. Non annulla una versione più recente
al posto di quella scelta dalla cronologia. Il collegamento alla History globale
resta da completare: questo checkpoint realizza il prerequisito di dominio.

Il rimborso si somma alla **scorta corrente**, senza ripristinare il vecchio saldo:
con scorta iniziale0,5, dose2, poi ricarica a10 e altra assunzione da2, annullare
la prima restituisce0,5 e porta8 a8,5; la seconda assunzione resta invariata.
Scorta zero implica rimborso zero. Un cambiamento incompatibile di unità impedisce
l'annullamento anziché sommare milligrammi a millilitri.

Una macro registra i suoi esiti riusciti nella stessa transazione e nello stesso
gruppo di cronologia. Gli esiti bloccati restano tali e non diventano assunzioni
fittizie; un errore interrompe la transazione. Il gruppo può poi essere annullato
come un'unica azione attraverso il futuro collegamento alla History.

Il ripristino della dose residua di prescrizione resta limitato alla confezione,
ma non deve abbassare un contatore che era già superiore al limite: in quel caso
lo conserva. Esempio: residuo4 e confezione3 restano4 durante Undo.

PASS_LOCAL: suite SostanzeCampaignTest1635:16/16, invocazione1636. Sei regressioni
nuove coprono membro mancante, scorta saturata con successivi ricarica/assunzione,
versione modificata, macro raggruppata, prescrizione sopra limite e cambio unità.
Compilazione del modulo PASS; nessuna prova Android o installazione nuova in questo
checkpoint. Evidenza privata: `backlog-20261114/intake-undo-junit-1.log`.

## History e avviso immediato: annullare un tap o una macro registrati

`SubstancesHistoryUndo` espone il percorso del modulo tramite il pacchetto `.hub`.
La composizione dell'app lo usa sia dalla History sia dall'avviso immediato, prima
di considerare l'eventuale vecchio percorso Git. Core/database non importa feature.

La sola presenza di un evento «assunzione creata» non basta: servono il gruppo
locale completo, le versioni originali delle assunzioni e la corrispondenza fra
decrementi effettivi, aggiustamenti di inventario e dosi residue di prescrizione.
Una modifica di stock estranea nel medesimo gruppo impedisce un Undo parziale.
La riparazione iniziale dell'identità canonica può essere registrata da un trigger
annidato prima dell'INSERT: non dedurne un ordine diverso delle intenzioni utente.
L'identità immutabile dell'evento semantico identifica la ricevuta originale.

L'operazione registra la compensazione con provenienza `hub_undo`, conserva gli
eventi originali e marca tutto il gruppo locale come compensato. La seconda
pressione non rimborsa nuovamente la scorta. Contesti preesistenti e rollback sono
conservati; payload invalidi sono rifiutati. Con dati modificati o un'associazione
canonica `hub_entity_bindings` aggiunta alla ricevuta, il percorso rifiuta Undo
anziché eliminare il target sottostante. Quest'ultimo controllo è conservativo:
anche un binding privo di membri impedisce attualmente l'annullamento.

**Copertura di questo checkpoint:** registrazione di tap/macro. Le modifiche sono
ora coperte anche dal successivo checkpoint «Undo delle modifiche»; l'annullamento
di un'eliminazione è coperto dal checkpoint successivo «Undo delle eliminazioni».
Nessuna cronologia precedente viene riscritta per creare payload mancanti.

Prove host:1637:22 (prima suite),1638:1 (disponibilità UI senza sandbox Git), poi
1640:23 (include dosi frazionarie ripetute della stessa sostanza). Invocazioni
1639/1641 PASS. Compilazione dell'app e controllo architetturale PASS.
Android1643:2/2 sul package isolato QA84/API36 e Git Data disattivato:
- pulsante reale con scorta0/0,5 e prescrizione, Undo dall'avviso: scorta iniziale
  e dosi residue ripristinate senza inventario fittizio;
- macro reale di due elementi, successiva ricarica a10, Undo dalla History:
  nessuna assunzione residua; scorte finali10 e10,5.

Il tentativo1642 resta FAIL: i test assumevano presenza immediata della macro e
assenza degli avvisi della preparazione. La correzione attende l'elemento e la
notifica riferita al tap scelto, senza indebolire le verifiche dei dati.
APK applicativo QA non minificato SHA256
`66734cdaf68f7e3cbb5b3ea0ba4d2cadc8c56650e0c0b995303ae27dc266e0f2`;
APK dei test finali `9984c64b1df17e5591b7aa844da9417927c6e4bdebe67b078a9aeb0719395a39`.
Prove private: `backlog-20261114/intake-history/context-3.json`, `native-2.log`.
Nessun uso Pixel, incremento NV o consegna finale.

## Undo delle modifiche: quantità/orari precedenti, scorta attuale

La History e l'avviso immediato ora raggiungono anche Undo di una modifica
all'assunzione. La policy richiede il gruppo completo e verificabile: versione
finale della ricevuta, valori precedenti modificati, effetti di stock e relativo
registro coerenti con quella sostanza. Una versione successiva della ricevuta
invalida la vecchia richiesta anche se poi i valori sono stati rimessi uguali.

Ripristinare la modifica mantiene la stessa identità canonica e i suoi collegamenti.
Conserva esattamente entrambi gli orari storici, anche se `timestamp_ms` e
`timestamp_utc` erano diversi. L'assunzione non viene eliminata e ricreata.
Un gruppo di modifiche viene compensato tutto insieme: un rifiuto successivo
riporta indietro anche gli elementi già elaborati, senza falsi marcatori di successo.

**Non usare il normale editor per implementare questo Undo.** Il normale editor
applica la nuova quantità richiesta alla disponibilità corrente. Undo deve invece
compensare il precedente **decremento effettivo**, conservando gli ammanchi storici.
Se il decremento non cambia, non scrivere stock né aggiungere consumi/ricariche fittizi.
Se serve consumare di nuovo una parte precedentemente restituita, il consumo si
ferma alla scorta ora disponibile; il saldo resta almeno zero e la quantità
richiesta precedente viene comunque ripristinata per intero. Il nuovo decremento
effettivo registra quanto è stato possibile riapplicare, senza inventario negativo.

Esempi vincolanti:
- Scorta0,5, dose2, quantità1: decremento−0,5. Modifica a quantità2, ancora−0,5.
  Ricarica successiva a10. Undo torna a quantità1/−0,5 e lascia stock10: non usa
  la nuova ricarica per coprire il vecchio ammanco.
- Scorta10, dose2, quantità5: decremento−10. Modifica a quantità1 restituisce8.
  Un'altra assunzione consuma quegli8. Undo torna a quantità5, stock0 e decremento
  effettivo−2; l'altra assunzione rimane invariata.

Il gruppo e la compensazione restano registrati. Valori precedenti di tipo errato,
registri che indicano un'altra sostanza o effetti estranei sono rifiutati.
Le ricostruzioni con modeste differenze di arrotondamento dello stock ammettono
soltanto quattro ULP; gli aggiustamenti del registro devono coincidere con gli
effetti registrati e la corretta sostanza.

PASS_LOCAL:1644:28, poi1646:30 dopo i due casi di dati incoerenti; invocazioni
1645/1647 PASS. Compilazione app PASS. Android1648:1/1 sul package isolato QA84/API36:
History→editor quantità2,5→20/scorta0→Salva→Undo dall'avviso, con ripristino della
ricevuta originale (millisecondi inclusi) e stock15. La stessa prova conserva
le verifiche precedenti dell'editor; i test host coprono gli ulteriori casi sopra.
APK QA non minificato SHA256
`48ba737897adc4b9197c394ea9a056bf5648403e6e70f0635fc281a868e2491b`;
APK test `6200affe8e466bf0a47db9497d3e57f7696ddc2616126f325204945b3bf5fdd7`.
Evidenze private: `backlog-20261114/intake-edit-undo/context-1.json`, `native-1.log`.
Nessun uso Pixel, NV bump, APK finale o migrazione. Undo delle eliminazioni è
ora descritto nel checkpoint successivo; gli altri domini restano nel Goal.

## Undo delle eliminazioni: stessa ricevuta, effetti effettivamente restituiti

«Elimina» e «Annulla ultimo tocco» sono operazioni distinte. La cancellazione
esplicita usa provenienza `intake_delete` e registro «delete intake»; un Undo
usa `hub_undo` e non offre annullamenti ricorsivi. Il comando locale di Undo
mostra un riscontro di successo/rifiuto senza aggiungere un altro pulsante Undo.
Anche il resolver core rifiuta compensazioni prima del vecchio fallback Git.

Undo della cancellazione ricrea la **stessa** assunzione: ID locale, identità
canonica, chiave del tap, due timestamp, dose, unità, quantità e riferimenti alla
prescrizione. L'identità tombstonata torna attiva attraverso i trigger canonici
esistenti; associazioni e collegamenti alla stessa identità restano intatti.
Non scegliere una nuova identità per evitare un conflitto. Se la ricevuta è stata
ricreata, la chiave del tap è stata riutilizzata o i dati richiesti sono cambiati
in modo incompatibile, rifiutare tutto il gruppo anziché sostituire dati nuovi.

Il consumo riapplicato è il **decremento effettivo storico**, limitato alla scorta
corrente. Non usare una nuova ricarica per coprire una vecchia insufficienza:
una ricevuta con dose2 e decremento effettivo−0,5, dopo eliminazione e ricarica
a10, viene ripristinata consumando0,5 (saldo9,5), non2. Se altri consumi hanno
lasciato scorta0, la quantità storica viene ripristinata per intero ma il nuovo
decremento effettivo è0. Le altre assunzioni restano invariate.

La prescrizione perde soltanto le dosi che la cancellazione aveva effettivamente
restituito, conservando modifiche successive. Se era già sopra il limite della
confezione e la cancellazione non aveva aumentato il contatore, Undo non lo
diminuisce arbitrariamente. Prescrizione/sostanza mancanti o incompatibili,
contatori fuori intervallo e gruppi incoerenti non producono ripristini parziali.

La policy legge e verifica il gruppo locale completo, chiavi e snapshot, bilancio
dello stock, registro e variazioni della prescrizione; conserva la compensazione
e marca il gruppo originale come compensato. I vecchi eventi che non distinguono
una cancellazione da un vecchio Undo **non vengono reinterpretati automaticamente**.
Restano nella cronologia e nelle copie; la provenienza mancante non è inventata.

Presentazione: modifica/eliminazione di un'assunzione restano l'azione principale
del gruppo sopra gli aggiornamenti derivati a stock e prescrizione. Titolo e
collegamento della History devono indicare l'assunzione. Un evento relativo a
un'assunzione tuttora eliminata non apre il form della prescrizione al suo posto.

PASS_LOCAL: dominio1649:38, presentazione1651:6, registro1656:11; invocazioni
1650/1652/1657 PASS. Il test di compensazione1654/1655 falliva per un fixture
privo di before/after obbligatori; corretto il fixture, il controllo include anche
il caso positivo Git ordinario e rifiuta le tre sorgenti di compensazione.
Compilazione app e controllo architetturale PASS.
Android1653:1 e finale1658:1 PASS (due APK runtime distinti, medesimo test):
pulsante reale→gestione assunzioni→cancellazione confermata→Undo dall'avviso,
con ripristino della ricevuta originale, stock0 e prescrizione2.
APK QA84 finale di questo checkpoint, non minificato, SHA256
`b04ffec384b00af198e171fde6a7a4888798cf29d197765196cdae9464057004`;
APK test `9d95358f5fe8dcbd5553faffe35e069e7c6da8da001e9f0ddd304d2af925c2ad`.
Prove private: `backlog-20261114/intake-delete-undo/context-2.json`, `native-2.log`.
Nessun uso Pixel, NV bump, APK finale distribuito o migrazione dei dati live.
La copertura degli altri domini, i backup e la chiusura finale restano aperti.


## Prescrizioni e pulsanti senza piano giornaliero

Una prescrizione settimanale non determina automaticamente giorni/orari esatti.
Con frequenza giornaliera zero il pulsante deve restare registrabile, non essere
classificato come già assunto (`0/0`); non si generano promemoria giornalieri
fittizi. I controlli su interazioni, unità e duplicati restano attivi.

Il form usa assunzioni complete per confezione e mg per assunzione; un tap
consuma un'unità residua della prescrizione. La scelta giorno/settimana è esplicita.
Una prescrizione giornaliera corrente creata o corretta può inizializzare un
piano mancante, senza alterare identità, stock o una pianificazione già impostata
(inclusi PRN e orari espliciti). Non viene inventato un piano settimanale.

La Home passa all'editor l'entità Room originale, con nome e ID canonici,
anziché ricostruirla dal piano di visualizzazione. Il controllo di concorrenza
rimane invariato e continua a rifiutare snapshot realmente obsoleti.

Regressioni mirate: `SostanzeCampaignTest` (piano assente, ripristino dal piano
giornaliero, conservazione stock/identità/PRN e registrazione sintetica) e
`PrescriptionDialogsTest` (scelta periodo, apertura editor da Home).

PASS_LOCAL Fedora: `SostanzeCampaignTest` 50/50 (QA 3578),
`PrescriptionDialogsTest` 4/4 (QA 3579), invocazione 3580 exit 0, nessuno skip.
Prove host con fixture sintetiche; build finale e collaudo dispositivo distinti.
