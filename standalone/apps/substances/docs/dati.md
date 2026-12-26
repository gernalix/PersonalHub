# Substances

## Dati di competenza

Anagrafiche, quantità, unità di misura, assunzioni, rettifiche, regole, promemoria e prescrizioni sono locali. Riconciliare separatamente lo storico delle scorte.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`substances`, `intake_events`, `stock_adjustments`, `prescriptions`, `interaction_rules`, `interaction_targets`, `notification_state`, `settings`, `macros`, `macro_items`.

## Isolamento

Da una prescrizione conservare i dati propri e gli eventuali testi autorizzati. Eliminare identificativi esterni e riferimenti finanziari. Ricostruire i promemoria soltanto dopo l’attivazione del profilo.

## Prova di accettazione con dati sintetici

Provare una dose frazionaria, una rettifica manuale, una prescrizione senza medico e l’annullamento di una singola assunzione. Confrontare quantità e unità prima e dopo ripristino e verificare che il promemoria compaia una sola volta.
