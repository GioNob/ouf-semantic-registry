# Revisione delle adozioni di un file

Semantic accetta quattro comandi di lotto sul percorso `POST /api/semantic/v1/proposal-commands/review`. Il principal HUMAN presenta la capability `ouf.semantic.approval.request`. Il contesto è un identificatore opaco di 64 cifre esadecimali minuscole, circoscritto a tenant e principal. Nel trasporto delegato la chiave del comando coincide con `Idempotency-Key`.

| Azione | Argomenti oltre a contesto e chiave | Effetto |
|---|---|---|
| ADD | item con revisionId, expectedRowVersion, validationRunId | Raccoglie una bozza propria con validazione corrente. Ripetere ADD dopo una nuova validazione aggiorna la voce. |
| REMOVE | item con revisionId | Rimuove la voce. Una raccolta vuota passa a DISCARDED. |
| SUBMIT | reviewBatchId | Assegna le posizioni e apre una sfida per termine con una scadenza comune. L’eventuale resto costituisce una nuova raccolta. |
| RESUBMIT | reviewBatchId del lotto scaduto | Crea un successore con le sole voci ancora disponibili e valide. |

La ricevuta durevole ha operation `REVIEW` e conserva il reviewBatchId. La lettura per commandKey proietta lo stato corrente. La lettura per reviewContextRef preferisce la raccolta aperta, quindi la revisione aperta e infine l’ultimo lotto concluso o scaduto. La lettura per reviewBatchId accetta itemsOffset da 0 a 4095.

L’`ADD` applica gli stessi limiti al primo inserimento e all’aggiornamento di una voce già raccolta. Il rifiuto restituisce HTTP 409 con `code` uguale a `SEM_REVIEW_BATCH_ITEM_TYPE_UNSUPPORTED`. I campi `revisionId`, `expectedRowVersion` (intero), `validationRunId`, `artifactType` e `reason` sono al primo livello. La proposta resta approvabile con il percorso singolo, con i valori integrali.

| Motivo del rifiuto | `reason` |
|---|---|
| Tipo escluso dal lotto | `ARTIFACT_TYPE` |
| `semanticId` oltre 1024 code point Unicode | `SEMANTIC_ID_TOO_LONG` |
| `semanticVersion` oltre 128 code point Unicode | `SEMANTIC_VERSION_TOO_LONG` |
| Riga THS oltre 8 388 608 byte comprese le riserve | `CARD_ROW_TOO_LARGE` |

Per il peso, l’`ADD` serializza in JSON UTF-8 la riga della GET con il confronto `supersedes.previous` già determinato e tutte le dipendenze conteggiate come avvisi esterni. Aggiunge 4096 byte per la decisione della riga e 65 536 per la testata. Il limite è inclusivo. Un rifiuto conserva la raccolta precedente anche quando il comando avrebbe spostato la voce.

La voce conserva la richiesta discovery identificata dalle ricevute `ADOPT` del tenant, principal e revisione e dai legami già registrati per il contesto. Se due ricevute sono indistinguibili, l’osservazione omette `discoveryRequestId` e la scheda omette `discoveryIntent`. In quel caso `supersedes` può riferirsi soltanto alla stessa revisione.

Il `SUBMIT` ammette sempre la prima voce, già controllata all’`ADD`. Per le successive misura le righe effettive con le stesse riserve e trasferisce il resto in una nuova raccolta quando raggiunge il budget o il massimo configurato. Prima di aprire le sfide ricalcola gli avvisi per le dipendenze trasferite nel resto.

Ogni pagina contiene fino a dieci voci. I conteggi e il digest SHA-256 si riferiscono a tutte le voci ordinate del lotto. Si segue nextItemsOffset con una lettura per ID. Con expectedVersion uguale alla versione corrente l’owner restituisce changed uguale a false e i soli metadati di attesa. Un offset oltre la fine restituisce una lista vuota.

La THS apre la scheda con l’ID del lotto e invia una decisione esplicita per ciascuna coppia posizione/revisione insieme a expectedContentHash. CHANGES_REQUESTED richiede dieci caratteri non spaziali. La decisione richiede approve e publish per le approvazioni e reject per gli altri esiti. Il commit registra le decisioni, riapre le bozze rifiutate e pubblica tutte le approvazioni nello stesso insieme. La voce pubblicata contiene i riferimenti al termine, alla revisione e all’insieme. I riscontri sono dati del revisore.

Alla scadenza la lettura mostra EXPIRED. Il primo comando che incontra il lotto chiude le sfide aperte e riporta le revisioni in bozza mantenendo la versione validata. Se una voce ancora valida è stata raccolta di nuovo dal medesimo principal nello stesso tenant, il RESUBMIT la trasferisce al successore con audit e conserva le altre voci della raccolta. Il successore conserva l’esito del controllo di disponibilità delle voci del lotto scaduto. Una seconda decisione può riprodurre la ricevuta soltanto per lo stesso revisore e le stesse scelte normalizzate. Il percorso singolo conserva il TTL di quindici minuti.

## Diagnosi di una lettura lenta a 4096 voci

Su PostgreSQL 17, con le variabili di test `OUF_SEM_DB_URL`, `OUF_SEM_DB_USER` e
`OUF_SEM_DB_PASSWORD` e un ruolo che può creare database, eseguire separatamente

```sh
mvn "-Dtest=ReviewBatchRuntimeTest#maximumCollectionReadPlans" "-DreviewBatch.explain=true" test
mvn "-Dtest=ReviewBatchRuntimeTest#databaseOrderAndOffPageVersionAtMaximumCollection" test
```

Il primo comando esegue `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON)`
sulla proiezione completa di `ae92f13` e su `ReviewBatchObservation.ITEMS_SQL`.
Un primo lotto di 4096 voci è già confermato. La prova misura il secondo lotto
prima dell’analisi esplicita, dopo un `ANALYZE` da una connessione che non vede
le nuove righe, dopo il commit e dopo un nuovo `ANALYZE`. Prima del commit
la fase `generic` usa anche `PREPARE` e `SET LOCAL plan_cache_mode=force_generic_plan`
per misurare un piano indipendente dall’ID del lotto. L’autoanalisi può intervenire
tra le misure. Verificare sempre le stime effettive.

Confrontare `Plan Rows` con `Actual Rows` sulla selezione del lotto. Cercare
un nodo che esamina migliaia di righe per ciascuna delle 4096 iterazioni,
anche tra le righe scartate dal filtro di join. `maxVisits` stima il massimo
per nodo moltiplicando le righe restituite e scartate per `Actual Loops`.
Controllare anche tempi, buffer e JIT.

La causa riprodotta è una statistica raccolta su molti lotti di una voce: ogni
indice guidato da `review_batch_id` sembra restituire una riga, e una lettura che
passa dalla vista V26 può rileggere tutto il lotto per ogni voce (16 777 216
confronti). La lettura attuale legge le voci una volta e cerca revisione, termine,
convalida e sfida con la rispettiva chiave primaria. Ripete quindi le regole di
prontezza della vista: `ReviewBatchPlans.sameAsView` confronta i due risultati a
ogni lettura delle prove, e una modifica alla vista va riportata in `ITEMS_SQL`.
La prova `maximumCollectionAfterManySmallOnes` conserva il caso. La fase `nested-loops` esclude hash
e merge join solo nella transazione di prova. Da sola non identifica il piano
della CI.

Se il costo elevato persiste in `committed-stale` e scompare in
`committed-current`, il rischio riguarda anche una raccolta appena confermata
in produzione. Se si vede solo prima del commit, la riproduzione è limitata
alla preparazione del test. Se i piani restano veloci, la causa del picco
rimane aperta. Durante il secondo comando controllare dalla sessione di
diagnosi eventuali attese e blocchi con

```sql
SELECT pid, wait_event_type, wait_event, pg_blocking_pids(pid), now() - query_start AS elapsed
FROM pg_stat_activity
WHERE datname LIKE 'semantic_test_%' AND state = 'active' AND pid <> pg_backend_pid();
```

Il secondo comando verifica 410 pagine, una lettura dall’offset 4095 e una
lettura dopo la modifica fuori pagina. Per ogni richiesta la versione globale
richiede tutte le voci ordinate. A parità di peso per voce questo produce
già 1 687 552 proiezioni nel test, prima di eventuali scansioni ripetute nel piano.

## Compatibilità e prove

Il predecessore supportato è Semantic 36. La run `45374573617` ha costruito l’immagine `sha256:292232234f8740a514b8a5cf3eebb4bd7cf12d2b0dc55d4b0f2cfa4c8fc5fab5` dal commit `f630cc5c92297aaaf1ebc27d15f28122e963d0ee`, con albero identico al merge `8598d7b` su main. La storia Flyway passa da V24 a V26. La V26 conserva il contratto SQL di approval_challenge, approval_decision, proposal_command_receipt, publish_claim, artifact_active_revision, semantic_publication_set e semantic_publication_member. Conserva expire_review e la firma a sei argomenti di publish_revision. Il predecessore legge una sfida ordinaria per voce e applica la propria regola di scadenza. Il ritorno usa il medesimo container e il medesimo database migrato. I pin effettivi della run fanno parte dell’evidenza D-080.

ReviewBatchRuntimeTest esercita raccolta, decisioni, ricevute, concorrenza e soglie sul database. ReviewBatchPageTest misura la proiezione a pagine con i pesi JSON del consumer Go. Lo scenario predecessor-return crea raccolte, revisioni aperte e decisioni miste prima del riavvio. Le voci PET di riferimento nel registro del modulo sono Trusted human approval, MCP boundary e Audit. Per il percorso singolo VALUE_MAP il registro D-084 associa PET-semantic-022, 023, 076, 104, 265, 271, 273, 275, 276, 278 e 349 a ValueMapRuntimeTest e alle prove delle ricevute. La qualifica di esercizio richiede le evidenze PostgreSQL 17 e il ritorno sull’immagine del rilascio.
