# Catalogo vivo e termini CSV

## Attivazione e pubblicazione

La proprietà `ouf.semantic.row-model.live-catalog` vale `false` per impostazione predefinita (`OUF_SEM_ROW_MODEL_LIVE_CATALOG`). Il percorso vivo richiede il modello remoto v2 con IAM e la migrazione V37. Per valutare e raccogliere termini serve anche `ouf.semantic.review-batch.enabled`. L'attivazione resta una decisione umana. A opzione spenta il worker usa il rilascio su file e le risposte storiche di discovery restano invariate.

Il file di rilascio autentica la base e il mirror. Il manifesto di catalogo contiene sempre `version`, `publicationSetId`, `turtle` (anche vuoto) e `valueMaps`: se `turtle` manca il caricamento v2 si ferma subito, perché il contratto dell'attestazione lo pretende. Il worker esistente legge l'ultimo insieme `PUBLISHED` per `publication_no`, sostituisce soltanto `publicationSetId` nel manifesto installato e conserva `version`, `valueMaps` e gli altri campi. Calcola SHA-256 del JSON canonico UTF-8 con `RowModelJson`. L'epoca interna cresce almeno di uno rispetto all'ultima ammessa e rispetta l'epoca minima dell'installazione. Una nuova pubblicazione di norma cambia hash e insieme, mentre la generazione del mirror resta uguale.

Il worker verifica il mirror fuori dalla transazione e riusa gli indici a parità di configurazione e impronta. Sotto la prenotazione di `RowModelCatalogAttempts` ricontrolla la testa con il lock di pubblicazione V26. Registra insieme la riga immutabile `row_model_live_catalog`, l'evento `RowModelOutbox` e il completamento della prenotazione. Un arresto dopo la pubblicazione THS lascia intatto l'insieme da cui ripartire. Più pubblicazioni tra due letture confluiscono nell'ultima vista completa. Una replica in ritardo può seguire un'epoca già ammessa con la stessa base e generazione. Durante la preparazione si legge ancora la vista ammessa.

Onboarding confronta il callback con il catalogo corrente anche sui replay. Finché l'evento attende conferma, il worker conserva quella vista per i primi cinque tentativi (circa sette minuti) e comunque per non più di 30 minuti dall'annuncio, anche con attese più lunghe chieste dal destinatario e anche al riavvio. Dopo l'ACK, un rifiuto o quei tentativi prende l'ultimo insieme disponibile: il suo evento sostituisce il precedente, che Onboarding non potrebbe più confermare, e ne ha tutto l'effetto. Una notifica rimasta da prima dell'attivazione non trattiene il catalogo. Un'istanza la cui installazione è già superata, per esempio ancora a opzione spenta dopo l'attivazione, smette di servire il modello e attende una nuova installazione. Non consuma i tentativi di caricamento condivisi e non blocca le altre. Cambiare la base richiede un'epoca installata maggiore. Per tornare ai file occorre un rilascio autorizzato che rispetti anche l'epoca raggiunta dall'outbox.

## Contratto MCP

Gli esempi mostrano i campi applicativi degli envelope Gateway firmati, senza credenziali. Identificativi, prove e scadenze sono illustrativi. Le rotte, gli scope, il soggetto HUMAN, i grant per analisi, le verifiche di proprietà e le chiavi di idempotenza esistenti restano obbligatori. Un pin comprende l'intero `catalog` e `generation`. Usare quelli della pratica restituiti da Onboarding. I digest in discovery sono esadecimali senza il prefisso `sha256:`.

Prima della prima pubblicazione il catalogo resta in attesa con 503 e `Retry-After`. Il worker riprende al primo sondaggio utile senza consumare prenotazioni di caricamento durante l'attesa. A installazione invariata cambia soltanto il manifesto in memoria e riusa gli indici verificati. Una replica segue al massimo tre manifesti per lettura. Se la testa continua ad avanzare restituisce 503 con `Retry-After` e conserva gli indici per la riconciliazione.

### Consultazione ordinaria e verifica CSV B5

MCP sceglie la rotta privata per B5 tramite `CSVPublication`, che resta nel client. Entrambe le rotte Gateway inoltrano la richiesta a `POST /api/internal/v1/semantic/consultation/get`. Semantic distingue le due letture dal campo `purpose` della ricevuta firmata. Restano invariati i campi, la chiave e il dominio HMAC `ouf-semantic-read-owner-v1.`. HTTP, HTTPS e gli header del proxy non influiscono sulla scelta. Semantic rifiuta un purpose sconosciuto o incompatibile con la rotta e la capability firmate.

- **Consultazione ordinaria** (`mcp-semantic-get`, `semantic-read-owner`). Semantic restituisce il dettaglio storico anche per l'insieme corrente e con entrambi gli scope. Il resolver ammette la revisione omessa per DATATYPE e VALUE_MAP. Gli schemi di ingresso MCP e Gateway continuano a richiederla. A v2 spento resta obbligatorio `ouf.semantic.read`. Con v2 attivo basta questo scope oppure `ouf.semantic.consultation.read`.
- **Verifica CSV B5** (`row-model-get`, `semantic-row-model-read-owner`). Solo il firmatario privato del Gateway deve emettere questo purpose. Servono v2 attivo (`RowModelPins` presente), scope firmato `ouf.semantic.consultation.read`, revisione esplicita, insieme corrente e membro attivo. Semantic legge la release del tenant prima e dopo la verifica. Se cambia, anche solo nella generazione, la verifica fallisce. In caso di errore non viene mai restituito il dettaglio ordinario. La risposta contiene esattamente `semanticId`, `semanticVersion`, `revisionId`, `publicationSetId`, `artifactType` e `status`. MCP rifiuta campi mancanti o aggiuntivi.

Entrambe le letture richiedono il grant HUMAN sulla capability `ouf.semantic.consultation.read`. L'equivalenza dei due scope nella policy vale solo per questa operazione READ a v2 attivo. Authorization valuta il principale firmato con i suoi scope originali e conserva i dinieghi espliciti. Il limite di risposta di `semantic.get` resta 262144 byte. Coordinare l'aggiornamento del firmatario Gateway con Semantic perché una ricevuta ordinaria sulla rotta privata produce il dettaglio, che MCP rifiuta come prova CSV.

### Valori letterali generici

Una proprietà dati con codominio `rdfs:Literal` ammette ogni valore letterale di tipo noto, mai un IRI. `rdf:PlainLiteral` ammette soltanto testo. Nella classifica viene prima il tipo XSD esatto, poi l'estensione da intero a decimale, infine il letterale generico. Il tipo pubblicato resta quello del lettore. La ricerca e la ricevuta applicano la regola a catalogo vivo acceso, la verifica finale al contratto `ouf.row-model.v2`. A catalogo spento e nel contratto v1 nulla cambia. Altri tipi XSD, come `xsd:int` e `xsd:gYear`, restano fuori perché richiedono il controllo dei limiti.

### Testo verso un indirizzo (`xsd:anyURI`)

Ogni testo è una forma lessicale valida di `xsd:anyURI` ([XSD 1.1, parte 2, 3.3.17](https://www.w3.org/TR/xmlschema11-2/#anyURI)): un indirizzo senza schema è un riferimento relativo. Con le regole della pubblicazione automatica una colonna di testo è quindi ammessa verso una proprietà dati con codominio `xsd:anyURI`, anche come membro di un'unione. Le altre dichiarazioni di codominio devono valere tutte come prima.

* Le celle restano come sono: nessun prefisso (`mailto:`, `https://`) e nessuna conversione. Il tipo pubblicato resta quello del lettore, `xsd:string`.
* La ricevuta riporta l'evidenza `TEXT_IN_ANY_URI` con `converted=false` e `addressChecked=false`: nessuno ha verificato che i valori siano indirizzi.
* La ricerca per colonna aggiunge il motivo `TEXT_SHAPE` e mai `TYPE_COMPATIBLE`. Una colonna di soli interi, codici numerici o date non riceve la proposta.
* Le ricevute con questa evidenza dichiarano `d129-assess-v8`, oppure `d129-assess-v9` se dipendono anche dalle regole per colonna. Le altre conservano versione e chiave, e un rifiuto precedente non blocca la nuova valutazione. La verifica finale applica la stessa regola al contratto `ouf.row-model.v2`.

### Ricerca di pubblicati

Con il catalogo vivo attivo, i filtri di dominio di `search` e `search-batch` includono anche i domini storici del mirror (`mirror_domain_projection`). Possono quindi trovare termini in più anche senza pin.

Con il catalogo vivo attivo, per `POST /api/internal/v1/semantic/consultation/search-batch` (`ouf.semantic.search.batch`) MCP aggiunge agli `Arguments` il campo opzionale `publicationSetId` preso dal pin. È un UUID canonico. Semantic seleziona l'appartenenza a quell'insieme prima del ranking, compresi i termini pubblicati in passato e mantenuti attivi. Restano i controlli di visibilità per artefatto. Senza campo vale la ricerca storica sull'ultima pubblicazione. Un UUID malformato o il campo inviato a opzione spenta producono 400. Nessun risultato autorizza un cambio di pin.

```json
{
  "contract": "ouf.semantic.published-batch.v1",
  "publicationSetId": "11111111-1111-4111-8111-111111111111",
  "limitPerIntent": 3,
  "intents": [
    {
      "intentId": "c0",
      "intent": "focale",
      "preferredLanguages": [
        "it"
      ],
      "requestedArtifactType": "PROPERTY",
      "context": {}
    }
  ]
}
```

Prima del lotto la risposta è

```json
{
  "contract": "ouf.semantic.published-batch.v1",
  "results": [
    {
      "intentId": "c0",
      "state": "NONE",
      "hasMore": false,
      "hits": []
    }
  ]
}
```

Ripetendo la stessa richiesta con `publicationSetId` del nuovo pin si ottiene

```json
{
  "contract": "ouf.semantic.published-batch.v1",
  "results": [
    {
      "intentId": "c0",
      "state": "MATCH",
      "hasMore": false,
      "hits": [
        {
          "semanticId": "https://w3id.org/italia/onto/Orbite/focale",
          "semanticVersion": "1.0.0",
          "revisionId": "11111111-1111-4111-8111-111111111117",
          "publicationSetId": "11111111-1111-4111-8111-111111111112",
          "score": 100,
          "reasons": [
            "EXACT_LABEL",
            "PREFERRED_LANGUAGE"
          ]
        }
      ]
    }
  ]
}
```

### Classe della riga

`POST /api/internal/v1/semantic/discovery/row-classes` riceve gli stessi `Arguments`. La classe scelta nel mirror può essere provvisoria.

```json
{
  "analysisId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "profile": {
    "profileId": "11111111-1111-4111-8111-111111111113",
    "profileVersion": 1,
    "unitRef": "table:0",
    "schemaHash": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
    "profileDigest": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
  },
  "catalogHash": "8a0ef65cad8bfe105d42c5735dc9509cac02ed71c4e5faaa63e1d114923b93db",
  "profileSummary": {
    "rowCount": 3,
    "columns": [
      {
        "ordinal": 0,
        "name": "Focale",
        "dataType": "INTEGER",
        "nonNullCount": 3
      }
    ]
  },
  "hints": [
    "Strumento"
  ]
}
```

In modalità viva ciascuna classe espone `published`, nullo se manca. Per le classi attive rimane anche `publicationRef` con lo stesso oggetto a quattro campi.

```json
{
  "candidates": [
    {
      "classRef": "https://w3id.org/italia/onto/Orbite/Strumento",
      "definition": {
        "text": "Strumento usato per osservare il passaggio.",
        "predicate": "http://www.w3.org/2000/01/rdf-schema#comment",
        "sourceRef": "urn:ouf:ontopia:checkout:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/Ontologie/Fixture/v1.0/model.ttl",
        "release": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        "fileSha256": "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
      },
      "evidence": [
        {
          "code": "HINT_CLASS_LABEL",
          "details": {
            "hint": "Strumento"
          }
        },
        {
          "code": "DOMAIN_COMPATIBLE",
          "ordinal": 0,
          "details": {
            "propertyIri": "https://w3id.org/italia/onto/Orbite/focale",
            "domain": "https://w3id.org/italia/onto/Orbite/Strumento",
            "dataType": "INTEGER",
            "nonNullCount": 3
          }
        }
      ],
      "gaps": [],
      "published": null
    }
  ],
  "recommendedRef": "https://w3id.org/italia/onto/Orbite/Strumento",
  "catalogHash": "8a0ef65cad8bfe105d42c5735dc9509cac02ed71c4e5faaa63e1d114923b93db"
}
```

### Valutazione della colonna e del percorso

`POST /api/internal/v1/semantic/discovery/assess` mantiene gli input D-129. Il candidato della discovery ordinaria si indica con la coppia richiesta/candidato. Per un risultato pubblicato si usa invece `{"termRef":"11111111-1111-4111-8111-111111111117"}`. Il percorso contiene tutti gli IRI delle proprietà in ordine, incluso il terminale. Esempio dei campi firmati

```json
{
  "Arguments": {
    "analysisId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "expectedRevision": 1,
    "candidate": {
      "requestId": "11111111-1111-4111-8111-111111111131",
      "candidateId": "11111111-1111-4111-8111-111111111132"
    },
    "target": {
      "ordinal": 0,
      "subjectRef": "https://w3id.org/italia/onto/Orbite/Strumento",
      "path": [
        "https://w3id.org/italia/onto/Orbite/focale"
      ],
      "transform": {
        "id": "IDENTITY",
        "version": 1,
        "args": {}
      }
    }
  },
  "TableContext": {
    "profile": {
      "profileId": "11111111-1111-4111-8111-111111111113",
      "profileVersion": 1,
      "unitRef": "table:0",
      "schemaHash": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
      "profileDigest": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
    },
    "catalogHash": "8a0ef65cad8bfe105d42c5735dc9509cac02ed71c4e5faaa63e1d114923b93db",
    "rowClassRef": "https://w3id.org/italia/onto/Orbite/Strumento",
    "targetContextDigest": "3537b63e35d65df554837370327a4e19ba56c27c645565ca137263ea25de3c67",
    "targetProfile": {
      "ordinal": 0,
      "subjectRef": "https://w3id.org/italia/onto/Orbite/Strumento",
      "dataType": "INTEGER",
      "nonNullCount": 3,
      "invalidCount": 0
    }
  }
}
```

La risposta viva dichiara `published` per il candidato e per ogni termine. Un FIT fornisce una ricevuta per ciascun IRI distinto. La ricevuta esterna coincide con quella del terminale. Le prove hanno lo stesso contesto, la stessa autorità e scadenza, al massimo 15 minuti e comunque entro la validità del candidato. Per una proprietà terminale già pubblicata, `termRef` usa le asserzioni della revisione nel pin anche se il mirror non contiene la proprietà.

```json
{
  "verdict": "FIT",
  "assessRef": "11111111-1111-4111-8111-111111111142",
  "bindingHash": "5555555555555555555555555555555555555555555555555555555555555555",
  "expiresAt": "2026-12-15T20:30:00Z",
  "evidence": [
    {
      "code": "IDENTITY_TRANSFORM",
      "ordinal": 0,
      "details": {
        "version": 1
      }
    },
    {
      "code": "TYPED_TARGET_PROFILE",
      "ordinal": 0,
      "details": {
        "dataType": "INTEGER",
        "nonNullCount": 3,
        "invalidCount": 0,
        "targetContextDigest": "3537b63e35d65df554837370327a4e19ba56c27c645565ca137263ea25de3c67"
      }
    },
    {
      "code": "ASSERTED_DOMAIN",
      "details": {
        "triple": {
          "subject": "https://w3id.org/italia/onto/Orbite/focale",
          "predicate": "http://www.w3.org/2000/01/rdf-schema#domain",
          "object": "https://w3id.org/italia/onto/Orbite/Strumento",
          "release": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        }
      }
    },
    {
      "code": "ASSERTED_RANGE",
      "details": {
        "triple": {
          "subject": "https://w3id.org/italia/onto/Orbite/focale",
          "predicate": "http://www.w3.org/2000/01/rdf-schema#range",
          "object": "http://www.w3.org/2001/XMLSchema#integer",
          "release": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        }
      }
    },
    {
      "code": "ASSERTED_PROPERTY_TYPE",
      "details": {
        "triple": {
          "subject": "https://w3id.org/italia/onto/Orbite/focale",
          "predicate": "http://www.w3.org/1999/02/22-rdf-syntax-ns#type",
          "object": "http://www.w3.org/2002/07/owl#DatatypeProperty",
          "release": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        }
      }
    }
  ],
  "gaps": [],
  "reasonCodes": [],
  "published": null,
  "terms": [
    {
      "semanticId": "https://w3id.org/italia/onto/Orbite/Strumento",
      "artifactType": "CLASS",
      "role": "ROW_CLASS",
      "published": null,
      "assessRef": "11111111-1111-4111-8111-111111111141",
      "bindingHash": "4444444444444444444444444444444444444444444444444444444444444444"
    },
    {
      "semanticId": "https://w3id.org/italia/onto/Orbite/focale",
      "artifactType": "PROPERTY",
      "role": "COLUMN",
      "published": null,
      "assessRef": "11111111-1111-4111-8111-111111111142",
      "bindingHash": "5555555555555555555555555555555555555555555555555555555555555555"
    }
  ]
}
```

Dopo il cambio pin, un elemento di `terms` già disponibile ha questa forma

```json
{
  "semanticId": "https://w3id.org/italia/onto/Orbite/focale",
  "artifactType": "PROPERTY",
  "role": "COLUMN",
  "published": {
    "semanticId": "https://w3id.org/italia/onto/Orbite/focale",
    "semanticVersion": "1.0.0",
    "revisionId": "11111111-1111-4111-8111-111111111117",
    "publicationSetId": "11111111-1111-4111-8111-111111111112"
  },
  "assessRef": "11111111-1111-4111-8111-111111111148",
  "bindingHash": "8888888888888888888888888888888888888888888888888888888888888888"
}
```

Per esempio, dalla riga Occultazione il percorso `[osservataCon, focale]` (IRI completi) produce nell'ordine Occultazione (`ROW_CLASS`), osservataCon (`LINK`), Strumento (`RANGE_CLASS`) e focale (`COLUMN`). Semantic verifica domini, tipi e intervalli, deduplica per IRI e usa la proiezione **PROPERTY** anche per le 835 relazioni presenti sotto entrambi i tipi. Il tipo RDF `owl:ObjectProperty` resta nella fonte. Onboarding ammette PROPERTY anche sui passaggi intermedi e lo richiede ai terminali. Una RELATIONSHIP già pubblicata può essere riutilizzata come collegamento.

La disponibilità si determina durante la valutazione col pin. La pagina generica di discovery non ha contesto di pratica e resta invariata. Un verdetto diverso da FIT restituisce `terms: []`. La deprecazione di un termine a pin invariato produce una ricevuta distinta con `PUBLISHED_TERM_NOT_ACTIVE`, anche dopo un esito negativo già salvato. Un percorso incompleto richiede chiarimento o esclusione motivata e visibile. Un FIT con `published: null` va raccolto anche se serve come chiave. Non trasformarlo in EXCLUDE.

### Adozione e lotto

Per MCP, `expectedRowVersion` è il valore intero **maggiore o uguale a zero** di `artifact_revision.row_version` sia per DRAFT sia per ACTIVE. Zero è una versione valida anche dopo la pubblicazione. Trasmettere il valore ricevuto senza incrementarlo. Il campo è distinto da `expectedRevision` dell'analisi, che parte da uno.

Per le nuove adozioni OntoPiA la definizione originale resta nello snapshot RDF. Solo gli IRI espliciti del dominio e, per i collegamenti, del codominio alimentano la ricerca. Un'unione anonima non genera domini singoli: la ricerca la rilegge dallo snapshot, secondo le [regole sulle unioni](ONTOPIA_MIRROR.md#domini-dichiarati-come-unione-di-classi). V38 distingue i riferimenti esterni dalle dipendenze locali solo per la proiezione originale attestata. Il lotto conserva i legami con le classi locali presenti alla validazione. La scheda THS mostra `adoptionNote`. Restano necessari l'editore documentato e la prova di compatibilità con il CSV. Un collegamento pubblicato discordante produce `INSUFFICIENT_EVIDENCE` con `PUBLISHED_LINK_MISMATCH`, senza ricevute FIT.

1. Unire i `terms` delle colonne scelte per IRI, controllando tipo e pin. Conservare la ricevuta di una colonna che usa realmente il termine. Le voci con `published` valorizzato sono già disponibili. Se non manca nulla, procedere direttamente alla verifica Onboarding.
2. Per ogni termine mancante usare `POST /api/semantic/v1/proposal-commands/adopt` con una chiave diversa per termine e ricevuta. Riutilizzarla per il replay identico, anche dopo un esito ambiguo. Riconciliare con la lettura del comando. Il grant di sviluppo non autorizza l'adozione né la pubblicazione.

```json
{
  "Arguments": {
    "commandKey": "11111111-1111-4111-8111-111111111191",
    "analysisId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "assessRef": "11111111-1111-4111-8111-111111111141"
  },
  "IdempotencyKey": "11111111-1111-4111-8111-111111111191",
  "TableContext": {
    "profileDigest": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
    "catalogHash": "8a0ef65cad8bfe105d42c5735dc9509cac02ed71c4e5faaa63e1d114923b93db",
    "rowClassRef": "https://w3id.org/italia/onto/Orbite/Strumento"
  }
}
```

La ricevuta di bozza mantiene il formato esistente. Per una classe o un collegamento Semantic registra il candidato esatto del mirror nella transazione di adozione. Gli ID di quel candidato possono differire da quelli della colonna.

```json
{
  "requestId": "11111111-1111-4111-8111-111111111151",
  "candidateId": "11111111-1111-4111-8111-111111111152",
  "artifactId": "11111111-1111-4111-8111-111111111153",
  "revisionId": "11111111-1111-4111-8111-111111111116",
  "expectedRowVersion": 0,
  "semanticId": "https://w3id.org/italia/onto/Orbite/Strumento",
  "semanticVersion": "1.0.0",
  "status": "DRAFT",
  "origin": "DISCOVERY",
  "assessRef": "11111111-1111-4111-8111-111111111141",
  "targetOrdinal": 0,
  "bindingHash": "4444444444444444444444444444444444444444444444444444444444444444",
  "provenance": {
    "providerId": "ONTOPIA_MIRROR",
    "canonicalUri": "https://w3id.org/italia/onto/Orbite/Strumento",
    "sourceLocation": "urn:ouf:ontopia:checkout:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/Ontologie/Fixture/v1.0/model.ttl",
    "publisher": "https://example.test/planetario",
    "license": null,
    "licenseWarning": "licenza mancante",
    "snapshotId": "11111111-1111-4111-8111-111111111188",
    "rdfSha256": "6666666666666666666666666666666666666666666666666666666666666666",
    "ontologySha256": "7777777777777777777777777777777777777777777777777777777777777777"
  },
  "receiptSemantics": "DURABLE_COMMAND_RESULT_NOT_CURRENT_STATE",
  "runtimeAuthorityIssued": false,
  "notReleaseAcceptance": true
}
```

Un termine attivo si risolve nell'insieme selezionato, anche quando il primo evento di pubblicazione ne indicava un altro. Una revisione estranea all'insieme è respinta. Il terminale proveniente da discovery conserva `requestId` e `candidateId` anche in ACTIVE e nella rilettura della ricevuta. I due ID restano nulli per un `termRef` pubblicato e per gli altri membri già attivi del percorso. Esempio con `termRef`

```json
{
  "requestId": null,
  "candidateId": null,
  "artifactId": "11111111-1111-4111-8111-111111111154",
  "semanticId": "https://w3id.org/italia/onto/Orbite/focale",
  "semanticVersion": "1.0.0",
  "revisionId": "11111111-1111-4111-8111-111111111117",
  "publicationSetId": "11111111-1111-4111-8111-111111111112",
  "expectedRowVersion": 0,
  "status": "ACTIVE",
  "origin": "PUBLISHED",
  "assessRef": "11111111-1111-4111-8111-111111111148",
  "targetOrdinal": 0,
  "bindingHash": "8888888888888888888888888888888888888888888888888888888888888888"
}
```

3. Validare ciascuna bozza con `/validate`, raccogliere le revisioni verdi con `/review` e `batchAction=ADD`, sempre con **reviewContextRef uguale ad analysisId**. Verificare che tutti gli ADD restituiscano lo stesso `reviewBatchId`. Inviare un solo SUBMIT alla fine. Usare il limite `maxItems` restituito dal servizio, comunque al massimo 100. Annunciare in anticipo gli eventuali lotti successivi e verificare anche `remainingBatchId` e `remainingCount` per il limite di dimensione della scheda. Restano i formati di validazione, raccolta, decisione e lettura del lotto già in uso.
4. La persona autorizzata esamina la scheda di `GET /api/trusted-human/v1/semantic-approval-challenges/{reviewBatchId}` (senza corpo). Ogni elemento CSV mantiene `adoptionProvenance` e aggiunge `csvReview` congelato alla sottomissione. Ecco la porzione interessata di `items[0]`

```json
{
  "semantic_id": "https://w3id.org/italia/onto/Orbite/Strumento",
  "artifact_type": "CLASS",
  "adoptionProvenance": {
    "providerId": "ONTOPIA_MIRROR",
    "canonicalUri": "https://w3id.org/italia/onto/Orbite/Strumento",
    "sourceLocation": "urn:ouf:ontopia:checkout:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/Ontologie/Fixture/v1.0/model.ttl",
    "publisher": "https://example.test/planetario",
    "license": null,
    "licenseWarning": "licenza mancante",
    "snapshotId": "11111111-1111-4111-8111-111111111188",
    "rdfSha256": "6666666666666666666666666666666666666666666666666666666666666666",
    "ontologySha256": "7777777777777777777777777777777777777777777777777777777777777777"
  },
  "csvReview": {
    "definition": "Strumento usato per osservare il passaggio.",
    "source": "urn:ouf:ontopia:checkout:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/Ontologie/Fixture/v1.0/model.ttl",
    "use": "Indica che cosa rappresenta ogni riga del CSV.",
    "profileId": "11111111-1111-4111-8111-111111111113",
    "consequence": "Con l'approvazione il termine viene pubblicato e diventa disponibile anche alle altre pratiche."
  }
}
```

5. Attendere la decisione umana in THS. Pubblicazione, notifica e conferma della pratica sono passi distinti. Dopo l'approvazione verificare tutte le revisioni nel nuovo pin, anche se una pubblicazione concorrente ha prodotto un insieme ulteriore. Rileggere versione e pin da Onboarding anche prima della prima proposta. Conservare le scelte ancora valide, rinnovare le prove e richiedere la conferma separata della pratica. Revisione parziale, rifiuto o scadenza non autorizzano l'uso dei termini mancanti.

## Contratto Onboarding invariato

`POST /api/internal/v1/semantic/row-model/catalog` con scope `ouf.semantic.row-model.read` richiede un corpo vuoto. Esempio dopo il lotto

```json
{
  "catalog": {
    "version": "v1",
    "publicationSetId": "11111111-1111-4111-8111-111111111112",
    "hash": "sha256:c0f3cf189f6f9655421d09a380dca3505fc210dc69a0eb6e403ac28e2dbe2559"
  },
  "generation": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
}
```

`POST /api/internal/v2/onboarding/row-model/catalog-changed` riusa lo stesso evento a ogni tentativo e riceve 204 senza corpo. Onboarding invalida le bozze aperte e marca STALE. Le pratiche confermate conservano il pin, le revisioni e il significato già registrati.

```json
{
  "eventId": "11111111-1111-4111-8111-111111111189",
  "catalog": {
    "version": "v1",
    "publicationSetId": "11111111-1111-4111-8111-111111111112",
    "hash": "sha256:c0f3cf189f6f9655421d09a380dca3505fc210dc69a0eb6e403ac28e2dbe2559"
  },
  "generation": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
}
```

`POST /api/internal/v1/semantic/row-model/terms` riceve al massimo 512 IRI distinti ordinati, con lo stesso scope di lettura. Esempio

```json
{
  "catalog": {
    "version": "v1",
    "publicationSetId": "11111111-1111-4111-8111-111111111112",
    "hash": "sha256:c0f3cf189f6f9655421d09a380dca3505fc210dc69a0eb6e403ac28e2dbe2559"
  },
  "generation": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
  "terms": [
    "https://w3id.org/italia/onto/Orbite/Strumento",
    "https://w3id.org/italia/onto/Orbite/focale"
  ]
}
```

La risposta conserva l'ordine e i cinque campi previsti per termine

```json
{
  "catalog": {
    "version": "v1",
    "publicationSetId": "11111111-1111-4111-8111-111111111112",
    "hash": "sha256:c0f3cf189f6f9655421d09a380dca3505fc210dc69a0eb6e403ac28e2dbe2559"
  },
  "generation": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
  "terms": [
    {
      "semanticId": "https://w3id.org/italia/onto/Orbite/Strumento",
      "semanticVersion": "1.0.0",
      "revisionId": "11111111-1111-4111-8111-111111111116",
      "publicationSetId": "11111111-1111-4111-8111-111111111112",
      "artifactType": "CLASS"
    },
    {
      "semanticId": "https://w3id.org/italia/onto/Orbite/focale",
      "semanticVersion": "1.0.0",
      "revisionId": "11111111-1111-4111-8111-111111111117",
      "publicationSetId": "11111111-1111-4111-8111-111111111112",
      "artifactType": "PROPERTY"
    }
  ]
}
```

Se manca un solo IRI, l'intera richiesta restituisce 422

```json
{
  "code": "SEM_TERM_NOT_IN_RELEASE"
}
```

Su 409 per vista superata o `SEM_ASSESS_BINDING_STALE`, rileggere il pin e rivalutare. Se il 409 riporta `reason` `PUBLISHED_DEFINITION_DIFFERS`, la definizione adottata e pubblicata è diversa da quella del mirror. Ripetere lo stesso candidato dà sempre lo stesso esito, quindi va valutata la revisione pubblicata con `termRef`. Un termine pubblicato senza snapshot RDF viene invece valutato sulla sua definizione pubblicata, anche quando il candidato arriva dal mirror. Su indisponibilità temporanea, 503 con `Retry-After`, sospendere il lavoro dipendente conservando intento, budget e checkpoint. Errori infrastrutturali permanenti richiedono intervento. Per la ricerca con pin una risposta temporanea può avere il corpo

```json
{
  "code": "SEM_BATCH_UNAVAILABLE"
}
```

## Verifiche

`SemanticConsultationV2Test` usa ricevute firmate di prova e richieste servlet HTTP e HTTPS simulate. Verifica la distinzione tra i due purpose, il principale usato da Authorization, i vincoli B5 e il rifiuto delle ricevute su rotte incompatibili. La presenza dei domini storici nelle ricerche è verificata da `PublishedCompatibilityTest` e `PublishedHierarchyRuntimeTest`. La firma prodotta dal Gateway sulla rotta privata va verificata nell'integrazione con MCP.

`LiveCatalogTest` usa il costruttore reale dello snapshot su un dominio astronomico sintetico. `LivePublishedBatchTest` verifica il trasporto firmato con MockMvc. `LiveCatalogRuntimeTest` richiede il PostgreSQL isolato della suite e simula il pin di Onboarding e il callback. La conferma effettiva di una pratica e l'interoperabilità fra i tre servizi richiedono una prova integrata separata.
