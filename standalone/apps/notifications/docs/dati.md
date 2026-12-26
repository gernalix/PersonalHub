# Notifications

## Dati di competenza

L’archivio di raccolta contiene eventi, conversazioni, mittenti, messaggi, fonti e risorse visive. Ha una propria revisione e richiede un’importazione dedicata.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`events`, `active`, `event_search`, `export_revision`, `conversations`, `notification_threads`, `identities`, `messages`, `message_sources`, `normalization_state`, `message_search`, `collector_settings`, `visual_assets`.

## Isolamento

Rimuovere le associazioni alla rubrica. Ricreare gli indici di ricerca dai dati locali e ottenere nuovamente il permesso di lettura sul dispositivo. Allineare database e risorse visive alla stessa revisione prima di confermare una copia.

## Prova di accettazione con dati sintetici

Simulare una conversazione con due origini dello stesso messaggio e un’immagine. Ripetere l’importazione e verificare assenza di duplicati, ricerca e contenuto visivo. La consultazione locale deve funzionare con raccolta disattivata.
