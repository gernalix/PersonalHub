# App Android indipendenti

Questo progetto Gradle offre le impostazioni complete a più app installabili separatamente. Le app attuali si aprono sulle impostazioni. Alcuni prodotti aggiungono una schermata specifica alla pagina delle impostazioni. La migrazione completa delle funzioni di dominio e la conversione dei dati personali sono passaggi successivi. Nomi, identificativi e versioni sono provvisori.

Ogni directory in `apps/` contiene l’identità del prodotto, il simbolo dell’icona e una scheda in `docs/dati.md`. Il progetto include automaticamente i prodotti presenti. È possibile estrarre l’intera raccolta oppure un prodotto con le sole librerie comuni. Per gli aggiornamenti mantenere un unico albero dei sorgenti e generare le esportazioni dallo stesso commit.

| Componente | Responsabilità |
| --- | --- |
| `app-template` | Manifest, risorse Android comuni e prova del selettore di cartella sulle vere applicazioni di test |
| `:storage` | SQLite privato, profili, transazioni, revisioni, cronologia e ripristino reversibile |
| `:backup` | Accesso SAF, WorkManager, cifratura, verifica, conservazione, monitoraggio e recupero |
| `:settings-ui` | Schermate, guida, conferme, privacy, scorciatoie, diagnostica e consensi |
| `:personal` | Estensione della sola variante personale per un eventuale adattatore Data Bridge |
| `:qa` | Applicazione di prova con dati sintetici, esclusa da ogni prodotto |

Le impostazioni hanno lo stesso codice e valori separati. Ciascuna app funziona senza altre installazioni. Ogni telefono richiede i propri permessi e conserva i propri dati. Nessun servizio centrale avvia le app.

## Guida rapida

1. Aprire **Profiles** per creare o copiare un profilo, rinominarlo o cambiare il database attivo.
2. Seguire **Data setup guide** per configurare il destinatario pubblico e la cartella. Attendere la conferma di lettura dell’archivio.
3. Consultare **Local history** per controllare una modifica o cercare un evento. Prima di importare, leggere le differenze fra le [modalità di recupero](docs/storage.md).
4. Usare **Diagnostics** per identificare la revisione comune quando si segnala un problema. Per correggere un errore, partire dalla [guida al debugging](docs/debugging.md).

## Compilazione e distribuzioni

Il progetto esportato include il Gradle Wrapper, i sorgenti kage fissati a una revisione e le licenze in `third_party/kage`. Richiede JDK 21, SDK Android 37.1 e build tools 36.0.0. Android 10 è la versione minima supportata. L’interfaccia usa le risorse inglesi.

Per le verifiche usare GitHub Actions su un repository pubblico e un runner standard ospitato. `ci/build.sh` compila gli APK di prova e i bundle Play senza firma. `ci/emulator.sh` verifica il comportamento su un emulatore Android 15 appena creato. Non contengono credenziali, procedure di firma o di pubblicazione.

Le varianti `personal` e `play` dello stesso prodotto condividono l’identificativo di installazione. Per passare da una all’altra preservando i dati è necessaria una strategia di firma compatibile. Le build di debug usano un identificativo distinto con suffisso `.qa`. Un aggiornamento della libreria richiede di ricompilare e distribuire ogni prodotto interessato.
