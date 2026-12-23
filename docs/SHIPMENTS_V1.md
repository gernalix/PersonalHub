# Spedizioni V1

Dalla Home apri **Spedizioni** per creare un pacco manualmente, filtrare per stato e gestire tracking, date, luoghi, note e cronologia. Usa **Ordini** per riunire più pacchi e collegare movimenti o prodotti già registrati in Soldi. Una spedizione può restare autonoma. I collegamenti non modificano i movimenti o i saldi.

I campi modificati manualmente prevalgono sui parser. Gli stati da Gmail sono ricavati da frasi esplicite e le email precedenti restano nella cronologia senza arretrare lo stato. Lo stato «Da confermare» indica che il parser non ha trovato una frase univoca. Quando il corriere è noto, il pulsante apre il sito ufficiale; per un tracking specifico si può inserire un link HTTPS. In Places si può creare il luogo e poi associarlo tornando al pacco. Un risultato Gmail collega un luogo esistente solo se il testo del pakkeshop coincide univocamente con il nome e l'indirizzo salvati, oppure con il solo nome quando manca l'indirizzo. In caso contrario resta testo da verificare.

I promemoria usano il fuso Europe/Copenhagen. La consegna stimata viene ricordata alle 09:00 del giorno indicato. Il ritiro genera una notifica di disponibilità e due promemoria prima della scadenza, a 48 e 24 ore dalla mezzanotte che chiude il giorno indicato. Gli allarmi Android possono subire ritardi. Consegna o reso, modifica della scadenza e disattivazione dei promemoria riconciliano gli avvisi. I promemoria presuppongono il permesso Android di inviare notifiche.

Dalla Home, **Avvisi → Spedizioni** mostra i promemoria del profilo attivo, presenti anche in **Tutti**. **Modifica promemoria** apre la spedizione specifica e consente di cambiare date, stato e abilitazione. Crea nuovi promemoria dall’editor della spedizione. Il motore comune pianifica una sola sveglia per il prossimo evento del profilo. Spedizioni rilegge stato e disponibilità della fonte prima di notificare e registra nella propria configurazione le consegne riuscite. [Avvisi PersonalHub](ALERTS.md).

## Dettaglio della spedizione

Nell’anteprima B il tap su un pacco apre il dettaglio. Da qui puoi selezionare
corriere, stato, ordine e punto di ritiro, quando presenti in più record. Il
punto collegato a Places usa il suo identificativo. Un nome di ritiro ricevuto
dal corriere rimane testo circoscritto al corriere. La regola email dell’ordine
serve al riconoscimento su Gmail. Nessuno di questi campi identifica il venditore.

Il dettaglio distingue consegna prevista, termine per il ritiro, dominio del
tracking e stato dei promemoria. Lo storico separa gli stati registrati dallo
stato attuale e indica l’origine degli aggiornamenti. I codici di ritiro e
tracking restano testo. **Edit shipment** apre la modifica del pacco esistente.

## Gmail e corrieri

La sincronizzazione manuale o periodica della fonte Gmail in **Soldi** importa anche le spedizioni della finestra selezionata. Usa lo stesso account, gli stessi messaggi MIME e lo stesso cursore. L'attivazione o la rimozione di un Parser Pack fa riesaminare la finestra al prossimo sync. Mittente, campi estratti, timestamp, impronte e stato di disponibilità sono i soli dati del messaggio salvati da Spedizioni. Le email in Spam o Cestino e quelle rimosse dal server perdono la capacità di generare avvisi quando il sync ne rileva l'indisponibilità.

Il fallback integrato riconosce un insieme ristretto di oggetti, frasi esplicite e righe etichettate danesi o inglesi per dao, GLS, PostNord e Bring. Richiede l'esatto dominio mittente configurato e un risultato Gmail `Authentication-Results` univoco con DMARC allineato. Le email inoltrate o con autenticazione ambigua possono richiedere inserimento manuale. La forma schema.org `ParcelDelivery` già letta da Soldi integra tracking, numero ordine, data stimata e link HTTPS ufficiali. Il matching automatico richiede il tracking o, per aggiornare un pacco già noto quando manca il tracking, un ordine e un mittente univoci. Il pacco può essere verificato sui portali dei corrieri. [dao](https://dao.as/find-din-pakke/), [GLS](https://gls-group.com/DK/en/parcel-tracking), [PostNord](https://www.postnord.dk/), [Bring](https://www.bring.dk/).

## Parser Pack

Un pack è un file JSON UTF-8, massimo 24 KiB, con i campi dell'esempio. **Importa JSON** apre il selettore documenti Android. Dopo la validazione, incolla un campione nell'anteprima e conferma l'attivazione. Puoi esportare ogni pack attivo dallo stesso schermo. Un aggiornamento richiede lo stesso ID e un numero di versione maggiore. Gli ID `builtin.*` sono riservati. Il profilo può avere 16 pack attivi, entro un limite cumulativo di 3000 caratteri per i termini di ricerca Gmail dei domini personalizzati. I pack personalizzati hanno precedenza sui fallback, mentre le sovrapposizioni evidenti tra pack personalizzati vengono respinte. Se più pack corrispondono alla stessa email a runtime l'importazione viene saltata.

```json
{
  "format": 1,
  "id": "negozio.example",
  "version": 1,
  "carrier": "GLS",
  "senders": ["spedizioni@negozio.example"],
  "subjects": ["Pacco pronto"],
  "statuses": [
    {"status": "PICKUP", "phrases": ["Pacco pronto per il ritiro"]}
  ],
  "captures": [
    {"field": "TRACKING", "labels": ["Tracking number"], "class": "TOKEN", "min": 6, "max": 32},
    {"field": "ORDER", "labels": ["Ordrenummer"], "class": "TOKEN", "min": 1, "max": 50},
    {"field": "SHOP", "labels": ["Pakkeshop"], "class": "TEXT", "min": 1, "max": 160},
    {"field": "DEADLINE", "labels": ["Afhent senest"], "class": "DATE", "min": 8, "max": 10},
    {"field": "ETA", "labels": ["Forventet levering"], "class": "DATE", "min": 8, "max": 10},
    {"field": "PICKUP_CODE", "labels": ["Afhentningskode"], "class": "TOKEN", "min": 1, "max": 20}
  ]
}
```

```text
From: spedizioni@negozio.example
Subject: Pacco pronto

Pacco pronto per il ritiro
Tracking number: GLS123456
Ordrenummer: 2026-481
Pakkeshop: Butik Eksempel · Eksempelvej 12
Afhent senest: 30.11.2026
Afhentningskode: 8262
```

- `format` vale 1. `id` contiene 3–40 lettere ASCII minuscole, cifre, trattini o punti e inizia con una lettera. `version` vale da 1 a 99999. `carrier` è uno di `DAO`, `GLS`, `POSTNORD`, `BRING`, `OTHER`.
- `senders` contiene 1–12 indirizzi o domini esatti in minuscolo. `subjects` contiene 1–12 frammenti letterali di massimo 100 caratteri. Le frasi indicano lo stato solo quando equivalgono all'oggetto o a una riga completa, ignorando maiuscole e minuscole.
- Gli stati ammessi sono `ARRIVING`, `OUT_FOR_DELIVERY`, `PICKUP`, `DELIVERED`, `RETURNED`. `statuses` può essere vuoto. Ogni stato ammette fino a 12 frasi, di massimo 120 caratteri. Frasi duplicate sono vietate.
- Le catture corrispondono a righe `etichetta: valore`. Ogni campo ammette fino a 12 etichette di massimo 70 caratteri. Serve almeno `TRACKING` o `ORDER`. `TOKEN` usa la classe regex fissa `[A-Za-z0-9._-]` (lunghezza massima 80), `DATE` usa `[0-9./-]` (massimo 10) e `TEXT` accetta una singola riga (massimo 220). `min` e `max` impostano l'unico quantificatore, limitato al valore della classe. Le date richiedono un anno esplicito e i formati ISO o danesi con trattino, punto o barra.
- L'input ignora il testo oltre 32 Ki caratteri, le righe oltre 400 caratteri e le righe utilizzabili oltre le prime 400. Tracker multipli o incompatibili non identificano un pacco. I campi facoltativi ambigui restano vuoti.

### Scrittura manuale o con un chatbot opzionale

Se usi un chatbot, fornisci lo schema e campioni anonimizzati mantenendo solo struttura, lingua, dominio autorizzato ed etichette. Chiedi un unico oggetto JSON conforme al formato 1, con classi, interi e frasi letterali. Verifica le associazioni su un campione positivo e uno ambiguo o negativo prima di attivare. Un pack da terzi può classificare male una mail legittima: controlla mittenti, oggetti e frasi per evitare falsi stati e avvisi. Il validatore respinge campi ignoti, chiavi duplicate, testo extra e input fuori limite. Il formato non accetta regex arbitrarie, script o comandi. L'anteprima non autentica il mittente e non crea eventi o allarmi.

## Dati e backup

Per ciascun promemoria il profilo conserva la chiave `spedizione/tipo/versione`. Prima della richiesta ad Android, la chiave entra in `attemptedReminders`. La conferma la sposta in `notified`. Se il processo si interrompe, la riconciliazione può confermare un avviso ancora attivo con lo stesso tag. In caso di esito incerto il tentativo evita un secondo invio. I documenti precedenti senza `attemptedReminders` partono con un insieme vuoto.

La V1 usa una riga versionata `hub_preferences[namespace='shipments.v1']` in `personalhub.db`. La scrittura è atomica con il gate del profilo e la sincronizzazione Gmail commette l'aggiornamento insieme al cursore. La riga rientra nell'esportazione SQLite esistente. Il formato limita l'aggregato a 1 MiB e mantiene i legami semantici documentati in [DATABASE_RELATIONS.md](DATABASE_RELATIONS.md). Il limite evita righe illeggibili via CursorWindow e blocca ulteriori scritture conservando l'archivio precedente. In una futura migrazione Room le chiavi di ordini, spedizioni, eventi e link possono essere trasferite senza cambiarne l'identità.
