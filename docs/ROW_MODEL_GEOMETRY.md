# La posizione nella tabella CSV

In `ouf.row-model.v2` la colonna sorgente resta `string`. La foglia in
`plan.leaves[]` e la sua copia in `ouf.mapping-bundle.v1/include[]` dichiarano
il lettore. Ecco un estratto per un punto in metri.

```json
{
  "field": "posizione",
  "reader": "WKT_V1",
  "transformParams": {"crs": "EPSG:32633", "sourceAxisOrder": "XY"},
  "target": {"node":"record","role":"PROPERTY","direction":"FORWARD","propertyIri":"urn:esempio:posizione"}
}
```

`POINT (410000 5050000)` produce
`{"crs":"EPSG:32633","geoJson":{"type":"Point","coordinates":[410000,5050000]}}`.
La quota usa un'altra colonna, per esempio `DECIMAL_DOT_V1`. Il tipo è
`geometry`, con range `http://www.opengis.net/ont/geosparql#geoJSONLiteral`.
La posizione non partecipa a chiavi, condizioni di gruppo o composizioni.

## Regole comuni

- Entrambi i parametri sono obbligatori. EPSG positivo di 1–6 cifre senza zeri iniziali, assi `XY` o `YX`. Parametri errati bloccano la colonna con `SPATIAL_POLICY_INVALID`. Nessuna deduzione dai numeri. Il lettore scambia `YX` **una volta**. L'uscita è XY nel CRS originale. In EPSG:4326 valgono longitudine ±180 e latitudine ±90, estremi inclusi.
- Valgono gli spazi Unicode e i numeri binary64 di [ouf.value-types.v1, revisione 3](../contracts/ouf-value-types-v1.json). Nome WKT senza distinzione di maiuscole, almeno uno spazio fra ordinate, cifre ASCII, segno, punto decimale ed esponente facoltativi. Solo valori finiti, zero senza segno, forma più breve che conserva il valore.
- La prima tappa porta il punto fino alla chat. Sono già definiti `LineString` (almeno due vertici), `Polygon` (esterno poi fori, ogni anello chiuso con almeno quattro vertici), `MultiPoint`, `MultiLineString` e `MultiPolygon`. Conservare ordine e parti. Al massimo 1.000.000 di caratteri Unicode prima del trim, 20.000 vertici comprese le chiusure e 1 MiB per il solo GeoJSON compatto in UTF-8.
- Cella nulla, vuota o di soli spazi entro il limite significa posizione assente. Gli attributi restano validi. `EMPTY`, Z anche implicita, M, geometrie malformate e limiti superati trattengono la sola riga con `SPATIAL_INVALID_GEOMETRY`. Fuori dai limiti geografici si usa `POINT_COORDINATE`. Semantic segnala colonna, conteggio e prime 16 posizioni da 1, senza valori. Onboarding e Ingestion conservano il dettaglio durevole e l'ultima versione valida. UDP controlla anche la topologia.
- I [41 vettori](../contracts/ouf.row-model.v2/geometry-vectors.json) usano `expected` (anche `null`) oppure `reject` con ambito e motivo. L'impronta del file copre i byte. Le impronte del piano e della proposta includono i parametri e mantengono le regole precedenti per i numeri.

## Da dove partire negli altri moduli

| Modulo | Intervento |
|---|---|
| Onboarding | `RowCsvReaderProofs.java:26–30`, `RowCsvCompiler.java:129–136,239,312–317`, `RowPublication.java:508–516`. Conservare originale, layer, corrispondenze e impronte. Confermare in THS CRS, assi, quota e accesso inizialmente riservato. Copiare i parametri anche in `propertyMappings[].transformParams` con `transform=WKT_V1`. |
| Ingestion | `MappingPlan.java:238–239`, `ConfiguredValueTransform.java:95–103`, `ValueGeometry.java:39–45,133–187`, `LotCells.java:392–406,466`. Estendere il lettore che oggi accetta solo `crs` per ricevere anche `sourceAxisOrder`. Applicare il profilo 2D prima della copia, distinguere assenza e quarantena, consegnare XY. |
| UDP | `LotValues.java:17–54`, `GovernedCrsTransform.java:18–59`, `LotGraph.java:677,897–909`, `SpatialQueryService.java:17`. Verificare di nuovo il valore con `normalizationVersion=WKT_V1`. Usare `expectedSourceCrs` originale e `crsPolicy.sourceAxisOrder=XY` sul valore già letto. Per passare a 4326 richiedere l'operazione autorizzata con griglie e controlli. Indicizzare in PostGIS solo versioni visibili e applicare permessi e revoche a `intersects`. |
| Gateway | `ouf.lot-bulk.v1/routes.json:9–21`, `release_family_read_operations_mcp.py:14–30`. Conservare limiti, impronte e autorizzazioni. Esporre la ricerca per rettangolo sul lotto visibile. |
| Chatbot | `internal/analysis/csv_binding.go:183–188`, `internal/manifest/capabilities.json:491–503`. Usare `summary.dataType=GEOMETRY` solo su dichiarazione autorizzata. La proposta usa `D187-v2` e la valutazione `d129-assess-v10` con `transform.args` uguale a `transformParams`. Nessun campione. Per il rettangolo usare `urban.spatial.intersects` con limiti in EPSG:4326. |

Le righe si riferiscono alle basi del progetto 897. Prima del rilascio allineare schemi e impronte nei consumatori e confrontare i risultati autorizzati con il GIS.
