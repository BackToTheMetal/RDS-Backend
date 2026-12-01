import { $, api, post, element as el, option, encode, time, number, feedback, pager, experimentSelector } from '/common.js';

const state = {
  tables: [], active: null, sessions: null, table: null, recording: null,
  counts: [], offset: 0, sessionsOffset: 0, operation: '', key: null, sort: null, branch: null, branches: [],
};
let request = 0;
let working = false;
let dolt = false;
const operations = { INSERT: 'Inserted', UPDATE: 'Updated', DELETE: 'Deleted' };
const changeColumn = '@change';

function recordingStatus() {
  const badge = $('#recording-status');
  badge.textContent = state.active ? `ACTIVE · Recording ${state.active.id}${state.active.branch ? ' · ' + state.active.branch : ''}` : 'NOT ACTIVE';
  badge.className = `pill ${state.active ? 'pending' : ''}`;
  $('#start').disabled = working || !!state.active || (dolt && !state.branch);
  $('#stop').disabled = working || !state.active;
}

async function catalog() {
  const [tables, active, sessions, branches] = await Promise.all([
    api('/tables'), api('/recordings/active'), api(`/recordings?offset=${state.sessionsOffset}&limit=10`),
    dolt ? api('/branches') : [],
  ]);
  Object.assign(state, { tables, active, sessions, branches });
  if (dolt) {
    if (!branches.includes(state.branch)) state.branch = branches.includes('main') ? 'main' : branches[0];
    $('#inspect-branch').replaceChildren(...branches.map(branch => option(branch, branch)));
    $('#inspect-branch').value = state.branch;
  }
  recordingStatus();
  renderNavigation();
}

function renderNavigation() {
  const { tables, sessions } = state;
  const schema = [];
  const system = [];
  for (const table of tables.filter(table => !table.changes)) {
    const group = dolt && table.name.startsWith('dolt_') ? system : schema;
    const changes = countChanges(table.name);
    group.push(el('button', {
      class: 'nav-option table-option mono',
      'aria-current': state.table === table.name ? 'true' : null,
      'aria-label': changes ? `${table.name}, ${number(changes)} recorded ${changes === 1 ? 'change' : 'changes'}` : null,
      onclick: () => run(() => openTable(table.name)),
    }, table.name, changes ? el('span', { class: 'table-count', 'aria-hidden': 'true' }, number(changes)) : null));
  }
  $('#tables').replaceChildren(...schema);
  const systemNav = $('#system-tables');
  systemNav.replaceChildren(...system);
  systemNav.hidden = system.length === 0;
  $('#system-tables-heading').hidden = systemNav.hidden;
  $('#sessions').replaceChildren(...sessions.items.map(session => el('button', {
    class: 'nav-option',
    'aria-current': state.recording?.id === session.id ? 'true' : null,
    onclick: () => run(() => openRecording(session.id)),
  }, `Recording ${session.id}${session.state === 'ACTIVE' ? ' · Active' : ''}`,
  el('small', {}, session.branch ? `${session.branch} · ${time(session.started)}` : time(session.started)))));
  if (!sessions.items.length) $('#sessions').append(el('p', { class: 'empty' }, 'No recordings yet.'));
  pager($('#sessions-page'), sessions, offset => run(async () => { state.sessionsOffset = offset; await catalog(); }));
}

function countChanges(table) {
  return state.counts.filter(count => count.table === table).reduce((total, count) => total + count.rows, 0);
}

function tableAddress(table, key) {
  const params = new URLSearchParams({ table });
  if (state.recording) params.set('recording', state.recording.id);
  else if (state.branch) params.set('branch', state.branch);
  if (key) params.set('key', JSON.stringify(key));
  return `#${params}`;
}

async function openTable(table, key = null) {
  if (state.recording && state.tables.some(item => item.name === table && item.liveOnly)) {
    Object.assign(state, { recording: null, counts: [], operation: '' });
  }
  if (table !== state.table || (!state.recording && state.sort?.column === changeColumn)) state.sort = null;
  Object.assign(state, { table, key, offset: 0 });
  history.replaceState(null, '', tableAddress(table, key));
  renderNavigation();
  await render();
}

function recordingData(id) {
  const path = `/recordings/${id}`;
  return Promise.all([api(path), api(`${path}/counts`)]).catch(missingRecording);
}

function missingRecording(error) {
  if (error.status !== 404) throw error;
  return null;
}

async function openLiveRows(table, key) {
  Object.assign(state, { recording: null, counts: [], operation: '' });
  await openTable(table ?? 'repositories', key);
}

async function recoverRecording(stamp, table, key) {
  state.sessionsOffset = 0;
  await catalog();
  if (stamp === request) await openLiveRows(table, key);
}

async function openRecording(id, preferredTable, key = null) {
  const stamp = ++request;
  const data = await recordingData(id);
  if (stamp !== request) return;
  if (!data) return recoverRecording(stamp, preferredTable ?? state.table, key);
  const [recording, counts] = data;
  Object.assign(state, { recording, counts, operation: '' });
  if (state.branches.includes(recording.branch)) {
    state.branch = recording.branch;
    $('#inspect-branch').value = state.branch;
  }
  const browsable = state.tables.filter(table => !table.changes && !table.liveOnly);
  const preferred = browsable.find(table => table.name === preferredTable);
  const current = browsable.find(table => table.name === state.table);
  const firstChanged = browsable.find(table => countChanges(table.name));
  const selected = preferred ?? (countChanges(current?.name) ? current : firstChanged) ?? current;
  await openTable(selected?.name ?? 'repositories', preferred ? key : null);
}

function showValue(column, value) {
  $('#value-title').textContent = column;
  $('#value-content').textContent = typeof value === 'string' ? value : JSON.stringify(value, null, 2);
  $('#value-dialog').showModal();
}

function cellValue(table, column, row, label = column) {
  if (!Object.hasOwn(row, column)) return el('span', { class: 'muted', 'aria-label': 'Missing' }, '—');
  const value = row[column];
  if (value === null) return el('span', { class: 'mono muted' }, 'null');
  const plain = typeof value === 'string' ? value : JSON.stringify(value);
  // Put a composite link on the column that completes the key.
  const relation = table.foreignKeys.find(fk => fk.columns.at(-1)?.column === column && fk.columns.every(part => row[part.column] != null));
  if (relation) {
    const target = Object.fromEntries(relation.columns.map(part => [part.targetColumn, row[part.column]]));
    return el('a', {
      class: 'mono foreign-key',
      href: tableAddress(relation.targetTable, target),
      title: `Open the matching ${relation.targetTable} row`,
      'aria-label': `Open ${relation.targetTable} row ${plain}`,
    }, plain);
  }
  if (typeof value === 'object' || plain.length > 108) {
    const kind = typeof value === 'object' ? 'JSON' : 'value';
    return el('button', {
      class: 'value-button mono',
      'aria-label': `View ${label} ${kind}`,
      onclick: () => showValue(label, value),
    }, `View ${kind}`);
  }
  return el('span', { class: 'mono' }, plain);
}

async function render() {
  const { table: tableName, recording, offset, operation, key, sort } = state;
  const table = state.tables.find(item => item.name === tableName && !item.changes);
  if (!table) return;
  const stamp = ++request;
  const path = recording ? `/recordings/${recording.id}/rows` : `/tables/${encode(table.name)}/rows`;
  const query = new URLSearchParams({ offset, limit: recording ? 40 : 50 });
  if (recording) query.set('table', table.name);
  else if (state.branch && !table.liveOnly) query.set('branch', state.branch);
  if (recording && operation) query.set('operation', operation);
  if (key) query.set('key', JSON.stringify(key));
  if (sort) {
    query.set('sort', sort.column);
    query.set('direction', sort.descending ? 'desc' : 'asc');
  }
  const rows = api(`${path}?${query}`);
  const page = await (recording ? rows.catch(missingRecording) : rows);
  if (stamp !== request) return;
  if (!page) return recoverRecording(stamp, table.name, key);
  $('#view-title').textContent = table.name;
  $('#view-meta').textContent = recording
    ? `Recording ${recording.id} · ${recording.state}${recording.branch ? ' · ' + recording.branch : ''} · ${time(recording.started)}${recording.stopped ? ` to ${time(recording.stopped)}` : ''}`
    : table.liveOnly ? 'Live edit log · all branches' : state.branch ? `Committed rows · ${state.branch}` : 'Read-only rows';
  $('#view-actions').hidden = !recording && !key;
  $('#operation').hidden = !recording;
  $('#live-rows').hidden = !recording;
  $('#show-all-rows').hidden = !key;
  $('#operation').value = operation;
  if (!page.items.length) {
    const message = key || operation ? 'No rows match this view.' : 'This table is empty.';
    $('#content').replaceChildren(el('p', { class: 'empty' }, message));
  } else if (recording) renderRecordedRows(table, page);
  else renderLiveRows(table, page);
  pager($('#page'), page, offset => run(async () => { state.offset = offset; await render(); }));
}

function grid(table, columns, rows, recorded = false) {
  const headers = columns.map(column => table.columns.includes(column)
    ? sortHeading(table, column)
    : el('th', { scope: 'col' }, column));
  if (recorded) headers.unshift(sortHeading(table, changeColumn, 'Change'));
  return el('div', { class: 'table-scroll' }, el('table', { class: recorded ? 'recorded-rows' : null },
    el('thead', {}, el('tr', {}, headers)), el('tbody', {}, rows)));
}

function sortHeading(table, column, label = column) {
  const active = column === (state.sort?.column ?? table.primaryKey[0]);
  const descending = active && state.sort?.descending;
  return el('th', { scope: 'col', 'aria-sort': active ? (descending ? 'descending' : 'ascending') : null },
    el('button', {
      type: 'button', class: 'sort-header', 'data-column': column,
      onclick: event => run(() => sortRows(table, column, event.currentTarget)),
    }, label, el('span', { class: 'sort-arrow', 'aria-hidden': 'true' }, active ? (descending ? '↓' : '↑') : '↕')));
}

async function sortRows(table, column, button) {
  const activeColumn = state.sort?.column ?? table.primaryKey[0];
  const sort = { column, descending: activeColumn === column && !state.sort?.descending };
  const scrollLeft = button.closest('.table-scroll').scrollLeft;
  const focused = document.activeElement === button;
  Object.assign(state, { sort, offset: 0 });
  await render();
  const scroll = $('#content .table-scroll');
  if (state.sort !== sort || !scroll) return;
  scroll.scrollLeft = scrollLeft;
  if (focused) {
    const header = [...scroll.querySelectorAll('.sort-header')].find(item => item.dataset.column === column);
    header?.focus({ preventScroll: true });
  }
}

function valueCell(table, column, row) {
  return el('td', { class: 'value' }, cellValue(table, column, row));
}

function renderLiveRows(table, page) {
  const rows = page.items.map(row => el('tr', {}, table.columns.map(column => valueCell(table, column, row))));
  $('#content').replaceChildren(grid(table, table.columns, rows));
}

function renderRecordedRows(table, page) {
  const columns = new Set(table.columns);
  for (const entry of page.items) {
    for (const column of Object.keys(entry.change?.before ?? {})) columns.add(column);
    for (const column of Object.keys(entry.change?.after ?? {})) columns.add(column);
  }
  const summary = Object.entries(operations).map(([operation, label]) => {
    const entry = state.counts.find(count => count.table === table.name && count.operation === operation);
    return `${number(entry?.rows ?? 0)} ${label.toLowerCase()}`;
  }).join(' · ');
  const fields = [...columns];
  const rows = page.items.map(entry => {
    if (entry.change) return recordedRow(table, entry.change, fields);
    return el('tr', { class: 'row-unchanged' },
      el('td', {}, el('span', { class: 'muted unchanged-row-label' }, 'Unchanged')),
      fields.map(column => valueCell(table, column, entry.row)));
  });
  const contents = [];
  if (!state.key) contents.push(el('p', { class: 'event-summary' }, summary));
  contents.push(grid(table, fields, rows, true));
  $('#content').replaceChildren(...contents);
}

function recordedRow(table, event, columns) {
  const before = event.before ?? {};
  const after = event.after ?? {};
  const operation = event.operation.toLowerCase();
  const change = el('td', { class: 'row-operation', title: JSON.stringify(event.key) },
    el('span', { class: `pill ${operation}` }, operations[event.operation]),
    el('span', { class: 'row-event mono muted' }, `#${event.event} · ${dolt ? 'commit' : 'tx'} ${event.transaction}`));
  const cells = columns.map(column => {
    if (event.operation === 'UPDATE' && JSON.stringify(before[column]) !== JSON.stringify(after[column])) {
      return el('td', { class: 'value changed-value' }, labeledValue(table, column, 'Before', before), labeledValue(table, column, 'After', after));
    }
    return valueCell(table, column, event.operation === 'DELETE' ? before : after);
  });
  return el('tr', { class: `row-${operation}` }, change, cells);
}

function labeledValue(table, column, label, row) {
  return el('div', { class: 'version-value' }, el('small', {}, label),
    cellValue(table, column, row, `${column} ${label.toLowerCase()}`));
}

async function run(action) {
  try { await action(); }
  catch (error) { feedback(error.message, true); }
}

async function changeRecording(start) {
  if (working) return;
  working = true;
  recordingStatus();
  try {
    const session = start ? await post('/recordings/start', state.branch ? { branch: state.branch } : {})
      : await post(`/recordings/${state.active.id}/stop`);
    state.sessionsOffset = 0;
    await catalog();
    await openRecording(session.id);
    feedback(start ? `Recording ${session.id} started.` : `Recording ${session.id} stopped.`);
  } finally {
    working = false;
    recordingStatus();
  }
}

async function refreshView() {
  await catalog();
  if (state.recording) {
    const stamp = ++request;
    const data = await recordingData(state.recording.id);
    if (stamp !== request) return;
    if (!data) return recoverRecording(stamp, state.table, state.key);
    const [recording, counts] = data;
    Object.assign(state, { recording, counts });
    renderNavigation();
  }
  await render();
}

$('#start').onclick = () => run(() => changeRecording(true));
$('#stop').onclick = () => run(() => changeRecording(false));
$('#refresh').onclick = () => run(async () => {
  await refreshView();
  feedback('Refreshed.');
});
$('#live-rows').onclick = () => run(() => openLiveRows(state.table, state.key));
$('#inspect-branch').onchange = event => run(async () => {
  state.branch = event.target.value;
  await openLiveRows(state.table, state.key);
});
$('#show-all-rows').onclick = () => run(() => openTable(state.table));
$('#operation').replaceChildren(option('', 'All rows'), option('CHANGED', 'Changed'),
  ...Object.entries(operations).map(([kind, label]) => option(kind, label)), option('UNCHANGED', 'Unchanged'));
$('#operation').onchange = event => run(async () => {
  Object.assign(state, { operation: event.target.value, offset: 0 });
  await render();
});

async function restoreView() {
  const saved = new URLSearchParams(location.hash.slice(1));
  const recording = saved.get('recording');
  const table = state.tables.find(item => !item.changes && item.name === saved.get('table'))?.name;
  const key = table && saved.has('key') ? JSON.parse(saved.get('key')) : null;
  if (state.branches.includes(saved.get('branch'))) {
    state.branch = saved.get('branch');
    $('#inspect-branch').value = state.branch;
  }
  state.operation = '';
  if (recording && /^\d+$/.test(recording)) {
    if (state.recording?.id !== Number(recording)) await openRecording(Number(recording), table, key);
    else await openTable(table ?? state.table, key);
  } else await openLiveRows(table, key);
}

run(async () => {
  const experiments = await experimentSelector('inspector');
  dolt = experiments.current.backend === 'dolt';
  $('#storage-label').textContent = dolt ? experiments.current.name : `${experiments.current.name} · mpslab`;
  $('#branch-field').hidden = !dolt;
  await catalog();
  window.addEventListener('hashchange', () => run(restoreView));
  await restoreView();
  window.addEventListener('focus', () => { if (!working) run(refreshView); });
});
