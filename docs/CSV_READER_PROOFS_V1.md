# D-175 · Colonne CSV tipizzate in Semantic

## Configurazione

`ouf.semantic.row-model.csv-reader-proofs-v1` è disattivata per difetto. L'attivazione richiede il percorso remoto v2 con pin dinamico. Onboarding apre la pratica e invia il pin autenticato con il marcatore `typedColumns` e il documento di trasporto in `readerProofs`. La configurazione storica conserva i propri formati e le proprie impronte.

Gateway convalida la richiesta assess JSON v2. MCP invia un lettore ammesso dal contratto della pratica, versione 1, con il solo argomento `proofHash`. Il profilo contiene `ordinal`, `subjectRef`, `dataType`, `nonNullCount` e `invalidCount`. La risposta esprime `bindingHash` in esadecimale. L'evidenza `assessment-N` nel piano usa il prefisso `sha256:`.

## Contratti della prova

Semantic accetta `ouf.csv-reader-proofs.v1`, `ouf.csv-reader-proofs.v2` e `ouf.csv-reader-proofs.v3` con la stessa configurazione. Il contratto si legge dal pin della pratica, dove `typedColumns.contract` e `readerProofs.contract` devono coincidere, e non cambia più. I lettori di ciascun contratto, con il tipo prodotto e i contatori, sono solo nella tabella `CsvReaderProofs.CONTRACTS`.

* La v2 aggiunge `DATE_DMY_V1` (`gg/mm/aaaa`) e `DATE_DMY_DASH_V1` (`gg-mm-aaaa`), con gli anni da 0001 a 9999. Ricerca, ricevuta e verifica R1 usano il lettore riconosciuto nella colonna.
* `ambiguousCount` maggiore di zero segnala che nessun giorno supera 12. La verifica risponde comunque `FIT` e `CSV_READER_PROVEN` riporta il conteggio, così la persona può confermare o escludere la colonna. L'evidenza non lo contiene per interi e date ISO.
* Un lettore italiano in una pratica v1 è rifiutato, anche senza prova. Ricevute, prove e impronte v1 restano identiche.
* Il pacchetto `ouf.codelist-exchange.v1` nomina solo la v1. `RowModelJson` affianca in memoria gli schemi di trasporto delle versioni successive e il file resta invariato.

### Colonne con poche celle illeggibili (v3)

La v3 ha i lettori della v2, più `partialRule` alla radice e `partial` in ogni colonna. La regola completa è in `contracts/ouf.csv-reader-proofs.v3/CONTRATTO.md`.

* `partial` lo decide Onboarding. Semantic usa la regola scritta nel documento, mai una propria: rifiuta subito un `partial` vero che i conteggi escludono e ricalcola il resto dalle celle nella verifica R1. Una differenza dà `CSV_READER_PROOF_MISMATCH`.
* Con `partial` vero la verifica della proprietà risponde `FIT` e riporta il conteggio vero in `invalidCount`. Con `partial` falso, e sempre in v1 e v2, una sola cella non valida dà `TARGET_VALUES_INVALID`.
* Nella verifica del piano le celle illeggibili di una colonna parziale restano vuote. Se nessuna riga inclusa ha una cella leggibile, l'esito è `VALUE_EVIDENCE_MISSING`.
* La ricerca dei significati non riceve il nome del contratto: riconosce il riepilogo v3 dal campo `readers.partial`.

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

Le attese crescono da 5 a 15, 60, 300 e 900 secondi con jitter fino al 20%. Semantic rispetta `Retry-After`. Per le sonde esterne Semantic verifica prima che l'emittente OAuth rilasci un token per la rotta interessata, poi invia una richiesta HEAD mTLS. La risposta 204 riporta `OUF-Ready-Profile` uguale a `ouf.csv-reader-proofs.v1`, ripete `OUF-Ready-Scope` e `OUF-Ready-Cause` e fornisce un valore positivo di `OUF-Ready-Epoch`. Il profilo identifica il protocollo della sonda e resta lo stesso per le pratiche v2. Le cause verso Onboarding sono `PIN`, `EVIDENCE` e `ATTEST`. Per le sonde entranti su catalog e assess Gateway delega al servizio Onboarding la capacità di lettura.

## Ritorno al predecessore

Disabilitare le nuove aperture tipizzate a monte e conservare V43 e le chiavi. La colonna `reader_state` mantiene lo stato dei lettori. La colonna storica `state` vale `BLOCKED` per tutta la loro durata. Il predecessore seleziona solo lavori ordinari per consegna e scadenza. La vista `ouf_sem.row_model_csv_status` espone lo stato effettivo. Dopo il ripristino di una versione compatibile, la riattivazione usa i checkpoint conservati.
