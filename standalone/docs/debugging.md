# Correggere una sola implementazione

## Percorso di una modifica

La dichiarazione di ogni prodotto viene letta da `build.gradle.kts`. La dipendenza condivisa è `:settings-ui`, che include `:backup` e `:storage`. La variante personale aggiunge `:personal`. Gradle incorpora il codice nel pacchetto di ciascuna app. Nessun componente viene aggiornato su un telefono finché non viene installata una nuova build di quel prodotto.

Nel repository di sviluppo, dalla radice, eseguire il comando di esportazione del commit desiderato su una cartella nuova. Lo script è esterno al progetto esportato.

```sh
bash tools/export_standalone.sh ../IndependentApps
bash tools/export_standalone.sh ../SingleApp "${product}"
```

Per l’esportazione singola, impostare la variabile `product` sul nome della directory sotto `apps/`. Il secondo progetto serve come consegna o prova di indipendenza. Applicare sempre le correzioni all’albero dei sorgenti comune. Le esportazioni usano soltanto file registrati in Git.

## Trovare il problema

Leggere **Diagnostics**. Il riepilogo include l’identificativo del pacchetto, versione, API Android, variante, schema SQLite, revisione del sorgente e stato del backup. Una revisione indica il commit del progetto compilato da GitHub Actions oppure l’origine dell’esportazione. Una modifica locale successiva all’esportazione non aggiorna il riferimento.

| Sintomo | Primo punto da esaminare | Prova |
| --- | --- | --- |
| Profilo sbagliato o dati mancanti | `ProfileStore`, `ProfileDatabase` | `StorageTest` |
| Permesso mancante o modifiche in attesa | `BackupEngine.configureFolder`, `automatic`, `ProfileStore.revision` | `SharedFolderTest` |
| File troncato o rinomina non supportata | `DocumentFileExportPublisher`, `VersionedBackupPublisher` | `PublicationTest` |
| Errore nel cambio di chiave o nel recupero | `BackupFileProtection`, `ArchiveCodec` | `BackupFileProtectionTest`, `ArchiveCodecTest` |
| Copie precedenti da conservare | `BackupRetentionPolicy`, `BackupVersionInventory` | `BackupRetentionPolicyTest`, `SharedFolderTest` |
| Consenso non valido | `SettingsApplication`, `ServiceOption`, `ProfileStore.serviceScope` | `ServiceConsentTest` |
| Errore di interfaccia | `SettingsActivity`, `SettingsModel`, `Profiles`, `Backup` | `SettingsSmokeTest` |

Per esempio, se il provider tronca un archivio dopo la rinomina, simulare quel singolo comportamento nel provider di prova. Registrare un test che controlla anche la copia precedente, correggere la classe in `:backup` e ripetere tutte le verifiche. La correzione raggiunge le app che dipendono dalla libreria senza replicare il file.

## Aggiungere un prodotto

- Scegliere una directory sotto `apps/` con nome minuscolo. Specificare `name`, `id`, `version` intera positiva e `color` esadecimale in `product.properties`. L’identificativo deve essere univoco. Aggiungere un vettore in `src/main/res/drawable/product_mark.xml` e descrivere proprietà e prove dei dati in `docs/dati.md`.
- Tenere DDL, controlli specifici, risorse, modelli e migrazioni nel prodotto. Registrare il proprio `ProductSchema` tramite una sottoclasse di `SettingsApplication`. La variante personale può specializzare `PersonalApplication`. Se serve personalizzare il manifest, impostare `settingsOwner` per variante nel file Gradle del prodotto.
- Fornire un adattatore Workflowy solo quando è possibile configurarlo, disattivarlo, esportare e verificarne l’esito interamente dalla singola app. Data Bridge richiede la variante personale, una propria implementazione e un processo di abbinamento esplicito. Un consenso UI da solo non abilita alcun trasporto.
- Mantenere i test dei meccanismi comuni nelle librerie. Aggiungere al prodotto le prove specifiche del suo schema e dei suoi file. Verificare sempre il ripristino su una seconda installazione pulita.
- Prima della distribuzione verificare identificativo definitivo, firma, versione crescente, informativa privacy, permessi, dati di prova e contenuto del pacchetto di ogni prodotto.

## Verifiche condivise

I controlli pubblici usano dati sintetici e un emulatore effimero. Il compilatore produce entrambi i formati per ogni prodotto. Il controllo dei pacchetti verifica la presenza del codice delle impostazioni, la revisione e l’assenza del codice personale nella variante Play. La prova Android avvia i pacchetti di debug e usa il selettore SAF in ogni installazione sulla stessa cartella. Verifica sia la lettura delle copie proprie sia il rifiuto delle copie di altri prodotti, il ripristino degli allegati e la revoca del permesso.

Usare runner standard `ubuntu-24.04`, permessi `contents: read`, azioni fissate a revisione e la condizione che il repository sia pubblico. Evitare di caricare APK, backup, dati personali o log di dispositivi reali. Tenere disattivate le Actions sui repository privati.
