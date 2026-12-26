# People

## Dati di competenza

Il profilo contiene contatti, campi personalizzati, iniziative, etichette, ricerche salvate e foto. Salvare numeri e codici come testo quando gli zeri iniziali contano.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`contacts`, `contact_fields`, `contact_custom_field_definitions`, `contact_events`, `contact_initiatives`, `contact_messaging_links`, `saved_searches`, `saved_search_tags`, `tags`, `contact_tags`, `people_photos`.

## Isolamento

Conservare indirizzi e contatti locali. Gli abbinamenti a identità esterne e la navigazione fra prodotti vanno esclusi anche dalle ricerche salvate. Per le foto conservare i byte originali e verificare eventuali copie mancanti prima del passaggio.

## Prova di accettazione con dati sintetici

Creare due omonimi, aggiungere un recapito con zero iniziale e un campo locale con foto, quindi ripristinare in una nuova installazione. Verificare ricerca, associazioni interne e impronte delle foto senza accesso alla rubrica di sistema.
