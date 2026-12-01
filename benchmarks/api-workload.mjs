import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { appendFileSync, writeFileSync } from 'node:fs';
import { setTimeout as delay } from 'node:timers/promises';

const [origin, profile, file, rootsString, depthString] = process.argv.slice(2);
const roots = Number(rootsString);
const depth = Number(depthString);
assert.match(origin, /^http:\/\/127\.0\.0\.1:184[0-9]{2}$/);
assert.ok(Number.isInteger(roots) && roots >= 16 && Number.isInteger(depth) && depth >= 32);
const seed = '5022026';
const branchCount = 12;
const page = '?limit=25';
const safe = encodeURIComponent;
const elapsed = start => Math.round((performance.now() - start) * 1e6);
const write = (type, fields) => appendFileSync(file, JSON.stringify({ type, profile, ...fields }) + '\n');
const record = (operation, nanos, firstParent = depth, branches = 1) =>
  write('sample', { scenario: 'rest', operation, depth: firstParent, branches, nanos });

async function request(path, body) {
  const response = await fetch(origin + '/api' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(180000),
  });
  assert.ok(response.ok, path + ' returned ' + response.status + ' ' + (response.ok ? '' : (await response.text()).slice(0, 280)));
  return await response.json();
}

async function time(operation, work, firstParent = depth, branches = 1) {
  const start = performance.now();
  const result = await work();
  record(operation, elapsed(start), firstParent, branches);
  return result;
}

async function sample(operation, work, n, firstParent = depth, branches = 1) {
  for (let index = -3; index < n; index++) {
    if (index < 0) await work();
    else await time(operation, work, firstParent, branches);
  }
}

async function job(kind, data) {
  const ack = await request('/experiments/generate-' + kind, data);
  for (let attempt = 0; attempt < 1800; attempt++) {
    const status = await request('/experiments/jobs/' + ack.id);
    if (status.status === 'COMPLETED') return status;
    assert.equal(status.status, 'RUNNING', status.error);
    await delay(100);
  }
  throw new Error('Workload exceeded the polling timeout');
}

assert.equal((await request('/experiments')).current.id, profile);
assert.deepEqual(await request('/repositories'), []);
writeFileSync(file, '');
const setup = await time('setup', () => request('/experiments/setup', {}), 0);
const repo = '/repositories/' + safe(setup.repository);
const main = repo + '/branches/' + safe(setup.branch.id);
const working = main + '/working-copy';
const seeded = await time('generate-roots-job',
  () => job('roots', { repository: setup.repository, branch: setup.branch.id, count: roots, seed }), 0);
assert.equal(seeded.completed, roots);
const generated = await time('generate-commits-job',
  () => job('commits', { repository: setup.repository, branch: setup.branch.id, count: depth, changes: 3, seed }), depth);
assert.deepEqual([generated.commits, generated.edits], [depth, depth * 3]);
const listed = await request(main + '/roots' + page);
const head = await request(working);
const rootKey = safe(listed.items[0].id);
const longHistory = (await request(main + '/commits?offset=0&limit=' + (depth + 2))).items;
assert.equal(longHistory.length, depth + 2);
const historical = (revision) => repo + '/commits/' + safe(revision.id) + '/roots/' + rootKey;
const selectedRoot = await request(working + '/roots/' + rootKey);
assert.equal(selectedRoot.tree.id, listed.items[0].id);
const details = await request(working + '/nodes/' + rootKey);
const property = details.properties.find(item => item.feature.name === 'shortDescription')?.feature
  ?? details.properties.find(item => item.feature.name === 'name')?.feature;
assert.ok(property);
assert.equal((await request(working + '/snapshot')).roots.length, roots + 4);

write('meta', { mode: 'rest', roots: roots + 4, depthGoal: depth, branchCount, seed });
await sample('committed-root-page', () => request(main + '/roots' + page), 32);
await sample('working-root-page', () => request(working + '/roots' + page), 32);
await sample('working-copy-snapshot', () => request(working + '/snapshot'), 20);
for (let index = 0; index < 16; index++) {
  const revision = longHistory[3 + index * Math.max(1, Math.floor((depth - 5) / 16))];
  const old = await time('historical-root-first-open', () => request(historical(revision)));
  assert.equal(old.tree.id, selectedRoot.tree.id);
}
const warmRevision = longHistory[1];
await sample('historical-root-cache-hit', () => request(historical(warmRevision)), 32);

async function publish(path, state, value) {
  const updated = await request(path + '/edits', {
    id: randomUUID(), epoch: state.epoch, revision: state.revision,
    edits: [{ kind: 'property', node: selectedRoot.tree.id, feature: property, value }],
  });
  assert.equal(updated.changes.length, 1);
  return request(path + '/commit', {
    epoch: updated.state.epoch, revision: updated.state.revision, head: updated.state.head, message: 'Benchmark UI edit',
  });
}
for (let index = 0; index < branchCount; index++) {
  const commit = index % 2 === 0 ? longHistory[depth - 1].id : head.head;
  const fork = await time('fork', () => request(repo + '/branches', { name: 'rest-topic-' + index, commit }), depth, index + 1);
  assert.equal(fork.head, commit);
  const path = repo + '/branches/' + safe(fork.id) + '/working-copy';
  const state = await time('topic-first-open', () => request(path), depth, index + 2);
  assert.equal(state.head, commit);
  const result = await publish(path, state, 'REST branch property ' + index);
  assert.notEqual(result.state.head, state.head);
}
assert.equal((await request(repo + '/branches')).length, branchCount + 1);

let state = await request(working);
for (let index = -3; index < 32; index++) {
  const work = () => publish(working, state, 'REST direct property ' + index);
  const result = index < 0 ? await work() : await time('edit-and-commit', work, depth + index, branchCount + 1);
  state = result.state;
}
const tip = await request(working + '/roots/' + rootKey);
assert.equal(tip.tree.properties.find(item => item.feature.id === property.id)?.value, 'REST direct property 31');
const started = performance.now();
const clients = 4, requests = 16;
const cycles = await Promise.all(Array.from({ length: clients }, async () => {
  const samples = [];
  for (let i = 0; i < requests; i++) {
    const start = performance.now();
    await request(main + '/roots' + page);
    samples.push(elapsed(start));
  }
  return samples;
}));
const nanos = elapsed(started);
for (const value of cycles.flat()) record('concurrent-root-page', value, depth + 35, branchCount + 1);
write('throughput', { scenario: 'rest', operation: 'root-page', clients, requests: clients * requests, nanos });
write('complete', { mode: 'rest', depth });
console.log(profile + ' REST complete with ' + (roots + 4) + ' roots, ' + depth + ' generated commits, and ' + branchCount + ' edited branches');
