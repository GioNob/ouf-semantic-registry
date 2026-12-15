# Semantic · Letture PostgreSQL jsonb nelle risposte HTTP

Inventario delle proiezioni in `application/` fino a V36. Ogni riga indica il punto di lettura condiviso dai controller, inclusi MCP e THS. Le colonne usate soltanto per condizioni, integrità e stato interno sono distinte dai valori restituiti.

| Tabella e colonne | Lettura | Proiezione |
|---|---|---|
| `discovery_candidate.match_reasons`, `gaps` | `DiscoveryService.candidates`, `candidateRows` (pagina completa) | `JsonbRows.decode` e verifica di entrambe le liste di stringhe prima del calcolo della dimensione |
| `discovery_candidate.discovery_labels` | `DiscoveryService.candidateRows` (pagina compatta) | `::text`, mappa letta da `compactCandidate`, etichetta scelta per lingua |
| `audit_event.detail_json`, `discovery_request.provider_policy` | `DiscoveryJobService.status`, `DiscoveryService.candidatePage` | Conteggi e motivo scalari, `sourceProviderIds` e `searchDiagnostics` estratti come testo e decodificati |
| `validation_issue.details_json` | `ValidationService.validation` anche dopo `validate` | `JsonbRows.decode` sui problemi annidati |
| `impact_report.impacts_json`, `blocking_issues` | `ValidationService.impact` (creazione e lettura) | `JsonbRows.decode` sulla riga, alias `impacts` |
| `semantic_migration_proposal.replacement_refs` | `ChangeGovernanceService.proposal` anche dopo proposta, decisione e lettura THS | `JsonbRows.decode` sulla riga |
| `artifact_revision.label_json`, `description_json`, `definition_json` | `InterchangeService.export` | `JsonbRows.decode` prima dei byte JSON, alberi per CSV e RDF |
| Stesse tre colonne | `SemanticReadService.search`, `resolve`, `publishedTerms` | `::text` e `decode` oppure scalari localizzati e provenienza estratti in SQL |
| Stesse tre colonne | `GovernanceService.card`, `valueMapLabels`, `ReviewBatchCard.project` | Testo o aggregati JSON letti con Jackson, etichette scalari per le mappe |
| `artifact_revision.definition_json` | `ReferenceBatchService.resolve`, `DiscoveryAssessmentService.publishedTerm` | Testo decodificato per definizione, digest o modello RDF |
| `proposal_command_receipt.result_json` | `ProposalCommandService.receipt`, `execute`, `receiptIdentity` | Testo decodificato per ricevuta e replay, identificativi scalari per la consultazione |
| `review_batch_item.submitted_content` | `ReviewBatchGovernance.card`, `response`, `ReviewBatchCard.project`, `ReviewBatchObservation.items` | Snapshot e confronto letti con Jackson, stato e versioni scalari |
| `review_batch.resubmission_readiness` | `ReviewBatchObservation.items` | Versione e motivo scalari |
| `row_model_csv_review.receipt` | `RowModelCsvStore.admit` → `RowModelRemote` | `::text` e lettura JSON del risultato già confermato |

Uso interno senza proiezione della colonna nella risposta

- `semantic_dependency.metadata_json` e `discovery_candidate.normalized_payload` rimangono nel database.
- `discovery_assessment.binding` viene decodificato per il controllo di adozione e del pin. Il risultato espone il riferimento e l'impronta.
- `row_model_codelist_proof.proof` viene confrontato per trovare il riferimento.
- Le righe complete di `DiscoveryRecovery` alimentano il worker. Le letture di `review_batch` usano solo campi selezionati per la risposta.

## Controllo

`JsonbProjectionTest` analizza l'albero Java di tutti i sorgenti di produzione. Le nuove letture JDBC non tipizzate devono passare direttamente per `JsonbRows.decode`. Il test confronta le altre con un inventario chiuso, incluse le ripetizioni, le colonne jsonb rilevate nelle migrazioni e gli asterischi SQL. Una nuova chiamata con SQL dinamico viene contata anche se il testo della query non è disponibile nel punto di lettura.

Le modifiche a frammenti SQL esterni alla chiamata e ai mapper tipizzati richiedono anche la verifica della proiezione. Le prove MockMvc controllano il JSON effettivo, incluso l'export già serializzato.
