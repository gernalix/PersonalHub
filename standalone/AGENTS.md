# Regole di sviluppo

- Un solo proprietario per funzione comune. Le applicazioni dipendono dalle librerie e rimangono autonome. Vietare dipendenze fra applicazioni, servizi intermedi obbligatori, ricerche esterne e rinvii fra prodotti.
- Mantenere la possibilità di inserire e modificare i dati manualmente anche senza rete. Tutti i servizi facoltativi richiedono consenso. Data Bridge può essere incluso soltanto nella distribuzione personale.
- Ogni timestamp registrato è un intero Unix epoch in millisecondi, anche nei backup e nelle preferenze. Usare `EpochMillis`, `Long` e colonne SQLite `INTEGER` con suffisso `_ms`. Formattare nella UI. Distinguere date civili, ricorrenze e durate dagli istanti.
- Usare risorse Android predefinite in inglese. Tenere asset, documentazione del dominio e prove specifiche sotto il prodotto. Aggiornare le istruzioni delle librerie una sola volta.
- Prima di sostituire dati, preparare e verificare una copia ripristinabile. Tenere separati dati privati sul dispositivo, materiale di test sintetico e documentazione pubblica.
- Eseguire build, lint, test ed emulatore solo su GitHub Actions, repository pubblici e runner standard gratuiti ospitati. Mantenere le Actions disattivate sui repository privati. Evitare credenziali e artefatti di distribuzione personale.
- Consultare [debugging](docs/debugging.md) e [dati](docs/storage.md). Riportare separatamente esiti dei controlli, pubblicazione del codice e distribuzione dei prodotti.
