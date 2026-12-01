import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';

const [editor] = process.argv.slice(2);
assert.ok(editor && new URL(editor).hostname === '127.0.0.1', 'Pass the URL of a disposable editor with an empty database.');

async function request(path, body, status = 200) {
  const response = await fetch(`${editor}/api${path}`, {
    method: body === undefined ? 'GET' : 'POST', signal: AbortSignal.timeout(30_000),
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const result = await response.json();
  assert.equal(response.status, status, `${path} ${JSON.stringify(result).slice(0, 1200)}`);
  return result;
}

const key = encodeURIComponent;
const token = ({ epoch, revision, head }) => ({ epoch, revision, head });
const name = node => node.properties.find(property => property.feature.name === 'name');
const rename = (node, value) => ({ kind: 'property', node: node.id, feature: name(node).feature, value });
const send = (draft, state, edits) => request(`${draft}/edits`, { id: randomUUID(), ...token(state), edits });
const publish = (draft, state, message) => request(`${draft}/commit`, { ...token(state), message });

assert.deepEqual(await request('/repositories'), [], 'Use an empty disposable database.');
const { repository, branch: main } = await request('/experiments/setup', {});
const base = `/repositories/${key(repository)}`;
const onBranch = branch => `${base}/branches/${key(branch.id)}`;
const onDraft = branch => `${onBranch(branch)}/working-copy`;
const fork = (name, commit) => request(`${base}/branches`, { name, commit });
const merge = (target, state, source, sourceHead, status) => request(`${onBranch(target)}/merge`,
  { ...token(state), source: source.id, sourceHead, message: `Merge ${source.name}` }, status);
const details = (root, { before, after, target }) => request(`${base}/merge-details/${key(root)}?${new URLSearchParams({
  before, after, ...(target ? { target } : {}),
})}`);

const initial = await request(`${onDraft(main)}/snapshot`);
const roots = new Map(initial.roots.map(({ tree }) => [name(tree).value, tree]));
const regular = roots.get('Regular');
const lowPay = roots.get('LowPay');
const removed = roots.get('Regular 3');
const mainOnly = roots.get('LowPay 4');
const event = regular.children.find(child => child.role.name === 'event').node;
const value = regular.children.find(child => child.role.name === 'value').node;
const type = event.references.find(reference => reference.feature.name === 'type');
const feature = await fork('work/feature', main.head);
const source = onDraft(feature);
const types = await request(`${source}/nodes/${key(event.id)}/targets?ref=${key(type.feature.id)}`);
const tax = types.find(choice => choice.label === 'TAX').target;
const valueRole = (await request(`${source}/nodes/${key(regular.id)}`)).children.find(item => item.role.name === 'value');
const incoming = await send(source, await request(source), [
  { kind: 'copyPlan', node: 'LowPay', value: 'New from feature', folder: 'New plans' },
  { kind: 'remove', node: removed.id },
  { kind: 'remove', node: value.id },
  { kind: 'createChild', parent: regular.id, feature: valueRole.role, tree: { concept: valueRole.concepts[0] } },
  { kind: 'reference', node: event.id, feature: type.feature, target: tax },
  { kind: 'folder', node: lowPay.id, folder: 'Moved plans' },
]);
const added = incoming.changes[0].node;
const addedChild = incoming.changes.find(edit => edit.kind === 'add' && edit.parent === regular.id).node;
const theirs = await publish(source, incoming.state, 'Add, remove, and edit plans');
const target = onDraft(main);
const pending = await send(target, initial.state, [rename(mainOnly, 'Target only')]);
assert.match((await merge(main, pending.state, feature, theirs.commit.id, 409)).error, /pending changes/i);
const ours = await publish(target, pending.state, 'Target-only rename');
assert.match((await merge(main, ours.state, feature, main.head, 409)).error, /source branch head changed/i);
await merge(main, initial.state, feature, theirs.commit.id, 409);

const merged = await merge(main, ours.state, feature, theirs.commit.id);
assert.deepEqual(merged.commit.parents, [ours.commit.id, theirs.commit.id]);
assert.equal((await request(target)).head, merged.commit.id);
assert.equal((await request(source)).head, theirs.commit.id);
assert.deepEqual([merged.report.status, merged.report.before, merged.report.after, merged.report.target, merged.report.conflicts],
  ['merged', ours.commit.id, merged.commit.id, null, []]);
assert.deepEqual(new Map(merged.report.roots.map(({ root, kind }) => [root.id, kind])),
  new Map([[added, 'added'], [removed.id, 'deleted'], [regular.id, 'modified'], [lowPay.id, 'modified']]));
const modifiedNodes = await details(regular.id, merged.report);
assert.ok(modifiedNodes.some(node => node.id === addedChild && node.kind === 'added'));
assert.ok(modifiedNodes.some(node => node.id === value.id && node.kind === 'deleted'));
const reference = modifiedNodes.find(node => node.id === event.id).fields.find(field => field.kind === 'Reference' && field.name === 'type');
assert.deepEqual([reference.before, reference.after], [type.target, tax]);
for (const [root, kind] of [[added, 'added'], [removed.id, 'deleted']]) {
  const nodes = await details(root, merged.report);
  assert.ok(nodes.some(node => node.id === root) && nodes.every(node => node.kind === kind));
}
const folder = (await details(lowPay.id, merged.report))[0].fields.find(field => field.name === 'Folder');
assert.equal(folder.after, 'Moved plans');
const already = await merge(main, merged.state, feature, theirs.commit.id);
assert.deepEqual([already.report.status, already.commit.id, already.report.roots], ['already-merged', merged.commit.id, []]);

const conflicting = await fork('work/conflict', merged.commit.id);
const other = onDraft(conflicting);
const sourceEdits = await send(other, await request(other), [rename(regular, 'Source name'),
  { kind: 'folder', node: lowPay.id, folder: 'Independent incoming folder' }]);
const sourceConflict = await publish(other, sourceEdits.state, 'Conflicting source name and independent folder');
const targetEdits = await send(target, merged.state, [rename(regular, 'Target name')]);
const targetConflict = await publish(target, targetEdits.state, 'Conflicting target name');
const { report } = await merge(main, targetConflict.state, conflicting, sourceConflict.commit.id, 409);
assert.deepEqual([report.status, report.before, report.after, report.target],
  ['conflicted', merged.commit.id, sourceConflict.commit.id, targetConflict.commit.id]);
assert.ok(report.conflicts.length > 0 && report.conflicts.every(issue => issue.root === regular.id));
assert.deepEqual(new Map(report.roots.map(({ root, kind }) => [root.id, kind])), new Map([[regular.id, 'modified'], [lowPay.id, 'modified']]));
const node = (await details(regular.id, report)).find(node => node.id === regular.id);
const property = node.fields.find(field => field.name === 'name');
assert.deepEqual([property.before, property.target, property.after], ['Regular', 'Target name', 'Source name']);
assert.equal((await request(`${target}/roots/${key(lowPay.id)}`)).folder, 'Moved plans');
assert.equal((await request(target)).head, targetConflict.commit.id);
assert.equal((await request(other)).head, sourceConflict.commit.id);
assert.equal((await request(`${onBranch(main)}/commits`)).items[0].id, targetConflict.commit.id);

const deleting = await fork('work/delete', targetConflict.commit.id);
const deletionDraft = onDraft(deleting);
const deletion = await send(deletionDraft, await request(deletionDraft), [{ kind: 'remove', node: regular.id }]);
const deletionHead = await publish(deletionDraft, deletion.state, 'Delete a plan');
const retargeted = await send(target, targetConflict.state, [
  { kind: 'reference', node: event.id, feature: type.feature, target: type.target },
]);
const kept = await publish(target, retargeted.state, 'Retarget a node in the plan');
const deleteConflict = (await merge(main, kept.state, deleting, deletionHead.commit.id, 409)).report;
assert.equal(deleteConflict.status, 'conflicted');
assert.ok(deleteConflict.conflicts.some(issue => issue.root === regular.id));
assert.ok(deleteConflict.roots.some(({ root, kind }) => root.id === regular.id && kind === 'deleted'));
const presence = (await details(regular.id, deleteConflict)).find(node => node.id === regular.id).fields.find(field => field.name === 'Presence');
assert.deepEqual([presence.before, presence.target, presence.after], ['Present', 'Present', null]);
assert.equal((await request(target)).head, kept.commit.id);

const current = (await request('/experiments')).current;
console.log(`${current.name}: merge report, node diff, stale request rejection, and conflict rollback passed.`);
