import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';

const editor = process.env.TESTBED_TEST_EDITOR ?? 'http://127.0.0.1:8080';
const inspector = process.env.TESTBED_TEST_INSPECTOR ?? 'http://127.0.0.1:8081';
const stateFile = process.env.TESTBED_TEST_STATE ?? 'build/acceptance-restart.json';
const editLog = '/tables/working_copy_edit_log/rows';

async function request(host, path, { method = 'GET', body, status = 200 } = {}) {
  const response = await fetch(`${host}/api${path}`, { method, body: body === undefined ? undefined : JSON.stringify(body),
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' }, signal: AbortSignal.timeout(120_000) });
  const payload = await response.json();
  assert.equal(response.status, status, `${method} ${path}: ${JSON.stringify(payload).slice(0, 1000)}`);
  return payload;
}

const get = (path, status) => request(editor, path, { status });
const post = (path, body = {}, status) => request(editor, path, { method: 'POST', body, status });
const inspect = (path, status) => request(inspector, path, { status });
const record = (path, status) => request(inspector, path, { method: 'POST', body: {}, status });
const key = encodeURIComponent;
const node = (path, id) => get(`${path}/nodes/${key(id)}`);
const tree = (path, id) => get(`${path}/roots/${key(id)}`);
const property = (value, feature) => value.properties.find(item => item.feature.name === feature);
const child = (value, role) => value.children.find(item => item.role.name === role);
const reference = (value, feature) => value.references.find(item => item.feature.name === feature);
const edit = (kind, fields) => ({ kind, ...fields });
const publish = (path, state, message) => post(`${path}/commit`, { epoch: state.epoch, revision: state.revision, head: state.head, message });
const batch = (state, edits) => ({ id: randomUUID(), epoch: state.epoch, revision: state.revision, edits });
const send = (path, state, edits) => post(`${path}/edits`, batch(state, edits));

function walk(root) { return [root, ...root.children.flatMap(item => walk(item.node))]; }

async function pages(path) {
  const result = [];
  for (let offset = 0; ; offset += 250) {
    const page = await get(`${path}?limit=250&offset=${offset}`);
    result.push(...page.items);
    if (!page.more) return result;
  }
}

async function job(kind, values) {
  const acknowledged = await post(`/experiments/generate-${kind}`, values);
  const started = Date.now();
  for (;;) {
    const progress = await get(`/experiments/jobs/${acknowledged.id}`);
    if (progress.status !== 'RUNNING') {
      assert.equal(progress.status, 'COMPLETED', `${kind} at ${progress.completed}/${progress.total}: ${progress.error}`);
      console.log(`${kind} workload: ${progress.completed} completed, ${progress.commits} commits, ${progress.edits} edits (${Date.now() - started} ms)`);
      return progress;
    }
    if (Date.now() - started > 240_000) throw new Error('Workload timed out');
    await delay(250);
  }
}

async function exercise() {
  // Use a disposable PostgreSQL database. Project data and recordings are cleared at entry.
  await post('/experiments/clear');
  assert.deepEqual(await get('/repositories'), []);
  assert.deepEqual((await inspect('/recordings')).items, []);
  assert.equal(await inspect('/recordings/active'), null);
  const setup = await post('/experiments/setup');
  assert.deepEqual(await post('/experiments/setup'), setup);
  const repository = setup.repository;
  const branch = setup.branch.id;
  const base = `/repositories/${repository}`;
  const onBranch = `${base}/branches/${branch}`;
  const onDraft = `${onBranch}/working-copy`;
  const initial = `${base}/commits/${setup.branch.head}`;
  const snapshot = await get(`${onDraft}/snapshot`);
  assert.equal(snapshot.roots.length, 4);
  const ids = snapshot.roots.flatMap(root => walk(root.tree).map(node => node.id));
  assert.equal(new Set(ids).size, ids.length);
  assert.deepEqual((await get(`${onBranch}/roots`)).items, (await get(`${initial}/roots`)).items);
  const root = snapshot.roots.find(root => property(root.tree, 'name').value === 'Regular').tree;
  const other = snapshot.roots.find(root => property(root.tree, 'name').value === 'LowPay').tree;
  const name = property(root, 'name').feature;
  const rename = edit('property', { node: root.id, feature: name, value: 'Regular acceptance' });
  const badId = edit('remove', { node: '7777777777777' });
  await post(`${onDraft}/edits`, { id: randomUUID(), epoch: snapshot.state.epoch, edits: [rename] }, 400);
  await post(`${onDraft}/edits`, { id: randomUUID(), epoch: snapshot.state.epoch, revision: 0 }, 400);
  await post(`${onDraft}/edits`, batch(snapshot.state, [rename, badId]), 400);
  assert.deepEqual(await get(`${onDraft}/snapshot`), snapshot);
  const command = batch(snapshot.state, [rename]);
  const accepted = await post(`${onDraft}/edits`, command);
  assert.deepEqual(await post(`${onDraft}/edits`, command), accepted);
  assert.equal(accepted.changes.length, 1);
  assert.equal(accepted.state.revision, snapshot.state.revision + 1);
  await post(`${onDraft}/edits`, batch(snapshot.state, [rename]), 409);
  await post(`${onDraft}/edits`, { ...command, edits: [badId] }, 409);
  const logTable = (await inspect('/tables')).find(table => table.name === 'working_copy_edit_log');
  assert.equal(logTable?.liveOnly, true);
  assert.deepEqual(logTable.primaryKey, ['epoch', 'batch_id']);
  const logRows = (await inspect(`${editLog}?sort=recorded_at&direction=desc`)).items;
  assert.equal(logRows.length, 1);
  assert.equal(logRows[0].batch_id, command.id);
  assert.equal(logRows[0].branch_id, branch);
  assert.deepEqual(logRows[0].applied_edits, accepted.changes);
  const feed = await get(`${onDraft}/changes?epoch=${snapshot.state.epoch}&since=${snapshot.state.revision}`);
  assert.deepEqual(feed.batches, [accepted]);
  await post('/experiments/generate-roots', { repository, branch, count: 1 }, 409);
  console.log('Setup, rejected batch rollback, idempotent retries, and feed passed');

  const evt = child(root, 'event').node;
  const type = reference(await node(onDraft, evt.id), 'type');
  assert.equal(type.label, 'USAGE');
  const targets = await get(`${onDraft}/nodes/${evt.id}/targets?ref=${key(type.feature.id)}`);
  const tax = targets.find(item => item.label === 'TAX').target;
  let result = await send(onDraft, accepted.state, [edit('reference', { node: evt.id, feature: type.feature, target: tax })]);
  assert.equal(reference(await node(onDraft, evt.id), 'type').label, 'TAX');

  const value = child(root, 'value');
  const valueRefs = walk(root).filter(item => item.references.some(ref => ref.target.node === value.node.id && ref.target.model === null));
  assert.ok(valueRefs.length > 0);
  const peerRole = child(other, 'value');
  result = await send(onDraft, result.state, [edit('move', { node: value.node.id, parent: other.id, feature: peerRole.role, before: peerRole.node.id })]);
  assert.equal(child((await tree(onDraft, other.id)).tree, 'value').node.id, value.node.id);
  assert.equal(reference(await node(onDraft, valueRefs[0].id), 'value').resolved, true);
  result = await send(onDraft, result.state, [edit('remove', { node: value.node.id })]);
  const unresolved = reference(await node(onDraft, valueRefs[0].id), 'value');
  assert.equal(unresolved.resolved, false);
  assert.equal(unresolved.target.node, value.node.id);
  const role = (await node(onDraft, root.id)).children.find(item => item.role.name === 'value');
  result = await send(onDraft, result.state, [edit('createChild', { parent: root.id, feature: role.role, tree: { concept: role.concepts[0] } })]);
  const added = result.changes[0].tree.id;
  assert.ok(walk((await tree(onDraft, root.id)).tree).find(item => item.id === added));
  result = await send(onDraft, result.state, [edit('remove', { node: added }), edit('folder', { node: root.id, folder: 'Verified/Plans' })]);
  const expected = await tree(onDraft, root.id);

  const recording = await record('/recordings/start');
  await record('/recordings/start', 409);
  const published = await publish(onDraft, result.state, 'Acceptance Agreement changes');
  assert.equal(published.state.pendingEdits, 0);
  const stopped = await record(`/recordings/${recording.id}/stop`);
  assert.equal(stopped.state, 'NOT ACTIVE');
  const changes = (await inspect(`/recordings/${recording.id}/events?limit=250`)).items;
  assert.ok(changes.some(row => row.table === 'commits' && row.operation === 'INSERT' && row.after.id === published.commit.id));
  assert.equal(new Set(changes.map(row => row.transaction)).size, 1);
  assert.deepEqual(changes.map(item => item.event), changes.map(item => item.event).toSorted((a, b) => a - b));
  const committed = `${base}/commits/${published.commit.id}`;
  assert.deepEqual(await tree(committed, root.id), expected);
  assert.deepEqual(await tree(onBranch, root.id), expected);
  assert.equal(reference(await node(committed, valueRefs[0].id), 'value').target.node, value.node.id);
  await post(`${committed}/edits`, batch(result.state, [rename]), 404);
  console.log('Agreement reference scopes, cross-root resolution, unresolved identity, and commit recording passed');

  const fork = await post(`${base}/branches`, { name: 'review-earlier', commit: setup.branch.head });
  const forkPath = `${base}/branches/${fork.id}`;
  const forkDraft = `${forkPath}/working-copy`;
  assert.equal((await node(forkDraft, root.id)).label, 'Regular');
  const changed = await send(forkDraft, await get(forkDraft), [edit('property', { node: root.id, feature: name, value: 'Review branch' })]);
  await request(editor, `${forkPath}?head=${fork.head}`, { method: 'DELETE', status: 409 });
  const forkCommit = await publish(forkDraft, changed.state, 'Independent review edit');
  await request(editor, `${forkPath}?head=${forkCommit.commit.id}`, { method: 'DELETE' });
  await get(forkDraft, 404);
  assert.deepEqual(await tree(onBranch, root.id), expected);
  assert.equal((await get(`${onBranch}/commits`)).items.length, 2);
  assert.equal((await inspect(`/recordings/${recording.id}/events?limit=250`)).items.length, changes.length);
  console.log('Historical fork, independent edits, branch deletion, and writes after Stop passed');

  const bulk = await job('roots', { repository, branch, count: 5000 });
  assert.equal(bulk.commits, 1);
  assert.equal(bulk.edits, 5000);
  const roots = await pages(`${onDraft}/roots`);
  assert.equal(roots.length, 5004);
  assert.equal(new Set(roots.map(item => item.id)).size, roots.length);
  const bulkHead = (await get(onDraft)).head;
  const committedBulk = `${base}/commits/${bulkHead}`;
  assert.equal((await pages(`${committedBulk}/roots`)).length, roots.length);
  assert.equal((await tree(onDraft, roots.at(-1).id)).tree.id, roots.at(-1).id);
  await job('commits', { repository, branch, count: 3, changes: 9, seed: '20261126' });
  const log = (await get(`${onBranch}/commits?limit=10`)).items;
  assert.deepEqual(log.slice(0, 4).map(item => item.edits), [9, 9, 9, 5000]);
  assert.equal(log.length, 6);
  for (let i = 0; i < 3; i++) {
    const from = new Map((await pages(`${base}/commits/${log[i].parent}/roots`)).map(item => [item.id, item.label]));
    const to = await pages(`${base}/commits/${log[i].id}/roots`);
    assert.equal(to.filter(item => from.get(item.id) !== item.label).length, 9);
  }
  const finalState = await get(onDraft);
  const finalRoot = await tree(onDraft, root.id);
  await writeFile(stateFile, JSON.stringify({ base, onBranch, onDraft, committed, root: root.id, expected, finalRoot, finalState, recording: recording.id }));
  console.log('Verified 5,004 paged roots, one bulk root commit, and nine distinct edits in each of three commits');
}

async function verifyRestart() {
  const expected = JSON.parse(await readFile(stateFile, 'utf8'));
  const restored = await get(expected.onDraft);
  assert.notEqual(restored.epoch, expected.finalState.epoch);
  assert.equal(restored.head, expected.finalState.head);
  assert.equal(restored.pendingEdits, 0);
  assert.deepEqual(await tree(expected.committed, expected.root), expected.expected);
  assert.deepEqual(await tree(expected.onDraft, expected.root), expected.finalRoot);
  assert.equal((await inspect(`/recordings/${expected.recording}`)).state, 'NOT ACTIVE');
  assert.equal((await inspect(`${editLog}?limit=1`)).items.length, 1);
  const session = await record('/recordings/start');
  await post(`${expected.base}/branches`, { name: 'Clear Database check', commit: restored.head });
  assert.ok((await inspect(`/recordings/${session.id}/events`)).items.some(event => event.operation === 'INSERT'));
  const cleared = await post('/experiments/clear');
  assert.equal(cleared.deletedRepositories, 1);
  assert.deepEqual(await get('/repositories'), []);
  await get(expected.onDraft, 404);
  assert.deepEqual((await inspect('/recordings')).items, []);
  assert.equal(await inspect('/recordings/active'), null);
  assert.deepEqual((await inspect(editLog)).items, []);
  await inspect(`/recordings/${expected.recording}/rows?table=repositories`, 404);
  await inspect(`/recordings/${session.id}/events`, 404);
  for (const table of (await inspect('/tables')).filter(item => item.changes)) {
    assert.deepEqual((await inspect(`/tables/${table.name}/rows`)).items, []);
  }
  const next = await record('/recordings/start');
  assert.ok(next.id > session.id);
  await post('/experiments/setup');
  assert.equal((await get('/repositories')).length, 1);
  await record(`/recordings/${next.id}/stop`);
  assert.ok((await inspect(`/recordings/${next.id}/counts`)).some(item => item.table === 'repositories' && item.operation === 'INSERT'));
  console.log('Backend restart, immutable tree order and identities, full database and recording reset, and setup recovery passed');
}

if (process.argv.includes('--verify-restart')) await verifyRestart();
else if (process.argv.includes('--reset-disposable-database')) await exercise();
else throw new Error('Pass --reset-disposable-database for the suite or --verify-restart after restarting the test backend.');
