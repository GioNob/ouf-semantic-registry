import assert from 'node:assert/strict';
import { createHmac, randomUUID } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { classes, encoded, issuer, key, ontology, resources, retryAfterIntent, retryAfterSubject, retrySeconds, reviewerToken, sha256 } from './fixture.mjs';

const base = 'http://127.0.0.1:8080';
const phase = process.argv[2];
const predecessorSchema = Number(process.argv[3]);
const legacy = phase === 'baseline' || phase === 'return';
const provider = legacy ? process.env.PREDECESSOR_PROVIDER_ID : 'first';
assert.ok(provider, 'Expected a configured discovery provider');
const rdf = resources('/ontopia');
const cap = name => 'ouf.semantic.' + name;

async function api(path, body, headers = {}) {
  const response = await fetch(base + path, {
    method: body === undefined ? 'GET' : 'POST', body, redirect: 'error',
    headers: {'Content-Type': 'application/json', ...headers}, signal: AbortSignal.timeout(12000),
  });
  if (!response.ok) {
    const error = await response.json().catch(() => ({}));
    throw new Error(path + ' HTTP ' + response.status + ' ' + (error.code ?? ''));
  }
  return response.json();
}

function delegated(domain, route, capability, scope, args, {actor = 'HUMAN', commandKey, operation = 'READ', subject = 'agent'} = {}) {
  const proposal = domain === 'proposal';
  const path = (proposal ? '/api/semantic/v1/proposal-commands/' : '/api/internal/v1/semantic/') + route;
  const envelope = {Owner: 'semantic', CapabilityID: cap(capability), GatewayBindingRef: 'capability://' + cap(capability),
    OperationClass: operation, Arguments: args};
  const purpose = 'semantic-' + domain + '-owner';
  const now = Math.floor(Date.now() / 1000);
  const receipt = {v: 1, purpose, method: 'POST', path, capability: cap(capability), iat: now, exp: now + 30,
    issuer, audience: 'gateway', workload: 'workload', subject, tenant: 'tenant-a', acr: '1', roles: '', scope};
  const headers = {};
  if (route === 'discovery/request' && !legacy) receipt.termsOrigin = 'MCP_ONBOARDING_METADATA_V1';
  if (proposal) {
    Object.assign(envelope, {Identity: {PrincipalID: 'agent', TenantID: 'tenant-a', ActorType: actor}, IdempotencyKey: commandKey});
    Object.assign(receipt, {actor, idempotencyKey: commandKey});
    headers['Idempotency-Key'] = commandKey;
  }
  const body = JSON.stringify(envelope);
  const payload = encoded({...receipt, bodyHash: sha256(body)});
  const mac = createHmac('sha256', key(domain)).update('ouf-' + purpose + '-v1.' + payload).digest('base64url');
  headers['X-OUF-Semantic-' + domain + '-Receipt'] = payload + '.' + mac;
  return api(path, body, headers);
}

function proposal(route, args, commandKey = randomUUID()) {
  const capability = {create: 'propose', adopt: 'discovery.adopt', validate: 'review.prepare', review: 'approval.request'}[route];
  const adoption = route === 'adopt';
  const scope = route === 'create' ? cap('propose') : adoption ? cap('discovery') : cap('review.prepare') + ' ' + cap('approval.request');
  return delegated('proposal', route, capability, scope, {...args, commandKey},
    {actor: adoption ? 'HUMAN' : 'AI_AGENT', commandKey, operation: 'COMMAND'});
}

function requestDiscovery({meaningTerms, ...args}, subject) {
  // V32 has no terms field. Preserve the original intent, key and subject on both replays.
  if (!legacy) args.meaningTerms = meaningTerms;
  return delegated('discovery', 'discovery/request', 'discovery', cap('discovery'), args, {operation: 'COMMAND', subject});
}

async function discover(uri) {
  const args = {requestedArtifactType: 'CLASS', intent: 'punto di interesse', meaningTerms: ['punto','di','interesse'], preferredLanguages: ['it'], idempotencyKey: randomUUID()};
  const {requestId} = await requestDiscovery(args);
  for (let i = 0; i < 60; i++) {
    const status = await delegated('discovery', 'discovery/status', 'discovery.status', cap('discovery'), {requestId});
    if (status.state === 'SUCCEEDED') {
      const rows = await delegated('discovery', 'discovery/candidates', 'discovery.candidates', cap('discovery'), {requestId});
      const match = rows.find(row => row.canonical_uri === uri && row.provider_id === provider);
      assert.ok(match, 'Expected discovered class ' + uri);
      if (phase === 'candidate') writeFileSync('/state/discovery.json', JSON.stringify({args, requestId}));
      return {requestId, candidateId: match.candidate_id};
    }
    assert.ok(['PENDING', 'RUNNING'].includes(status.state) && !status.errorCode,
      'Discovery ' + status.state + ' ' + (status.errorCode ?? ''));
    await sleep(1000);
  }
  throw new Error('Discovery deadline');
}

function retryAfterDiscovery(route, capability, args) {
  return delegated('discovery', 'discovery/' + route, capability, cap('discovery'), args,
    {subject: retryAfterSubject});
}

async function seedRetryAfter() {
  const args = {requestedArtifactType: 'CLASS', intent: retryAfterIntent, meaningTerms: [retryAfterIntent], preferredLanguages: ['it'], idempotencyKey: randomUUID()};
  const {requestId} = await requestDiscovery(args, retryAfterSubject);
  for (let i = 0; i < 60; i++) {
    const status = await retryAfterDiscovery('status', 'discovery.status', {requestId});
    if (status.recoveryState === 'RETRY_WAIT') {
      assert.equal(status.requestId, requestId);
      const checkpoint = {args, requestId, nextAttemptAt: status.nextAttemptAt, budgetDeadline: status.budgetDeadline};
      await checkRetryAfter(checkpoint, status);
      writeFileSync('/state/retry-after.json', JSON.stringify(checkpoint));
      return;
    }
    assert.equal(status.recoveryState, 'ACTIVE');
    await sleep(500);
  }
  throw new Error('Missing Retry-After checkpoint');
}

const millis = value => typeof value === 'number' ? value : Date.parse(value);

async function checkRetryAfter(checkpoint, status) {
  const {args, requestId, nextAttemptAt, budgetDeadline} = checkpoint;
  const calls = load('provider-times');
  assert.equal(calls.length, 1, 'Unexpected provider call during the hold');
  assert.ok(millis(nextAttemptAt) >= calls[0] + retrySeconds * 1000);
  assert.ok(millis(nextAttemptAt) < millis(budgetDeadline));
  assert.equal(status.requestId, requestId);
  assert.equal(status.state, 'PENDING');
  assert.equal(status.recoveryState, 'RETRY_WAIT');
  assert.equal(status.errorCode, 'SEM_DISCOVERY_RATE_LIMITED');
  assert.equal(status.attemptCount, 1);
  assert.equal(status.candidateCount, 0);
  const checkPoll = result => {
    assert.deepEqual(result.allowedActions, ['POLL_DISCOVERY']);
    assert.ok(result.pollAfterSeconds > 0 && Date.now() + result.pollAfterSeconds * 1000 >= millis(nextAttemptAt));
  };
  // Countdown fields change between requests. The absolute deadline and identity must not.
  for (const result of [status, await requestDiscovery(args, retryAfterSubject)]) {
    assert.equal(result.requestId, requestId);
    assert.equal(result.recoveryState, 'RETRY_WAIT');
    assert.equal(millis(result.nextAttemptAt), millis(nextAttemptAt));
    assert.equal(millis(result.budgetDeadline), millis(budgetDeadline));
    checkPoll(result);
  }
  const page = await retryAfterDiscovery('candidates', 'discovery.candidates', {requestId, includeState: true, limit: 1});
  assert.equal(page.requestId, requestId);
  assert.equal(page.state, status.state);
  assert.equal(page.recoveryState, status.recoveryState);
  assert.deepEqual(page.candidates, []);
  checkPoll(page);
}

async function resumed() {
  const {args, requestId, nextAttemptAt} = load('retry-after');
  const status = await retryAfterDiscovery('status', 'discovery.status', {requestId});
  assert.equal(status.requestId, requestId);
  assert.equal(status.state, 'SUCCEEDED');
  assert.equal(status.attemptCount, 2);
  assert.equal(status.candidateCount, 0);
  assert.deepEqual(await requestDiscovery(args, retryAfterSubject), status);
  const schema = legacy ? predecessorSchema : Number.POSITIVE_INFINITY;
  const page = await retryAfterDiscovery('candidates', 'discovery.candidates',
    {requestId, ...(schema >= 24 ? {includeState: true} : {}), ...(schema >= 25 ? {limit: 1} : {})});
  if (schema >= 24) {
    assert.equal(page.requestId, requestId);
    assert.equal(page.state, status.state);
    assert.equal(page.candidateCount, 0);
    assert.deepEqual(page.allowedActions, ['NONE']);
    assert.ok(!Object.hasOwn(page, 'pollAfterSeconds'));
  }
  assert.deepEqual(schema >= 24 ? page.candidates : page, []);
  const calls = load('provider-times');
  assert.ok(calls.length >= 2 && calls.slice(1).every(time => time >= millis(nextAttemptAt)));
  assert.ok(calls[1] >= calls[0] + retrySeconds * 1000);
}

function ths(path, body, headers) {
  return api(path, JSON.stringify(body), {Authorization: 'Bearer ' + reviewerToken(), ...headers});
}

async function adoptAndReview(name, publish) {
  const semanticId = ontology + '/' + name;
  const selection = await discover(semanticId);
  const adoptionKey = randomUUID();
  const draft = await proposal('adopt', selection, adoptionKey);
  assert.equal(draft.semanticId, semanticId);
  assert.equal(draft.status, 'DRAFT');
  assert.equal(draft.provenance.rdfSha256, sha256(rdf.get(semanticId)));
  const {revisionId, expectedRowVersion} = draft;
  const validation = await proposal('validate', {revisionId, expectedRowVersion});
  assert.equal(validation.status, 'PASS');
  const args = {revisionId, expectedRowVersion, validationRunId: validation.validation_run_id};
  const reviewKey = randomUUID();
  const review = await proposal('review', args, reviewKey);
  const path = '/api/trusted-human/v1/semantic-approval-challenges/' + review.challengeId;
  const card = await ths(path);
  assert.equal(card.revision_id, revisionId);
  assert.equal(card.status, 'OPEN');
  assert.deepEqual(card.adoptionProvenance, draft.provenance);
  const description = card.description_json;
  if (phase === 'candidate') {
    assert.ok(description.en.includes('"superstructure"') && description.it.includes('"Entity-Entità"'),
      'The V19 review card must retain the quoted OntoPiA descriptions');
  }
  if (!publish) {
    assert.deepEqual(await proposal('review', args, reviewKey), review);
    const replay = await proposal('adopt', selection, adoptionKey);
    assert.equal(replay.revisionId, revisionId);
    assert.equal(replay.status, 'UNDER_REVIEW');
    assert.equal(replay.challengeId, review.challengeId);
    return;
  }
  const decision = await ths(path + '/decision', {decision: 'APPROVED'});
  assert.equal(decision.decision, 'APPROVED');
  const publication = await ths(path + '/publish',
    {approvalDecisionId: decision.decisionId, contentHash: review.targetContentHash}, {'Idempotency-Key': randomUUID()});
  assert.equal(publication.status, 'PUBLISHED');
  const {publicationSetId} = publication;
  assert.ok(publicationSetId);
  return {semanticId, revisionId, publicationSetId, description, selection, adoptionKey};
}

async function readPublished(record, latestSet) {
  const {semanticId, revisionId, publicationSetId, description} = record;
  const detail = await delegated('read', 'consultation/get', 'consultation.read', cap('read'),
    {semanticId, revisionId, publicationSetId});
  assert.equal(detail.publication_set_id, publicationSetId);
  assert.deepEqual(Buffer.from(detail.rdf_snapshot.content_base64, 'base64'), rdf.get(semanticId));
  const rows = await delegated('read', 'consultation/search', 'search', cap('search'),
    {q: semanticId, type: 'CLASS', namespace: ontology + '/'});
  const row = rows.find(item => item.semantic_id === semanticId);
  assert.ok(row, 'Published class missing from search');
  assert.equal(row.publication_set_id, latestSet);
  for (const item of [row, detail]) {
    assert.equal(item.semantic_id, semanticId);
    assert.equal(item.revision_id, revisionId);
    assert.equal(item.status, 'ACTIVE');
    assert.deepEqual(item.description, description);
  }
}

async function publishDatatype() {
  const semanticId = 'https://example.org/datatypes/Recapito';
  const definition = {components: [
    {cardinality: 'ONE', constraints: {maxLength: 80}, name: 'via', required: true, type: 'string'},
    {cardinality: 'ONE', constraints: {maxInclusive: '9007199254740993', minInclusive: '1'}, name: 'civico', required: false, type: 'integer'},
  ]};
  const draft = await proposal('create', {semanticId, artifactType: 'DATATYPE', namespace: 'https://example.org/datatypes/',
    localName: 'Recapito', ownerRef: 'owner', authorityRef: 'authority', semanticVersion: '1.0.0',
    labels: {it: 'Recapito'}, definition: {...definition, description: {it: 'Indirizzo del servizio'}}});
  const {revisionId} = draft;
  const args = {revisionId, expectedRowVersion: 0};
  const validation = await proposal('validate', args);
  assert.equal(validation.status, 'PASS');
  const review = await proposal('review', {...args, validationRunId: validation.validation_run_id});
  const path = '/api/trusted-human/v1/semantic-approval-challenges/' + review.challengeId;
  const card = await ths(path);
  assert.equal(card.datatypeReview.componenti[0].tipo, 'Testo');
  const decision = await ths(path + '/decision', {decision: 'APPROVED'});
  const {publicationSetId} = await ths(path + '/publish', {approvalDecisionId: decision.decisionId,
    contentHash: review.targetContentHash}, {'Idempotency-Key': randomUUID()});
  const ref = {semanticId, revisionId, publicationSetId};
  const result = await delegated('read', 'consultation/get', 'consultation.read', cap('read'), ref);
  assert.equal(result.status, 'ACTIVE');
  assert.deepEqual(result.definition, definition);
  assert.equal(result.definitionSha256, sha256(JSON.stringify(definition)));
  assert.match(result.rdf_snapshot.content_hash, /^[a-f0-9]{64}$/);
  writeFileSync('/state/datatype.json', JSON.stringify({ref, definition, rdfHash: result.rdf_snapshot.content_hash}));
}

async function publishNative({semanticId, artifactType, labels, definition, rationale}, inspectCard = () => {}) {
  const namespace = semanticId.slice(0, semanticId.lastIndexOf('/') + 1);
  const draft = await proposal('create', {semanticId, artifactType, namespace,
    localName: semanticId.slice(namespace.length), ownerRef: 'owner', authorityRef: 'authority',
    semanticVersion: '1.0.0', labels, definition, rationale});
  const {revisionId} = draft;
  const args = {revisionId, expectedRowVersion: 0};
  const validation = await proposal('validate', args);
  assert.equal(validation.status, 'PASS');
  const review = await proposal('review', {...args, validationRunId: validation.validation_run_id});
  const path = '/api/trusted-human/v1/semantic-approval-challenges/' + review.challengeId;
  inspectCard(await ths(path));
  const decision = await ths(path + '/decision', {decision: 'APPROVED'});
  const {publicationSetId} = await ths(path + '/publish', {approvalDecisionId: decision.decisionId,
    contentHash: review.targetContentHash}, {'Idempotency-Key': randomUUID()});
  return {semanticId, revisionId, publicationSetId};
}

async function publishValueMap() {
  const vocabularyId = 'https://example.org/termini/Servizi';
  const concept = 'https://example.org/termini/Biblioteca';
  const vocabulary = await publishNative({semanticId: vocabularyId, artifactType: 'VOCABULARY',
    labels: {it: 'Servizi'}, definition: {}});
  const term = await publishNative({semanticId: concept, artifactType: 'CONCEPT', labels: {it: 'Biblioteca'},
    definition: {vocabularyRef: vocabularyId}});
  const targetVocabulary = vocabularyId + '@' + term.publicationSetId;
  const entries = [{code: 'b', concept}, {code: 'B', concept}];
  const labels = {it: 'Codici servizio'};
  const sourceColumn = {fieldName: 'codice_servizio', sourceId: 'source-1'};
  const ref = await publishNative({semanticId: 'https://example.org/mappe/CodiciServizio', artifactType: 'VALUE_MAP', labels,
    definition: {targetVocabulary, entries, labels}, rationale: {sourceColumn}}, card => {
    const review = card.valueMapReview;
    assert.equal(review.name, labels.it);
    assert.equal(review.entryCount, 2);
    assert.deepEqual(review.targetVocabulary, {semanticId: vocabularyId, publicationSetId: term.publicationSetId, label: 'Servizi'});
    assert.deepEqual(review.entries[0], {code: 'B', concept, conceptLabel: 'Biblioteca'});
    assert.deepEqual(review.sourceColumn, sourceColumn);
    assert.equal(Object.hasOwn(review, 'changes'), false);
  });
  const result = await delegated('read', 'consultation/get', 'consultation.read', cap('read'),
    {semanticId: ref.semanticId, publicationSetId: ref.publicationSetId});
  const definition = {entries: entries.toReversed(), labels, targetVocabulary};
  assert.deepEqual(result.definition, definition);
  assert.equal(result.status, 'ACTIVE');
  assert.equal(result.revision_id, ref.revisionId);
  assert.equal(result.definitionSha256, sha256(JSON.stringify(definition)));
  writeFileSync('/state/value-map.json', JSON.stringify({ref, definition, term, vocabulary}));
}

async function batchCommand(args, commandKey = randomUUID()) {
  return delegated('proposal', 'review', 'approval.request', cap('approval.request') + ' ' + cap('review.prepare'),
    {...args, commandKey}, {actor: 'HUMAN', commandKey, operation: 'COMMAND'});
}

async function collectBatch(context, name) {
  const namespace = 'https://example.org/batch/';
  const draft = await proposal('create', {semanticId: namespace + name, artifactType: 'CLASS', namespace,
    localName: name, ownerRef: 'owner', authorityRef: 'authority', semanticVersion: '1.0.0', labels: {it: name}, definition: {}});
  const revisionId = draft.revisionId;
  const run = await proposal('validate', {revisionId, expectedRowVersion: 0});
  const args = {batchAction: 'ADD', reviewContextRef: context,
    item: {revisionId, expectedRowVersion: 0, validationRunId: run.validation_run_id}};
  const key = randomUUID();
  const batch = await batchCommand(args, key);
  assert.equal(batch.state, 'COLLECTING');
  assert.deepEqual(await batchCommand(args, key), batch);
  return {args, key, id: batch.reviewBatchId};
}

async function candidateBatches() {
  const held = await collectBatch(sha256('held'), 'Held');
  const open = await collectBatch(sha256('open'), 'Open');
  const path = '/api/trusted-human/v1/semantic-approval-challenges/';
  const submit = async entry => batchCommand({batchAction: 'SUBMIT', reviewContextRef: entry.args.reviewContextRef, reviewBatchId: entry.id});
  assert.equal((await submit(open)).state, 'UNDER_REVIEW');
  const card = await ths(path + open.id);
  const mixed = await collectBatch(sha256('mixed'), 'Published');
  await collectBatch(sha256('mixed'), 'Rework');
  await submit(mixed);
  const review = await ths(path + mixed.id);
  const decision = {expectedContentHash: review.target_content_hash, items: review.items.map((item, i) => ({
    position: item.position, revisionId: item.revision_id, decision: i ? 'CHANGES_REQUESTED' : 'APPROVED',
    ...(i ? {comment: 'Verificare la definizione'} : {})
  }))};
  const result = await ths(path + mixed.id + '/decision', decision);
  assert.equal(result.counts.published, 1);
  assert.equal(result.counts.changesRequested, 1);
  assert.deepEqual(await ths(path + mixed.id + '/decision', decision), result);
  writeFileSync('/state/batches.json', JSON.stringify({held, openId: open.id, challenge: card.items[0].challengeId,
    revision: open.args.item.revisionId, publication: result.publicationSetId}));
}

async function readiness() {
  let last = 'connection refused';
  for (let i = 0; i < 90; i++) {
    try {
      for (const group of ['readiness', 'cutover']) {
        const response = await fetch(base + '/actuator/health/' + group, {signal: AbortSignal.timeout(2000)});
        const body = await response.json();
        last = group + ' HTTP ' + response.status + ' ' + body.status;
        if (response.status === 503) break;
        assert.ok(response.ok && body.status === 'UP', last);
        if (group === 'cutover') return;
      }
    } catch (error) {
      if (error.cause?.code !== 'ECONNREFUSED' && error.name !== 'TimeoutError') throw error;
    }
    await sleep(1000);
  }
  throw new Error('Release readiness deadline: ' + last);
}

try {
  await readiness();
} catch (error) {
  if (phase === 'return') {
    console.error('Domande aperte — il predecessore non è pronto sullo schema candidato. Verificare la causa prima del rilascio.');
  }
  throw error;
}
console.log(phase + ': release readiness and cutover UP');
const load = name => JSON.parse(readFileSync('/state/' + name + '.json'));
if (phase === 'drain' || phase === 'return') {
  const {args, requestId} = load('discovery');
  const status = await delegated('discovery', 'discovery/status', 'discovery.status', cap('discovery'), {requestId});
  assert.equal(status.requestId, requestId);
  assert.equal(status.state, 'SUCCEEDED');
  assert.deepEqual(await requestDiscovery(args), status);
  if (phase === 'return' && predecessorSchema >= 32) {
    await assert.rejects(requestDiscovery({...args, intent: 'altro intento'}), /HTTP 409 SEM_DISCOVERY_IDEMPOTENCY_CONFLICT\b/);
  }
}
if (phase === 'baseline' || phase === 'candidate') {
  if (phase === 'candidate') {
    await candidateBatches();
    await publishDatatype();
    await publishValueMap();
  }
  const record = await adoptAndReview(classes[phase === 'baseline' ? 0 : 1], true);
  await readPublished(record, record.publicationSetId);
  writeFileSync('/state/' + phase + '.json', JSON.stringify(record));
  console.log(phase + ': published and resolved ' + record.semanticId + ' revision ' + record.revisionId);
} else if (phase === 'hold') {
  await seedRetryAfter();
} else if (phase === 'resumed') {
  await resumed();
} else if (phase === 'drain') {
  const checkpoint = load('retry-after');
  await checkRetryAfter(checkpoint, await retryAfterDiscovery('status', 'discovery.status',
    {requestId: checkpoint.requestId}));
  const {args} = load('discovery');
  await assert.rejects(requestDiscovery({...args, idempotencyKey: randomUUID()}), /HTTP 409 SEM_DISCOVERY_FRAME_NOT_DRAINED\b/);
  console.log('drain: replay accepted and new admission refused');
} else if (phase === 'return') {
  assert.ok(Number.isInteger(predecessorSchema) && predecessorSchema > 0);
  await resumed();
  console.log('return: the resumed request remains readable and replayable');
  const batches = load('batches');
  const batchAware = predecessorSchema >= 26;
  const oldReceipt = await delegated('proposal', 'read', 'proposal.read', cap('proposal.read') + ' ' + cap('approval.request'),
    {commandKey: batches.held.key}, {actor: 'HUMAN', commandKey: randomUUID()});
  assert.equal(oldReceipt.state, batchAware ? 'COLLECTING' : 'UNKNOWN');
  if (batchAware) assert.equal(oldReceipt.reviewBatchId, batches.held.id);
  const member = await ths('/api/trusted-human/v1/semantic-approval-challenges/' + batches.challenge);
  assert.equal(member.revision_id, batches.revision);
  assert.equal(member.status, 'OPEN');
  const memberPath = '/api/trusted-human/v1/semantic-approval-challenges/' + batches.challenge;
  if (batchAware) {
    assert.equal(member.reviewBatchId, batches.openId);
    assert.equal(member.revisionStatus, 'UNDER_REVIEW');
    assert.ok(Number.isInteger(member.row_version), 'Expected review revision row_version before rejection');
    await assert.rejects(ths(memberPath + '/decision', {decision: 'REJECTED'}), /HTTP 409 SEM_REVIEW_BATCH_DECISION_REQUIRED\b/);
    const returnedCard = await ths(memberPath);
    assert.equal(returnedCard.status, 'OPEN');
    assert.equal(returnedCard.revisionStatus, 'UNDER_REVIEW');
    assert.equal(returnedCard.row_version, member.row_version);
  } else {
    assert.equal((await ths(memberPath + '/decision', {decision: 'REJECTED'})).decision, 'REJECTED');
    const returnedCard = await ths(memberPath);
    assert.equal(returnedCard.status, 'REJECTED');
    assert.equal(returnedCard.revisionStatus, 'DRAFT');
    assert.equal(returnedCard.row_version, 1);
  }
  const reviewContextRef = batches.held.args.reviewContextRef;
  for (const args of [
    batches.held.args,
    {batchAction: 'REMOVE', reviewContextRef, item: {revisionId: batches.held.args.item.revisionId}},
    ...['SUBMIT', 'RESUBMIT'].map(batchAction => ({batchAction, reviewContextRef, reviewBatchId: batches.held.id}))
  ]) await assert.rejects(batchCommand(args), batchAware ? /HTTP 403 SEM_REVIEW_BATCH_DISABLED\b/ : /HTTP 400\b/);
  const candidate = load('candidate');
  const datatype = load('datatype');
  assert.notEqual(datatype.ref.publicationSetId, candidate.publicationSetId);
  for (const publicationSetId of [datatype.ref.publicationSetId, candidate.publicationSetId]) {
    const result = await delegated('read', 'consultation/get', 'consultation.read', cap('read'), {...datatype.ref, publicationSetId});
    assert.equal(result.artifact_type, 'DATATYPE');
    assert.equal(result.status, 'ACTIVE');
    assert.equal(result.revision_id, datatype.ref.revisionId);
    assert.equal(result.publication_set_id, publicationSetId);
    assert.deepEqual(result.definition, datatype.definition);
    assert.equal(result.rdf_snapshot.content_hash, datatype.rdfHash);
  }
  console.log('return: DATATYPE revision ' + datatype.ref.revisionId + ' resolved in both publication sets');
  const valueMap = load('value-map');
  for (const publicationSetId of [valueMap.ref.publicationSetId, candidate.publicationSetId]) {
    const result = await delegated('read', 'consultation/get', 'consultation.read', cap('read'),
      {...valueMap.ref, publicationSetId});
    assert.equal(result.artifact_type, 'VALUE_MAP');
    assert.equal(result.status, 'ACTIVE');
    assert.equal(result.revision_id, valueMap.ref.revisionId);
    assert.equal(result.publication_set_id, publicationSetId);
    assert.deepEqual(result.definition, valueMap.definition);
  }
  const term = await delegated('read', 'consultation/get', 'consultation.read', cap('read'), valueMap.term);
  const vocabulary = await delegated('read', 'consultation/get', 'consultation.read', cap('read'), valueMap.vocabulary);
  assert.equal(term.artifact_type, 'CONCEPT');
  assert.equal(vocabulary.artifact_type, 'VOCABULARY');
  assert.equal(term.definition.vocabularyRef, valueMap.vocabulary.semanticId);
  console.log('return: published value map, vocabulary and concept reads succeeded');
  await readPublished(load('baseline'), candidate.publicationSetId);
  await readPublished(candidate, candidate.publicationSetId);
  const retry = await proposal('adopt', candidate.selection, candidate.adoptionKey);
  assert.equal(retry.status, 'ACTIVE');
  assert.equal(retry.revisionId, candidate.revisionId);
  assert.equal(retry.publicationSetId, candidate.publicationSetId);
  await adoptAndReview(classes[2], false);
  console.log('return: both publications resolved, candidate receipt replayed, new adoption reviewed and retried');
} else throw new Error('Unknown scenario');
