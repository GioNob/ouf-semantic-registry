# OUF — Manuale di installazione e bootstrap

Versione iniziale: 2026-09-18  
Stato: WORKING DRAFT  
Ambito: installazione multi-Ente / environment binding / bootstrap piattaforma

## 1. Regola di governo

Questo manuale è la fonte operativa versionata per installare e avviare OUF su infrastrutture reali.

Ordine di autorità:
1. Reality Baseline Package / PET vigenti;
2. Cross-Module Alignment Matrix;
3. questo manuale di installazione;
4. runbook specifici di modulo.

Se questo manuale diverge dai PET, prevalgono i PET e il manuale deve essere aggiornato.

Il manuale deve essere aggiornato nello stesso incremento che modifica:
- DNS o hostname;
- IAM / realm / client / scope;
- TLS / CA / certificati;
- endpoint pubblici o interni;
- database, storage o object store;
- reti Docker/Kubernetes;
- secret layout;
- ordine di bootstrap;
- acceptance gates;
- rollback o disaster recovery.

## 2. Principi di industrializzazione

### 2.1 Lifecycle della configurazione di installazione

Le revisioni di InstallationConfiguration sono evidence immutabile: una revisione già persistita non si modifica in place.

Ogni tentativo di configurazione produce una nuova revision:
- `VALIDATED` se supera i controlli previsti per quella fase;
- `REJECTED` se fallisce, con findings persistiti.

I tentativi rifiutati non vengono cancellati: restano come evidence di bootstrap.

Activation, supersession, rollback e revocation sono eventi di lifecycle separati e append-only.

Il puntatore ACTIVE può cambiare, ma il payload della revision non cambia mai.

Il rollback non significa “riscrivere” una vecchia configurazione: significa riattivare una revision precedente già validata, registrando un evento `ROLLBACK_ACTIVATED`.



OUF non deve contenere hostname, domini, IP, realm, endpoint o coordinate infrastrutturali specifici di un Ente hardcoded nel codice.

Ogni installazione deve produrre una Installation Configuration versionata e validata.

La configurazione environment-specific deve:
- essere raccolta durante bootstrap;
- essere validata prima dell'attivazione;
- essere revisionabile;
- avere checksum/versione;
- supportare rollback;
- separare rigorosamente configurazione e segreti;
- essere proiettata ai moduli, senza ricostruzioni autonome da convenzioni implicite.

I segreti non devono comparire in:
- Git;
- log;
- output di comandi;
- documentazione;
- bundle di configurazione non protetti.

## 3. Bootstrap della piattaforma

Il bootstrap OUF deve diventare un Installation Bootstrap Wizard, non solo una creazione dell'amministratore.

### 3.1 Dati minimi da raccogliere

Identità installazione:
- organizationId / tenantId;
- nome Ente;
- environment: dev / test / staging / production;
- installationId;
- timezone;
- eventuale dominio base gestito dall'Ente.

IAM:
- issuer host;
- realm;
- admin HUMAN iniziale;
- policy per Device Flow / MFA;
- client workload richiesti;
- audience Gateway;
- scope bootstrap e scope permanenti;
- eventuale CA aziendale.

Gateway:
- hostname pubblico API;
- hostname pubblico IAM;
- endpoint amministrativi interni;
- policy di esposizione;
- timeout / request limits / rate limits.

Networking:
- backend network;
- edge network;
- control-plane network;
- service discovery strategy;
- policy che vieta esposizione diretta dei moduli interni.

Persistence:
- PostgreSQL host/service;
- database per modulo;
- object storage;
- filesystem persistente;
- backup target;
- retention.

Secrets:
- secret store strategy;
- file mount paths o secret references;
- ownership UID/GID;
- rotation policy.

Observability:
- metrics endpoint;
- log sink;
- alert destination;
- incident retention.

### 3.2 Output del bootstrap

Il bootstrap deve produrre:
- InstallationConfiguration revision;
- checksum;
- stato VALIDATED / ACTIVE;
- secret references separati;
- projection per Gateway/Caddy;
- projection per MCP;
- projection per Source Onboarding;
- projection per Ingestion;
- projection per Semantic Registry;
- projection per UDP;
- acceptance report;
- rollback reference.


### 3.3 Validazione dell'ambiente reale

Una configurazione sintatticamente valida non può essere attivata solo perché i campi sono presenti.

Prima dell'activation deve esistere evidence environment `PASS` prodotta dal contesto di rete del deployment.

Il validation engine deve verificare almeno:
- risoluzione DNS dell'issuer IAM;
- risoluzione DNS dell'API Gateway;
- HTTPS/TLS dell'issuer;
- OIDC discovery;
- corrispondenza esatta tra issuer configurato e campo `issuer` restituito dalla discovery;
- corrispondenza esatta tra token endpoint configurato e `token_endpoint` pubblicato dalla discovery;
- HTTPS/TLS del Gateway pubblico;
- reachability TCP di PostgreSQL;
- reachability dello storage quando applicabile.

Ogni esecuzione del validator è append-only e produce risultati strutturati.

La regola è **latest-result-wins**:
- nessuna environment validation -> activation vietata;
- ultimo risultato `FAIL` -> activation vietata anche se un controllo precedente era PASS;
- ultimo risultato `PASS` -> l'activation può proseguire agli altri gate.

Un HTTP `404` sulla root dell'API può essere un PASS di reachability/TLS quando la root non è una route applicativa: il validator deve distinguere reachability da semantica della singola capability.

### 3.4 Projection runtime

I moduli non devono ricostruire autonomamente gli endpoint a partire da nomi convenzionali.

Una revision VALIDATED deve poter produrre projection deterministiche.

**Caddy projection**
- backend network;
- edge network;
- issuer host;
- API host;
- OIDC discovery URL.

**Gateway projection**
- issuer URL;
- audience richiesta;
- API base URL;
- internal service reference.

**MCP projection**
- endpoint token OIDC;
- client id workload MCP;
- generic governed Gateway execution endpoint;
- endpoint PolicyBundle;
- endpoint recovery;
- reference al client secret;
- reference alla fingerprint key.

Le projection non devono contenere password, client secret, bearer token o key material.

## 4. Piano DNS

Il numero di record DNS deve derivare dalle superfici pubbliche effettivamente abilitate, non da domini hardcoded.

### 4.1 Record minimi obbligatori

Per l'installazione OUF attuale il minimo architetturale è di **2 record A/AAAA pubblici**:

| Funzione | Host logico | Tipo | Destinazione | Obbligatorio | Note |
|---|---|---|---|---|---|
| IAM / OIDC issuer | `<issuer-host>` | A/AAAA | IP/VIP edge OUF | sì | Deve coincidere esattamente con il claim OIDC `iss`; TLS obbligatorio |
| API Gateway / MCP northbound | `<api-host>` | A/AAAA | IP/VIP edge OUF | sì | Termina TLS su reverse proxy / ingress e inoltra verso Gateway |

Esempio di laboratorio, non normativo:
- `auth.ouf-lab.it`
- `api.ouf-lab.it`

Questi nomi non devono comparire come default nel software.

### 4.2 Record opzionali

Possono essere richiesti in base al deployment:
- `<staging-host>` per ambiente staging separato;
- hostname UI/THS;
- hostname observability;
- hostname object storage pubblico;
- hostname DR;
- record CNAME verso load balancer gestiti.

Ogni record opzionale deve avere:
- owner;
- finalità;
- esposizione;
- TLS policy;
- lifecycle;
- acceptance test.

### 4.3 Regole DNS

- Nessun modulo interno deve dipendere da hairpin NAT verso l'IP pubblico quando esiste un percorso interno governato.
- Se un workload deve usare lo stesso hostname pubblico per preservare TLS/SNI/issuer semantics, la rete interna deve risolvere quel nome verso il reverse proxy interno mediante DNS/service alias dichiarativo.
- Vietati workaround permanenti `--add-host` per singolo consumer.
- Ogni hostname deve essere verificato sia da rete esterna sia dalla rete backend.
- DNS TTL deve essere esplicito e documentato.
- DNSSEC è raccomandato quando supportato dall'Ente, ma non sostituisce TLS.

### 4.4 Acceptance DNS

Per ogni hostname pubblico:
- risoluzione autoritativa corretta;
- risoluzione da resolver pubblico;
- risoluzione da host;
- risoluzione da backend workload;
- TLS certificate valido;
- SNI corretto;
- reverse proxy verso il target previsto;
- nessuna esposizione diretta del modulo interno.

## 5. TLS e reverse proxy

Caddy/Ingress è il boundary TLS pubblico.

Regole:
- i moduli interni non devono pubblicare porte host salvo esplicita necessità governata;
- IAM e API Gateway devono essere raggiunti tramite hostname configurati dall'installazione;
- i certificati devono essere validi per gli hostname effettivi;
- il percorso interno deve preservare hostname e SNI dove richiesto;
- rollback del reverse proxy deve essere disponibile prima dello switch.

## 6. IAM

L'issuer OIDC è configurazione dell'installazione.

Il bootstrap deve:
- creare o validare il realm;
- creare l'admin HUMAN;
- creare i client workload;
- configurare audience;
- configurare tenant claim;
- configurare actor type;
- assegnare scope iniziali;
- pubblicare la prima PolicyBundle;
- chiudere il bootstrap latch;
- rimuovere scope bootstrap temporanei.

I token workload devono essere rinnovabili automaticamente; non si persistono access token short-lived in file env.

## 7. Secret management

I segreti devono essere conservati fuori dal repository.

Ogni secret deve avere:
- path/reference;
- owner UID/GID;
- mode;
- consumer;
- rotation policy;
- acceptance test di leggibilità dal solo consumer previsto.

Esempi di categorie:
- DB password;
- Keycloak client secret;
- fingerprint/HMAC key;
- object storage secret;
- APISIX admin key.

## 8. Database e migration

Prima di avviare un modulo:
- database presente;
- ruolo corretto;
- migration applicate;
- ownership e grant verificati;
- backup/restore policy definita.

Le application process non devono inventare schema o bypassare il ruolo di migration quando il PET prevede un migration role separato.

## 9. Ordine di bootstrap / avvio

Ordine iniziale di riferimento:
1. rete / storage persistente;
2. PostgreSQL;
3. Keycloak / IAM;
4. reverse proxy / TLS;
5. Source Onboarding / Authorization registry;
6. prima PolicyBundle;
7. Gateway control plane;
8. MCP Server;
9. Semantic Registry;
10. Ingestion Runtime;
11. UDP / Object Resolution;
12. UI / THS;
13. observability;
14. acceptance end-to-end.

L'ordine può essere raffinato, ma ogni deviazione deve essere documentata.

## 10. Acceptance minima installazione

Prima dell'attivazione devono inoltre essere verificati:
- revision persistita con checksum SHA-256;
- validation state `VALIDATED`;
- assenza di secret values nel payload;
- lifecycle event di activation registrato;
- possibilità di rollback a una revision precedente validata;
- impossibilità di attivare revision `REJECTED` o `REVOKED`.



Un'installazione non è ACTIVE finché non sono verdi almeno:
- DNS;
- TLS;
- issuer discovery;
- admin HUMAN login;
- workload token issuance;
- PolicyBundle fetch;
- Gateway reachability;
- MCP bootstrap;
- module health/readiness;
- database persistence;
- restart acceptance;
- rollback acceptance;
- test negativo senza token;
- test negativo con audience/scope errati;
- audit/correlation smoke.

## 11. Rollback

Ogni switch deve preservare:
- configurazione precedente;
- container/image precedente o deployment revision;
- DB migration compatibility;
- secret references precedenti quando consentito;
- procedura di restore documentata.

## 12. Stato corrente del laboratorio OUF

Questa sezione documenta il lab corrente senza trasformarlo in default di prodotto.

- VPS: Netcup
- edge IP lab: `<edge-ip>` (valore dell'installazione, non pubblicato: D-058)
- IAM hostname lab: `auth.ouf-lab.it`
- API hostname lab: `api.ouf-lab.it`
- backend network: `ouf-backend`
- edge network: `ouf-edge`
- Gateway control network: `ouf-gateway-control`
- Caddy: TLS / reverse proxy boundary
- APISIX: Gateway runtime interno
- Keycloak realm lab: `ouf`

Questi valori sono evidence dell'installazione corrente e non devono diventare costanti applicative.

## 13. TBD — MUST BE RESOLVED

Prima di dichiarare il bootstrap industrializzato completo devono essere definiti:
- browser bootstrap wizard;
- secret reference model;
- CA enterprise handling;
- HA/LB topology;
- backup/restore contract;
- observability bootstrap;
- unattended/headless bootstrap mode;
- export/import install profile;
- upgrade workflow tra versioni OUF.

## 14. Change control

Ogni PR che cambia installazione o deployment deve verificare se questo manuale necessita aggiornamento.

Checklist obbligatoria:
- cambia DNS? aggiornare §4;
- cambia endpoint? aggiornare §3/§5;
- cambia IAM? aggiornare §6;
- cambia secret? aggiornare §7;
- cambia DB/migration? aggiornare §8;
- cambia ordine di avvio? aggiornare §9;
- cambia acceptance? aggiornare §10;
- cambia rollback? aggiornare §11.


### 14.1 Registro D-065 per la consultazione Semantic a lotti (D-090 T1)

La capability interna `ouf.semantic.search.batch` per la ricerca a lotti nel pubblicato è attiva per default
tramite `application.yml`. Le variabili `OUF_SEM_PUBLISHED_BATCH_*` sovrascrivono i valori di produzione.
Impostare `OUF_SEM_PUBLISHED_BATCH_ENABLED=false` per disattivare la rotta.

| Parametro del contratto | Proprietà sotto `ouf.semantic.published-batch` | Variabile d'ambiente | Intervallo | Default di produzione |
|---|---|---|---|---|
| Attivazione della rotta | `enabled` | `OUF_SEM_PUBLISHED_BATCH_ENABLED` | booleano | `true` |
| `batchMaxIntents` | `max-intents` | `OUF_SEM_PUBLISHED_BATCH_MAX_INTENTS` | 1–64 | 64 |
| `batchMaxHits` | `max-hits` | `OUF_SEM_PUBLISHED_BATCH_MAX_HITS` | 1–8 | 3 |
| `batchMaxRequestBytes` | `max-request-bytes` | `OUF_SEM_PUBLISHED_BATCH_MAX_REQUEST_BYTES` | 1–65.536 | 65.536 |
| `batchMaxResponseBytes` | `max-response-bytes` | `OUF_SEM_PUBLISHED_BATCH_MAX_RESPONSE_BYTES` | 1–262.144 | 262.144 |

Per la tracciabilità PET (D-082), la CI di modulo (`module-ci.yml`, job `java21-postgresql17`,
`mvn clean verify`) esegue `SemanticConsultationTest` per l'attivazione di D-090 T1 senza profilo `dev`,
la disattivazione e l'override del limite degli intenti.

La rotta riceve la busta JSON UTF-8 inoltrata dal Gateway. Il limite di ingresso comprende i metadati di dispatch.
Con `Content-Encoding: gzip` il limite si applica al JSON decompresso e la ricevuta autentica i byte gzip inoltrati.
La risposta usa il minore fra il limite locale e il `MaxResultBytes` ricevuto nella busta firmata.
Per il bundle IAM registrare il descrittore batch con operazione `READ`, attore `HUMAN` e scope richiesto
`ouf.semantic.search`. L'owner verifica entrambi i grant, batch e ricerca pubblicata, per il tenant e per
l'UUID dell'artefatto su `semantic.artifact`. Riutilizza issuer, audience, workload e riferimento alla chiave
della delega di lettura singola. Confrontare i limiti effettivi dei tre moduli prima di usare la rotta.

Da V23 la SELECT del lotto cerca per tipo, lingua e termine nella tabella derivata
`ouf_sem.revision_batch_term`. Semantic mantiene i termini nella transazione della revisione.
Le richieste usano ICU4J 75.1 e il database PostgreSQL 17 UTF-8 usa NFC, i mapping di case folding
e i caratteri White_Space di `norm-v1`. La regola di ranking e i limiti della rotta restano quelli di T1.

**Registro archivi D-065 · SEM-51O-01.** Il backup del database Semantic comprende
`ouf_sem.norm_v1_fold` (dati Unicode versionati dalla migrazione) e `ouf_sem.revision_batch_term`
(proiezione di etichette e nomi locali). Le fonti sono `artifact_revision` e `semantic_artifact`.
Il ripristino usa lo stesso snapshot per schema e dati. V23 popola la proiezione per le revisioni
preesistenti. Per ripopolare righe mancanti dopo un ripristino, in manutenzione eseguire
`CALL ouf_sem.backfill_batch_terms()` e `ANALYZE ouf_sem.revision_batch_term`. Il backfill blocca
le scritture alle due tabelle sorgente per la durata della transazione. La sua ripetizione è idempotente.

Il worker registra il conteggio di successo in `ouf_sem.audit_event` con tipo `DISCOVERY_COMPLETED`.
L'identificatore dell'evento coincide con quello del job. Status e candidates con `includeState=true`
leggono questa evidenza per chiave primaria. I job completati dal predecessore possono quindi omettere
`completedCandidateCount`.

### 14.2 Registro D-065 per l'origine dei 429 del provider (D-091 T2)

Il profilo d'installazione distribuisce a Semantic la chiave pubblica Ed25519 del Gateway 55l e
lo stesso identificativo usato dal firmatario. Coordinare la rotazione della chiave con il Gateway.
Le proprietà seguenti hanno prefisso `ouf.semantic.providers.schema-gov.origin-attestation`.

| Proprietà | Variabile d'ambiente | Valori | Default |
|---|---|---|---|
| `public-key` | `OUF_SCHEMA_GOV_429_PUBLIC_KEY` | 32 byte in base64url o 64 cifre esadecimali | Vuoto. I 429 sono conteggiati con origine `UNKNOWN`. |
| `installation-id` | `OUF_SCHEMA_GOV_429_INSTALLATION_ID` | ASCII visibile, sensibile alle maiuscole, obbligatorio con chiave | Vuoto |
| `clock-skew-seconds` | `OUF_SCHEMA_GOV_429_CLOCK_SKEW_SECONDS` | Secondi interi da 0 a 30 | 0 |

Con la chiave configurata, Semantic verifica l'autorità HTTPS di `gateway-base-url`,
le rotte `search-path` (POST) e `fetch-path` (GET) e la firma del singolo scambio.
Con tolleranza zero vale `iat <= now < exp`. Una tolleranza esplicita di S secondi
ammette `iat - S <= now < exp + S`. La durata firmata deve sempre essere compresa tra 1 e 30 secondi.

### 14.3 Registro D-065 per la qualità della discovery nazionale (sprint-03 T2)

Le proprietà hanno prefisso `ouf.semantic.providers.schema-gov` e si applicano al provider
`SCHEMA_GOV_IT`.

| Proprietà | Variabile d'ambiente | Intervallo | Default |
|---|---|---|---|
| `max-search-words` | `OUF_SCHEMA_GOV_MAX_SEARCH_WORDS` | Interi da 1 a 16 | 8 |
| `min-matched-words` | `OUF_SCHEMA_GOV_MIN_MATCHED_WORDS` | Interi da 1 a 16 | 2 |
| `namespace-prefixes` | `OUF_SCHEMA_GOV_NAMESPACE_PREFIXES` | Lista di prefissi IRI terminati da `/` o `#`, allineata al southbound | `https://w3id.org/italia/onto/` |
| `h-lazy.graph` | `OUF_SCHEMA_GOV_GRAPH` | IRI assoluto del grafo pubblicato dall'endpoint | `https://github.com/italia/daf-ontologie-vocabolari-controllati` |
| `h-lazy.profile-ttl` | `OUF_SCHEMA_GOV_PROFILE_TTL` | Da `0s` (cache disattivata) a `7d` | `24h` |
| `h-lazy.max-queries` | `OUF_SCHEMA_GOV_MAX_QUERIES` | Da 1 a 6 POST SPARQL per esecuzione del job, incluso il ripiego | 6 |
| `h-lazy.metadata-prefixes` | `OUF_SCHEMA_GOV_METADATA_PREFIXES` | Lista YAML o prefissi separati da virgola | `https://w3id.org/italia/onto/ADMS/`, `https://w3id.org/italia/onto/NDC/`, `https://w3id.org/italia/onto/dcatapit/`, `http://dati.gov.it/onto/dcatapit#` |
| `h-lazy.accept-threshold` | `OUF_SCHEMA_GOV_T_ACCEPT` | Numero finito maggiore di 0 e minore o uguale a 100 | 4,5 |
| `h-lazy.local-threshold` | `OUF_SCHEMA_GOV_T_LOCAL_OK` | Almeno pari alla soglia di accettazione, massimo 100 | 5,0 |

La ricerca autonoma mantiene la soglia di copertura e l'ordinamento dei riscontri letterali.
I riscontri aggiuntivi usano normalizzazione italiana, sinonimi, label e commenti (C/D).
Le query applicano il grafo e l'allowlist prima dell'ordinamento e del limite. Il ripiego da
`bif:contains` a `CONTAINS` si attiva su rifiuto HTTP 400 o 422 della variante nativa.
Se la variante portabile riesce, il provider la riusa per la durata del processo. La configurazione
dei namespace può includere Cultural-ON dopo la decisione di governance e l'allineamento
del Gateway. Il prefisso Cultural-ON è escluso dai default.

Nel comando MCP `ouf.semantic.discovery`, `Arguments.rowClass` accetta un IRI HTTP(S) canonico
oppure la denominazione da cercare, fino a 512 caratteri. `Arguments.sampleValues` accetta fino
a otto stringhe di 128 caratteri ciascuna. I due campi sono facoltativi e partecipano al fingerprint
di idempotenza quando valorizzati. Il provider esclude i prefissi di metadati per `PROPERTY` e
`RELATIONSHIP`. Per `PROPERTY` può restituire un candidato `CLASS` quando la colonna rappresenta
una classe-valore. Gli esempi testuali passano al provider nazionale via Gateway. Le stringhe
numeriche possono corrispondere a una notazione SKOS con zeri iniziali.

Il profilo usa due query e una cache in memoria limitata a 32 profili. La cache conserva soltanto
profili completi ed è locale all'istanza. H_lazy interroga i valori quando applicabile, poi cerca
globalmente se il miglior punteggio locale è sotto soglia. Il punteggio H_lazy esposto è
`max(0, raw) / (max(0, raw) + T_ACCEPT)`. Le motivazioni includono componenti del punteggio,
riscontro sulla testa, correzioni tipo/profilo ed evidenza valori. I pesi si configurano sotto
`h-lazy.scoring`. I default principali sono `label-coverage=3`, `label-precision=1.5`,
`local-name=1.5`, `comment=1`, `missing-head-factor=0.5`, `direct-domain-bonus=1`,
`related-domain-bonus=0.8`, `thing-domain-bonus=0.6` e `outside-profile-penalty=0.8`.

Lo status espone `searchDiagnostics.SCHEMA_GOV_IT` con il numero di query e, in caso di
astensione, il codice `NO_CREDIBLE_CANDIDATE` e una spiegazione. Fino a tre URI sotto soglia compaiono
nella diagnostica `lowConfidence`, salvo evidenza dai valori. L'esaurimento del limite SPARQL
ha il codice `SPARQL_QUERY_BUDGET_EXHAUSTED` e segnala che la ricerca è parziale.

`provider_policy.excludedNamespaces` contiene fino a dieci prefissi delle risorse candidate
nazionali escluse dalla policy, con un conteggio di URI distinti per prefisso. Il totale
`namespaceExcluded` comprende anche le esclusioni prive di un prefisso registrabile e le
esclusioni relative al mirror o alla provenienza.

**D-058.** La diagnostica e i log applicativi espongono codici, conteggi, punteggi e URI
semantici. I campioni restano nel JSONB del job e nel corpo della richiesta autorizzata al
provider. Usare campioni condivisibili con il catalogo nazionale.

**D-080.** Questo intervento introduce zero migrazioni. `provider_policy.discoveryContext` e
`provider_policy.searchDiagnostics` sono chiavi additive nel JSONB esistente. Il fingerprint
delle richieste senza contesto conserva il formato precedente. La prova di ritorno qualifica
il predecessore con richieste senza contesto. Una richiesta contestuale in sospeso può essere
interpretata dal predecessore come una ricerca autonoma.

**D-082 · PET SEM-02 (§160.4).** Ogni POST acquisisce il controllo di traffico esistente. I 429 e
`Retry-After` seguono la pausa durevole del worker. Il limite SPARQL è per esecuzione, mentre
tentativi e cooldown mantengono il proprio budget durevole. Dopo una pausa o un riavvio è
possibile ripetere le letture SPARQL su cache fredda. Le fixture coprono la selezione lazy e il
ripiego. Restano da qualificare la pipeline Java/PostgreSQL, il ritorno al predecessore e il
pairwise con il provider effettivo. Il rilascio richiede un binding southbound che ammetta i
quattro template in sola lettura, i rispettivi limiti di risposta e i rifiuti 400/422 di ricerca.


### 14.4 Registro D-065 per l'indice locale OntoPiA (D-129)

Le nuove proprietà appartengono a `ouf.semantic.providers.ontopia-mirror.ranking`.
Si possono usare normali proprietà Spring oppure una mappa YAML sotto `ranking`.
Sono numeri finiti da 0 a 1. La soglia deve essere maggiore di zero.

| Chiave sotto `ranking` | Default | Uso |
|---|---:|---|
| `threshold` | 0.59 | Soglia minima per restituire un termine locale |
| `label-weight` | 0.90 | Similarità dell'intestazione con la migliore etichetta |
| `local-name-weight` | 0.81 | Similarità dell'intestazione con il nome locale |
| `comment-weight` | 0.04 | Riscontro dell'intestazione nei commenti |
| `description-weight` | 0.045 | Riscontro della descrizione nei tre campi testuali |
| `sample-weight` | 0.05 | Compatibilità di tipo o riscontro nella codelist |
| `domain-weight` | 0.06 | Riscontro di classe diretto, ereditato o raggiungibile via range |

Il peso primario è il massimo tra etichetta e nome locale. I contributi positivi usano
la distanza residua da 1. I tipi incompatibili riducono lo score. Il limite di risultati
e le proprietà del percorso, del manifesto e dei namespace sono registrati nel
[manuale del mirror](../ONTOPIA_MIRROR.md).

Il default di `ouf.semantic.providers.source-policy` (`OUF_SEM_DISCOVERY_SOURCE_POLICY`)
è `MIRROR_THEN_LIVE`. Per usare esclusivamente la copia locale impostare `MIRROR_ONLY`.
`Arguments.description` conserva fino a 500 caratteri come evidenza secondaria. Il
checkpoint locale usa `provider_policy.mirrorResidual` nel JSONB esistente.

**Prova interna del worker D-213** (`ouf.discovery-selfcheck.v1`). In una nuova banca
PostgreSQL separata usare `MIRROR_ONLY` o `MIRROR_THEN_LIVE`, mirror abilitato con
manifesto verificato e worker pianificato. La prova ammette solo il mirror anche con
cataloghi configurati. Non importare dati dalle banche precedenti. Configurare lo stesso vettore su
tutte le istanze del frame. Non occorrono grant, token, file di segnale o rotte aggiuntive.

| Proprietà sotto `ouf.semantic.discovery.selfcheck` | Variabile | Origine |
|---|---|---|
| `kind` | `OUF_SEM_DISCOVERY_SELFCHECK_KIND` | `policy.search.kind` |
| `intent` | `OUF_SEM_DISCOVERY_SELFCHECK_INTENT` | `policy.search.intent`, testo di ricerca pubblico senza URL o dati personali |
| `iri` | `OUF_SEM_DISCOVERY_SELFCHECK_IRI` | `policy.search.iri`, identificativo OntoPiA confrontato localmente |
| `tenant` | `OUF_SEM_DISCOVERY_SELFCHECK_TENANT` | Identificativo dell'ente dell'installazione |

Con tutti e quattro i valori assenti o vuoti la funzione resta `OFF`. Una configurazione
parziale o invalida produce `FAILING` con causa `CONFIG_INVALID`. In
`/actuator/health/readiness` leggere `components.discoveryFrame.details.selfcheck` e
`selfcheckCause`. La prova non cambia la prontezza. Per il piano di apertura verificare
le [evidenze nella banca corrente](../DISCOVERY_RECOVERY.md#prova-interna-del-worker).

La soglia nazionale resta governata da `h-lazy.accept-threshold`. Il rango normalizzato
del profilo accetta valori a partire da 0.5. I default di `h-lazy.scoring.range-evidence`
e `class-value-coverage` sono rispettivamente 4.5 e 6.0. Il sostegno della codelist
è proporzionale alla quota di esempi con riscontro.
Le chiavi nazionali `h-lazy.scoring.description-factor` (0.08, da 0 a 1) e
`h-lazy.scoring.sample-type-weight` (0.25, da 0 a 100) pesano rispettivamente
la descrizione e la compatibilità del tipo. La ricerca nazionale senza contesto
normalizza il peso dei valori sulla scala lessicale.


### 14.5 Registro D-065 per la verifica locale dei piani (D-135)

| Proprietà Spring | Variabile | Default | Uso |
|---|---|---|---|
| `ouf.semantic.row-model.enabled` | `OUF_SEM_ROW_MODEL_ENABLED` | `false` | Registra il servizio interno di valutazione `ouf.row-model.v1` all'avvio. Indipendente da `review-batch`. |
| `ouf.semantic.row-model.catalog-hash` | `OUF_SEM_ROW_MODEL_CATALOG_HASH` | vuoto | Se abilitato, richiede `sha256:` e 64 cifre esadecimali minuscole. Usare H del manifest completo del catalogo approvato. |

Registrare insieme il digest del catalogo, il pin del [mirror locale](../ONTOPIA_MIRROR.md),
i namespace ammessi e la versione del modulo. I digest sono pubblici. Distribuire i due pin come
coppia verificata per la stessa release. Il digest del catalogo si calcola sul JSON canonico e
quello del mirror sui byte del suo manifest. Non usare il catalogo sintetico dei test in esercizio.
Con servizio abilitato, l'assenza del mirror verificato o di un pin di catalogo ben formato
impedisce l'inizializzazione. Un manifest difforme blocca la singola valutazione.

Al cambio di release, ripetere la verifica e ottenere una nuova conferma. Per il ritorno,
disabilitare il flag e riavviare. Il controllo locale da solo non apre rotte e
non modifica la ricerca remota né le ricevute D-129. [Interfaccia e limiti](../TABLE_DISCOVERY.md#verifica-locale-dei-piani-d-135).

### 14.6 Registro D-065 per il canale remoto D-135

Richiede V31, `ouf.iam.enabled=true`, bundle attivo e i due flag row-model.
Tutte le variabili nella tabella hanno prefisso `OUF_SEM_ROW_MODEL_`. I valori vuoti
sono da configurare per l'installazione prima dell'attivazione. I percorsi di rete
sono indirizzi di deployment HTTPS senza query, frammenti, credenziali o redirect.

| Proprietà sotto `ouf.semantic.row-model` | Suffisso variabile | Default e vincoli |
|---|---|---|
| remote-enabled | REMOTE_ENABLED | `false`. Se attivo insieme a ENABLED, il file di release sostituisce il pin statico CATALOG_HASH del servizio locale. |
| remote.tenant | TENANT | Vuoto. Un tenant per questa identità di servizio. |
| remote.onboarding-client | ONBOARDING_CLIENT | Vuoto. Unico client SERVICE autorizzabile in ingresso. |
| remote.release-file | RELEASE_FILE | Vuoto. Percorso assoluto, file di controllo in sola lettura, massimo 4096 byte. |
| remote.catalog-file | CATALOG_FILE | Vuoto. Percorso assoluto al manifest completo di pubblicazione, massimo 2 MiB. |
| remote.attest-uri | ATTEST_URI | Vuoto. Destinazione Gateway per `/attest`. |
| remote.invalidate-uri | INVALIDATE_URI | Vuoto. Stessa origine Gateway, destinazione distinta per `/catalog-changed`. |
| remote.token-endpoint | TOKEN_ENDPOINT | Vuoto. Issuer Client Credentials del workload Semantic. |
| remote.client-id | CLIENT_ID | Vuoto. Identità Semantic distinta dal client Onboarding. |
| remote.client-secret-file | CLIENT_SECRET_FILE | Vuoto. Percorso assoluto al mount protetto come per il workload di discovery. Registrare solo il riferimento al segreto. |

Distribuire il mirror OntoPiA abilitato e il catalogo approvato. Montare separatamente
il file di controllo dell'operatore con i soli campi `epoch` (intero positivo crescente),
`catalogHash` (H del catalogo) e `mirrorManifestSha256` (64 cifre esadecimali minuscole).
Sostituire atomicamente questo file per ultimo. Verificare che ogni replica osservi
la medesima coppia prima del cambio successivo. Il mirror di discovery conserva i propri pin. Una coppia incoerente o
un ritorno a un'epoca precedente blocca la lettura. Il primo caricamento registra
la base. I cambi di hash o generazione creano un evento per tenant ed epoca osservata.

Conservare `ouf_sem.row_model_catalog_outbox` nel backup transazionale. Contiene
metadati del tenant e della release, digest di destinazione, UUID, stato, tentativi e tempi.
Non contiene credenziali né modelli. Ripristinare insieme configurazione, pin, catalogo,
mirror e storia Flyway. Spegnere entrambi i flag per il ritorno senza eliminare V30.
Non reimpostare tentativi o scadenze. Dopo una modifica dell'identità o della destinazione il
catalogo riparte da solo al primo caricamento: l'annuncio non ancora confermato va subito alla
nuova destinazione con lo stesso eventId, quelli già confermati non si ripetono. Tutte le repliche
devono avere la stessa configurazione. Una verifica CSV già sigillata resta invece legata alla
destinazione per cui è nata e riparte solo se quella configurazione torna.

Ogni replica ammette due valutazioni simultanee per lasciare capacità alle letture
di controllo. Un worker dedicato controlla la release ogni 5 secondi e annuncia la sola
release corrente. Onboarding conferma un evento solo se coincide con il catalogo che rilegge,
e invalida ogni pratica legata a un altro: un evento superato non è più confermabile e quello
nuovo ne ha tutto l'effetto. Perciò una nuova release chiude come ACKED gli eventi precedenti.
Il destinatario deduplica per eventId. Lease di 30 secondi, chiamate token e
Gateway limitate a 5 secondi ciascuna. Rete, TLS, token, 401, 403, 404, 409, 429, 5xx, certificato
e database sono attese, con 5/15/60/300/900 secondi più jitter fino al 20%,
rispettando Retry-After fino a un giorno, senza numero massimo. Ogni 24 ore o 128 tentativi si apre
una nuova finestra (`recovery_session`) che mantiene il passo più lento e lascia un avviso nei log.
BLOCKED indica che il destinatario ha rifiutato il contenuto: non trattiene il catalogo né la
release successiva, e si riprova allo stesso passo. Le righe BLOCKED o EXHAUSTED lasciate dalla
versione precedente ripartono da sole. `last_error`, `failing_since` e `next_at` dicono perché
l'evento aspetta, da quando e fino a quando.
Controllare le metriche `ouf.semantic.row.model.catalog.ready`,
`ouf.semantic.row.model.notifications.pending`, `.stopped` ed `.errors`.
La disponibilità del catalogo resta distinta dalla vitalità del processo.

Con v2 attivo il worker prepara la release all'avvio. La readiness rimane DOWN
fino alla verifica dei file, della generazione e dell'ammissione nell'outbox.
La liveness resta indipendente. La metrica `ouf.semantic.row.model.catalog.phase`
espone lo stato corrente con etichetta `state` e vale 1 per la sola fase attiva.
Se il pin coincide con quello di discovery, il
worker ricontrolla i digest di manifest e artefatto e riusa la proiezione immutabile.
Il catalogo non modifica i pin di discovery. Durante il cambio di epoca, il lettore
che osserva i nuovi pin risponde 503 con `Retry-After` senza servire la vecchia
release. Il controllo ordinario ha cadenza di 5 secondi, dopo ogni ciclo.

V36 conserva in `ouf_sem.row_model_catalog_load` un solo caricamento aperto per tenant.
Includere la tabella nel backup coerente con l'outbox. Lo stato BUILDING prenota
un tentativo per al massimo 300 secondi, inclusa la ricostruzione di un mirror
diverso da discovery. Un esito tardivo non può pubblicare. PAUSED applica le attese
5/15/60/300/900 secondi più jitter fino al 20%, senza numero massimo: 24 ore o 128 tentativi
aprono una nuova finestra. BLOCKED indica che i file installati sono stati rifiutati. Il catalogo
non si serve, e il controllo si ripete allo stesso passo, quindi basta ripristinare il file.
Nuovi pin si provano subito. Se PostgreSQL non risponde o nega
l'accesso, il processo sospende i caricamenti, interroga il database al più ogni
72 secondi e riparte da solo, senza riavvio. Ogni errore del database
è un'attesa, salvo dati non validi (SQLSTATE 22, 23 e 44). La readiness espone
`cause`, e `failing_since` l'inizio dell'incidente.

### 14.7 D-135 ondata 2, profilo privato Semantic

#### D-065 ? qualifica e rotazione sprint 05 / 31

Nessun nuovo archivio di servizio n? parametro applicativo. Per [le prove isolate](../ROW_MODEL_QUALIFICATION.md) registrare anche le seguenti voci.

| Voce e tipo | Contenuto e segreti | Cattura e ripristino |
|---|---|---|
| OUF_SEM_ROW_MODEL_CSV_KEY_FILE, percorso assoluto | Riferimento versionato al file binario segreto di 32 byte, mai il contenuto nel profilo | Catturare il riferimento, custodire la versione nel sistema di segreti separato. Rimontare la medesima versione in sola lettura su tutte le repliche prima di riaprire. |
| V32 checkpoint e pagine PostgreSQL | Metadati di sessione, digest, scadenze, cursore e pagine cifrate, contenuto riservato. Nessuna chiave | Backup consistente del DB con V30?V32. In ripristino verificare versione della chiave, pin, tentativi e autorit? ancora validi. Nessun recupero automatico su deriva. |
| RETURN_OFFLINE, booleano, RETURN_POSTGRES_IMAGE e RETURN_NODE_IMAGE, riferimenti immagine | Parametri del solo test D-080, senza credenziali | Registrare valori e digest nel rapporto di esecuzione. Ripetere con immagini verificate gi? locali e RETURN_OFFLINE=true. |
| row.load, booleano JVM e target/row-load-{false,true}.csv | Banco disabilitato di default, soli indici sintetici, nomi fase e tempi o tipo di errore, senza segreti | Conservare campioni minimizzati con revisione e seme nel rapporto di prova. Rigenerabili su DB usa e getta, mai ripristinare in esercizio. |
| SPRINT_FIXTURES e SYNTHETIC_TEST_LOG, percorsi del comando di prova | Directory dei JSON e log Maven sintetico locale, senza dati o variabili di installazione | Archiviare solo matrice minimizzata e H. Ricostruire da contratti e run corrispondenti. |

Con Deploy 37 bloccare nuove sessioni e separare le repliche in rotazione dal traffico. Rilevare soltanto conteggi aggregati

```sql
select state, count(*) from ouf_sem.row_model_csv_checkpoint group by state;
select count(*) from ouf_sem.row_model_csv_page;
```

Drenare con vecchia versione fino a zero READING, PAUSED e pagine, oppure mantenere gli scope e i relativi scrittori isolati con la versione precedente. Nessuna sostituzione a caldo. Distribuire insieme il nuovo riferimento, verificare ACL, identit? di versione fuori banda e riavvio di ogni replica prima della riammissione. Mai stampare file, celle, token o digest della chiave. Tenere la chiave precedente custodita finch? esistono checkpoint o copie recuperabili che la richiedono. Per il ritorno isolare prima ogni nuova sessione incompatibile e rimontare la versione corretta. Ripetere l'autorizzazione, conservare la scadenza originale e controllare il primo offset.

Un errore di autenticazione della prima pagina impedisce il subentro e lascia il checkpoint intatto. Isolare la replica e riconciliare chiave e integrit? senza retry automatico. Prima della prima pagina manca una prova crittografica locale di uguaglianza fra repliche. Il controllo di distribuzione di 37 resta necessario. Non concedere mai l'accesso a una pagina sulla sola base della chiave.


`ouf.semantic.row-model.v2-enabled` (`OUF_SEM_ROW_MODEL_V2_ENABLED`) vale `false` per default.
Richiede il canale del §14.6. Configurare IAM, mTLS del workload e rotte private Gateway prima
di abilitare il profilo concordato. L'URI di attestazione deve terminare in
`/api/internal/v2/onboarding/row-model/attest`. La lettura delle prove usa la stessa origine
e lo stesso percorso con ultimo segmento `csv-evidence`. Il client HTTP usa il contesto TLS
della JVM e verifica il certificato locale della sessione sui callback v2.
Imporre mTLS al Gateway prima di accettare il corpo e sul connettore verso Semantic.
Il runtime richiede HTTPS, catena client del container e scope SERVICE esatto quando
v2 è abilitato. Qualificare anche la corrispondenza tra certificati e workload.
Il limite richiesta è 65536 byte per `csv-evidence` e `catalog-changed`, 2 MiB per
`assess`, `attest`, `codelist` e `terms`. Esporre per Onboarding il POST privato
`/api/internal/v1/semantic/row-model/terms` con lo stesso scope del catalogo
`ouf.semantic.row-model.read`, corpo JSON e senza `Idempotency-Key`.
La lettura `catalog` continua a richiedere un corpo di zero byte.

`ouf.semantic.row-model.families-enabled` (`OUF_SEM_ROW_MODEL_FAMILIES_ENABLED`)
vale `false` di serie. Con il servizio remoto v2 attivo, il POST privato
`/api/internal/v1/semantic/row-model/families` restituisce 404 finché è spento.
Se abilitato usa gli stessi controlli di `terms` e lo stesso limite di 2 MiB
per richiesta e risposta. Onboarding invia `catalog`, `generation`, `terms`
(da 1 a 512 IRI) e `roots` (da 1 a 32 IRI), con liste ordinate senza duplicati.
Una lista di radici vuota produce 400 con codice `ROW_ROOTS`.
La risposta contiene `catalog`, `generation` e `families`, una voce `{iri, roots}`
per termine. Le radici segnalano legami possibili anche attraverso unioni,
intersezioni, proprietà superiori, equivalenti e inverse. Una radice nominata
conta anche fuori dalla copia. Per classi e proprietà assenti dalla copia si
legge la definizione pubblicata. Se insufficiente, si riportano tutte le radici.
La decisione resta alla persona in THS.

Con IAM e i tre interruttori row-model attivi, per CSV non configurare singoli file
in `ouf.semantic.row-model.sources`. Il percorso storico SCHEMA usa ancora la lista
per le collezioni (`collection:0`). Non convertire pratiche precedenti.
Per `table:0` abilitare sul Gateway la lettura
`GET /api/internal/v2/onboarding/row-model/pin?profileId=…&profileVersion=…`
con scope `ouf.onboarding.row-model.pin.read` sulla stessa base di `attest`.
O negozia alla creazione della pratica la terna ordinata `ouf.row-model.v2`,
`ouf.mapping-bundle.v1`, `ouf.lot-outcome.v1`. Il pin attivo deve concordare con
tenant, fonte, pratica, profilo, file, catalogo e generazione. Se la lettura fallisce
nessuna nuova approvazione è possibile. Per le API mantenere il claim SERVICE
`source_id` e i grant della fonte. Per le sole bozze CSV usare token senza
`source_id`, con mTLS e scope singolo. Per assess e codelist serve la conferma
THS della [regola D-147](../TABLE_DISCOVERY.md#pratiche-csv-in-bozza-d-147)
nel tenant per il `servicePrincipalId` di Onboarding. Non configurare un grant
generico come sostituto. Per codelist iniziare con la risoluzione
del profilo, ad esempio in row-classes. V34 conserva il selettore e la versione
massima in `row_model_pin_locator`. Ogni uso richiede una nuova lettura da O.

Le prove seguenti arrivano nel pin per CSV e dalla configurazione per SCHEMA.

| Lista per fonte | Prova di configurazione |
|---|---|
| `classifications` | `catalogHash,generation,field,propertyIri,rangeIri,valueMapRef,branch,level,edition,period,evidenceRef`. Ramo e livello attestano il perimetro della mappa congelata. `descriptionField` per PAIR e `sentinels` per i codici speciali. Indicare il repertorio intero solo se ammesso e `atemporal` solo se attestato. |
| `sharedLists` | `field,scope,evidenceHash` per una lista condivisa. |
| `points` | `field,propertyIri,rangeIri,evidenceHash` per il tipo geometrico e la prova del CRS geografico. |

Per PAIR su SCHEMA aggiungere `relation` alla classificazione. I membri sono
`values` (coppie complete `code,description`), `pairsHash` ed `evidenceHash`.
Calcolare `pairsHash` come H dell'array senza count, dopo la pulizia esterna del
codice, ordinato per codice e descrizione UTF-16. Per
`[{"code":"01","description":"Blu"},{"code":"02","description":"Verde"}]`
vale `sha256:9c4c6d30c4765857b96a84abf2e4464101bb728748b55cd52d28908d2efdb27d`.
La classificazione eredita i pin di fonte e unità. `evidenceRef` deve risolvere
l'attestazione della relazione e comparire in `evidenceRefs`. Includere la
dipendenza testuale `descriptionField` nella stessa occorrenza.

`evidenceHash` è H dell'intero oggetto ATTESTED approvato. Aggiornare il pin in O per CSV e le
copie di configurazione per SCHEMA dopo ogni cambio. Conservare nel backup V31
`row_model_codelist_proof` (digest protetti e coperture), `row_model_catalog_recovery`
(operatore, decisione, motivazione, limiti e storico) e l'outbox con sessione e cumulativo.
Per D-080 bloccare nuove richieste, drenare o isolare le pratiche e le notifiche, spegnere
anche i due flag remoti del §14.6, fermare i worker e tornare sullo stesso DB popolato.
Mantenere tabelle, storico, pin e sessioni per la ripresa. La prova in
`scripts/predecessor-return/run.sh` verifica la permanenza della prova e dei checkpoint.

V32 aggiunge `row_model_csv_checkpoint` e `row_model_csv_page`. Con v2 remoto e IAM attivi, anche senza fonti configurate, montare
in sola lettura, con ACL riservata al servizio, un file regolare di 32 byte casuali
per AES-256-GCM. Configurare il percorso assoluto in `ouf.semantic.row-model.csv-key-file`
(`OUF_SEM_ROW_MODEL_CSV_KEY_FILE`). Custodire la chiave separatamente dal DB, uguale
fra repliche e riavvii. Drenare o isolare prima di ruotarla. Non inserire chiavi,
CSV o prove di produzione nel repository o nei log.

Le proprietà `ouf.semantic.row-model.csv` consentono di ridurre i massimi
`max-columns=512`, `max-cells=2000000` e `page-rows=512`. `max-rows`
(`OUF_SEM_ROW_MODEL_CSV_MAX_ROWS`) vale 10000 e arriva a 1000000: è il numero di righe
di un file e va tenuto uguale a quello di Onboarding. Oltre il limite Semantic risponde
subito 413, prima di leggere le righe. Restano fermi 2 milioni di celle.
`max-bytes` (`OUF_SEM_ROW_MODEL_CSV_MAX_BYTES`) è il peso massimo delle pagine di un file:
vale 128 MiB, cioè 64 byte per cella, e arriva a 1 GiB. Le pagine stanno in memoria durante
la verifica: alzarlo solo insieme alla memoria del servizio.
L'archivio delle verifiche dei vocabolari ha limite e conservazione propri: vedere
[CODELIST_V1](../CODELIST_V1.md#conservazione-dellarchivio).
V34 registra la testa in `row_model_csv_review`. V35 aggiunge l'identità cifrata
del servizio e la vista `row_model_csv_status`. V36 conserva in ogni verifica
la versione del pin all'ammissione. Aggiornare le repliche prima di ammettere
nuovi comandi. Per lo storico V36 recupera il numero solo a parità di impronta
con il pin ancora disponibile. Senza questa prova serve intervento per un
salto di revisione. V36 impedisce nuovi inserimenti senza numero del pin
e rende visibili anche i checkpoint privi di verifica nella vista di stato.
Per questi ultimi la pratica e la revisione sono nulle. Prima della migrazione
fermare i vecchi scrittori. V36 libera i posti delle riletture già `ACKED`
con ricevuta persistita nello stesso scope e conserva le ricevute. Dopo
l'aggiornamento verificare nella vista che per quelle righe `checkpoint` sia nullo.
Dopo un timeout del callback
Semantic ripete autonomamente l'attestazione identica. Conservare le tabelle
nei backup. Per stati e transizioni consultare [TABLE_DISCOVERY](../TABLE_DISCOVERY.md#macchina-a-stati-della-verifica-csv-e-della-consegna).

La capacità è di 32 ambiti attivi, sospesi o in attesa di ricevuta per DB. Dal quinto
tentativo, o se l'attesa supera 15 minuti, una verifica non occupa più un posto. Non c'è un numero massimo di tentativi:
ogni 24 ore o 128 tentativi si apre una nuova finestra allo stesso passo, con lease di 30 secondi rinnovato
per pagina. Attese di 5, 15, 60, 300 e 900 secondi più jitter fino al 20%,
rispettando eventuali attese superiori di Onboarding, fino a un giorno. A ogni ripresa riautorizzare
l'intero snapshot. Le consegne in RECONCILE trattengono le prove cifrate
fuori dalla capacità ordinaria. Mantenere la fonte originale presso Onboarding. Monitorare
`ouf.semantic.row.model.csv.paused` e `ouf.semantic.row.model.csv.stopped`.
Un permesso che manca è un'attesa: si ricontrolla a ogni passo e la verifica riprende quando torna.
Le modifiche ai permessi di altri non la toccano. BLOCKED è definitivo: regola DENY esplicita, pin
revocato, contenuto o catalogo diversi, dato manomesso. Il rimedio è una nuova revisione da
Onboarding. EXHAUSTED indica una lettura che nessun comando ha ripreso per una finestra intera: il
comando successivo la ricomincia. Le verifiche fermate dalla versione precedente hanno un nuovo
controllo completo, le consegne da sole e le letture al comando successivo. Con un ritorno alla
versione precedente, le verifiche iniziate da questa vanno ripetute con una nuova revisione.
Il riarmo seguente riguarda solo le notifiche di catalogo lasciate EXHAUSTED dalla versione precedente,
e serve solo ad anticiparle.

Solo HUMAN autorizzato nel tenant con scope e capability `ouf.semantic.row-model.retry`
può inviare `POST /trusted-human/v1/semantic/row-model/catalog-changed/retry`, JSON
`{eventId,reason}`, motivazione 1–512 caratteri senza segreti. Spring Security verifica
il cookie Secure SameSite Strict `__Host-OUF-SEM-XSRF` con l'header `X-XSRF-TOKEN`.
Prima del POST usare una GET trusted autorizzata della stessa origine sotto
`/api/trusted-human/v1/` con bearer HUMAN e scope retry per emettere il cookie.
Trasmettere il bearer e un solo header CSRF, senza `X-CSRF-TOKEN`. Limite 8192 byte.
L'operazione restituisce 204 solo dopo il commit. Vale per la testa EXHAUSTED,
con destinazione invariata. Conserva eventId e Retry-After, apre al massimo 128 tentativi
in 24 ore e impedisce ai worker di sessioni precedenti di concludere un nuovo tentativo.
In caso di 409 rileggere lo stato operativo prima di una nuova decisione.

## 15. Esempio laboratorio — lifecycle InstallationConfiguration

Nel laboratorio Netcup la futura revisione di installazione deve rappresentare, come esempio concreto e non come default di prodotto:
- installationId: `ouf-lab-netcup-01`;
- issuer: `https://auth.ouf-lab.it/realms/ouf`;
- API base: `https://api.ouf-lab.it`;
- backend network: `ouf-backend`;
- edge network: `ouf-edge`;
- Gateway control network: `ouf-gateway-control`;
- PostgreSQL service: `ouf-postgres:5432`;
- secret references sotto `/opt/ouf/secrets/`.

Durante il bootstrap reale:
1. una configurazione invalida deve essere persistita come `REJECTED` con findings;
2. una configurazione valida deve diventare una nuova revision `VALIDATED`;
3. l'attivazione deve produrre un lifecycle event;
4. un eventuale rollback deve riattivare una revision precedente senza modificarne il payload;
5. una revision revocata non deve essere riattivabile.


## 16. Esempio laboratorio — environment validation e projection

Per il laboratorio Netcup, una revision candidata deve produrre almeno:

**Caddy**
- issuer host: `auth.ouf-lab.it`;
- API host: `api.ouf-lab.it`;
- backend network: `ouf-backend`;
- edge network: `ouf-edge`.

**Gateway**
- issuer: `https://auth.ouf-lab.it/realms/ouf`;
- audience: `ouf-api-gateway`;
- API base: `https://api.ouf-lab.it`.

**MCP**
- token endpoint: `https://auth.ouf-lab.it/realms/ouf/protocol/openid-connect/token`;
- workload client: `ouf-mcp-server`;
- Gateway execution base: `https://api.ouf-lab.it/internal/capabilities/v1/execute`;
- PolicyBundle: `https://api.ouf-lab.it/internal/capabilities/v1/authorization/policy-bundle/active`;
- recovery: `https://api.ouf-lab.it/internal/capabilities/v1/recovery`;
- client-secret e fingerprint-key come reference a file protetti sotto `/opt/ouf/secrets/`.

Situazione osservata durante R3a:
- il record pubblico `<api-host> -> <edge-ip>` è stato pubblicato;
- HTTPS pubblico verso Caddy/APISIX ha restituito `404`, confermando TLS e proxy;
- da `ouf-backend`, il tentativo di hairpin verso l'IP pubblico non era raggiungibile;
- pertanto il lab richiede la projection Caddy con alias DNS interno dichiarativo per `api.ouf-lab.it`, analogo al già accettato issuer alias.

Questa evidence è specifica del laboratorio e non crea alcun default di prodotto.


## 17. Gateway e Caddy — applicazione della InstallationProjection

Il catalogo Gateway deve rimanere indipendente dai valori specifici dell'Ente.

Nel catalogo di prodotto, le coordinate installation-specific vengono rappresentate da reference logiche, ad esempio:

- `installation://iam.gatewayAudience`;
- `installation://iam.workloadClients.mcpServer`.

Prima della pubblicazione runtime, il compiled Gateway catalog deve essere risolto contro la InstallationProjection ACTIVE.

### 17.1 Endpoint interni MCP

Il Gateway espone tre superfici necessarie al runtime MCP.

**Generic execution**

`POST /internal/capabilities/v1/execute`

È un endpoint di mediazione Gateway, non una business capability. Il body contiene il `CapabilityID` e il Gateway seleziona esclusivamente un binding già pubblicato nel catalogo.

**Recovery**

`POST /internal/capabilities/v1/recovery`

È anch'esso mediazione Gateway e usa solo owner/service/path di recovery già pubblicati dal catalogo. Non accetta destinazioni dal client.

**Authorization PolicyBundle**

`GET /internal/capabilities/v1/authorization/policy-bundle/active`

Questa superficie corrisponde invece alla capability reale `authorization.bundle.read` e viene inoltrata dal Gateway al Source Onboarding/Authorization registry.

### 17.2 Caddy

Il deploy Caddy deve ricevere una InstallationProjection, non hostname/network impostati come default nel prodotto.

Forma canonica:

```sh
sudo env OUF_INSTALLATION_PROJECTION=/opt/ouf/installation/active-projection.json \
  sh ops/caddy/deploy.sh
```

Dalla projection vengono letti:
- backend network;
- edge network;
- issuer hostname;
- API hostname;
- OIDC discovery URL.

Il deploy deve assegnare issuer e API hostname come alias dichiarativi sul backend network quando la strategia dell'installazione è `REVERSE_PROXY_ALIAS`.

Il Caddyfile è un artefatto dell'installazione e deve contenere entrambi gli hostname proiettati. Il deploy fallisce se projection e Caddyfile non coincidono.

### 17.3 Esempio laboratorio Netcup

Per il laboratorio corrente, la projection deve risolvere:

- backend network: `ouf-backend`;
- edge network: `ouf-edge`;
- issuer host: `auth.ouf-lab.it`;
- API host: `api.ouf-lab.it`;
- audience Gateway: `ouf-api-gateway`;
- workload MCP: `ouf-mcp-server`.

Il risultato runtime atteso per MCP è:

- `MCP_GATEWAY_ENDPOINT=https://api.ouf-lab.it/internal/capabilities/v1/execute`;
- `MCP_AUTHORIZATION_BUNDLE_ENDPOINT=https://api.ouf-lab.it/internal/capabilities/v1/authorization/policy-bundle/active`;
- `MCP_GATEWAY_RECOVERY_ENDPOINT=https://api.ouf-lab.it/internal/capabilities/v1/recovery`.

Client secret e fingerprint key restano secret references e non entrano nel catalogo Gateway.

### 17.4 Acceptance prima del deploy MCP

Prima di avviare MCP devono risultare verdi:
1. projection ACTIVE esportata;
2. compiled Gateway catalog risolto contro la projection;
3. Caddy redeploy dalla stessa projection;
4. risoluzione interna issuer/API verso Caddy;
5. OIDC discovery interna 200;
6. PolicyBundle path protetto e raggiungibile tramite Gateway;
7. generic execution e recovery materializzati nel Gateway;
8. nessuna porta host diretta del MCP Server.


## 18. Export governato della InstallationProjection ACTIVE

La InstallationProjection consumata da Gateway/Caddy/MCP non deve essere ricostruita manualmente sul server.

Il Source Onboarding espone una Trusted Human operation:

`GET /api/trusted-human/v1/installations/{installationId}/projection`

Requisiti:
- actor HUMAN;
- capability `installation.configuration.export`;
- descriptor canonico registrato nel capability registry con owner `installation`, operation `READ`, actor `HUMAN`;
- grant/policy ACTIVE che assegna la capability all'installer HUMAN;
- header `X-Correlation-ID`;
- opzionale query `revision` usata come precondizione sulla revision ACTIVE.

Regole:
- viene esportata solo la revision ACTIVE;
- se non esiste una ACTIVE revision -> 404;
- se la revision richiesta non coincide con ACTIVE -> 409;
- SERVICE/AI_AGENT non possono usare questa surface;
- la risposta usa `Cache-Control: no-store`;
- response header `X-OUF-Installation-Revision` e `X-OUF-Installation-Checksum` devono coincidere con il payload esportato;
- l'export produce audit append-only con subject HUMAN, correlation id, revision e checksum.

L'export può contenere secret references, ad esempio:
- `MCP_OIDC_CLIENT_SECRET_FILE`;
- `MCP_FINGERPRINT_KEY_FILE`.

Non può contenere secret values, password, bearer/access token o private key material.

### 18.1 Materializzazione sul server

Dopo un export riuscito, il file operativo deve essere scritto atomicamente, non con modifica manuale in place.

Percorso canonico:

`/opt/ouf/installation/active-projection.json`

Sequenza operativa:
1. esportare la projection in un file temporaneo;
2. verificare revision e checksum restituiti dall'endpoint;
3. verificare che il JSON sia parsabile;
4. sostituire atomicamente `active-projection.json`;
5. usare lo stesso file per risolvere Gateway, Caddy e MCP;
6. conservare la projection precedente per rollback quando compatibile.

### 18.2 Esempio laboratorio Netcup

Per il laboratorio corrente:
- installationId atteso: `ouf-lab-netcup-01`;
- capability HUMAN richiesta: `installation.configuration.export`;
- prima dell'export il descriptor canonico deve essere registrato con owner `installation` e poi incluso in una nuova PolicyBundle ACTIVE;
- destinazione operativa: `/opt/ouf/installation/active-projection.json`.

Il file non deve essere costruito a mano usando i valori di questa sezione: deve provenire dall'endpoint governato della revision ACTIVE.


## 19. Trusted Human Installation Bootstrap API

La lifecycle della InstallationConfiguration è governata dalla Trusted Human Surface.

Capability canoniche con owner `installation`:
- `installation.configuration.read` — READ — HUMAN;
- `installation.configuration.write` — EXECUTE — HUMAN;
- `installation.configuration.activate` — EXECUTE — HUMAN;
- `installation.configuration.export` — READ — HUMAN.

Endpoint:
- `GET /api/trusted-human/v1/installations/{installationId}/active`;
- `GET /api/trusted-human/v1/installations/{installationId}/revisions/{revision}`;
- `POST /api/trusted-human/v1/installations/{installationId}/revisions`;
- `POST /api/trusted-human/v1/installations/{installationId}/revisions/{revision}:validate-environment`;
- `POST /api/trusted-human/v1/installations/{installationId}/revisions/{revision}:activate`;
- `POST /api/trusted-human/v1/installations/{installationId}/revisions/{revision}:rollback`;
- `POST /api/trusted-human/v1/installations/{installationId}/revisions/{revision}:revoke`.

Le operazioni mutanti richiedono HUMAN, capability dedicata, trusted-write proof e `X-Correlation-ID`.

L'activation richiede revision VALIDATED, non REVOKED e ultima environment validation PASS. Il rollback può puntare solo a una revision più vecchia dell'ACTIVE e produce `ROLLBACK_ACTIVATED`.

Da V24 la correlation viene persistita anche per ogni tentativo di creazione revision e per ogni environment validation.

### 19.1 Sequenza laboratorio Netcup

1. registrare le capability read/write/activate con owner `installation`;
2. pubblicare una nuova PolicyBundle con grant a `ouf-admin`;
3. creare la revision `ouf-lab-netcup-01`;
4. eseguire environment validation;
5. attivare con PASS;
6. esportare la projection ACTIVE;
7. materializzare atomicamente `/opt/ouf/installation/active-projection.json`;
8. proseguire con Gateway/Caddy/MCP dalla stessa projection.


## 20. Bootstrap IAM — procedura normativa per i client scope

Questa sezione è obbligatoria per il bootstrap IAM su Keycloak.

### 20.1 Regola di creazione e binding

Ogni client scope OUF deve essere creato esplicitamente e il binding al client deve usare l'ID restituito dalla stessa operazione di create.

Forma operativa:

`kcadm.sh create client-scopes -r <realm> -s name=<scope> -s protocol=openid-connect -i`

L'output `-i` è il client-scope ID canonico da usare immediatamente nel binding:

`kcadm.sh update clients/<client-id>/default-client-scopes/<scope-id> -r <realm> -n`

Regole:
- non riutilizzare un scope ID tra scope differenti;
- non dedurre il client-scope ID tramite query non validate;
- nel laboratorio Keycloak 26.7.4, la forma `get client-scopes -q name=<scope>` non è accettata come procedura normativa perché ha prodotto risultati non filtrati e può quindi restituire un ID non corrispondente al nome richiesto;
- il runbook deve usare l'ID restituito direttamente da `create ... -i` oppure, per scope già esistenti, una lettura completa seguita da matching esatto lato client sul campo `name`;
- ogni scope deve avere un ID distinto salvo esplicita evidenza contraria del provider.

### 20.2 Acceptance del binding

Dopo aver creato/bindato nuovi scope:
1. emettere un nuovo token;
2. verificare una sola volta il claim `scope`;
3. il claim deve contenere tutti gli scope appena configurati prima di usare endpoint THS che li richiedono.

Il controllo del token è acceptance del binding IAM, non un controllo ripetitivo da eseguire a ogni chiamata applicativa.

### 20.3 Esempio laboratorio Netcup

Per `ouf-human-admin` devono risultare emessi almeno:
- `authorization.policy.admin`;
- `installation.configuration.read`;
- `installation.configuration.write`;
- `installation.configuration.activate`;
- `installation.configuration.export`.

Il bootstrap non deve procedere alla Trusted Human Installation API se il token non contiene gli scope richiesti.

## 21. Bootstrap a due fasi della InstallationProjection

La prima activation non può dipendere da una projection ACTIVE già materializzata, perché l'environment validation deve risultare PASS prima dell'activation.

Quando il networking interno richiede alias derivati dalla InstallationConfiguration, il bootstrap deve usare due fasi distinte.

### 21.1 Candidate projection

Una revision `VALIDATED` deve poter produrre una projection candidata deterministica e bound a:
- installationId;
- revision;
- checksum.

La candidate projection:
- è usata solo per predisporre l'ambiente necessario alla validation;
- non equivale a una revision ACTIVE;
- non può essere consumata come stato runtime canonico da moduli applicativi;
- deve essere auditata e correlata;
- deve derivare esclusivamente dalla revision immutabile richiesta.

### 21.2 Sequenza obbligatoria

Per il primo bootstrap o quando la validation dipende da coordinate di rete proiettate:
1. creare revision `VALIDATED`;
2. esportare la candidate projection della stessa revision;
3. applicare solo i prerequisiti di bootstrap/validation, ad esempio alias DNS interni su Caddy/reverse proxy;
4. eseguire environment validation;
5. se l'ultima validation è PASS, attivare la revision;
6. esportare la projection ACTIVE;
7. verificare che ACTIVE revision/checksum coincidano con quelli della candidate projection;
8. materializzare la projection ACTIVE canonica e proseguire con i moduli runtime.

### 21.3 Divieti

Non sono ammessi:
- `--add-host` permanenti per singolo consumer;
- modifica SQL dell'InstallationConfiguration;
- creazione manuale di una projection non derivata dal servizio;
- considerare una candidate projection come ACTIVE;
- bypassare la regola latest-result-wins della environment validation.

### 21.4 Evidence laboratorio Netcup

La validation della revision 1 di `ouf-lab-netcup-01` ha prodotto:
- IAM DNS PASS;
- OIDC discovery PASS;
- issuer match PASS;
- token endpoint match PASS;
- PostgreSQL PASS;
- object storage PASS;
- Gateway DNS FAIL per `api.ouf-lab.it` dalla rete backend;
- Gateway HTTPS FAIL conseguente.

Questa evidence conferma che, nel laboratorio corrente, la candidate projection deve predisporre anche l'alias interno di `api.ouf-lab.it` verso Caddy prima di rieseguire la validation.

## 22. Lotti di revisione semantica (V26, D-065)

| Proprietà sotto `ouf.semantic.review-batch` | Variabile | Tipo e intervallo inclusivo | Default |
|---|---|---|---|
| max-items | OUF_SEM_REVIEW_BATCH_MAX_ITEMS | intero, 2–100 termini per invio | 100 |
| challenge-ttl | OUF_SEM_REVIEW_BATCH_CHALLENGE_TTL | durata ISO 8601, PT15M–PT8H. Vale anche per la revisione di un solo termine | PT8H |
| max-collecting-items | OUF_SEM_REVIEW_BATCH_MAX_COLLECTING_ITEMS | intero, 100–4096 termini in raccolta | 1024 |

Sono impostazioni prive di segreti. Acquisire i valori effettivi nel registro della configurazione insieme alla versione del modulo. Ripristinarli prima di avviare il servizio. Il TTL viene fissato all’invio di ciascun lotto.

| Tabella PostgreSQL | Contenuto e classificazione | Cattura e ripristino |
|---|---|---|
| ouf_sem.review_batch | Identità del tenant e degli operatori, contesto opaco, transizioni, scadenza, collegamenti a resto, successore e pubblicazione. Metadati di governance, senza credenziali. | Backup consistente del database insieme alle ricevute dei comandi e agli insiemi pubblicati. Ripristinare nella stessa timeline. |
| ouf_sem.review_batch_item | Revisione, validazione, ordine, snapshot della scheda, riscontro, riferimenti alla sfida e alla riga ripresentata. Contenuto applicativo e commenti ad accesso controllato. | Stesso backup transazionale con revisioni, validazioni, sfide, decisioni, puntatori attivi e audit. Verificare vincoli, ricevute e scadenze dopo il ripristino. |

La migrazione aggiunge le strutture di lotto e conserva la firma di publish_revision. Il ritorno a Semantic 36 usa il database migrato. Il job predecessor-return riapre le schede delle singole sfide e prova una nuova revisione e il replay. Le istruzioni del flusso e le condizioni di idempotenza sono in [Revisione delle adozioni di un file](../SEMANTIC_REVIEW_BATCH.md).
