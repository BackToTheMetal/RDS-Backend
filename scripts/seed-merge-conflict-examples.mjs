import { randomUUID } from 'node:crypto';

const editor = new URL(process.argv[2] ?? 'http://127.0.0.1:18090');
if (editor.protocol !== 'http:' || editor.hostname !== '127.0.0.1') {
  throw new Error('Pass the loopback URL of a Dolt editor.');
}

async function api(path, body) {
  const response = await fetch(`${editor.origin}/api${path}`, {
    method: body === undefined ? 'GET' : 'POST', signal: AbortSignal.timeout(20_000),
    headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const result = await response.json();
  if (!response.ok) throw new Error(result.error ?? `Request failed (${response.status}).`);
  return result;
}

const experiment = (await api('/experiments')).current;
if (experiment.id !== 'dolt') throw new Error('Use the Dolt experiment with whole-root storage for these examples.');
const repository = (await api('/repositories')).find(item => item.name === 'Agreement Demo');
if (!repository) throw new Error('Set up the default Agreement project in the Node Editor first.');
const repo = `/repositories/${encodeURIComponent(repository.id)}`;
const branches = await api(`${repo}/branches`);
const main = branches.find(branch => branch.name === 'main');
if (!main) throw new Error('The Agreement project needs its main branch.');

async function initialCommit() {
  for (let offset = 0; ; offset += 250) {
    const page = await api(`${repo}/branches/${encodeURIComponent(main.id)}/commits?limit=250&offset=${offset}`);
    const initial = page.items.find(commit => !commit.parents.length && commit.message === 'Initialize Agreement project');
    if (initial) return initial.id;
    if (!page.more) throw new Error('The initial Agreement commit was not found.');
  }
}

const base = await initialCommit();
const committed = `${repo}/commits/${base}`;
const regular = (await api(`${committed}/roots`)).items.find(root => root.label === 'Regular');
if (!regular) throw new Error('The initial Regular plan was not found.');
const { tree: plan } = await api(`${committed}/roots/${encodeURIComponent(regular.id)}`);
const planName = plan.properties.find(property => property.feature.name === 'name');
const event = plan.children.find(child => child.role.name === 'event')?.node;
const type = event?.references.find(reference => reference.feature.name === 'type');
const value = plan.children.find(child => child.role.name === 'value')?.node;
const quantities = value?.children.filter(child => child.role.name === 'quantity') ?? [];
if (!planName || !type || quantities.length < 2) throw new Error('The initial Regular plan is missing the example fields.');

async function exampleBranch(level, side, description, edits) {
  const name = `examples/${level}-${side}`;
  const message = `Merge example — ${description}`;
  const branch = branches.find(item => item.name === name) ?? await api(`${repo}/branches`, { name, commit: base });
  const path = `${repo}/branches/${encodeURIComponent(branch.id)}/working-copy`;
  const state = await api(path);
  if (state.busy || state.pendingEdits) throw new Error(`Finish the pending work on ${name} before seeding examples.`);
  if (state.head !== base) {
    const commit = await api(`${repo}/commits/${state.head}`);
    if (commit.message !== message || commit.parents.length !== 1 || commit.parents[0] !== base) {
      throw new Error(`${name} already has its own history. Choose another repository for the examples.`);
    }
    return branch.id;
  }
  const operations = typeof edits === 'function' ? await edits(path) : edits;
  const { state: updated } = await api(`${path}/edits`, { id: randomUUID(), epoch: state.epoch, revision: state.revision, edits: operations });
  await api(`${path}/commit`, { epoch: updated.epoch, revision: updated.revision, head: updated.head, message });
  return branch.id;
}

const rename = value => [{ kind: 'property', node: plan.id, feature: planName.feature, value }];
const retarget = label => async path => {
  const choices = await api(`${path}/nodes/${encodeURIComponent(event.id)}/targets?ref=${encodeURIComponent(type.feature.id)}`);
  const choice = choices.find(item => item.label === label);
  if (!choice) throw new Error(`Event type ${label} is outside the reference scope.`);
  return [{ kind: 'reference', node: event.id, feature: type.feature, target: choice.target }];
};

const [first, second] = quantities;
const examples = [
  ['property', 'Rename Regular to Standard Rate', rename('Standard Rate'), 'Rename Regular to Residential Rate', rename('Residential Rate')],
  ['reference', 'Change Event type to TAX', retarget('TAX'), 'Change Event type to SERVICE CALL', retarget('SERVICE CALL')],
  ['child', 'Remove the Value child', [{ kind: 'remove', node: value.id }], 'Swap the two quantities under Value', [
    { kind: 'move', node: second.node.id, parent: value.id, feature: second.role, before: first.node.id },
  ]],
];

for (const [level, targetDescription, targetEdits, sourceDescription, sourceEdits] of examples) {
  const target = await exampleBranch(level, 'target', targetDescription, targetEdits);
  const source = await exampleBranch(level, 'source', sourceDescription, sourceEdits);
  const link = new URL('/merge.html', editor.origin);
  link.search = new URLSearchParams({ repository: repository.id, target, source });
  console.log(`${level} ${link}`);
}
