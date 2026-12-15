# Ritorno al predecessore Semantic (D-080, D-141)

Il job `predecessor-return` di `.github/workflows/module-ci.yml` prova il ritorno **47 → Semantic #85 in esercizio** sullo stesso PostgreSQL 17 popolato. Su pull request l'archivio governato del candidato viene pubblicato solo se il job riesce. La prova vale per le due immagini riportate nel riepilogo della run.

## Identità di #85 (V32)

I pin predefiniti corrispondono al campo `candidate` di `config/semantic-d080/81.json` in Deploy.

| Riferimento | Valore |
|---|---|
| Commit sorgente revisionato | `6fe26f97a59b585d77bab32e5798b0bd2365dd6b` |
| Albero Git | `a0b94ce4ff540ede90502fefa99d3267ae889eb9` |
| Commit testato e revisione OCI | `e6d72cdcc59b2846c360d45fc62bc72865a5f338` |
| Run e tentativo | `49035049021`, tentativo `1` |
| Artefatto Actions | `16642018991` (`semantic-registry-governed-image-49035049021`) |
| SHA-256 dello ZIP | `d0fd4b2cf118efe8607f9e68ddccac41ec8afb50ea7994f1b7eb5b324f74e194` |
| Image ID testato (configurazione Docker) | `sha256:d77278efa0844a640aa017b897a827edfe3817e7dc53f23e3c5611b62c556820` |
| Image ID in esercizio (manifest OCI) | `sha256:dd208755780e4038da2fb234288ee0bce0508901a153220b428bb5b818a9ae89` |

Il job scarica lo ZIP per ID e controlla lo SHA-256 prima dell'estrazione. Se l'artefatto è scaduto, assente, inaccessibile o diverso, la prova si ferma. **Nessun ripiego automatico su #75.** La retention configurata per gli artefatti governati è di 14 giorni. Un'eventuale fonte di conservazione per #85 richiede una modifica esplicita e verificata.

`images.py` verifica il produttore, il sorgente, l'albero Git, la revisione testata, la run e il tentativo. Verifica separatamente lo SHA-256 di `image.tar.gz`, la presenza del manifest OCI in `index.json`, il digest dei suoi byte e il collegamento `config.digest` all'image ID testato. Dopo `docker load` controlla ID e label di revisione. Il candidato proviene da `container-smoke` della stessa run e deve corrispondere al checkout testato, incluso il merge di prova per le PR. Entrambe le immagini vengono avviate per ID.

Per provare una coppia diversa con `workflow_dispatch` specificare insieme `predecessor` (sorgente), `predecessor_run` e `predecessor_image_id` (ID testato). Solo la selezione esplicita della run `46394630601` usa la release D-130 di #75 con i propri pin. Per altre run il job richiede un solo artefatto governato del nome previsto, disponibile e con digest SHA-256 nei metadati Actions. Una prova con un predecessore alternativo non qualifica il ritorno a #85.

## Sequenza della prova

1. **Storico V32.** Flyway applica al DB vuoto le migrazioni del JAR di #85. Il worker scopre `MultiplePointOfInterest`. Seguono adozione, validazione, review, approvazione HUMAN tramite THS e pubblicazione. Il driver ferma #85 e conserva l'identità del DB e la storia Flyway.
2. **Candidato.** Il candidato applica tutte le migrazioni successive a V32, esercita i batch di review e pubblica il DATATYPE `Recapito`, un vocabolario, un concetto, la VALUE_MAP `CodiciServizio` con colonna sorgente e la classe OntoPiA `PointOfInterest`. Verifica schede e hash delle definizioni. Il driver conserva gli argomenti e la chiave della discovery riuscita. Una seconda discovery riceve HTTP 429 con `Retry-After` oltre l'orizzonte rappresentabile. Dopo un tentativo deve risultare `PENDING/PAUSED_EXHAUSTED`, con incidente aperto e vincolo persistente.
3. **Interruzioni riproducibili.** A poller fermo, `FrameCandidate` usa le classi del JAR candidato e i dati di ammissione della richiesta riuscita in due ambiti sintetici indipendenti. Simula l'interruzione prima dell'invio (`RESERVED`, zero addebiti) e alla ripresa dopo un timeout di slot (`RESUMING`, un addebito). Il driver verifica codici, generazioni, lease e contatori prima dello svuotamento.
4. **[Svuotamento D-141](DISCOVERY_RECOVERY.md).** Il driver avvia `begin_discovery_drain` per la generazione 0 e verifica il rifiuto di un'attivazione prematura. Il candidato riavviato accetta il replay e respinge un nuovo ingresso. Il limite della fixture è 240 secondi per consentire la scadenza naturale delle lease di 120 secondi e il completamento del lavoro. Il worker chiude la prenotazione abbandonata con `DEFERRED` e completa entrambi i job con un solo addebito ciascuno. Per il 429 si richiedono `FAILED/PAUSED_EXHAUSTED` e prova terminale associata allo stesso incidente, con budget, contatore ed errore conservati.
5. **Ritorno a #85 sullo schema aggiornato.** Il driver verifica `DRAINED` e quiete sulla stessa generazione prima e dopo l'arresto del candidato. L'attivazione atomica di `LEGACY` ripete il controllo e porta la generazione a 1. Prima del riavvio di #85 e dopo le prove HTTP, `claim_discovery_owner_job` e `claim_discovery_job` devono restituire zero righe. Le sonde SQL eseguono rollback. Il confronto integrale delle quattro richieste del frame 0 deve escludere modifiche da parte di #85.
6. **Letture, scritture e retry v1.** Lo stesso container di #85 rilegge le pubblicazioni e i batch. Con le chiavi del candidato ritrova sia la discovery riuscita sia quella esaurita. A intento diverso con la stessa chiave deve rispondere HTTP 409. Per il 429 verifica pagina vuota, nessuna azione o polling, `nextAttemptAt: null`, stesso budget e incidente aperto con `retry_not_before` infinito. Il valore SQL di compatibilità resta finito e pari alla scadenza. Il predecessore ripete l'adozione del candidato, scopre `POIState` con una nuova richiesta e ne ripete adozione e review. Restano la stessa revisione e challenge, tre ricevute di adozione, dieci challenge, la mappa attiva con colonna sorgente e il termine locale di `POIState` nell'indice V23.

Il driver verifica anche l'outbox vuota a flag spenti e conserva una notifica sospesa. `RowModelCandidate` valida i vettori, salva due volte la prova sintetica V31 con una sola ricevuta, cifra e riprende una pagina V32, la drena e lascia un ambito separato `BLOCKED`. Dopo il ritorno confronta notifica, prova e checkpoint bloccato ed esclude pagine residue e checkpoint attivi. La prova non certifica traffico mTLS o pubblicazione v2.

## Readiness, isolamento ed evidenza

L'esecutore usa Flyway e JDBC di ciascuna immagine. Confronta i file SQL dell'immagine con i sorgenti. Verifica la continuità da V1 fino all'ultima migrazione dell'inventario e controlla per ciascuna nome, presenza del checksum ed esito. Durante gli avvii applicativi `SPRING_FLYWAY_ENABLED=false`. Ogni fase richiede HTTP 200 e `status=UP` da `/actuator/health/readiness` e `/actuator/health/cutover` (gruppo `livenessState,readinessState,db`). Un errore al ritorno blocca le operazioni successive. Registrare fase, versioni e stato osservato per la review.

Dopo il recupero degli archivi e delle immagini di supporto, i processi condividono solo il loopback di un namespace Docker con rete `none`. La fixture usa dati OntoPiA versionati, ricevute HMAC, issuer TLS, grant temporanei e un reviewer HUMAN distinto. Sono esclusi VPS, IAM e provider operativi. Nessuna migrazione inversa, ripristino di snapshot o rinnovo del budget. In caso di discordanza mantenere chiuso l'ambito interessato.

Per ripetere la fase isolata servono lo ZIP già verificato ed estratto in `target/predecessor`, il candidato in `target/governed-image`, JDK 21 e le immagini di supporto locali. Impostare `PREDECESSOR_COMMIT`, `PREDECESSOR_RUN`, `PREDECESSOR_IMAGE_ID` e `PREDECESSOR_DEPLOYED_IMAGE_ID` secondo la tabella, oltre a `JAVA_HOME_21_X64`, `GITHUB_REPOSITORY`, `GITHUB_SHA`, `GITHUB_RUN_ID`, `GITHUB_RUN_ATTEMPT` e `GITHUB_STEP_SUMMARY` per il checkout e l'archivio verificati.

```bash
RETURN_OFFLINE=true bash scripts/predecessor-return/run.sh
```

La qualificazione richiede la run CI verde sulla coppia esatta. Conservare il riepilogo con ZIP, identità delle immagini, PostgreSQL, migrazioni, svuotamento e risultati dei claim, insieme agli ID delle revisioni pubblicate nel log. Il cablaggio del controllo di rilascio R3 e l'autorità sul sito restano di competenza di Deploy.
