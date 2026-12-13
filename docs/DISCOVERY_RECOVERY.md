# Ripresa della discovery dopo un cambio di sorgenti

Il worker usa le tabelle V12–V28. Il job è identificato da request_id e worker_generation,
la dipendenza da soggetto e provider, il tentativo anche da generation. Il tempo è quello di PostgreSQL.
L'idempotenza della richiesta e la selezione storica per il rollback restano indipendenti dalla ripresa.

## Ordine e proprietà

1. Il worker blocca una sola discovery_request (FOR UPDATE SKIP LOCKED nella scelta del job).
   Il filtro di contesa considera solo esecuzioni vive. I proprietari in pausa e le lease scadute
   possono sempre entrare nella riconciliazione, anche a mirror spento.
2. Per modificare prenotazioni prende pg_advisory_xact_lock sul soggetto, poi verifica proprietario,
   dipendenza e tentativo aperto. Le transizioni su più provider dello stesso soggetto sono così
   serializzate. Una collisione dell'hash può solo serializzare due transazioni brevi.
   Nessuna transazione prende un secondo job o un secondo lock di soggetto.
3. Per un nuovo passo si controlla l'intero insieme residuo, in ordine di provider_id.
   Si apre un solo tentativo. Il mirror con ripiego costituisce una fase indipendente.
   Alla fine del passo si chiude la dipendenza e si libera il proprietario prima del passo seguente.
   Se l'ammissione è negata si rilasciano **tutte** le proprie prenotazioni prima del commit,
   comprese quelle storiche. Quindi un job che aspetta un'altra sorgente non ne trattiene alcuna.
   Un proprietario in backoff o in attesa di slot aspetta solo il tempo o la capacità fisica.
4. V27 verifica job e dipendenza prima della capacità e dello slot. Dispatch e chiusura
   usano la stessa coppia di generazioni. La manutenzione degli slot parte dalla capacità e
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

### Prenotazioni storiche già chiuse

Prima di applicare la scadenza V28, sia in manutenzione sia in ammissione, il worker
verifica sotto lock la dipendenza ACTIVE senza esecutore. Il predecessore addebitava
anche i provider mai raggiunti e chiudeva i loro tentativi con DEFERRED senza codice.
Solo se tutte le generazioni addebitate nella sessione sono consecutive e provano
questa chiusura, senza incidente né cooldown, la dipendenza passa a RETRY_WAIT
senza scadenza. La cronologia, il profilo e cumulative_attempts restano invariati.
La prima lettura effettiva parte da un tentativo, anche se la vecchia prenotazione
aveva raggiunto il limite. Con prove incomplete, letture precedenti nella sessione,
incidente o cooldown restano in vigore il budget e la normale scadenza V28.

### Regola write-ahead

L'invio esterno e il commit PostgreSQL sono operazioni distinte. Prima di chiamare il
trasporto il worker verifica lease e generazioni, registra IN_FLIGHT sullo slot, inizia
il tentativo e addebita il budget in **un unico commit**. Solo dopo il commit confermato
può accodare la richiesta, verificando di nuovo titolarità e scadenza dello slot. Le
letture successive dello stesso tentativo hanno ciascuna uno slot e condividono l'addebito.
L'attesa della risposta resta fuori dalla transazione.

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

## Cambio di configurazione

Il primo claim fissa l'ordine e l'insieme delle sorgenti in remainingProviders, con
completedSteps inizialmente vuoto e stepDigest, nella transazione di pianificazione
prima della prima lettura. Vale anche se l'ammissione viene rinviata. La sola creazione
del job non fissa il piano. I job storici senza piano lo costruiscono alla prima ripresa
tenendo conto della cronologia e dei checkpoint esistenti.

Ogni passo confermato riduce il piano residuo. Una nuova sorgente abilitata vale solo
per i piani futuri. Un passo già salvato resta acquisito anche se la sorgente viene
disabilitata. Se una sorgente residua non è più selezionata, il worker ne registra la
chiusura in closedProviders con il motivo del blocco, la rimuove dal piano residuo
persistito, chiude i tentativi verificati,
rilascia il proprietario e blocca il job senza pubblicare un insieme incompleto.

Quando il piano prevede il mirror con ripiego nazionale, un risultato locale definitivo
esclude solo Schema.gov. Tutte le altre sorgenti pianificate restano obbligatorie e il
risultato del mirror entra nel checkpoint se restano altri passi. Ogni risultato locale
definitivo intermedio salva checkpointIdentity nel proprio elemento di completedSteps,
coperto da stepDigest anche dopo i passi successivi. Prima di riprendere, se il mirror
è abilitato, un'identità diversa o assente nel passo storico porta a FAILED/BLOCKED
con ONTOPIA_INDEX_CHANGED senza altre letture né pubblicazione. A mirror disabilitato
il passo confermato resta valido. La pubblicazione richiede
un piano residuo vuoto. La cronologia precedente senza checkpoint richiede la rilettura. L'astensione del
mirror conserva diagnostica e identità in mirrorResidual e richiede Schema.gov. Se il mirror
rimane abilitato la sua identità deve coincidere. Una ripresa nazionale non riparte dal mirror.

I campi completedSteps, remainingProviders e roundStarted di provider_policy conservano risultati,
sorgenti residue e addebito del giro. Il worker calcola stepDigest con SHA-256 sulla
rappresentazione JSONB di risultati e sorgenti residue e lo verifica al claim. Una discordanza
blocca il job. Questi dati restano privati fino alla pubblicazione, che rimuove il payload
temporaneo. Solo un checkpoint confermato evita di ripetere una lettura. Dopo un
crash prima del commit del risultato è possibile ripetere la lettura idempotente entro
il budget residuo. Il fence e l'evento univoco
impediscono la doppia pubblicazione. Il protocollo richiede worker aggiornati per la ripresa,
perché le funzioni di claim e scadenza globali dei client storici non distinguono RESERVED.
