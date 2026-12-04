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
| `OUF_SEM_DISCOVERY_SOURCE_POLICY` | `NATIONAL_THEN_MIRROR` | Politica di selezione. |

- `NATIONAL_ONLY` usa il provider nazionale.
- `NATIONAL_THEN_MIRROR` usa prima il nazionale quando abilitato. Una risposta riuscita chiude la ricerca, anche se vuota. Se il nazionale è disabilitato o ha un'indisponibilità transitoria comprovata, il worker può usare il mirror abilitato. Il circuito nazionale conserva l'incidente e il proprio `Retry-After`. Un blocco per autorizzazione, integrità, errore ignoto o annullamento conserva il proprio esito.
- `MIRROR_ONLY` seleziona il mirror abilitato.

Il provider verifica e carica lo snapshot all'avvio. Per aggiornarlo, conserva la directory precedente e configura una nuova coppia percorso e pin. Uno snapshot rifiutato segnala `ONTOPIA_SNAPSHOT_REJECTED` nel percorso del provider, con errore permanente.

Per impostazione predefinita la posizione sorgente è una URN `urn:ouf:ontopia:checkout:<commit>/<percorso>`. Configurare un prefisso HTTPS solo quando il commit e i file sono disponibili all'indirizzo risultante. Per esempio, per un commit verificato nel repository ufficiale, il prefisso è `https://github.com/italia/daf-ontologie-vocabolari-controllati/blob/`. La verifica offline attesta i file del checkout locale.

Le parole chiave sono normalizzate per maiuscole, accenti e radici semplici. All'avvio il provider calcola l'IDF di ogni radice nel corpus del tipo richiesto. Per ogni parola usa il peso maggiore tra etichetta, nome locale e commento. Premia le etichette con alta copertura delle proprie parole, quelle che iniziano con la prima parola chiave e la corrispondenza integrale, con un bonus maggiore per l'italiano. Un commento che riprende la stessa etichetta può rafforzare il segnale di inizio etichetta. Basta una parola corrispondente per entrare tra i candidati prima del limite. Le parità di punteggio del provider usano la pertinenza dell'etichetta e il numero di parole corrispondenti.

I risultati espongono il provider per candidato. Lo stato di una ricerca conclusa registra `sourceProviderIds` anche in caso di risultato vuoto. La posizione del file nel commit e il suo SHA-256, il commit e gli hash dello snapshot sono conservati nel candidato, insieme all'RDF e al relativo hash. La provenienza usa le proprietà `providerId`, `commit`, `fileSha256`, `snapshotSha256` e `manifestSha256` sotto `https://w3id.org/ouf/semantic/provenance#` nel companion RDF.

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
