# Verifica dei vocabolari D-158

Prima di attivare i vocabolari impostare `ouf.semantic.row-model.remote.pin-uri` (`OUF_SEM_ROW_MODEL_PIN_URI`) sull?indirizzo HTTPS del Gateway dedicato agli scambi, ad esempio `https://vocabolari.example.org/api/internal/v2/onboarding/row-model/pin`. Il percorso deve terminare come nell?esempio, senza credenziali, query o frammento. Letture, verifiche di permesso e sonde HEAD usano questo indirizzo. Attest, csv-evidence e catalog-changed restano sul Gateway ordinario. Senza la propriet?, il profilo remoto con vocabolari attivi fallisce all?avvio. A vocabolari spenti, se manca la propriet?, Semantic sostituisce `attest` con `pin` in `attest-uri`.

Le migrazioni V41 e V44 sono additive. Il profilo richiede IAM, row-model remoto v2, la chiave CSV e la configurazione di Onboarding già in uso. Il flag `ouf.semantic.row-model.codelist-v1-enabled` parte spento. Abilitarlo sul banco dopo aver installato il contratto. Verificare poi i lettori di Ingestion e UDP, il primo lotto riservato e infine Onboarding e MCP. Nessuna conversione delle mappe esistenti. Spegnere il flag impedisce verifiche e nuove approvazioni del profilo e sospende il worker. Conservare le chiavi, le sessioni e i lettori autorizzati fino al ritiro governato delle pubblicazioni.

## Configurazione della release

Ogni elemento di `ouf.semantic.row-model.vocabularies` associa `catalog-hash`, `generation` nativa del catalogo, `property-iri`, `range-iri`, `scheme-iri`, `edition`, `revision-id` e l'eventuale `branch-iri`. Il ramo predefinito è lo schema intero. I predicati RDF per livello e date sono configurabili con `level-predicate`, `from-predicate`, `until-predicate`. Ometterli solo quando il vocabolario non ha quel vincolo. Usare nuove revisioni per modifiche governate. Più scelte per la stessa proprietà e range provocano astensione. L'indice deriva dai concetti ammessi della release, con notazioni, antenati, etichette SKOS e intervalli. Le etichette senza lingua sono marcate `und`.

Per LOCAL_MAP configurare `local-map-ref` e `local-map` con autorità, schema, edizione, revisione ed entries come nel vettore 08. Il digest riguarda l'intero oggetto. La distribuzione della mappa locale ai runtime è separata dall'indice. Nessun aggiornamento automatico della regola o delega THS è implicito.

## Scambio con Onboarding

Il trasporto è [ouf.codelist-exchange.v1](../contracts/ouf.codelist-exchange.v1/CONTRATTO.md). La CI esegue `node contracts/ouf.codelist-exchange.v1/verify.mjs` e Maven verifica il manifesto del proprietario, il profilo e lo schema incluso nel JAR. Usare Node 22 o successivo.

Con il flag acceso il POST vuoto a `/api/internal/v1/semantic/row-model/catalog` restituisce catalog, generation ed extensions. I digest esadecimali nativi prendono il prefisso `sha256:` al confine HTTP. Le rotte di questo profilo escludono Idempotency-Key e rispondono con Cache-Control no-store.

Il POST `/api/internal/v1/semantic/row-model/codelist` ammette VERIFY, VERIFY_PAGE e VERIFY_FINAL. Le pratiche CSV con prove richiedono anche il supporto esistente `csv-reader-proofs-v1`. I selettori practiceRef, batchId, analysisId ed expectedRevision formano un gruppo indivisibile, ripetuto nell'ordine indicato dopo profileId e profileVersion nella query del pin. La revisione della discovery può essere zero. Onboarding controlla batch e revisione contro il mandato della pratica. Semantic controlla pratica, analisi, profilo, file, unità e digest delle prove ridotte.

Il digest stabile esclude evidenceHashes. A ogni uso verificare anche la presenza dell'attestazione della foglia. La V44 registra il legame accanto alla ricevuta, senza modificarne l'impronta. Una ricevuta storica priva del legame non può dimostrare la verifica corrente. Le astensioni senza regola restituiscono solo summary. Con una ricevuta negativa si aggiunge solo receipt. I dati esecutivi restano tra i servizi autorizzati.

La V44 salva pagina cifrata e prossimo offset nella stessa transazione. Una ripetizione identica restituisce lo stesso ACK. Il completamento ricostruisce la prova ordinata, ricontrolla conteggio e digest e usa la stessa operazione della richiesta diretta. Al riavvio basta il comando finale cifrato con il prefisso durevole. Conservare la chiave CSV e la configurazione della destinazione per tutta la durata del materiale.

### Lettori e sonda

Configurare `index-readers` con i due client di servizio distinti da Onboarding, mTLS e grant correnti per riferimento. Entrambi usano POST sotto `/api/internal/v1/semantic/row-model/codelist`.

* `/index` richiede `ouf.semantic.row-model.read` sul riferimento dell'indice. L'ordinale −1 seleziona il manifesto. Verificare H(concepts) di ogni pagina in ordine IRI_UTF16 e H dell'indice ricostruito. Il manifesto viene sigillato dopo la ricostruzione e la lettura richiede una ricevuta collegata.
* `/artifact` richiede `ouf.semantic.codelist.artifact.read` sul digest. Le chiavi comprendono tenant, fonte, generazione, tipo e digest. La transazione della ricevuta salva anche evidenza, ricevuta ed eventuale mappa locale cifrate. La lettura ricontrolla il candidato e H(content).
* HEAD sulla rotta di verifica richiede l'identità di Onboarding autenticata dal Gateway e il solo scope `ouf.semantic.row-model.assess.probe` associato al certificato. Verificare sul banco il legame mTLS con il principal IAM. Semantic registra l'ambito dopo la validazione della richiesta e dei grant, prima di controllare gli slot di verifica. Anche una prima richiesta CSV respinta per pressione può quindi usare HEAD senza locator. La sonda controlla catalogo, ambito della fonte, disponibilità del registro e capacità. Per SOURCE_OUTCOME_UNKNOWN considera anche una prenotazione rimasta RUNNING. Il 204 ripete ambito e causa con il profilo e un epoch crescente PostgreSQL. Non avvia verifiche.

## Ripresa e limiti

Il worker riprende una richiesta dovuta ogni cinque secondi. Attese di 5, 15, 60, 300 e 900 secondi più jitter fino al 20%, rispettando Retry-After. Massimo 128 tentativi o 24 ore. Una prenotazione interrotta consuma il tentativo. Dopo l'esaurimento la sonda usa la stessa lettura idempotente del pin con grant e catalogo attuali. Solo un esito positivo consente la nuova sessione automatica con storico e contatori cumulativi. Dopo una sonda negativa attendere almeno un'ora e rispettare eventuali attese maggiori. Revoca e divergenze impediscono la ripresa.

Limiti locali di 8 richieste pendenti per fonte, 64 per tenant, 2 MiB per richiesta di verifica, 64 MiB per sessione di pagine cifrate e, per tenant, `codelist-store-bytes` per pagine di evidenza e artefatti. Restano da qualificare memoria per l'indice completo, chiavi, riavvio reale multiprocesso e integrazione IAM con Gateway e lettori. Nessun alert reale.

### Conservazione dell'archivio

`CodelistRetention` passa ogni minuto e libera ciò che nessuno cita più. Vale per tutti i profili delle verifiche.

| Stato | Significato | Passa a |
| --- | --- | --- |
| RECENTE | Pagine o prova usate entro la conservazione | FERMA quando la conservazione finisce |
| FERMA | Nessuno le ha usate | IN DOMANDA quando un processo prende il turno di dieci minuti |
| IN DOMANDA | Semantic chiede a Onboarding il pin della pratica, senza transazioni aperte | RECENTE se la pratica cita ancora la prova. LIBERATA se non la cita più. FERMA se Onboarding non risponde |
| CITATA | La prova è in un modello inviato a Onboarding con esito `PASS` o `VERIFICATO_SU_SCHEMA` | Nessuno, resta per sempre |

* Solo un pin valido senza la prova o la chiusura esplicita della pratica consentono il rilascio immediato. Un rifiuto, anche una risposta HTTP estranea come 302 o 405, deve durare per una conservazione intera. Un guasto di rete, del servizio o dell'identità azzera il conteggio.
* Il turno e ogni risposta sono salvati e confrontati con l'ultimo uso. Due processi insieme, o un arresto a metà, non cancellano ciò che è stato usato nel frattempo. La cancellazione di una prova è una sola transazione.
* Le pagine escono nella stessa transazione che sigilla la prova, che ha lo stesso contenuto. Una risposta persa si richiede come prima. Dopo la scadenza, una pagina successiva o la chiusura riceve 409 con `{"code":"CODELIST_PAGES_EXPIRED"}`. Onboarding ricomincia dalla pagina zero.
* Un modello che arriva con una prova scaduta riceve 409 `SEM_ASSESS_BINDING_STALE`: Onboarding verifica di nuovo la colonna.
* Esiti senza corrispondenze e astensioni scadono senza domanda, perché nessun modello può citarli.
* V54 considera citate anche le ricevute già presenti e quelle inserite dalla versione precedente. La nuova versione scrive esplicitamente `cited_at` nullo fino alla citazione.
* Gli indici dei vocabolari restano per le ultime `codelist-index-publications` pubblicazioni e finché una prova li usa. Gli altri scadono dopo la conservazione.

Se lo spazio manca davvero, la verifica aspetta e riprende da sola al tentativo successivo dopo che qualcosa si è liberato (al più un'ora). Intanto la conservazione si accorcia a `codelist-retention-when-full`, sempre chiedendo prima alla pratica. Il log riporta `SEM_CODELIST_STORE_FULL` con spazio usato, limite e verifiche in attesa, poi `SEM_CODELIST_STORE_AVAILABLE`. Se tutto ciò che occupa spazio è citato serve un limite più alto.

| Proprietà `ouf.semantic.row-model.` | Variabile | Valore di serie |
| --- | --- | --- |
| `codelist-store-bytes` | `OUF_SEM_ROW_MODEL_CODELIST_STORE_BYTES` | 1073741824, minimo 256 MiB |
| `codelist-retention` | `OUF_SEM_ROW_MODEL_CODELIST_RETENTION` | P7D, minimo un giorno |
| `codelist-retention-when-full` | `OUF_SEM_ROW_MODEL_CODELIST_RETENTION_WHEN_FULL` | PT1H |
| `codelist-index-publications` | `OUF_SEM_ROW_MODEL_CODELIST_INDEX_PUBLICATIONS` | 8 |

Metriche `ouf.semantic.row.model.codelist.store`: `bytes`, `limit`, `waiting`, `released`, `errors`.

### Vincoli da riallineare con il proprietario

* `exchange.schema.json:10515,10669,10839` ammette profileVersion fino a 9007199254740991, mentre il selettore del pin a riga 9513 si ferma a 2147483647. Uniformare i tre ingressi al massimo del selettore. Semantic rifiuta i valori non rileggibili prima della prenotazione.

Per D-174 il PIN dei vocabolari e il rinnovo del suo token condividono la classificazione di 408, 429 e ogni 5xx. Semantic rispetta Retry-After valido. Se l'emittente rifiuta la credenziale, il chiamante riceve ancora l'errore e la sessione conserva il pendente con motivo CREDENTIAL. La ripresa rilegge la credenziale entro il budget della sessione. RowModelFailure.exchangeRetry distingue le attese dai rifiuti definitivi.

Sulle rotte dello scambio, una policy IAM assente o scaduta produce 503 anche prima della prenotazione. Un diniego esplicito produce 403. Se la prima registrazione CSV fallisce prima di lasciare una traccia, HEAD verifica comunque identit?, certificato e permesso sull'ambito. Senza una fonte risolvibile pu? attestare solo la capacit? del tenant e la disponibilit? del catalogo e del database. La sonda non registra fonti e non autorizza VERIFY, che ricontrolla i limiti per fonte.

Il controllo dell'artefatto evidence comprende l'involucro JSON canonico e usa lo stesso limite di 64 MiB prima della prenotazione, al deposito e alla lettura. CodelistExchangeTest verifica 8.192 osservazioni per 2.335.024 byte. Il limite di 2 MiB vale per la singola richiesta in ingresso.

Le prove di modulo comprendono CodelistExchangeTest, CodelistExchangeApiTest, CodelistPinClientTest, CodelistIndexTest e CodelistVerificationTest. CodelistPersistenceRuntimeTest richiede PostgreSQL e verifica anche la ripresa su nuova istanza, i conflitti di pagina e il deposito collegato alla ricevuta.
