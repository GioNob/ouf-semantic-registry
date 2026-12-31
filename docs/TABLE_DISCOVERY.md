# D-129 · Discovery tabellare in Semantic

I tre endpoint sono disponibili quando `OUF_SEM_REVIEW_BATCH_ENABLED=true`. La discovery nativa, il bridge preesistente e l’adozione per coppia continuano a usare i propri contratti. [OpenAPI](../openapi/semantic-v1.yaml) · [Schemi JSON 2020-12](../contracts/table-discovery-v1.json)

## CSV_EXTERNAL_DISCOVERY_V2 · ricerca residua e proprietà esterne

La [fixture del confine Semantic](../src/test/resources/discovery/external-v2.json) raccoglie richiesta, estensione della ricevuta autenticata, proiezione, polling, pagina, assessment e adozione. Gli input sintetici per le impronte sono espliciti. La chiave del batch resta opaca per Semantic. La prova del servizio confronta la risposta effettiva, incluse le evidenze del lettore e dei vincoli RDF già previste. L'esempio congelato di pagina conserva 5.5, fuori dall'intervallo persistibile [0,1]. Si propone 0.55 per la prova tra moduli.

- **§3.1 e §3.4** Il Gateway certifica le parole nella delega legata al corpo. Solo la ricevuta V2 completa abilita `CSV_D235_RESIDUAL_V1`. Il job conserva operazione, generazione, impronta, parole e identità del richiedente nel perimetro esistente. Il replay controlla il contenuto. Nessuna opzione di forzatura nel corpo.
- **§3.5 e D-235** Il mirror ha precedenza e le corrispondenze pubblicate visibili restano in `localMatches`. In V2 le parole della classe non identificano la classe RDF della riga. Anche con un'etichetta identica, sia sul mirror sia fra i termini comuni, Semantic mantiene i cataloghi europei ammessi. La stessa regola vale alla ripresa dal checkpoint. Solo l'assessment dispone della classe e del lettore per verificare dominio e intervallo. Ai cataloghi arrivano esclusivamente le parole e le lingue della proiezione. Senza origine V2 restano le regole precedenti.
- **§3.6** Per una proprietà scalare esterna il servizio rilegge richiesta conclusa, audit, configurazione, provenienza primaria, RDF e relativo hash. Verifica tipo esplicito, vincoli e metadati per l'adozione. Solo le asserzioni del soggetto richiesto alimentano le regole del percorso CSV. L'ontologia accessoria non può completare vincoli mancanti. Una proprietà oggetto o un vincolo di vocabolario esterno non dimostrato restano fuori da questo percorso. Una pubblicazione omonima richiede l'identica revisione attiva nel set selezionato, con snapshot e origine corrispondenti.
- **§3.9** L'adozione V2 richiede la ricevuta FIT per quello scope e candidato, rivalidata nel comando HUMAN. Il termine nuovo produce una bozza. Revisione e pubblicazione conservano i passaggi ordinari.
- **§3.11–3.14 e D-155** Le risposte parziali V2 restano nel checkpoint della stessa richiesta. Ripartono solo le fonti mancanti. Troncamento, divieto e attesa non provano assenza di risultati. Le soglie temporali e di tentativi segnalano un incidente e rallentano la ripresa automatica. Revoca e prova obsoleta fermano l'uscita. Nessuna migrazione o autorità aggiuntiva.

### Condizioni di attivazione

L'unico interruttore della discovery CSV V2 è `ouf.semantic.csv-external-discovery-v2-enabled` (`OUF_SEM_CSV_EXTERNAL_DISCOVERY_V2_ENABLED`, predefinito `false`). Se spento, Semantic rifiuta la ricevuta V2, non registra l'adattatore e non richiede configurazioni aggiuntive. La V1 rimane invariata. L'interruttore del protocollo row-model V2 non attiva la discovery CSV.

Con la discovery V2 attiva, `GatewayMeaningAuthority` usa il client remoto row-model esistente, il tenant della ricevuta autenticata, l'identità di servizio di Semantic e lo scope `ouf.onboarding.row-model.evidence.read`. L'indirizzo usa la stessa origine HTTPS di `attest-uri`. Un tenant diverso da quello configurato blocca la richiesta. I vecchi job V2 senza tenant non possono essere ripresi in sicurezza.

Prima di ciascun invio SPARQL o RDF, anche dopo una pausa o un riavvio, Semantic esegue `POST /api/internal/v2/onboarding/row-model/meaning-metadata/current` attraverso il Gateway. Il corpo contiene solo `contract=MeaningAuthorityV1`, `tenantId`, `operationId`, `classificationGeneration` ed `evidenceHash`. Onboarding risolve i selettori. Solo un 200 JSON entro 1024 byte con lo stesso contratto, i tre identificativi coincidenti e `state=CURRENT` consente di proseguire. Nessun permesso viene memorizzato. Revoca, prova superata e risposta non valida fermano la generazione.

Se il client remoto o IAM sono indisponibili, oppure in caso di timeout, 408, 425, 429 o 5xx, il worker salva `RETRY_WAIT` e rispetta `Retry-After` valido. D-155 mantiene la ripresa automatica anche dopo le soglie di incidente. Un 401 o 403 del Gateway consente l'attesa solo se risulta scaduto il token inviato, in base alla durata comunicata da IAM. Il tentativo successivo ottiene un nuovo token.

Prima dell'attivazione serve una prova congiunta con Gateway e Onboarding per confermare scope, mTLS e comportamento al rinnovo. Per riconoscere scadenze anticipate occorre concordare un segnale esplicito del Gateway. L'attivazione e le modifiche della configurazione del canale cambiano il digest del worker e richiedono il [cambio di frame D-141](DISCOVERY_RECOVERY.md). Il rinnovo ordinario del token mantiene lo stesso digest.

### §3.7 · Rilettura privata da Onboarding (decisione C)

Con la discovery CSV V2 spenta la rotta è assente. Con IAM e Row Model remoto V2 attivi, Onboarding chiama tramite Gateway
`POST /api/internal/v2/semantic/csv-discovery/proof` con lo stesso certificato client e il solo scope `ouf.semantic.row-model.read` di `row-model/terms`.
Semantic controlla il peer TLS, il servizio configurato, il tenant e il grant corrente. La richiesta non ammette parametri di query né `Idempotency-Key`.
I documenti JSON sono chiusi e limitati a 64 KiB. La risposta positiva è `no-store`. `requestHash` vale `sha256:` seguito dall'impronta esadecimale minuscola dei byte UTF-8 canonici della richiesta completa.

| Stato richiesto | Verifica e risposta |
|---|---|
| `CANDIDATE_AVAILABLE` | L'origine V2 persistita identifica tenant, operazione, generazione e impronta. Richiesta, candidato, scope originario, ricevuta della colonna e relativo hash devono coincidere. Semantic rilegge il pin presso Onboarding prima della transazione e riesegue lo stesso valutatore di `assess` con profilo, classe, lettore e pubblicazione correnti. Per ciascun termine confronta l'intero binding ricalcolato con la ricevuta esistente. Nessuna emissione o estensione del TTL. Nome del catalogo dalla provenienza primaria, etichetta e definizione dal soggetto RDF verificato. Restituisce assessment FIT, testi, contesto e analysisId. |
| `NO_MATCH` | La ricerca deve essere univoca. Per le nuove richieste V2 del connettore, Semantic conserva in `provider_policy` la pubblicazione consultata anche con zero corrispondenze locali e segnala eventuali tagli del risultato locale. Confronta il completamento D-235 con i provider ammessi in ordine, l'audit, il conteggio della paginazione e tutte le righe vive. Richiede copertura delle incompatibilità e nessun FIT. In assenza di esclusioni, attese, troncamenti o pagine mancanti restituisce solo `requestHash` e `complete: true`. |

Nessuna chiamata a cataloghi esterni durante la rilettura. Il servizio non rilancia il job. Per avanzamento incompleto o indisponibilità temporanea restituisce 503 con `Retry-After`, anche oltre le 24 ore. Il worker conserva la ripresa D-155. Una richiesta malformata riceve 400, una non autorizzata, annullata o con associazione errata riceve 403. Il superamento del limite riceve 413.

Il 409 restituisce solo `code` in JSON, con `Cache-Control: no-store` e senza `Retry-After`.

| Codice | Azione |
|---|---|
| `ASSESS_RECEIPT_EXPIRED` | La ricevuta o il candidato sono scaduti. Rivalutare lo stesso candidato. |
| `DISCOVERY_RELEASE_CHANGED` | La pubblicazione è cambiata o la base della ricerca non è dimostrabile. Ripartire dalla classificazione con la release corrente e una nuova ricerca autorizzata. |

Per `NO_MATCH`, una ricerca conclusa senza `publicationSetId` persistito richiede una nuova ricerca anche se non ha candidati. La release viene controllata prima della copertura delle incompatibilità. Per `CANDIDATE_AVAILABLE` la ricevuta FIT può ancora dimostrare la pubblicazione storica. Una pubblicazione diversa da quella associata alla richiesta resta un errore di associazione.

Il [vettore Semantic con tenant](../src/test/resources/discovery/owner-proof-tenant.json) copre entrambe le varianti. Usa il tenant `t1`, i due `bindingHash` della catena con tenant e il conseguente `requestHash` della variante candidato. La [fixture originale di Onboarding](../src/test/resources/discovery/owner-proof-proposal.json) conserva la stessa richiesta di `NO_MATCH`. Il suo vecchio `bindingHash` non autorizza la prova di un candidato con la nuova catena.

Limiti del contratto: la richiesta non trasporta selettori indipendenti di profilo, ordinale e classe. Semantic usa quelli della ricevuta autenticata e del pin corrente. Onboarding deve confrontarli con la scheda. Per `NO_MATCH` Semantic dimostra la copertura dei risultati persistiti, mentre la prova di consumo del cursore da parte di MCP resta a MCP. La qualifica del canale con Gateway e Onboarding e le prove PostgreSQL di `LiveCatalogRuntimeTest` restano separate dalle prove offline.

## Trasporto per MCP dt7

| Endpoint POST | Capability e classe | Schema di envelope | Schema di risposta |
|---|---|---|---|
| `/api/internal/v1/semantic/discovery/row-classes` | `ouf.semantic.discovery.row-classes` · `READ` | `#/$defs/rowClassesEnvelope` | `#/$defs/rowClassesResponse` |
| `/api/internal/v1/semantic/discovery/assess` | `ouf.semantic.discovery.assess` · `COMMAND` | `#/$defs/assessEnvelope` | `#/$defs/assessResponse` |
| `/api/semantic/v1/proposal-commands/adopt` | `ouf.semantic.discovery.adopt` · `COMMAND` | `#/$defs/adoptEnvelope` | `#/$defs/adoptResponse` |

Per le due nuove route interne usare `X-OUF-Semantic-Discovery-Receipt`, proof v1 con purpose `semantic-discovery-owner`, dominio MAC `ouf-semantic-discovery-owner-v1.`, hash dell’intero envelope e validità massima di 30 secondi. Il limite del body firmato è 65.536 byte, anche con lunghezza ignota. Il superamento dà 413 `SEM_DISCOVERY_BODY_TOO_LARGE`. Il grant owner si applica alla risorsa `semantic.DiscoveryApi` con ID uguale a `analysisId`. `assess` per coppia richiede anche il grant `ouf.semantic.discovery.candidates` sul job originario. Il job appartiene allo stesso issuer, tenant e subject verificati. I descrittori e i grant delle due capability nuove vanno registrati nel bundle Authorization con lo scope esistente `ouf.semantic.discovery`.

- **Classi.** `Arguments` contiene `{analysisId, profile, catalogHash, profileSummary, hints?}`. `profile` contiene `{profileId, profileVersion, unitRef, schemaHash, profileDigest}`. `profileSummary` contiene `{rowCount, columns:[{ordinal, name, dataType, nonNullCount}]}`. Ordinare per evidenza e poi per IRI. Semantic rende `{candidates:[{classRef, definition, evidence, gaps}], recommendedRef?}`. `definition` cita `{text,predicate,sourceRef,release,fileSha256}` e `release` è il digest del manifest del mirror. `recommendedRef` è omesso in caso di parità o di evidenza debole.
- **Assess.** `Arguments` contiene `{analysisId, expectedRevision, candidate, target}`. `candidate` è esattamente `{requestId,candidateId}` oppure `{termRef}`. `termRef` è il UUID della revisione Semantic pubblicata, ottenuto dal catalogo verificato o dalla ricerca pubblicati. `target` contiene `{ordinal, subjectRef, path, transform:{id,version,args}}`. `path` parte dalla classe della riga, contiene gli IRI delle proprietà in ordine e termina con la proprietà candidata. Semantic verifica i collegamenti intermedi come proprietà oggetto. `subjectRef` è il riferimento di mapping MCP attestato anche nel profilo del bersaglio.
- **Contesto assess.** Inviare `TableContext` al livello dell’envelope firmato, accanto a `Arguments`. Contiene `{profile,catalogHash,rowClassRef,targetContextDigest,targetProfile,groupDigest?,catalogMembership?}` e `targetProfile = {ordinal,subjectRef,dataType,nonNullCount,invalidCount,valueClassRef?}`. I conteggi derivano dalla verifica dei valori non nulli del bersaglio. `invalidCount` conta i valori incompatibili con il tipo dichiarato. Per un oggetto, il tipo `IRI` e `valueClassRef` attestano che il profilo ha già verificato la risoluzione e la classe dei valori. Per un gruppo, `groupDigest` attesta membri e ruoli. I digest upstream sono SHA-256 esadecimali minuscoli. MCP li calcola dal proprio snapshot verificato e ricontrolla revisione, bersaglio e gruppi prima di adottare.
- **Ricevuta assess.** `{verdict,assessRef,bindingHash,expiresAt,evidence,gaps,reasonCodes}`. Ogni `evidence` contiene `{code,ordinal?,details}`. Per le triple, `details.triple` contiene `{subject,predicate,object,release}`. Il binding è il digest SHA-256 della rappresentazione JSONB PostgreSQL del documento conservato da Semantic. Il documento contiene la richiesta, le prove e le regole versionate, il riferimento e l’hash delle evidenze del candidato, i digest di contesto, la scadenza, lo scope e la generazione del bundle attivo `{bundleId,version,sha256}`. La ricevuta vale fino a 15 minuti e al massimo fino alla scadenza del candidato.
- **Adopt.** Riutilizzare la firma v1 del canale proposte e il grant esistente, in questo caso su `semantic.proposalcommand` con ID `analysisId`. Inviare `Arguments={analysisId,assessRef,commandKey}`, `IdempotencyKey=commandKey`, identità HUMAN e `TableContext={profileDigest,catalogHash,rowClassRef}` correnti. Il filtro ricava l’header owner `Idempotency-Key` dalla chiave firmata. Un header HTTP esplicito deve coincidere. La risposta aggiunge `{assessRef,targetOrdinal,bindingHash,semanticVersion,origin}`. Con `origin:"PUBLISHED"` contiene `publicationSetId`. Per `termRef`, `requestId` e `candidateId` valgono `null`. Una risposta `DRAFT` prosegue via validazione e review esistenti.

Lo stesso comando autorizzato con la stessa chiave restituisce la ricevuta originale dopo i controlli correnti, inclusa la prova di pubblicazione per ogni esito `PUBLISHED`. Una chiave con un altro intento dà 409 `IDEMPOTENCY_KEY_REUSE`. Scadenza, cambio di profilo, catalogo, classe, release, prova di pubblicazione o generazione attiva danno 409 `SEM_ASSESS_BINDING_STALE`. Il passaggio alle regole `d129-assess-v2` richiede un nuovo assess per le ricevute v1. L’adozione di un verdetto diverso da `FIT` dà 409 `SEM_ASSESS_FIT_REQUIRED`. Una ricevuta fuori da scope o analisi dà 404 `SEM_ASSESS_RECEIPT_NOT_FOUND`. `proposal.read` per `commandKey` richiede anche il grant di adozione corrente sull’`analysisId` della ricevuta. Con flag spento il nuovo percorso dà 403 `SEM_REVIEW_BATCH_DISABLED` a una richiesta autorizzata. [Firma e riconciliazione del canale proposte](DISCOVERY_ADOPTION.md)

## Verifica locale dei piani D-135

Il servizio Spring `RowModelAssessmentService` è condizionato dal [flag D-065 §14.5](installation/OUF_INSTALLATION_MANUAL.md#145-registro-d-065-per-la-verifica-locale-dei-piani-d-135).
È un'interfaccia interna di calcolo. Non concede accesso, adozione o pubblicazione.

* `assess(document, catalog, csvColumns)` riceve i byte UTF-8 della base da valutare
  (documento senza `result`) o della fotografia completa, e i byte del manifest fissato.
  Il produttore autorizzato deve fornire le prove della fonte e i riferimenti differiti.
  Con SCHEMA passare una mappa vuota. Con CSV passare le colonne osservate in ordine di riga,
  con `null` per le celle assenti. Il produttore verifica i byte del file e l'ordine.
  Semantic confronta conteggi e impronte delle frequenze, poi controlla i valori inclusi.
  I dati non vengono scritti nel registro.
* Un documento malformato o un'impronta difforme causa un errore di contratto.
  Il servizio rivaluta sempre il piano, anche se la fotografia contiene un esito favorevole.
  La ricevuta contiene generazione del mirror, digest del catalogo e `result` del
  [contratto v1](../contracts/ouf.row-model.v1/CONTRATTO.md).
  Ogni prova rinvia a `evidence` nella base vincolata. I passi sono numerati da uno,
  nell'ordine di visita dei nodi dopo i padri. In SCHEMA rimangono differiti chiavi,
  coperture, cardinalità e grafo, anche quando il piano va rivisto.
* `requireCurrent` ripete l'assessment con il materiale corrente e confronta l'intera
  ricevuta. Le impronte di una conferma preesistente sono controllate solo per coerenza.
  La verifica del mandato, della provenienza delle prove e della ricevuta THS richiede
  il canale owner. Solo Onboarding può portare la pratica in `ATTESA_LOTTO`.
  Le ricevute non sono utilizzabili come `assessRef` di D-129.

Il catalogo deve contenere `version`, `publicationSetId` e le mappe pubblicate
`valueMaps` usate dal piano. L'edizione del vocabolario è nel pin completo della mappa.
Le asserzioni RDF provengono esclusivamente dall'indice locale. La verifica riguarda
le destinazioni scelte, mentre per le alternative si controllano titolare e ambito.
Le espressioni RDF non risolte, i terminali oggetto senza risoluzione e i lettori
geometrici senza prova del CRS restano bloccanti. Il contratto v1 espone ambiti di
occorrenza e identità, ma manca una rappresentazione esplicita di `lista_da` e
`ambito_lista` del prototipo. Non si deduce una lista locale da un nome di campo.

## Valutazione remota D-135, ondata 1

Percorso privato `/api/internal/v1/semantic/row-model`. Il Gateway media due POST.
Il client Onboarding usa Client Credentials, attore SERVICE, tenant e client ammessi.
L'SDK controlla scope, grant e generazione della policy attiva. In assenza di autorità
il percorso è chiuso. L'installazione e i pin sono nel [registro D-065 §14.6](installation/OUF_INSTALLATION_MANUAL.md).

| Operazione | Scope | Corpo ed esito |
|---|---|---|
| `/catalog` | `ouf.semantic.row-model.read` | Corpo vuoto. Restituisce `catalog={version,publicationSetId,hash}` e `generation` del mirror verificato. |
| `/assess` | `ouf.semantic.row-model.assess` | Solo `practiceRef,analysisId,expectedVersion,basis`. I primi due sono UUID. La base è v1 senza `result`, con tenant, UUID analisi e catalogo coerenti. La risposta riporta `version,state,receiptRef` ricevuti da Onboarding. |
| Onboarding `/attest` | `ouf.onboarding.row-model.attest` | Semantic invia `practiceRef,analysisId,expectedVersion,model,manifest,generation`. Il modello è la base con il solo `result` calcolato. Massimo 2 MiB senza troncamento. |
| Onboarding `/catalog-changed` | `ouf.onboarding.row-model.invalidate` | Semantic invia `eventId,catalog,generation`. Ogni tentativo dello stesso evento conserva UUID e contenuto. Conferma di consegna HTTP 200 o 204. |

Il controllo v1 su `semantic.row-model` per assess richiede un grant specifico per
`source.unitProfileRef.profileId` come resourceId o attributo sourceRef. Le esclusioni
richiedono la stessa motivazione e la stessa baseline OPEN o ANONYMOUS delle altre foglie.
Nessuna istanza viaggia nel comando. L'assenza dei valori CSV produce
`VALUE_EVIDENCE_MISSING`. Il risultato di schema conserva gli obblighi di chiave,
copertura, cardinalità e riconciliazione del grafo. Sulla candidata 3, Semantic
ricalcola la base e lascia la conferma THS a Onboarding. Il canale non avvia lotti.

Onboarding deve fissare la coppia restituita da `/catalog` e ricontrollarla prima
dell'attestazione, della lettura e della conferma. La base v1 identifica il catalogo,
ma il comando non trasporta la generazione attesa. Semantic verifica la propria
release anche prima e dopo il callback. Solo Onboarding può respingere un cambio
del solo mirror avvenuto tra la lettura iniziale e l'arrivo della bozza.
In caso di esito incerto del POST sincrono, Onboarding deve riconciliare il proprio
evento sulla stessa pratica, analisi, versione e impronta prima di ripresentare la base.
Semantic non conserva modelli e non ripete autonomamente l'attestazione.

## Verifica remota ouf.row-model.v2

Il [profilo di installazione](installation/OUF_INSTALLATION_MANUAL.md#147-d-135-ondata-2-profilo-privato-semantic)
è spento di default. La forma [v2](../contracts/ouf.row-model.v2/ouf.row-model.v2.schema.json)
usa le rotte private di catalogo e verifica del § precedente. Per entrambe le versioni
`/attest` conferma con `version,state,receiptRef,next`. Semantic controlla l'esito
`ouf.next-step.v1` DONE, ROW_MODEL_RECORDED, SUCCEEDED e il messaggio, poi restituisce
solo i primi tre campi. Un errore di trasporto richiede riconciliazione in Onboarding.

Per SCHEMA v2 il token deve contenere `source_id`. Il grant riguarda `sourceId`, come `resourceId` o attributo
`sourceRef`. Semantic risolve la regola di installazione nel tenant del client
Onboarding usando fonte e `profileHash=H(source)`. Su `/assess` confronta anche
l'intero `unitProfileRef`. Il pin di schema dell'unità può differire da H della
proiezione. Un grant generico o per il solo UUID del profilo non basta.

`POST /api/internal/v1/semantic/row-model/codelist` richiede il medesimo SERVICE, scope
`ouf.semantic.row-model.assess` e la stessa politica di `/assess`. Il comando contiene
`analysisId,sourceId,profileHash,catalog,generation,field,propertyIri,criterion,values,period`.
I distinti autorizzati hanno `code`, eventuale `description` e, per file o lotto,
`count` positivo per ogni voce. La risposta contiene `assessmentRef,matched,unmatched,ambiguous,rejected,candidate`.
Un solo candidato completo consente di restituire la coppia codelist e valueMap.
A parità di prova si riusa la ricevuta. La valutazione del piano ricalcola l'universo
e verifica il digest e la ricevuta. Due enum indipendenti non provano le coppie PAIR.
Per PAIR su SCHEMA il repertorio deve contenere una relazione attestata, con
prova ATTESTED referenziata dalla foglia e copertura di ogni codice non nullo.
Le coppie arrivano senza frequenze. Semantic le ricostruisce dalla relazione
senza chiedere istanze. Per file e lotto le frequenze riguardano le coppie,
mentre H dei distinti riguarda i soli codici ripuliti e ordinati per UTF-16.
Una descrizione incompatibile rende ambiguo il codice con tutto il suo peso.
Un riesame di residui da solo non prova la copertura della nuova base.
Le nuove voci restano da sottoporre a THS. Nessuna adozione automatica.

Solo CSV v2 usa `ouf.onboarding.row-model.evidence.read` su `/csv-evidence`.
La richiesta riporta `practiceRef,analysisId,expectedVersion,profileHash,offset,limit`.
Ogni pagina restituisce `profileHash,offset,columns,notRecords,nextOffset`. Il campo obbligatorio
`notRecords` elenca in ordine strettamente crescente gli indici assoluti della pagina
segnati come non dati. Le prove coprono tutte le celle. Solo dopo la verifica si
saltano queste righe, senza rinumerare le altre. Controllare che il
profilo autorizzi tutte e sole le colonne INCLUDE. Il client richiede 512 righe per
pagina, fino a 4096 pagine, 2 MiB per pagina e `csv.max-bytes` complessivi (128 MiB) in memoria sul filo.
Una pagina corta avanza del numero effettivo di righe. Semantic salva insieme
pagina intermedia cifrata e cursore. Una risposta transitoria restituisce 503
con `Retry-After`. Solo una nuova richiesta autorizzata può riprendere la lettura.
Il controllo copre tenant, pratica, analisi, versione attesa, H del profilo,
file, colonne INCLUDE, base, generazione, configurazione e bundle IAM.
Semantic ricontrolla le pagine e confronta le frequenze degli originali e i
conteggi dei nulli a lettura finita. Una prova mancante produce
`VALUE_EVIDENCE_MISSING`. Nessun prefisso consente PASS.
Gli obblighi DEFERRED di SCHEMA restano a Ingestion e UDP.

### Liste native

Negoziare la major fra Semantic, Onboarding e MCP prima di usare la nuova forma.
Un lettore incompatibile blocca l'adozione. La v1 rimane chiusa e rifiuta `nativeList`.
In v2, solo una foglia INCLUDE/FIT senza `valueMapRef` e senza lettore VALUE_MAP_V1
può includere l'oggetto facoltativo e chiuso `leaf.nativeList`.

| Forma esatta | Vincolo e identità da verificare al lotto |
|---|---|
| `{"kind":"LIST"}` oppure `{"kind":"LIST","scope":"…"}` | `lista_locale`. La lista è identificata dal campo e dal valore. Solo un `ambito_lista` attestato permette di sostituire il campo con uno scope condiviso. |
| `{"kind":"CONCEPT","listField":"…"}` | `concetto_locale`. Il riferimento `lista_da` punta a un'altra foglia LIST, compare in `dependsOn` ed è nello stesso ambito di occorrenza. La voce è identificata dalla lista risolta e dal codice. |

Onboarding compila i riferimenti, Semantic controlla forma, ambito e prova, MCP
confronta il piano completo. Includere l'oggetto in H(plan) e nelle impronte dipendenti.
La sola verifica dello schema lascia i valori come obbligo al lotto.

## CSV con row-model v2 remoto e IAM attivi

La richiesta row-classes usa la forma descritta sopra. La risposta aggiunge
`catalogHash` e per ciascuna classe pubblicata nella release corrente
`publicationRef={semanticId,semanticVersion,revisionId,publicationSetId}`.
Il confronto `EXACT` richiede tutti i token originali dell'etichetta o del
nome locale della classe o proprietà, contigui e nello stesso ordine.
Si normalizzano maiuscole, accenti e separatori. Una frase letterale contenuta
in un'intestazione più lunga pesa meno dell'uguaglianza completa. La stessa
regola vale per i suggerimenti di classe. Solo le prove letterali concorrono
a punteggio, specificità, spareggi e raccomandazione. Alias, flessioni,
omissioni e proiezioni storiche sono prove `WEAK` utili solo per proporre.

La lista conserva tutte le classi restituite dal percorso storico e aggiunge
nuove classi solo nei posti liberi, fino a cinque. Se la classe vincente non
trova posto, la risposta omette la raccomandazione.
Con la negoziazione dinamica disabilitata il percorso storico conserva
ordinamento, segnali e lacune precedenti.

Il Gateway firma l'intera busta. Per assessment e adozione invia
`TableContext` accanto ad `Arguments`. Il digest degli argomenti esclude il contesto.
Sono ammessi al massimo otto suggerimenti e otto passi di percorso.
Il campo `rowClass` della ricerca ammette 512 caratteri. Usare il valore esatto
di `dataType` e conteggi con `0 <= invalidCount <= nonNullCount`.

Onboarding interpreta il CSV UTF-8 con separatore virgola o punto e virgola,
doppi apici, record LF o CRLF e BOM iniziale escluso dalla sola lettura.
L'impronta del file copre i byte originali. Semantic usa tutte le pagine JSON
delle colonne incluse, conserva i valori testuali anche su più righe e riceve
`null` per una cella vuota. Verifica gli offset e le frequenze del profilo.

Per la THS Onboarding invia `POST /api/internal/v1/semantic/row-model/terms`
con `{catalog,generation,terms}` e da 1 a 512 IRI distinti in ordine UTF-16.
La risposta ripete catalogo e generazione e restituisce nello stesso ordine
`{semanticId,semanticVersion,revisionId,publicationSetId,artifactType}` per ciascun
membro pubblicato attivo. Un termine assente invalida l'intera richiesta con
422 `SEM_TERM_NOT_IN_RELEASE`. Una release superata dà 409.

Per discovery e adozione `catalogHash` è il digest esadecimale minuscolo del
manifesto. Nel modello e nel pin lo stesso digest ha prefisso `sha256:`.
Omettere `catalogMembership`. Semantic verifica internamente l’appartenenza
della revisione alla pubblicazione. Calcolare `targetContextDigest` sul JSON
canonico di `targetProfile` senza prefisso. V34 riconcilia l’assessment per
soggetto verificato, `analysisId`, `expectedRevision`, ordinale e candidato.
Ripetere lo stesso comando senza cambiare contesto. Una differenza invalida
il riuso della ricevuta. L’adozione per `assessRef` richiede la delega HUMAN.

Per una pubblicazione v2 la risposta diretta e il campo `result` della
riconciliazione usano la stessa proiezione B4 di 13 campi. La chiave logica
dell'assessment identifica v2 anche dopo un cambio di configurazione. Il registro
interno conserva i tre metadati aggiuntivi. La busta di lettura mantiene
`historicalSnapshot` e `ownerStateMustBeRechecked`. Le adozioni storiche
conservano la propria forma.

### Pratiche CSV in bozza (D-147)

Il Gateway lega il certificato del chiamante al workload. Semantic verifica il
peer TLS, l'identità SERVICE di Onboarding, il tenant, l'audience IAM e il solo
scope `ouf.semantic.row-model.assess`. Per `assess` e `codelist` dinamici
il token è privo di `source_id`. La THS deve concedere al workload nel tenant
la regola `csv-draft-v2`. Semantic riconosce il membro `assess` del tenant
generato da `CsvDraftRule` su `semantic.row-model`, con attributi
`sourceMode=CSV` e `sourceState=DRAFT`. Il controllo della singola fonte usa
`resourceId` e `sourceRef` del pin. Prevale ogni DENY applicabile. Una regola
generica, un grant API o una politica assente o scaduta impediscono
il trattamento. Nessuna concessione automatica.

Onboarding verifica lo stato DRAFT della versione nativa prima di servire
il pin. La fase della verifica è distinta. Per una nuova pratica la discovery
iniziale (`row-classes`) risolve il profilo e registra in V34 il selettore
per tenant, fonte e H(source). La codelist può così precedere `VERIFYING`.
Senza selettore univoco Semantic nega la richiesta. Rilegge il pin tecnico
prima del salvataggio della prova e richiede una classificazione governata.
Non legge il documento `source`. Il proprietario verifica l'apertura della
revisione per le evidenze e il callback. Le pagine non contengono `basisHash`.

### Macchina a stati della verifica CSV e della consegna

Onboarding autorizza il passaggio a `VERIFYING`. Il comando `assess` autenticato
del servizio titolare contiene la testa (`practiceRef`, `expectedVersion`,
`basis.revision`). Onboarding costruisce la base dalla precedente e ricontrolla
la testa prima di inviare (`RowDraft.first`, `RowCsvPractice.assess`). Il pin
attivo lega pratica, profilo, asset, file e release. Il suo campo `version`
conta gli avanzamenti per `STALE` a partire da 1 e da solo non identifica la
revisione. L'analisi e l'identità della fonte devono rimanere le stesse.

La ripetizione HTTP deve coincidere con la testa locale. Una richiesta superata viene respinta prima di prendere il lease della consegna storica. Per una nuova ammissione
crescono sia versione sia revisione. Solo `CHANGES_REQUESTED` porta
`plan.change`, con numero e impronta della base immediatamente precedente
verificati contro la testa. Dopo `BLOCKED` o `STALE` il titolare lo omette.
Una verifica mai ammessa qui può essere superata solo per invalidazione.
Per scavalcare N revisioni mancanti servono quindi il comando del titolare
senza rettifica, almeno N avanzamenti del pin e almeno due transizioni di
pratica per ogni revisione in più (uscita da `VERIFYING` e nuovo ingresso).
V36 conserva `pin_version` sulla verifica anche se il selettore avanza.
Per le righe precedenti recupera il numero solo se il digest coincide ancora.
Un numero sconosciuto impedisce il salto. Nessuna riga sintetica per le
revisioni mancanti. Un esito del modello
`BLOCKED` con ricevuta è una consegna riuscita.

`RowModelCsvStore` governa tutte le transizioni. La verifica V34 contiene
l'attestazione in uscita, il checkpoint V32 conserva l'unico lease e il budget.
La vista `ouf_sem.row_model_csv_status` espone la loro fase congiunta.
V36 include anche i checkpoint storici o di profili installati senza verifica,
identificati dallo scope con pratica e revisione nulle. Un prefisso storico
può riprendere solo con lo stesso intento e budget.
V36 libera anche le prenotazioni residue di riletture già concluse. La verifica
deve essere `ACKED` con una ricevuta JSON di tipo oggetto e lo stesso `scope_hash`
univoco del checkpoint. La ricevuta resta nella verifica. La cancellazione
del checkpoint elimina per cascata solo le pagine di quello scope. Il campo
`snapshot_hash` identifica l'intento della lettura e può differire da `pin_hash`.

Catalogo, checkpoint CSV e outbox usano la stessa regola in `RowModelFailure`.
Si esaminano cause e successive eccezioni JDBC fino a 16 oggetti distinti.
Le credenziali errate, la configurazione incompatibile, i difetti di schema,
protocollo, TLS o integrità e l'annullamento prevalgono su ogni indizio di
indisponibilità. Cicli, catene incomplete e guasti senza prova restano bloccanti.
Sono transitori i guasti di connessione (classe 08 eccetto 08P01), la carenza
di risorse (53), 57P01–57P03, 40001, 40P01, 55P03 e i timeout comprovati
di istruzione, socket o pool. Per 57014 serve la diagnosi primaria di
`statement_timeout`. Spring traduce anche la cancellazione dell'utente in
`QueryTimeoutException`. Il solo tipo Spring in quel caso non basta.
La sospensione conserva prefisso e budget.
Per la consegna si conserva anche il corpo cifrato da riconciliare.
Il pin remoto e il controllo della fonte precedono l'ammissione. Nella stessa
transazione si blocca il selettore del tenant e si verifica il digest, si confronta
la testa completa e si riconosce l'eventuale ricevuta prima di contare i posti.
Un pin superato non crea né testa né checkpoint. Solo le righe storiche possono
avere un numero del pin sconosciuto. La verifica e il checkpoint sono visibili
insieme prima del controllo successivo del catalogo. Un guasto prima
dell'ammissione rimane a carico della ripresa di Onboarding. READING, PAUSED, SENDING e RETRY occupano
ciascuna **un posto** dei 32 per database, anche durante l'attesa.

#### Matrice del checkpoint per pratica e versione attesa

Le due parti hanno le stesse righe. «Resta» conserva lo stato della versione
osservata. «Nuova» apre un altro scope in `READING` se ammesso. «No» indica
un evento impossibile o respinto, seguito dal motivo. Ogni scrittura richiede
il lease corrente. Una risposta tardiva di una replica superata non ha effetto.
In attesa, il controllo dei guasti avviene alla ripresa autorizzata. Se la
richiesta fallisce prima di acquisire il lease, il checkpoint resta invariato.

| Stato | Ammissione o ripetizione | Pagina | Attestazione sigillata | Ricevuta valida | Ricevuta persa | Revisione successiva ammessa |
|---|---|---|---|---|---|---|
| Assente | READING con pin corrente e posto libero, verifica e checkpoint atomici, altrimenti resta assente | No, manca lease | No, manca verifica | No, nessun invio | No, nessun invio | Nuova, resta assente |
| READING | Resta, solo dopo scadenza lease riprende il prefisso | Resta, cifra e avanza il cursore per le pagine non finali | SENDING, solo la testa salva corpo e attore cifrati | No, manca sigillo | No, nessun invio | Nuova, vecchia esclusa dal sigillo |
| PAUSED | READING da next_at su comando riautorizzato | No, attesa | No, attesa | No, manca sigillo | No, nessun invio | Nuova, vecchia esclusa dal sigillo |
| SENDING | Resta, lease esclusivo sul corpo originale | No, corpo definitivo | No, già sigillata | ACKED, salva ricevuta e rilascia posto | RETRY, conserva byte e identità | Nuova, resta consegnabile il solo corpo storico |
| RETRY | SENDING da next_at, una replica o ripetizione della testa | No, corpo definitivo | No, già sigillata | No, serve lease di invio | No, attesa | Nuova, resta il recupero autonomo |
| ACKED | Resta, testa autorizzata prima del controllo dei posti, restituisce ricevuta senza checkpoint | No, conclusa | No, conclusa | Resta, duplicato senza effetto | Resta, ricevuta già locale | Nuova, conserva ricevuta storica |
| BLOCKED | No, blocco permanente | No, fermo | No, fermo | No, manca sigillo | No, nessun invio | Nuova, resta il blocco |
| EXHAUSTED | READING dall'inizio, con un posto già liberato | No, fermo | No, fermo | No, manca sigillo | No, nessun invio | Nuova, resta esaurito |
| RECONCILE | No se BLOCKED, altrimenti SENDING | No, corpo definitivo | No, già sigillata | No, lease decaduto | No, invii fermi | Nuova, conserva prove e causa |

| Stato | Revisione intermedia mai ammessa | Catalogo avanzato | Revoca esplicita | Perdita di trasporto comprovata | Finestra trascorsa | Riavvio |
|---|---|---|---|---|---|---|
| Assente | Resta assente, controlla il salto all'ammissione | Richiede nuova base corrente | Nega ingresso | 503 sul pin, resta assente e riprende Onboarding | No, nessun budget locale | Resta assente |
| READING | Resta, verifica il salto sulla nuova | BLOCKED al controllo | BLOCKED al controllo | PAUSED anche con zero pagine, conserva il prefisso | Rinnovata alla ripresa, EXHAUSTED se nessuno riprende | Resta, ripresa dopo lease su comando |
| PAUSED | Resta, verifica il salto sulla nuova | Nega vecchia base | Nega ripresa | 503 sul pin prima del lease, resta con budget e prefisso invariati | Rinnovata alla ripresa, EXHAUSTED se nessuno riprende | Resta fino a next_at |
| SENDING | Resta, nessun nuovo calcolo | RECONCILE, release diversa | RECONCILE, vieta invio | RETRY con stessi byte | Rinnovata dal worker | Resta, worker dopo lease |
| RETRY | Resta, nessun nuovo calcolo | RECONCILE alla ripresa | RECONCILE alla ripresa | Resta fino alla ripresa | Rinnovata dal worker | Resta fino a next_at |
| ACKED | Resta, verifica il salto sulla nuova | Conserva storico, nega vecchia base | Nega rilettura | Resta, nessun reinvio | No, budget chiuso | Resta con ricevuta senza budget |
| BLOCKED | Resta, nessuna ammissione implicita | Resta | Resta | No, fermo | No, già fermo | Resta |
| EXHAUSTED | Resta fino a un comando | Resta | Resta | No, fermo | Resta | Resta |
| RECONCILE | Resta, nessuna ammissione implicita | Resta | Resta | No, fermo | Resta, conserva causa | Resta con prove |

L'ACK elimina corpo, attore, pagine e checkpoint nella stessa transazione.
In RECONCILE restano corpo, pagine, sessione, tentativi e causa del fermo
(`BLOCKED` o `EXHAUSTED`), senza prenotazione di capacità. La perdita di trasporto include il rinnovo del
token anche nella lettura del pin di assessment. Prima del lease riprova
Onboarding con il suo budget persistente, dopo il lease riprova Semantic
per la consegna o attende la ripetizione del comando per le pagine. TLS, credenziali respinte
e risposte malformate fermano il tentativo come errori permanenti.

Con v2 remoto e IAM attivi, ogni replica cerca una consegna ogni cinque secondi.
Il lease dura 30 secondi. Dopo un arresto la stessa fase attiva è riacquisibile
alla scadenza del lease, consumando un tentativo. Per invio e ACK il lease
lega sessione e tentativo alla precisa verifica sigillata, anche storica.
La sola ammissione successiva non invalida il pin. Nessuna transazione
rimane aperta durante le chiamate. Onboarding deve restituire la stessa ricevuta
alla ripetizione identica anche se la pratica è avanzata.

Ogni 128 tentativi o 24 ore si apre una nuova finestra, che conserva sessione,
prefisso e passo più lento: il numero dei tentativi non chiude una verifica. Le attese sono di 5, 15, 60, 300 e poi 900 secondi più jitter fino al
20%, rispettando `Retry-After` se maggiore. Il controllo periodico libera solo il posto delle
letture che nessuno riprende. Un'attesa non occupa un posto
dal quinto tentativo o se supera 15 minuti. `Retry-After` vale fino a un giorno.

Un permesso mancante, una politica non aggiornata e un pin non ancora valido sono
attese: 403, con `Retry-After` se la verifica è già aperta, e stato PAUSED o RETRY.
Solo un DENY esplicito e un pin revocato sono una revoca. L'impronta della
verifica non comprende la politica dei permessi: conta quella in vigore a ogni passo.

La temporanea assenza del file di release o catalogo, un timeout o la
saturazione dell'outbox sospendono il lavoro. Una release diversa, una
violazione d'integrità, una revoca o una configurazione invalida fermano
la verifica. Prima della riconsegna si controllano la regola CSV attiva,
gli eventuali DENY sulla fonte risolta, la release, il pin e il lease.
Il worker usa le credenziali correnti del servizio. V35 conserva l'identità
originaria cifrata senza token. Per le consegne anteriori a V35 senza tale
identità serve una nuova richiesta autenticata entro il budget residuo.

Per `POST /api/internal/v1/semantic/consultation/get` con scope
`ouf.semantic.consultation.read` fornire `semanticId`, `revisionId` e
`publicationSetId`. La risposta contiene questi tre campi più
`semanticVersion`, `artifactType` e `status`.

## Prova di appartenenza al catalogo nel percorso storico

Per `termRef` inviare `TableContext.catalogMembership = {version:1,siblings:[...]}`. `catalogHash` è la radice Merkle dello snapshot delle coppie ammesse `(revisionId, publicationSetId)`. Usare lo stesso digest per le classi e per gli assess dello stesso snapshot. All’adozione inviare il digest corrente. La ricerca dei pubblicati fornisce i pin da verificare prima di includerli nello snapshot. Semantic ricostruisce la foglia dalla revisione `ACTIVE` e dalla sua prova di pubblicazione. Se manca la prova di appartenenza o la radice differisce, la risposta è 404 `SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND`.

1. Per ogni pin univoco, la foglia è `SHA256(0x00 || ASCII(revisionId) || ASCII(publicationSetId))`, con i due UUID in forma canonica minuscola da 36 caratteri.
2. Ordinare le foglie per byte unsigned. A ogni livello, accoppiare i nodi adiacenti e promuovere l’eventuale ultimo nodo spaiato. Un padre è `SHA256(0x01 || min(a,b) || max(a,b))`, con `a` e `b` digest binari da 32 byte ordinati per byte unsigned. Una foglia singola è la radice. Il catalogo vuoto ha digest `SHA256` della sequenza di byte vuota.
3. Codificare radice e fratelli in esadecimale minuscolo. `siblings` elenca fino a 64 fratelli dalla foglia alla radice. Saltare i livelli in cui il nodo è promosso. Un catalogo con una sola foglia usa `siblings:[]`.

## Limiti di D-129 in Semantic

Il passaggio `FIT` richiede una definizione del candidato legata byte per byte alla release locale, oppure un riferimento a una revisione `ACTIVE` con prova di pubblicazione Semantic. Le coppie con evidenza di release non verificata ricevono `CANDIDATE_RELEASE_UNPROVEN`. Domini assenti, espressioni RDF non risolte e relazioni di sottoclasse non dimostrate producono lacune. La trasformazione supportata è `IDENTITY/1` con `args:{ }`. Una trasformazione non supportata o la mancanza di una risoluzione a oggetto verificata impedisce `FIT`.

La migrazione V29 richiede `pgcrypto` e aggiunge solo `ouf_sem.discovery_assessment`. Il predecessore di riferimento è il sorgente `origin/main` a `0f36c98a315c55397edb98a8acbfa08f57caeec3`, con V1–V28. L’adozione usa l’operazione `ADOPT` già nota al predecessore. Abilitare il flag dopo migrazione, caricamento del mirror verificato e attivazione dei grant. Il ritorno all’immagine effettiva del predecessore su un PostgreSQL popolato richiede qualifica di rilascio, incluso il replay legacy dopo le nuove scritture.
