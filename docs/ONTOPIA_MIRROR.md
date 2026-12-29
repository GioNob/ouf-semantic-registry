# Mirror OntoPiA per la discovery

Il provider `ONTOPIA_MIRROR` legge uno snapshot locale in sola lettura. Usa il normale worker di discovery e pubblica candidati con RDF, hash e provenienza nel percorso di adozione già governato.

## Costruzione offline

Il costruttore Java usa Jena, già incluso nel modulo, per interpretare Turtle, anche per restrizioni OWL e liste con nodi anonimi. Legge il commit `HEAD` dal checkout fornito, confronta ciascun Turtle tracciato con il relativo blob del commit e gestisce la conversione CRLF solo se ricostruisce quei byte esatti.

```powershell
mvn -o -B -ntp -DskipTests package
$jar = 'target/semantic-registry-1.0.3.jar'
$launcher = 'org.springframework.boot.loader.launch.PropertiesLauncher'
$package = 'it.comune.trieste.ouf.semantic.adapters.discovery'
java -Xmx4g "-Dloader.main=$package.OntopiaSnapshotBuilder" -cp $jar $launcher 'C:/path/to/ontopia' 'target/ontopia-696a5b5'
```

Il limite predefinito per ciascun Turtle è **128 MiB** (134.217.728 byte). Al commit `696a5b505bb03ae7518e5586350ba0f5713359a8` il Turtle più grande occupa 85.972.588 byte nel blob Git e 86.879.344 byte nel checkout Windows con CRLF. Il valore predefinito lascia margine per la crescita e per i fine riga. Il controllo riguarda i byte su disco prima della normalizzazione. Un file di dimensione pari al limite è ammesso.

Per cambiare la soglia per una sola esecuzione, aggiungi `--max-turtle-bytes=<byte>` dopo le due directory. Sono ammessi interi decimali da 1 a 268.435.456 (256 MiB), senza separatori o suffissi. Il tetto protegge da input anomali perché il costruttore tiene in memoria i byte e il modello RDF. Per esempio, per consentire fino a 96 MiB per file usa questo comando.

```powershell
java -Xmx4g "-Dloader.main=$package.OntopiaSnapshotBuilder" -cp $jar $launcher 'C:/path/to/ontopia' 'target/ontopia-96m' --max-turtle-bytes=100663296
```

Un valore non valido interrompe il comando prima di aprire il checkout. Se un file supera la soglia, il costruttore indica percorso relativo, dimensione e limite in byte e interrompe la costruzione senza pubblicare lo snapshot. L'opzione riguarda solo lo strumento offline. A parità di input ammessi, le risorse, il manifesto e i rispettivi digest restano identici.

Il comando verifica `resources.json`, `closure.json` e `manifest.json` prima della pubblicazione atomica nella nuova directory. Il manifesto v2 include commit, data, conteggi per tipo e SHA-256 dei Turtle e dei due artefatti. Conservare il nuovo SHA-256 del manifesto come pin di installazione. Distribuire prima il lettore compatibile. Le copie v1 già ammesse restano leggibili con `closure().linkedDefinitionsPreserved() == false` e versione del profilo zero. In quel caso non è garantita la disponibilità di identificativi, intervalli ed etichette dei nodi collegati. Resta in vigore il controllo preesistente su `topConceptLinksPreserved`.

### Chiusura locale dei concetti

Il builder scrive in ordine `profileVersion`, `profileSha256` e `nodes`. I nodi sono ordinati strettamente per versione e soggetto. Le copie sperimentali v2 prive di questo ordine vanno ricostruite. In apertura il lettore verifica impronta, struttura e provenienza un nodo alla volta. Conserva solo versione, impronte e conteggi di nodi, fatti e anomalie.

Per consultare i nodi, `OntopiaClosure.forEach` accetta anche un insieme di coppie versione e soggetto. Prima della prima consegna verifica l'impronta di una copia temporanea e la rilegge dallo stesso descrittore. Prevedere in `java.io.tmpdir` spazio pari alla dimensione della chiusura per consultazione simultanea, fino a 256 MiB ciascuna. Il file viene eliminato alla chiusura. La sola apertura dello snapshot non richiede questa copia.

Il profilo `ontopia-closure-v1.json` associa i predicati ai ruoli. I collegamenti a identificativi e intervalli si seguono solo tra Turtle della stessa versione della voce selezionata. Le equivalenze restano riferimenti diretti. Non si applicano inferenze, conversioni numeriche o filtri di validità. Per ogni nodo il file conserva versione, soggetto, fatti con provenienza nel manifesto, anomalie e SHA-256 del contenuto JSON compatto. I nodi anonimi sono locali al file. La proiezione non alimenta il catalogo di classi e proprietà.

La profondità massima è quattro archi. Il profilo limita a 128 i fatti per nodo e i nodi visitati per voce, a 64 KiB i fatti serializzati per nodo, a 250.000 i nodi candidati e a 256 MiB il volume dei fatti candidati e del file finale, controllati separatamente. Il superamento locale viene censito. Il superamento globale impedisce la pubblicazione di una copia incompleta. Un valore RDF malformato resta ispezionabile. Un Turtle sintatticamente illeggibile resta soggetto alle regole di ammissione del builder.

Per la prova facoltativa impostare `ONTOPIA_CHECKOUT` sulla release indicata sopra ed eseguire `mvn -o -Dtest=OntopiaClosureRealTest -DargLine=-Xmx4g test`. Con `ONTOPIA_BASELINE_MANIFEST` si può usare anche un pacchetto di soli Turtle verificati contro il manifesto storico fissato nel test. Il tempo di costruzione comprende la verifica delle fonti e la rilettura prima della pubblicazione. La memoria è l'heap occupato al campionamento dopo la lettura e il conteggio.

Ogni definizione contiene URI, tipo, etichette e commenti italiani e inglesi, eventuali forme senza tag, appartenenza all'ontologia o allo schema, file sorgente e hash. L'RDF contiene le triple uscenti del soggetto e la chiusura dei nodi anonimi raggiunti. Per gli schemi, le risorse dei singoli concetti documentano l'appartenenza senza duplicare l'elenco completo dei concetti di primo livello nel blocco dello schema. Le proprietà OWL oggetto sono disponibili come `PROPERTY` e `RELATIONSHIP`, secondo il contratto nazionale. In caso di definizioni ripetute, ha priorità il file che dichiara l'ontologia o lo schema della risorsa. A parità si preferiscono `latest`, i percorsi senza directory di versione e le versioni storiche in ordine decrescente. L'ordinamento dei record e delle triple è stabile.

Il commit di riferimento contiene due copie storiche dello stesso allineamento POI, con un separatore Turtle mancante e due prefissi senza dichiarazione. I file riguardano il vecchio namespace HTTP. Il costruttore li registra in `excludedFiles` con il motivo `UNPARSEABLE_LEGACY_ALIGNMENT_OUTSIDE_SCOPE` solo se corrispondono ai percorsi e allo SHA-256 censiti. Gli hash attestano i file originali e gli altri errori di sintassi bloccano la costruzione.

## Configurazione

| Variabile | Default | Uso |
|---|---|---|
| `OUF_ONTOPIA_MIRROR_ENABLED` | `false` | Abilita la sorgente locale. |
| `OUF_ONTOPIA_SNAPSHOT_DIRECTORY` | vuoto | Directory locale della coppia manifesto e risorse. |
| `OUF_ONTOPIA_MANIFEST_SHA256` | vuoto | Pin dell'intero manifesto. Con il mirror abilitato, l'avvio richiede un valore di 64 cifre esadecimali. |
| `OUF_ONTOPIA_PROVENANCE_BASE_URL` | vuoto | Prefisso HTTPS opzionale a cui il provider aggiunge commit e percorso del TTL. |
| `OUF_ONTOPIA_NAMESPACE_PREFIXES` | entrambi i namespace OntoPiA | Prefissi consentiti, separati da virgole. Sono ammesse restrizioni più specifiche dei due namespace. |
| `OUF_ONTOPIA_MAX_CANDIDATES` | `10` | Limite dei risultati fra 1 e 64. |
| `OUF_SEM_DISCOVERY_SOURCE_POLICY` | `MIRROR_THEN_NATIONAL` | Politica di selezione. |

Con `MIRROR_THEN_NATIONAL` il worker consulta la release locale prima di ammettere il provider nazionale. `NATIONAL_THEN_MIRROR` resta un alias accettato per le installazioni esistenti e ora segue lo stesso ordine. `MIRROR_ONLY` e `NATIONAL_ONLY` selezionano una sorgente sola.

Il mirror verifica e carica lo snapshot all'avvio. Per aggiornarlo, conserva la directory precedente e configura la nuova coppia percorso e pin. Una release assente produce `ONTOPIA_SNAPSHOT_UNAVAILABLE`. Un manifesto o un artefatto presente ma non valido blocca la ricerca con `ONTOPIA_SNAPSHOT_REJECTED`. Dopo un'astensione o un'assenza, il worker salva il punto di ripresa e libera il lease locale prima di ammettere il Gateway. Il ripiego riprende nel budget originale. Una variazione della release o della configurazione lessicale durante la pausa blocca la ripresa automatica.

Il costruttore salva l'inversa `skos:topConceptOf` sui concetti, anche se il collegamento è dichiarato nel file separato dello schema selezionato. Il manifesto attesta questa estrazione con `topConceptLinksPreserved`. Uno snapshot v1 con concetti o schemi privo di tale evidenza viene bloccato con `ONTOPIA_SNAPSHOT_TOP_CONCEPT_REBUILD_REQUIRED`. Per ripristinarlo, rigenerare lo snapshot dal checkout verificato della stessa release e configurare il nuovo pin.

Per impostazione predefinita la posizione sorgente è una URN `urn:ouf:ontopia:checkout:<commit>/<percorso>`. Configurare un prefisso HTTPS solo quando il commit e i file sono disponibili all'indirizzo risultante. Per esempio, per un commit verificato nel repository ufficiale, il prefisso è `https://github.com/italia/daf-ontologie-vocabolari-controllati/blob/`. La verifica offline attesta i file del checkout locale.

Il mirror deriva l'indice dalle definizioni RDF dello snapshot e conserva sottoclassi, domini, range, appartenenza a codelist e versioni dichiarate. L'impronta SHA-256 lega la versione della proiezione all'artefatto verificato tramite il pin. I token completi sono confrontati dopo la normalizzazione morfologica e l'applicazione dei sinonimi curati. L'IDF è calcolato per tipo di risorsa. La copertura dell'intestazione e la precisione della corrispondenza determinano il segnale primario. Commenti, descrizione, esempi e dominio possono rafforzarlo. Un conflitto di tipo lo riduce.

Una classe di riga risolta limita le proprietà ai domini della classe, alle superclassi e ai domini raggiungibili tramite una proprietà oggetto. I domini mancanti generano `DOMAIN_EVIDENCE_MISSING`. Le espressioni di dominio che il registro non sa leggere generano `DOMAIN_EXPRESSION_UNRESOLVED`. Nelle ricerche circoscritte alla classe, questi casi sono indicati nella diagnostica. Quando nessun candidato supera la soglia, la diagnostica riporta `NO_CREDIBLE_CANDIDATE` e la lista rimane vuota. Il banco sintetico locale si esegue con `mvn -o -Dtest=OntopiaSchoolsIndexTest test`.

I risultati espongono il provider per candidato. Lo stato di una ricerca conclusa registra `sourceProviderIds` anche in caso di risultato vuoto. La posizione del file nel commit e il suo SHA-256, il commit e gli hash dello snapshot sono conservati nel candidato, insieme all'RDF e al relativo hash. La provenienza usa le proprietà `providerId`, `commit`, `fileSha256`, `snapshotSha256`, `manifestSha256` e `indexSha256` sotto `https://w3id.org/ouf/semantic/provenance#` nel companion RDF.

### Domini dichiarati come unione di classi

Con `ouf.semantic.row-model.live-catalog=true` ricerca nel mirror, ricerca fra i pubblicati, valutazione e verifica finale leggono domini e codomini con lo stesso lettore, `ClassExpressions`. A opzione spenta un'unione resta `DOMAIN_EXPRESSION_UNRESOLVED` e le uscite storiche non cambiano.

* Una dichiarazione `owl:unionOf` di sole classi con nome è soddisfatta se la classe della riga è uno dei membri o una sua sottoclasse provata.
* Più dichiarazioni `rdfs:domain` restano tutte obbligatorie, anche quando una è un'unione.
* Unioni annidate, vuote o cicliche, intersezioni, complementi, restrizioni e nodi anonimi incompleti non sono supportati. Una sola espressione non letta rende non risolto l'intero ruolo.
* Nella ricerca della classe della riga un'unione non è un indizio per nessuno dei suoi membri.
* Il codominio a unione di una relazione è ammesso solo sul termine finale, quando il valore ha una propria classe provata che appartiene a un membro. Non prova la classe del passo successivo di un percorso. Il codominio a unione di una proprietà dati è letto solo con le [regole automatiche](#pubblicazione-automatica-delle-ontologie-d-180).
* Un dominio assente resta `DOMAIN_EVIDENCE_MISSING`.

L'unione non viene mai copiata in `domainRefs`, che vale come elenco di domini tutti obbligatori. Resta nell'RDF immutabile della revisione adottata (`revision_rdf_snapshot`), da cui la ricerca e la valutazione la rileggono. I termini già adottati dal mirror non richiedono migrazioni né una nuova adozione. Un termine proposto a mano non può esprimere un'unione. La ricevuta riporta l'unione intera in `ASSERTED_DOMAIN_UNION` e il membro che la soddisfa in `DOMAIN_UNION_MEMBER`.

Le ricevute il cui esito può dipendere da un'unione dichiarano le regole `d129-assess-v3`, incluse nella loro chiave logica. Una ricevuta negativa emessa con la regola precedente non blocca quindi la nuova valutazione. Le altre ricevute conservano `d129-assess-v2` e la stessa chiave.

La prova su tutte le unioni di uno snapshot si esegue con `mvn -o -Dtest=ClassUnionTest -Dmirror.dir=<snapshot> test`.

## Pubblicazione automatica delle ontologie (D-180)

L'opzione `OUF_ONTOPIA_PUBLICATION_ENABLED` è spenta per difetto. Per attivarla impostare anche
`OUF_ONTOPIA_PUBLICATION_POLICY_REF=D-180`. Servono il mirror verificato, il [catalogo vivo](LIVE_CATALOG.md)
remoto v2 con IAM e le migrazioni fino a V58. Il pin del mirror e quello del file di rilascio devono coincidere.
L'attivazione, la revoca e il cambio di mirror seguono la transizione D-141. Prima del cambio attendere
l'ACK delle notifiche precedenti, poi aumentare l'epoca della base installata. La restrizione dei namespace
dopo una pubblicazione richiede riesame esplicito, per evitare di interpretarla come ritiro di termini.

Per tornare a una copia già sostituita montare i suoi file verificati e impostare
`OUF_ONTOPIA_MANIFEST_SHA256` e `mirrorManifestSha256` sullo stesso SHA-256. Nel file di rilascio
usare una nuova `epoch` crescente e il `catalogHash` della base installata. Eseguire la
[transizione D-141](DISCOVERY_RECOVERY.md) con la generazione uscente, il riferimento alla decisione
e il `configurationDigest` del successore configurato per quella copia e D-180. Il database deve
attivare una generazione successiva a quella dell'ultima pubblicazione OntoPiA. Aumentare solo
`epoch` lascia il ritorno bloccato con `ONTOPIA_SUPERSEDED`. Usare lo stesso procedimento per
tornare alla copia più recente. Verificare lo stato `PUBLISHED` del pin atteso e la conferma
dell'evento del catalogo. La sola disponibilità del servizio non prova la pubblicazione.

Il worker carica prima il catalogo e lo rende disponibile anche con il frame `DRAINED`. A registro
vuoto usa il manifesto installato come `BASELINE` nell'outbox. La prima riga del catalogo vivo
richiede un insieme pubblicato. A ogni nuova installazione, se cambia la vista servita, il worker
attende la conferma del relativo evento prima di pubblicare OntoPiA.

La metrica `ouf.semantic.ontopia.publication.phase` distingue le attese del frame e della conferma,
la replica che segue, la preparazione e la pubblicazione. Il catalogo resta `READY` in tutte queste
fasi. Il worker riprende da solo dopo l'attivazione. Una volta riconosciuta la copia pubblicata
non rilegge il mirror a ogni ciclo.

La prenotazione V46 è separata dal caricamento V36 e identifica tenant, manifesto, namespace,
regole di ammissione e generazione D-141. Applicare V58 prima del cambio di frame, con i vecchi
worker di pubblicazione fermi. Le prenotazioni preesistenti vengono associate alla generazione
installata in quel momento, conservando token, contatori, inizio e prossimo tentativo.
V58 riporta in `PAUSED` anche le eventuali prenotazioni `EXHAUSTED`.

Un guasto temporaneo sospende solo la pubblicazione. Le attese crescono da 5 a 15, 60, 300 e
900 secondi, poi proseguono a 900 secondi, con una variazione fino al 20% e nel rispetto di
`Retry-After`. Il worker riprova da solo finché la generazione è corrente (D-155, D-174).
Un contenuto incompatibile resta in `BLOCKED` e viene riesaminato ogni 900 secondi con la
stessa variazione. Il riesame ripete tutti i controlli, compreso quello sulla generazione
necessaria per tornare a una copia precedente. Il riavvio conserva l'attesa già fissata.

`GET /api/semantic/v1/ontopia/publication` restituisce `WAITING` durante la pausa e `REJECTED`
con il motivo del rifiuto. In entrambi i casi `retryAt` indica il prossimo tentativo.
Trascorse 24 ore da `failing_since`, `incidentOpen` segnala un solo incidente per prenotazione,
anche durante i riesami e tra più repliche. Il commit della pubblicazione elimina la prenotazione
e chiude la segnalazione. Se prima viene attivata una nuova generazione D-141, V58 chiude la
vecchia prenotazione come `SUPERSEDED`, conservando contatore e motivo. La nuova generazione
ha una propria prenotazione.

Il worker prepara i termini fuori transazione. Una sola transazione verifica la prenotazione
V46, la testa V26 e il frame attivo, registra insieme le revisioni e il nuovo insieme, ammette l'impronta
V37 e accoda un evento anche alla prima installazione. La chiave della pubblicazione comprende
lo SHA-256 del manifesto, le regole e la generazione. Il checksum dei nuovi insiemi include questi
tre valori anche quando i membri sono identici. Un arresto prima del commit lascia la vista precedente.
Dopo il commit la rilettura riconosce
la release e l'outbox riprende dallo stesso evento. Il callback usa IAM e il normale budget di consegna.

Sono ammesse solo le definizioni dei file di ontologia nei prefissi configurati. Si usa la proiezione
`PROPERTY` anche per le proprietà oggetto. L'RDF originale è in `revision_rdf_snapshot`, la provenienza
in `definition_json.adoptionProvenance` e il companion originale in `ontopia_revision`. Un editore
non dichiarato resta nullo. `SYSTEM:ONTOPIA` opera per D-180 senza generare decisioni THS.
Le altre adozioni, i vocabolari e la conferma del caricamento seguono il percorso ordinario.

Quando manca un ruolo si seguono soltanto proprietà nominate della copia ammessa. `inverseOf` scambia
dominio e codominio, `subPropertyOf` conserva il ruolo. La prova separata riporta le asserzioni di origine.
Una disgiunzione resta un gruppo di alternative, anche per tipi letterali nel percorso automatico.
Le ricevute dipendenti dalle nuove regole usano `d129-assess-v5`. Quelle che ammettono testo verso `xsd:anyURI` usano le [versioni proprie](LIVE_CATALOG.md#testo-verso-un-indirizzo-xsdanyuri). Per le colonne CSV tipizzate valgono le [versioni proprie](CSV_READER_PROOFS_V1.md#codominio-a-unione-di-tipi). Restano esclusi i ruoli non risolti,
incluse le enumerazioni anonime `oneOf`. La discovery continua a consultare la copia completa.

Le revisioni con RDF e prova invariati mantengono la provenienza della prima pubblicazione.
Una revisione locale o manuale prevale e produce `CONFLICT`. Se la nuova copia è ambigua,
illeggibile per un termine o non dimostra il suo ritiro, `RETAINED` conserva la revisione
automatica attiva anche negli indici CSV. Il campo `retained` di
`GET /api/semantic/v1/ontopia/publication` indica nome, IRI, motivo, revisione, manifesto e file
di origine. La pubblicazione è `PUBLISHED` con `incidentOpen=true`. La lista mostra fino a 10.000
termini, prima quelli con più riferimenti, e `retainedTruncated` segnala eventuali omissioni.
Alla prima copia chiara il termine esce dalla lista. Lo storico conserva l'esito e l'ultimo file
verificato per valutare eventuali rimozioni successive.

La pubblicazione si ferma se la copia è illeggibile nel suo insieme oppure se ritiri e
conservazioni riguardano almeno due termini automatici utilizzati e superano il 25% di quelli
utilizzati (`ONTOPIA_ABNORMAL_LOSS`). Ogni revisione conta una volta, anche con più consumatori.
Anche al ritorno a una copia precedente, una rimozione provata o una deprecazione certa
ritira il termine dalle scelte attive.
La pratica conserva `semanticId`, `revisionId` e `publicationSetId` originali. La risoluzione storica
singola e in batch restituisce la revisione `RETIRED`. La scheda THS la indica in `missing` e la
verifica della revisione attiva la rifiuta. Se il termine ricompare, riceve una nuova revisione.
Per controllare una release e i termini
in uso interessati da modifiche o ritiri si può interrogare il resoconto persistente.

```sql
select r.frame_generation, r.admission_rules, r.manifest_sha256, r.source_commit, i.semantic_id, i.outcome, i.reason,
       i.previous_revision, i.revision_id, i.consumer_count
from ouf_sem.ontopia_release r join ouf_sem.ontopia_result i using (publication_set_id)
where r.manifest_sha256 = :pin and i.outcome <> 'UNCHANGED'
order by r.frame_generation, r.admission_rules, i.outcome, i.semantic_id;
```

Per ripetere il censimento offline usare `mvn -o -Dtest=OntopiaReleaseTest -Dmirror.dir=<directory> test`.
Il test scrive le esclusioni in `target/ontopia-excluded.tsv`. Con il database isolato della CI eseguire
`OntopiaReleaseRuntimeTest` per l'aggiornamento sintetico. Per misurare la pubblicazione su un database
vuoto selezionare solo `-Dtest=OntopiaReleaseRuntimeTest#measurePostgres -Dmirror.db.dir=<directory>`.

## Retry e cambio di sorgenti (D-141)

Per lo stesso soggetto e la stessa chiave, il replay restituisce lo stato del job originale anche con tutte le sorgenti spente. La richiesta comprende tipo, intento senza spazi esterni, lingue in minuscolo senza duplicati in ordine di preferenza e contesto normalizzato, se presente. Una differenza produce HTTP 409 `SEM_DISCOVERY_IDEMPOTENCY_CONFLICT`.

* `provider_policy.requestFingerprint` contiene la versione 2 e lo SHA-256 del JSON degli argomenti. Per il ritorno a #85 la colonna `request_fingerprint` inserisce tra lingue e contesto gli ID selezionati dalla policy corrente con il mirror spento, ordinati e inclusivi degli altri adapter disabilitati. Con `MIRROR_ONLY` la lista è vuota. La compatibilità della colonna vale a parità di selezione al ritorno.
* Il lettore verifica i dati originari e ricalcola la colonna con gli ID salvati in `provider_policy.legacyProviderIds`, anche se cambia l'inventario. Per le righe senza versione prova le selezioni complete e non vuote delle policy note sull'inventario disponibile, con mirror spento e acceso. Rifiuta versioni sconosciute, metadati parziali e combinazioni non ricostruibili.
* `provider_policy.admittedProviderIds` registra le sorgenti abilitate alla creazione. `discovery_attempt` conserva i tentativi. Il campo `sourceProviderIds` dell'evento `DISCOVERY_COMPLETED` registra le sorgenti consultate per il risultato. Include il mirror se si è astenuto e lo esclude se lo snapshot era assente.

La [macchina a stati della discovery](DISCOVERY_RECOVERY.md) vincola il job al frame
di ammissione. Ogni cambio di sorgenti o di snapshot richiede lo svuotamento governato.

| Condizione alla ripresa | Esito |
|---|---|
| Frame diverso senza svuotamento | Diniego `SEM_DISCOVERY_FRAME_NOT_DRAINED` prima del claim |
| Passo salvato nel frame originale | Conserva risultato ed esclusioni senza rilettura |
| Identità del mirror incoerente con il checkpoint | `BLOCKED` con `ONTOPIA_INDEX_CHANGED` |
| Checkpoint, titolarità o generazioni incoerenti | `BLOCKED` con `SEM_DISCOVERY_STATE_INVALID` |
| Risultato definitivo del mirror previsto dal piano | Evita solo il ripiego nazionale e conserva gli altri passi obbligatori |
| Attesa di slot o fermo prima del commit di dispatch | Conserva il conteggio e verifica il tempo residuo |
| Arresto dopo il commit di dispatch, anche prima dell'invio HTTP | Tentativo consumato, esito da riconciliare |
| Lease scaduta dopo una lettura senza checkpoint | `LEASE_EXPIRED` e rilettura entro il budget originale |
| Altra dipendenza esaurita o prossima attesa oltre la scadenza del job | `PAUSED_EXHAUSTED` con riconciliazione dei tentativi verificati nello stesso commit |

Un job bloccato resta visibile come `FAILED` con `recoveryState=BLOCKED`. Un nuovo invio della stessa richiesta non lo riattiva. Il ritorno a #85 richiede due prove di svuotamento e la configurazione storica compatibile.

## Riproduzione delle query SUAP

```powershell
$intents = @(
  'PROPERTY', 'indirizzo della sede dell’attività commerciale',
  'PROPERTY', 'codice fiscale dell’impresa',
  'PROPERTY', 'data di inizio attività',
  'CLASS', 'tipo di procedimento amministrativo',
  'CLASS', 'comune',
  'PROPERTY', 'denominazione dell’esercizio',
  'PROPERTY', 'dati catastali foglio particella'
)
java "-Dontopia.manifestSha256=$pin" "-Dloader.main=$package.OntopiaMirrorSearch" -cp $jar $launcher 'target/ontopia-696a5b5' @intents
```

Il comando usa lo stesso provider del registro, senza avviare Spring o PostgreSQL, e mostra al massimo cinque candidati per intento. Imposta `$pin` allo SHA-256 stampato dal costruttore. L'opzione JVM `-Dontopia.provenanceBaseUrl=<prefisso>` corrisponde alla configurazione del prefisso HTTPS.
