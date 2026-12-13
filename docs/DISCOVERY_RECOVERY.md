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

La manutenzione prima del claim riconcilia un job scaduto o cancellato per ciclo senza
attendere next_attempt_at. I limiti temporali comprendono il fermo. Il worker non
riattiva un job terminale. Le decisioni HUMAN sulla dipendenza restano di competenza V28.

## Tentativo

| Stato | Transizione e transazione | Effetto |
|---|---|---|
| Assente | Ammissione sotto i lock del job e del soggetto | ACTIVE con busy_until e tentativo aperto RESERVED, senza addebito |
| RESERVED | Inizio lettura locale, primo dispatch nazionale accettato o esito dell'adapter senza dispatch | Tentativo iniziato, code nullo. Si addebita una volta la dipendenza e una volta il giro del job |
| RESERVED o iniziato | Timeout di uno slot | busy_until nullo. Resta RESERVED prima del primo invio, altrimenti PARKED. Nessun nuovo addebito |
| In attesa di slot | Riammissione verificata | Stesso token, nuova generazione worker e nuova lease. RESERVED resta tale, PARKED passa a RESUMING |
| RESUMING | Primo invio accettato o esito dell'adapter | Di nuovo iniziato con code nullo, senza un secondo addebito |
| RESUMING | Fermo prima di un nuovo invio | Riammissione dello stesso tentativo entro i limiti originari |
| RESERVED o parcheggiato | Rinuncia, scadenza, cancellazione o ammissione negata | DEFERRED con causa e rilascio. Nessun successo sintetico |
| Iniziato con lease scaduta | Riconciliazione al claim o in manutenzione | LEASE_EXPIRED, risultato non provato. Un'altra lettura richiede budget residuo |
| Iniziato | Esito del provider sotto fence | SUCCESS, TRANSIENT, BLOCKED o CANCELLED tramite finish_owner_dependency |

RESERVED e RESUMING sono valori di discovery_attempt.code con outcome nullo.
PARKED e STARTED hanno code nullo e si distinguono per busy_until rispettivamente nullo
o valorizzato. Una cancellazione prima della lettura chiude la prenotazione con DEFERRED. La decisione usa questi campi anche se il vecchio last_error_code
indica ancora uno slot occupato. Un token incoerente blocca il job senza modificare il tentativo.
Solo le dipendenze senza esecutore possono passare alla manutenzione per esaurimento.
La contesa pura non apre un incidente. Si conserva evidenza della scadenza in deferredSlots.
Il contatore cumulativo non diminuisce. Se resta un incidente o una scadenza reale si
conservano anche tentativi di sessione, limiti e cooldown. Dopo sola contesa senza
scadenza di dipendenza la prima lettura del nuovo episodio parte da uno. Un tentativo reale
scaduto senza esito resta a carico del budget. L'astensione locale è un passo di instradamento
e non consuma il giro nazionale. Il giro prosegue attraverso i checkpoint e le sole attese.

## Cambio di configurazione

Il claim legge la configurazione attiva. Un passo già salvato resta acquisito anche se la
sorgente viene disabilitata. Per ogni sorgente ancora necessaria e non più selezionata il worker
chiude il tentativo verificato, rilascia il proprietario e blocca il job senza pubblicare un insieme
incompleto. La cronologia precedente senza checkpoint richiede la rilettura. L'astensione del
mirror conserva diagnostica e identità in mirrorResidual e richiede Schema.gov. Se il mirror
rimane abilitato la sua identità deve coincidere. Una ripresa nazionale non riparte dal mirror.

I campi completedSteps, remainingProviders e roundStarted di provider_policy conservano risultati,
sorgenti residue e addebito del giro. Il worker calcola stepDigest con SHA-256 sulla
rappresentazione JSONB di risultati e sorgenti residue e lo verifica al claim. Una discordanza
blocca il job. Questi dati restano privati fino alla pubblicazione, che rimuove il payload
temporaneo. Solo un checkpoint confermato evita di ripetere una lettura. Dopo un
crash prima del commit è possibile ripetere la lettura idempotente. Il fence e l'evento univoco
impediscono la doppia pubblicazione. Il protocollo richiede worker aggiornati per la ripresa,
perché le funzioni di claim e scadenza globali dei client storici non distinguono RESERVED.
