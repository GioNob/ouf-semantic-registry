#!/usr/bin/env python3
"""Prevent a file-first package from dropping existing IAM/read behavior again."""
import hashlib
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]


def migration_digest(path):
    # Match the LF source inventory even on a Windows checkout (see source-checksums.py).
    return hashlib.sha256(path.read_bytes().replace(b'\r\n', b'\n')).hexdigest()


baseline = json.loads((root / 'evidence/file-first-source-baseline-20261014.json').read_text())
for path, digest in baseline['migrationSha256'].items():
    if migration_digest(root / path) != digest:
        raise SystemExit('retained migration changed: ' + path)
expected = set(baseline['migrationSha256']) | {baseline['addedMigration']}
retained = len(expected)
composition = json.loads((root / 'evidence/m2-discovery-source-composition-20261029.json').read_text())
assert composition['baseSourceCommit'] == 'eccef11a97367f20e278db40b9ed6f45dd980c37'
assert composition['reusedDiscoverySourceCommit'] == '3ec99277b8383e496913b9fd3bb05c877825abf5'
assert composition['targetApplyAuthorized'] is False
proposal = root / baseline['addedMigration']
if migration_digest(proposal) != composition['retainedProposalMigrationSha256']:
    raise SystemExit('retained proposal migration changed')
expected_additions = {'src/main/resources/db/migration/V11__discovery_request_idempotency.sql',
                      'src/main/resources/db/migration/V12__discovery_durable_recovery.sql'}
assert set(composition['appendedMigrations']) == expected_additions
for path, digest in composition['appendedMigrations'].items():
    if migration_digest(root / path) != digest:
        raise SystemExit('composed discovery migration changed: ' + path)
expected |= expected_additions
expected.add('src/main/resources/db/migration/V13__governed_discovery_adoption.sql')
expected.add('src/main/resources/db/migration/V14__discovery_candidate_resilience.sql')
expected.add('src/main/resources/db/migration/V15__discovery_version_probe_episode.sql')
expected.add('src/main/resources/db/migration/V16__semantic_repeatability.sql')
expected.add('src/main/resources/db/migration/V17__ontology_provenance.sql')
expected.add('src/main/resources/db/migration/V18__discovery_candidate_fetch_denied.sql')
expected.add('src/main/resources/db/migration/V19__adoption_description.sql')
expected.add('src/main/resources/db/migration/V20__structured_datatypes.sql')
expected.add('src/main/resources/db/migration/V21__published_component_vocabulary.sql')
expected.add('src/main/resources/db/migration/V22__published_value_maps.sql')
expected.add('src/main/resources/db/migration/V23__published_batch_terms.sql')
expected.add('src/main/resources/db/migration/V24__discovery_traffic.sql')
expected.add('src/main/resources/db/migration/V25__discovery_candidate_pages.sql')
expected.add('src/main/resources/db/migration/V26__semantic_review_batch.sql')
expected.add('src/main/resources/db/migration/V27__discovery_provider_slots.sql')
expected.add('src/main/resources/db/migration/V28__governed_discovery_recovery.sql')
expected.add('src/main/resources/db/migration/V29__table_discovery_assessment.sql')
expected.add('src/main/resources/db/migration/V30__row_model_catalog_outbox.sql')
expected.add('src/main/resources/db/migration/V31__row_model_proofs_and_recovery.sql')
expected.add('src/main/resources/db/migration/V32__row_model_csv_checkpoint.sql')
expected.add('src/main/resources/db/migration/V33__discovery_frame.sql')
expected.add('src/main/resources/db/migration/V34__dynamic_row_model.sql')
expected.add('src/main/resources/db/migration/V35__csv_delivery.sql')
expected.add('src/main/resources/db/migration/V36__csv_admission_and_catalog_load.sql')
expected.add('src/main/resources/db/migration/V37__live_catalog.sql')
expected.add('src/main/resources/db/migration/V38__mirror_assertions.sql')
expected.add('src/main/resources/db/migration/V39__unattended_recovery.sql')
expected.add('src/main/resources/db/migration/V40__mirror_revision_snapshots.sql')
expected.add('src/main/resources/db/migration/V41__codelist_verification.sql')
expected.add('src/main/resources/db/migration/V42__discovery_probe_and_csv_delivery.sql')
expected.add('src/main/resources/db/migration/V43__csv_reader_proofs.sql')
expected.add('src/main/resources/db/migration/V44__codelist_exchange.sql')
expected.add('src/main/resources/db/migration/V45__ontopia_publication.sql')
expected.add('src/main/resources/db/migration/V46__ontopia_publication_attempt.sql')
expected.add('src/main/resources/db/migration/V47__unattended_catalog_attempts.sql')
expected.add('src/main/resources/db/migration/V48__codelist_values.sql')
expected.add('src/main/resources/db/migration/V49__codelist_v2.sql')
expected.add('src/main/resources/db/migration/V50__codelist_joint_evidence.sql')
expected.add('src/main/resources/db/migration/V51__codelist_v2_rebuild.sql')
expected.add('src/main/resources/db/migration/V52__codelist_v3.sql')
expected.add('src/main/resources/db/migration/V53__ontopia_admission_rules.sql')
expected.add('src/main/resources/db/migration/V54__codelist_retention.sql')
expected.add('src/main/resources/db/migration/V55__discovery_transient_http.sql')
expected.add('src/main/resources/db/migration/V56__catalog_provenance.sql')
expected.add('src/main/resources/db/migration/V57__live_catalog_map_withdrawal.sql')
expected.add('src/main/resources/db/migration/V58__ontopia_frame_generation.sql')
# V59 replaces function bodies only: same signatures, same tables.
expected.add('src/main/resources/db/migration/V59__discovery_continuous_retry.sql')
expected.add('src/main/resources/db/migration/V60__complete_review_and_ontopia_guards.sql')
expected.add('src/main/resources/db/migration/V61__tls_probe_schedule.sql')
expected.add('src/main/resources/db/migration/V62__reference_definitions.sql')
expected.add('src/main/resources/db/migration/V63__reference_discovery.sql')
expected.add('src/main/resources/db/migration/V64__codelist_local_publication.sql')
# V65 replaces a function body only: same signature, same tables.
expected.add('src/main/resources/db/migration/V65__retire_historical_revision.sql')
actual = {p.relative_to(root).as_posix() for p in (root / 'src/main/resources/db/migration').glob('*.sql')}
versions = sorted(int(Path(p).name[1:].split('__', 1)[0]) for p in actual)
if actual != expected or versions != list(range(1, 66)):
    raise SystemExit('file-first migration set changed; target compatibility review required')
for name in ('SemanticIamSecurityConfiguration', 'SemanticConsultationApi', 'SemanticReadDelegation', 'ProposalCommandApi'):
    if not (root / ('src/main/java/it/comune/trieste/ouf/semantic/api/' + name + '.java')).is_file():
        raise SystemExit('required owner adapter missing: ' + name)
print(f'FILE_FIRST_SOURCE_CONTINUITY=PASS MIGRATIONS={len(actual)} RETAINED_MIGRATIONS={retained} '
      f'APPENDED_MIGRATIONS={len(actual) - retained} TARGET_ACCEPTANCE=false')
