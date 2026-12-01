import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';

const editor = process.env.TESTBED_TEST_EDITOR ?? 'http://127.0.0.1:18090';
const inspector = process.env.TESTBED_TEST_INSPECTOR ?? 'http://127.0.0.1:18091';
const stateFile = process.env.TESTBED_TEST_STATE ?? 'build/dolt-acceptance/restart.json';
const editLog = '/tables/working_copy_edit_log/rows';

async function request(host, path, status = 200, body, method = body === undefined ? 'GET' : 'POST') {
  const response = await fetch(`${host}/api${path}`, {
    method, signal: AbortSignal.timeout(30_000),
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const result = await response.json();
  assert.equal(response.status, status, `${method} ${path} ${JSON.stringify(result).slice(0, 1000)}`);
  return result;
}

const get = (path, status) => request(editor, path, status);
const post = (path, body = {}, status) => request(editor, path, status, body);
const inspect = (path, status) => request(inspector, path, status);
const record = (path, body = {}) => request(inspector, path, 200, body);
const key = encodeURIComponent;
const token = ({ epoch, revision, head }) => ({ epoch, revision, head });
const name = tree => tree.properties.find(property => property.feature.name === 'name');

async function rename(path, root, value) {
  const state = await get(path);
  const accepted = await post(`${path}/edits`, { ...token(state), id: randomUUID(),
    edits: [{ kind: 'property', node: root.id, feature: name(root).feature, value }] });
  assert.equal(accepted.state.pendingEdits, 1);
  return accepted.state;
}

const publish = (path, state, message) => post(`${path}/commit`, { ...token(state), message });
const merge = (path, target, branch, sourceHead, status) => post(`${path}/merge`,
  { ...token(target), source: branch, sourceHead, message: `Merge ${branch}` }, status);

async function exercise() {
  await post('/experiments/clear');
  const bootRecord = await record('/recordings/start', { branch: 'main' });
  const setup = await post('/experiments/setup');
  assert.deepEqual(await post('/experiments/setup'), setup);
  await record(`/recordings/${bootRecord.id}/stop`);
  assert.deepEqual((await inspect(`/recordings/${bootRecord.id}/counts`)).map(({ table, operation, rows }) => [table, operation, rows]),
    [['repositories', 'INSERT', 1], ['roots', 'INSERT', 4]]);

  const base = `/repositories/${setup.repository}`;
  const initial = `${base}/commits/${setup.branch.head}`;
  assert.deepEqual((await get(initial)).parents, []);
  await get(`${base}/commits/${'0'.repeat(32)}`, 404);
  const main = `${base}/branches/main`;
  const mainDraft = `${main}/working-copy`;
  const original = await get(`${mainDraft}/snapshot`);
  assert.equal(original.roots.length, 4);
  const [a, b] = original.roots.map(root => root.tree);
  const feature = await post(`${base}/branches`, { name: 'work/feature', commit: setup.branch.head });
  assert.equal(feature.head, setup.branch.head);
  const fork = `${base}/branches/${key(feature.id)}`;
  const forkDraft = `${fork}/working-copy`;
  assert.deepEqual((await get(`${fork}/roots`)).items, (await get(`${initial}/roots`)).items);

  const recording = await record('/recordings/start', { branch: 'main' });
  assert.equal(recording.branch, 'main');
  const rows = branch => inspect(`/tables/roots/rows?branch=${key(branch)}`);
  const draft = await rename(forkDraft, b, 'Feature payload');
  assert.equal((await rows(feature.id)).items.find(row => row.root_id === b.id).label, name(b).value);
  const logTable = (await inspect('/tables')).find(table => table.name === 'working_copy_edit_log');
  assert.equal(logTable?.liveOnly, true);
  const logRows = (await inspect(`${editLog}?branch=main&sort=applied_edits`)).items;
  assert.equal(logRows.length, 1);
  assert.equal(logRows[0].branch_id, feature.id);
  assert.equal(logRows[0].submitted_edits[0].value, 'Feature payload');
  assert.equal(logRows[0].applied_edits[0].node, b.id);
  await inspect(`/recordings/${recording.id}/rows?table=working_copy_edit_log`, 404);
  const theirs = await publish(forkDraft, draft, 'Change feature root');
  assert.equal(theirs.commit.edits, 1);
  assert.deepEqual(await inspect(`/recordings/${recording.id}/counts`), []);
  assert.equal((await rows('main')).items.find(row => row.root_id === b.id).label, name(b).value);
  const pending = await rename(mainDraft, a, 'Main payload');
  await merge(main, pending, feature.id, theirs.commit.id, 409);
  const ours = await publish(mainDraft, pending, 'Change main root');
  await merge(main, ours.state, feature.id, setup.branch.head, 409);
  const merged = await merge(main, ours.state, feature.id, theirs.commit.id);
  assert.deepEqual(merged.commit.parents, [ours.commit.id, theirs.commit.id]);
  assert.equal(merged.state.pendingEdits, 0);
  const current = (await rows('main')).items;
  assert.equal(current.find(row => row.root_id === a.id).label, 'Main payload');
  assert.equal(current.find(row => row.root_id === b.id).label, 'Feature payload');
  assert.equal(name((await get(`${initial}/roots/${key(b.id)}`)).tree).value, name(b).value);
  assert.equal(name((await get(`${mainDraft}/roots/${key(b.id)}`)).tree).value, 'Feature payload');
  assert.equal((await merge(main, merged.state, feature.id, theirs.commit.id)).state.head, merged.commit.id);
  const history = (await get(`${main}/commits`)).items;
  assert.equal(history[0].id, merged.commit.id);
  assert.ok(history.some(commit => commit.id === theirs.commit.id));
  const ancestors = (await inspect('/tables/dolt_commit_ancestors/rows')).items
    .filter(row => row.commit_hash === merged.commit.id);
  assert.deepEqual(ancestors.map(row => row.parent_hash), [ours.commit.id, theirs.commit.id]);

  const stopped = await record(`/recordings/${recording.id}/stop`);
  assert.equal(stopped.state, 'NOT ACTIVE');
  const captured = `/recordings/${recording.id}`;
  assert.deepEqual(await inspect(`${captured}/counts`), [{ table: 'roots', operation: 'UPDATE', rows: 2 }]);
  const all = (await inspect(`${captured}/rows?table=roots`)).items;
  const value = item => item.change?.after ?? item.row;
  assert.deepEqual(all.map(item => value(item).root_id), current.map(row => row.root_id));
  assert.equal(all.filter(item => item.change === null).length, 2);
  const changed = (await inspect(`${captured}/rows?table=roots&operation=CHANGED&sort=label&direction=desc`)).items;
  assert.deepEqual(changed.map(item => value(item).label), ['Main payload', 'Feature payload']);
  assert.deepEqual(changed.map(item => item.change.transaction), [ours.commit.id, merged.commit.id]);
  assert.equal(changed[0].change.before.label, name(a).value);
  assert.equal(name(changed[0].change.after.tree).value, 'Main payload');
  const sorted = (await inspect(`${captured}/rows?table=roots&sort=label&direction=desc`)).items;
  assert.deepEqual(sorted.map(item => value(item).label), current.map(row => row.label).sort().reverse());
  const firstTree = await inspect(`${captured}/rows?table=roots&sort=tree&limit=1`);
  const treePage = await inspect(`${captured}/rows?table=roots&sort=tree&offset=1&limit=3`);
  assert.equal(new Set([...firstTree.items, ...treePage.items].map(item => value(item).root_id)).size, 4);
  const tables = await inspect('/tables');
  assert.ok(tables.every(table => !table.name.startsWith('rec_') && !['commit_roots', 'testbed_recordings'].includes(table.name)));
  await inspect('/tables/testbed_recordings/rows', 404);
  await inspect(captured + '/rows?table=testbed_recordings', 404);
  const fk = tables.find(table => table.name === 'roots').foreignKeys[0];
  assert.equal(fk.targetTable, 'repositories');
  const linked = await inspect(`/tables/${fk.targetTable}/rows?key=${key(JSON.stringify({ id: setup.repository }))}`);
  assert.equal(linked.items.length, 1);

  const conflict = await post(`${base}/branches`, { name: 'conflict', commit: merged.commit.id });
  const conflictBranch = `${base}/branches/${conflict.id}`;
  const conflictDraft = `${conflictBranch}/working-copy`;
  const featureRecord = await record('/recordings/start', { branch: conflict.id });
  const conflictHead = await publish(conflictDraft, await rename(conflictDraft, a, 'Conflict source'), 'Conflicting source');
  const target = await publish(mainDraft, await rename(mainDraft, a, 'Conflict target'), 'Conflicting target');
  await merge(main, target.state, conflict.id, conflictHead.commit.id, 409);
  assert.equal((await get(mainDraft)).head, target.commit.id);
  assert.equal((await rows('main')).items.find(row => row.root_id === a.id).label, 'Conflict target');
  const clean = await publish(mainDraft, await rename(mainDraft, b, 'After failed merge'), 'Publish after rollback');
  const removeQuery = new URLSearchParams({ head: conflictHead.commit.id });
  await request(editor, `${conflictBranch}?${removeQuery}`, 200, undefined, 'DELETE');
  assert.equal((await inspect(`/recordings/${featureRecord.id}`)).state, 'NOT ACTIVE');
  assert.equal((await inspect(`/recordings/${featureRecord.id}/events`)).items[0].transaction, conflictHead.commit.id);

  const removeRecord = await record('/recordings/start');
  const inserted = await post(`${mainDraft}/edits`, { ...token(clean.state), id: randomUUID(),
    edits: [{ kind: 'copyPlan', node: 'Regular', value: 'Temporary root', folder: 'Temporary' }] });
  const rootId = inserted.changes[0].node;
  const afterInsert = await publish(mainDraft, inserted.state, 'Add a recorded root');
  const removed = await post(`${mainDraft}/edits`, { ...token(afterInsert.state), id: randomUUID(),
    edits: [{ kind: 'remove', node: rootId }] });
  const afterRemove = await publish(mainDraft, removed.state, 'Delete the recorded root');
  await record(`/recordings/${removeRecord.id}/stop`);
  const rowKey = key(JSON.stringify({ repo_id: setup.repository, root_id: rootId }));
  const removeRows = await inspect(`/recordings/${removeRecord.id}/rows?table=roots&operation=CHANGED&key=${rowKey}`);
  assert.deepEqual(removeRows.items.map(item => item.change.operation), ['INSERT', 'DELETE']);
  assert.equal(removeRows.items[1].change.before.label, 'Temporary root');
  await checkCrossRootMerge(base, afterRemove.commit.id, a, b, original.roots[2].tree);

  await writeFile(stateFile, JSON.stringify({ repository: setup.repository, main, captured, head: afterRemove.commit.id,
    featureRecord: featureRecord.id }));
  console.log('Dolt historical reads, fork, two-parent merge, merge rollback, recording, ordering, and key links passed.');
}

async function checkCrossRootMerge(base, head, origin, leftRoot, rightRoot) {
  const value = tree => tree.children.find(item => item.role.name === 'value');
  const moved = value(origin).node.id;
  const publishMove = async (name, target) => {
    const branch = await post(`${base}/branches`, { name, commit: head });
    const path = `${base}/branches/${branch.id}`;
    const draft = `${path}/working-copy`;
    const state = await get(draft);
    const accepted = await post(`${draft}/edits`, { ...token(state), id: randomUUID(),
      edits: [{ kind: 'move', node: moved, parent: target.id, feature: value(target).role, before: value(target).node.id }] });
    return { branch, path, draft, ...await publish(draft, accepted.state, `Move value to ${name}`) };
  };
  const left = await publishMove('identity-left', leftRoot);
  const right = await publishMove('identity-right', rightRoot);
  const rejected = await merge(left.path, left.state, right.branch.id, right.commit.id, 409);
  assert.match(rejected.error, /duplicate identity/i);
  assert.equal((await get(left.draft)).head, left.commit.id);
  await publish(left.draft, await rename(left.draft, leftRoot, 'Publish after rejected identity merge'), 'Verify merge rollback');
}

async function verifyRestart() {
  const saved = JSON.parse(await readFile(stateFile, 'utf8'));
  assert.equal((await get(`${saved.main}/working-copy`)).head, saved.head);
  assert.equal((await inspect(`${saved.captured}/events`)).items.length, 2);
  assert.equal((await inspect(`/recordings/${saved.featureRecord}/events`)).items.length, 1);
  assert.equal((await inspect(`${editLog}?limit=1`)).items.length, 1);
  assert.equal((await post('/experiments/clear')).deletedRepositories, 1);
  assert.deepEqual(await get('/repositories'), []);
  assert.deepEqual((await inspect('/recordings')).items, []);
  assert.deepEqual(await inspect('/branches'), ['main']);
  assert.equal(await inspect('/recordings/active'), null);
  assert.deepEqual((await inspect(editLog)).items, []);
  assert.notEqual((await post('/experiments/setup')).repository, saved.repository);
  console.log('Dolt commits and recordings survived restart. Clear removed project data, branches, and recordings.');
}

const catalog = await get('/experiments');
assert.equal(catalog.current.backend, 'dolt');
assert.equal((await inspect('/experiments')).current.id, catalog.current.id);
if (process.argv.includes('--reset-disposable-database')) await exercise();
else if (process.argv.includes('--verify-restart-and-clear')) await verifyRestart();
else throw new Error('Use --reset-disposable-database or --verify-restart-and-clear on a disposable Dolt database.');
