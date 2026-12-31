# Collegamenti fra elenchi · Semantic 1270

## Lettura e prove

La POST privata `/api/internal/v1/semantic/reference-definitions/read` mantiene il selettore puntuale per UDP e Onboarding. La variante `ReferenceCandidatesV1` richiede il client Onboarding configurato. Si applicano gli interruttori esistenti di IAM e delle definizioni, mTLS, ente e capacità `ouf.semantic.reference-definition.read`. L'installazione deve coprire il contesto `candidates` e gli identificativi di artefatto e revisione sulla risorsa `semantic.reference-definition`. La policy viene riletta per ogni pagina e prima della restituzione. La ricerca scarta i termini non autorizzati prima della composizione.

V63 aggiunge indici, una vista delle teste pubblicate e il riferimento alla revisione locale di origine sul vincolo V62. La ricerca usa una transazione di sola lettura con snapshot ripetibile. Non legge elenchi, nomi di file, esempi o valori UDP. La prova di indistinguibilità delle destinazioni spetta a UDP. Gli indizi di Onboarding devono trovare conferma nella classe, nel verso e nelle proprietà del catalogo. Con destinazione nulla viene restituita solo la proprietà terminale esplicita di un percorso verificabile. Con una chiave esplicita, in assenza di prove più forti, Semantic restituisce in coda le alternative `HUMAN_MAPPING` se le classi sono applicabili e le proprietà hanno un tipo dichiarato in comune. Onboarding le presenta solo su indicazione esplicita della persona. Un collegamento indicato dal chiamante da solo non costituisce un percorso approvato.

Le definizioni attive richiedono dominio e codominio esatti nel verso richiesto e profili della dimensione richiesta. Solo una definizione attiva sulla stessa terna di relazione, dominio e codominio esclude la bozza. Una relazione con inversa esplicita dichiarata su una superclasse può quindi produrre una bozza per i tipi specifici. Il registro accetta `RELATIONSHIP` e `PROPERTY` RDF di oggetto. Una proprietà anche letterale è ambigua. Le proprietà generiche configurate per il significato delle colonne sono escluse. Le equivalenze sono asserzioni dirette `owl:equivalentProperty`. Le denominazioni devono corrispondere per parole complete nella stessa lingua. Non vengono usati prefissi o somiglianze. Per chiavi composte si mantengono le componenti distinte nell'ordine indicato, con la prova meno forte tra quelle necessarie. Una corrispondenza lessicale richiede conferma.

Le [fixture](../src/test/resources/reference-candidates) abbinano `request.json` ad `active.json` e `path.json` a `proposable.json`. La bozza coincide con `create.json` alla voce `definition`. Il documento completo in `definition.json` include i tre campi assegnati dal backend. Si applica la canonizzazione di `RowModelJson`. La base scelta per `catalogHash` è l'array completo e ordinato degli elementi autorizzati prima della paginazione. La base di `definitionHash` è il documento completo. Il cursore opaco lega ente, client, richiesta senza cursore, proiezione e posizione. La modifica della proiezione invalida la continuazione. Il limite è 50 elementi e 1 MiB per pagina.

## Chiavi composte (D3)

Ogni richiesta con destinazione esplicita riguarda una sola chiave. La ricerca considera prima le componenti con meno alternative compatibili ed esclude le proprietà già assegnate. Riporta le componenti nell'ordine richiesto. Se alla posizione i, contando da zero, ci sono n alternative, almeno max(0, n - i) restano libere. Quando il prodotto di questi minimi supera 4.096, la chiave viene isolata prima di enumerare le combinazioni.

Il limite di 65.536 visite e 4.096 candidati distinti vale per destinazione e chiave ordinata, attraverso tutte le relazioni e i versi. Se viene superato, la ricerca scarta anche i candidati precedenti della stessa chiave. Onboarding riceve una pagina valida con elenco vuoto, impronta di [] e cursore nullo e può proseguire con le altre offerte. Il contratto non distingue questo esito dall'assenza di candidati. Un cursore della proiezione precedente resta soggetto a REFERENCE_CURSOR_STALE. Il calcolo incrementale di catalogHash conserva la canonizzazione dell'intero array ordinato a ogni pagina.

## Governo e ripresa

La sola lettura non crea bozze. Onboarding fornisce `semanticId`, namespace e nome locale deterministico nel comando esistente. Il contratto non specifica una funzione per generare il nome. Semantic verifica la composizione dell'IRI e serializza la creazione sulla terna IRI della relazione, dominio e codominio. La ricevuta del comando rimane legata a ente, persona, chiave e contenuto. A chiavi diverse si può riassociare solo una bozza iniziale identica dello stesso autore ed ente con ricevuta verificabile. Altre bozze o definizioni attive producono conflitto. Le successioni restano governate separatamente.

La sequenza HUMAN usa `create`, `validate`, `review` con `ADD` e `SUBMIT`, `read`, scheda e decisione. La scheda sottoposta al gruppo contiene il documento completo. Sono verificati l'impronta, la revisione di origine e i tre campi di identità. Il gruppo conserva gli stati, i blocchi e la transazione di pubblicazione esistenti. Dopo un'interruzione il chiamante legge ricevuta, gruppo e revisione puntuale prima di qualunque ripetizione. Una decisione identica già applicata dallo stesso attore restituisce la pubblicazione precedente.

Un guasto transitorio di lettura restituisce 503, stato `WAITING` e `Retry-After` di 5 secondi. Il lavoro persistente, il budget unico di ripresa e la nuova autorizzazione HUMAN appartengono al chiamante Onboarding. Semantic non avvia un secondo ciclo di tentativi. I comandi conservano gli effetti e le ricevute nella stessa transazione. La prova di arresto simula un rollback e la perdita di una risposta dopo il commit.

## Verifica locale del 30 dicembre 2026

Maven 3.9.11 offline, JDK 21. Il primo tentativo con le nuove prove ha rilevato la classe di ricerca mancante. L'esecuzione conclusiva ha raccolto 146 prove, di cui 144 superate, due saltate per assenza di `mirror.dir`, nessun errore o fallimento. Per l'inventario è stato eseguito il solo metodo offline. I report Surefire e le impronte delle fixture sono stati verificati separatamente.

| Classe | Superate | Saltate |
|---|---:|---:|
| `ReferenceBatchBodyTest` | 1 | 0 |
| `ReferenceDefinitionApiTest` | 9 | 0 |
| `HumanCommandsTest` | 1 | 0 |
| `OntopiaReleaseTest` | 28 | 1 |
| `PublishedCompatibilityTest` | 9 | 0 |
| `PublishedHierarchyTest` | 9 | 1 |
| `PublishedLinkAssessmentTest` | 7 | 0 |
| `ReferenceCandidatesTest` | 8 | 0 |
| `ReferenceDefinitionTest` | 6 | 0 |
| `ReviewBatchAdmissionTest` | 7 | 0 |
| `ReviewBatchPageTest` | 11 | 0 |
| `RowModelFailureTest` | 42 | 0 |
| `DiscoveryFileMigrationContinuityTest#migrationInventoryIncludesTheCsvAdmissionGuard` | 1 | 0 |
| `PublishedRdfSnapshotTest` | 5 | 0 |

## Verifica 1287

Prima della correzione sono fallite 4 prove su 11 in `ReferenceCandidatesTest`. Dopo la correzione sono passate tutte le 26 prove locali di `ReferenceCandidatesTest` (11), `ReferenceDefinitionTest` (6) e `ReferenceDefinitionApiTest` (9), senza esclusioni. La verifica PostgreSQL da eseguire in `ReferenceCandidatesRuntimeTest` aggiunge una sottoclasse con una proprietà compatibile, controlla la bozza specifica con `HUMAN_MAPPING` e verifica che la proprietà esclusa dalle autorizzazioni non generi alternative.

## Qualificazione ancora necessaria

- `ReferenceCandidatesRuntimeTest` parte dalle sole classi, proprietà e relazioni ordinarie. Verifica concorrenza, isolamento del proponente, revoca della relazione, rollback, riconciliazione e una sola revisione. Eseguire anche `ReferenceDefinitionRuntimeTest`, `ReviewBatchRuntimeTest`, `ProposalCommandRuntimeTest`, `TermGovernanceRuntimeTest`, `PublishedHierarchyRuntimeTest` e `DiscoveryFileMigrationContinuityTest` su PostgreSQL 17 isolato con le variabili di test del modulo.
- Le due prove del mirror reale in `OntopiaReleaseTest` e `PublishedHierarchyTest` richiedono `mirror.dir`. L'adozione V13 rimane obbligatoria per un'origine OntoPiA. Una pubblicazione automatica V45 da sola non soddisfa il vincolo V62. Per estenderlo occorre approvare esplicitamente la seconda prova di provenienza e la relativa regola di successione.
- `ReferenceDefinitionV1` richiede `inverseIri`. Se manca una dichiarazione univoca, occorre governare l'inversa o concordare una variante con inversa nulla con Gateway, Onboarding e UDP. Nessuna inversa viene sintetizzata.
- Restano da qualificare la catena THS e IAM reale, il carico del catalogo, le interruzioni prolungate, la ripresa governata e il collegamento navigabile fra repository. La disponibilità di una relazione non attesta la presenza di una chiave utilizzabile in UDP.
