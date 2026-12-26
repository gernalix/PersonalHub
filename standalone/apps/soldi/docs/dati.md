# Soldi

## Dati di competenza

Conti, carte, transazioni, trasferimenti, rate, ricorrenze, prodotti e negozi hanno identità interne. Gli importi conservano precisione, segno e valuta.

## Inventario per la conversione

Le voci seguenti identificano le fonti da esaminare durante la migrazione. Lo schema attuale dell’app contiene le [impostazioni condivise](../../../docs/storage.md). La conversione dei dati di dominio è ancora da eseguire.

`finance_accounts`, `finance_line_items`, `finance_cards`, `finance_products`, `finance_titles`, `finance_chains`, `finance_stores`, `finance_transactions`, `finance_tags`, `finance_transaction_tags`, `finance_transfers`, `finance_macros`, `finance_recurrences`, `finance_recurrence_tags`, `finance_recurrence_overrides`, `finance_attachments`, `finance_photo_index`, `finance_owned_items`, `soldi.banking.v1`, `soldi.banking.raw.v1.%`.

## Isolamento

Le controparti possono avere un nome locale. Eliminare rimandi esterni anche dalle ricorrenze. Conservare file e foto delle ricevute per contenuto. Credenziali e autorizzazioni bancarie richiedono una configurazione separata sul dispositivo.

## Prova di accettazione con dati sintetici

Provare entrate, uscite e un trasferimento con due conti, una ricorrenza e una ricevuta con due foto. Confrontare saldi per valuta, totali delle righe, rapporto fra i due movimenti e impronte degli allegati.
