# Prova SUAP del mirror OntoPiA (R-070)

Il provider Java `ONTOPIA_MIRROR` ha restituito cinque candidati per ognuno dei sette intenti. `COV/taxCode`, `COV/startingActivityDate` e `CLV/City` sono al primo posto per codice fiscale, data di avvio e comune. Per sede commerciale, procedimento, denominazione e catasto la ricerca ha restituito corrispondenze parziali, da esaminare prima di un mapping.

## Corpus e ripetibilità

Checkout ufficiale al commit `696a5b505bb03ae7518e5586350ba0f5713359a8`, datato `2026-10-21T16:58:07+02:00`. Sono stati verificati contro il commit 306 TTL, di cui 249 in `Ontologie/` e 57 in `VocabolariControllati/`. Le due copie storiche dell’allineamento POI v0.1 e v0.2 contengono un separatore mancante e due prefissi senza dichiarazione. Il loro vecchio namespace HTTP è fuori dal perimetro di discovery. Il manifesto censisce entrambi gli hash e la motivazione dell’esclusione. [Sorgente OntoPiA](https://github.com/italia/daf-ontologie-vocabolari-controllati/tree/696a5b505bb03ae7518e5586350ba0f5713359a8)

Lo snapshot di qualifica contiene **45.558** definizioni per coppia URI e tipo. Due estrazioni diagnostiche hanno prodotto gli stessi hash per entrambi i file.

Il blocco RDF più grande misura 44.409 byte, entro il limite di 8 MiB del parser del registro. In 15 record il campo di appartenenza è nullo perché il file sorgente non offre una dichiarazione o un’inferenza locale verificabile. URI, RDF, file e hash restano disponibili per questi record.

| Tipo | Definizioni |
|---|---:|
| `CLASS` | 777 |
| `PROPERTY` | 1.416 |
| `RELATIONSHIP` | 835 |
| `VOCABULARY` | 45 |
| `CONCEPT` | 42.427 |
| `ONTOLOGY` | 58 |

- SHA-256 di `resources.json` (268.130.221 byte) `a839451600cc1d14a96a75ffbc4a10c9038c4f1c7868811198f85e5e6bdf88f1`.
- SHA-256 di `manifest.json` `e54b76bc7982c7da95bf93fde3307a2098d3ef18b831f56ab536e6cd3c1d2243`.
- Il candidato `COV/taxCode` rimanda a `Ontologie/COV/latest/COV-AP_IT.ttl` con SHA-256 `49b843500a7201198ea32b428d8e7f301d27db675b52030091593f687d65eee4`.

## Primi cinque per intento

Il tipo indicato è quello inviato al provider. Le proprietà sono state cercate per le colonne CSV che contengono campi. Per comune e procedimento è stata cercata una classe. La colonna del punteggio mostra il valore del provider a tre decimali.

### indirizzo della sede dell’attività commerciale · `PROPERTY`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [HER/hasOperationalSpinoffAddress](https://w3id.org/italia/onto/HER/hasOperationalSpinoffAddress) | ha indirizzo operativo spinoff | 0.240 |
| 2 | [ACO/residenceInAddress](https://w3id.org/italia/onto/ACO/residenceInAddress) | residenza in indirizzo | 0.200 |
| 3 | [CLV/addressComplianceStatusValue](https://w3id.org/italia/onto/CLV/addressComplianceStatusValue) | status di conformità di indirizzo | 0.200 |
| 4 | [CLV/addressInsertionDate](https://w3id.org/italia/onto/CLV/addressInsertionDate) | data inserimento indirizzo | 0.200 |
| 5 | [CLV/fullAddress](https://w3id.org/italia/onto/CLV/fullAddress) | indirizzo completo | 0.200 |

### codice fiscale dell’impresa · `PROPERTY`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [COV/taxCode](https://w3id.org/italia/onto/COV/taxCode) | codice fiscale organizzazione | 0.550 |
| 2 | [COV/taxCodeEInvoiceService](https://w3id.org/italia/onto/COV/taxCodeEInvoiceService) | codice fiscale servizio di fatturazione elettronica | 0.500 |
| 3 | [COV/taxCodeValidationDate](https://w3id.org/italia/onto/COV/taxCodeValidationDate) | ultima validazione codice fiscale | 0.500 |
| 4 | [CPV/taxCode](https://w3id.org/italia/onto/CPV/taxCode) | codice fiscale | 0.500 |
| 5 | [CPV/codiceFiscale](https://w3id.org/italia/onto/CPV/codiceFiscale) | — | 0.400 |

### data di inizio attività · `PROPERTY`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [COV/startingActivityDate](https://w3id.org/italia/onto/COV/startingActivityDate) | data inizio attività impresa | 0.750 |
| 2 | [HER/hasStartingDate](https://w3id.org/italia/onto/HER/hasStartingDate) | ha data di inizio | 0.500 |
| 3 | [HER/hasStudyFirstPostedDate](https://w3id.org/italia/onto/HER/hasStudyFirstPostedDate) | ha data inizio studio | 0.500 |
| 4 | [HER/startingDate](https://w3id.org/italia/onto/HER/startingDate) | data inizio | 0.500 |
| 5 | [HER/startingDateType](https://w3id.org/italia/onto/HER/startingDateType) | tipo di data di inizio | 0.500 |

### tipo di procedimento amministrativo · `CLASS`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [ACO/AdministrativeDeed](https://w3id.org/italia/onto/ACO/AdministrativeDeed) | Atto amministrativo | 0.250 |
| 2 | [ADMS/OntologyType](https://w3id.org/italia/onto/ADMS/OntologyType) | Tipo di asset semantico | 0.250 |
| 3 | [AtlasOfPaths/ServiceType](https://w3id.org/italia/onto/AtlasOfPaths/ServiceType) | Tipo di servizio di supporto | 0.250 |
| 4 | [CLV/AdminUnitComponent](https://w3id.org/italia/onto/CLV/AdminUnitComponent) | Componente Unità Amministrativa | 0.250 |
| 5 | [CLV/GeometryType](https://w3id.org/italia/onto/CLV/GeometryType) | Tipo Geometria | 0.250 |

### comune · `CLASS`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [CLV/City](https://w3id.org/italia/onto/CLV/City) | Città | 1.000 |
| 2 | [PublicContract/CPV](https://w3id.org/italia/onto/PublicContract/CPV) | CPV (Vocabolario comune per gli appaltii) | 0.500 |
| 3 | [ACO/BirthCertificate](https://w3id.org/italia/onto/ACO/BirthCertificate) | Certificato anagrafico di nascita | 0.100 |
| 4 | [ACO/CertificateOfFamilyStatus](https://w3id.org/italia/onto/ACO/CertificateOfFamilyStatus) | Certificato di stato di famiglia | 0.100 |
| 5 | [ACO/CitizenshipCertificate](https://w3id.org/italia/onto/ACO/CitizenshipCertificate) | Certificato di cittadinanza | 0.100 |

### denominazione dell’esercizio · `PROPERTY`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [CLV/hasDUG](https://w3id.org/italia/onto/CLV/hasDUG) | ha denominazione urbanistica generica | 0.333 |
| 2 | [CLV/isSpecificUrbanDesignationOfMunicipality](https://w3id.org/italia/onto/CLV/isSpecificUrbanDesignationOfMunicipality) | è denominazione urbanistica specifica del comune | 0.333 |
| 3 | [CLV/officialStreetName](https://w3id.org/italia/onto/CLV/officialStreetName) | DUF (Denominazione Urbanistica uFficiale) | 0.333 |
| 4 | [CLV/toponymQualifier](https://w3id.org/italia/onto/CLV/toponymQualifier) | denominazione urbanistica generica (DUG) | 0.333 |
| 5 | [COV/legalStatusDesc](https://w3id.org/italia/onto/COV/legalStatusDesc) | denominazione forma giuridica | 0.333 |

### dati catastali foglio particella · `PROPERTY`

| Posizione | Risorsa | Etichetta | Punteggio |
|---:|---|---|---:|
| 1 | [COV/hasBalanceSheet](https://w3id.org/italia/onto/COV/hasBalanceSheet) | foglio di bilancio | 0.200 |
| 2 | [CPV/isFamilySheetHolderOf](https://w3id.org/italia/onto/CPV/isFamilySheetHolderOf) | family sheet holder of | 0.200 |
| 3 | [HER/DMCAvailable](https://w3id.org/italia/onto/HER/DMCAvailable) | comitato di monitoraggio dati disponibile | 0.200 |
| 4 | [NDC/hasDataService](https://w3id.org/italia/onto/NDC/hasDataService) | ha servizio di accesso ai dati | 0.200 |
| 5 | [CLV/situatedWithin](https://w3id.org/italia/onto/CLV/situatedWithin) | situato in | 0.040 |

I risultati per indirizzo privilegiano termini che contengono «indirizzo». Il primo riguarda gli spin-off. Per il procedimento, `ACO/AdministrativeDeed` identifica un atto amministrativo. Per la denominazione emergono soprattutto termini di toponomastica. Per il catasto, «foglio» e «dati» producono candidati di altri domini. Il campione rende visibili questi limiti della ricerca lessicale.

## Verifiche e limiti

- I 35 risultati provengono dal codice Java del provider e della CLI, compilato con ECJ e avviato su Temurin 21.0.9 con le librerie Jackson locali. L’esecuzione isolata ha usato sostituti minimi per le annotazioni Spring e l’eccezione del client Gateway.
- Lo snapshot di qualifica è stato estratto offline dal checkout reale con un estrattore diagnostico locale e letto dal provider Java. La ripetibilità, i conteggi e gli hash sopra riguardano quella coppia di file. Il costruttore Java/Jena destinato al modulo è da eseguire nella build Maven. Le istruzioni per riprodurre le query sul suo output sono nella [guida operativa](../docs/ONTOPIA_MIRROR.md).
- La prova isolata ha verificato l’unione delle parole chiave, la normalizzazione italiana, il plurale inglese, i filtri di tipo e namespace, il commit e l’hash del file nella provenienza RDF, il comportamento con provider disabilitato e il rifiuto di un pin errato e dell’artefatto alterato.
- Sono stati aggiunti test Maven per determinismo del costruttore, configurazione di default e fallback. Il test PostgreSQL simula un 503 con `Retry-After` di quattro ore, una nuova istanza del worker nel periodo di pausa e la successiva ripresa del nazionale. Copre anche il blocco su 403 e la politica `MIRROR_ONLY`. La verifica d’integrazione resta aperta.
- `mvn -o -B -ntp verify` si è fermato perché Maven è assente dal PATH. Il daemon Docker usato dal wrapper offline rifiuta l’accesso alla pipe, quindi la suite del modulo e le prove PostgreSQL restano da eseguire nel loro ambiente.
