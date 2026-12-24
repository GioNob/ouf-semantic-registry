# D-175 · Colonne CSV tipizzate in Semantic

## Configurazione

`ouf.semantic.row-model.csv-reader-proofs-v1` è disattivata per difetto. L'attivazione richiede il percorso remoto v2 con pin dinamico. Onboarding apre la pratica e invia il pin autenticato con il marcatore `typedColumns` e il documento di trasporto in `readerProofs`. La configurazione storica conserva i propri formati e le proprie impronte.

Gateway convalida la richiesta assess JSON v2. MCP invia `INTEGER_V1` o `DATE_ISO_V1`, versione 1, con il solo argomento `proofHash`. Il profilo contiene `ordinal`, `subjectRef`, `dataType`, `nonNullCount` e `invalidCount`. La risposta esprime `bindingHash` in esadecimale. L'evidenza `assessment-N` nel piano usa il prefisso `sha256:`.

## Ricevute e revisioni

Il primo assess tipizzato associa al digest del pin l'ambito delegato, il batch MCP (`analysisId` discovery) e la sua `expectedRevision` intera. Le ricevute tipizzate del piano devono corrispondere tutte a questa associazione. L'ammissione R1 registra separatamente l'UUID del modello inviato da Onboarding. La successione delle basi usa `basis.revision`, indipendente dalla revisione MCP.

R1 controlla il lettore, la proprietà e il tipo provato dalla ricevuta su tutta la colonna, prima della selezione dei gruppi. La lettura della ricevuta conserva la scadenza originale. Ogni nuova adozione richiede il controllo di validità in `requireFit`.

## Codominio a unione di tipi

Con le regole automatiche (D-180) ogni dichiarazione di codominio è un insieme di alternative e più dichiarazioni valgono insieme. Ricerca per colonna, ricevuta e verifica R1 scelgono lo stesso membro con `CsvReaderProofs.member`: il tipo prodotto dal lettore, se tutte le dichiarazioni lo ammettono. Per `INTEGER_V1` `xsd:integer` precede `xsd:int`. Il valore non viene mai convertito: una data non soddisfa `xsd:dateTime`.

* `CSV_READER_PROVEN.rangeIri` e l'evidenza `reader-N` del piano riportano il membro, `ASSERTED_RANGE_UNION` l'unione intera. Se il codominio è dedotto da altre asserzioni, le alternative sono in `DERIVED_RANGE`.
* Un membro di tipo sconosciuto lascia il dubbio `DATATYPE_RANGE_UNSUPPORTED`, anche se un altro membro sarebbe adatto. In quel caso la ricerca propone `IDENTITY` senza `TYPE_COMPATIBLE`.
* I controlli sui valori (celle non valide, zeri iniziali, limite delle cifre, int32) restano gli stessi.
* Le ricevute tipizzate su un'unione dichiarano `d129-assess-csv-typed-v2`, oppure `d129-assess-v7` se dipendono anche dalle regole per colonna. Le altre conservano versione, chiave e contenuto. Una ricevuta negativa precedente non blocca la nuova verifica.

## Ripresa

Semantic conserva intento, posizione, pagine cifrate e tentativi. Onboarding ripresenta lo stesso comando durante la lettura. La consegna usa il corpo sigillato e la deduplicazione per pratica, versione e digest. Le chiamate precedenti all'ammissione rientrano nel budget del chiamante.

| Stato del lettore | Transizione |
|---|---|
| `READING` | Un guasto temporaneo o sconosciuto porta a `PAUSED`. Un rifiuto definitivo porta a `BLOCKED`. |
| `PAUSED` | Alla scadenza dell'attesa il lavoro riprende dalla posizione salvata con una nuova verifica delle autorizzazioni. |
| `EXHAUSTED` | Al limite di 128 tentativi o 24 ore la finestra si chiude. Per una causa nota si verifica la dipendenza al massimo una volta all'ora. Per `UNKNOWN_INTERNAL` si ritenta il lavoro al massimo una volta ogni 24 ore, senza sonde. La segnalazione resta aperta fino al primo successo. |
| `READY` | Solo una sonda positiva della stessa causa nota abilita una nuova finestra. La sessione di cifratura resta la stessa. |
| `SUPERSEDED` | L'ammissione di una revisione successiva valida chiude il checkpoint precedente anche durante una sospensione. Pagine, ricevute e storico rimangono disponibili. |

Le attese crescono da 5 a 15, 60, 300 e 900 secondi con jitter fino al 20%. Semantic rispetta `Retry-After`. Per le sonde esterne Semantic verifica prima che l'emittente OAuth rilasci un token per la rotta interessata, poi invia una richiesta HEAD mTLS. La risposta 204 riporta `OUF-Ready-Profile` uguale a `ouf.csv-reader-proofs.v1`, ripete `OUF-Ready-Scope` e `OUF-Ready-Cause` e fornisce un valore positivo di `OUF-Ready-Epoch`. Le cause verso Onboarding sono `PIN`, `EVIDENCE` e `ATTEST`. Per le sonde entranti su catalog e assess Gateway delega al servizio Onboarding la capacità di lettura.

## Ritorno al predecessore

Disabilitare le nuove aperture tipizzate a monte e conservare V43 e le chiavi. La colonna `reader_state` mantiene lo stato dei lettori. La colonna storica `state` vale `BLOCKED` per tutta la loro durata. Il predecessore seleziona solo lavori ordinari per consegna e scadenza. La vista `ouf_sem.row_model_csv_status` espone lo stato effettivo. Dopo il ripristino di una versione compatibile, la riattivazione usa i checkpoint conservati.
