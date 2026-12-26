# Dati, backup e ripristino

## Proprietà dei dati

Ogni identificativo Android ha il proprio spazio privato. Ogni profilo ha un solo database SQLite con identità dell’app, identificativo del profilo, nome, generazione, impostazioni portabili ed eventi locali. Il catalogo in `noBackupFilesDir/local-data` sceglie la generazione di file attiva. Le chiavi di consenso restano nel catalogo privato.

| Ambito | Esempi | Cosa accade al ripristino |
| --- | --- | --- |
| Profilo | Database, cronologia e tabelle di dominio registrate | Si recuperano i dati della copia selezionata |
| Installazione | Permesso SAF, configurazione dei backup, destinatario pubblico, monitoraggio, consensi, ricevute | Restano sul dispositivo che li ha configurati. Un profilo sostituito richiede un nuovo consenso |
| Dati temporanei | Chiave segreta di recupero, file privati di preparazione | La chiave viene utilizzata in memoria. I file sono rimossi a fine operazione e all’avvio successivo |
| Cartella scelta | Copie complete pubblicate e file esportati manualmente | I file possono sopravvivere alla disinstallazione. Il provider può sincronizzarli online |

Usare un solo `BackupEngine` per processo. L’applicazione lo inizializza anche se il primo accesso proviene da un worker. Per un prodotto concreto implementare `ProductSchema` con versione positiva, DDL riproducibile e controllo delle invarianti. La versione installata deve corrispondere a quella del file, senza modifiche implicite dei dati importati. Prima di cambiare versione, predisporre una conversione verificata su copia e una prova di ritorno alla versione precedente.

## Timestamp

Tutti gli istanti sono millisecondi dall’epoch Unix UTC del 1º gennaio 1970. Usare `EpochMillis.now()` oppure `EpochMillis.from(instant)`, memorizzare un `Long`, una colonna `INTEGER` con suffisso `_ms` oppure un numero intero JSON con suffisso `Ms`. Le preferenze di dispositivo usano `putLong`. Nel manifesto la chiave è `createdAtMs`, nella cronologia SQLite è `recorded_at_ms`. Il fuso orario viene applicato solo nella presentazione.

Alla creazione dello schema la libreria controlla i nomi e i tipi delle colonne e genera vincoli per inserimenti e aggiornamenti. L’importazione verifica sia lo schema sia i valori reali. Questo evita di rileggere tutte le righe ad ogni modifica. Il controllo dei tipi distingue testo, frazioni e interi. Per distinguere un intero in secondi da uno in millisecondi serve il contratto del dato.

Un convertitore deve conoscere l’unità dichiarata dall’origine. Usare `fromSeconds` soltanto per istanti dichiarati in secondi. Evitare conversioni fondate sul numero di cifre, scritture ISO testuali e arrotondamenti in virgola mobile. Un timestamp precedente all’epoch può essere negativo. Una data di nascita priva di orario, le 08:00 di un promemoria quotidiano o una durata non identificano un istante. L’effettiva esecuzione del promemoria conserva comunque i millisecondi Unix.

## Scritture e revisioni

Leggere con `ProfileStore.read` e usare `change` per le scritture. Passare sempre il profilo atteso. Passare anche la revisione letta all’apertura dell’editor se un’operazione potrebbe sovrascrivere una modifica concorrente. Eseguire il lavoro su un thread di I/O e chiudere ogni cursore nel blocco. Evitare handle persistenti, transazioni annidate o scritture da un secondo processo.

La transazione aggiorna la generazione e la cronologia insieme ai dati. Il completamento segnala la modifica al pianificatore. L’assenza di accesso alla cartella lascia i dati disponibili sul dispositivo. I file di un profilo non vengono copiati durante una scrittura. Il proprietario chiude il database e usa il journal SQLite in modalità DELETE. Un file esterno incompleto, corrotto, con schema estraneo o identità incompatibile viene rifiutato.

## Documenti e foto

Per allegare un file usare `ProfileDocuments.add` nel blocco di scrittura del record proprietario. Il chiamante passa un flusso di byte, un nome visibile e il tipo MIME. Il profilo conserva l’originale in segmenti da 128 KiB e ne registra l’impronta. Un ripristino su un altro dispositivo non richiede l’URI del provider di origine. Ogni file entra nel limite del backup insieme agli altri dati.

Per estrarre un allegato usare `ProfileDocuments.extract` durante una lettura, indicando una directory temporanea privata. Il chiamante riceve il file solo dopo averne verificato lunghezza e impronta ed elimina la copia temporanea dopo l’uso. I documenti reali devono essere acquisiti esplicitamente dal prodotto durante la conversione. Un URI preesistente non trasferisce il contenuto.

## Copie automatiche

1. In **Database & backup** salvare un destinatario pubblico ibrido age, conservando separatamente la chiave segreta di recupero. Non incollare la chiave segreta nel campo pubblico. La cifratura è attiva inizialmente. Un destinatario mancante blocca la pubblicazione. Soltanto una conferma esplicita abilita l’esportazione in chiaro.
2. Scegliere una cartella tramite il selettore Android. Ogni installazione richiede il proprio permesso di lettura e scrittura persistente. È preferibile una cartella distinta per prodotto. Evitare di selezionare la destinazione reale nei test.
3. WorkManager accorpa le richieste successive alle modifiche e riesamina periodicamente lo stato. L’intervallo minimo automatico varia da 15 minuti a un giorno in funzione della dimensione dell’ultima copia. Android può differire il lavoro. **Back up now** forza una copia manuale.
4. Si prepara un archivio privato di tutti i profili correnti, con un limite complessivo di 4 GiB prima della compressione e 128 profili. Ogni database ha un nome derivato da UUID e una voce nel manifesto con dimensione e SHA-256. Il manifesto dichiara formato, app e profilo attivo. I dati non registrati nel database richiedono un adattatore prima del passaggio reale.
5. Il provider deve accettare scrittura, rilettura e rinomina. La libreria verifica lunghezza e impronta prima e dopo la rinomina. La ricevuta viene associata alla revisione **catturata**. Se una scrittura arriva dopo la copia, una nuova esportazione resta in attesa.
6. La conservazione protegge le ultime due versioni e l’ultima per ciascun destinatario o modalità in chiaro. Quando possibile aggiunge versioni orarie delle ultime 24 ore e giornaliere degli ultimi 30 giorni entro un budget indicativo di 512 MiB. Le copie indispensabili possono superarlo. La pulizia agisce esclusivamente sulle ricevute locali della cartella e controlla proprietario, nome e impronta prima di cancellare.

Il file `.bundle.age` è un archivio cifrato. Il file `.bundle.zip` è leggibile da chiunque vi abbia accesso. L’impronta confronta i byte ma non autentica un archivio in chiaro. Accettare soltanto backup di origine fidata. Un singolo database SQLite è esportabile separatamente con conferma esplicita. Contiene anche la cronologia del profilo.

Le scritture usano `PRAGMA secure_delete=ON` per sovrascrivere in SQLite il contenuto delle righe eliminate o aggiornate. Le prove controllano l’assenza di un allegato eliminato nella successiva esportazione del profilo. Le copie di recupero precedenti, i backup già pubblicati e le copie esterne possono ancora contenere i dati originari. Questa impostazione non garantisce la cancellazione fisica dalla memoria del telefono.

## Recupero

- **Restore all profiles** prepara e verifica tutti i file in uno spazio privato. Solo dopo l’esito positivo sostituisce il catalogo con una scrittura atomica.
- **Import history** unisce gli eventi della stessa app e dello stesso profilo. Le copie identiche non producono ulteriori eventi. Un identificativo riusato con valori diversi annulla l’operazione.
- **Import as inactive** richiede un database del prodotto con nome e identificativo liberi.
- **Replace active database** richiede lo stesso profilo e sostituisce quel solo database.
- **Profiles → Undo last replacement** rimonta l’insieme precedente. Un’ulteriore eliminazione o sostituzione aggiorna il punto di recupero. Fare una copia verificata prima di una sequenza di interventi.

Il test QA usa un identificativo con suffisso `.qa` distinto dal prodotto. La separazione vale anche per le copie. I dati di una versione di prova non vanno importati nel prodotto reale.

## Servizi facoltativi

Uptime Kuma è disattivato inizialmente. Una configurazione esplicita accetta un endpoint HTTPS di tipo push senza query, frammento o credenziali nell’autorità. Il monitoraggio usa una ricevuta recente verificata e invia un messaggio di successo privo di file, nomi, profili e chiavi. Disconnettere la cartella disattiva il monitoraggio.

Un servizio facoltativo di prodotto deve offrire un flusso completo e utilizzabile in autonomia. Un adattatore presente rende visibile il consenso. Il consenso di un profilo non autorizza il clone o una copia ripristinata. Ogni worker deve verificare il consenso corrente prima di avviare operazioni. Nessun adattatore di dominio è attivo nelle app di sole impostazioni.
