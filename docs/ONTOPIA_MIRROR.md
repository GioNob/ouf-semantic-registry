# Mirror OntoPiA per la discovery

Il provider `ONTOPIA_MIRROR` legge uno snapshot locale in sola lettura. Usa il normale worker di discovery e pubblica candidati con RDF, hash e provenienza nel percorso di adozione già governato.

## Costruzione offline

Il costruttore Java usa Jena, già incluso nel modulo, per interpretare Turtle, anche per restrizioni OWL e liste con nodi anonimi. Legge il commit `HEAD` dal checkout fornito, confronta ciascun Turtle tracciato con il relativo blob del commit e gestisce la conversione CRLF solo se ricostruisce quei byte esatti.

```powershell
mvn -o -B -ntp -DskipTests package
$jar = 'target/semantic-registry-1.0.3.jar'
$launcher = 'org.springframework.boot.loader.launch.PropertiesLauncher'
$package = 'it.comune.trieste.ouf.semantic.adapters.discovery'
java "-Dloader.main=$package.OntopiaSnapshotBuilder" -cp $jar $launcher 'C:/path/to/ontopia' 'target/ontopia-696a5b5'
```

Il comando verifica `resources.json` e `manifest.json` prima di pubblicare la coppia insieme in una nuova directory. Il manifesto include commit completo del checkout, data del commit, conteggi per tipo, SHA-256 dei Turtle e SHA-256 di `resources.json`. Il comando stampa lo SHA-256 del manifesto da conservare con il pin di installazione.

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

Una classe di riga risolta limita le proprietà ai domini della classe, alle superclassi e ai domini raggiungibili tramite una proprietà oggetto. I domini mancanti generano `DOMAIN_EVIDENCE_MISSING`. Le espressioni di dominio anonime generano `DOMAIN_EXPRESSION_UNRESOLVED`. Nelle ricerche circoscritte alla classe, questi casi sono indicati nella diagnostica. Quando nessun candidato supera la soglia, la diagnostica riporta `NO_CREDIBLE_CANDIDATE` e la lista rimane vuota. Il banco sintetico locale si esegue con `mvn -o -Dtest=OntopiaSchoolsIndexTest test`.

I risultati espongono il provider per candidato. Lo stato di una ricerca conclusa registra `sourceProviderIds` anche in caso di risultato vuoto. La posizione del file nel commit e il suo SHA-256, il commit e gli hash dello snapshot sono conservati nel candidato, insieme all'RDF e al relativo hash. La provenienza usa le proprietà `providerId`, `commit`, `fileSha256`, `snapshotSha256`, `manifestSha256` e `indexSha256` sotto `https://w3id.org/ouf/semantic/provenance#` nel companion RDF.

## Retry e cambio di sorgenti (D-140)

Per lo stesso soggetto e la stessa chiave, il replay restituisce lo stato del job originale anche con tutte le sorgenti spente. La richiesta comprende tipo, intento senza spazi esterni, lingue in minuscolo senza duplicati in ordine di preferenza e contesto normalizzato, se presente. Una differenza produce HTTP 409 `SEM_DISCOVERY_IDEMPOTENCY_CONFLICT`.

* `provider_policy.requestFingerprint` contiene la versione 2 e lo SHA-256 del JSON degli argomenti. Per il ritorno a #85 la colonna `request_fingerprint` inserisce tra lingue e contesto gli ID selezionati dalla policy corrente con il mirror spento, ordinati e inclusivi degli altri adapter disabilitati. Con `MIRROR_ONLY` la lista è vuota. La compatibilità della colonna vale a parità di selezione al ritorno.
* Il lettore verifica i dati originari e ricalcola la colonna con gli ID salvati in `provider_policy.legacyProviderIds`, anche se cambia l'inventario. Per le righe senza versione prova le selezioni complete e non vuote delle policy note sull'inventario disponibile, con mirror spento e acceso. Rifiuta versioni sconosciute, metadati parziali e combinazioni non ricostruibili.
* `provider_policy.admittedProviderIds` registra le sorgenti abilitate alla creazione. `discovery_attempt` conserva i tentativi. Il campo `sourceProviderIds` dell'evento `DISCOVERY_COMPLETED` registra le sorgenti consultate per il risultato. Include il mirror se si è astenuto e lo esclude se lo snapshot era assente.

Il worker usa la configurazione attiva alla presa in carico. Il checkpoint del mirror conserva l'astensione, la diagnostica e le esclusioni anche a mirror spento. Un retry nazionale salta il mirror anche se è stato appena acceso. La prenotazione di un provider conserva la titolarità del lavoro, ma i candidati rimangono in memoria fino alla pubblicazione. Il worker prenota quindi le sorgenti residue prima di ripetere entro budget tutte le letture non pubblicate. Candidati ed evento vengono pubblicati insieme una sola volta.

| Condizione alla ripresa | Esito |
|---|---|
| Checkpoint valido e Schema.gov selezionato | Prosegue su Schema.gov senza ripetere la ricerca locale |
| Mirror ancora selezionato con identità diversa dal checkpoint | `BLOCKED` con `ONTOPIA_INDEX_CHANGED` |
| Checkpoint incoerente | `BLOCKED` con `SEM_DISCOVERY_STATE_INVALID` |
| Manca una sorgente già prenotata o il passo nazionale richiesto dal checkpoint | `BLOCKED` con `SEM_DISCOVERY_RESIDUAL_PROVIDER_UNAVAILABLE` |
| Nessuna sorgente abilitata | `BLOCKED` con `SEM_DISCOVERY_NO_ENABLED_PROVIDER` |
| Tentativo parcheggiato con titolarità o generazioni incoerenti | `BLOCKED` con `SEM_DISCOVERY_STATE_INVALID`, senza modificare il tentativo non verificato |
| Crash dopo la ripresa da `SEM_DISCOVERY_PROVIDER_SLOT_BUSY` | Se la lease ripristinata è scaduta, V28 registra `LEASE_EXPIRED` e addebita un nuovo tentativo entro il budget residuo |
| Altra dipendenza esaurita o prossima attesa oltre la scadenza del job | `PAUSED_EXHAUSTED` con riconciliazione dei tentativi parcheggiati verificati nella stessa transazione |

Dopo l'astensione del mirror il worker prenota insieme tutte le sorgenti residue. Se una sorgente è occupata, annulla le nuove prenotazioni del gruppo e l'addebito provvisorio prima di attendere. Il checkpoint locale rimane valido. Se una versione precedente ha lasciato una prenotazione inattiva per una lettura conclusa ma mai pubblicata, il worker la libera prima di attendere Schema.gov. La cronologia dei tentativi conserva l'obbligo di rileggere la sorgente.

In caso di blocco o esaurimento durante l'attesa di uno slot, il worker verifica soggetto, proprietario, generazioni e tentativo aperto. Solo `busy_until` nullo indica un tentativo parcheggiato. Il worker registra `DEFERRED` con la causa, conserva la scadenza originale in `provider_policy.deferredSlots` e libera la prenotazione logica. La dipendenza resta in `RETRY_WAIT` con contatori e limiti invariati. Solo per la contesa senza incidenti, errori precedenti o attese del provider, la scadenza del job concluso viene rimossa dalla pianificazione della dipendenza per evitare un esaurimento spurio in V28. Gli incidenti aperti conservano la propria scadenza. Nessun successo viene attribuito al provider.

Un job bloccato resta visibile come `FAILED` con `recoveryState=BLOCKED`. Un nuovo invio della stessa richiesta non lo riattiva. Il worker storico #85 non conosce questa regola di ripresa. Il ritorno 47 parte dalla 46 a mirror spento. Per il ritorno 49 dopo la 48 con mirror acceso occorre il worker corretto.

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
