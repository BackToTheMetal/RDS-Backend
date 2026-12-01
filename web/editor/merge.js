import { $, api, post, element as el, option, encode, short, number, feedback, pager, experimentSelector } from '/common.js';

const state = { experiments: null, branches: [], copy: null, working: false, result: null };
const rootPageSize = 60;
const nodePageSize = 80;
const labels = { added: 'Added', modified: 'Modified', deleted: 'Deleted', conflict: 'Conflict', 'target-only': 'Target only' };
const colors = { added: 'good', modified: '', deleted: 'bad', conflict: 'bad', 'target-only': 'pending' };
const selections = new URLSearchParams(location.search);
const empty = message => el('p', { class: 'empty' }, message);
const badge = kind => el('span', { class: `pill ${colors[kind]}` }, labels[kind]);
const repoPath = () => `/repositories/${encode($('#repository').value)}`;
const branch = selector => state.branches.find(item => item.id === $(selector).value);
const branchPath = target => `${repoPath()}/branches/${encode(target.id)}`;
let detailRequest = 0;

function options(select, items, selected, placeholder) {
  select.replaceChildren(...(placeholder ? [option('', placeholder)] : []), ...items.map(item => option(item.id, item.name)));
  select.value = selected ?? '';
}

function nodeEditorUrl(target) {
  return `/?${new URLSearchParams({ repository: $('#repository').value, branch: target?.id ?? '' })}`;
}

function messageFor(source, target) {
  return source && target ? `Merge ${source.name} into ${target.name}` : '';
}

function renderControls() {
  const source = branch('#source');
  const target = branch('#target');
  const { copy, working } = state;
  $('#experiment').disabled = working || !state.experiments || state.experiments.items.length < 2;
  $('#repository').disabled = working || !$('#repository').value;
  $('#target').disabled = working || !target;
  $('#source').disabled = working || state.branches.length < 2;
  $('#refresh').disabled = working;
  $('#execute').disabled = working || !source || !copy || copy.busy || !!copy.pendingEdits;
  $('#message').disabled = working || !target;
  $('#message').placeholder = messageFor(source, target);
  $('#node-editor').href = nodeEditorUrl(target);

  const head = copy?.head ?? target?.head;
  $('#heads').textContent = source && head ? `${short(source.head)} → ${short(head)}` : head ? `Target ${short(head)}` : '';
  $('#heads').title = source && head ? `Source ${source.head}\nTarget ${head}` : head ?? '';
  const draft = $('#draft');
  draft.hidden = !copy;
  draft.textContent = copy?.busy ? 'Target workload running' : copy?.pendingEdits ? `${number(copy.pendingEdits)} pending target edits` : 'Target draft clean';
  draft.className = `pill ${copy?.busy || copy?.pendingEdits ? 'pending' : 'good'}`;
}

function connection(online) {
  const status = $('#connection');
  status.textContent = online ? 'Backend connected' : 'Connection unavailable';
  status.className = `pill ${online ? 'good' : 'bad'}`;
}

async function run(action) {
  if (state.working) return;
  state.working = true;
  feedback('');
  renderControls();
  try {
    await action();
    connection(true);
  } catch (error) {
    if (error.status == null) connection(false);
    feedback(error.message, true);
  } finally {
    state.working = false;
    renderControls();
  }
}

async function loadCatalog(repository, target, source) {
  if (!state.experiments) state.experiments = await experimentSelector('merge');
  const repos = await api('/repositories');
  const selected = repos.find(item => item.id === repository) ?? repos[0];
  options($('#repository'), repos, selected?.id, selected ? null : 'No repositories');
  state.branches = selected ? await api(`${repoPath()}/branches`) : [];
  const chosen = state.branches.find(item => item.id === target) ?? state.branches.find(item => item.name === 'main') ?? state.branches[0];
  options($('#target'), state.branches, chosen?.id, chosen ? null : 'No branches');
  if (state.result && (selected?.id !== repository || chosen?.id !== target || !state.branches.some(item => item.id === source))) resetResult();
  await loadTarget(source);
}

async function loadTarget(sourceId) {
  const target = branch('#target');
  const sources = state.branches.filter(item => item.id !== target?.id);
  options($('#source'), sources, sources.some(item => item.id === sourceId) ? sourceId : '', 'Choose source');
  state.copy = null;
  if (target) state.copy = await api(`${branchPath(target)}/working-copy`);
  if (state.copy?.pendingEdits) feedback('Commit or discard the pending edits in the target branch’s Node Editor.');
  updateLocation();
  if (!state.result) renderRoots();
}

function updateLocation() {
  const params = new URLSearchParams();
  for (const id of ['repository', 'target', 'source']) {
    const value = $(`#${id}`).value;
    if (value) params.set(id, value);
  }
  history.replaceState(null, '', params.size ? `?${params}` : '/merge.html');
}

function resetResult() {
  detailRequest++;
  state.result = null;
  $('#overview').hidden = true;
  renderRoots();
  renderNodes();
  renderDetails();
}

function showResult(report, source, target) {
  detailRequest++;
  const conflicts = new Map();
  for (const conflict of report.conflicts) {
    if (!conflicts.has(conflict.root)) conflicts.set(conflict.root, []);
    conflicts.get(conflict.root).push(conflict);
  }
  const result = state.result = { report, conflicts, filter: 'all', offset: 0, nodeOffset: 0, root: null, node: null, nodes: [] };
  const blocked = report.status === 'conflicted';
  const alreadyMerged = report.status === 'already-merged';
  $('#overview').hidden = false;
  const outcome = $('#outcome');
  outcome.textContent = blocked ? `Merge blocked · ${number(report.conflicts.length)} ${report.conflicts.length === 1 ? 'conflict' : 'conflicts'}`
    : alreadyMerged ? 'Already merged' : `Merged ${source.name} into ${target.name}`;
  $('#outcome-detail').textContent = blocked
    ? `${target.name} kept its head ${short(report.target)}. Review the incoming changes from ${source.name} and compare the conflicting roots.`
    : alreadyMerged ? `${target.name} already contains ${source.name} at ${short(source.head)}.`
      : `Previous target ${short(report.before)} · Merge commit ${short(report.after)}`;
  $('#outcome-detail').title = blocked ? report.target : report.after;
  renderConflicts($('#global-conflicts'), conflicts.get(null) ?? []);
  const firstConflict = report.roots.findIndex(change => conflicts.has(change.root.id));
  const first = firstConflict < 0 ? 0 : firstConflict;
  result.offset = Math.floor(first / rootPageSize) * rootPageSize;
  renderFilters();
  if (report.roots.length) openRoot(report.roots[first].root.id);
  else { renderRoots(); renderNodes(); renderDetails(); }
}

function renderFilters() {
  const result = state.result;
  const counts = { all: result.report.roots.length, added: 0, modified: 0, deleted: 0, conflict: 0 };
  for (const change of result.report.roots) {
    if (change.kind) counts[change.kind]++;
    if (result.conflicts.has(change.root.id)) counts.conflict++;
  }
  $('#filters').replaceChildren(...Object.entries(counts).map(([kind, count]) => el('button', {
    type: 'button', 'aria-pressed': String(result.filter === kind), disabled: !count && kind !== 'all',
    onclick: event => {
      result.filter = kind;
      result.offset = 0;
      for (const button of $('#filters').children) button.setAttribute('aria-pressed', String(button === event.currentTarget));
      const first = filteredRoots(result)[0];
      if (first) openRoot(first.root.id);
      else { renderRoots(); renderNodes(); renderDetails(); }
    },
  }, `${kind === 'all' ? 'All' : kind === 'conflict' ? 'Conflicts' : labels[kind]} ${number(count)}`)));
}

function filteredRoots(result) {
  const { filter, conflicts, report } = result;
  if (filter === 'all') return report.roots;
  return report.roots.filter(change => filter === 'conflict' ? conflicts.has(change.root.id) : change.kind === filter);
}

function paginate(selector, items, offset, limit, onPage) {
  const container = $(selector);
  const page = items.slice(offset, offset + limit);
  container.hidden = items.length <= limit;
  pager(container, { items: page, offset, limit, more: offset + limit < items.length }, onPage);
  return page;
}

function renderRoots() {
  const result = state.result;
  const container = $('#roots');
  container.replaceChildren();
  if (!result?.report.roots.length) {
    $('#roots-page').hidden = true;
    const message = result ? 'No changed roots in this result.' : !$('#repository').value ? 'Set up a repository in the Node Editor.'
      : state.branches.length < 2 ? 'Create a second branch in the Node Editor.' : 'Choose the source and target branches to merge.';
    container.append(empty(message));
    return;
  }
  const items = paginate('#roots-page', filteredRoots(result), result.offset, rootPageSize, offset => {
    result.offset = offset;
    openRoot(filteredRoots(result)[offset].root.id);
  });
  let group, folder;
  for (const { root, kind } of items) {
    if (root.folder !== folder) {
      folder = root.folder;
      group = el('section', { class: 'folder' }, el('h3', {}, folder || 'Unfiled'));
      container.append(group);
    }
    group.append(el('button', { class: 'root-choice merge-choice', type: 'button', title: root.id,
      'aria-current': result.root === root.id ? 'true' : null, onclick: () => openRoot(root.id) },
    el('span', { class: 'label' }, root.label), kind ? badge(kind) : null, result.conflicts.has(root.id) ? badge('conflict') : null));
  }
}

async function openRoot(id) {
  const result = state.result;
  const request = ++detailRequest;
  Object.assign(result, { root: id, node: null, nodes: [], nodeOffset: 0, loading: true, error: null });
  renderRoots();
  renderNodes();
  renderDetails();
  const { before, after, target } = result.report;
  const query = new URLSearchParams({ before, after });
  if (target) query.set('target', target);
  try {
    const nodes = await api(`${repoPath()}/merge-details/${encode(id)}?${query}`);
    if (request !== detailRequest) return;
    result.nodes = nodes;
    const conflictNodes = new Set((result.conflicts.get(id) ?? []).map(issue => issue.node));
    const conflictNode = nodes.findIndex(node => conflictNodes.has(node.id));
    const selected = conflictNode < 0 ? 0 : conflictNode;
    result.node = nodes[selected];
    result.nodeOffset = Math.floor(selected / nodePageSize) * nodePageSize;
  } catch (error) {
    if (request === detailRequest) result.error = error.message;
  } finally {
    if (request === detailRequest) {
      result.loading = false;
      renderNodes();
      renderDetails();
    }
  }
}

function renderNodes() {
  const result = state.result;
  const container = $('#nodes');
  if (!result?.nodes.length) {
    $('#nodes-page').hidden = true;
    container.replaceChildren(empty(result?.error ?? (result?.loading ? 'Loading changes…'
      : result?.root ? 'No node or folder differences in these revisions.' : 'Select a changed root.')));
    return;
  }
  const items = paginate('#nodes-page', result.nodes, result.nodeOffset, nodePageSize, offset => {
    result.nodeOffset = offset;
    result.node = result.nodes[offset];
    renderNodes();
    renderDetails();
  });
  container.replaceChildren(el('ul', { class: 'merge-node-list' }, items.map(node =>
    el('li', { class: `depth-${Math.min(node.depth, 4)}` }, el('button', { class: 'node-choice merge-choice', type: 'button', title: node.concept,
      'aria-current': node === result.node ? 'true' : null, onclick: event => {
        container.querySelector('[aria-current]')?.removeAttribute('aria-current');
        event.currentTarget.setAttribute('aria-current', 'true');
        result.node = node;
        renderDetails();
      } }, el('span', { class: 'label' }, node.label), badge(node.kind))))));
}

function renderConflicts(container, conflicts) {
  container.hidden = !conflicts.length;
  container.replaceChildren(...conflicts.map(conflict => el('li', {}, conflict.message,
    conflict.node ? el('code', { class: 'mono' }, conflict.node) : null)));
}

function valueText(value) {
  if (value == null) return '—';
  if (value === '') return '“”';
  if (Array.isArray(value)) return value.join('\n');
  if (typeof value === 'string') return value;
  if ('name' in value) return value.name;
  return [value.hint, value.node, value.model].filter(Boolean).join('\n');
}

function valueTable(fields, threeWay) {
  const equal = (a, b) => JSON.stringify(a) === JSON.stringify(b);
  const headings = threeWay ? ['Field', 'Base', 'Target', 'Source'] : ['Field', 'Before', 'Merged'];
  return el('table', { class: 'merge-values' },
    el('thead', {}, el('tr', {}, headings.map(label => el('th', { scope: 'col' }, label)))),
    el('tbody', {}, fields.map(field => {
      const changed = !equal(field.before, field.after);
      const targetChanged = threeWay && !equal(field.before, field.target);
      const competing = changed && targetChanged && !equal(field.target, field.after);
      const value = (item, different) => el('td', { class: different ? competing ? 'competing' : item == null ? 'removed' : 'changed' : '' }, valueText(item));
      return el('tr', {}, el('th', { scope: 'row' }, el('small', { class: 'muted' }, field.kind), field.name),
        value(field.before, !threeWay && changed && field.after == null), threeWay ? value(field.target, targetChanged) : null, value(field.after, changed));
    })));
}

function renderDetails() {
  const result = state.result;
  const container = $('#details');
  const node = result?.node;
  const issues = el('ul', { class: 'merge-conflicts' });
  renderConflicts(issues, result?.conflicts.get(result.root) ?? []);
  container.replaceChildren(issues);
  if (!node) {
    container.append(empty(result?.loading ? 'Loading details…' : 'Select a changed node to compare its values.'));
    return;
  }
  container.append(el('div', { class: 'node-meta' }, el('p', { class: 'node-label' }, node.label),
    el('p', { class: 'muted' }, node.concept), el('code', { class: 'mono muted' }, node.id)),
  valueTable(node.fields, !!result.report.target));
}

$('#merge-form').onsubmit = event => {
  event.preventDefault();
  run(async () => {
    const source = branch('#source');
    const target = branch('#target');
    const copy = state.copy;
    if (!source || !target || !copy || copy.pendingEdits || copy.busy) return;
    try {
      const result = await post(`${branchPath(target)}/merge`, { epoch: copy.epoch, revision: copy.revision, head: copy.head,
        source: source.id, sourceHead: source.head, message: $('#message').value.trim() || messageFor(source, target) });
      state.copy = result.state;
      target.head = result.state.head;
      showResult(result.report, source, target);
    } catch (error) {
      if (error.report?.status !== 'conflicted') throw error;
      showResult(error.report, source, target);
    }
  });
};

$('#repository').onchange = event => run(async () => {
  resetResult();
  await loadCatalog(event.target.value);
});
$('#target').onchange = () => run(async () => {
  resetResult();
  await loadTarget($('#source').value);
});
$('#source').onchange = () => {
  resetResult();
  updateLocation();
  renderControls();
};
$('#refresh').onclick = () => run(() => loadCatalog($('#repository').value, $('#target').value, $('#source').value));

resetResult();
run(() => loadCatalog(selections.get('repository'), selections.get('target'), selections.get('source')));
