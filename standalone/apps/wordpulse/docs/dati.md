# WordPulse

## Dati di competenza

Le sessioni, le parole, le correzioni e i risultati del test di vigilanza appartengono allo stesso profilo. L’identità di una parola deve rimanere stabile quando si modifica una correzione.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`app_state`, `correction_events`, `word_entries`, `wordpulse_sessions`, `pvt_results`.

## Isolamento

Usare tempi e intervalli registrati localmente. Ricreare le impostazioni del test a partire dai soli valori del profilo. Due tabelle di audit e integrità del catalogo di partenza richiedono un controllo distinto sull’effettivo proprietario.

## Prova di accettazione con dati sintetici

Preparare due sessioni con la stessa parola, una correzione e una prova interrotta. Verificare che soltanto la sessione scelta cambi. Dopo il ripristino confrontare ordine, tempi, conteggi e correzioni.
