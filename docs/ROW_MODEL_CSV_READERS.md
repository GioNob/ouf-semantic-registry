# Lettori CSV di ouf.row-model.v2

La convenzione 64 si applica ai valori del lotto. Il confronto usa
`ConfiguredValueTransform` e `LotCells.readValue` di Ingestion,
`LotValues.lotScalar` e `LotGraph.parts` di UDP e `RowModelValues` di Semantic.
Le condizioni di gruppo selezionano le righe sul CSV originale. Per le righe
incluse una cella nulla o vuota dopo il trim Unicode è assente.

| Lettore | Limiti e risultato | Semantic, Ingestion e UDP |
|---|---|---|
| `IDENTITY` | Testo invariato, trim Unicode nelle chiavi. Nessun limite specifico del lettore. | Uguali |
| `TEXT_NFC_TRIM_V1` | NFC e trim Unicode. U+200B si conserva. | Uguali |
| `INTEGER_V1` | Segno facoltativo e cifre ASCII, intero canonico senza limite di 38 cifre. | Uguali |
| `INTEGER_GROUP_DOT_V1` | Come sopra, da 1 a 3 cifre iniziali e zero o più terne precedute da un punto. | Uguali |
| `DECIMAL_DOT_V1` | Punto decimale, al massimo 256 caratteri dopo trim, precisione 38 e scala 18. | Uguali |
| `DECIMAL_COMMA_V1` | Virgola decimale, al massimo 256 caratteri dopo trim, precisione 38 e scala 18. | Uguali |
| `DECIMAL_GROUP_DOT_COMMA_V1` | Terne con punto, virgola decimale. Precisione 38 e scala 18 nel lotto, anche oltre 256 caratteri. | Uguali |
| `DECIMAL_GROUP_COMMA_DOT_V1` | Terne con virgola, punto decimale. Precisione 38 e scala 18 nel lotto, anche oltre 256 caratteri. | Uguali |
| `BOOLEAN_IT_V1` | Minuscole con `Locale.ROOT`. Veri `sì si s vero v true 1`, falsi `no n falso f false 0`. | Uguali |
| `DATE_ISO_V1` | `uuuu-MM-dd`, 10 caratteri, calendario valido, anni 0001–9999. | Uguali |
| `DATE_DMY_V1` | `dd/MM/uuuu`, 10 caratteri, calendario valido, anni 0001–9999. | Uguali |
| `DATE_DMY_DASH_V1` | `dd-MM-uuuu`, 10 caratteri, calendario valido, anni 0000–9999. | Uguali |
| `DATETIME_ISO_OFFSET_V1` | `uuuu-MM-ddTHH:mm`, secondi facoltativi, frazione solo dopo i secondi con 1–9 cifre. Obbligatorio `Z` o scarto `±HH:mm` fino a 18 ore. Risultato UTC. | Uguali |
| `DATETIME_LOCAL_ROME_V1` | `uuuu-MM-dd`, spazio o `T`, `HH:mm` con secondi facoltativi. Un solo scarto valido in Europe/Rome. Risultato UTC. | Uguali |
| `VALUE_MAP_V1` | Codice dopo trim, corrispondenza esatta nella mappa pubblicata. Un codice sconosciuto è invalido. | Stesso concetto o mancata corrispondenza |
| `VALUE_MAP_V2` | Stessa ricerca. Copertura richiesta alla proposta. Nel lotto un nuovo codice resta grezzo con `UNRESOLVED_CODE` e `KEEP_RAW`. | Stessa ricerca, controlli distinti per fase |
| `GEOJSON_V1` | Presente nello schema, escluso dalle foglie eseguibili del lotto. | Rifiutato dai tre moduli |
| `WKT_V1` | [Geometria 2D](ROW_MODEL_GEOMETRY.md) con CRS e assi dichiarati. | Semantic verifica il piano e le righe. Ingestion e UDP devono applicare lo stesso profilo. |

I decimali ammettono il segno e richiedono cifre ASCII prima del separatore
e, se presente, dopo. Dopo `stripTrailingZeros()` si controllano
`precision + max(0, -scale) <= 38` e `scale <= 18`. Per i formati raggruppati
Ingestion applica questi due controlli in `LotCells.decimal` e UDP in
`lotScalar`. Gli ingressi dei costruttori usano il proprio lettore.

## Righe ferme

Una riga sbagliata non fa bocciare il modello: resta ferma e le altre si
controllano. È ferma una riga senza gruppo, con la chiave vuota o ripetuta, con
la chiave di un nodo collegato vuota o incompleta (se il nodo non è facoltativo
e assente), oppure con tutte le celle vuote, anche se il gruppo residuo la
escluderebbe. Quali righe entrano lo decide Onboarding: Semantic controlla
almeno tutte quelle che possono entrare, quindi anche i valori delle righe con
la chiave ripetuta. Se nessuna riga è utilizzabile resta l'errore.

- L'unicità di un nodo collegato conta solo la prima riga di ogni chiave
  ripetuta.
- `KEY_NOT_MINIMAL` si giudica solo se nessuna riga è ferma.
- `LIST_MISSING` guarda solo le righe non ferme.

## Chiavi e riferimenti

Due chiavi si confrontano dopo la lettura del tipo, come in UDP: «7» e «07»
letti come numeri sono la stessa chiave, letti come testo no. Con `VALUE_MAP`
si confronta il codice dopo il trim. Due righe con la stessa chiave sono ferme.
I lettori di riferimento e chiave devono coincidere posizione per posizione.
Un riferimento a una chiave ripetuta non è un errore. Zero destinatari dà
`RECORD_REFERENCE_UNRESOLVED` quando le destinazioni mancanti distinte, su tutto
il file, sono più delle righe ferme: ogni riga ferma ne spiega al massimo una.
Una conversione fallita riporta colonna
e righe a partire da 1, senza riportare il contenuto delle celle.

Un modello da correggere riceve 400 con il codice del motivo, vedi [Rifiuti](CODELIST_V2.md#rifiuti).

## Verifica locale

`RowModelReaderTest` controlla il censimento rispetto allo schema e i casi
parametrici dei 14 lettori scalari. Gli stessi 89 vettori, dopo il trim
delle chiavi, sono stati verificati direttamente su Ingestion e UDP nei
worktree del task 133-semantic-b. `RowModelV2Test` copre le mappe,
l'esclusione di `GEOJSON_V1`, gli ingressi del punto e gli esiti della prova CSV.
`RowGeometryTest` verifica i vettori WKT e le righe trattenute.
I test del modulo sono autonomi e non richiedono gli altri worktree.
