# Semantic · qualifica sprint 05 / 31

Base locale `88a5efb490be72939306010c759d4c85fc31c31e`, #84 sopra #83. Prove esclusivamente sintetiche. Restano spenti ENABLED, REMOTE_ENABLED e V2_ENABLED. Nessun accesso al banco D-134. La qualifica sul sito e il ritorno D-080 restano aperti.

## Verifica della migrazione CSV e del caricamento del catalogo

V36 riunisce in ordine le istruzioni per la versione del pin, il budget di caricamento e l'ammissione CSV. Le tre bozze precedenti sono state usate solo su database usa e getta. Ricreare le fixture che le contengono. La base di aggiornamento più recente è V35.

La prova offline `migrationInventoryIncludesTheCsvAdmissionGuard` confronta l'inventario nel classpath con i sorgenti. Verifica inoltre le impronte SHA-256 dei tre blocchi SQL originari, in ordine, con terminatori LF e senza righe vuote o di commento. La pulizia dei checkpoint ACKED è un'istruzione aggiuntiva della sola V36, esclusa dai tre blocchi di riferimento. Le impronte del file completo includono la pulizia. Ricompilare da una directory di classi vuota dopo l'accorpamento.

`RowModelFailureTest` usa le traduzioni di Spring JDBC, il gestore delle transazioni e un pool HikariCP con una sorgente di connessioni simulata. I casi pgJDBC 08001, 08006 e 57014 attraversano anche la pubblicazione del catalogo e la sospensione CSV. Il controllo su 57014 distingue la diagnosi primaria dal dettaglio e dalla cancellazione esplicita.

Sul PostgreSQL 17 isolato del coordinatore, con facoltà di creare database usa e getta, eseguire dalla radice

```bash
mvn -o -B -ntp -Dcsv.seed=10808 \
  -Dtest=DiscoveryFileMigrationContinuityTest,RowModelOutboxRuntimeTest,RowModelCsvStoreRuntimeTest,RowModelReplicaTest,RowModelSwitchRuntimeTest test
```

`consolidatedUpgradeMatchesTheReferencePostgresCatalog` applica separatamente i blocchi verificati su una base V35. Confronta le definizioni PostgreSQL di tabelle e viste `row_model_*`, colonne e default, vincoli, indici, trigger e funzione del pin con gli aggiornamenti Flyway da V33, V34 e V35. La storia Flyway è controllata separatamente perché cambia il numero di transazioni.

Nel passaggio Flyway da V35 la prova occupa i 32 posti prima della migrazione. Subito dopo devono esserci 30 posti disponibili, 30 ricevute invariate, un prefisso sospeso senza verifica e una consegna SENDING di una versione successiva con la sua pagina. `postgresStatementTimeoutResumesTheSameSessionAfterRollback` richiede la diagnostica PostgreSQL standard inglese (`lc_messages=C`). Fa scadere un'istruzione in una transazione isolata e controlla la ripresa della stessa sessione, con pagina e scadenza originali. Completare il [ritorno al predecessore](PREDECESSOR_RETURN.md) sullo schema aggiornato.

## Evidenza locale e riproduzione

Eseguito il riscontro offline con gli export del giro 25 `f286425`. I 26 JSON v1 e 52 v2 sono byte per byte identici alle copie di coordinamento. Ricalcolate le 51 H v2 prima di adattare identificatori, poi manifest, schema, binding, file, frequenze, intento e collegamento della rettifica. Verificata la conservazione dei valori grezzi nei due lotti di riferimento. Questi risultati riguardano il materiale di confronto. Non è stato eseguito il prototipo. Il runtime Python disponibile non include il validatore Draft 2020-12.

Per ripetere da root con Python 3 e, separatamente, JDK 21, Maven e cache locale completa (incluso SDK di autorizzazione 1.2.0 e relativo test-jar), usare un PostgreSQL 17 sintetico dedicato con le variabili DB del manuale §14. Nessuna destinazione operativa. In una shell Bash con pipefail e log locale nuovo per ogni esecuzione

```bash
set -eo pipefail
python -B scripts/row-model-parity.py --original "$SPRINT_FIXTURES"
mvn -o -B -ntp test
mvn -o -B -ntp "-Dtest=RowModel*Test" test | tee "$SYNTHETIC_TEST_LOG"
python -B scripts/row-model-parity.py --maven-log "$SYNTHETIC_TEST_LOG"
```

Omettere `--original` per lavorare solo sui contratti versionati. Il confronto richiede una singola esecuzione Maven riuscita, 18 osservazioni uniche e confronto senza scarti. Non riusare i log della CI della base. Il test Java controlla anche i dettagli che il riepilogo riduce a conteggi. ID del documento conservati. Solo nel mirror di prova v2 si riassociano dopo H i prefissi tecnici `urn:ns:` ai rispettivi namespace RDF, RDFS, OWL, XSD, SKOS e DCTERMS. Nessuna rinomina di campi, valori, IRI di progetto, riferimenti di prova o diagnosi per far coincidere gli esiti.

## Matrice di parità

Atteso = stato di verifica Python, errori, obblighi differiti. Java e scarto N/D perché in questa sessione mancano JDK 21, Maven e PostgreSQL eseguibile. `RowModelAssessmentTest` e `RowModelV2Test` rimuovono result prima della verifica. `RowModelParity` confronta gli errori testuali, le regole non PASS, gli obblighi in ordine, il binding, i riferimenti, le direzioni e le mappe del piano valutato.

| Caso | Atteso | Osservato Java | Scarto |
|---|---|---|---|
| v1/array | VERIFICATO_SU_SCHEMA / 0 / 5 | N/D | N/D |
| v1/array-errore | DA_RIVEDERE / 1 / 5 | N/D | N/D |
| v1/attesa | VERIFICATO_SU_SCHEMA / 0 / 4 | N/D | N/D |
| v1/csv | PASS / 0 / 0 | N/D | N/D |
| v1/csv-errore | BLOCKED / 1 / 0 | N/D | N/D |
| v1/esclusione | PASS / 0 / 0 | N/D | N/D |
| v1/prima | VERIFICATO_SU_SCHEMA / 0 / 4 | N/D | N/D |
| v1/rettifica | VERIFICATO_SU_SCHEMA / 0 / 4 | N/D | N/D |
| v2/array | VERIFICATO_SU_SCHEMA / 0 / 5 | N/D | N/D |
| v2/array-errore | DA_RIVEDERE / 1 / 5 | N/D | N/D |
| v2/attesa | VERIFICATO_SU_SCHEMA / 0 / 4 | N/D | N/D |
| v2/csv | PASS / 0 / 0 | N/D | N/D |
| v2/csv-errore | BLOCKED / 1 / 0 | N/D | N/D |
| v2/decimali | PASS / 0 / 0 | N/D | N/D |
| v2/esclusione | PASS / 0 / 0 | N/D | N/D |
| v2/liste | PASS / 0 / 0 | N/D | N/D |
| v2/prima | VERIFICATO_SU_SCHEMA / 0 / 4 | N/D | N/D |
| v2/rettifica | VERIFICATO_SU_SCHEMA / 0 / 4 | N/D | N/D |

I quattro impegni sono KEY_COMPLETENESS_UNIQUENESS, VALUE_COVERAGE, INSTANCE_CARDINALITY e GRAPH_RECONCILIATION. Gli array aggiungono KEEP_OCCURRENCES. Nel percorso inverso `/letture/*/ora` il formato date incompatibile genera READER_FORMAT. Nel CSV errato TARGET_VALUES_INVALID riguarda titolo alle righe 1 e 2. Nessuna conferma emessa da Semantic. ATTESA_LOTTO è lo stato successivo di Onboarding dopo THS. SCHEMA non legge celle. L'assenza di prove CSV produce BLOCKED e VALUE_EVIDENCE_MISSING. Un esito negativo può essere registrato senza pubblicare alcuna prova positiva del prefisso.

### Esempi ed estensioni OUF

| Materiale | Verifica prevista e responsabilità | Locale |
|---|---|---|
| v1, 6 esempi positivi e 9 negativi | Confronto col modello e motivo esatto di ciascun rifiuto in `esempi/motivi.json`, inclusi percorsi e keyword | Inventario e uguaglianza dei positivi, Java N/D |
| v2, attesa, liste, decimali, numero, composizione | Prime tre copie dei casi, altre due estensioni OUF sui decimali esatti e costruttori | H, Java N/D |
| no-ambigui / no-residui | SCHEMA, `$.plan.leaves[1].codelist.ambiguous:const` / `$.plan.leaves[1].codelist.unmatched:const` | H e differenza dei campi, Java N/D |
| no-v1, no-lettore, no-mix, no-decimale, no-passo | SCHEMA anche al tentativo di downgrade | H, Java N/D |
| no-dipendenza, no-ambito, no-copertura, no-input | LIST_DEPENDENCY, LIST_ATTESTATION, CODELIST_COVERAGE, INPUT_DEPENDENCY rispettivamente | H, Java N/D |
| 4 bundle e no-hash, no-proiezione, no-policy, no-etichetta | 32/34/35 verificano pubblicazione nativa e busta unica, BUNDLE_HASH, MODEL_PROJECTION, SCHEMA, MODEL_PROJECTION | H, integrazione N/D |
| 4 esiti e no-lotto, no-incompleto, no-distribuzione, no-originale, no-falso-ok | 34/35 verificano LOT_BINDING, RULE_SET, COVERAGE, REVIEW_MISSING, SCHEMA | H, integrazione N/D |
| intento, lotto-sintetico e lotto-duplicato | 31 confronta base, mappa B e assenza di destinazione per ` Z `. KEEP_RAW e revisione sono OUF. 32/33 riconciliano il comando, 34/35 provano RAW, duplicati, lineage, grafo e visibilità | H e riscontro offline, Java N/D |

### Consegna a 32, 33 e 37

Confrontare le uscite effettive prima dell'apertura. La selezione riguarda una sola unità nativa integrale per tenant. Il digest della regola di 32 va confrontato sul materiale di 32. Non inserirlo al posto del profilo o nel comando a dieci membri. La selezione temporale di nuove pratiche e il rifiuto di una sostituzione v1 formalmente valida su una pratica già v2 richiedono il registro di 32. Semantic non possiede quello storico. La terna ordinata è `ouf.row-model.v2`, `ouf.mapping-bundle.v1`, `ouf.lot-outcome.v1`. Nessun invio ITEMS o avvio di run tra le operazioni di RowModelGateway. D-129 e le pratiche v1 conservano il percorso originario.

| Pin sintetico | Atteso |
|---|---|
| H(source) di prima, rettifica e attesa v2 | `sha256:3d305709be3d898662e0d482dc548ac30e898a8713574ac82c06d473bce1b641` |
| unitProfileRef.schemaHash di prima | `sha256:c4b727d89182c79f0f658dd94bbb9c72733c7af8c09eb25839de83548ef1e962` |
| H del catalogo v2 | `sha256:e821b5be7dd9385ce1d84bc9d3dcce0bab495aa9bf3cf188d2e00025b183e70e` |
| H delle coppie ordinate 01/Blu e 02/Verde del raccordo | `sha256:9c4c6d30c4765857b96a84abf2e4464101bb728748b55cd52d28908d2efdb27d` |
| H delle coppie ordinate B/Blu e R/Rosso della prova PAIR aggiuntiva | `sha256:e790b54c59c993c9a85dde9bdd95dda6b0e404e0aaf9fddd623571d07dd2cbe8` |
| H della prova ATTESTED id pair della stessa prova | `sha256:2c827df9ed413df31dd6b42457ff063cd4def95c2676ebc01264accdc9ea6597` |

Il vettore comune 01/02 serve al digest e all'astensione su repertorio non attestato. Il caso positivo aggiunge al mirror sintetico le etichette Blu e Rosso, assenti dal Turtle originale. Per riprodurlo usare `schemaPairMustResolveAttestedRelationWithEveryEnumCode`. Prima del congelamento 32 deve chiedere /codelist per /tono e confrontare proprietà, range, schema, ramo, livello base, edizione prisma-2, periodo atemporal, sentinelle vuote, mappa e prova. Usare /nome come descriptionField e dipendenza, prova ATTESTED risolta, vincolata al profilo, alla fonte autorizzata, al catalogo e alla generazione. Due enum autonomi, digest errato o relazione incompleta escludono la candidatura. In CSV contano le frequenze delle coppie per stessa riga. Scambiare soltanto le descrizioni preserva gli istogrammi e invalida la prova.

La prova PostgreSQL `twoReplicasFindOneDurableCodelistProofAndRejectPolicyDrift` usa un tenant effimero distinto per ogni test e sostituisce il solo assessmentRef sintetico con l'UUID restituito dallo store. Verifica una sola ricevuta a parità di contenuto e il diniego dopo modifica dell'edizione. È una prova aggiuntiva separata dalla matrice a input immutato.

## Guasti predisposti in JUnit

| Versione e prova | Effetto richiesto |
|---|---|
| v1/v2 RowModelRemoteTest, RowModelApiTest | Flag spenti o incompleti, tenant, client, fonte, revoca, mTLS. POST /catalog vuoto, catalog e generation correnti. |
| v2 RowModelV2Test | Rigetto di proprietà ignote, terne diverse, unità ambigua e generazione superata. /attest restituisce version, state, receiptRef, next. /assess omette next. Timeout dopo commit simulato, riconciliazione sullo stesso identificatore e diniego su replay discordante. |
| V32 RowModelReplicaTest e RowModelCsvStoreRuntimeTest | PostgreSQL condiviso fra due oggetti servizio, stessa chiave sintetica, offset 0,1,1 dopo 5 ore simulate, INCLUDE senza collaudo, 2 MiB esatti e limite +1 in RowModelV2Test. Rollback prima del commit, ripresa dopo commit, worker tardivo, scadenza, 128 tentativi, deriva e revoca prima della lettura seguente. |
| V30–31 RowModelOutboxRuntimeTest e RowModelGatewayClientTest | Stesso eventId dopo perdita ACK, 200/204, 429, 256 pendenti, esaurimento, concorrenza e cronologia del riarmo. Destinatario simulato, deduplica durevole da qualificare con 32. |
| v2 RowModelApiTest e 36 | GET trusted, bearer HUMAN, cookie __Host-OUF-SEM-XSRF e unico X-XSRF-TOKEN concorde, motivo valido e sessione di recupero persistita. Nessuna sessione servlet Semantic. 36 deve provare in transito la sessione HUMAN e gli header. |

La chiusura del checkpoint precede /attest. Dopo esito ambiguo riconciliare il comando presso 32 prima del replay. La consegna può ripetersi. Solo la deduplica persistente dell'owner permette di attestare un unico effetto. Nessuna nuova autorità di recupero. Vedere [registro e rotazione](installation/OUF_INSTALLATION_MANUAL.md) e [ritorno D-080](PREDECESSOR_RETURN.md).

## Carico per 33 e 37 · D-135 §4

Su DB di test dedicato, `mvn -o -B -ntp "-Dtest=RowModelLoadTest" "-Drow.load=true" test`. Stessa JVM e DB per entrambe le fasi. Seme 5031, 3.000 pratiche logiche per fase, pool di 100 utenti, 1.000 campi, due pagine da una riga, 40–60 ms simulati per chiamata alla controparte. Il banco prepara 3.000 notifiche sintetiche indipendenti prima di ogni fase e limita a due valutazioni contemporanee con coda equa. V2 spento misura il diniego, V2 acceso la verifica CSV. La coda catalogo v1 rimane disponibile in entrambe le fasi. Ricostruzione del servizio al processo 1.500 nella stessa JVM. Il riavvio di container, le risorse fissate a livello di host e la rete effettiva restano alla composizione di 37.

| Tratto p99 ms | Spento | Acceso | Campioni locali e causa |
|---|---|---|---|
| Stato locale outbox | N/D | N/D | 0, PostgreSQL assente |
| Pagine 0 e 1, sola controparte | N/D | N/D | 0, disabilitate a flag spento e JVM 21 assente |
| Diniego / decisione inclusi callback | N/D | N/D | 0, JVM 21 assente |
| ACK durevole locale di catalog-changed | N/D | N/D | 0, PostgreSQL assente |
| ACK remoto e prima lettura autorizzata | N/D | N/D | 32/34/35/36, serve percorso composto |

Il test registra p99 per rango superiore, numerosità, errori, picco di attesa campionato, residui e tempo totale. I CSV locali contengono indice logico 0–2999, fase e nanosecondi. Correlare con 33 per seme, fase v2 e indice, senza sommare percentili o sovrapporre pagina e decisione. Errori, smaltimento, durata e code non misurati in questa sessione. 429 HTTP N/D nel banco di componente, che non attraversa il controller. Ripetere con 36 attraverso il Gateway. Nessuna soglia di latenza.

## Rinvio D-082 al coordinatore

| Matrice Semantic | Evidenza predisposta | Cosa resta da verificare |
|---|---|---|
| PET-semantic-010 · riga 34 · §29 U04 | RowModelV2Test, percorso inverso, classi disgiunte e deriva di range | Avviso e impatto upstream sui consumer reali |
| PET-semantic-043 · riga 67 · §31.13 | RowModelRemoteTest, generazione superata, RowModelOutboxRuntimeTest e ritorno su V32 | Withdrawal, indisponibilità e rilettura di set e mapping storici in composizione |
| PET-semantic-078 · riga 107 · §71 A14 | RowModelReplicaTest e RowModelCsvStoreRuntimeTest, offset e ripresa multipagina | Attraversamento del cursore di consultazione §71 con 33, distinto dall'offset CSV |

Nessuna delle tre righe è dichiarata chiusa. Allegare il risultato CI della revisione definitiva e le ricevute operative minimizzate. La matrice centrale è rimasta invariata.
