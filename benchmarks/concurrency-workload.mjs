import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { appendFileSync, writeFileSync } from 'node:fs';
import { setTimeout as delay } from 'node:timers/promises';
import { profiles } from './metrics.mjs';

const [origin, profile, output, seconds = '30'] = process.argv.slice(2);
const durationMs = Number(seconds) * 1000;
const users = 100;
const generatedRoots = 256;
const historyDepth = 32;
const seed = '5032026';
const safe = encodeURIComponent;

assert.match(origin, /^http:\/\/127\.0\.0\.1:1847[0-9]$/);
assert.ok(profiles.some(([id]) => id === profile));
assert.ok(output && Number.isInteger(durationMs) && durationMs >= 10_000 && durationMs <= 120_000);
writeFileSync(output, '', { flag: 'wx' });

function writeRows(rows) {
  appendFileSync(output, rows.map(row => JSON.stringify({ profile, ...row }) + '\n').join(''));
}

async function request(path, body, phase, operation, client) {
  const start = performance.now();
  const sample = { type: 'request', scenario: phase?.name, operation, client, status: 0 };
  if (phase) {
    phase.inFlight++;
    phase.peak = Math.max(phase.peak, phase.inFlight);
  }
  try {
    const response = await fetch(origin + '/api' + path, {
      method: body === undefined ? 'GET' : 'POST',
      headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(30_000),
    });
    const payload = await response.json();
    sample.status = response.status;
    if (!response.ok) sample.message = payload.error;
    return { status: sample.status, payload };
  } catch (error) {
    sample.message = error.cause?.code ?? error.name;
    return { status: 0, payload: { error: sample.message } };
  } finally {
    if (phase) {
      sample.nanos = Math.round((performance.now() - start) * 1e6);
      phase.rows.push(sample);
      phase.inFlight--;
    }
  }
}

async function requireOk(path, body, phase, operation, client) {
  const result = await request(path, body, phase, operation, client);
  assert.ok(result.status >= 200 && result.status <= 299, `${path} returned ${result.status} ${result.payload.error ?? ''}`);
  return result.payload;
}

async function job(kind, options) {
  const ack = await requireOk('/experiments/generate-' + kind, options);
  for (let attempt = 0; attempt < 1200; attempt++) {
    const status = await requireOk('/experiments/jobs/' + ack.id);
    if (status.status === 'COMPLETED') return status;
    assert.equal(status.status, 'RUNNING', status.error);
    await delay(150);
  }
  throw new Error('Setup job timed out');
}

function phase(name) {
  return { name, rows: [], attempts: new Map(), accepted: new Map(), inFlight: 0, peak: 0 };
}

function recordPhase(log, start) {
  const elapsedMs = performance.now() - start;
  const totals = {
    type: 'phase', scenario: log.name, elapsedMs, peakInFlight: log.peak, requests: log.rows.length,
    users, attemptedEdits: log.attempts.size, acknowledgedEdits: log.accepted.size,
    usersWithAcknowledgedEdit: new Set([...log.accepted.values()].map(record => record.client)).size,
  };
  writeRows([...log.rows, totals]);
  const busy = log.rows.filter(row => row.status === 503).length;
  const conflicts = log.rows.filter(row => row.status === 409).length;
  console.log(`${profile} ${log.name} ${totals.requests} requests, ${totals.acknowledgedEdits}/${totals.attemptedEdits} edits accepted, ${conflicts} conflicts, ${busy} busy`);
}

function randomForClient(client) {
  let state = 1931 + client * 37;
  return () => {
    state = (Math.imul(1664525, state) + 1013904223) >>> 0;
    return state / 2 ** 32;
  };
}

assert.equal((await requireOk('/experiments')).current.id, profile);
assert.deepEqual(await requireOk('/repositories'), [], 'Run against an empty, disposable profile database.');
const setup = await requireOk('/experiments/setup', {});
const repository = '/repositories/' + safe(setup.repository);
const branch = repository + '/branches/' + safe(setup.branch.id);
const working = branch + '/working-copy';
const jobTarget = { repository: setup.repository, branch: setup.branch.id, seed };
assert.equal((await job('roots', { ...jobTarget, count: generatedRoots })).completed, generatedRoots);
const history = await job('commits', { ...jobTarget, count: historyDepth, changes: 3 });
assert.deepEqual([history.commits, history.edits], [historyDepth, historyDepth * 3]);

const initial = await requireOk(working + '/snapshot');
assert.equal(initial.roots.length, generatedRoots + 4);
assert.equal(initial.state.pendingEdits, 0);
const expectedRoots = new Map(initial.roots.map(root => [root.tree.id, root]));
const targets = initial.roots.flatMap(({ tree }) => {
  const property = tree.properties.find(item => item.feature.name === 'shortDescription')
    ?? tree.properties.find(item => item.feature.name === 'name');
  return property ? [{ node: tree.id, feature: property.feature }] : [];
}).slice(0, users);
assert.equal(targets.length, users);
assert.equal(new Set(targets.map(target => target.node)).size, users);
const rootPage = '?limit=25';
const changesPath = (epoch, revision) => working + '/changes?epoch=' + safe(epoch) + '&since=' + revision;

for (let i = 0; i < 8; i++) {
  await requireOk(changesPath(initial.state.epoch, initial.state.revision));
  await requireOk(working + '/roots' + rootPage);
  await requireOk(working + '/nodes/' + safe(targets[i].node));
}
writeRows([{
  type: 'meta', users, roots: initial.roots.length, historyDepth, seed, durationMs,
  node: process.version, desktopPollMs: 700, browserPollMs: 1300, plannedEditsPerUser: 2,
  branch: setup.branch.name, allowRebase: true, startedAt: new Date().toISOString(),
}]);
console.log(`${profile} ready with ${initial.roots.length} roots and ${historyDepth} generated commits. Starting ${users} sessions.`);

async function edit(log, client, state, ordinal, target = targets[client]) {
  const change = { kind: 'property', ...target, value: `Concurrency ${log.name} user ${client + 1} edit ${ordinal}` };
  const batch = { id: randomUUID(), epoch: state.epoch, revision: state.revision, edits: [change], allowRebase: true };
  log.attempts.set(batch.id, { client, batch, change });
  const response = await request(working + '/edits', batch, log, 'edit', client);
  if (response.status === 200) {
    log.accepted.set(batch.id, { result: response.payload, client });
    assert.equal(response.payload.id, batch.id);
    assert.ok(response.payload.state.revision > batch.revision);
    assert.deepEqual(response.payload.roots, [target.node]);
    assert.equal(response.payload.changes.length, 1);
    assert.equal(response.payload.changes[0].value, change.value);
  }
}

async function simulateUser(client, log, start) {
  const random = randomForClient(client);
  const desktop = client < users / 2;
  const interval = desktop ? 700 : 1300;
  const end = start + durationMs;
  const editsDue = [
    start + durationMs * (0.20 + random() * 0.25),
    start + durationMs * (0.58 + random() * 0.24),
  ];
  let editIndex = 0;
  let state = initial.state;
  let polls = 0;
  await delay(Math.floor(random() * interval));
  while (performance.now() < end) {
    const next = await request(changesPath(state.epoch, state.revision), undefined, log, 'poll', client);
    if (next.status === 200) {
      assert.equal(next.payload.reload, false);
      assert.equal(next.payload.state.epoch, state.epoch);
      let cursor = state.revision;
      for (const batch of next.payload.batches) assert.equal(batch.state.revision, ++cursor);
      assert.equal(cursor, next.payload.state.revision);
      state = next.payload.state;
      polls++;
      if (performance.now() < end && editIndex < editsDue.length && performance.now() >= editsDue[editIndex]) {
        await edit(log, client, state, ++editIndex);
      }
      if (!desktop && performance.now() < end && polls % 3 === 1) {
        if (polls % 2) await request(working + '/roots' + rootPage, undefined, log, 'root-page', client);
        else await request(working + '/nodes/' + safe(targets[client].node), undefined, log, 'node-details', client);
      }
    }
    const remaining = end - performance.now();
    if (remaining > 0) await delay(Math.min(remaining, Math.round(interval * (0.82 + random() * 0.36))));
  }
}

function compareRoots(snapshot, expected) {
  assert.equal(snapshot.roots.length, expected.size);
  for (const root of snapshot.roots) assert.deepEqual(root, expected.get(root.tree.id), 'Unexpected content in root ' + root.tree.id);
}

async function verify(log, start) {
  const feed = await requireOk(changesPath(start.epoch, start.revision));
  assert.equal(feed.reload, false);
  assert.equal(feed.batches.length, log.accepted.size, 'The change feed must contain exactly the acknowledged edits.');
  assert.equal(feed.state.revision, start.revision + feed.batches.length);
  assert.equal(feed.state.pendingEdits, start.pendingEdits + feed.batches.length);
  for (const [index, batch] of feed.batches.entries()) {
    const record = log.attempts.get(batch.id);
    assert.ok(record);
    assert.deepEqual(batch, log.accepted.get(batch.id)?.result);
    assert.equal(batch.state.revision, start.revision + index + 1);
    assert.equal(batch.changes[0].node, record.change.node);
    assert.equal(batch.changes[0].feature.id, record.change.feature.id);
    const property = expectedRoots.get(record.change.node).tree.properties.find(item => item.feature.id === record.change.feature.id);
    property.value = record.change.value;
  }
  const snapshot = await requireOk(working + '/snapshot');
  assert.deepEqual(snapshot.state, feed.state);
  compareRoots(snapshot, expectedRoots);
  writeRows([{ type: 'verified', scenario: log.name, accepted: feed.batches.length, revision: feed.state.revision, roots: expectedRoots.size }]);
  return feed.state;
}

const paced = phase('paced');
const pacedStart = performance.now();
await Promise.all(Array.from({ length: users }, (_, client) => simulateUser(client, paced, pacedStart)));
recordPhase(paced, pacedStart);
const beforeBurst = await verify(paced, initial.state);

const burst = phase('burst');
const burstStart = performance.now();
await Promise.all(Array.from({ length: users }, (_, client) => edit(burst, client, beforeBurst, 1)));
recordPhase(burst, burstStart);
const afterBurst = await verify(burst, beforeBurst);
assert.equal(burst.accepted.size, users, 'All edits to separate roots should be accepted from the same draft revision.');

const winner = [...burst.accepted.entries()][0];
const receipt = await requireOk(working + '/edits', burst.attempts.get(winner[0]).batch);
assert.deepEqual(receipt, winner[1].result, 'Retrying an accepted batch must return its original result.');
assert.deepEqual(await requireOk(working), afterBurst, 'Retry must not mutate the draft.');

const sameProperty = phase('same-property');
const conflictStart = performance.now();
await Promise.all([edit(sameProperty, 0, afterBurst, 1), edit(sameProperty, 1, afterBurst, 1, targets[0])]);
recordPhase(sameProperty, conflictStart);
assert.deepEqual(sameProperty.rows.map(row => row.status).sort(), [200, 409], 'Competing edits to one property must conflict.');
assert.match(sameProperty.rows.find(row => row.status === 409).message, /Root .* changed/);
const beforePublish = await verify(sameProperty, afterBurst);

const commitLog = phase('verification');
const published = await requireOk(working + '/commit', {
  epoch: beforePublish.epoch, revision: beforePublish.revision, head: beforePublish.head,
  message: 'Publish verified concurrency workload',
}, commitLog, 'publish');
assert.equal(published.state.pendingEdits, 0);
assert.equal(published.state.revision, beforePublish.revision + 1);
assert.notEqual(published.commit.id, beforePublish.head);
assert.equal(published.commit.edits, paced.accepted.size + burst.accepted.size + sameProperty.accepted.size);
const fork = await requireOk(repository + '/branches', { name: 'concurrency-verification', commit: published.commit.id });
assert.equal(fork.head, published.commit.id);
const stored = await requireOk(repository + '/branches/' + safe(fork.id) + '/working-copy/snapshot');
assert.equal(stored.state.head, published.commit.id);
compareRoots(stored, expectedRoots);
writeRows([...commitLog.rows, {
  type: 'complete', publishedCommit: published.commit.id, publishedEdits: published.commit.edits,
  retryVerified: true, reopenedRoots: stored.roots.length,
}]);
console.log(`${profile} verified ordered changes, a duplicate retry, a same-property conflict, and all ${stored.roots.length} roots after publication.`);
