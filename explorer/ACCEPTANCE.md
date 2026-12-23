# Verifica funzionale su Fedora · 19 novembre 2026

Stato delle 30 funzioni e confini della verifica. Il collaudo combina fixture controllate, due esportazioni reali Room 28, confronto storico Room 22/28 e navigazione Chromium isolata. I risultati aggregati qui sotto non contengono valori dei record.

| N. | Funzione | Risultato verificato / limite |
|---|---|---|
| 1 | Ricerca globale | Cerca valori testuali e numerici nelle 113 tabelle dati dello snapshot. Indice trigrammi separato e verifica della cella originale. Le 65 strutture tecniche FTS hanno una consultazione dedicata. |
| 2 | Salto al risultato | Chromium ha aperto tabella, pagina e cella evidenziata. Fixture con ordine inverso, filtro e bersaglio oltre 60 righe. Il link di ritorno conserva la ricerca. |
| 3 | Condizioni avanzate | AND, OR, NOT, parentesi e frasi tra virgolette, con filtri per modulo, tabella, colonna, tipo e date. I termini possono appartenere a colonne diverse della stessa riga. |
| 4 | Fuzzy | Normalizzazione di accenti e maiuscole e confronto approssimato di parole con RapidFuzz. Indicazioni distinte per uguaglianza, sottostringa e somiglianza. Scansione riprendibile per fuzzy o termini corti. |
| 5 | Valore ovunque | Azione di cella e menu contestuale sulla griglia. La ricerca parte dalla chiave e dalla colonna per leggere il valore integrale. Le corrispondenze testuali sono distinte dai link documentati della scheda. |
| 6 | Viste salvate | Chromium ha salvato e riaperto i parametri. Le ricerche sono locali al browser e riutilizzano lo snapshot selezionato. |
| 7 | FK cliccabili | 66 relazioni SQL e 38 logiche dirette sul campione. Etichette leggibili quando disponibili. |
| 8 | Backlink | Verificati riferimenti inversi diretti, tipizzati e JSON con provenienza. Discriminatori sconosciuti e payload senza destinazione univoca sono segnalati nella scheda. |
| 9 | Schede | Scheda renderizzata per tutte le 76 tabelle dati non vuote del campione. Proprietà, storia, grafo, galleria e collegamento alla riga. |
| 10 | Grafo | Espansione progressiva e zoom provati in Chromium. Gli oggetti JSON Timer mantengono nodi separati. |
| 11 | Percorsi | Ricerca bidirezionale con etichette della relazione, profondità fino a 8, 260 espansioni, fino a 100 vicini per direzione e budget 2,5 s. Un arresto al limite viene indicato come parziale. |
| 12 | Link persistenti | Risoluzione canonica provata dalla scheda nel browser. Fixture per alias, tombstone e cicli. Per chiavi subordinate il link include l’hash immutabile dello snapshot. |
| 13 | Timeline | 123.471 date da 69 fonti nel SAF, inclusi oggetti Timer con esclusione delle copie riconoscibili. La pagina elenca fonti e valori temporali scartati. |
| 14 | Giorno | Pagine giornaliere ordinate e raggruppabili, eventi che attraversano la mezzanotte e conversioni Europe/Copenhagen verificate. |
| 15 | Timeline parallele | Moduli su righe sincronizzate per ora nella pagina del giorno, con accesso agli eventi. |
| 16 | Heatmap | Eventi, parole, ore Timer, visite e spese. Test per cambio ora legale e valute separate. Un giorno apre il dettaglio. |
| 17 | Confronto | Righe aggiunte, modificate, scomparse e invariate per identità verificabili. Prova reale v22→v28 su 21 tabelle confrontabili. Chiavi locali riutilizzate e duplicati esclusi con conteggio. |
| 18 | Storia del record | Journal PH con prima/dopo e provenienza, osservazioni fra snapshot. La data di modifica dipende dalla presenza di un evento registrato. |
| 19 | Galleria | Identificazione per contenuto nei campi BLOB e data URI, verifica dei file suddivisi in chunk. Sul campione, 37 immagini decodificate e 3 riferimenti privi dei byte. |
| 20 | Galleria contestuale | Filtri per modulo, tabella, data, proprietario, persona e luogo in base ai riferimenti disponibili. Test con collegamenti diretti e contesti. |
| 21 | Duplicati | Fixture con uguaglianza SHA-256 e somiglianza percettiva separata. Le somiglianze sono suggerimenti. |
| 22 | Contabilità immagini | 1.076.987 byte per 37 immagini. Aggregazioni per tabella e modulo, percentuali su media e file, dimensione per elemento. |
| 23 | Treemap | 112.300.032 byte fisici riconciliati con page_size × page_count. Treemap fisica e vista logica dei BLOB selezionabili in Chromium. |
| 24 | Ispettore | Date, importi con valuta nota, durate con unità note, JSON espandibile, firme dei BLOB e immagini. Valore SQLite disponibile anche a pagine. |
| 25 | Places | 381 luoghi con coordinate e 4 senza coordinate nel SAF. Marker proporzionali, colori per tag, ricerca, cluster, heatmap, periodo e confronto, classifica, visite e sequenza cronologica. Popup provato in Chromium su dati reali. La carta locale comprende coste e confini. Le visite documentano gli estremi dei segmenti, senza geometria GPS intermedia. |
| 26 | Atlante schema | Schema effettivo, classificazione PH, colonne, PK, tipi e relazioni nei due versi. Viste e strutture FTS consultabili in Oggetti SQLite. Le 9 viste Health storiche possono risultare indisponibili. |
| 27 | Query builder | Colonne, filtro, ordine e JOIN selezionati dall’utente fra relazioni documentate, SQL e parametri visibili. Un JOIN per query. Risultati collegati alle righe. |
| 28 | Pivot e grafici | Aggregazioni su una o due dimensioni e grafico a barre con pagina di gruppi. Test su campi numerici, paginazione e valori assenti. |
| 29 | Anomalie | 175 controlli eseguiti sulle 113 tabelle ordinarie del SAF. FK e collegamenti diretti orfani, identità duplicate, alias e date anomale secondo i controlli applicabili alla tabella scelta. |
| 30 | Esplorazione casuale | Estrazione di record, luoghi, record temporali e collegamenti diretti, con modulo opzionale e accesso alla scheda originale. |

## Prestazioni e confini

La costruzione dell’indice di ricerca per 467.143 righe ha richiesto 6,39 s e 87 MiB separati dal SAF. Quattro ricerche testuali sull’indice caldo hanno prodotto la prima pagina in 3–33 ms nel backend. L’indice temporale ha richiesto 0,67 s, l’inventario immagini 0,48 s. La verifica Chromium su Fedora ha esercitato 20 viste e i passaggi tra ricerca, tabella, scheda, identità, immagini e mappa. Nessun errore JavaScript né richiesta verso altri host nel percorso verificato. Queste misure descrivono il campione e l’host della prova.

Le anteprime usano i codec raster disponibili in Pillow, con soglie di 64 MiB per cella e 32 megapixel. Il display delle mancanze dipende dai riferimenti espliciti presenti nell’export. L’archivio separato notifications.sqlite e i file esterni richiedono le rispettive fonti. Non è stata eseguita alcuna migrazione dei media.

Il primo collaudo mobile ha usato Chromium a 390 × 844. Il 19 novembre 2026 il collaudo successivo sul Pixel 8a fisico ha verificato la pagina Ricerca universale in Chrome, con Wi-Fi disattivato e rete mobile Internet come trasporto sottostante della VPN Tailscale prima e dopo il caricamento. Il Wi-Fi è stato poi riattivato. Lo stesso endpoint HTTPS, richiesto dal nodo Fedora, ha restituito 403 con certificato TLS valido. La porta 8443 ascoltava solo su tailscale0 in IPv4/IPv6, la 8784 sul loopback. Funnel risultava disabilitato. La verifica del gateway copre identità diversa, LocalAPI indisponibile e richieste con provenienza non valida.

## Ripetere la verifica

Dalla radice del repository, eseguire `explorer/browser_checks.sh fixtures`. Per verificare il servizio già avviato con il SAF di riferimento, eseguire `explorer/browser_checks.sh verify`. Entrambi i comandi usano Playwright dal runtime Web Auth Broker gestito da FEU e acquisiscono il lock condiviso delle dipendenze. Il secondo comando usa un profilo Chromium temporaneo, blocca le richieste esterne e stampa solo tempi e conteggi.
