# People — campi personalizzati

## Obiettivo e contratto

Nella scheda e nell'editor di un contatto, Custom fields → Add custom field
consente di aggiungere attributi senza codificare le singole app di messaggistica.
Titolo obbligatorio, valore e descrizione facoltativi, tipo Generic (nessun tap)
o Link (stesso launcher del Link preesistente, con validazione della destinazione).
La checkbox Universal field è disattivata in partenza. Generic è il tipo iniziale.

- Locale: definizione e valore del singolo contatto.
- Universale: definizione unica per tutti i contatti, anche futuri; valore,
  descrizione e Added/Edited individuali. I campi universali non compilati
  sono accessibili tramite Show empty universal fields e non producono righe
  vuote né date inventate. Titolo, tipo e ordine sono condivisi.
- Modifica, copia negli appunti, ordine all'interno del gruppo locale/universale,
  promozione da locale a universale. Titoli duplicati ammessi (identità distinte).
  La conversione inversa non è disponibile per evitare perdite di altri valori.
  La cancellazione universale richiede conferma esplicita; per rimuovere il solo
  valore di un contatto, svuotare valore e descrizione.
- Per una modifica individuale Added rimane stabile e Edited è aggiornato.
  Ricerche People per titolo, valore e descrizione dei campi compilati.
  History registra titoli e mutazioni; Undo locale atomico rifiuta definizioni
  o valori incompatibili con mutazioni successive. I campi standard non cambiano.

## Nome e cognome

**First name** e **Last name** sono campi standard indipendenti. Per i contatti
con il solo nome completo, la prima parola è il nome e tutto il resto è il
cognome. Un nome di una parola lascia vuoto il cognome. La visualizzazione
non modifica i contatti esistenti. Nel form si possono salvare più parole in
ciascun campo, correggere la separazione anche a parità di nome completo e
lasciare vuoto uno dei due campi.

Le righe `first_name` e `last_name` in `contact_fields` conservano le parti.
La riga `name` conserva l'etichetta completa usata da ricerca, chiamate e
moduli collegati. Le modifiche vengono salvate nella stessa transazione.
Quando una vecchia sorgente sostituisce soltanto l'etichetta completa, le
parti incompatibili vengono ignorate. Email e soprannomi usati al posto del
nome nell'elenco restano nei rispettivi campi.

In elenco e nel dettaglio un tap sul nome o sul cognome ricorrente apre le
persone con lo stesso valore in quel campo. L'icona accanto al titolo apre
i record collegati all'identità della persona. I confronti sono indipendenti
dai filtri correnti e non assegnano tag né collegano persone omonime.

## Persistenza e sicurezza

Introdotto con Room 29 e presente nello schema Room 30 del checkpoint di revisione: definizioni in contact_custom_field_definitions; dati e
timestamp in contact_fields; PK indipendente dal titolo; FK nullable alla
definizione e FK al contatto. Nessuna tabella clonata per ogni app.
Backup SQLite ordinario, catalogo delle relazioni e migrazione esterna
documentata in DATABASE_SCHEMA_UPGRADES.md. Il codice non apre URL in background.

## Evidenze host

Checkpoint di sviluppo: i risultati qui non determinano la versione installata
oggi. Per un nuovo collaudo, usa [la procedura QA e release](AGENT_WORKFLOWS.md#nv-packaging-and-release).

- QA 3556 e 3557: 4 test campi personalizzati e 2 test ricerca People.
- QA 3560: 3 test form standard; QA 3562 e 3563: interfaccia (semantica Compose)
  e History (16 test). Controllo confini architetturali PASS.
- QA 3565–3568: 50 test core di mutation events, Undo, inverse e query History.
- Migrazione, rollback e conservazione dati: fixture schema 28 sintetica.
  4 test catalogo e 39 test helper di cutover, incluso percorso 28→29.
- Nessun test fisico Android, nessun APK finale, nessuna modifica ai dati live.
  Next action per rendere disponibile la feature sul Pixel: procedura di release
  con APK definitivo, verifica NV, backup e cutover protetto 28→29, quindi QA
  fisica di tap sui link, installazione e consegna con evidenze.
