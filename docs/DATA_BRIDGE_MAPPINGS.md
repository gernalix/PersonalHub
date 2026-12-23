# Data Bridge — mappature per l’executor

Questa guida traduce richieste in linguaggio naturale nei campi di
PersonalHub. Il [contratto del bridge](DATA_BRIDGE.md) descrive il trasporto.
`ph-data-bridge schema` sul profilo attivo conferma le entità leggibili e le
azioni effettivamente esposte. Un campo presente tra le colonne leggibili
richiede comunque un’azione specifica per essere modificato.

Per risolvere tabelle, colonne esatte, chiavi e relazioni di ogni modulo, parti
dallo [schema dei moduli](DATA_BRIDGE_MODULE_SCHEMA.md) e dal suo
[indice JSON](DATA_BRIDGE_MODULES.json).

## Template per ogni richiesta

1. **Interpreta.** Per ogni modifica annota modulo, record, tipo di operazione
   (crea, aggiorna, rimuovi campo, elimina record, unisci), campo nativo e
   valore richiesto. Riconosci i sinonimi dal contesto. Usa Notes solo per
   testo che l’utente intende salvare come nota. Mantieni i valori forniti
   come stringhe quando contano zeri iniziali, prefissi o codici.
2. **Identifica.** Controlla profilo e permessi con `status`, poi le azioni con
   `schema`. Usa `search` e `read` per risolvere record, relazioni e
   revisioni. Chiedi un chiarimento mirato se restano più record plausibili,
   se la distinzione tra due campi cambia il risultato o se manca un dato
   indispensabile. Un campo inequivocabile, come il numero di telefono di un
   contatto, si mappa senza chiedere all’utente di nominarlo.
3. **Controlla la copertura.** Abbina ogni campo all’azione che lo gestisce.
   Se manca un’azione per un dato della stessa modifica logica, fermati
   prima di scrivere e indica i campi e il percorso nativo. Per esempio,
   lascia intatta una richiesta di creazione contatto finché il nome e
   tutti i recapiti richiesti possono essere salvati insieme. Una scrittura
   parziale o il passaggio all’editor nativo richiedono un’istruzione
   dell’utente. Evita SQL diretto, modifiche a copie, campi generici usati come
   ripiego e operazioni fittizie di cancellazione.
4. **Esegui.** Per le azioni supportate prepara `{"id":"…","changes":[…]}`
   con UUID minuscolo, chiavi e revisioni appena lette. Mantieni i campi
   estranei alla richiesta. Esegui `preview`, confronta destinazioni,
   valori e conseguenze con la richiesta, poi usa lo stesso payload in
   `apply` entro il consenso dell’utente. Se manca un dato richiesto anche
   in anteprima, oppure emerge un effetto fuori ambito, fermati. Segui il
   [contratto per gli esiti incerti](DATA_BRIDGE.md#agenti-web-desktop-e-cli)
   prima di ritentare.
5. **Verifica.** Controlla ricevuta e `verify`, poi rileggi i record e i campi
   correlati necessari per confermare il risultato. Per una rimozione
   verifica che il campo o il record richiesto sia assente e che la modifica
   riguardi la destinazione prevista. Per un aggiornamento riporta i campi
   effettivamente modificati. Tratta `undo` come compensazione di una
   ricevuta specifica e solo se disponibile.

## Mappature dei moduli

I nomi delle azioni nella colonna Data Bridge corrispondono alle operazioni
implementate in [BridgeOperations](../app/src/main/java/com/gernalix/personalhub/bridge/BridgeOperations.kt).
Le destinazioni native descrivono dove vanno i dati quando l’operazione è
disponibile nell’app. Per proprietà, tipi e relazioni di altre entità consulta
la [mappa del codice](../.codex/CODE_MAP.tsv) e il
[catalogo delle relazioni](DATABASE_RELATIONS.md).

| Modulo | Intento → destinazione nativa | Data Bridge |
| --- | --- | --- |
| [People](#people) | Nome, recapiti, note e altri attributi → campi del contatto. Campo personalizzato locale → definizione e valore propri del contatto. | `people.create` per nome e nota, `people.save_local_field` e `people.delete_local_field` per i campi generici locali. Modifica o eliminazione del contatto e dei campi nativi richiedono People. |
| Soldi | Pagamento o entrata → transazione con titolo, importo, valuta, data e conto. Negozio o persona → relazione dedicata. Prodotti, quantità e prezzi → righe della transazione. «Correggi l’importo a 21,50» → importo contabile con segno e valuta del record secondo il significato della richiesta. | `finance.set_amount` modifica solo l’importo di una transazione ordinaria, identificata da `finance_transactions.uuid`. Passa `amount` come stringa decimale con punto. Creazione, eliminazione, altre colonne, prodotti, trasferimenti e ricorrenze richiedono gli editor Soldi pertinenti. |
| Timer | «La sessione era dalle 09 alle 10» → inizio e fine della stessa sessione. Nome → titolo. Categoria → tag nel namespace Timer corretto. Avvio, arresto, eventi, scadenze e catene → rispettivi controlli Timer. | `timer.set_closed_times` usa `sessions.canonical_id`, `revision`, `start_ms` e `end_ms` in epoch ms. Per cambiare un solo estremo mantieni l’altro dalla lettura. Usa il fuso e la data della richiesta o del contesto, chiarendo solo le ambiguità rilevanti. Vale per sessioni chiuse senza scadenza né effetti pendenti. Creazione, eliminazione e altre modifiche richiedono Timer. |
| Places | Nome del luogo → nickname. Via e civico → indirizzo. Coordinate → posizione. Distanza di rilevamento → raggio. Entrata o uscita → visita. Categoria → tag Places. «Unisci A in B» → conserva B e incorpora A. | `places.merge` usa l’UUID del luogo da conservare in `key`, quello da incorporare in `source` e le revisioni `revision`, `source_revision`, `graph_revision` da letture coerenti. Usa una richiesta dedicata. Merge con geofence o alert attivi, creazione, modifica diretta ed eliminazione richiedono Places. `geofence_history` riguarda solo la diagnostica in lettura. |
| Substances | Nome → sostanza. «Ho preso» → assunzione con dose, unità e orario. «Aggiungi alla scorta» → movimento di scorta. «Ricordami» → pianificazione. Correzione o cancellazione di una dose → assunzione corrispondente. | Le scritture passano per Substances. |
| WordPulse | Parola → voce della raccolta. Correzione di una parola → flusso di correzione della voce. Intervallo della sessione → editor della sessione. Campione di digitazione, risultato PVT e sonno → rispettive funzioni di acquisizione. | Le scritture passano per WordPulse. |
| Shipments | Codice tracking → identificativo della spedizione con il corriere pertinente. Consegna prevista, punto di ritiro e termine per il ritiro → dati della spedizione. Avviso → promemoria di ritiro. | Le scritture passano per Shipments. Consulta [Shipments](SHIPMENTS_V1.md) per distinguere i dati immessi dall’utente da quelli ricevuti dal corriere o parser. |
| Sesso | Data e ora → incontro. Partecipanti e risposte → campi del form applicabili. Correzione o eliminazione → incontro corrispondente. | Le scritture passano per il [wizard Sesso](SESSO.md), che applica le condizioni del form. |
| Notifications e Unified Conversations | Notifica → evento raccolto. Conversazione o associazione con People → voce e associazione nel modulo. | Le modifiche disponibili passano per Notifications o Unified Conversations. |
| Since When e Countdown | «Da quando» → istante di inizio. «Quanto manca» → data obiettivo. Nome e tag → campi del contatore. | Le scritture passano per l’editor Since When o Countdown. |
| Tags, Context e risorse | Categoria → tag nel namespace del modulo. Collegamento tra record → relazione tipizzata. Nota, link o documento chiesti come risorsa collegata → rispettivo tipo nell’editor risorse. | Le scritture passano per i [controlli di tag e collegamenti](TAGS_FACETS_LINKS.md) o l’editor della risorsa. Una relazione esplicita richiede l’identità di entrambi i record. |
| Settings, profili e Workflowy | Preferenza → impostazione relativa. Cambio profilo → selettore profili. Integrazione Workflowy → relativa impostazione o azione. | Usa la schermata o l’azione dedicata. |

### People

I campi nativi seguono il [catalogo People](../feature/supercontacts/src/main/java/com/supercontacts/app/data/repository/ContactFieldType.kt).
Usa `contacts.public_id` per identificare un contatto esistente. Per leggere
i suoi campi, usa `search` su `contact_fields` con `field: "contact_id"`
ed `equals` uguale all’`id` numerico ottenuto da `read`. Valuta duplicati e
omonimi usando soltanto i recapiti pertinenti alla richiesta.

| Informazione dalla richiesta | Destinazione People |
| --- | --- |
| Nome completo, nominativo | Name (`name`) |
| Telefono, cellulare, «con numero» nel contesto di un contatto | Phone (`phone`) |
| Via, civico, indirizzo principale. Per un secondo indirizzo esplicito, usa il secondo campo | Address (`address`), Address 2 (`address_2`) |
| Sito, dominio, pagina web, URL | Link (`link`), con schema HTTPS se l’input è un dominio web senza schema, altrimenti conserva lo schema fornito se accettato dall’editor |
| Email, indirizzo email | Email (`email`) |
| Soprannome, detto | Nickname (`nickname`) |
| Azienda, società | Company (`company`) |
| Telegram, Instagram, Facebook, Grindr | Campo della piattaforma (`telegram`, `instagram_username`, `facebook_user_id`, `grindr_nick`) |
| Nazionalità, età, foto del contatto | Nationality (`nationality`), Age (`age`), Photo (`photo`) |
| «Nelle note», «annota che» | Note (`note`) |
| Campo personale esplicito come «numero tessera biblioteca» | Campo personalizzato locale generico, se il contatto esiste e il dato non corrisponde a un campo nativo o universale già definito |

**Esempio.** «Aggiungi contatto David Larsen con numero 555555, in via Tal dei
Tali 55 e sito davidlarsen.dk».

| Campo | Valore da salvare |
| --- | --- |
| Name | David Larsen |
| Phone | `555555` |
| Address | via Tal dei Tali 55 |
| Link | `https://davidlarsen.dk` |
| Note | Nessun valore richiesto |

Con le azioni attuali, `people.create` supporta solo Name e Note. Il risultato
completo richiede l’editor People. Se l’utente autorizza quel percorso, compila
direttamente i quattro campi della tabella e verifica il contatto salvato.
Per un contatto esistente, «togli il sito» riguarda il campo Link di quel
contatto. «Elimina David Larsen» riguarda l’intero contatto e richiede
l’editor People. `people.delete_local_field` cancella esclusivamente un
campo locale generico identificato dalla sua definizione.

### Payload delle azioni supportate

Usa gli oggetti seguenti come voci di `changes`. I segnaposto descrivono
valori da risolvere prima dell’anteprima. Per i campi locali People usa una
sola azione per contatto per batch. Per aggiornare un campo esistente usa
la sua definizione e conserva i metadati che l’utente non ha chiesto di
cambiare. Per crearlo ometti `definition`. Il valore e la descrizione
omessi vengono trattati come stringhe vuote dal bridge.

```json
[
  {"action": "people.create", "name": "David Larsen"},
  {"action": "people.save_local_field", "key": "<public_id>", "revision": "<revision>", "title": "Library card number", "value": "001234"},
  {"action": "people.delete_local_field", "key": "<public_id>", "revision": "<revision>", "definition": "<definition_id>"},
  {"action": "finance.set_amount", "key": "<transaction_uuid>", "revision": "<revision>", "amount": "-21.50"},
  {"action": "timer.set_closed_times", "key": "<session_canonical_id>", "revision": "<revision>", "start_ms": 1796630400000, "end_ms": 1796634000000},
  {"action": "places.merge", "key": "<keep_uuid>", "revision": "<keep_revision>", "source": "<absorb_uuid>", "source_revision": "<absorb_revision>", "graph_revision": 123}
]
```

Per spostare importazioni verificate tra gli storici usa una sola azione
`places.import_history` per l'elenco approvato. Per ripristinarne lo stato
usa `places.revert_import_history` con l'identificativo del lotto. Calcola
la revisione aggregata come indicato in [DATA_BRIDGE.md](DATA_BRIDGE.md).
Nessuna delle due azioni fonde luoghi o riscrive visite.

L’array raccoglie esempi indipendenti. Il primo è per una richiesta che
fornisce solo il nome. Mantieni aggiornate queste mappature quando
cambiano le azioni del bridge o i campi nativi degli editor.
