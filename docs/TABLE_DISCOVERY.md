# D-129 · Discovery tabellare in Semantic

I tre endpoint sono disponibili quando `OUF_SEM_REVIEW_BATCH_ENABLED=true`. La discovery nativa, il bridge preesistente e l’adozione per coppia continuano a usare i propri contratti. [OpenAPI](../openapi/semantic-v1.yaml) · [Schemi JSON 2020-12](../contracts/table-discovery-v1.json)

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

## Prova di appartenenza al catalogo

Per `termRef` inviare `TableContext.catalogMembership = {version:1,siblings:[...]}`. `catalogHash` è la radice Merkle dello snapshot delle coppie ammesse `(revisionId, publicationSetId)`. Usare lo stesso digest per le classi e per gli assess dello stesso snapshot. All’adozione inviare il digest corrente. La ricerca dei pubblicati fornisce i pin da verificare prima di includerli nello snapshot. Semantic ricostruisce la foglia dalla revisione `ACTIVE` e dalla sua prova di pubblicazione. Se manca la prova di appartenenza o la radice differisce, la risposta è 404 `SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND`.

1. Per ogni pin univoco, la foglia è `SHA256(0x00 || ASCII(revisionId) || ASCII(publicationSetId))`, con i due UUID in forma canonica minuscola da 36 caratteri.
2. Ordinare le foglie per byte unsigned. A ogni livello, accoppiare i nodi adiacenti e promuovere l’eventuale ultimo nodo spaiato. Un padre è `SHA256(0x01 || min(a,b) || max(a,b))`, con `a` e `b` digest binari da 32 byte ordinati per byte unsigned. Una foglia singola è la radice. Il catalogo vuoto ha digest `SHA256` della sequenza di byte vuota.
3. Codificare radice e fratelli in esadecimale minuscolo. `siblings` elenca fino a 64 fratelli dalla foglia alla radice. Saltare i livelli in cui il nodo è promosso. Un catalogo con una sola foglia usa `siblings:[]`.

## Limiti di D-129 in Semantic

Il passaggio `FIT` richiede una definizione del candidato legata byte per byte alla release locale, oppure un riferimento a una revisione `ACTIVE` con prova di pubblicazione Semantic. Le coppie con evidenza di release non verificata ricevono `CANDIDATE_RELEASE_UNPROVEN`. Domini assenti, espressioni RDF non risolte e relazioni di sottoclasse non dimostrate producono lacune. La trasformazione supportata è `IDENTITY/1` con `args:{ }`. Una trasformazione non supportata o la mancanza di una risoluzione a oggetto verificata impedisce `FIT`.

La migrazione V29 richiede `pgcrypto` e aggiunge solo `ouf_sem.discovery_assessment`. Il predecessore di riferimento è il sorgente `origin/main` a `0f36c98a315c55397edb98a8acbfa08f57caeec3`, con V1–V28. L’adozione usa l’operazione `ADOPT` già nota al predecessore. Abilitare il flag dopo migrazione, caricamento del mirror verificato e attivazione dei grant. Il ritorno all’immagine effettiva del predecessore su un PostgreSQL popolato richiede qualifica di rilascio, incluso il replay legacy dopo le nuove scritture.
