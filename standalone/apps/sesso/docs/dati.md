# Sesso

## Dati di competenza

Incontri, dati incompleti, opzioni e bozza corrente restano privati al profilo. Conservare la differenza tra un valore mancante e una risposta esplicita.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`sex_encounters`, `sesso.draft.v1`.

## Isolamento

Rimuovere dalle schede e dalle bozze ogni riferimento esterno a persone, luoghi o intervalli di altre app. Conservare i soli campi autorizzati. Evitare contenuti sensibili nei log e nelle diagnostiche.

## Prova di accettazione con dati sintetici

Ripristinare una scheda completa, una con valori nulli e una bozza condizionale. Confrontare campi presenti e assenti e riaprire la bozza. Verificare che il cambio di profilo nasconda integralmente i dati precedenti.
