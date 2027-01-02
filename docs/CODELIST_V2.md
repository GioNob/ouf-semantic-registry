# Verifica dei vocabolari D-181

Il profilo `ouf.semantic.row-model.codelist-v2-enabled` parte spento. Richiede il trasporto remoto con IAM, row model v2, scambio v1, catalogo live, pubblicazione Ontopia D-180 e V50. Il worker costruisce gli indici dopo l'ammissione. VERIFY usa `CodelistV2Store` per leggere le proiezioni della stessa generazione, pubblicazione e tenant. Ogni elemento contiene `manifest` e `pages` del [contratto](../contracts/ouf.codelist.v2/).

La selezione usa gli stessi schemi compatibili con proprietà e codominio del profilo v1, applica il vincolo RDF della pubblicazione e considera anche quelli oltre i primi 20. Controlla prima tutte le intestazioni. Se manca ancora una proiezione la sessione attende la costruzione con la ripresa D-155. Lo stato della pubblicazione conserva i conteggi per motivo. In `summary.explanation` MCP riceve il totale dei vocabolari non verificabili e i conteggi dei valori non trovati e dei riferimenti stabili, senza valori o riferimenti individuali.

## Memoria dei vocabolari

La selezione legge soltanto i manifesti. Una pagina chiesta da un lettore si legge da sola e si confronta con l'impronta del manifesto. I concetti stanno in memoria solo mentre una ricerca li confronta, un vocabolario alla volta per ricerca, e restano finché lo spazio non serve ad altri.

| Proprietà di `ouf.semantic.row-model` | Predefinito | Significato |
|---|---|---|
| `codelist-heap-fraction` | 0.4 | Parte della heap che vocabolari e motori possono occupare, maggiore di 0 e minore di 1 |
| `codelist-v2-cache-bytes` | 536870912 | Byte di heap, può soltanto abbassare il limite precedente |

I pesi sono byte di heap, non byte JSON. Lo spazio si riserva prima di riempirlo e comprende le chiavi di confronto e il motore più grande della ricerca. Se lo spazio è occupato la sessione attende e riprende da sola, con causa `SEM_CODELIST_MEMORY_BUSY`. Se un vocabolario non entra nemmeno da solo la causa è `SEM_CODELIST_MEMORY_LIMIT`, compare anche nel registro del servizio con i byte richiesti e il limite, e la sessione riprova ogni 15 minuti: basta aumentare la memoria, senza ripresentare la richiesta.

Un vocabolario che risulta alterato durante la lettura passa a non verificabile e la verifica riprende con gli altri.

Se la heap si esaurisce il processo termina con codice 3 e il contenitore deve ripartire. Lo stesso accade quando per due minuti il processo riesce soltanto a raccogliere memoria (`SEM_MEMORY_EXHAUSTED`). La politica di riavvio è dell'installazione.

## Riferimento stabile D-182

Per abilitare un vocabolario impostare `ouf.semantic.row-model.codelist-v2-identities-file` sul file JSON esterno dell'installazione. Il file deve avere percorso assoluto, essere regolare e avere dimensione massima di 1 MiB. L'impostazione vuota equivale a `{"policies":[]}`. Ogni elemento di `policies` ha esattamente cinque campi IRI obbligatori.

| Campo | Significato |
|---|---|
| `schemeIri` | Vocabolario autorizzato, una sola volta |
| `predicate` | Predicato del collegamento diretto |
| `source` | Fonte esatta registrata nell'indice |
| `authority` | Origine HTTP o HTTPS, con eventuale porta, senza percorso, credenziali, query o frammento |
| `decisionRef` | Riferimento alla decisione che autorizza l'associazione |

Con il profilo attivo una configurazione invalida blocca l'avvio. La regola del vocabolario selezionato incorpora `identityPolicy` con `DIRECT_UNIQUE` versione 1 prima del calcolo delle impronte. Il controllo si applica anche alla ripresa e alla rilettura delle prove. Il valore conserva sempre la voce risolta alla data. Solo un unico IRI diretto distinto per predicato e fonte, dell'origine ammessa, aggiunge il riferimento stabile. Il conteggio interno `summary.stableReference` riporta le tuple distinte e le righe coperte, ponderate per frequenza.

## Trasporto Semantic

Lo schema condiviso definisce i contenuti. Le seguenti convenzioni dell'involucro Semantic richiedono l'accordo dei peer prima dell'attivazione.

* Il POST vuoto a `/catalog` mantiene la risposta v1. Per richiedere v2 inviare la proiezione di negoziazione PIN. Il pin proprietario ripete il profilo fissato dalla pratica. Il digest stabile mantiene il profilo ed esclude il solo elenco delle attestazioni.
* Su `/codelist` usare i selettori e le tre forme di [VERIFY](CODELIST_V1.md). Impostare `contract` a `ouf.codelist.v2` ed `extensions` alla lista singola con lo stesso profilo. La richiesta diretta trasporta `evidence` completa. Le pagine e il comando finale trasportano il solo `context` di quella evidenza, il conteggio e l'impronta dell'evidenza completa. Ogni pagina aggiunge offset, osservazioni e impronta del comando senza `pageHash`. La risposta di pagina ripete profilo, impronta di pagina e prossimo offset.
* La proposta chiusa contiene `field`, `target`, `validity`, `labelPolicy`, `fields` e `ignoreEmpty`. I primi quattro elementi seguono il contratto. `fields` elenca in ordine probante soltanto le colonne attestate per lo stesso nodo terminale e la stessa proprietà. Ogni elemento contiene `field` e `placeholders`. La principale viene per prima ed è obbligatoria. L'eventuale campo data è separato. `ignoreEmpty` ammette solo colonne ausiliarie. Onboarding attesta in `evidenceHashes` il digest canonico di `{evidenceHash, proposal}`. La rilettura verifica anche contesto, versione e appartenenza dell'attestazione.
* Solo il servizio autorizzato riceve `published` e `receipt` accanto a `extensions` e `summary`. In assenza di risolti su un indice ammesso la ricevuta è negativa. In caso di supporto insufficiente o interpretazioni discordanti manca la regola e il riepilogo spiega l'astensione. A MCP si inoltra soltanto `summary`. L'approvazione THS rimane separata.
* I due lettori usano `/codelist/index` con i selettori v1 e la sola estensione v2. La risposta è il documento senza busta, cioè il manifesto per l'ordinale −1 oppure la pagina per gli ordinali da zero a 65535. `/codelist/artifact` ammette evidenza e ricevuta con la stessa estensione. Il client deve verificare la versione anche nei passaggi successivi. Non è previsto il ripiego su v1.

## Rifiuti

Le rotte `/codelist` e `/assess` distinguono sempre la proposta da correggere dal resto.

| Esito | Significato | Chi agisce |
|---|---|---|
| 400 `application/problem+json`, corpo `{"code":"…","status":400}` | Il contenuto della proposta è sbagliato | Chi l'ha scritta corregge e ripresenta |
| 400 senza corpo | Richiesta malformata, impronta o versione che non corrisponde fra i moduli | Un tecnico, non chi propone |
| 503 con `Retry-After` | Indice in costruzione, catalogo o banca dati non pronti | Nessuno, si ripete la stessa richiesta |
| 409 `application/problem+json`, codice `SEM_ASSESS_BINDING_STALE`, solo su `/assess` | La verifica di una colonna numerica o di date è stata fatta con permessi, pin, mirror o regole che nel frattempo sono cambiati | Si rilegge il pin e si verifica di nuovo la colonna. Attendere non serve e la proposta non è sbagliata |
| 409 senza corpo | Catalogo, politica o pratica cambiati | Si riparte dalla base corrente |

Il corpo contiene solo il codice, mai valori, nomi di colonna o dettagli del controllo. L'insieme dei codici è chiuso ed è `ProposalRefusal.Reason`. Per i vocabolari:

| Codice | Causa |
|---|---|
| `INPUT_DEPENDENCY` | Colonna ripetuta, colonna facoltativa non offerta, colonna principale o già offerta usata come data |
| `CODELIST_PERIOD` | Data inesistente, periodo vuoto o invertito |
| `ROW_SIZE` | Troppe colonne o combinazioni da confrontare, troppe osservazioni |
| `PAIR_FIELD` | Colonna descrittiva mancante o non testuale |
| `CODELIST_COVERAGE` | La copertura dichiarata non è quella verificata |

Una prova che riguarda un'altra colonna, un altro lettore o un'altra pratica resta respinta con 400 senza corpo. Per la stessa domanda, la valutazione della colonna rilascia subito una nuova ricevuta quando la precedente è scaduta o è stata prodotta con permessi o mirror diversi.

Gli altri codici riguardano righe, oggetti collegati e colonne del modello, e hanno lo stesso nome che usa Onboarding. Il limite di tempo della ricerca resta senza codice, perché dipende dal carico e non dalla proposta.

## Criterio di scelta

Per ogni schema si confrontano sottoinsiemi di vie con almeno una via sul campo principale. Il confronto considera prima i distinti risolti, poi le righe risolte, quindi conflitti e ambiguità crescenti. A parità si preferiscono meno vie, meno dipendenze e il codice principale. Ogni disaccordo sul concetto per la stessa tupla fra ipotesi plausibili blocca la scelta, anche tra ipotesi con punteggi diversi.

Le stringhe fino a quattro scalari hanno poco spazio per distinguere elenchi indipendenti. Quando concorrono alla scelta e mancano cinque forme lunghe risolte, si richiede almeno l'80% sia delle tuple presenti sia delle forme brevi distinte. Servono almeno cinque forme risolte oppure due forme confermate anche da un'altra colonna con contenuto diverso. In questo controllo si accorpano varianti di maiuscole e spazi. La ricerca lessicale continua a conservare zeri e spazi. È una soglia prudenziale, senza garanzia statistica. Le frequenze non possono sostituire la varietà.

Nella ricerca v3 il significato di ogni colonna è sempre confermato da una persona. Per questo una regola senza varietà sufficiente non viene scartata, se ha almeno una corrispondenza esatta e copre almeno l'80% delle righe presenti oppure delle forme distinte: per esempio le sigle delle poche province di un file regionale. L'elenco viene proposto e `explanation` chiede di verificarlo. Una regola con varietà sufficiente prevale sempre.

## Dimensionamento e ripresa

Con `OUF_TEST_MIRROR` impostata sulla copia locale del mirror verificabile, eseguire `mvn -o -Dtest=CodelistV2IndexTest#realGeneration test`. La prova misura costruzione e controllo dei sigilli, dimensione e heap campionato. Sul vocabolario più numeroso misura VERIFY con codice, etichetta e identificativo collegato. `directUnique` conta le voci con una sola destinazione diretta distinta tra tutti i riferimenti. `authorized` applica la configurazione indicata da `OUF_SEM_ROW_MODEL_CODELIST_V2_IDENTITIES_FILE`, se presente.

Limiti di 2 MiB per richiesta, 64 MiB per caricamento cifrato, 100.000 osservazioni distinte, 13 vie candidate per schema e 32 milioni di valutazioni via-tupla per ricerca. Il controllo cooperativo del tempo interviene a 120 secondi durante il confronto. Il superamento blocca l'operazione senza scegliere da una ricerca parziale. Per qualificare il calcolo locale con Java 21 usare `mvn -o -Dtest=CodelistV2ScaleTest -Dcodelist.scale=true -DargLine=-Xmx1024m test`. La prova usa 35.700 concetti, 100.000 tuple e tre vie. Misura il tempo di VERIFY e la somma dei picchi dei pool heap, che possono verificarsi in momenti diversi. Il limite di heap è quello della JVM della prova. Dimensionare a parte trasporto, concorrenza, persistenza e proiezioni più dense.

Nel profilo v3 una cella oltre i limiti della ricerca G14 riceve un esito proprio, `NEGATIVE` oppure `DOUBT`, e non ferma la colonna. Pesa nei totali e nella soglia di supporto come ogni altra cella senza corrispondenza e non è mai una prova a favore. L'astensione `G14_LIMIT` resta soltanto quando il vocabolario supera i limiti della proiezione, prima di leggere le celle.

La ricerca v3 conserva al massimo 64 MiB cifrati di risultati intermedi per operazione. Il limite vale per la singola regola in corso, non per la somma delle regole confrontate. Quando una regola è completa, i suoi blocchi sono sostituiti nella stessa transazione dall'avanzamento della ricerca: conteggi, migliore regola e concetti già attribuiti. Dopo un riavvio la ricerca riprende dalla prima regola non completa e dai suoi blocchi. Se l'avanzamento appartiene a un'altra versione delle regole, la ricerca lo scarta e ricomincia da sola. I blocchi sono compressi prima della cifratura. `CodelistV2PersistenceRuntimeTest` verifica 56 regole su 8.192 tuple, con tre interruzioni, e una regola di 100.000 tuple dubbie con cinque alternative, pari a circa 77 MB prima della compressione e 14 MB dopo.

D-155 mantiene la sessione v2 aperta dopo la soglia e prosegue al massimo intervallo con jitter, nel rispetto di Retry-After. Le operazioni disabilitate restano sospese. La ripresa rilegge l'autorità e il pin e riutilizza il risultato soltanto se l'insieme delle impronte è immutato. Un rifiuto esplicito o una deriva bloccano la sessione.
