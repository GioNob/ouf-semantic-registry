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

Per v2 il grant specifico riguarda `sourceId`, come `resourceId` o attributo
`sourceRef`. Semantic risolve la regola di installazione nel tenant del client
Onboarding usando fonte e `profileHash=H(source)`. Su `/assess` confronta anche
l'intero `unitProfileRef`. Il pin di schema dell'unità può differire da H della
proiezione. Un grant generico o per il solo UUID del profilo non basta.

`POST /api/internal/v1/semantic/row-model/codelist` richiede il medesimo SERVICE, scope
`ouf.semantic.row-model.assess` e grant di fonte di `/assess`. Il comando contiene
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
Ogni pagina restituisce `profileHash,offset,columns,nextOffset`. Controllare che il
profilo autorizzi tutte e sole le colonne INCLUDE. Il client richiede 512 righe per
pagina, fino a 4096 pagine, 2 MiB per pagina e 32 MiB complessivi in memoria sul filo.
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

## Prova di appartenenza al catalogo

Per `termRef` inviare `TableContext.catalogMembership = {version:1,siblings:[...]}`. `catalogHash` è la radice Merkle dello snapshot delle coppie ammesse `(revisionId, publicationSetId)`. Usare lo stesso digest per le classi e per gli assess dello stesso snapshot. All’adozione inviare il digest corrente. La ricerca dei pubblicati fornisce i pin da verificare prima di includerli nello snapshot. Semantic ricostruisce la foglia dalla revisione `ACTIVE` e dalla sua prova di pubblicazione. Se manca la prova di appartenenza o la radice differisce, la risposta è 404 `SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND`.

1. Per ogni pin univoco, la foglia è `SHA256(0x00 || ASCII(revisionId) || ASCII(publicationSetId))`, con i due UUID in forma canonica minuscola da 36 caratteri.
2. Ordinare le foglie per byte unsigned. A ogni livello, accoppiare i nodi adiacenti e promuovere l’eventuale ultimo nodo spaiato. Un padre è `SHA256(0x01 || min(a,b) || max(a,b))`, con `a` e `b` digest binari da 32 byte ordinati per byte unsigned. Una foglia singola è la radice. Il catalogo vuoto ha digest `SHA256` della sequenza di byte vuota.
3. Codificare radice e fratelli in esadecimale minuscolo. `siblings` elenca fino a 64 fratelli dalla foglia alla radice. Saltare i livelli in cui il nodo è promosso. Un catalogo con una sola foglia usa `siblings:[]`.

## Limiti di D-129 in Semantic

Il passaggio `FIT` richiede una definizione del candidato legata byte per byte alla release locale, oppure un riferimento a una revisione `ACTIVE` con prova di pubblicazione Semantic. Le coppie con evidenza di release non verificata ricevono `CANDIDATE_RELEASE_UNPROVEN`. Domini assenti, espressioni RDF non risolte e relazioni di sottoclasse non dimostrate producono lacune. La trasformazione supportata è `IDENTITY/1` con `args:{ }`. Una trasformazione non supportata o la mancanza di una risoluzione a oggetto verificata impedisce `FIT`.

La migrazione V29 richiede `pgcrypto` e aggiunge solo `ouf_sem.discovery_assessment`. Il predecessore di riferimento è il sorgente `origin/main` a `0f36c98a315c55397edb98a8acbfa08f57caeec3`, con V1–V28. L’adozione usa l’operazione `ADOPT` già nota al predecessore. Abilitare il flag dopo migrazione, caricamento del mirror verificato e attivazione dei grant. Il ritorno all’immagine effettiva del predecessore su un PostgreSQL popolato richiede qualifica di rilascio, incluso il replay legacy dopo le nuove scritture.
