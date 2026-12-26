# Home banking in Soldi

**Settings → Home banking** apre una schermata di Soldi. Il codice della connessione e il lavoro in background sono compilati soltanto in questa applicazione. Sono separati dalle impostazioni comuni e da eventuali altri prodotti. L’accesso bancario resta indipendente dal libro contabile, la cui migrazione è separata.

## Connessione facoltativa

La build può fissare l’URL base HTTPS versionato, senza credenziali, nella proprietà Gradle esterna `soldiMobileBase`. L’URL termina con `/api/v1`. L’applicazione espone il nome del server prima del collegamento. Non inserire mai una chiave nel codice, nelle variabili di build o nei log. Un indirizzo compilato è visibile a chi riceve l’app.

Le build pubbliche di verifica ignorano questa proprietà. Consentono la consultazione delle copie offline. Le prove usano un trasporto simulato con dati inventati e nessuna richiesta reale.

1. Collegare un servizio previsto dal distributore con una credenziale mobile dedicata in sola lettura. Il codice Android Keystore protegge il segreto sul dispositivo. La connessione riguarda solo il profilo attivo configurato. Una nuova autorizzazione sostituisce la precedente sul dispositivo.
2. Scegliere **Read all banks now** per una lettura oppure attivare **Automatic pull** e confermare. Il consenso automatico è distinto dalla connessione e inizialmente disattivato.
3. Controllare i riferimenti temporali di **Saved bank data** e gli importi per singolo conto, valuta e tipo di saldo. La data di contabilizzazione priva di orario è una data civile. Gli istanti di lettura, acquisizione, modifica, attesa e ultimo successo sono millisecondi Unix interi.
4. Disattivare il pull, disconnettere il servizio o eliminare separatamente i dati scaricati. La disconnessione rimuove la credenziale locale. La revoca sul server resta a carico del servizio. Le copie già esportate rimangono nella cartella scelta.

## Limiti

Il telefono esegue solo GET verso la copia autorizzata del servizio. Il server governa il budget condiviso e il contatto con le banche. L’app non dispone di operazioni amministrative né di disposizioni di pagamento.

- Ogni ciclo legge l’elenco, i saldi di ogni conto e tutte le pagine dei movimenti, in sequenza. I conti nuovi entrano automaticamente alla successiva lettura valida. Le richieste usano 90 giorni, al massimo 100 movimenti per pagina e includono lo storico aggiuntivo se dichiarato dal servizio.
- Il limite locale prudenziale è di quattro cicli in 24 ore, separati da almeno sei ore. Si conta un ciclo prima della prima richiesta, inclusi tentativi falliti, letture manuali e automatiche. Il vincolo sopravvive al cambio di profilo, alla riconnessione e al riavvio. Cambio di dispositivo, reinstallazione e orologio alterato richiedono comunque il limite autorevole sul server.
- WorkManager controlla localmente la disponibilità ogni 30 minuti con rete disponibile. Il sistema può rimandare l’esecuzione. Prima della scadenza, con consenso assente o con un altro profilo attivo, il controllo non fa richieste. L’orario indicato è il primo istante consentito.
- Si applica la scadenza più restrittiva fra budget, disponibilità del server e `Retry-After` in secondi o data HTTP. Un 429 interrompe l’intero ciclo. In assenza di un orario valido il dispositivo attende almeno 24 ore. Un 401 o 403 elimina la credenziale e sospende le letture.
- Una risposta parziale, obsoleta, con pagina ripetuta o con istanti di riferimento diversi non sostituisce la copia precedente. L’import atomico attiva la cronologia e il normale backup SAF. Una versione già salvata non aggiunge una seconda voce. Se il servizio restituisce improvvisamente zero conti dopo averne restituiti in precedenza, la copia utile rimane disponibile. Per rimuoverla occorre scollegarsi e confermare la cancellazione.
- `bank_reading`, `bank_account`, `bank_balance` e `bank_movement` appartengono al database privato di ciascun profilo e quindi alle copie di quel profilo. Le copie SQLite esportate senza cifratura includono dati finanziari. Consenso, credenziale e limiti restano esclusi.

## Confini attuali

La prima versione autonoma importa l’ultima lettura normalizzata completa per la consultazione offline. La riconciliazione con il libro contabile, la conversione delle copie precedenti e l’archivio integrale delle risposte originali fanno parte della migrazione del dominio. Nessun movimento manuale viene generato o alterato dal pull.

Le prove `BankingTest` e `BankDeviceTest` coprono più banche, paginazione, precisione, limiti, annullamento, cambio profilo, Keystore, SQLite e lavoro periodico. I test generano credenziali fittizie sul dispositivo di prova. Non pubblicare nei controlli immagini o dati di un dispositivo reale.
