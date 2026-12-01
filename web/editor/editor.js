import { $, api, post, element as el, option, encode, short, time, number, field, feedback, pager, experimentSelector } from '/common.js';

const catalog = { repositories: [], branches: [], repo: '', branch: '' };
const view = { state: null, commit: null, page: null, offset: 0, rootId: null, root: null, rootState: null, nodeId: null, expanded: new Set() };
const formDialog = $('#form-dialog');
const historyDialog = $('#history-dialog');
const nameId = 'ceab5195-25ea-4f22-9b92-103b95ca8c0c/1169194658468/1169194664001';
let version = 0;
let mutating = false;
let polling = false;
let activeJob = null;
let experiments = null;

const repoPath = () => `/repositories/${encode(catalog.repo)}`;
const branchPath = () => `${repoPath()}/branches/${encode(catalog.branch)}`;
const draftPath = () => `${branchPath()}/working-copy`;
const viewPath = () => view.commit ? `${repoPath()}/commits/${encode(view.commit.id)}` : draftPath();
const canEdit = () => !!catalog.branch && !!view.state && !view.commit && !view.state.busy && !mutating;
const stateToken = state => ({ epoch: state.epoch, revision: state.revision });
const selectedBranch = () => catalog.branches.find(branch => branch.id === catalog.branch);
const rootLabel = node => node.properties.find(property => property.feature.id === nameId)?.value?.trim() || node.concept.name.split('.').at(-1);

function connection(online) {
  const badge = $('#connection');
  badge.textContent = online ? 'Backend connected' : 'Connection unavailable';
  badge.className = `pill ${online ? 'good' : 'bad'}`;
}

function renderToolbar() {
  const state = view.state;
  const label = view.commit ? 'Historical commit' : catalog.branch ? 'Working copy' : catalog.repo ? 'No branches' : 'No project';
  $('#view-name').textContent = label;
  const revision = $('#revision');
  revision.textContent = view.commit ? short(view.commit.id) : state ? `r${state.revision} · head ${short(state.head)}` : '';
  revision.title = view.commit?.id ?? state?.head ?? '';
  const pending = $('#pending');
  pending.hidden = !state;
  pending.textContent = state?.busy ? 'Workload running' : state?.pendingEdits ? `${number(state.pendingEdits)} pending · ${number(state.changedRoots)} roots` : 'No pending edits';
  pending.className = `pill ${state?.busy || state?.pendingEdits ? 'pending' : 'good'}`;
  $('#history').disabled = !catalog.branch;
  $('#fork').disabled = !catalog.branch || !state;
  const dolt = experiments?.current.backend === 'dolt';
  $('#merge').disabled = !catalog.repo || mutating;
  $('#delete-branch').disabled = !catalog.branch || (dolt && catalog.branch === 'main') || !!state?.busy || mutating;
  $('#experiment').disabled = mutating || !experiments || experiments.items.length < 2;
  $('#commit').disabled = !canEdit() || !state?.pendingEdits;
  $('#new-root').disabled = !canEdit();
  $('#generate-roots').disabled = !canEdit() || !!activeJob;
  $('#generate-commits').disabled = !canEdit() || !!activeJob;
  $('#clear').disabled = mutating || !!activeJob;
  $('#setup').disabled = mutating;
  $('#return-draft').hidden = !view.commit;
  $('#discard').hidden = !canEdit() || !state?.pendingEdits;
  for (const selector of ['#move-root', '#delete-root']) $(selector).hidden = !canEdit() || !view.root;
}

function selectOptions(select, choices, current, empty) {
  select.replaceChildren(...(choices.length ? choices.map(item => option(item.id, item.name)) : [option('', empty)]));
  select.value = current;
  select.disabled = !choices.length;
}

async function loadCatalog(preferredRepo = catalog.repo, preferredBranch = catalog.branch) {
  catalog.repositories = await api('/repositories');
  catalog.repo = catalog.repositories.find(repo => repo.id === preferredRepo)?.id ?? catalog.repositories[0]?.id ?? '';
  selectOptions($('#repository'), catalog.repositories, catalog.repo, 'No repositories');
  catalog.branches = catalog.repo ? await api(`${repoPath()}/branches`) : [];
  catalog.branch = catalog.branches.find(branch => branch.id === preferredBranch)?.id ?? catalog.branches.find(branch => branch.name === 'main')?.id ?? catalog.branches[0]?.id ?? '';
  selectOptions($('#branch'), catalog.branches, catalog.branch, 'No branches');
  view.state = null;
  resetView(null);
  if (catalog.branch) {
    view.state = await api(draftPath());
    await loadView();
  } else blank();
  connection(true);
  renderToolbar();
}

function resetView(commit) {
  version++;
  Object.assign(view, { commit, page: null, offset: 0, rootId: null, root: null, rootState: null, nodeId: null, expanded: new Set() });
}

function blank() {
  $('#roots').replaceChildren(el('p', { class: 'empty' }, catalog.repo ? 'Set up the default project to restore a main branch.' : 'Set up the default project to create your first Agreement repository.'));
  $('#roots-page').replaceChildren();
  $('#tree').replaceChildren(el('p', { class: 'empty' }, 'Select a root to view its nodes.'));
  $('#details').replaceChildren(el('p', { class: 'empty' }, 'Select a node to view its properties and references.'));
}

async function loadView({ chooseFirst = true } = {}) {
  const request = ++version;
  const base = viewPath();
  let page = await api(`${base}/roots?offset=${view.offset}&limit=60`);
  if (request !== version) return;
  if (!page.items.length && view.offset) {
    view.offset = Math.max(0, view.offset - page.limit);
    page = await api(`${base}/roots?offset=${view.offset}&limit=60`);
    if (request !== version) return;
  }
  view.page = page;
  if (!view.rootId && chooseFirst && page.items.length) view.rootId = page.items[0].id;
  if (view.rootId) await loadRoot(request, base);
  else {
    renderTree();
    renderDetails(null);
  }
  if (request !== version) return;
  renderRoots();
  renderToolbar();
}

function renderRoots() {
  const roots = $('#roots');
  const groups = new Map();
  for (const item of view.page.items) {
    if (!groups.has(item.folder)) groups.set(item.folder, []);
    groups.get(item.folder).push(item);
  }
  roots.replaceChildren(...Array.from(groups, ([folder, items]) => el('section', { class: 'folder' },
    el('h3', {}, folder || 'Unfiled'), items.map(item => el('button', {
      class: 'root-choice', title: item.label, 'aria-current': item.id === view.rootId ? 'true' : null,
      onclick: () => run(async () => {
        if (view.rootId === item.id) return;
        view.rootId = item.id;
        view.nodeId = null;
        view.expanded = new Set();
        const request = ++version;
        await loadRoot(request, viewPath());
        if (request === version) { renderRoots(); renderToolbar(); }
      }),
    }, item.label)))));
  if (!groups.size) roots.append(el('p', { class: 'empty' }, 'This revision has no roots.'));
  pager($('#roots-page'), view.page, offset => run(async () => { view.offset = offset; await loadView(); }));
}

async function loadRoot(request, base) {
  const id = view.rootId;
  const checkpoint = view.state;
  let root;
  try { root = await api(`${base}/roots/${encode(id)}`); }
  catch (error) {
    if (error.status !== 404 || request !== version) throw error;
    root = null;
  }
  if (request !== version) return;
  view.root = root;
  view.rootState = checkpoint;
  if (!root) Object.assign(view, { rootId: null, nodeId: null });
  else {
    if (!view.nodeId || !hasNode(root.tree, view.nodeId)) {
      view.nodeId = root.tree.id;
      view.expanded.add(root.tree.id);
    }
  }
  renderTree();
  await loadDetails(request, base);
}

function hasNode(node, id) { return node.id === id || node.children.some(child => hasNode(child.node, id)); }

function renderTree() {
  const tree = $('#tree');
  tree.replaceChildren(view.root ? el('ul', { class: 'tree-list' }, treeItem(view.root.tree, null)) : el('p', { class: 'empty' }, 'Select a root to view its nodes.'));
}

function treeItem(node, role) {
  const expanded = view.expanded.has(node.id);
  const toggle = node.children.length ? el('button', {
    class: 'toggle', 'aria-expanded': String(expanded), 'aria-label': `${expanded ? 'Collapse' : 'Expand'} ${rootLabel(node)}`,
    onclick: () => {
      if (expanded) view.expanded.delete(node.id); else view.expanded.add(node.id);
      renderTree();
      $('#tree').querySelector(`[data-toggle="${CSS.escape(node.id)}"]`)?.focus();
    }, 'data-toggle': node.id,
  }, expanded ? '▾' : '▸') : el('span', { class: 'spacer' });
  const pick = el('button', { class: 'node-choice', 'data-id': node.id, 'aria-current': node.id === view.nodeId ? 'true' : null,
    onclick: () => run(async () => {
      view.nodeId = node.id;
      renderTree();
      $('#tree').querySelector(`[data-id="${CSS.escape(node.id)}"]`)?.focus();
      await loadDetails(version, viewPath());
    }),
  }, rootLabel(node), role ? el('span', { class: 'node-role' }, role.name) : null);
  return el('li', {}, el('div', { class: 'node-row' }, toggle, pick), expanded && node.children.length
    ? el('ul', { class: 'tree-list' }, node.children.map(child => treeItem(child.node, child.role))) : null);
}

async function loadDetails(request, base) {
  const focus = view.nodeId;
  const checkpoint = view.state;
  if (!focus) { renderDetails(null); return; }
  const details = await api(`${base}/nodes/${encode(focus)}`);
  if (request === version && focus === view.nodeId) renderDetails(details, checkpoint);
}

function renderDetails(details, checkpoint) {
  const panel = $('#details');
  if (!details) {
    panel.replaceChildren(el('p', { class: 'empty' }, 'Select a node to view its properties and references.'));
    return;
  }
  const editable = canEdit();
  const token = checkpoint ? stateToken(checkpoint) : null;
  const properties = el('section', { class: 'details-group' }, el('h3', {}, 'Properties'));
  for (const property of details.properties) {
    const input = el('input', { value: property.value ?? '', placeholder: 'Unset', readonly: !editable });
    const makeEdit = value => sendEdit({ kind: 'property', node: details.id, feature: property.feature, value }, token);
    const line = el('form', { class: 'property-line', onsubmit: event => { event.preventDefault(); if (editable) run(() => makeEdit(input.value)); } },
      field(property.feature.name, input), editable ? el('button', { type: 'submit' }, 'Save') : null,
      editable ? el('button', { type: 'button', disabled: property.value === null, onclick: () => run(() => makeEdit(null)) }, 'Clear') : null);
    properties.append(line);
  }
  if (!details.properties.length) properties.append(el('p', { class: 'muted' }, 'No properties'));
  const references = el('section', { class: 'details-group' }, el('h3', {}, 'References'));
  for (const reference of details.references) {
    const state = reference.target ? (reference.resolved ? reference.label : `Unresolved · ${reference.target.hint ?? reference.target.node ?? ''}`) : 'Unset';
    references.append(el('div', { class: 'reference-line' }, el('strong', {}, reference.feature.name), el('p', { class: reference.resolved ? '' : 'muted' }, state),
      reference.target ? el('code', { class: 'mono reference-identity' }, `${reference.target.model ?? 'This model'} · ${reference.target.node ?? 'name-based'}`) : null,
      editable ? el('div', { class: 'row' }, el('button', { onclick: () => chooseTarget(details.id, reference, token) }, 'Choose target'),
        el('button', { disabled: !reference.target, onclick: () => run(() => sendEdit({ kind: 'reference', node: details.id, feature: reference.feature, target: null }, token)) }, 'Clear')) : null));
  }
  if (!details.references.length) references.append(el('p', { class: 'muted' }, 'No references'));
  panel.replaceChildren(el('div', { class: 'node-meta' },
    el('p', { class: 'node-label' }, details.label), el('code', { class: 'mono muted' }, details.concept.name), el('code', { class: 'mono muted' }, details.id)),
  properties, references);
  if (editable) panel.append(el('div', { class: 'details-group' }, el('div', { class: 'row' },
    el('button', { disabled: !details.children.length, onclick: () => addChild(details, token) }, 'Add child'),
    details.id !== view.rootId ? el('button', { class: 'danger', onclick: () => confirmEdit('Delete node and descendants?', 'Delete node', () => sendEdit({ kind: 'remove', node: details.id }, token)) }, 'Delete node') : null)));
}

function form(title, controls, submit, action, description = '') {
  const errors = el('p', { class: 'feedback error', role: 'status' });
  const submitButton = el('button', { class: 'primary', type: 'submit' }, submit);
  const contents = el('form', { onsubmit: async event => {
    event.preventDefault();
    submitButton.disabled = true;
    errors.textContent = '';
    try { await action(); formDialog.close(); }
    catch (error) { errors.textContent = error.message; if (error.status === 409) poll(); }
    finally { submitButton.disabled = false; }
  } }, description ? el('p', { class: 'muted' }, description) : null, controls,
  el('div', { class: 'actions' }, el('button', { type: 'button', onclick: () => formDialog.close() }, 'Cancel'), submitButton), errors);
  formDialog.replaceChildren(el('div', { class: 'panel-heading' }, el('h2', { id: 'form-title' }, title)), contents);
  if (!formDialog.open) formDialog.showModal();
}

function confirmEdit(title, button, action, description) { form(title, [], button, action, description); }

function addChild(details, token) {
  const role = el('select', {}, details.children.map(item => option(item.role.id, item.role.name)));
  const concept = el('select');
  const selectedRole = () => details.children.find(item => item.role.id === role.value);
  const update = () => concept.replaceChildren(...selectedRole().concepts.map(item => option(item.id, item.name.split('.').at(-1))));
  role.addEventListener('change', update);
  update();
  form('Add child', [field('Containment role', role), field('Concept', concept)], 'Add child', async () => {
    view.expanded.add(details.id);
    await sendEdit({ kind: 'createChild', parent: details.id, feature: selectedRole().role,
      tree: { concept: selectedRole().concepts.find(item => item.id === concept.value) } }, token);
  });
}

function chooseTarget(node, reference, token) {
  const input = el('input', { type: 'search', placeholder: 'Filter by node name' });
  const choices = el('select', { required: true });
  const state = el('p', { class: 'muted', role: 'status' });
  let targets = [];
  let search = 0;
  let timer;
  async function load() {
    const request = ++search;
    state.textContent = 'Loading targets…';
    choices.disabled = true;
    try {
      const found = await api(`${draftPath()}/nodes/${encode(node)}/targets?ref=${encode(reference.feature.id)}&q=${encode(input.value)}`);
      if (request !== search) return;
      targets = found;
      choices.replaceChildren(option('', 'Choose a node'), ...found.map((item, index) => option(index, `${item.label} · ${item.concept}`)));
      choices.disabled = false;
      state.textContent = found.length ? '' : 'No targets in scope match the search.';
    } catch (error) { if (request === search) state.textContent = error.message; }
  }
  input.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(load, 180); });
  form(`Set ${reference.feature.name}`, [field('Search', input), field('Reference target', choices), state], 'Set reference', async () => {
    if (choices.disabled || !choices.value) throw new Error('Choose a target first.');
    await sendEdit({ kind: 'reference', node, feature: reference.feature, target: targets[Number(choices.value)].target }, token);
  });
  load();
}

async function sendEdit(edit, token = stateToken(view.state)) {
  if (!canEdit()) throw new Error('The current revision is read-only or busy.');
  const base = draftPath();
  const original = view.state;
  let accepted;
  try {
    mutating = true;
    renderToolbar();
    const result = await post(`${base}/edits`, { id: crypto.randomUUID(), ...token, edits: [edit], allowRebase: true });
    if (base !== draftPath() || view.commit || view.state !== original) return;
    view.state = accepted = result.state;
    const added = result.changes.find(change => change.kind === 'add' && !change.parent);
    if (added) { view.rootId = added.node; view.nodeId = null; view.expanded = new Set(); }
    feedback(result.changes.length ? 'Draft updated.' : 'No change to apply.');
  } finally { mutating = false; renderToolbar(); }
  try { await loadView(); }
  catch (error) {
    if (view.state === accepted) { view.state = original; renderToolbar(); }
    throw error;
  }
}

async function run(action) {
  try { await action(); }
  catch (error) { feedback(error.message, true); if (error.status === 409 || error.status === 404) await poll(); }
}

async function switchBranch(repo, branch) {
  const previousRepo = catalog.repo;
  const previousBranch = catalog.branch;
  $('#repository').value = previousRepo;
  $('#branch').value = previousBranch;
  const current = previousBranch ? await api(draftPath()) : null;
  if (current?.pendingEdits) {
    const choice = el('select', {}, option('keep', 'Keep edits on this branch'), option('discard', 'Discard the shared draft'));
    form('Switch with pending edits', [field('Current branch', choice)], 'Switch', async () => {
      if (choice.value === 'discard') await post(`${draftPath()}/discard`, stateToken(current));
      await loadCatalog(repo, branch);
    }, `${number(current.pendingEdits)} edits are pending on ${selectedBranch().name}.`);
  } else await loadCatalog(repo, branch);
}

async function switchExperiment(navigate, next) {
  const state = catalog.branch ? await api(draftPath()) : null;
  if (state?.pendingEdits) {
    confirmEdit(`Switch to ${next.name}?`, 'Switch experiment', navigate,
      `${number(state.pendingEdits)} pending edits will stay in the ${experiments.current.name} draft.`);
  } else navigate();
}

async function historyPage(offset = 0) {
  const page = await api(`${branchPath()}/commits?offset=${offset}&limit=20`);
  const list = $('#history-items');
  list.replaceChildren(...page.items.map(commit => el('article', { class: 'history-item' },
    el('div', { class: 'metadata' }, el('strong', {}, commit.message),
      el('div', { class: 'muted' }, el('code', { class: 'mono', title: commit.id }, short(commit.id)),
        `${commit.parents.length > 1 ? 'Merge' : number(commit.edits) + ' edits'} · ${time(commit.time)}`)),
    el('button', { onclick: () => run(async () => { historyDialog.close(); resetView(commit); await loadView(); }) }, 'Open'))));
  pager($('#history-page'), page, next => run(() => historyPage(next)));
}

async function poll() {
  if (polling || mutating || !catalog.branch || !view.state) return;
  polling = true;
  const base = draftPath();
  const original = view.state;
  try {
    const feed = await api(`${base}/changes?epoch=${encode(original.epoch)}&since=${original.revision}`);
    if (!catalog.branch || mutating || base !== draftPath() || view.state !== original) return;
    const changed = feed.reload || feed.state.revision !== original.revision;
    view.state = feed.state;
    connection(true);
    renderToolbar();
    if (changed && !view.commit) {
      // Existing property input remains usable until the user leaves it or submits its captured revision.
      if ($('#details').contains(document.activeElement) && document.activeElement.matches('input:not([readonly])')) {
        feedback('Remote changes arrived. Leave the property field to refresh the draft.');
        document.activeElement.addEventListener('blur', () => run(() => loadView()), { once: true });
      } else await loadView();
    }
  } catch (error) {
    if (error.status === 404 && catalog.branch && base === draftPath()) await loadCatalog().catch(failure => feedback(failure.message, true));
    else { connection(false); feedback(error.message, true); }
  } finally { polling = false; }
}

async function watchJob(id) {
  try {
    const job = await api(`/experiments/jobs/${encode(id)}`);
    $('#job-progress').max = job.total;
    $('#job-progress').value = job.completed;
    $('#job-text').textContent = `${number(job.completed)} / ${number(job.total)} ${job.kind} · ${number(job.commits)} committed · ${number(job.edits)} edits`;
    if (job.status === 'RUNNING') { setTimeout(() => watchJob(id), 450); return; }
    activeJob = null;
    feedback(job.error ? `Stopped after ${number(job.commits)} commits. ${job.error}` : `Workload completed. ${number(job.commits)} commits saved.` , !!job.error);
    await poll();
    renderToolbar();
  } catch (error) { feedback(error.message, true); setTimeout(() => watchJob(id), 1600); }
}

function startJob(kind) {
  const roots = kind === 'roots';
  const count = el('input', { type: 'number', min: 1, max: roots ? 100000 : 10000, value: roots ? 5000 : 10, required: true });
  const changes = el('input', { type: 'number', min: 1, max: 10000, value: 5, required: true });
  const seed = el('input', { placeholder: 'Random when empty', pattern: '-?[0-9]+' });
  const discard = el('input', { type: 'checkbox' });
  const current = view.state;
  const controls = [field(roots ? 'Root count' : 'Commit count', count)];
  if (!roots) controls.push(field('Edits per commit', changes), field('Random seed', seed));
  if (current.pendingEdits) controls.push(el('label', { class: 'row' }, discard, `Discard ${number(current.pendingEdits)} pending edits`));
  form(roots ? 'Generate Roots' : 'Generate Commits', controls, 'Run workload', async () => {
    if (current.pendingEdits) {
      if (!discard.checked) throw new Error('Commit or discard the pending edits before running a workload.');
      view.state = await post(`${draftPath()}/discard`, stateToken(current));
    }
    const job = await post(`/experiments/generate-${kind}`, { repository: catalog.repo, branch: catalog.branch,
      count: Number(count.value), changes: Number(changes.value), seed: seed.value || null });
    activeJob = job.id;
    $('#job').hidden = false;
    renderToolbar();
    watchJob(job.id);
  });
}

$('#repository').addEventListener('change', event => run(() => switchBranch(event.target.value, '')));
$('#branch').addEventListener('change', event => run(() => switchBranch(catalog.repo, event.target.value)));
$('#history').onclick = () => run(async () => { await historyPage(); historyDialog.showModal(); });
$('#return-draft').onclick = () => run(async () => { resetView(null); view.state = await api(draftPath()); await loadView(); });
$('#fork').onclick = () => {
  const from = view.commit?.id ?? view.state.head;
  const name = el('input', { required: true, maxlength: 120, autofocus: true });
  form('Create Branch', [field('Branch name', name)], 'Create branch', async () => {
    const branch = await post(`${repoPath()}/branches`, { name: name.value, commit: from });
    catalog.branches = await api(`${repoPath()}/branches`);
    selectOptions($('#branch'), catalog.branches, catalog.branch, 'No branches');
    renderToolbar();
    feedback(`Created ${branch.name} from ${short(from)}.`);
  }, `Start from commit ${short(from)}.`);
};
$('#merge').onclick = () => {
  location.assign(`/merge.html?${new URLSearchParams({ repository: catalog.repo, target: catalog.branch })}`);
};
$('#delete-branch').onclick = () => run(async () => {
  const state = await api(draftPath());
  const branch = selectedBranch();
  const discard = el('input', { type: 'checkbox' });
  form(`Delete ${branch.name}?`, state.pendingEdits ? [el('label', { class: 'row' }, discard, `Discard ${number(state.pendingEdits)} pending edits`)] : [], 'Delete branch', async () => {
    if (state.pendingEdits && !discard.checked) throw new Error('Confirm that the branch draft can be discarded.');
    await api(`${branchPath()}?${new URLSearchParams({ head: state.head, ...stateToken(state), discard: discard.checked })}`, { method: 'DELETE' });
    await loadCatalog(catalog.repo, '');
    feedback(`Deleted branch ${branch.name}.`);
  });
});
$('#commit').onclick = () => {
  const state = view.state;
  const message = el('textarea', { required: true, maxlength: 1000, rows: 3 });
  form('Commit draft', [field('Commit message', message)], 'Commit', async () => {
    const result = await post(`${draftPath()}/commit`, { ...stateToken(state), head: state.head, message: message.value });
    view.state = result.state;
    await loadView();
    feedback(`Published commit ${short(result.commit.id)}.`);
  });
};
$('#discard').onclick = () => {
  const state = view.state;
  confirmEdit('Discard shared draft?', 'Discard edits', async () => {
    view.state = await post(`${draftPath()}/discard`, stateToken(state));
    await loadView();
    feedback('Draft restored to the committed head.');
  }, `Discard ${number(state.pendingEdits)} pending edits from the browser and MPS working copy.`);
};
$('#new-root').onclick = () => {
  const token = stateToken(view.state);
  const template = el('select', {}, option('Regular', 'Regular Plan'), option('LowPay', 'LowPay Plan'));
  const name = el('input', { required: true, maxlength: 200 });
  const folder = el('input', { placeholder: 'Example/Plans', maxlength: 200 });
  form('New root', [field('Template', template), field('Name', name), field('Folder', folder)], 'Create root', () =>
    sendEdit({ kind: 'copyPlan', node: template.value, value: name.value, folder: folder.value }, token));
};
$('#move-root').onclick = () => {
  const token = stateToken(view.rootState);
  const id = view.rootId;
  const folder = el('input', { value: view.root.folder, placeholder: 'Leave empty for Unfiled', maxlength: 200 });
  form('Move root', [field('Destination folder', folder)], 'Move root', () => sendEdit({ kind: 'folder', node: id, folder: folder.value }, token));
};
$('#delete-root').onclick = () => {
  const token = stateToken(view.rootState);
  const id = view.rootId;
  confirmEdit(`Delete ${rootLabel(view.root.tree)}?`, 'Delete root', () => sendEdit({ kind: 'remove', node: id }, token));
};
$('#clear').onclick = () => confirmEdit(`Clear ${experiments?.current.name ?? 'database'}?`, 'Clear database', async () => {
  await post('/experiments/clear');
  await loadCatalog('', '');
  feedback('Project data, edit log, and recordings cleared.');
}, 'This deletes the selected experiment’s repositories, drafts, edit log, and recordings.');
$('#setup').onclick = () => run(async () => {
  const project = await post('/experiments/setup');
  await loadCatalog(project.repository, project.branch.id);
  feedback('Agreement project is ready.');
});
$('#generate-roots').onclick = () => startJob('roots');
$('#generate-commits').onclick = () => startJob('commits');

blank();
renderToolbar();
run(async () => {
  const selected = new URLSearchParams(location.search);
  experiments = await experimentSelector('editor', (navigate, next) => run(() => switchExperiment(navigate, next)));
  await loadCatalog(selected.get('repository'), selected.get('branch'));
});
setInterval(poll, 1300);
