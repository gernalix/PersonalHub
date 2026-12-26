# Shipments

## Dati di competenza

Ordini, pacchi, corrieri, codici di tracciamento, stati e ritiro appartengono al profilo. Il formato di partenza conserva gli ordini in un documento JSON.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`shipments.v1`.

## Isolamento

Conservare localmente indirizzi e dettagli del ritiro. Eliminare chiavi esterne di prodotti, pagamenti e posizioni. L’eventuale lettura della posta richiede un’autorizzazione propria e deve poter restare spenta.

## Prova di accettazione con dati sintetici

Inserire a mano un ordine con due pacchi e un codice con zeri iniziali. Ripristinare con la rete disattivata e controllare stati, testo del ritiro e numero di avvisi pendenti.
