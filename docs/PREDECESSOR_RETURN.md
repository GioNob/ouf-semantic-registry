# Ritorno al predecessore Semantic (D-080)

Il job `predecessor-return` di `module-ci.yml` verifica il ritorno del predecessore Semantic sui dati del candidato. Su pull request, l'artefatto governato diventa disponibile solo dopo il superamento del job. Il risultato vale per la coppia di image ID registrata nel riepilogo della run.

## Identità delle immagini

| Riferimento | Origine |
|---|---|
| Commit del predecessore | Default `ffa81696d91c917e8d81a4762888cc4da3ae8196` (Semantic #75, V26). Input manuale `predecessor`. |
| Run del predecessore | Default `46394630601`, che ha prodotto l'archivio di rilascio `semantic-registry-governed-image-46394630601`. Input manuale `predecessor_run`. |
| Image ID del predecessore | Default `sha256:6fdacf8def465ee7188b636c4c74967cfe5de7d19f143d18395c6b7648dba025`. Input manuale `predecessor_image_id`. |
| Candidato | Archivio trasferito da `container-smoke` nella stessa run. La revisione OCI deve corrispondere al checkout testato, incluso il merge di prova per le PR. |

Per ciascun pin il workflow usa l'input manuale, se presente, o il default. Quando cambia il predecessore, aggiornare insieme commit, run e image ID con i riferimenti del rilascio. Il job verifica repository, commit revisionato, albero Git, SHA-256 dell'archivio e revisione OCI. Avvia le immagini per ID. Un pin malformato, un archivio scaduto o una discordanza d'identità fa fallire il gate prima delle prove applicative. La disponibilità dell'archivio va verificata per tutta la permanenza del predecessore in esercizio. La retention corrente dell'artefatto governato è di 14 giorni.

## Sequenza della prova

| Fase | Operazioni ed evidenza richiesta |
|---|---|
| Predecessore su V26 | Flyway applica le migrazioni del JAR a PostgreSQL 17 vuoto. Il worker scopre `MultiplePointOfInterest`. Seguono adozione, validazione, review, approvazione HUMAN tramite THS e pubblicazione. |
| Candidato su V32 | Il driver verifica che a flag spenti la coda sia vuota e inserisce una notifica sospesa, una prova CODELIST e un checkpoint CSV con pagina sintetica. Il driver esercita i batch di review e pubblica il DATATYPE `Recapito`, un vocabolario, un concetto e la VALUE_MAP `CodiciServizio` con una colonna sorgente. Verifica le schede HUMAN e gli SHA-256 delle definizioni. La pubblicazione della classe OntoPiA `PointOfInterest` crea un set cumulativo. Un job discovery dedicato esaurisce il proprio budget al primo HTTP 429 con `Retry-After` superiore all’orizzonte rappresentabile. |
| Ritorno su V32 | Si confrontano la notifica, la prova, i byte della pagina, la sessione, il budget e il cursore. Riparte lo stesso container del predecessore sullo stesso database. Il driver verifica stato, replay idempotente e pagina vuota del job discovery esaurito, i vincoli sui batch di review e le letture di DATATYPE, VALUE_MAP, vocabolario, concetto e delle due classi. |
| Scritture e retry dopo il ritorno | Il predecessore ripete l’adozione del candidato, ritrova la pubblicazione attiva, scopre `POIState` e ripete adozione e review. I retry devono ritrovare la revisione e la challenge originarie. Il controllo finale richiede tre ricevute di adozione, dieci challenge e una mappa attiva con la colonna sorgente conservata. Verifica anche che la revisione di `POIState` creata dal predecessore abbia il termine locale nell’indice V23. |

Il candidato espone `nextAttemptAt: null` per il job esaurito. Il predecessore V26 legge il valore finito di compatibilità, pari alla scadenza del budget. In entrambe le fasi SQL verifica un solo tentativo, l’incidente aperto e il vincolo persistito in `retry_not_before`, senza un nuovo tentativo pianificato.

L'esecutore usa Flyway e il driver JDBC estratti da ciascuna immagine. Ogni migrazione e la rispettiva riga di storia sono scritte in una transazione. La prova confronta le righe versionate di `ouf_sem.flyway_schema_history` prima e dopo le fasi applicative, richiede le versioni da V1 a V32 e verifica nome dello script, presenza del checksum ed esito positivo per V19–V32. Un solo container PostgreSQL conserva i dati per tutte le fasi.

## Readiness e isolamento

Ogni avvio dell'applicazione usa `SPRING_FLYWAY_ENABLED=false`. Il driver richiede HTTP 200 e `status=UP` sia da `/actuator/health/readiness` sia da `/actuator/health/cutover`. Il gruppo di cutover comprende `livenessState,readinessState,db`. Se la readiness del predecessore fallisce al ritorno, il job si ferma prima delle letture e delle nuove scritture. Registrare in **Domande aperte** la fase, le versioni, lo stato osservato e l'eventuale rifiuto di migrazioni future.

Dopo l'acquisizione degli artefatti e delle immagini di supporto sul runner GitHub, i processi della prova condividono soltanto il loopback di un namespace Docker con rete `none`. Il provider serve i file OntoPiA versionati usati da `OntopiaPublicationRuntimeTest`. Le immagini Semantic eseguono il worker e le API di produzione. Il driver usa ricevute HMAC, un issuer TLS e un'identità HUMAN distinta per il reviewer, con chiavi e grant temporanei della fixture. L'accesso a VPS, IAM e provider operativi è escluso.

## Evidenza per la review

Il riepilogo del job registra image ID, identità PostgreSQL, ultime migrazioni e fasi superate. Il log dello scenario riporta gli ID delle revisioni pubblicate. Per qualificare il ritorno occorre una run verde con entrambi i pin del rilascio e l'ultima fase completata. Questo documento descrive la prova da eseguire in CI.
