# Timer

## Dati di competenza

Orologi, sessioni, catene, eventi rapidi, modelli, etichette, revisioni e annullamenti sono locali. I dati correnti e lo storico degli snapshot devono rimanere coerenti.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`quick_event_entries`, `quick_event_entry_field_values`, `quick_event_entry_tags`, `quick_event_macro_actions`, `quick_event_macro_tags`, `quick_event_macros`, `quick_event_template_fields`, `quick_event_template_tags`, `quick_event_templates`, `session_tags`, `sessions`, `snapshot`, `snapshot_history`, `snapshot_payloads`, `ui_prefs_mirror`.

## Isolamento

Ricostruire gli allarmi e i widget dal profilo attivo. Gli identificativi di elementi estranei vanno eliminati anche dalle azioni annullabili. Verificare la titolarità di audit_events e integrity_stats sulle scritture effettive prima di importarli.

## Prova di accettazione con dati sintetici

Provare una sessione chiusa, una attiva e una catena con scadenza. Confrontare tempi e ordine dopo il ripristino. Cambiare profilo e verificare che un allarme del precedente non esegua azioni su quello nuovo.
