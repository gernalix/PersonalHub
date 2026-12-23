# Soldi: transazioni, righe acquistate e Cards

Un pagamento è una sola `finance_transactions` con totale effettivamente addebitato,
conto, valuta, data, esercente, note e contesti/categorie. Le righe acquistate sono
figlie tramite `finance_line_items.transactionId`, con nome, quantità e prezzo
unitario. Non contabilizzano denaro e non devono sommare al totale. Gli scontrini
usano il totale confermato e creano una transazione con N righe; nessuna macro.
Il catalogo `finance_products` resta solo come identità riutilizzabile dei nomi.

Home apre Transazioni. Il tap modifica; la freccia a destra espande i dettagli.
Si aggiungono/rimuovono prodotti soltanto nell'editor della transazione.

Cards è nella barra di navigazione. Salva nome, circuito, banca, conto facoltativo,
ultime quattro cifre, scadenza, stato manuale e numero completo facoltativo.
Il campo `finance_cards.number` conserva il numero completo in chiaro nel singolo
database SQLite. L'editor permette di modificarlo o rimuoverlo. La lista mostra
direttamente tutte le cifre del numero completo, quando presente.
La schermata non richiede passphrase.

Il database in uso resta SQLite in chiaro; il **backup completo** può essere
cifrato secondo lo switch documentato in Backup e ripristino.
L'export/import conserva anche i numeri completi: una copia in chiaro va
trattata come dato privato. Non copiare numeri reali in fixture, log o esempi.
`finance_cards` resta esclusa dalla sincronizzazione Git/server e dagli eventi.

Le carte osservate nell'archivio bancario vengono aggiunte automaticamente a
Cards per banca e ultime quattro cifre. PH riusa una carta locale univoca già
registrata, conserva i dati inseriti dall'utente e lascia vuoti numero completo,
scadenza e stato quando la banca non li fornisce. L'identità osservata non
permette di distinguere due carte della stessa banca con un suffisso identico.
Le transazioni di Banks e le transazioni contabili riconciliate mostrano la carta
rilevata e i dati originali associati tramite l'identità opaca del backend.
Se le versioni storiche riportano carte diverse, PH mostra il conflitto e tutte
le versioni. Il pulsante Banking data in Banks rende consultabile l'intero
archivio, inclusi campi sconosciuti, null, strutture annidate e risposte storiche,
con accesso al JSON originale. La ricostruzione delle identità legge soltanto
l'archivio del backend, senza nuove richieste alle banche.

## Navigazione per valore ricorrente

Il valore diventa selezionabile quando identifica almeno due record distinti
del profilo. Le copie di una stessa risposta e un movimento bancario riconciliato
con la spesa contabile contano una volta sola. Un tap cerca in tutto lo storico,
anche fuori dal mese in vista. Selezionare un esercente, il conto o la carta
mostra le spese e le rispettive righe. Selezionare un prodotto mostra soltanto
le sue righe e le transazioni di appartenenza. Le righe non generano addebiti.

Il riepilogo mostra esercente, totale, categoria, conto, carta e tag personali
quando presenti. Il conto usa la bandiera della valuta, per esempio `Revolut 🇩🇰`.
La carta usa il suffisso mascherato. La banca resta parte dell'identità della carta.
La stessa bandiera compare nei selettori, nei riepiloghi e nei risultati degli
altri moduli. Il database, la ricerca, i campi di modifica diretta e i dati
bancari originali conservano il codice ISO. Dove manca una corrispondenza
affidabile resta visibile il codice. La freccia espande prodotti e dettagli.
Le persone e i luoghi usano i riferimenti effettivi. Le categorie conservano la
propria identità distinta dai tag personali.

Nell’anteprima B una quantità positiva comune a più righe prodotto apre le
righe associate e le rispettive transazioni. Valori come `2` e `2.0` contano
come la stessa quantità. I prezzi, gli importi e i saldi restano testo.
Il giorno del riepilogo apre i record della stessa data negli altri moduli
e include le righe prodotto delle transazioni trovate.

Gli importi, i prezzi, le quantità, le date, gli ID e i codici tecnici restano
informativi anche se coincidono. I dati originali restano consultabili in Banking
data. Le descrizioni bancarie condivisibili sono confrontate per percorso e valore.
La grafica segue [le regole comuni](TAGS_FACETS_LINKS.md#linked-values-in-records).
