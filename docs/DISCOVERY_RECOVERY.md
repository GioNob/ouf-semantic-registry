# Discovery e cambio di frame (D-141)

## Stato del servizio

```mermaid
stateDiagram-v2
    [*] --> ACTIVE
    ACTIVE --> DRAINING : begin_discovery_drain
    DRAINING --> DRAINED : prova completa entro il termine
    DRAINING --> DRAIN_FAILED : termine scaduto
    DRAIN_FAILED --> DRAINED : ritorno autorizzato e riconciliazione completa
    DRAINED --> ACTIVE : activate_discovery_frame e seconda prova
```

La riga unica di `ouf_sem.discovery_frame` coordina tutte le repliche della stessa base.
La generazione avanza solo all'attivazione. La scadenza è assoluta e usa il tempo di PostgreSQL.
Lo stato effettivo diventa `DRAIN_FAILED` anche se il poller si ferma prima di registrare
il timeout. Anche una prova di quiete venuta meno dopo `DRAINED` rende negativo il controllo.
Il servizio di lettura resta disponibile. Il polling di controllo può continuare a worker fermi.

### Ricerca locale e cataloghi facoltativi

Ogni richiesta, anche se soddisfatta subito da un pubblicato o senza fonti
ammesse, richiede il frame attivo. Un errore di configurazione della lista
disabilita i cataloghi dal vivo. La verifica del file delle credenziali avviene
prima dell'invio anche con token in cache. Restano validi i vincoli di cambio
del frame quando cambia la configurazione.

Con `MIRROR_THEN_LIVE`, `GET /api/semantic/v1/discovery-requests/providers`
e i dettagli della salute del frame segnalano in `liveCatalogs` l'assenza di
cataloghi (`LIVE_CATALOG_NOT_CONFIGURED`) o una configurazione non valida
(`LIVE_CATALOG_CONFIGURATION_INVALID`). Entrambi i casi generano un avviso
all'avvio e lasciano disponibile la ricerca locale nel frame attivo.
Con `MIRROR_ONLY` questi campi aggiuntivi sono assenti.

Il worker riserva un turno alla copia locale. Se occorre proseguire, salva il
passo del mirror e lascia la richiesta in coda con la stessa identità. Un solo
ciclo in background per replica gestisce le sonde e le ricerche esterne.
Per ciascun catalogo `request-timeout` limita complessivamente interrogazioni,
autenticazione, attesa di capacità e letture RDF della ricerca o della sonda,
entro la scadenza del worker. Le attese transitorie restano in `catalogWaits`.
Un risultato parziale può avere una `continuationRequestId` per la ripresa.

Solo la ricevuta firmata del Gateway, legata al corpo e alla capability di
discovery, può attestare `termsOrigin = MCP_ONBOARDING_METADATA_V1`.
È un'estensione del contratto da attivare a monte. Onboarding deve distinguere
i metadati dai valori di **tutte** le righe. MCP deve ricavare `meaningTerms`
e `classTerms` solo dai metadati autorizzati e verificare con Onboarding
che nessun termine provenga dalle righe. Il Gateway deve emettere il campo
solo dopo questa verifica, mai copiarlo dagli argomenti del chiamante.
Semantic non vede le righe omesse da `sampleValues` e non può garantire da solo
questa proprietà. Il confronto Unicode dei campioni dichiarati, anche sulle
espansioni, è un controllo aggiuntivo.

Senza attestazione, inclusa l'API nativa, restano disponibili i pubblicati
e la copia locale. Lo stato riporta `localOnlyReason` con
`TERMS_ORIGIN_UNVERIFIED` per termini privi di attestazione. In modalità
mista, in assenza di termini non verificati, gli errori di inventario usano
gli stessi codici di `liveCatalogs`. Resta `LIVE_TERMS_OR_CATALOG_UNAVAILABLE`
quando i termini attestati non superano i filtri dei cataloghi. Un riscontro
pubblicato è indicato da `localMatches`. Il limite complessivo è 48 unità UTF-16
sommando le due liste, senza separatori aggiunti. Il 422 `INTENT_INVALID`
termina la singola ricerca.

Per un guasto transitorio, anche a tentativi esauriti, il worker verifica
periodicamente la rotta guasta con il termine o la risorsa di configurazione.
In assenza della rotta verifica entrambe. La sonda rispetta `Retry-After`,
generazione e capacità. Dopo l'esaurimento è un controllo di disponibilità
senza dati utente, al più uno per intervallo `backoff-cap` per dipendenza.
Solo il successo riapre il catalogo. Non rinnova i budget dei job esauriti
e non ripete le loro ricerche. Revoche e rifiuti permanenti escludono la sonda.

### Primo avvio e migrazione da #85

Su una base nuova o con quiete già provata, il servizio crea il frame `ACTIVE` di
generazione zero dopo Flyway e prima dello scheduling, anche a poller disabilitato.
La chiave unica serializza gli avvii concorrenti. Il primo digest registrato resta
vincolante. Prima della registrazione mancano le condizioni sia per gli inserimenti
sia per i claim. Ogni replica attiva si lega alla propria generazione all'avvio.
Una replica di controllo può leggere lo stato prima dell'attivazione del successore.

Se #85 lascia attività irrisolte, V33 crea direttamente `ACTIVE` con identità
`LEGACY`. Le firme storiche di claim, la scadenza senza argomenti e il rinnovo
HUMAN di #85 richiedono tutte `ACTIVE/LEGACY`. Ciascuna acquisisce il lock
condiviso sul frame fino al commit, anche nella manutenzione che #85 esegue
prima della transazione di claim. Prima del drain ordinario occorre far terminare
al predecessore i job ancora eseguibili. In drain storico e durante il ritorno
urgente autorizzato, il poller aggiornato blocca la dipendenza senza esecutore
e verifica la sequenza di tentativi. Se prova che sono tutti `DEFERRED`, conserva
i contatori e chiude la scadenza senza aprire un incidente. Per un esaurimento
effettivo usa la firma V28 limitata alla singola dipendenza.

**Controllo R3.** `GET /api/semantic/v1/operations/discovery/drain` richiede
`ouf.semantic.discovery.operations.read` e il tenant configurato per le operazioni.
La risposta senza cache contiene `state`, `generation`, `deadline`, `urgent` e
`configurationDigest` dell'istanza interrogata. Il GET non avanza lo stato.
Un errore, una generazione inattesa, una risposta assente o uno stato diverso da
`DRAINED` impediscono il passaggio. R3 deve verificare la stessa generazione due volte,
sul frame uscente e subito prima di avviare i worker entranti. Il cablaggio di R3 è in Deploy.

## Procedura ordinaria

I comandi seguenti sono funzioni PostgreSQL con diritti dell'invocante ed esecuzione
revocata a PUBLIC. Eseguirli nella procedura di rilascio autorizzata, con un'identità
DB nominativa abilitata dal proprietario, in transazioni brevi READ COMMITTED.
Riservare i comandi e la modifica della configurazione al controllo di rilascio.
Usare riferimenti opachi alla decisione HUMAN, privi di segreti. La tabella immutabile
`discovery_frame_event` conserva utente di sessione, generazione, decisione e tempi.
Il DB registra il riferimento. La verifica dell'autorità e delle evidenze esterne spetta al controllo.
Ogni comando deve restituire `true`. In caso di risposta incerta rileggere stato ed eventi
prima di decidere, senza reiterare il cambio o modificare la scadenza.

1. Acquisire la generazione `g` tramite il GET. Fornire `max_seconds` dalla configurazione
   del rilascio, intero positivo obbligatorio senza default. Eseguire
   `select ouf_sem.begin_discovery_drain(:g, :max_seconds, :decision_ref)`.
   Il lock esclusivo attende le ammissioni già autorizzate. Il trigger di inserimento
   congela anche i produttori storici. Restano leggibili stato e replay idempotenti.
2. Lasciare il poller del frame uscente in funzione. Durante `DRAINING` smaltisce i job
   con i budget originali. Le esecuzioni si registrano nel commit del claim e si
   deregistrano all'uscita. All'avvio e a ogni ciclo il servizio ritira fino a 64
   registrazioni orfane sotto lock del job e della registrazione con SKIP LOCKED.
   Conta la titolarità del job in PostgreSQL. Una generazione superata, una lease
   scaduta o un job uscito da RUNNING senza lease provano che quell'esecuzione
   non può più pubblicare. L'età della riga non conta. Una replica lenta con
   lease valida mantiene la propria registrazione. Restano anche le righe archiviate
   con stopped_by_decision e i casi ambigui come RUNNING senza lease.
   Il ritiro non certifica l'arresto fisico del processo e non modifica slot,
   tentativi, checkpoint o budget. Il claim e la manutenzione riconciliano il
   job interrotto con le regole ordinarie. Per il ritorno urgente resta necessaria
   la prova di arresto descritta sotto.
   Prima di certificare, il controllo acquisisce il lock esclusivo del frame e verifica
   l'assenza di job PENDING o RUNNING, lease, esecuzioni, owner, dipendenze attive,
   tentativi non chiusi, attese di slot e slot RESERVED, IN_FLIGHT o UNCERTAIN.
   Il controllo chiude le ammissioni dei worker nello stesso commit di `DRAINED`.
3. Dopo la prima prova positiva arrestare le repliche uscenti. Avviare il solo
   controllo del successore con `ouf.semantic.discovery-worker.enabled=false`.
   Rileggere lo stato, verificare la generazione e confrontare il digest della nuova
   configurazione con il rilascio autorizzato. Chiamare
   `select ouf_sem.activate_discovery_frame(:g, :target_digest, :decision_ref)`.
   La funzione ripete autonomamente il controllo sotto lock. Solo dopo il commit
   avviare i worker del successore. Per un predecessore privo di endpoint usare
   il controllo aggiornato fino alla seconda prova e il target riservato `LEGACY`.
4. Prima dell'upgrade fermare ingressi e worker storici dopo lo smaltimento.
   Per il rientro da LEGACY usare il controllo aggiornato per il drain e la
   riattivazione. Non affiancare mai due versioni di worker.

## Ritorno urgente 47 → #85

1. A termine scaduto confermare `DRAIN_FAILED` e la generazione originale.
   Mantenere chiusi i produttori. Fermare tutte le repliche di lavoro e verificarne
   l'arresto anche in caso di crash o partizione. Una lease scaduta da sola non basta.
   Conservare la prova e ottenere una decisione HUMAN per il ritorno.
2. Registrare `select ouf_sem.authorize_discovery_return(:g, :stop_proof)`,
   dove il riferimento identifica la decisione e la prova di arresto. Le registrazioni
   orfane restano archiviate con quel riferimento. Il comando non rinnova i budget.
   Riavviare il poller aggiornato dello stesso frame, isolato dagli ingressi.
   In `DRAIN_FAILED` autorizzato esegue soltanto la manutenzione, senza claim o invii.
3. Attendere la riconciliazione V27. Non abbreviare lease, Retry-After o orizzonti
   di incertezza. Il timeout di drain limita la fase ordinaria, non autorizza il
   rilascio anticipato di uno slot. Il controllo riconcilia un job per volta.
   Un token verificato mai avviato termina DEFERRED, un invio senza esito provato
   termina LEASE_EXPIRED. I job non completabili diventano FAILED/BLOCKED,
   quelli già esauriti FAILED/PAUSED_EXHAUSTED. La generazione del job avanza.
   Input, chiave, entrambe le impronte, checkpoint, tentativi e contatori rimangono.
   `discovery_terminal_evidence` collega lo stato precedente all'incidente.
   Se un provider esaurito nega l'ammissione prima del primo invio, il job conserva
   il riferimento al medesimo incidente del provider. Un guasto della sola coda
   usa l'ambito logico DISCOVERY_QUEUE per soggetto. Per questi incidenti consultare
   `discovery_terminal_evidence` e `discovery_incident` per identificativo.
   La vista operativa delle dipendenze mostra solo gli incidenti dei provider.
   Le dipendenze esaurite restano protette dall'incidente OPEN e dal comando HUMAN V28.
4. Se manca una prova, conservare `DRAIN_FAILED` e richiedere intervento.
   Vietati cancellazioni, azzeramenti, ripristini di snapshot e modifiche manuali dei token
   per ottenere via libera. Solo dopo `DRAINED`, arresto del poller e seconda prova,
   attivare `LEGACY` e avviare #85 nella configurazione di ritorno approvata.
   #85 ignora RESERVED e RESUMING. Nessun job nuovo deve essere selezionabile
   da `claim_discovery_owner_job` o `claim_discovery_job`. Verificare anche la
   compatibilità dell'impronta storica secondo [ONTOPIA_MIRROR.md](ONTOPIA_MIRROR.md).

## Ripresa nel frame attivo

All'ammissione il job conserva `frameGeneration`, `frameDigest` e la lista ordinata
`admittedProviderIds`. Il digest è separato dall'impronta v2 della richiesta.
Include contratto di ripresa `discovery-frame-v2`, identificativo di frame, policy delle sorgenti, profili
di capacità e recupero, inventario, configurazione di ricerca e identità del mirror
caricato, compresa l'assenza dello snapshot. Per il Gateway include abilitazione,
endpoint del token, client, riferimento al file della credenziale, scope, timeout,
anticipo del rinnovo e limite di risposta. L'identità di attestazione distingue
l'assenza di verifica dalla chiave pubblica Ed25519 con installazione e tolleranza
temporale. Il calcolo non legge né registra la credenziale. Configurare
`ouf.semantic.discovery-worker.frame-id` (`OUF_DISCOVERY_WORKER_FRAME_ID`) con un riferimento stabile del rilascio
per distinguere anche materiali esterni non letti dal servizio, per esempio cambi di
identità IAM. Non inserirvi credenziali. Mantenere lo stesso identificativo durante
una correzione compatibile e al ritorno. La versione Maven resta nella traccia dei
tentativi. Per un formato di checkpoint incompatibile cambiare il contratto e
svuotare il frame prima del passaggio. Finché serve il ritorno, entrambi i JAR
devono poter leggere i formati scritti e le migrazioni devono essere additive.
I nuovi adapter configurabili devono fornire `configurationIdentity()`.
Lo stesso vale per un verificatore di attestazione personalizzato. Il comando
HUMAN di rinnovo usa il profilo della replica. La replica passa a PostgreSQL
il proprio digest e la generazione del frame, distinta dalla generazione attesa
della dipendenza. La funzione SQL verifica entrambi sul frame `ACTIVE` prima
anche di restituire una sessione già concessa e mantiene il lock fino al commit.

Al riavvio si riutilizza la stessa configurazione verificata dal digest. Un cambio
senza svuotamento produce `SEM_DISCOVERY_FRAME_NOT_DRAINED` prima del claim,
anche per un job mai iniziato. Nessun riordino o ricostruzione dalla cronologia.
Il primo claim salva il piano ammesso. Ogni checkpoint acquisito riduce
`remainingProviders` e aggiorna `completedSteps` e `stepDigest`.
L'astensione locale salva `mirrorResidual` e prosegue verso il nazionale.
Un risultato locale definitivo esclude solo il ripiego nazionale.
La ripresa controlla il digest JSONB dei passi e l'identità del mirror.
Il commit di pubblicazione comprende candidati, conteggi ed evento univoco.

### Copia OntoPiA rifiutata

Il processo mantiene per tutta la sua vita l'identità della copia rilevata
all'avvio. Con ONTOPIA_SNAPSHOT_REJECTED la dipendenza resta BLOCKED e
l'incidente resta OPEN anche dopo il backoff. Le nuove richieste dello stesso
soggetto non consumano tentativi. Per sostituire la copia occorre riavviare
Semantic e seguire il normale cambio di frame se cambia il digest.

Prima del claim, anche a coda vuota, il worker del frame ACTIVE usa lo stato
d'avvio senza rileggere i file. Con copia verificata, assente o disabilitata,
una sola istruzione transazionale risolve questi incidenti per tutti i soggetti
e riporta le dipendenze a HEALTHY. Solo la replica che trova ancora il blocco
incrementa la generazione. I job falliti restano terminali e la riapertura
non consuma tentativi. Con copia assente MIRROR_THEN_NATIONAL consente alle
nuove richieste di proseguire sul nazionale.

## Ordine e proprietà

1. Il worker blocca una sola discovery_request (FOR UPDATE SKIP LOCKED nella scelta del job).
   Il filtro considera proprietari verificati, anche parcheggiati, e cooldown della fase.
   Un job con prenotazione da riconciliare o lease scaduta rimane selezionabile.
2. Per modificare prenotazioni prende pg_advisory_xact_lock sul soggetto, poi verifica proprietario,
   dipendenza e tentativo aperto. Le transizioni su più provider dello stesso soggetto sono così
   serializzate. Una collisione dell'hash può solo serializzare due transazioni brevi.
   Il claim ordinario blocca un solo job e un solo soggetto.
3. Per un nuovo passo si controlla l'intero insieme residuo, in ordine di provider_id.
   Si apre un solo tentativo. Il mirror con ripiego costituisce una fase indipendente.
   Alla fine del passo si chiude la dipendenza e si libera il proprietario prima del passo seguente.
   Se l'ammissione è negata si rilasciano **tutte** le proprie prenotazioni prima del commit,
   comprese quelle storiche. Quindi un job che aspetta un'altra sorgente non ne trattiene alcuna.
   Un proprietario in backoff o in attesa di slot aspetta solo il tempo o la capacità fisica.
4. V27 verifica job e dipendenza prima della capacità e dello slot. Dispatch e chiusura
   usano la stessa coppia di generazioni. Dopo i lock su job, dipendenza e slot,
   il worker rilegge lo stato effettivo del frame prima dell'invio. Se il drain
   è scaduto, l'addebito resta registrato per la riconciliazione e l'invio è negato.
   La manutenzione degli slot parte dalla capacità e
   non richiede lock sui job. La manutenzione di dipendenze chiuse e il comando HUMAN
   prendono la sola dipendenza prima dell'incidente. Nessun lock attraversa una lettura
   remota, l'attesa della risposta, una pausa o il polling successivo.

## Job

| Stato iniziale | Evento e transazione del worker | Stato persistito |
|---|---|---|
| PENDING/ACTIVE, PENDING/RETRY_WAIT dovuto o RUNNING con lease scaduta | Claim, verifica del lavoro precedente, incremento di worker_generation e lease limitata dal budget originale | RUNNING/ACTIVE, senza addebito al claim |
| RUNNING/ACTIVE | Ammissione negata per contesa o cooldown, rilascio nella transazione di ammissione | PENDING/RETRY_WAIT con attesa finita e rispetto di Retry-After |
| RUNNING/ACTIVE | Timeout dello slot, transazione di pausa | PENDING/RETRY_WAIT, stesso giro se già iniziato |
| RUNNING/ACTIVE | Esito transitorio, chiusura V28 e pausa nella stessa transazione | PENDING/RETRY_WAIT, prossimo giro soggetto al limite |
| RUNNING/ACTIVE | Passo intermedio concluso, esito V28 e checkpoint nello stesso commit | RUNNING/ACTIVE senza proprietario |
| RUNNING/ACTIVE | Ultimo esito, candidati, conteggi e audit nello stesso commit | SUCCEEDED |
| Eseguibile | Identità, checkpoint o sorgente necessaria non verificabili, oppure errore permanente | FAILED/BLOCKED |
| Eseguibile | Limite raggiunto o prossima attesa fuori budget | PENDING/PAUSED_EXHAUSTED |
| In corso | Cancellazione | CANCELLED, nessuna pubblicazione tardiva |

La manutenzione prima del claim riconcilia un job scaduto o terminale per ciclo senza
attendere next_attempt_at. Cerca anche tramite active_request e tentativo aperto, perché
il worker storico poteva eliminare discovery_provider_owner dopo un timeout di slot
finito in PAUSED_EXHAUSTED. I limiti temporali comprendono il fermo. Il worker non
riattiva un job terminale. Le decisioni HUMAN sulla dipendenza restano di competenza V28.

## Tentativo

| Stato | Transizione e transazione | Effetto |
|---|---|---|
| Assente | Ammissione sotto i lock del job e del soggetto | ACTIVE con busy_until e tentativo aperto RESERVED, senza addebito |
| RESERVED | Prima della lettura locale o del primo invio nazionale, oppure esito dell'adapter senza dispatch | STARTED, code nullo. Si addebita una volta la dipendenza e una volta il giro del job salvo astensione locale |
| RESERVED o iniziato | Timeout di uno slot | busy_until nullo. Resta RESERVED prima del primo invio, altrimenti PARKED. Nessun nuovo addebito |
| In attesa di slot | Riammissione verificata | Stesso token, nuova generazione worker e nuova lease. RESERVED resta tale, PARKED passa a RESUMING |
| RESUMING | Prima del nuovo invio o esito dell'adapter | Di nuovo iniziato con code nullo, senza un secondo addebito |
| RESUMING | Fermo prima del commit di dispatch | Riammissione dello stesso tentativo entro i limiti originari |
| RESERVED o parcheggiato | Rinuncia, scadenza, cancellazione o ammissione negata | DEFERRED con causa e rilascio. Nessun successo sintetico |
| Iniziato con lease scaduta | Riconciliazione al claim o in manutenzione | LEASE_EXPIRED, risultato non provato. Un'altra lettura richiede budget residuo |
| Qualunque tentativo aperto senza proprietario vivo | Riconciliazione sotto i lock del job e del soggetto, anche senza riga owner | Chiusura terminale con completed_at e motivo. DEFERRED per prenotazione o parcheggio abbandonato, LEASE_EXPIRED con PROVIDER_RESULT_UNPROVEN per STARTED. Rilascio del provider nello stesso commit |
| Iniziato | Esito del provider sotto fence | SUCCESS, TRANSIENT, BLOCKED o CANCELLED tramite finish_owner_dependency |

RESERVED e RESUMING sono valori di discovery_attempt.code con outcome nullo.
PARKED e STARTED hanno code nullo e si distinguono per busy_until rispettivamente nullo
o valorizzato. Una cancellazione prima della lettura chiude la prenotazione con DEFERRED. La decisione usa questi campi anche se il vecchio last_error_code
indica ancora uno slot occupato. Un token incoerente blocca il job senza modificare il tentativo.
Solo le dipendenze senza esecutore possono passare alla manutenzione per esaurimento.

Un job in RETRY_WAIT con titolarità verificata conserva il diritto di riprendere un
parcheggio. Un job CANCELLED, FAILED, SUCCEEDED o PAUSED_EXHAUSTED non lo conserva.
Il worker controlla soggetto, provider, request_id, generazione del tentativo e generazioni
del worker (anche quella immediatamente precedente in caso di cancellazione). Una titolarità
concorrente o una discordanza impedisce il rilascio. La chiusura azzera active_request,
request_generation e busy_until e rimuove le sole prenotazioni proprie. Conserva lo stato
terminale del job, inclusa la pausa per esaurimento, e i vincoli di ripresa della dipendenza.
Se al claim manca il proprietario di un job ancora eseguibile, il worker blocca il job
con SEM_DISCOVERY_STATE_INVALID. Prima di avanzare la generazione chiude nello stesso
commit i tentativi abbandonati che superano le verifiche di identità e generazione.

### Esaurimento al claim storico V28

Il claim V28 può portare il job a PENDING/PAUSED_EXHAUSTED incrementando solo
worker_generation. In manutenzione si accetta anche la generazione immediatamente
precedente se la lease del job è nulla, il limite persistito di tentativi è raggiunto
o il budget temporale è scaduto, e busy_until è nullo o scaduto. Devono coincidere
soggetto, provider, request_id, token corrente e generazione su dipendenza e tentativo.
Un altro proprietario, un tentativo successivo sul provider o una generazione di
esecuzione successiva per il job impediscono questa riconciliazione.
Il worker chiude STARTED come LEASE_EXPIRED con PROVIDER_RESULT_UNPROVEN e libera
la dipendenza senza restituire il tentativo consumato. Il job resta in pausa.

Anche un FAILED/BLOCKED storico per SEM_DISCOVERY_NO_ENABLED_PROVIDER può aver
avanzato di una generazione lasciando un parcheggio. Si richiedono le stesse
prove di titolarità e assenza di generazioni successive, job completato, lease
assente e tentativo parcheggiato senza codice. Il job resta terminale.

### Prenotazioni storiche già chiuse

Prima di applicare la scadenza V28, sia in manutenzione sia in ammissione, il worker
verifica sotto lock la dipendenza ACTIVE o RETRY_WAIT senza esecutore. Il predecessore addebitava
anche i provider mai raggiunti e chiudeva i loro tentativi con DEFERRED senza codice.
Solo se tutte le generazioni addebitate nella sessione sono consecutive e provano
questa chiusura, senza incidente né cooldown, la dipendenza passa a RETRY_WAIT
senza scadenza. La cronologia, il profilo e cumulative_attempts restano invariati.
La prima lettura effettiva parte da un tentativo, anche se la vecchia prenotazione
aveva raggiunto il limite. Con prove incomplete, letture precedenti nella sessione,
incidente o cooldown restano in vigore il budget e la normale scadenza V28.

La stessa prova si applica a coda vuota e alla chiusura del parcheggio che segue
un suffisso storico DEFERRED. Il token riconciliato è registrato in deferred_generation.
Per LEGACY la dipendenza così provata passa a HEALTHY mantenendo i contatori.
Ogni successiva prenotazione RESERVED chiusa senza addebito può propagare
la prova dalla sola generazione immediatamente precedente, a scadenza nulla
e in assenza di incidenti e attese. Resta intatto il codice del parcheggio chiuso.
La prima nuova prenotazione addebitata inizia il nuovo episodio da uno e incrementa
il cumulativo. Questo evita il controllo storico del limite anche senza scadenza.

### Regola write-ahead

L'invio esterno e il commit PostgreSQL sono operazioni distinte. Prima di chiamare il
trasporto il worker verifica lease e generazioni, registra IN_FLIGHT sullo slot, inizia
il tentativo e addebita il budget in **un unico commit**. Solo dopo il commit confermato
può accodare la richiesta, verificando di nuovo titolarità e scadenza dello slot. Le
letture successive dello stesso tentativo hanno ciascuna uno slot e condividono l'addebito.
L'attesa della risposta resta fuori dalla transazione.

Alla scadenza del drain cessano invii e pubblicazioni. Una risposta già in viaggio
conserva il proprio Retry-After anche in DRAIN_FAILED. La chiusura dello slot e
la registrazione dell'attesa condividono il commit e richiedono prenotazione,
lease e generazioni originali valide. L'interruzione tecnica del worker conserva
job, lease e addebiti per il recupero a scadenza o per il ritorno urgente.
Solo la cancellazione esplicita del job porta a CANCELLED.

La prova CI di ritorno usa `CI_DISCOVERY_DRAIN_SECONDS` per scadenza e polling
(intero positivo, default 240 secondi nella sola fixture).

Prima del commit una semplice prenotazione prova il mancato invio. Dopo il commit,
anche un arresto immediatamente prima di sendAsync lascia il tentativo consumato.
Il conteggio è prudente. Le metriche degli invii osservati non determinano il budget.
Alla perdita della lease si chiude il tentativo senza esito provato prima di autorizzare
una nuova lettura idempotente. Lo slot incerto resta soggetto alla riconciliazione V27.

La contesa pura non apre un incidente. Si conserva evidenza della scadenza in deferredSlots.
Il contatore cumulativo non diminuisce. Se resta un incidente o una scadenza reale si
conservano anche tentativi di sessione, limiti e cooldown. Dopo sola contesa senza
scadenza di dipendenza la prima lettura del nuovo episodio parte da uno. Un tentativo reale
scaduto senza esito resta a carico del budget. L'astensione locale è un passo di instradamento
e non consuma il giro nazionale. Il giro prosegue attraverso i checkpoint e le sole attese.

## Prova interna del worker

Per D-217 Semantic avvia la prova prima della decisione di apertura. Dopo la
[configurazione](installation/OUF_INSTALLATION_MANUAL.md), il produttore controlla ogni
due secondi prontezza, disponibilità della banca e frame locale attivo. Registra tramite
`DiscoveryJobService.request` una ricerca con lingue `["it","en"]`, senza contesto,
solo su `ONTOPIA_MIRROR`. Solo il normale `DiscoveryWorker` la esegue. A worker spento
la richiesta resta pendente. La prova riguarda lo snapshot locale e non attesta la rete.
Anche in modalità mista la richiesta riservata ammette esclusivamente il mirror.
La verifica richiede un tentativo locale riuscito nella generazione del worker,
un candidato con contenuto verificato e un audit che indichi solo la copia locale.
Tentativi o candidati esterni e traffico di rete associati allo stesso `request_id`
invalidano la prova. Le altre richieste restano indipendenti.

**Contratto `ouf.discovery-selfcheck.v1` per il lettore 773.** Nella banca di destinazione
leggere il frame attivo e verificare la corrispondenza di `generation` e
`configuration_digest` con `provider_policy.frameGeneration` e `frameDigest`.
Calcolare `digest` come SHA-256 esadecimale minuscolo dei byte UTF-8 dell'array JSON
compatto `[generation,configuration_digest,manifestSha256,kind,intent,iri]`. Il primo
elemento è numerico, gli altri sono stringhe senza escape ASCII aggiuntivi.
Il manifesto è quello verificato dal mirror. In `provider_policy.selfcheck` sono
registrati `tenant`, `digest` e `attempt` intero da 1. Verificare
`created_by_subject = 'ouf-discovery-selfcheck'` e `idempotency_key_hash` uguale allo
SHA-256 della stringa UTF-8 `selfcheck:v1:<digest>:<attempt>`, con numero decimale.
Per le nuove richieste di autocontrollo `request_fingerprint` coincide con
`provider_policy.requestFingerprint.sha256` versione 2, calcolato su
`[kind,intent,["it","en"]]`.

Vettore di confronto con generazione 7, frame di 64 lettere `a`, manifesto di 64
lettere `b`, `CLASS`, `Indirizzo`, `https://w3id.org/italia/onto/CLV/Address`.
Il digest è `2fede7334551972710263cc5cb9b3584ec32f16e87a6be445310522edc097e1f`.
Al primo tentativo la colonna della chiave vale
`4f8f195a370ff18988fd90323f62d83dfddced3e92b35e67ebf0646e021dc0de`.

L'ultimo tentativo supera la prova solo con `SUCCEEDED`, `worker_generation > 0`,
evento `DISCOVERY_COMPLETED` dello stesso soggetto e richiesta, e un candidato di
quella richiesta con provider, tipo e URI esatti, `content_bytes` non vuoto e SHA-256
uguale a `content_hash`. La scadenza per l'adozione non invalida questa evidenza
storica. Non adottare o ripulire i candidati della prova corrente. Il soggetto
riservato è escluso dalle operazioni delle persone. L'inventario privato di
drenaggio continua a comprendere tutta la coda.

In salute `WAITING` indica anche attesa della banca, del frame o di un tentativo
ancora vivo. `PASSED` richiede le evidenze sopra. `FAILING` identifica una prova
negativa o una configurazione incoerente. Correggere una deriva di vettore o tenant
con un nuovo frame. Per errore, annullamento, esaurimento o successo senza prova,
Semantic conserva la richiesta e crea il tentativo successivo dopo 5, 15, 60, 300,
poi 900 secondi con jitter deterministico fino al 20% e tetto di 900 secondi.
Ogni ricerca locale ha il normale budget finito del worker. La serie diagnostica
continua autonomamente. `RETRY_WAIT` conserva la richiesta. Un blocco transazionale
serializza lettura e inserimento, senza coprire l'attesa o la ricerca. Dopo un riavvio
o un commit incerto si rilegge la banca prima di decidere.
