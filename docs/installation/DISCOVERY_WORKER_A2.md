# Worker discovery al cutover A2

## Inventario prima dell'avvio di Java

Dopo la sospensione dei nuovi ingressi e la riconciliazione delle richieste in transito, eseguire la [query SQL di inventario](discovery-queue.sql) con una sessione PostgreSQL autorizzata in sola lettura. La SELECT restituisce una riga per richiesta, comprese quelle terminali e quelle in pausa. Conservare l'inventario nel perimetro operativo privato.

La tabella `ouf_sem.discovery_request` contiene l'ambito proprietario in `created_by_subject`. Per l'ingresso MCP è un identificatore derivato da issuer, tenant e subject verificati. Per l'API nativa è il subject. Le migrazioni V3, V11 e V12 non persistono un tenant separato. Per un inventario per tenant, correlare ciascun request ID con evidenza autorizzata del tenant all'ingresso. Conservare le righe prive di riscontro come **tenant non determinato**. Se il piano richiede di trattenerne una potenzialmente eseguibile, mantenere chiuso il cancello fino alla decisione umana sulla coda.

Leggere insieme `state` e `recovery_state`. Un job PENDING può essere in attesa o avere esaurito il budget. Un job RUNNING può tornare acquisibile alla scadenza del lease. La SELECT mostra tentativi, generazione, lease, prossimo tentativo e intervallo del budget della richiesta. L'ammissione effettiva verifica anche lo stato della dipendenza per ambito e provider. L'inventario fotografa la coda al momento della lettura.

## Configurazione del successore

Confronto con la baseline descritta nei report 04 §3 e 17. I valori operativi e i mount effettivi vanno confrontati privatamente con il profilo autorizzato prima del segnale di avvio. I default del modulo sono in [application.yml](../../src/main/resources/application.yml).

| Funzione | Baseline documentata e configurazione del successore |
|---|---|
| Avvio | Cambiare `OUF_DISCOVERY_WORKER_ENABLED` da `false` a `true` nella configurazione di creazione. Spring valuta la condizione all'avvio. |
| Poll | Conservare `OUF_DISCOVERY_WORKER_DELAY` (default 2 s dopo il termine del poll). Verificare che `ouf.semantic.discovery-worker.batch-size` valga 8 o usi il default 8 del costruttore. Il limite è configurabile fino a 32. L'esclusione dei poll concorrenti vale per istanza di worker. |
| Persistenza | Riutilizzare `OUF_SEM_DB_URL`, `OUF_SEM_DB_USER`, `OUF_SEM_DB_PASSWORD` e il relativo meccanismo di iniezione. Il successore deve accedere allo stesso PostgreSQL con schema Flyway `ouf_sem` fino a V12. |
| Provider | Conservare `OUF_SCHEMA_GOV_ENABLED=true`, `OUF_SCHEMA_GOV_GATEWAY_BASE_URL` HTTPS e le route approvate `OUF_SCHEMA_GOV_SEARCH_PATH` e `OUF_SCHEMA_GOV_FETCH_PATH`. I default delle route sono `/semantic-providers/schema-gov/sparql` e `/semantic-providers/schema-gov/fetch`. |
| Namespace del provider (D-065) | `ouf.semantic.providers.schema-gov.namespace-prefixes` deve coincidere con `provider.namespace_prefixes` del southbound. Il profilo di installazione fornisce la stessa lista a entrambi. Default di sviluppo `["https://w3id.org/italia/onto/"]`. Spring accetta una lista YAML oppure `OUF_SCHEMA_GOV_NAMESPACE_PREFIXES` con valori separati da virgole. Per prefissi che contengono virgole usare la lista YAML. |
| OAuth workload | Conservare `OUF_SCHEMA_GOV_GATEWAY_AUTH_ENABLED=true`, `OUF_SCHEMA_GOV_TOKEN_ENDPOINT` HTTPS, `OUF_SCHEMA_GOV_CLIENT_ID`, `OUF_SCHEMA_GOV_WORKLOAD_SCOPE` e `OUF_SCHEMA_GOV_CLIENT_SECRET_FILE`. Quest'ultima variabile contiene il percorso nel container del file credenziale. Il profilo nativo usa un mount in sola lettura con proprietario root, gruppo 10001 e modo 0440. |
| Token e TLS | Conservare gli eventuali override `OUF_SCHEMA_GOV_TOKEN_TIMEOUT`, `OUF_SCHEMA_GOV_TOKEN_REFRESH_SKEW` e `OUF_SCHEMA_GOV_TOKEN_MAX_BYTES` (default 5 s, 10 s e 32768 byte). Riutilizzare il truststore Java montato in sola lettura, la sua configurazione JVM, i nomi TLS e i binding di rete per issuer e Gateway. |
| Ingresso MCP | Per creare la richiesta di prova e rileggerla, preservare la configurazione IAM e di delega già autorizzata, incluso il file di chiave indicato da `ouf.semantic.discovery-delegation.key-file`. Questi binding servono all'ingresso. Il fetch usa la credenziale workload della riga OAuth. |

Il solo delta applicativo previsto è il flag worker, a condizione che i prerequisiti del provider corrispondano al profilo. Il cambio ENV modifica l'impronta della configurazione e richiede la nuova autorizzazione operativa del profilo successore descritta nel report 17. La qualifica di repository usa risposte Gateway sintetiche. La prova sul successore deve rileggere stato SUCCEEDED, URI nel namespace approvato e provider `SCHEMA_GOV_IT` per lo stesso request ID.

## Esiti della discovery

All'avvio Semantic richiede da 1 a 32 prefissi IRI assoluti distinti, lunghi al massimo 2.048 caratteri e terminanti con `/` o `#`. Un URI deve iniziare con uno dei prefissi e avere almeno un carattere aggiuntivo. Il confronto è letterale e distingue maiuscole e minuscole.

Dopo la search, il worker esamina gli URI distinti in ordine di ranking. I soli GET obbligatori inviati consumano il limite dei tentativi, pari a tre volte `max-candidates`. Una descrizione valida occupa un posto candidato. Lo stato espone i conteggi del tentativo pubblicato in `excludedCandidates`.

| Codice | Quando aumenta |
|---|---|
| `CANDIDATE_NAMESPACE_EXCLUDED` | Semantic salta il GET di una descrizione o di una provenienza fuori namespace. Le righe duplicate della search contano una volta. Un link di provenienza condiviso conta una volta per tentativo. Le richieste storiche espongono zero. |
| `CANDIDATE_FETCH_DENIED` | Il GET della descrizione riceve 400, 404, 406, 409, 410, 414, 422 o 451. Per esempio, il Gateway rifiuta il namespace oppure la risorsa è assente. |
| `CANDIDATE_RDF_INVALID` | Il parser rifiuta il contenuto RDF ricevuto. |
| `CANDIDATE_RDF_BOUND` | Il parser riceve un contenuto vuoto o oltre il proprio limite di dimensione. |

Il worker prosegue con gli altri URI. Un 4xx sul GET facoltativo di un’ontologia collegata da `rdfs:isDefinedBy` può lasciare `ONTOLOGY_PROVENANCE_UNAVAILABLE` sul candidato. La richiesta può terminare `SUCCEEDED` con `candidateCount` pari a zero.

Un 429 sulla search o sul GET obbligatorio produce `SEM_DISCOVERY_RATE_LIMITED`. Durante `RETRY_WAIT`, `nextAttemptAt` rispetta il massimo tra il backoff con jitter e il `Retry-After` valido, in secondi o come data HTTP. Un header malformato conserva il blocco del recupero automatico. Un 429 sulla sola provenienza facoltativa lascia un gap sul candidato. I 5xx transitori e i timeout su operazioni obbligatorie espongono `SEM_DISCOVERY_PROVIDER_FAILED`.

La migrazione V18 aggiunge il contatore dei fetch respinti, inizializzato a zero, e conserva la funzione di pubblicazione usata dalla 1.0.2. V28 sostituisce la riapertura legata alla versione del worker con una decisione operatore.

### Capacità condivisa della discovery

Il profilo `ouf.semantic.discovery-capacity` identifica l’installazione e il provider logico nel database owner condiviso dalle repliche. La chiave predefinita `default` identifica l’installazione nel suo database dedicato. Il job conserva in `discovery_request` budget e scadenza assoluta. Ogni search o GET acquisisce la capacità corrente dell’installazione.

| Parametro | Default | Valori ammessi |
|---|---|---|
| `installation-id`, `logical-provider-id`, `profile-version` | `default`, `SCHEMA_GOV_IT`, `1` | Da 1 a 64 caratteri ASCII. Il primo è alfanumerico. Sono ammessi anche punto, trattino e underscore dopo il primo carattere. |
| `ProviderSlots` (`provider-slots`) | 1 | 1 per soggetto e provider |
| `InstallationProviderInFlight` (`installation-provider-in-flight`) | 1 | Da 1 a 32 per installazione e provider logico |
| `slot-max-seconds` | 60 s | Da 1 a 120 s, entro la lease residua dell’owner |
| `slotWaitMaxSeconds` (`slot-wait-max-seconds`) | 30 s | Da 1 a 120 s, ulteriormente limitati dalla lease |
| `reconciliation-timeout-seconds` | 300 s dalla prenotazione | Dalla durata massima dello slot a 86.400 s |

La prenotazione precede ogni search e GET, compreso quello della provenienza facoltativa. La conclusione con esito noto libera la cella. Un timeout di trasporto con esito remoto incerto la lascia occupata. Il worker riconcilia le celle durante il polling, anche a coda vuota. Una cella scaduta si libera quando esiste un esito noto per il suo identificatore di prenotazione o quando è trascorso il timeout configurato. Dimensionare quel timeout in base alla durata massima degli invii nel percorso del provider.

Alla prima contesa PostgreSQL registra un intento per l’invio e assegna un ticket crescente sotto il lock della capacità. L’ordine di arrivo è quello di registrazione in questo punto comune alle repliche. Il primo ticket valido acquisisce la prossima cella libera. Il worker mantiene i candidati già scaricati e ripete il controllo dopo 50–60 ms con jitter, a connessione rilasciata. Ogni controllo rivalida le generazioni dell’owner. La scadenza dell’intento è il minimo tra l’inizio dell’attesa più `slotWaitMaxSeconds` e la scadenza effettiva dell’owner meno `slotMaxSeconds`. Una cella già libera resta utilizzabile entro la lease residua. Con uno slot massimo di 120 s e una lease di 120 s, la prima contesa esaurisce subito il margine.

Alla scadenza il job passa in `RETRY_WAIT / SEM_DISCOVERY_PROVIDER_SLOT_BUSY`, con ripresa dopo il ritardo `slot-retry` e il jitter del profilo, entro la scadenza assoluta. La generazione cambia al claim successivo. Il tentativo sospeso conserva il proprio conteggio, anche al tentativo 128. Lo slot negato lascia aperto il tentativo provider senza registrarne un esito. Dopo questo timeout il worker ricalcola la ricerca e i contatori 55k registrano gli eventuali reinvii fisici.

**Cambio governato di capacità (D-091).** Distribuire una versione inedita modificando un limite alla volta. Le versioni sono identificatori opachi. La prima registrazione sotto il lock di capacità determina il loro ordine. Verificare che la versione corrente sia registrata prima di avviare il cambio successivo.

1. Il worker blocca le righe di lease del job e della dipendenza, poi la riga di capacità dell’adapter. Registra i limiti immutabili della versione presentata e individua l’ultima registrata.
2. Se la versione cambia, tutti i richiedenti accodano l’invio finché le celle della versione corrente risultano chiuse. Nel drenaggio rientrano `RESERVED`, `IN_FLIGHT` e `UNCERTAIN`, secondo le scadenze originarie della prenotazione.
3. A celle drenate, la transazione aggiorna il puntatore di versione e applica la FIFO. Anche un worker che presenta una versione precedente già registrata usa i limiti correnti. Per ripristinare limiti precedenti, distribuirli con una versione inedita.

Un cambio di identità di installazione o provider logico, oppure limiti diversi per la stessa versione, produce `DRIFT`. Il job registra `BLOCKED / DISCOVERY_CAPACITY_CONFIG_DRIFT`. L’uscita è `OPERATOR` per verificare il binding e correggere la configurazione delle repliche.

Durante il backoff, il job conserva la titolarità logica della coppia soggetto-provider. Un 429 sulla provenienza facoltativa consente di pubblicare le descrizioni già acquisite e imposta il backoff sulla dipendenza. Un worker Semantic 35 può continuare a usare le funzioni precedenti sullo schema V27. Il tetto condiviso diventa verificabile per l’intera installazione dopo il drenaggio dei worker precedenti e dei loro invii.

Actuator espone `slotOccupancy` (celle occupate, incerte incluse), `slotWaits` (una contesa per intento di invio, incluso il drenaggio), `slotUncertain` (prenotazioni incerte aperte) e `slotAcquisitionSeconds` (tempo medio delle acquisizioni riuscite, dal primo controllo alla concessione, inclusa l’attesa). Sono aggregati del database con il prefisso `ouf.semantic.discovery.`.

Gli errori della ricerca e i guasti del canale durante i fetch obbligatori seguono la politica di recupero del provider. Timeout, indisponibilità, 408, 429 e 5xx transitori consumano il budget. Il 501, il 505, il 506 e il 511 sono errori deterministici. Gli errori di autorizzazione, custodia, integrità e classe ignota restano bloccanti. Il 400 che raggiunge il worker apre un incidente `PROVIDER_REQUEST_REJECTED` e la richiesta espone `SEM_DISCOVERY_PROVIDER_CONFIGURATION_REQUIRED` con il messaggio per l’utente. Il 400 limitato alla descrizione di un singolo candidato conserva l’esclusione di quel candidato.

## Recupero operativo V28

Il profilo `ouf.semantic.discovery-recovery` usa un budget predefinito di un’ora per job e per episodio di dipendenza. Il limite operativo più breve riduce il tempo di attesa davanti a un servizio di ricerca interattivo. Durata del tentativo e tempo trascorso durante i riavvii consumano lo stesso budget.

| Proprietà | Default | Uso |
|---|---|---|
| `budget` | `1h` | Durata per job e per episodio, fino a 24 h |
| `max-attempts` | `128` | Tentativi per job e per episodio, fino a 128 |
| `backoff-steps` | `5s,15s,60s,300s,900s` | Sequenza crescente, con ripetizione dell’ultimo valore |
| `backoff-cap` | `15m` | Limite dell’attesa locale, comprensivo di jitter |
| `jitter` | `0.2` | Jitter positivo, da 0 a 0,2 |
| `worker-lease` | `2m` | Durata massima per claim, ulteriormente limitata dal budget residuo |
| `slot-retry` | `1s` | Rinvio del tentativo sospeso per contesa dello slot |
| `operations-tenant` | vuoto | Tenant IAM degli operatori di installazione, impostabile con `OUF_SEM_DISCOVERY_OPERATIONS_TENANT` |
| `operator-role` | vuoto | Ruolo IAM esterno autorizzato alla ripresa, impostabile con `OUF_SEM_DISCOVERY_OPERATOR_ROLE` |
| `operations-max-rows` | `100` | Limite del riepilogo operativo |

Le durate del profilo sono secondi interi positivi. `Retry-After` prevale sul cap locale e rimane un vincolo anche per la ripresa operatore. Se l’attesa eccede il budget, la dipendenza va in `PAUSED_EXHAUSTED` senza programmare un altro tentativo. I budget già iniziati conservano le scadenze. V28 persiste il limite assegnato al job e alla dipendenza. Una dipendenza `BLOCKED` o `PAUSED_EXHAUSTED` si riprova da sola: trascorsi `backoff-cap` dall’ultimo errore e l’eventuale `Retry-After`, la prima nuova ricerca di quella persona riapre la dipendenza con una nuova generazione e il fornitore riceve al più un ciclo completo di quella ricerca (fino a 4 chiamate). Il successo chiude l’incidente, un altro errore fa ripartire l’attesa. Un `Retry-After` oltre l’orizzonte rappresentato si verifica una volta al giorno. `nextAttemptAt` del riepilogo espone quando. La decisione dell’operatore serve solo ad anticipare. Le ricerche già terminate non si riaprono: la persona ripete la ricerca.

### Contratto Semantic per MCP

- `GET /api/semantic/v1/operations/discovery?limit=N` richiede la capability IAM `ouf.semantic.discovery.operations.read`. Restituisce `{dependencies, truncated}` con una fotografia delle dipendenze osservate e degli eventuali incidenti aperti per dipendenza. L’ordine privilegia `BLOCKED`, `PAUSED_EXHAUSTED` e gli altri incidenti aperti. Ogni riga include `dependencyId`, `providerId`, `state`, `generation`, tentativi e tempi. `openIncident` include `incidentId`, codice sicuro, tempi, tentativi e `operatorRecoveryAllowed`. `retryNotBefore` espone l’eventuale vincolo del provider e `retryHoldIndefinite` segnala un valore oltre l’orizzonte rappresentato. Il read model è per gli operatori dell’installazione e omette subject del chiamante, intento, credenziali, risposte del provider e motivazioni delle decisioni. Una lista troncata o un errore del produttore va esposto come copertura parziale nell’aggregato.
- `POST /api/semantic/v1/operations/discovery/incidents/{id}:resume` richiede `ouf.semantic.discovery.operations.resume`, un principal IAM `HUMAN` e il ruolo esterno configurato. Il corpo contiene `expectedGeneration` dalla riga del riepilogo e `reason` testuale da 1 a 512 caratteri dopo validazione. Usare una motivazione operativa priva di segreti. La risposta 200 contiene `incidentId`, `expectedGeneration` e `sessionId`. Lo stesso principal con gli stessi argomenti ottiene la stessa ricevuta. Un conflitto di generazione, una decisione concorrente diversa, un incidente non recuperabile o un vincolo `Retry-After` ancora attivo restituiscono 409. L’assenza di autorità restituisce 403.
- La decisione registra autore, issuer, tenant, riferimento IAM, richiesta precedente se disponibile, motivazione, vecchi tentativi/scadenza e nuovi limiti. Incrementa la generazione e riporta la dipendenza a `HEALTHY` con tentativi a zero e scadenza vuota. Il primo nuovo tentativo avvia il budget approvato. L’incidente resta aperto fino a una risposta riuscita del provider. Una nuova versione del worker da sola conserva il blocco. Per verificare la ripresa si invia una nuova discovery con una nuova chiave di idempotenza e si consulta il suo esito. Le richieste terminali restano consultabili con le chiavi originali.
- L’integrazione MCP passa da Gateway e deve sottoporre a THS l’identità dell’incidente, la generazione attesa, la motivazione e l’effetto sul budget. Dopo conferma usa il principal HUMAN della decisione e il grant corrente. La futura integrazione deve legare una prova THS verificabile al comando e al relativo audit. Il POST attuale è il comando nativo HUMAN di Semantic e accetta solo un’identità e un grant verificati lato owner. L’aggregazione MCP, la consegna alert e i checkpoint di consultazione sono fuori da questo contratto.


V28 conserva le firme SQL dei worker precedenti e lo storico fino a V27. Le firme senza parametri di profilo leggono la configurazione di compatibilità V28. Il worker aggiornato usa il profilo applicativo anche alla chiusura dello slot. La migrazione conserva l'ID e il codice dell'incidente 400, archivia la scadenza precedente e mantiene il limite temporale registrato da un eventuale probe transitorio V15. Una decisione di ripresa conserva anche il codice dell'episodio precedente.

La prova di rilascio usa una base T2 con V27 applicata, una dipendenza bloccata e un incidente 400 aperto. Dopo il rollout si verificano i grant, lo snapshot operativo e la ripresa con Gateway. Il collegamento della decisione alla prova THS appartiene all'integrazione MCP.

### Misure della quota

Actuator espone le misure con il prefisso `ouf.semantic.discovery.`. Ogni replica legge lo stesso totale PostgreSQL dei job conservati. Per ottenere il totale del database da più repliche, selezionare una sola serie per misura e coppia di etichette. La copertura inizia con la prima esecuzione del worker strumentato sullo schema V24.

| Misura | Evento contato |
|---|---|
| `searchSent`, `getSent` | Il client HTTP accetta l'invio della search o del GET, comprese le richieste che terminano in timeout. |
| `getExcluded` | Il filtro evita il GET di una descrizione o di una provenienza. Un nuovo tentativo può evitare di nuovo lo stesso GET. |
| `getUseful` | Prima descrizione accettata dal parser o prima proiezione di provenienza utilizzabile e non vuota per la risorsa nel job. |
| `getRepeated` | Ogni GET dopo il primo per la stessa risorsa nello stesso job. Un retry riuscito può aumentare anche `getUseful`. |
| `http429` | Risposta 429 osservata, anche sulla provenienza facoltativa. Le etichette sono `route=search\|fetch` e `origin=APISIX\|UPSTREAM\|UNKNOWN`. In assenza di una verifica autenticata del salto produttore, l'origine è `UNKNOWN`. |
