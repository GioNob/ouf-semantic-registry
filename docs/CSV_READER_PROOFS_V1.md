# D-175 · Colonne CSV tipizzate in Semantic

## Attivazione e identità

`ouf.semantic.row-model.csv-reader-proofs-v1` è disattivata per difetto. Richiede il percorso remoto v2 con pin dinamico. La tupla storica resta invariata. L'apertura della pratica spetta a Onboarding. La coorte deve mantenere il supporto per tutta la durata delle pratiche attive. Il pin tecnico autenticato contiene il marcatore `typedColumns` e il documento S in `readerProofs`. La verifica usa H del modello di riga. I due schemaHash mantengono significati distinti.

Gateway deve convalidare l'assess JSON v2. MCP invia la trasformazione versione 1 con il solo proofHash e il profilo a cinque campi. La risposta conserva bindingHash in esadecimale. Nell'evidenza assessment-N del piano va aggiunto il prefisso `sha256:` come atteso da Onboarding. La decisione riguarda un solo intervallo letterale esatto. I gruppi non riducono la popolazione della prova.

V43 lega al digest del pin, comprensivo di tenant e pratica, lo scope e il batch MCP del primo assess tipizzato delegato. L'ammissione R1 registra separatamente l'UUID del modello trasmesso dal servizio Onboarding. Il binding PostgreSQL identifica la revisione MCP che ha prodotto la ricevuta. La revisione del modello entra nella verifica della successione delle basi. Il pin tecnico di wt-230 non espone il batch né la revisione della bozza. Il confronto indipendente con la tabella privata row_csv_binding resta a carico di Onboarding. Il controllo della scadenza per nuove adozioni rimane in requireFit. La lettura R1 della ricevuta storica non rinnova la scadenza e non autorizza adozioni.

## Ripresa e ritorno al predecessore

Dopo l'ammissione il checkpoint include l'intento tipizzato, la posizione e le pagine cifrate, compresa l'ultima. Onboarding ripresenta lo stesso comando durante la lettura. Semantic riconcilia la consegna del corpo sigillato tramite la deduplicazione Onboarding per pratica, versione e digest. Le chiamate che precedono l'ammissione restano nel budget del chiamante. Il limite è 128 tentativi o 24 ore. La tabella csv_reader_window conserva i tentativi delle finestre esaurite. Sommarli al contatore della finestra corrente solo dopo la sua riapertura. Una sonda positiva abilita una sola nuova finestra. Il controllo di proprietà usa anche la scadenza per distinguere tentativi omonimi fra finestre. L'identità crittografica delle pagine resta stabile.

Per le chiamate esterne serve HEAD mTLS sulla rotta interessata con risposta 204, OUF-Ready-Profile uguale a ouf.csv-reader-proofs.v1, eco di OUF-Ready-Scope e OUF-Ready-Cause ed epoca positiva OUF-Ready-Epoch. Le cause verso Onboarding sono PIN, EVIDENCE e ATTEST. Per le sonde entranti su catalog e assess Gateway deve delegare al workload Onboarding la capacità di lettura. Nessuna sonda sostituisce i grant delle operazioni successive.

Prima di un ritorno disabilitare le nuove aperture a monte e drenare o isolare le lavorazioni tipizzate. Conservare V43 e le chiavi. Il trigger respinge le riacquisizioni e le scadenze del predecessore. Evitare che worker precedenti selezionino ripetutamente il primo callback sospeso. Non è stato eseguito alcun cambio di testa R3.

## Qualifica locale

I vettori Onboarding si verificano con `node contracts/ouf.csv-reader-proofs.v1/verify.mjs`. La fixture sintetica `src/test/resources/discovery/typed-r1.json` fissa il modello R1, le regole e S. Il riferimento assess è simulato. Le prove locali coprono lettori, evidenze, intervalli, profilo, compatibilità e sonde. TableDiscoveryRuntimeTest e RowModelCsvStoreRuntimeTest richiedono PostgreSQL. Restano da qualificare la migrazione, il ritorno reale, le sonde fra servizi, la saturazione e la correlazione degli incidenti tra pratiche distinte. Nessuna prova locale qualifica la catena distribuita.
