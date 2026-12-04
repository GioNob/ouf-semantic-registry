# Prova SUAP del mirror OntoPiA (R-070, PR #76)

`CLV/fullAddress` passa dal quinto al primo posto per l’indirizzo della sede. `PublicContract/Procedure` è primo tra le classi e il concetto SKOS `transparency-subject/084` è primo per lo stesso intento cercato come `CONCEPT`. Codice fiscale, data di avvio e comune conservano i rispettivi primi posti. Per denominazione e catasto restano corrispondenze parziali.

## Corpus e ripetibilità

Il checkout locale al commit `696a5b505bb03ae7518e5586350ba0f5713359a8` ha data `2026-10-21T16:58:07+02:00`. L’estrazione diagnostica offline è stata rieseguita verificando 306 TTL contro i blob Git, 249 in `Ontologie/` e 57 in `VocabolariControllati/`. Il manifesto censisce due allineamenti storici POI esclusi per sintassi malformata e namespace HTTP fuori perimetro.

| Tipo | Definizioni |
|---|---:|
| `CLASS` | 777 |
| `PROPERTY` | 1.416 |
| `RELATIONSHIP` | 835 |
| `VOCABULARY` | 45 |
| `CONCEPT` | 42.427 |
| `ONTOLOGY` | 58 |
| **Totale** | **45.558** |

- `resources.json` (268.130.221 byte), SHA-256 `a839451600cc1d14a96a75ffbc4a10c9038c4f1c7868811198f85e5e6bdf88f1`.
- `manifest.json`, SHA-256 `e54b76bc7982c7da95bf93fde3307a2098d3ef18b831f56ab536e6cd3c1d2243`.
- `COV/taxCode` proviene da `Ontologie/COV/latest/COV-AP_IT.ttl`, SHA-256 `49b843500a7201198ea32b428d8e7f301d27db675b52030091593f687d65eee4`. Il provider registra il commit del checkout, il percorso, gli hash e l’RDF.

## Primi cinque prima e dopo

Entrambe le versioni del provider Java hanno interrogato la stessa coppia di file appena rigenerata, con il pin indicato sopra. La colonna «Prima» usa il provider di `4b22742`. Il punteggio è ricalibrato fra le versioni, quindi il confronto usa la posizione. La ricerca `CONCEPT` è una prova aggiuntiva rispetto ai sette intenti originali.

### indirizzo della sede dell’attività commerciale · `PROPERTY`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [HER/hasOperationalSpinoffAddress](https://w3id.org/italia/onto/HER/hasOperationalSpinoffAddress) · 0.240 | [CLV/fullAddress](https://w3id.org/italia/onto/CLV/fullAddress) · 0.142 |
| 2 | [ACO/residenceInAddress](https://w3id.org/italia/onto/ACO/residenceInAddress) · 0.200 | [SM/emailAddress](https://w3id.org/italia/onto/SM/emailAddress) · 0.137 |
| 3 | [CLV/addressComplianceStatusValue](https://w3id.org/italia/onto/CLV/addressComplianceStatusValue) · 0.200 | [CLV/nextAddress](https://w3id.org/italia/onto/CLV/nextAddress) · 0.132 |
| 4 | [CLV/addressInsertionDate](https://w3id.org/italia/onto/CLV/addressInsertionDate) · 0.200 | [CLV/prevAddress](https://w3id.org/italia/onto/CLV/prevAddress) · 0.132 |
| 5 | [CLV/fullAddress](https://w3id.org/italia/onto/CLV/fullAddress) · 0.200 | [School/haSede](https://w3id.org/italia/onto/School/haSede) · 0.125 |

### codice fiscale dell’impresa · `PROPERTY`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [COV/taxCode](https://w3id.org/italia/onto/COV/taxCode) · 0.550 | [COV/taxCode](https://w3id.org/italia/onto/COV/taxCode) · 0.402 |
| 2 | [COV/taxCodeEInvoiceService](https://w3id.org/italia/onto/COV/taxCodeEInvoiceService) · 0.500 | [CPV/taxCode](https://w3id.org/italia/onto/CPV/taxCode) · 0.397 |
| 3 | [COV/taxCodeValidationDate](https://w3id.org/italia/onto/COV/taxCodeValidationDate) · 0.500 | [COV/taxCodeEInvoiceService](https://w3id.org/italia/onto/COV/taxCodeEInvoiceService) · 0.356 |
| 4 | [CPV/taxCode](https://w3id.org/italia/onto/CPV/taxCode) · 0.500 | [COV/taxCodeValidationDate](https://w3id.org/italia/onto/COV/taxCodeValidationDate) · 0.307 |
| 5 | [CPV/codiceFiscale](https://w3id.org/italia/onto/CPV/codiceFiscale) · 0.400 | [COV/IPAcode](https://w3id.org/italia/onto/COV/IPAcode) · 0.193 |

### data di inizio attività · `PROPERTY`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [COV/startingActivityDate](https://w3id.org/italia/onto/COV/startingActivityDate) · 0.750 | [COV/startingActivityDate](https://w3id.org/italia/onto/COV/startingActivityDate) · 0.541 |
| 2 | [HER/hasStartingDate](https://w3id.org/italia/onto/HER/hasStartingDate) · 0.500 | [TI/startTime](https://w3id.org/italia/onto/TI/startTime) · 0.382 |
| 3 | [HER/hasStudyFirstPostedDate](https://w3id.org/italia/onto/HER/hasStudyFirstPostedDate) · 0.500 | [HER/startingDate](https://w3id.org/italia/onto/HER/startingDate) · 0.376 |
| 4 | [HER/startingDate](https://w3id.org/italia/onto/HER/startingDate) · 0.500 | [HER/studyFirstPostedDate](https://w3id.org/italia/onto/HER/studyFirstPostedDate) · 0.358 |
| 5 | [HER/startingDateType](https://w3id.org/italia/onto/HER/startingDateType) · 0.500 | [PublicContract/actualStartDate](https://w3id.org/italia/onto/PublicContract/actualStartDate) · 0.349 |

### tipo di procedimento amministrativo · `CLASS`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [ACO/AdministrativeDeed](https://w3id.org/italia/onto/ACO/AdministrativeDeed) · 0.250 | [PublicContract/Procedure](https://w3id.org/italia/onto/PublicContract/Procedure) · 0.223 |
| 2 | [ADMS/OntologyType](https://w3id.org/italia/onto/ADMS/OntologyType) · 0.250 | [PublicContract/ProcedureChangeEvent](https://w3id.org/italia/onto/PublicContract/ProcedureChangeEvent) · 0.198 |
| 3 | [AtlasOfPaths/ServiceType](https://w3id.org/italia/onto/AtlasOfPaths/ServiceType) · 0.250 | [MU/MeasureType](https://w3id.org/italia/onto/MU/MeasureType) · 0.173 |
| 4 | [CLV/AdminUnitComponent](https://w3id.org/italia/onto/CLV/AdminUnitComponent) · 0.250 | [Route/RouteType](https://w3id.org/italia/onto/Route/RouteType) · 0.173 |
| 5 | [CLV/GeometryType](https://w3id.org/italia/onto/CLV/GeometryType) · 0.250 | [SM/EmailType](https://w3id.org/italia/onto/SM/EmailType) · 0.173 |

### comune · `CLASS`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [CLV/City](https://w3id.org/italia/onto/CLV/City) · 1.000 | [CLV/City](https://w3id.org/italia/onto/CLV/City) · 0.979 |
| 2 | [PublicContract/CPV](https://w3id.org/italia/onto/PublicContract/CPV) · 0.500 | [PublicContract/CPV](https://w3id.org/italia/onto/PublicContract/CPV) · 0.375 |
| 3 | [ACO/BirthCertificate](https://w3id.org/italia/onto/ACO/BirthCertificate) · 0.100 | [ACO/BirthCertificate](https://w3id.org/italia/onto/ACO/BirthCertificate) · 0.075 |
| 4 | [ACO/CertificateOfFamilyStatus](https://w3id.org/italia/onto/ACO/CertificateOfFamilyStatus) · 0.100 | [ACO/CertificateOfFamilyStatus](https://w3id.org/italia/onto/ACO/CertificateOfFamilyStatus) · 0.075 |
| 5 | [ACO/CitizenshipCertificate](https://w3id.org/italia/onto/ACO/CitizenshipCertificate) · 0.100 | [ACO/CitizenshipCertificate](https://w3id.org/italia/onto/ACO/CitizenshipCertificate) · 0.075 |

### denominazione dell’esercizio · `PROPERTY`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [CLV/hasDUG](https://w3id.org/italia/onto/CLV/hasDUG) · 0.333 | [RPO/citizenshipDenomination](https://w3id.org/italia/onto/RPO/citizenshipDenomination) · 0.277 |
| 2 | [CLV/isSpecificUrbanDesignationOfMunicipality](https://w3id.org/italia/onto/CLV/isSpecificUrbanDesignationOfMunicipality) · 0.333 | [RPO/cohabitanceDenomination](https://w3id.org/italia/onto/RPO/cohabitanceDenomination) · 0.277 |
| 3 | [CLV/officialStreetName](https://w3id.org/italia/onto/CLV/officialStreetName) · 0.333 | [COV/legalStatusDesc](https://w3id.org/italia/onto/COV/legalStatusDesc) · 0.271 |
| 4 | [CLV/toponymQualifier](https://w3id.org/italia/onto/CLV/toponymQualifier) · 0.333 | [RPO/maritalStatusDenomination](https://w3id.org/italia/onto/RPO/maritalStatusDenomination) · 0.271 |
| 5 | [COV/legalStatusDesc](https://w3id.org/italia/onto/COV/legalStatusDesc) · 0.333 | [TI/legalStatusDesc](https://w3id.org/italia/onto/TI/legalStatusDesc) · 0.271 |

### dati catastali foglio particella · `PROPERTY`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [COV/hasBalanceSheet](https://w3id.org/italia/onto/COV/hasBalanceSheet) · 0.200 | [COV/hasBalanceSheet](https://w3id.org/italia/onto/COV/hasBalanceSheet) · 0.123 |
| 2 | [CPV/isFamilySheetHolderOf](https://w3id.org/italia/onto/CPV/isFamilySheetHolderOf) · 0.200 | [CPV/isFamilySheetHolderOf](https://w3id.org/italia/onto/CPV/isFamilySheetHolderOf) · 0.119 |
| 3 | [HER/DMCAvailable](https://w3id.org/italia/onto/HER/DMCAvailable) · 0.200 | [HER/DMCAvailable](https://w3id.org/italia/onto/HER/DMCAvailable) · 0.070 |
| 4 | [NDC/hasDataService](https://w3id.org/italia/onto/NDC/hasDataService) · 0.200 | [NDC/hasDataService](https://w3id.org/italia/onto/NDC/hasDataService) · 0.070 |
| 5 | [CLV/situatedWithin](https://w3id.org/italia/onto/CLV/situatedWithin) · 0.040 | [CLV/situatedWithin](https://w3id.org/italia/onto/CLV/situatedWithin) · 0.014 |

### tipo di procedimento amministrativo · `CONCEPT`

| Pos. | Prima | Dopo |
|---:|---|---|
| 1 | [CV/classifications-for-trasparency/transparency-obligation/080101](https://w3id.org/italia/controlled-vocabulary/classifications-for-trasparency/transparency-obligation/080101) · 0.500 | [CV/classifications-for-trasparency/transparency-subject/084](https://w3id.org/italia/controlled-vocabulary/classifications-for-trasparency/transparency-subject/084) · 0.344 |
| 2 | [CV/classifications-for-trasparency/transparency-subject/084](https://w3id.org/italia/controlled-vocabulary/classifications-for-trasparency/transparency-subject/084) · 0.500 | [CV/classifications-for-trasparency/transparency-obligation/080101](https://w3id.org/italia/controlled-vocabulary/classifications-for-trasparency/transparency-obligation/080101) · 0.306 |
| 3 | [CV/classifications-for-culture/subject-disciplines/023-010](https://w3id.org/italia/controlled-vocabulary/classifications-for-culture/subject-disciplines/023-010) · 0.300 | [CV/classifications-for-culture/subject-disciplines/023-010](https://w3id.org/italia/controlled-vocabulary/classifications-for-culture/subject-disciplines/023-010) · 0.183 |
| 4 | [CV/classifications-for-documents/municipal-notice-board/A](https://w3id.org/italia/controlled-vocabulary/classifications-for-documents/municipal-notice-board/A) · 0.250 | [CV/classifications-for-transparency/transparency-titulus/08](https://w3id.org/italia/controlled-vocabulary/classifications-for-transparency/transparency-titulus/08) · 0.164 |
| 5 | [CV/classifications-for-organizations/S13/105](https://w3id.org/italia/controlled-vocabulary/classifications-for-organizations/S13/105) · 0.250 | [CV/classifications-for-transparency/transparency-titulus/0801](https://w3id.org/italia/controlled-vocabulary/classifications-for-transparency/transparency-titulus/0801) · 0.164 |

Il TTL `VocabolariControllati/classifications-for-transparency/transparency-subject/transparency-subject.ttl` dichiara `084` come `skos:Concept`, con etichetta preferita «Procedimento» e alternativa «Procedimento amministrativo». Tra le classi, `PublicContract/Procedure` ha etichetta italiana «Gara» e riguarda gli appalti. La ricerca per `CONCEPT` trova la voce di trasparenza pertinente mantenendo il filtro per tipo. [Concetto 084](https://w3id.org/italia/controlled-vocabulary/classifications-for-trasparency/transparency-subject/084)

## Verifiche e limiti

- Compilazione isolata dei componenti OntoPiA con ECJ per Java 21 e Temurin 21.0.9. La CLI ha usato Jackson e SLF4J locali e sostituti minimi per Spring e l’eccezione del client Gateway. Il costruttore è stato compilato anche con dichiarazioni sostitutive delle API Jena. L’estrazione Turtle con Jena resta da verificare nella build del modulo.
- La prova isolata del costruttore ha verificato la scrittura dello snapshot, il rifiuto della lettura senza pin e il rifiuto della coppia manifesto e artefatto alterata insieme. Il provider ha prodotto la URN del checkout nelle query SUAP e ha applicato un prefisso HTTPS esplicito in una prova dedicata.
- Verificati 153 checksum sorgente nella rappresentazione del checkout CI, continuità delle migrazioni, registro PET e i due test Node della configurazione Maven. L’albero vendorizzato dell’SDK coincide con il pin di `pinned-sdk-consumer`. Controllata la sintassi dello script di `live-pairwise` e il consumo dei campi discovery nel suo flusso. Il pin del Gateway valida gli input e inoltra la risposta dell’owner. I tre manifest dei tool discovery dichiarano schemi di input e il contratto discovery documenta `sourceProviderIds` come campo opzionale.
- `mvn -o -B -ntp verify` si ferma perché Maven è assente. Anche `javac` è assente e Docker rifiuta l’accesso alla pipe. Restano aperti la suite Spring/PostgreSQL 17, i test del consumer SDK e il pairwise live. La suite contiene la prova del fallback durante un `Retry-After` di quattro ore, del riavvio del worker durante la pausa, della ripresa e del blocco su 403.
- I comandi per ripetere la ricerca sullo snapshot del costruttore Java sono nella guida del mirror. [Guida operativa](../docs/ONTOPIA_MIRROR.md)
