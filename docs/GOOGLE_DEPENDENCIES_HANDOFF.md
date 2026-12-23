# PersonalHub e Google: Luoghi, percorsi bici e import Gmail

Riferimento iniziale `035bfd12` (v110). La mappa descrive le dipendenze del
codice. Per lo stato di Cloud Billing e del dispositivo servono verifiche separate.

## Luoghi: risultati salvati e ricerca remota

- People cerca nei Luoghi salvati sul dispositivo. Esplora calcola le
  corrispondenze locali separatamente: con coordinate valide restano
  selezionabili anche se la ricerca Google non risponde.
- La registrazione dei geofence e gli eventi delle visite usano un percorso
  diverso dalla ricerca degli indirizzi.

### Ricerca locale e servizi facoltativi del 14 dicembre 2026

L’editor Luoghi ed Esplora cercano prima nel [catalogo di Copenaghen](../core/location/ADDRESSES.md).
Indirizzi e attività locali includono le coordinate. La visualizzazione della
mappa tramite OsmAnd resta indipendente. I due aggiornamenti del catalogo
hanno un unico consenso, disattivato di default, e usano fonti pubbliche.

Per le ricerche senza risultati locali si può abilitare separatamente Google
Places SDK for Android (New). Se Google è disattivato, manca la chiave, la
richiesta fallisce o supera 2,5 secondi, `AddressAutocompleteRepository`
può usare il geocoder Android, se presente.
Una risposta valida di Google, anche senza risultati, chiude la ricerca.
Una richiesta annullata non avvia un secondo tentativo.

Il servizio del dispositivo può usare la rete. Riceve il testo digitato e
un’area di ricerca fissa intorno a Copenaghen. La qualità sui prefissi e
la disponibilità dipendono dal dispositivo. La selezione di un risultato
Android riusa indirizzo e coordinate già ricevuti. Non occorre una chiamata
Place Details. I test di attivazione di Google richiedono ancora la chiave
Places e risultati provenienti da Google.

Per diagnosticare un nuovo rifiuto, verificare prima il collegamento del
progetto in Cloud Billing, lo stato dell’account e gli errori in **API e servizi**
per **Places API (New)**. Un errore generico dell’app non identifica la causa.
Non copiare chiavi, indirizzi personali o dati di pagamento nei log.

## Luoghi: costo di Place Details e Autocomplete

`GooglePlacesLocationProvider` richiede `FORMATTED_ADDRESS`, `LOCATION` e
`DISPLAY_NAME` usando lo stesso token di Autocomplete. L'adattatore di
Luoghi restituisce solo indirizzo e coordinate; il nome entra comunque nel
fallback quando manca l'indirizzo formattato. Il nome è un campo Pro:
[per le sessioni concluse così](https://developers.google.com/maps/documentation/places/android-sdk/session-pricing)
la chiamata finale ricade nel livello Enterprise + Atmosphere.

Possibile modifica, non implementata: mantenere indirizzo e coordinate, e
usare il testo primario del suggerimento se manca l'indirizzo. Provare
risposta completa, indirizzo mancante, coordinate mancanti e selezione locale
con errore remoto. La chiusura Essentials rende conteggiabili fino alle prime
12 ricerche della sessione, mentre una sessione abbandonata è già conteggiata
a richiesta. Per stimare il saldo, confrontare i due livelli Details e
Autocomplete Requests nel progetto Cloud effettivo, senza invocare API
a pagamento per la diagnosi. Non presumere risparmi o addebiti reali dal codice.

## Luoghi: distanza in bici con Google Routes indisponibile

Le statistiche riusano il percorso in cache se le coordinate corrispondono.
Per segmenti nuovi, se Routes non è disponibile, possono usare la cache del
verso opposto o la distanza in linea d'aria. Controllare il metodo del
risultato prima di confrontare le distanze. Verificare separatamente progetto
e SKU Routes: il costo di Places non dimostra lo stato di Routes.

## Gmail: distinguere import deterministico e agenti esterni

L'import documentato in [Gmail Reconciliation](GMAIL_RECONCILIATION.md)
separa acquisizione e parser deterministici dal passaggio AI manuale.
[Google Gmail](https://developers.google.com/workspace/gmail/release-notes)
distingue le integrazioni REST non agentiche dalla regola MCP/CLI per agenti
esterni. Identificare il client installato e il percorso effettivo prima di
pianificare una migrazione. Questa nota non attesta che il job sia sano.
