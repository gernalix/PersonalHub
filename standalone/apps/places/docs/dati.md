# Places

## Dati di competenza

Luoghi, visite, alias, conteggi, categorie e configurazioni di rilevamento sono dati dell’app. Separare le coordinate inserite dall’utente dai risultati ricalcolabili.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`places`, `place_geo_metadata`, `place_aliases`, `place_links`, `place_events`, `check_in_attempts`, `check_in_attempt_candidates`, `global_stats_state`, `route_distance_cache`, `history_audit_log`, `history_actions`, `place_geofence_configs`, `place_geofence_transition_log`, `place_tags`, `place_tag_cross_ref`, `place_check_in_counts`, `places.automatic-tags.v1`, `places.automatic-radius.v1`, `places.geofence.learning.v1`.

## Isolamento

Conservare un indirizzo locale quando serve. Escludere collegamenti esterni e rigenerare cache e registrazioni Android. Richiedere i permessi di localizzazione solo per la funzione scelta. I log diagnostici del dispositivo restano fuori dai backup.

## Prova di accettazione con dati sintetici

Creare due luoghi con aree sovrapposte, registrare una visita e rinominare un alias. Aggiungere una visita passata con arrivo e uscita in millisecondi Unix. Dopo il ripristino verificare conteggi, coordinate e istanti. L’inserimento manuale deve funzionare anche con geolocalizzazione negata.
