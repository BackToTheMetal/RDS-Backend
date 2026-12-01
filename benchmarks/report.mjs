import assert from 'node:assert/strict';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { footprint, payload, profiles, readResults, summarize, throughput, times } from './metrics.mjs';

const [directory = 'build/benchmark-1k', destination = 'reports/persistence-benchmark.html', baselineDirectory] = process.argv.slice(2);
const all = readResults(directory);
const baseline = baselineDirectory ? readResults(baselineDirectory) : null;
const host = JSON.parse(readFileSync(join(directory, 'host.json'), 'utf8'));
const readLines = file => readFileSync(join(directory, file), 'utf8').trim().split(/\r?\n/).map(line => JSON.parse(line));
const plans = readLines('pg-plans.jsonl');
const rootPageCheckpoints = readLines('pg-root-page-checkpoint.jsonl');
const postgresProfiles = profiles.filter(([id]) => id.startsWith('postgres'));
const postgresNames = postgresProfiles.map(([, name]) => name);
const suspensionFile = join(directory, 'suspended-timings.json');
const suspended = existsSync(suspensionFile) ? JSON.parse(readFileSync(suspensionFile, 'utf8')) : [];
for (const sample of suspended) {
  const result = all.history.get(sample.profile);
  const originalCount = result.data.length;
  result.data = result.data.filter(row => row.type !== 'sample' || row.scenario !== sample.scenario
    || row.depth !== sample.depth || row.nanos !== sample.nanos);
  assert.equal(result.data.length, originalCount - 1, 'Suspension marker must identify one raw sample');
}
const label = id => profiles.find(([key]) => key === id)?.[1] ?? id;
const esc = string => String(string).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;');
const integer = n => n.toLocaleString('en-US');
const decimal = n => n < 1 ? n.toFixed(2) : n < 10 ? n.toFixed(2) : n.toFixed(1);
const ms = n => decimal(n) + ' ms';
const size = n => n < 1024 ? integer(n) + ' B' : n < 1024 ** 2 ? decimal(n / 1024) + ' KiB' : decimal(n / 1024 ** 2) + ' MiB';
const seconds = n => (n / 1000).toFixed(1) + ' s';
const fmt = group => group
  ? '<span title="n = ' + group.count + '"><strong>' + ms(group.p50) + '</strong><small>'
    + (group.count === 1 ? '1 run' : ms(group.p95) + ' p95') + '</small></span>'
  : '<span class="dim">Unavailable</span>';
const totalSamples = phase => profiles.reduce((sum, [id]) => sum + all[phase].get(id).data.filter(row => row.type === 'sample').length, 0);

for (const phase of Object.keys(all)) {
  for (const [id] of profiles) assert.ok(all[phase].get(id)?.complete, phase + ' is incomplete for ' + id);
}
const first = all.history.get('postgres').meta;
const depth = first.depthGoal;
const depths = [0, 100, depth / 4, depth];
const scale = all.scale.get('postgres').meta;
const rest = all.rest.get('postgres').meta;
for (const [id] of profiles) {
  assert.equal(all.history.get(id).meta.logicalBytes, first.logicalBytes, 'Fixture sizes differ');
  assert.equal(all.history.get(id).meta.targetBytes, 1024);
  assert.equal(all.history.get(id).data.filter(row => row.scenario === 'growth').length
    + suspended.filter(row => row.profile === id && row.scenario === 'growth').length, depth);
  assert.equal(all.history.get(id).data.filter(row => row.scenario === 'branch-commit').length, 384);
  assert.equal(all.history.get(id).data.filter(row => row.scenario === 'fork').length, 32);
  assert.equal(all.scale.get(id).meta.roots, scale.roots);
  assert.equal(all.rest.get(id).meta.seed, rest.seed);
  if (baseline) {
    for (const phase of Object.keys(all)) assert.ok(baseline[phase].get(id)?.complete, 'Baseline is incomplete for ' + id);
    assert.equal(baseline.history.get(id).meta.logicalBytes, first.logicalBytes);
    assert.equal(baseline.history.get(id).meta.depthGoal, depth);
    assert.equal(baseline.history.get(id).meta.targetBytes, first.targetBytes);
    assert.equal(baseline.scale.get(id).meta.roots, scale.roots);
    assert.equal(baseline.rest.get(id).meta.seed, rest.seed);
  }
}

const hist = (id, op, at) => times(all.history.get(id), 'history', op, row => row.depth === at);
const shape = (id, op) => times(all.history.get(id), 'shape', op);
const api = (id, op) => times(all.rest.get(id), 'rest', op);
const branch = (id, op, count) => times(all.history.get(id), 'branches', op, row => row.branches === count);
const scaled = (id, op, at) => times(all.scale.get(id), 'history', op, row => row.depth === at);

function table(caption, rows, headings = profiles.map(([, name]) => name)) {
  return '<div class="table-wrap"><table><caption>' + esc(caption) + '</caption><thead><tr><th scope="col">Measurement</th>'
    + headings.map(name => '<th scope="col">' + esc(name) + '</th>').join('')
    + '</tr></thead><tbody>' + rows.map(([name, cells]) => '<tr><th scope="row">' + esc(name) + '</th>'
      + cells.map(cell => '<td>' + cell + '</td>').join('') + '</tr>').join('') + '</tbody></table></div>';
}

function row(name, values) {
  return [name, profiles.map(([id]) => values(id))];
}

const shapeNames = [
  ['small-property', 'Property in a small root'],
  ['wide-property', 'Property in a 100-child root'],
  ['deep-property', 'Property at depth 40'],
  ['oversized-property', 'Replace a 64 KiB property'],
  ['early-insertion', 'Insert a first sibling'],
  ['subtree-move', 'Move an 11-node subtree'],
  ['batch-12', 'Edit 12 roots in one commit'],
];
const readNames = [
  ['root-page', 'List 25 roots'],
  ['head-snapshot', 'Reconstruct the current snapshot'],
  ['historical-snapshot', 'Reconstruct an earlier snapshot'],
  ['history-first-page', 'Read the latest 25 commits'],
  ['history-oldest-page', 'Read the oldest 25 commits'],
  ['branch-list', 'List branch refs'],
];
const charts = Object.fromEntries(readNames.map(([operation, name]) => [operation, {
  name,
  series: profiles.map(([id, title]) => ({ title, values: depths.map(n => hist(id, operation, n).p50) })),
}]));
const matureListing = profiles.toSorted(([a], [b]) => hist(a, 'root-page', depth).p50 - hist(b, 'root-page', depth).p50)[0][0];
const matureSnapshot = profiles.toSorted(([a], [b]) => hist(a, 'head-snapshot', depth).p50 - hist(b, 'head-snapshot', depth).p50)[0][0];
const firstOpen = profiles.toSorted(([a], [b]) => api(a, 'historical-root-first-open').p50 - api(b, 'historical-root-first-open').p50)[0][0];
const wideFastest = profiles.toSorted(([a], [b]) => shape(a, 'wide-property').p50 - shape(b, 'wide-property').p50)[0][0];
const mergeFastest = profiles.filter(([id]) => id !== 'postgres').sort(([a], [b]) =>
  times(all.history.get(a), 'merge', 'independent-roots').p50 - times(all.history.get(b), 'merge', 'independent-roots').p50)[0][0];
const wideWhole = payload(all.history.get('postgres'), 'wide-property').bytes.p50;
const wideBlock = payload(all.history.get('postgres-blocks'), 'wide-property').bytes.p50;
const nativeWhole = payload(all.history.get('dolt'), 'wide-property').bytes.p50;
const nativeBlock = payload(all.history.get('dolt-blocks'), 'wide-property').bytes.p50;
const ratio = (a, b) => (a / b).toFixed(1) + '×';
const growthWindow = 200;
const scope = integer(Object.keys(all).reduce((sum, phase) => sum + totalSamples(phase), 0));
const ver = profiles.map(([id, name]) => name + ' ' + all.history.get(id).meta.engine);
const growthMedian = (id, last) => times(all.history.get(id), 'growth', null,
  sample => last ? sample.depth > depth - growthWindow : sample.depth <= growthWindow).p50;
const repeated = (id, op) => times(all.recheck.get(id), 'repeat', op).p50;
const matureRepeat = profiles.toSorted(([a], [b]) => repeated(a, 'head-snapshot') - repeated(b, 'head-snapshot'))[0][0];
const lastWrites = profiles.toSorted(([a], [b]) => growthMedian(a, true) - growthMedian(b, true))[0][0];
const nativeRootSize = footprint(all.history.get('dolt'), 'branched', depth, 33);
const nativeBlockSize = footprint(all.history.get('dolt-blocks'), 'branched', depth, 33);
const largeBlockWrite = payload(all.history.get('dolt-blocks'), 'oversized-property').bytes.p50;
const planRows = ['initial', 'mature'].map(checkpoint => [
  checkpoint === 'initial' ? 'Seed revision' : 'Head after ' + integer(depth) + ' commits',
  ['postgres', 'postgres-blocks'].map(id => {
    const plan = plans.find(item => item.profile === id && item.checkpoint === checkpoint);
    assert.equal(plan.ancestors, checkpoint === 'initial' ? 1 : depth + 1);
    const scans = plan.commitScans.filter(scan => scan.loops > 1).map(scan => esc(scan.type) + ' × ' + integer(scan.loops));
    return '<strong>' + integer(plan.ancestors) + ' commits</strong><small>' + ms(plan.executionMs) + ' SQL execution</small>'
      + (scans.length ? '<small>' + scans.join(', ') + '</small>' : '');
  }),
]);
const checkpointPlanRows = [
  ['Default root-page query', 'defaultQuery'],
  ['Single parent lookup per recursion step', 'parentLookup'],
].map(([title, key]) => [
  title,
  ['postgres', 'postgres-blocks'].map(id => {
    const checkpoint = rootPageCheckpoints.find(item => item.profile === id);
    assert.equal(checkpoint.commitRows, depth + 1 + 8 * 12);
    const trial = checkpoint[key];
    assert.equal(trial.plan.ancestors, depth + 1);
    const scan = trial.plan.commitScans.find(item => item.loops > 1);
    return fmt(summarize(trial.samples.map(duration => duration / 1e6)))
      + (scan ? '<small>' + esc(scan.type) + ' × ' + integer(scan.loops)
        + ' · ' + integer(scan.rowsPerLoop) + (scan.rowsPerLoop === 1 ? ' row' : ' rows') + ' per scan</small>' : '');
  }),
]);

const catalog = id => rootPageCheckpoints.find(item => item.profile === id).catalog;
const postgresRow = (name, value) => [name, postgresProfiles.map(([id]) => value(id))];
const compare = (before, after) => '<strong>' + ms(before.p50) + ' → ' + ms(after.p50)
  + '</strong><small>p95 ' + ms(before.p95) + ' → ' + ms(after.p95) + '</small>';
const mainRootPage = (runs, id, refs) => times(runs.history.get(id), 'branches', 'root-page', row => row.branches === refs);
const catalogComparisons = baseline && [
  ['Main root page · 1 ref', (runs, id) => times(runs.history.get(id), 'history', 'root-page', row => row.depth === depth)],
  ['Main root page · 9 refs', (runs, id) => mainRootPage(runs, id, 9)],
  ['Main root page · 33 refs', (runs, id) => mainRootPage(runs, id, 33)],
  ['Mature root page · repeat', (runs, id) => times(runs.recheck.get(id), 'repeat', 'root-page')],
  ['Root page on 2,000-root model', (runs, id) => times(runs.scale.get(id), 'history', 'root-page', row => row.depth === scale.depthGoal)],
  ['Agreement committed-root page', (runs, id) => times(runs.rest.get(id), 'rest', 'committed-root-page')],
  ['Agreement committed-root page · four clients', (runs, id) => times(runs.rest.get(id), 'rest', 'concurrent-root-page')],
].map(([name, group]) => row(name, id => compare(group(baseline, id), group(all, id))));
const catalogPlanRows = host.rootCatalog && [
  postgresRow('Query on an open JDBC connection', id => {
    const { lookup } = catalog(id);
    assert.equal(lookup.plan.ancestors, 0);
    assert.equal(lookup.plan.commitScans.length, 0);
    const scans = lookup.plan.catalogScans.map(scan => esc(scan.type) + ' · ' + integer(scan.rowsPerLoop) + ' rows');
    return fmt(summarize(lookup.samples.map(duration => duration / 1e6))) + '<small>' + scans.join(', ') + '</small>';
  }),
  postgresRow('SQL plan at offset 1,974 of 2,000 roots', id => {
    const plan = catalog(id).scalePage;
    assert.equal(plan.ancestors, 0);
    const scans = plan.catalogScans.map(scan => esc(scan.type) + ' · ' + integer(scan.rowsPerLoop) + ' rows');
    return '<strong>' + ms(plan.executionMs) + '</strong><small>' + scans.join(', ') + '</small>';
  }),
  postgresRow('Main catalog versions across ' + integer(depth + 1) + ' revisions', id => integer(catalog(id).mainVersions)),
  postgresRow('Catalogs and revision links after all adapter workloads', id =>
    integer(catalog(id).versions) + ' catalogs<small>' + integer(catalog(id).links) + ' links</small>'),
  postgresRow('Storage for catalog tables and indexes', id => size(catalog(id).bytes)),
];
function catalogMove(id, trial) {
  const rows = readLines('catalog-' + trial + '-' + id + '.jsonl');
  assert.equal(rows.find(item => item.type === 'meta')?.roots, 2000);
  assert.ok(rows.some(item => item.type === 'complete'));
  const result = { data: rows };
  const group = times(result, 'catalog', 'move-root');
  assert.equal(group.count, 32);
  const bytes = footprint(result, 'catalog-moves') - footprint(result, 'seeded');
  assert.ok(Number.isFinite(bytes), 'The metadata workload is missing its storage checkpoints');
  return { group, bytes };
}
const catalogMoves = host.rootCatalog && existsSync(join(directory, 'catalog-before-postgres.jsonl'))
  ? [
    postgresRow('Change a root’s folder in a 2,000-root catalog', id =>
      compare(catalogMove(id, 'before').group, catalogMove(id, 'current').group)),
    postgresRow('Database growth over 36 folder moves', id =>
      size(catalogMove(id, 'before').bytes) + ' → ' + size(catalogMove(id, 'current').bytes)),
  ]
  : [];

const scenarioRows = shapeNames.map(([operation, title]) => row(title, id => fmt(shape(id, operation))));
const byteRows = shapeNames.map(([operation, title]) => row(title, id => {
  const result = payload(all.history.get(id), operation);
  return '<strong>' + size(result.bytes.p50) + '</strong><small>' + result.rows.p50 + ' payload rows</small>';
}));
const storages = [
  ['Fresh database after migration', 'empty', 0, 0],
  ['After bulk initialization', 'seeded', 0, 1],
  ['After the main commit chain', 'main', depth, 1],
  ['After 32 topics with 12 commits each', 'branched', depth, 33],
].map(([title, stage, at, branches]) => row(title, id => size(footprint(all.history.get(id), stage, at, branches))));
const restOps = [
  ['generate-roots-job', 'Generate roots and commit'],
  ['generate-commits-job', 'Generate 3 edits per commit'],
  ['committed-root-page', 'Committed root page'],
  ['working-root-page', 'Resident working-copy root page'],
  ['working-copy-snapshot', 'Resident working-copy snapshot'],
  ['historical-root-first-open', 'Historical root on cache miss'],
  ['historical-root-cache-hit', 'Historical root on cache hit'],
  ['fork', 'Create a branch'],
  ['topic-first-open', 'Load a new branch working copy'],
  ['edit-and-commit', 'Submit an edit and publish'],
  ['concurrent-root-page', 'Committed root page with four clients'],
];
const report = `<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>MPS persistence benchmark</title>
<style>
  :root { color-scheme: light; --ink: #152939; --muted: #3c586c; --line: #d6e4eb; --paper: #f5f9fb; --blue: #17607e; }
  * { box-sizing: border-box; }
  body { margin: 0; color: var(--ink); background: var(--paper); font: 16px/1.55 system-ui, sans-serif; }
  header { background: #12374a; color: #f4fbfd; padding: 2.6rem max(1.1rem, calc((100% - 1080px)/2)); }
  h1 { font-size: clamp(2rem,5vw,3.4rem); line-height: 1.04; margin: 0; letter-spacing: -.045em; }
  header p { margin: .8rem 0 0; color: #ddedf3; max-width: 65ch; }
  main { max-width: 1128px; margin: auto; padding: 0 1.25rem 3rem; }
  nav { display: flex; flex-wrap: wrap; gap: .55rem 1.1rem; padding-block: .9rem; border-bottom: 1px solid var(--line); }
  a { color: var(--blue); text-underline-offset: .18em; }
  h2 { margin: 1.9rem 0 .55rem; font-size: 1.6rem; letter-spacing: -.025em; }
  h3 { margin: 1.15rem 0 .45rem; font-size: 1.1rem; }
  p, ul { margin: 0 0 .8rem; }
  .panel, .table-wrap { border: 1px solid var(--line); border-radius: 8px; background: white; margin-block: .8rem; }
  .panel { padding: 1rem 1.1rem; }
  .headline { border-left: 4px solid #2b8a77; background: #f6fbf9; }
  .table-wrap { overflow-x: auto; }
  table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; text-align: left; min-width: 670px; }
  caption { text-align: left; font-weight: 690; padding: .6rem .8rem; }
  thead { background: #e8f1f6; }
  th, td { padding: .5rem .72rem; border-top: 1px solid var(--line); vertical-align: top; }
  thead th:not(:first-child), td { width: 16%; }
  tbody th { font-weight: 570; }
  tbody tr:nth-child(even) { background: #f8fbfc; }
  td small { display: block; color: var(--muted); font-size: .76rem; }
  .dim, .note { color: var(--muted); }
  .note { font-size: .9rem; }
  .chart-tools { display: flex; flex-wrap: wrap; align-items: center; gap: .7rem; }
  select { font: inherit; color: var(--ink); padding: .35rem; }
  canvas { display: block; width: 100%; height: 280px; margin: .3rem 0 .4rem; }
  .legend { display: flex; flex-wrap: wrap; gap: .5rem 1rem; font-size: .87rem; }
  .legend i { display: inline-block; width: .75rem; height: .75rem; margin-right: .28rem; border-radius: 999px; }
  code { font-size: .86em; }
  @media print { header { background: white; color: var(--ink); padding: 1rem 0; } header p { color: var(--muted); } main { padding: 0; } nav { display: none; } .table-wrap, .panel { break-inside: avoid; } table { min-width: 0; } }
</style>
<header>
  <h1>MPS persistence benchmark</h1>
  <p>Four storage profiles with a 1 KiB target for block layouts. ${host.rootCatalog ? 'This rerun measures the shared root catalog in both PostgreSQL profiles.' : 'Measurements cover edits, full model reads, branch growth, retained revisions, and the Agreement editor API.'}</p>
</header>
<main>
<nav aria-label="Report contents">
  <a href="#conclusion">Conclusion</a>${host.rootCatalog ? '<a href="#postgres-root-page">Root catalog</a>' : ''}<a href="#history">History</a><a href="#edits">Edits</a>
  <a href="#branches">Branches</a><a href="#scale">Larger corpus</a><a href="#editor">Editor API</a><a href="#review">Coverage</a>
</nav>
<section id="conclusion">
  <h2>Conclusion</h2>
  <div class="panel headline">
    ${catalogComparisons ? '<p>After 2,000 commits and at nine refs, the 25-root page went from <strong>'
      + ms(mainRootPage(baseline, 'postgres', 9).p50) + ' to ' + ms(mainRootPage(all, 'postgres', 9).p50)
      + '</strong> in PostgreSQL and from <strong>' + ms(mainRootPage(baseline, 'postgres-blocks', 9).p50)
      + ' to ' + ms(mainRootPage(all, 'postgres-blocks', 9).p50)
      + '</strong> in PostgreSQL Blocks. Both use the catalog to seek the page directly.</p>' : ''}
    <p>Choose the layout for the operation the model spends time on. With ${integer(depth)} commits, ${label(matureListing)} had the lowest median root-page latency at <strong>${ms(hist(matureListing, 'root-page', depth).p50)}</strong>. ${label(matureSnapshot)} had the lowest median full reconstruction at <strong>${ms(hist(matureSnapshot, 'head-snapshot', depth).p50)}</strong>.</p>
    <p>For a local edit to a wide root, blocks published much less JSON. PostgreSQL went from ${size(wideWhole)} to ${size(wideBlock)} (${ratio(wideWhole, wideBlock)}), and Dolt went from ${size(nativeWhole)} to ${size(nativeBlock)} (${ratio(nativeWhole, nativeBlock)}). The lowest median commit time for that edit was ${label(wideFastest)} at <strong>${ms(shape(wideFastest, 'wide-property').p50)}</strong>.</p>
    <p>In the actual Agreement editor API, ${label(firstOpen)} had the lowest median first access to a historical root at ${ms(api(firstOpen, 'historical-root-first-open').p50)}. Use the editor results for perceived load times and the adapter results for the cost of durable operations.</p>
    <p>For a branch-heavy testbed, I would start with <strong>${label(mergeFastest)}</strong> for its merge performance. ${label(lastWrites)} led the last 200 writes at ${ms(growthMedian(lastWrites, true))}, and ${label(matureRepeat)} led the mature snapshot repeat at ${ms(repeated(matureRepeat, 'head-snapshot'))}. PostgreSQL Blocks is worth revisiting after reducing ancestry work on publish. Its median rose from ${ms(growthMedian('postgres-blocks', false))} in the first 200 commits to ${ms(growthMedian('postgres-blocks', true))} in the last 200.</p>
    <p>Small blocks are most useful for frequent changes inside large roots. A change to the 64 KiB property published ${size(largeBlockWrite)} of inline block JSON. In this mixed run the on-disk Dolt object store was ${size(nativeRootSize)} with whole roots and ${size(nativeBlockSize)} with blocks after adding the 32 topics.</p>
    <p>PostgreSQL Blocks reconstructed the mature head in ${ms(branch('postgres-blocks', 'head-snapshot', 33).p50)} in this run and ${ms(repeated('postgres-blocks', 'head-snapshot'))} in the repeat. ${host.rootCatalog ? 'Block payload and node location reads still resolve version history.' : 'The separate query probe measures root-page lookups.'}</p>
  </div>
</section>
${host.rootCatalog ? (
  '<section id="postgres-root-page"><h2>Shared PostgreSQL root catalogs</h2>'
  + '<p>Each committed revision links to an immutable list of root summaries. Revisions share the list when root summaries stay the same. A catalog edit copies the summaries for that model and computes a new display order.</p>'
  + (catalogComparisons ? table('Median adapter and API latency before → after', catalogComparisons)
    + '<p class="note">The baseline and rerun use the same workloads on the same machine in separate passes. Both Dolt profiles serve as controls for run-to-run variation. The mature repeat uses fresh JVMs, and the SQL probe isolates query cost on an open connection.</p>' : '')
  + table('Catalog query and storage on the mature databases', catalogPlanRows, postgresNames)
  + '<p class="note">The SQL probe verified the same root page against the legacy query and counted zero ancestor rows for the catalog plans. The timings exclude connection setup.</p>'
  + (catalogMoves.length ? table('Publish latency for root metadata changes before → after', catalogMoves, postgresNames)
    + '<p class="note">Each build ran 32 measured folder changes from fresh 2,000-root databases after four warmups, with recording off. Every change creates one catalog in the new build. Model trees keep the same payload.</p>' : '')
  + '</section>'
) : ''}
<section id="history">
  <h2>History depth</h2>
  <p>The mixed corpus contains ${first.roots} roots, ${integer(first.nodes)} nodes, and ${size(first.logicalBytes)} of serialized tree JSON. Each profile received the same ${integer(depth)} first-parent commits.</p>
  <figure class="panel">
    <div class="chart-tools"><label for="metric">Median latency by checkpoint</label>
      <select id="metric">${readNames.map(([id, title]) => '<option value="' + id + '"' + (id === (host.rootCatalog ? 'root-page' : 'head-snapshot') ? ' selected' : '') + '>' + esc(title) + '</option>').join('')}</select>
    </div>
    <canvas id="history-chart" aria-label="Median adapter latency by depth. The table below lists measured times."></canvas>
    <div class="legend" id="legend"></div>
  </figure>
  ${table('Read latency at the first and last checkpoints', readNames.flatMap(([op, title]) => [
    row(title + ' · initial', id => fmt(hist(id, op, 0))),
    row(title + ' · ' + integer(depth) + ' commits', id => fmt(hist(id, op, depth))),
  ]))}
  <p class="note">The final historical snapshot reads the revision at depth ${integer(depth / 4)}. The oldest history page uses an offset close to the beginning of the commit chain. Each read group at a checkpoint has 32 observations.</p>
  ${table('Mature read repeat in new JVMs', [
    row('Root page after 33 refs · first run', id => fmt(branch(id, 'root-page', 33))),
    row('Root page · repeat', id => fmt(times(all.recheck.get(id), 'repeat', 'root-page'))),
    row('Current snapshot after 33 refs · first run', id => fmt(branch(id, 'head-snapshot', 33))),
    row('Current snapshot · repeat', id => fmt(times(all.recheck.get(id), 'repeat', 'head-snapshot'))),
  ])}
  <p class="note">The repeat loads the same mature database from a new JVM after all phases of the first pass, including the edit scenarios. Each repeat group has 32 observations.</p>
  ${table('Mixed commit stream', [
    row('First ' + growthWindow + ' commits', id => fmt(times(all.history.get(id), 'growth', null, sample => sample.depth <= growthWindow))),
    row('Last ' + growthWindow + ' commits', id => fmt(times(all.history.get(id), 'growth', null, sample => sample.depth > depth - growthWindow))),
    row('Time spent in publish calls across the stream', id => seconds(all.history.get(id).data.filter(sample => sample.scenario === 'growth').reduce((sum, sample) => sum + sample.nanos, 0) / 1e6)),
  ])}
  ${suspended.length ? '<p class="note">Windows sleep overlapped '
    + integer(suspended.length) + ' timed PostgreSQL Blocks writes at commit depths '
    + suspended.map(row => integer(row.depth)).join(', ')
    + '. The run completed all commits. Timing summaries omit those intervals, and the raw samples are preserved.</p>' : ''}
  ${table('Legacy ancestry query on the saved PostgreSQL databases', planRows, postgresNames)}
  <p class="note">The legacy query walks the first-parent chain, selects the latest commit_roots row for each root, then sorts and limits the results. These plans use the saved databases after all adapter workloads.</p>
  ${host.rootCatalog ? '<div>' : '<div id="postgres-root-page">'}
  ${table('Legacy root-page query on the reconstructed nine-ref checkpoint', checkpointPlanRows, postgresNames)}
  <p class="note">The checkpoint rebuild uses the saved first-parent history of main and the first eight topics in temporary tables with the original indexes. The default plan can scan the entire commits table at each recursive step. The parent lookup uses a lateral subquery with LIMIT 1 to let PostgreSQL look up each parent by primary key.</p>
  <p class="note">Each median covers seven executions on an open JDBC connection with a fresh plan for each statement. Both queries returned the same root page. The original run recorded call times. These execution plans come from the reconstructed checkpoint.</p>
  </div>
</section>
<section id="edits">
  <h2>Edit and commit scenarios</h2>
  <p>A dedicated branch starts at the seeded revision. Each operation has 32 measured commits after four warmups. Insertion timers cover inserting the sibling, with cleanup commits between samples. Subtree moves alternate direction.</p>
  ${table('Durable publish latency by edit type', scenarioRows)}
  ${table('Logical JSON payload published per edit', byteRows)}
  <p class="note">Payload figures are medians from four actual commit diffs per operation. They count UTF-8 JSON for inserted or updated payload rows. Index rows, SQL overhead, compression, and internal storage reuse are outside that byte count.</p>
  ${table('Physical database footprint at matched checkpoints', storages)}
  <p class="note">PostgreSQL uses pg_database_size, including indexes and TOAST, with WAL outside the measure. Dolt uses the file sizes under the database’s .dolt/noms object store. Each row includes the engine’s own metadata and uses engine defaults for compression and cleanup.</p>
</section>
<section id="branches">
  <h2>Branch fan-out and merge</h2>
  <p>After ${integer(depth)} main commits, each profile forked 32 branches. Half started from the main tip and half from depth ${integer(depth / 4)}. Every topic received 12 edits. The stage with 33 refs includes main.</p>
  ${table('Read and fork performance as refs accumulate', [
    row('Create a ref from the main tip', id => fmt(times(all.history.get(id), 'fork', 'from-head'))),
    row('Create a ref from the historical revision', id => fmt(times(all.history.get(id), 'fork', 'from-history'))),
    row('List branches · 9 refs', id => fmt(branch(id, 'branch-list', 9))),
    row('List branches · 33 refs', id => fmt(branch(id, 'branch-list', 33))),
    row('List main roots · 9 refs', id => fmt(branch(id, 'root-page', 9))),
    row('List main roots · 33 refs', id => fmt(branch(id, 'root-page', 33))),
    row('Reconstruct main · 9 refs', id => fmt(branch(id, 'head-snapshot', 9))),
    row('Reconstruct main · 33 refs', id => fmt(branch(id, 'head-snapshot', 33))),
    row('Reconstruct the last topic · 33 refs', id => fmt(branch(id, 'topic-snapshot', 33))),
    row('Publish on a topic forked at depth ' + integer(depth / 4), id =>
      fmt(times(all.history.get(id), 'branch-commit', null, sample => sample.branches % 2 === 0))),
    row('Publish on a topic forked at depth ' + integer(depth), id =>
      fmt(times(all.history.get(id), 'branch-commit', null, sample => sample.branches % 2 === 1))),
  ])}
  <p class="note">${host.rootCatalog ? 'The shared catalog serves main and topic root pages directly by commit ID.' : 'PostgreSQL root listing was already slow with only main. Rebuilding the nine-ref checkpoint reproduced repeated scans of the commits table.'} <a href="#postgres-root-page">See the root-page plans</a>.</p>
  ${table('Mature merge and conflict response', [
    row('Merge different roots', id => fmt(times(all.history.get(id), 'merge', 'independent-roots'))),
    row('Reject competing edits on the same property', id => fmt(times(all.history.get(id), 'merge', 'competing-value'))),
  ])}
  <p class="note">Whole-root PostgreSQL has no merge endpoint in this testbed. Two-parent merges preserved both edits. Competing edits returned 409 and retained the original target head. Each tested merge case has 12 measured requests.</p>
  ${table('Recording an identical edit stream on two forks', [
    row('Publish with recording off', id => fmt(times(all.recheck.get(id), 'recording', 'publish-control'))),
    row('Publish with recording active', id => fmt(times(all.recheck.get(id), 'recording', 'publish-recorded'))),
    row('First read of recorded change counts', id => fmt(times(all.recheck.get(id), 'recording', 'open-counts'))),
    row('Repeated read of recorded change counts', id => fmt(times(all.recheck.get(id), 'recording', 'repeat-counts'))),
  ])}
  <p class="note">Each fork edited the same 24 locations from the mature head using distinct strings of equal size. The control ran first. PostgreSQL captures row events on writes. Dolt computes recorded diffs when read, and the inspector caches them for a repeated access.</p>
</section>
<section id="scale">
  <h2>Larger corpus and simultaneous reads</h2>
  <p>A second, fresh dataset uses ${integer(scale.roots)} compact roots and ${integer(scale.nodes)} nodes. This separates root count from deep history. Each profile received ${scale.depthGoal} small commits.</p>
  ${table('Larger corpus, same operations', [
    row('Initialize the larger corpus', id => fmt(times(all.scale.get(id), 'seed', 'initialize'))),
    row('List a root page after ' + scale.depthGoal + ' commits', id => fmt(scaled(id, 'root-page', scale.depthGoal))),
    row('Reconstruct after ' + scale.depthGoal + ' commits', id => fmt(scaled(id, 'head-snapshot', scale.depthGoal))),
    row('Publish a compact edit', id => fmt(times(all.scale.get(id), 'growth', null))),
  ])}
  ${table('Four simultaneous read clients · completed calls per second', [
    row('Main root pages at 33 refs', id => decimal(throughput(all.history.get(id), 'branched', 'root-page').perSecond)),
    row('Main snapshots at 33 refs', id => decimal(throughput(all.history.get(id), 'branched', 'head-snapshot').perSecond)),
    row('Large-corpus root pages', id => decimal(throughput(all.scale.get(id), 'scale', 'root-page').perSecond)),
    row('Large-corpus full snapshots', id => decimal(throughput(all.scale.get(id), 'scale', 'head-snapshot').perSecond)),
  ])}
</section>
<section id="editor">
  <h2>Agreement editor API</h2>
  <p>The real Agreement sample used ${rest.roots} roots, ${rest.depthGoal} generated commits with three edits each, and ${rest.branchCount} independently edited topic branches. These timings include HTTP, response decoding, and working-copy model construction where called. Job latencies include up to one poll interval.</p>
  ${table('End-to-end API latency', restOps.map(([op, title]) => row(title, id => fmt(api(id, op)))))}
  ${table('Four simultaneous HTTP clients', [
    row('Committed root pages per second', id => decimal(throughput(all.rest.get(id), 'rest', 'root-page').perSecond)),
  ])}
</section>
<section id="review">
  <h2>Coverage review</h2>
  <div class="panel">
    <p>The first pass focused on long history and branch fan-out with a moderately sized model. The coverage review added the independent larger-corpus run to check root count, the Agreement run to measure the actual editor and cache, and mature reads in new JVMs to check repeatability. The repeat exposed substantial timing changes in PostgreSQL, so the diagnostic added a controlled query-plan comparison. Four-client runs check read contention under both data shapes.</p>
    <p>The adapter and API workloads, including repeats, produced ${scope} recorded latency observations.${catalogMoves.length ? ' The folder-move comparison contributed 128 additional publish timings across both builds and layouts.' : ''} At matched checkpoints the harness checked roots and their properties, descendants, and ordering. Merge cases checked both parents and verified the target head after a conflict.</p>
    <p>The evidence compares four current implementations on this machine, with warm loopback reads, one writer at a time, and fresh disposable databases. Repeated calls within a run estimate typical and tail latency for those conditions. Cross-machine variation, cold OS cache, remote network delays, and multiple writers are outside these results.</p>
  </div>
  <h3>Method</h3>
  <ul>
    <li>${esc(host.os)} ${esc(host.osVersion)}, ${esc(host.cpu)}, ${host.cores} cores and ${host.logical} logical CPUs, ${host.memoryGiB} GiB available to the OS.</li>
    <li>${esc(ver[0])} and ${esc(ver[2])} on isolated loopback engines. JetBrains Runtime ${esc(host.jvm)} and Node ${esc(host.node)}. Packing target 1,024 serialized UTF-8 bytes.</li>
    <li>Server JAR SHA-256 prefix <code>${esc(host.serverSha256?.slice(0, 16) ?? 'unavailable')}</code>. The 1 KiB target allows a larger single-node block.</li>
    <li>Adapter times include JDBC connection setup, SQL, serialization, and snapshot reconstruction. Model edits and input generation happen before the publish timer. Read groups discard three warmups and cycle through operations.</li>
    <li>The median uses the middle observations. p95 is the nearest rank. A single initialization or generation job is one wall-time observation. Smaller sample groups give a coarse tail estimate.</li>
  </ul>
  <details class="panel"><summary>Reproduce from the checkout</summary>
    <p>Pass a fresh <code>-Directory</code> to <code>benchmarks/start-engines.ps1</code>. Use that directory for <code>benchmarks/run-store.ps1 -Mode history</code> and <code>benchmarks/run-followups.ps1</code>. The scripts write JSON Lines samples and completion checks there. Run <code>node benchmarks/report.mjs</code> with the results directory and output HTML path.</p>
    ${host.rootCatalog ? '<p>For a comparison, pass the previous build as <code>-BaselineServerJar</code> to the follow-up script and the previous results directory as the third argument to <code>report.mjs</code>.</p>' : ''}
  </details>
</section>
</main>
<script>
  const model = ${JSON.stringify(charts).replaceAll('<', '\\u003c')};
  const checkpoints = ${JSON.stringify(depths)};
  const colors = ['#226781', '#b95e2e', '#396d4a', '#81458d'];
  const selector = document.querySelector('#metric');
  const canvas = document.querySelector('#history-chart');
  const legend = document.querySelector('#legend');
  function draw() {
    const selected = model[selector.value];
    const width = Math.max(280, canvas.clientWidth);
    const height = canvas.clientHeight;
    const pixels = window.devicePixelRatio || 1;
    canvas.width = width * pixels;
    canvas.height = height * pixels;
    const ctx = canvas.getContext('2d');
    ctx.scale(pixels, pixels);
    const left = 52, right = width - 22, top = 18, bottom = height - 44;
    const maximum = Math.max(...selected.series.flatMap(line => line.values)) * 1.08;
    const x = i => left + (right - left) * i / (checkpoints.length - 1);
    const y = value => bottom - (bottom - top) * value / maximum;
    ctx.font = '12px system-ui';
    for (let index = 0; index <= 4; index++) {
      const value = maximum * index / 4;
      ctx.beginPath();
      ctx.strokeStyle = '#d7e4eb';
      ctx.lineWidth = 1;
      ctx.moveTo(left, y(value));
      ctx.lineTo(right, y(value));
      ctx.stroke();
      ctx.fillStyle = '#385367';
      ctx.textAlign = 'right';
      ctx.fillText(value.toFixed(maximum < 12 ? 1 : 0), left - 7, y(value) + 4);
    }
    ctx.fillStyle = '#385367';
    ctx.textAlign = 'center';
    ctx.fillText('ms', 18, 15);
    checkpoints.forEach((stage, i) => ctx.fillText(stage.toLocaleString(), x(i), bottom + 20));
    ctx.fillText('First-parent commits after initialization', (left + right) / 2, height - 3);
    selected.series.forEach((line, index) => {
      ctx.beginPath();
      ctx.strokeStyle = colors[index];
      ctx.lineWidth = 2.5;
      line.values.forEach((value, i) => i ? ctx.lineTo(x(i), y(value)) : ctx.moveTo(x(i), y(value)));
      ctx.stroke();
      ctx.fillStyle = colors[index];
      line.values.forEach((value, i) => { ctx.beginPath(); ctx.arc(x(i), y(value), 3.7, 0, Math.PI * 2); ctx.fill(); });
    });
  }
  model[selector.value].series.forEach((line, index) => {
    const item = document.createElement('span');
    const swatch = document.createElement('i');
    swatch.style.backgroundColor = colors[index];
    item.append(swatch, line.title);
    legend.append(item);
  });
  selector.addEventListener('change', draw);
  new ResizeObserver(draw).observe(canvas);
  draw();
</script>
</html>`;

writeFileSync(destination, report);
console.log('Wrote ' + destination + ' from ' + scope + ' measured calls.');
console.log('Mature snapshots: ' + label(matureSnapshot) + ' ' + ms(hist(matureSnapshot, 'head-snapshot', depth).p50));
console.log('Historical editor first-open: ' + label(firstOpen) + ' ' + ms(api(firstOpen, 'historical-root-first-open').p50));
