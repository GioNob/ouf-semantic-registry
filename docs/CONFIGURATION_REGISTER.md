# Semantic · configurazione di installazione

## Profilo di base

Il generatore proietta `SPRING_PROFILES_ACTIVE=install`. Il gruppo attiva anche
`file-first`. Il profilo `dev` è incompatibile con `install`. Il solo profilo
`dev` conserva la connessione locale di sviluppo. Per installare servono
`OUF_SEM_DB_URL` (JDBC PostgreSQL con host, porta e nome DB), `OUF_SEM_DB_USER`
(ruolo applicativo), `SERVER_PORT` e `SPRING_CONFIG_ADDITIONAL_LOCATION`.
Le quattro variabili devono provenire dalla proiezione C3 nell'ambiente del
processo. Un profilo preesistente o `PORT` non possono colmare omissioni.
Le proprietà `spring.datasource.url` e `spring.datasource.username` devono
rimandare direttamente alle rispettive variabili tramite i segnaposto di
`application.yml`. Un valore letterale sovrapposto viene respinto anche se
coincide con quello proiettato. Per la porta deve prevalere `SERVER_PORT`.
La variabile di ambiente `SPRING_CONFIG_ADDITIONAL_LOCATION` deve essere la sorgente
effettiva di `spring.config.additional-location` e indicare un singolo file
`file:/<percorso-assoluto>.properties` obbligatorio. Il file contiene
`spring.datasource.password` come valore letterale.
La password deve provenire da quel file anche dopo la risoluzione delle precedenze
Spring. Nessuna credenziale nella URL, negli argomenti o nell'ambiente. Per TLS
il profilo accetta `sslmode=verify-full` e il percorso opzionale `sslrootcert`.
Il generatore e A2 verificano rete, CA e SAN per endpoint remoti.

Il piano base imposta a falso `OUF_SCHEMA_GOV_ENABLED`, `OUF_ONTOPIA_MIRROR_ENABLED`,
`OUF_SCHEMA_GOV_GATEWAY_AUTH_ENABLED`, `OUF_DISCOVERY_WORKER_ENABLED`,
`OUF_SEM_REVIEW_BATCH_ENABLED` e `OUF_SEM_PUBLISHED_BATCH_ENABLED`. Le rotte
dedicate a discovery, adozione e batch sono escluse. IAM applicativo T2, R3
e batch richiedono profili qualificati separatamente. La scelta dell'IdP e la
collocazione di Gateway e MCP restano nel profilo di sito.

## Custodia e ripristino (D-065)

| Tipo e responsabile | Contenuto e segreti | Cattura | Ripristino | Prova prevista |
|---|---|---|---|---|
| Bind C3 di file privato, custode e A2 dell'host | Proprietà Spring della password applicativa, segreto presente | Conservare riferimento custodito e specifica di destinazione privata. Cattura del segreto solo cifrata sotto custodia separata, fuori da Git e dai log | Rimaterializzare dal riferimento valido, verificare radice, identità, permessi, destinazione e mount ro con A2. Il processo verifica file regolare leggibile, non scrivibile e origine Spring | `SemanticEmptyStartTest` verifica assenza, precedenza, scrivibilità e riapertura. Sul banco ripetere da materiale ripristinato e attestare il mount effettivo |
| PostgreSQL esistente, owner DB e Semantic | Schema `ouf_sem`, storia Flyway, artefatti, audit e dati governati. Dati riservati, nessuna nuova tabella o password applicativa nel modello | Backup coerente dell'owner con ruoli, versioni ed estensioni, riferimento privato e protezioni previste per il sito | Ripristino isolato con privilegi separati e verifica di storia, estensioni, salute e dati prima della riapertura | Il test confronta storia e bozza tra due avvii. Il collaudo di recupero da backup rimane al responsabile DB |

## Ordine e verifica

1. Il provisioning prepara ruoli distinti, `pg_trgm` e `pgcrypto` in `public`.
   La fase protetta di migrazione applica le risorse Flyway esistenti in
   `ouf_sem` e registra versioni, checksum ed esito. Nessun predecessore richiesto.
2. Il ruolo applicativo legge storia e schema senza diritto di creazione in
   `ouf_sem`. Per la prova interna legge i dati e inserisce artefatto, revisione e
   audit. Il trigger V23 opera anche a batch disabilitato. Il suo `FOR SHARE`
   richiede `UPDATE` su almeno una colonna di ciascuna delle tabelle
   `semantic_artifact` e `artifact_revision`. La fixture lo limita rispettivamente
   ad `artifact_id` e `revision_id`. Servono anche `SELECT`, `DELETE` e `INSERT`
   su `revision_batch_term` e `SELECT` su `norm_v1_fold` per la normalizzazione.
   Prima della readiness, l'avvio verifica questi privilegi, la lettura della
   storia e delle tabelle di rilettura e ricerca DRAFT, compresi i riferimenti
   alle pubblicazioni, e l'inserimento su artefatti, revisioni e audit.
   Verifica anche la storia Flyway senza eseguire migrazioni. Una tabella o un
   privilegio richiesto mancante blocca l'avvio anche con storia valida.
3. Verificare `/actuator/health/liveness` e `/actuator/health/readiness`.
   La seconda sonda include il DB. Rileggere la bozza, cercarla come `DRAFT`
   e verificarne l'assenza tra gli `ACTIVE`. Il test usa i servizi interni.
   Nessuna evidenza di autorizzazione HTTP, esercizio o ripristino da backup
   deriva dalla sola esecuzione di queste prove.
4. Per R3 servono adapter e southbound Gateway, origine e percorsi espliciti,
   binding separato di `OUF_SCHEMA_GOV_CLIENT_SECRET_FILE`, identità workload,
   endpoint di token, attestazioni, firme, lease e supervisore qualificati
   prima del worker. Nessuna riattivazione automatica dal profilo base.

Eseguire `mvn -o -B -ntp "-Dtest=SemanticEmptyStartTest" test` con Java 21,
cache pronta, utenza di test non privilegiata sul filesystem e il PostgreSQL 17
usa e getta della suite. Il controllo della fixture richiede la possibilità
di creare database e ruoli isolati. Le identità temporanee vengono eliminate
alla fine di ciascun caso. Non collegare la suite ad archivi di servizio.
