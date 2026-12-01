import assert from 'node:assert/strict';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { footprint, payload, throughput, times } from './metrics.mjs';

const [directory = 'build/benchmark-gib', destination = 'reports/blocks-gigabyte-benchmark.html', trial = 'main'] = process.argv.slice(2);
const profiles = [['dolt-blocks', 'Dolt Blocks'], ['postgres-blocks', 'PostgreSQL Blocks']];
const host = JSON.parse(readFileSync(join(directory, 'host.json'), 'utf8'));
const snapshots = [
  ['seed', 'Seeded snapshot'],
  ['main', 'Main after branch workload'],
  ['historical', 'Historical main revision'],
  ['topic-from-history', 'Edited branch forked from history'],
  ['topic-from-tip', 'Edited branch forked from the tip'],
  ['merged', 'Merged snapshot'],
];
const merges = [
  ['independent-blocks', 'Merge edits to separate blocks of one root'],
  ['competing-block', 'Reject competing edits to the same block'],
];
const operations = [
  ['leaf-property', 'Change a leaf property'],
  ['inline-value', 'Replace a 16 KiB inline value'],
  ['early-sibling', 'Insert or remove an early sibling'],
  ['root-folder', 'Move a root to another folder'],
];
const runs = new Map(profiles.map(([id]) => {
  const file = 'gigabyte-' + trial + '-' + id + '.jsonl';
  const data = readFileSync(join(directory, file), 'utf8').trim().split(/\r?\n/).map(line => JSON.parse(line));
  return [id, { data, meta: data.find(row => row.type === 'meta'), corpus: data.find(row => row.type === 'corpus') }];
}));
const first = runs.get('dolt-blocks');
const { depthGoal: depth, topics, editsPerTopic, targetMiB, targetBytes, heapBytes } = first.meta;
const { logicalBytes, nodes, roots, importBatches, inlineValueBytes, fingerprint } = first.corpus;
const historical = Math.floor(depth / 4);
const checkpoints = [...new Set([0, 100, historical, Math.floor(depth / 2), depth])].filter(at => at <= depth).sort((a, b) => a - b);
const refCheckpoints = [...new Set([8, 24, topics])].filter(count => count <= topics).map(count => count + 1);
const matureRefs = topics + 1;
const sample = (id, scenario, operation, criteria) => times(runs.get(id), scenario, operation, criteria);
const mainEdits = (id, op, criteria) => sample(id, 'growth', op, criteria);
const read = (id, op, at, refs) => sample(id, refs === 1 ? 'history' : 'branches', op,
  row => row.depth === at && row.branches === refs);
const exhausted = (run, scenario, operation) => run.data.find(row =>
  row.type === 'resource-limit' && row.scenario === scenario && row.operation === operation);

for (const [id, run] of runs) {
  assert.ok(run.data.some(row => row.type === 'complete'), id + ' did not finish');
  assert.deepEqual(
    [run.meta.depthGoal, run.meta.topics, run.meta.editsPerTopic, run.meta.targetMiB, run.meta.targetBytes, run.meta.heapBytes],
    [depth, topics, editsPerTopic, targetMiB, targetBytes, heapBytes],
  );
  assert.deepEqual([run.corpus.logicalBytes, run.corpus.fingerprint, run.corpus.roots, run.corpus.nodes], [logicalBytes, fingerprint, roots, nodes]);
  assert.ok(logicalBytes >= targetMiB * 1024 ** 2);
  assert.equal(sample(id, 'seed', 'import-batch').count, importBatches);
  assert.equal(mainEdits(id, null).count, depth);
  assert.equal(sample(id, 'fork', null).count, topics);
  assert.equal(sample(id, 'branch-publish', null).count, topics * editsPerTopic);
  assert.equal(sample(id, 'history-read', 'roots-first').count, 24);
  assert.equal(sample(id, 'concurrent', 'roots-first').count, 80);
  for (const op of ['roots-first', 'roots-last', 'history-first']) {
    for (const at of checkpoints) assert.equal(read(id, op, at, 1).count, 24);
    for (const refs of refCheckpoints) assert.equal(read(id, op, depth, refs).count, 24);
  }
  assert.ok(run.data.filter(row => row.type === 'sample').every(row => Number.isFinite(row.nanos) && row.nanos > 0));
  for (const [op] of merges) assert.ok(sample(id, 'merge', op) || exhausted(run, 'merge', op), id + ' missing ' + op);
  for (const [op] of snapshots) {
    if (op === 'merged' && exhausted(run, 'merge', 'independent-blocks')) continue;
    assert.ok(sample(id, 'snapshot', op) || exhausted(run, 'snapshot', op), id + ' missing ' + op);
  }
}

const esc = value => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;');
const integer = value => value.toLocaleString('en-US');
const number = value => value < 10 ? value.toFixed(2) : value.toFixed(1);
const time = value => value >= 1000 ? number(value / 1000) + ' s' : number(value) + ' ms';
function size(bytes) {
  if (bytes < 1024) return integer(bytes) + ' B';
  if (bytes < 1024 ** 2) return number(bytes / 1024) + ' KiB';
  if (bytes < 1024 ** 3) return number(bytes / 1024 ** 2) + ' MiB';
  return (bytes / 1024 ** 3).toFixed(3) + ' GiB';
}
function stat(group) {
  if (!group) return 'Unavailable';
  const tail = group.count > 4 ? 'p95 ' + time(group.p95) + ' · ' + integer(group.count) + ' calls'
    : integer(group.count) + (group.count === 1 ? ' call' : ' calls · max ' + time(group.max));
  return '<strong>' + time(group.p50) + '</strong><small>' + tail + '</small>';
}
const row = (title, cells) => [title, profiles.map(([id]) => cells(id))];
function table(caption, rows) {
  return '<div class="table-wrap"><table><caption>' + esc(caption) + '</caption><thead><tr><th scope="col">Measurement</th>'
    + profiles.map(([, name]) => '<th scope="col">' + esc(name) + '</th>').join('')
    + '</tr></thead><tbody>' + rows.map(([title, cells]) => '<tr><th scope="row">' + esc(title) + '</th>'
      + cells.map(cell => '<td>' + cell + '</td>').join('') + '</tr>').join('') + '</tbody></table></div>';
}
function attempt(id, scenario, operation) {
  const group = sample(id, scenario, operation);
  const limit = exhausted(runs.get(id), scenario, operation);
  if (!limit) return stat(group);
  const timing = '<small>' + esc(limit.reason) + ' after ' + time(limit.nanos / 1e6) + '</small>';
  return group ? stat(group) + timing : '<strong>Resource limit</strong>' + timing;
}
function pair(values) {
  return profiles.map(([id, name]) => {
    const group = values(id);
    return name + ' ' + (group ? time(group.p50) : 'reached the heap limit');
  }).join(' and ');
}
const publishWindow = (id, at) => mainEdits(id, null, row => row.depth > Math.max(0, at - 100) && row.depth <= at);
const total = (id, scenario) => runs.get(id).data.filter(row => row.type === 'sample' && row.scenario === scenario)
  .reduce((sum, row) => sum + row.nanos / 1e6, 0);
const disk = (id, stage, at, refs) => size(footprint(runs.get(id), stage, at, refs));
const allSamples = [...runs.values()].reduce((sum, run) => sum + run.data.filter(row => row.type === 'sample').length, 0);
const limited = [...runs.values()].flatMap(run => run.data.filter(row => row.type === 'resource-limit'));
const planFile = join(directory, 'pg-history-plans.jsonl');
const historyPlans = trial === 'main' && existsSync(planFile)
  ? readFileSync(planFile, 'utf8').trim().split(/\r?\n/).map(line => JSON.parse(line))
  : [];
let historyPlanNote = '';
if (historyPlans.length) {
  const [before, after] = historyPlans;
  assert.equal(before.refs, 1);
  assert.equal(after.refs, matureRefs);
  assert.equal(before.ancestors, depth + importBatches + 1);
  assert.equal(after.ancestors, before.ancestors);
  assert.equal(after.tableRows - before.tableRows, topics * editsPerTopic);
  const scan = plan => esc(plan.parentScan.type) + ' × ' + integer(plan.parentScan.loops) + ' with '
    + integer(plan.parentScan.rows) + (plan.parentScan.rows === 1 ? ' row' : ' rows') + ' per loop';
  historyPlanNote = '<p class="note">The PostgreSQL history page took ' + time(read('postgres-blocks', 'history-first', depth, 1).p50)
    + ' at one ref and ' + time(read('postgres-blocks', 'history-first', depth, matureRefs).p50)
    + ' at ' + matureRefs + ' refs. A replay in temporary tables used the same ' + integer(before.ancestors)
    + ' main ancestors at both checkpoints. The one-ref plan used ' + scan(before) + ' and took ' + time(before.executionMs)
    + ' in SQL. The ' + matureRefs + '-ref plan used ' + scan(after) + ' and took ' + time(after.executionMs) + '.</p>';
}
const rangeChart = [
  ['publish', 'Main commit latency', id => checkpoints.map(at => at ? publishWindow(id, at).p50 : null)],
  ['roots-first', 'First page of 25 roots', id => checkpoints.map(at => read(id, 'roots-first', at, 1).p50)],
  ['roots-last', 'Final page of 25 roots', id => checkpoints.map(at => read(id, 'roots-last', at, 1).p50)],
  ['history-first', 'Latest 25 commits', id => checkpoints.map(at => read(id, 'history-first', at, 1).p50)],
].map(([key, title, values]) => [key, title, profiles.map(([id, name]) => ({ name, values: values(id) }))]);

const html = `<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Gigabyte-scale block persistence</title>
<style>
  :root { color-scheme: light; --ink: #192c39; --muted: #49606d; --line: #d4e2e7; --paper: #f4f8f9; --accent: #185c70; }
  * { box-sizing: border-box; }
  body { margin: 0; color: var(--ink); background: var(--paper); font: 16px/1.55 system-ui, sans-serif; }
  header { background: #132e3a; color: #f5fcff; padding: 2.5rem max(1.15rem, calc((100% - 1040px) / 2)); }
  header p { max-width: 66ch; margin: .8rem 0 0; color: #cbe2eb; }
  h1 { margin: 0; font-size: clamp(2rem, 5vw, 3.25rem); letter-spacing: -.045em; line-height: 1.06; }
  h2 { margin: 2rem 0 .55rem; font-size: 1.55rem; letter-spacing: -.025em; }
  a { color: var(--accent); text-underline-offset: .18em; }
  main { max-width: 1088px; margin: auto; padding: 0 1.25rem 3rem; }
  nav { display: flex; flex-wrap: wrap; gap: .45rem 1rem; padding-block: .85rem; border-bottom: 1px solid var(--line); }
  p { margin: 0 0 .75rem; }
  .panel, .table-wrap { border: 1px solid var(--line); border-radius: .55rem; background: white; margin: .75rem 0; }
  .panel { padding: 1rem 1.1rem; }
  .conclusion { border-left: 4px solid #26847c; background: #f5fcfa; }
  .conclusion p:last-child { margin-bottom: 0; }
  .table-wrap { overflow-x: auto; }
  table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; min-width: 495px; }
  caption { text-align: left; font-weight: 700; padding: .6rem .75rem; }
  th, td { text-align: left; padding: .48rem .75rem; border-top: 1px solid var(--line); vertical-align: top; }
  td { width: 24%; }
  tbody th { font-weight: 560; }
  thead th { background: #e7eff3; }
  tbody tr:nth-child(even) { background: #f8fbfc; }
  small { display: block; color: var(--muted); }
  .note { font-size: .9rem; color: var(--muted); }
  .plot-tools, .key { display: flex; flex-wrap: wrap; align-items: center; gap: .6rem; }
  select { padding: .3rem; font: inherit; color: inherit; }
  canvas { display: block; width: 100%; height: 250px; margin: .65rem 0 .2rem; }
  .key span { display: inline-flex; align-items: center; gap: .4rem; font-size: .86rem; }
  .key i { width: .7rem; height: .7rem; border-radius: 50%; }
  code { font-size: .86em; overflow-wrap: anywhere; }
  @media print { nav { display: none; } header { background: white; color: var(--ink); padding: 1rem 0; } header p { color: var(--muted); } main { padding: 0; } table { min-width: 0; } }
</style>
<header>
  <h1>Gigabyte-scale block persistence</h1>
  <p>Dolt Blocks and PostgreSQL Blocks on the same fixture with a ${integer(targetBytes)}-byte block target, ${integer(depth)} main commits, and ${topics} edited topic branches per profile.</p>
</header>
<main>
<nav aria-label="Report contents">
  <a href="#conclusion">Conclusion</a><a href="#fixture">Fixture</a><a href="#history">History depth</a><a href="#branches">Branches</a>
  <a href="#snapshots">Snapshots and merges</a><a href="#method">Method</a>
</nav>
<section id="conclusion">
  <h2>Conclusion</h2>
  <div class="panel conclusion">
    <p>The initial load spent ${time(total('postgres-blocks', 'seed'))} in PostgreSQL Blocks publish calls and ${time(total('dolt-blocks', 'seed'))} in Dolt Blocks.</p>
    <p>On ${size(logicalBytes)} of tree JSON and ${matureRefs} refs, the median 25-root page was ${pair(id => read(id, 'roots-first', depth, matureRefs))}. Reconstructing the full main snapshot took ${pair(id => sample(id, 'snapshot', 'main'))}.</p>
    <p>For the final ${Math.min(depth, 100)} commits on main, the median publish was ${pair(id => publishWindow(id, depth))}. By the end of the topic workload the databases occupied ${disk('dolt-blocks', 'branches', depth, matureRefs)} for Dolt Blocks and ${disk('postgres-blocks', 'branches', depth, matureRefs)} for PostgreSQL Blocks using the storage measures below.</p>
    <p>A merge across independent blocks took ${pair(id => sample(id, 'merge', 'independent-blocks'))}. The comparison includes validation of the full merged model.</p>
    ${limited.length ? '<p>The Java heap limit affected ' + integer(limited.length) + ' snapshot or merge cases. The tables show time to failure.</p>' : ''}
  </div>
</section>
<section id="fixture">
  <h2>Fixture and footprint</h2>
  <p>The deterministic corpus has <strong>${integer(roots)} roots and ${integer(nodes)} nodes</strong>. It combines wide and nested trees with references and ordered siblings. ${(inlineValueBytes / logicalBytes * 100).toFixed(1)}% of its JSON bytes are 16 KiB inline property values. The remaining bytes include packed nodes and structural metadata. Both generated corpora had the same SHA-256 fingerprint.</p>
  ${table('Bulk load and retained data', [
    row('Publish the corpus in ' + integer(importBatches) + ' batch commits', id => time(total(id, 'seed'))),
    row('After import', id => disk(id, 'seeded', 0, 1)),
    row('After ' + integer(depth) + ' main commits', id => disk(id, 'main', depth, 1)),
    row('After ' + integer(topics) + ' diverged topics', id => disk(id, 'branches', depth, matureRefs)),
    row('Growth from import through the topic workload', id =>
      size(footprint(runs.get(id), 'branches', depth, matureRefs) - footprint(runs.get(id), 'seeded', 0, 1))),
    row('After merge experiments', id => disk(id, 'after-merges', depth, matureRefs + 4)),
  ])}
  <p class="note">PostgreSQL uses <code>pg_database_size</code>, including indexes and TOAST. Dolt uses the size of its <code>.dolt/noms</code> object store. WAL, external logs, and working files are outside these figures.</p>
</section>
<section id="history">
  <h2>History depth</h2>
  <p>Main depth counts writes after import. The timed stream distributed edits across roots and included small leaf properties, replacements of inline values, early sibling insertions and removals, and root folder changes.</p>
  <figure class="panel">
    <div class="plot-tools"><label for="metric">Median latency by main depth</label>
      <select id="metric">${rangeChart.map(([id, title]) => '<option value="' + id + '">' + esc(title) + '</option>').join('')}</select>
    </div>
    <canvas id="history-chart" aria-label="Median latency at measured commit depths. Exact values are in the tables below."></canvas>
    <div class="key" id="legend"></div>
  </figure>
  ${table('Publish latency and payload bytes', [
    ...checkpoints.filter(Boolean).map(at => row('Most recent ' + Math.min(at, 100) + ' main writes at depth ' + integer(at), id => stat(publishWindow(id, at)))),
    row('Total time in ' + integer(depth) + ' main publish calls', id => time(total(id, 'growth'))),
    ...operations.map(([op, text]) => row(text, id => {
      const written = payload(runs.get(id), op);
      return stat(mainEdits(id, op)) + (written.bytes ? '<small>Median ' + size(written.bytes.p50) + ' in ' + number(written.rows.p50) + ' payload rows</small>' : '');
    })),
  ])}
  <p class="note">Payload rows describe new or replaced block JSON. Block memberships, node locations, and the database journal add separate storage work.</p>
  ${table('Read latency as the main history grows', checkpoints.flatMap(at => [
    row('First 25 roots · depth ' + integer(at), id => stat(read(id, 'roots-first', at, 1))),
    row('Final 25 roots · depth ' + integer(at), id => stat(read(id, 'roots-last', at, 1))),
    row('Latest 25 commits · depth ' + integer(at), id => stat(read(id, 'history-first', at, 1))),
  ]))}
</section>
<section id="branches">
  <h2>Branch fan-out</h2>
  <p>Half the topics forked from main depth ${integer(historical)} and half from depth ${integer(depth)}. Every branch received ${editsPerTopic} commits. The ref counts include <code>main</code>.</p>
  ${table('Branch creation and publication', [
    row('Fork from historical revision', id => stat(sample(id, 'fork', 'from-history'))),
    row('Fork from the main tip', id => stat(sample(id, 'fork', 'from-tip'))),
    row('Publish on early forks', id => stat(sample(id, 'branch-publish', null, item => item.depth === historical))),
    row('Publish on late forks', id => stat(sample(id, 'branch-publish', null, item => item.depth === depth))),
    row('Total time in ' + integer(topics * editsPerTopic) + ' topic publish calls', id => time(total(id, 'branch-publish'))),
  ])}
  ${table('Reading after the forks diverge', [
    ...refCheckpoints.flatMap(refs => [
      row('First 25 main roots · ' + refs + ' refs', id => stat(read(id, 'roots-first', depth, refs))),
      row('Latest 25 main commits · ' + refs + ' refs', id => stat(read(id, 'history-first', depth, refs))),
    ]),
    row('First 25 roots at historical revision · ' + matureRefs + ' refs', id => stat(sample(id, 'history-read', 'roots-first'))),
    row('First 25 main roots · four simultaneous clients', id => stat(sample(id, 'concurrent', 'roots-first'))),
    row('Root pages per second · four clients', id => number(throughput(runs.get(id), 'concurrent', 'roots-first').perSecond)),
  ])}
  ${historyPlanNote}
</section>
<section id="snapshots">
  <h2>Full snapshots and merges</h2>
  <p>Each successful full read rebuilt and verified every root, including node identities, properties, references, containment, and sibling order. The merge case edits separate blocks in the same root. The conflict case writes competing values to the same block.</p>
  ${table('Reconstruct entire revisions', snapshots.map(([op, title]) => row(title, id => attempt(id, 'snapshot', op))))}
  ${table('Merge and conflict handling', merges.map(([op, title]) => row(title, id => attempt(id, 'merge', op))))}
  <p class="note">Snapshot and merge groups have one or two observations. The merge times include the adapters’ validation and publishing work. Hashing reconstructed snapshots for verification happens after the timer.</p>
</section>
<section id="method">
  <h2>Method and coverage</h2>
  <ul>
    <li>${esc(host.os)} ${esc(host.osVersion)} with ${esc(host.cpu)}, ${host.cores} cores and ${host.memoryGiB} GiB RAM. Both Java clients used the same ${size(heapBytes)} heap cap.</li>
    <li>Dolt ${esc(first.meta.engine)}, PostgreSQL ${esc(runs.get('postgres-blocks').meta.engine)}, JetBrains Runtime ${esc(host.jvm)}. Server JAR SHA-256 prefix <code>${esc(host.serverSha256.slice(0, 16))}</code>.</li>
    <li>${integer(allSamples)} recorded calls. The run and report verify branch and commit counts, page results, the corpus fingerprint, full snapshots, and merge outcomes.</li>
    <li>Each profile ran sequentially in a fresh database on dedicated loopback engines. Adapter timings include JDBC and storage work. Fixture construction and snapshot verification run outside the timers. Root-page concurrency uses four readers. Writes use one client.</li>
    <li>PostgreSQL Blocks uses the shared catalog for paged root lists and first-parent history for block data. Dolt Blocks reads native revisions. Each adapter receives the edited root and publishes the affected blocks and index rows.</li>
    <li>Each seed batch added up to 16 roots through the normal publish path. The p95 uses the nearest observed rank. The first snapshot follows the import, with later reads sharing the running engines’ OS and database caches.</li>
  </ul>
  <details class="panel"><summary>Reproduce from the checkout</summary>
    <p>Use <code>benchmarks/start-engines.ps1</code> with a fresh directory. Pass that directory to <code>benchmarks/run-store.ps1 -Mode gigabyte -Profiles 'dolt-blocks','postgres-blocks'</code> and to <code>node benchmarks/report-gigabyte.mjs</code>. A 32 MiB pilot exercises the same operations with fewer commits.</p>
  </details>
</section>
</main>
<script>
  const datasets = ${JSON.stringify(Object.fromEntries(rangeChart.map(([key, title, values]) => [key, { title, values }])))};
  const checkpoints = ${JSON.stringify(checkpoints)};
  const groups = ['#016e79', '#9b4b27'];
  const selector = document.querySelector('#metric');
  const canvas = document.querySelector('#history-chart');
  const legend = document.querySelector('#legend');
  function draw() {
    const data = datasets[selector.value];
    const width = Math.max(canvas.clientWidth, 270), height = canvas.clientHeight;
    const ratio = window.devicePixelRatio || 1;
    canvas.width = width * ratio;
    canvas.height = height * ratio;
    const ctx = canvas.getContext('2d');
    ctx.scale(ratio, ratio);
    const left = 48, right = width - 19, top = 17, bottom = height - 34;
    const max = Math.max(...data.values.flatMap(item => item.values.filter(value => value !== null))) * 1.1;
    const x = depth => left + depth / checkpoints.at(-1) * (right - left);
    const y = value => bottom - value / max * (bottom - top);
    ctx.font = '12px system-ui';
    for (let i = 0; i <= 4; i++) {
      const value = max * i / 4;
      ctx.beginPath();
      ctx.strokeStyle = '#dce7ea';
      ctx.moveTo(left, y(value));
      ctx.lineTo(right, y(value));
      ctx.stroke();
      ctx.fillStyle = '#49606d';
      ctx.textAlign = 'right';
      ctx.fillText(value.toFixed(max < 15 ? 1 : 0), left - 6, y(value) + 4);
    }
    ctx.textAlign = 'center';
    const ticks = width >= 570 ? checkpoints.filter((value, index) => index !== 1 || value >= checkpoints.at(-1) * .09)
      : [0, checkpoints[Math.floor(checkpoints.length / 2)], checkpoints.at(-1)];
    for (const depth of ticks) ctx.fillText(depth.toLocaleString('en-US'), x(depth), height - 10);
    ctx.textAlign = 'left';
    ctx.fillText('ms', 4, 12);
    legend.replaceChildren();
    data.values.forEach((series, group) => {
      const label = document.createElement('span');
      const marker = document.createElement('i');
      marker.style.background = groups[group];
      label.append(marker, series.name);
      legend.append(label);
      ctx.beginPath();
      ctx.strokeStyle = ctx.fillStyle = groups[group];
      ctx.lineWidth = 2;
      const points = series.values.map((value, index) => value === null ? null : [x(checkpoints[index]), y(value)]).filter(Boolean);
      points.forEach(([a, b], index) => index ? ctx.lineTo(a, b) : ctx.moveTo(a, b));
      ctx.stroke();
      for (const [a, b] of points) {
        ctx.beginPath();
        ctx.arc(a, b, 3, 0, 2 * Math.PI);
        ctx.fill();
      }
    });
  }
  selector.addEventListener('change', draw);
  const observer = new ResizeObserver(draw);
  observer.observe(canvas);
  draw();
</script>
</html>`;
writeFileSync(destination, html);
console.log('Wrote ' + destination + ' from ' + integer(allSamples) + ' calls and ' + integer(limited.length) + ' resource limits.');
