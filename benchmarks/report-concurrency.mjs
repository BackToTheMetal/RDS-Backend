import assert from 'node:assert/strict';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve, sep } from 'node:path';
import { profiles, summarize } from './metrics.mjs';

const [runDirectory, output = 'reports/concurrency-100.html'] = process.argv.slice(2);
assert.ok(runDirectory, 'Supply the directory created by run-concurrency.ps1.');
const directory = resolve(runDirectory);
const reportFile = resolve(output);
const host = JSON.parse(readFileSync(join(directory, 'host.json'), 'utf8'));
const httpMaxRequests = host.httpMaxRequests ?? 16;
const doltVersion = [host.dolt].flat().find(line => line.startsWith('dolt version'));
const escape = value => String(value).replace(/[&<>"]/g, character =>
  ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[character]);
const link = (path, label) => {
  const href = relative(dirname(reportFile), resolve(path)).split(sep).map(encodeURIComponent).join('/');
  return `<a href="${href}">${escape(label)}</a>`;
};
const number = new Intl.NumberFormat('en-GB');
const pct = (part, total) => (100 * part / total).toFixed(1) + '%';
const ms = value => value == null ? '—' : value.toFixed(1) + ' ms';
const success = row => row.status >= 200 && row.status < 300;
const latency = rows => summarize(rows.filter(success).map(row => row.nanos / 1e6));

function outcomes(rows) {
  return {
    ok: rows.filter(success).length,
    conflicts: rows.filter(row => row.status === 409).length,
    busy: rows.filter(row => row.status === 503).length,
    other: rows.filter(row => !success(row) && ![409, 503].includes(row.status)).length,
  };
}

function loadProfile(id, label) {
  const path = join(directory, `${id}.jsonl`);
  const rows = readFileSync(path, 'utf8').trim().split(/\r?\n/).map(line => JSON.parse(line));
  const meta = rows.find(row => row.type === 'meta');
  const completed = rows.find(row => row.type === 'complete');
  const paced = rows.find(row => row.type === 'phase' && row.scenario === 'paced');
  const burst = rows.find(row => row.type === 'phase' && row.scenario === 'burst');
  const sameProperty = rows.find(row => row.type === 'phase' && row.scenario === 'same-property');
  const requests = rows.filter(row => row.type === 'request' && row.scenario === 'paced');
  const reads = requests.filter(row => row.operation !== 'edit');
  const edits = requests.filter(row => row.operation === 'edit');
  const burstRequests = rows.filter(row => row.type === 'request' && row.scenario === 'burst');
  assert.ok(meta && completed && paced && burst, `${id} has no complete verified run.`);
  assert.equal(burstRequests.length, meta.users);
  assert.equal(paced.requests, requests.length);
  assert.equal(paced.attemptedEdits, edits.length);
  assert.equal(new Set(requests.map(row => row.client)).size, meta.users);
  if (meta.allowRebase) {
    assert.ok(sameProperty);
    assert.deepEqual(rows.filter(row => row.type === 'request' && row.scenario === 'same-property')
      .map(row => row.status).sort(), [200, 409]);
  }
  assert.equal(completed.publishedEdits, paced.acknowledgedEdits + burst.acknowledgedEdits + (sameProperty?.acknowledgedEdits ?? 0));
  assert.ok(completed.retryVerified && completed.reopenedRoots === meta.roots);
  return {
    id, label, path, meta, completed, paced, burst, reads, edits,
    readOutcomes: outcomes(reads), editOutcomes: outcomes(edits), burstOutcomes: outcomes(burstRequests),
    publishMs: rows.find(row => row.operation === 'publish').nanos / 1e6,
  };
}

const results = profiles.map(([id, name]) => loadProfile(id, name));
const fixture = results[0].meta;
assert.ok(results.every(result => result.meta.users === fixture.users && result.meta.roots === fixture.roots
  && result.meta.historyDepth === fixture.historyDepth && result.meta.durationMs === fixture.durationMs));
const minAccepted = Math.min(...results.map(result => result.editOutcomes.ok));
const maxAccepted = Math.max(...results.map(result => result.editOutcomes.ok));
const readRates = results.map(result => result.readOutcomes.ok / result.reads.length);
const allBurstWinners = results.every(result => result.burstOutcomes.ok === 1);
const allBurstAccepted = results.every(result => result.burstOutcomes.ok === fixture.users);
const burstSummary = allBurstAccepted
  ? `Every profile accepted all ${fixture.users} simultaneous edits to different roots. Each accepted one of two competing edits to the same property and returned 409 for the other.`
  : allBurstWinners ? `Every profile accepted one of the ${fixture.users} simultaneous edits submitted with the same revision.`
    : 'The edit burst results are shown below.';
const testedAt = new Intl.DateTimeFormat('en-GB', {
  dateStyle: 'long', timeStyle: 'short', timeZone: 'Europe/Amsterdam',
}).format(new Date(host.startedAt));
const methods = [
  ['poll', 'Change feed'],
  ['root-page', 'Root list'],
  ['node-details', 'Node details'],
];
const rowName = result => `<th scope="row">${escape(result.label)}</th>`;

const readsTable = results.map(result => {
  const { readOutcomes: read, reads, paced } = result;
  return `<tr>${rowName(result)}<td>${number.format(read.ok)} / ${number.format(reads.length)}</td>
  <td>${pct(read.ok, reads.length)}</td><td>${(read.ok / (paced.elapsedMs / 1000)).toFixed(1)}</td>
  <td>${read.busy}</td><td>${read.conflicts + read.other}</td><td>${paced.peakInFlight}</td></tr>`;
}).join('');

const editsTable = results.map(result => {
  const { editOutcomes: edit, edits, paced } = result;
  const segments = [['accepted', edit.ok], ['conflict', edit.conflicts], ['busy', edit.busy], ['other', edit.other]]
    .filter(([, count]) => count)
    .map(([kind, count]) => `<span class="${kind}" style="width:${100 * count / edits.length}%"></span>`).join('');
  return `<tr>${rowName(result)}<td><strong>${edit.ok} / ${edits.length}</strong>
  <div class="edit-bar" aria-hidden="true">${segments}</div></td><td>${paced.usersWithAcknowledgedEdit}</td>
  <td>${edit.conflicts}</td><td>${edit.busy}</td><td>${edit.other}</td><td>${ms(latency(edits)?.p95)}</td></tr>`;
}).join('');

const latencyTable = results.map(result => `<tr>${rowName(result)}${methods.map(([operation]) => {
  const stats = latency(result.reads.filter(row => row.operation === operation));
  return `<td>${ms(stats?.p50)} <small>p95 ${ms(stats?.p95)} · ${number.format(stats?.count ?? 0)} successful</small></td>`;
}).join('')}</tr>`).join('');

const burstTable = results.map(result => {
  const { burst, burstOutcomes: outcome } = result;
  return `<tr>${rowName(result)}<td>${outcome.ok}</td><td>${outcome.conflicts}</td><td>${outcome.busy}</td>
  <td>${outcome.other}</td><td>${burst.peakInFlight}</td><td>${ms(burst.elapsedMs)}</td></tr>`;
}).join('');

const storedTable = results.map(result => `<tr>${rowName(result)}<td>${result.completed.publishedEdits}</td>
  <td>${result.completed.reopenedRoots}</td><td>${ms(result.publishMs)}</td><td>${link(result.path, 'Requests and checks')}</td></tr>`).join('');

const probePath = join(directory, 'branch-lookup-diagnostic.json');
let lookupSection = '';
if (existsSync(probePath)) {
  const probes = new Map(JSON.parse(readFileSync(probePath, 'utf8')).map(row => [row.profile, row]));
  const probeRows = results.map(result => {
    const row = probes.get(result.id);
    return `<tr>${rowName(result)}<td>${row.openMs.p50.toFixed(2)} ms</td>
    <td>${row.freshLookupMs.p50.toFixed(2)} ms<small>p95 ${row.freshLookupMs.p95.toFixed(2)} ms</small></td>
    <td>${row.reusedLookupMs.p50.toFixed(2)} ms<small>p95 ${row.reusedLookupMs.p95.toFixed(2)} ms</small></td></tr>`;
  }).join('');
  lookupSection = `
  <section id="lookup">
    <h2>Why PostgreSQL ran out of request slots</h2>
    <p>In this unpooled run, each working-copy request held the branch lock while it opened a physical JDBC connection and checked the branch head. This included change-feed checks that returned an empty result. Requests waiting for that lock still occupied the listener's 16 slots. ${link('server/src/testbed/server/WorkingCopies.java', 'Branch lock')} · ${link('server/src/testbed/server/HttpApp.java', 'HTTP admission')}</p>
    <div class="figure" tabindex="0" role="region" aria-label="JDBC connection and branch lookup timings"><table>
      <thead><tr><th scope="col">Profile</th><th scope="col">Open connection, median</th><th scope="col">Full lookup, fresh connection</th><th scope="col">Full lookup, reused connection</th></tr></thead>
      <tbody>${probeRows}</tbody>
    </table></div>
    <p class="note">The probe ran ${probes.get(results[0].id).samplesPerMode} sequential lookups per mode against each of the same disposable databases. It used the adapters' branch-head SQL and transaction settings. The fresh mode includes opening and closing the physical connection. The reused mode performs the lookup and commits the transaction on an existing connection. ${link(probePath, 'Diagnostic timings')} · ${link(join(directory, 'BranchLookupProbe.java'), 'Probe source')}</p>
    <p>PostgreSQL starts a backend process for a new session. On this Windows host, connection setup accounted for almost the whole PostgreSQL lookup. A serialized lookup of about 22 ms puts the branch near 45 lookups per second. The two PostgreSQL profiles admitted about 43 calls per second in the mixed HTTP run, counting successful calls and revision conflicts. <a href="https://www.postgresql.org/docs/14/connect-estab.html">PostgreSQL connection setup</a></p>
  </section>`;
}

const html = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>100 users on one MPS branch</title>
<style>
  :root { color-scheme: light; --ink:#172e3a; --muted:#415d6a; --line:#d3e0e5; --paper:#f3f7f8; --teal:#176050; }
  * { box-sizing:border-box; }
  body { margin:0; background:var(--paper); color:var(--ink); font:1rem/1.55 "Segoe UI",system-ui,sans-serif; }
  .wrap { width:min(71rem,calc(100% - 2.5rem)); margin-inline:auto; }
  header { background:linear-gradient(115deg,#142c37,#1d4549); color:#f5fbfd; padding-block:1.1rem 2.5rem; }
  .top { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:.45rem 1.4rem; padding-bottom:.8rem; border-bottom:1px solid #5a757a; }
  .brand { font-size:.89rem; font-weight:650; }
  nav { display:flex; gap:.4rem 1rem; flex-wrap:wrap; font-size:.88rem; }
  nav a { color:#e0eff1; }
  h1 { font-size:clamp(2.1rem,5.9vw,3.8rem); line-height:1.08; letter-spacing:-.05em; margin:1.45rem 0 .55rem; }
  header p { color:#d7e8ec; font-size:1.08rem; }
  main { padding-block:1rem 2rem; }
  section { background:white; border:1px solid var(--line); border-radius:.9rem; padding:clamp(.9rem,2vw,1.35rem); }
  section + section { margin-top:.85rem; }
  h2,h3,p { margin:0; }
  h2 { font-size:clamp(1.35rem,2.8vw,1.85rem); letter-spacing:-.025em; line-height:1.2; }
  h3 { font-size:1.08rem; margin-top:1rem; }
  p { max-width:86ch; }
  h2 + p, h3 + p, p + p { margin-top:.45rem; }
  section p, ul { color:var(--muted); }
  a { color:var(--teal); text-underline-offset:.17em; }
  :focus-visible { outline:2px solid currentColor; outline-offset:.2rem; }
  .summary { border-left:4px solid #398774; background:#ecf6f1; }
  .figure { margin-top:.55rem; overflow:auto; border:1px solid var(--line); border-radius:.55rem; }
  table { width:100%; min-width:42rem; border-collapse:collapse; font-size:.93rem; font-variant-numeric:tabular-nums; }
  th,td { padding:.55rem .72rem; text-align:left; vertical-align:top; border-bottom:1px solid var(--line); }
  tbody tr:last-child th,tbody tr:last-child td { border-bottom:0; }
  thead { background:#e9f1f5; }
  tbody th { white-space:nowrap; }
  tbody tr:nth-child(even) { background:#f8fbfc; }
  small { display:block; color:var(--muted); font-size:.81rem; }
  .note { margin-top:.55rem; font-size:.88rem; }
  .edit-bar { display:flex; height:.36rem; min-width:5rem; margin-top:.33rem; border-radius:1rem; overflow:hidden; background:#e6edf1; }
  .edit-bar span { display:block; }
  .accepted { background:#338575; }
  .conflict { background:#c88b38; }
  .busy { background:#607d90; }
  .other { background:#b15662; }
  .key { display:flex; align-items:center; flex-wrap:wrap; gap:.3rem .85rem; margin-top:.55rem; font-size:.84rem; color:var(--muted); }
  .key span { display:inline-flex; gap:.33rem; align-items:center; }
  .key i { width:.6rem; height:.6rem; border-radius:50%; }
  code { font-size:.86em; overflow-wrap:anywhere; }
  ul { margin:.5rem 0 0; padding-left:1.25rem; }
  li + li { margin-top:.22rem; }
  @media (max-width:31rem) { .wrap { width:calc(100% - 1.5rem); } }
  @media print {
    header,body { background:white; color:var(--ink); }
    header p { color:var(--muted); }
    .wrap { width:100%; } nav { display:none; }
    table { min-width:0; } tr { break-inside:avoid; }
  }
</style>
</head>
<body>
<header><div class="wrap">
  <div class="top">
    <span class="brand">MPS Persistence Testbed</span>
    <nav aria-label="Report contents"><a href="#paced">Paced activity</a><a href="#burst">Edit burst</a><a href="#verification">Verification</a>${lookupSection ? '<a href="#lookup">Why PostgreSQL</a>' : ''}<a href="#method">Method</a></nav>
  </div>
  <h1>${fixture.users} users on one MPS branch</h1>
  <p>HTTP concurrency test across PostgreSQL, PostgreSQL Blocks, Dolt, and Dolt Blocks.</p>
</div></header>
<main class="wrap">
  <section class="summary">
    <h2>Result</h2>
    <p>The four profiles accepted ${minAccepted === maxAccepted ? minAccepted : `${minAccepted}–${maxAccepted}`} edits each during paced activity. Successful reads ranged from ${pct(Math.min(...readRates), 1)} to ${pct(Math.max(...readRates), 1)}. ${burstSummary} All four passed the checks for change-feed order, duplicate retry, and committed model content.</p>
  </section>
  <section id="paced">
    <h2>Paced activity with 100 sessions</h2>
    <p>Fifty sessions used desktop-style change polling and fifty used browser-style polling and browsing. Each user edited a different root and had two planned edit attempts.</p>
    <h3>Read outcomes</h3>
    <div class="figure" tabindex="0" role="region" aria-label="Paced read outcomes"><table>
      <thead><tr><th scope="col">Profile</th><th scope="col">Reads OK / attempted</th><th scope="col">Success rate</th><th scope="col">Successful reads/s</th><th scope="col">503 busy</th><th scope="col">Other errors</th><th scope="col">Peak in flight, all calls</th></tr></thead>
      <tbody>${readsTable}</tbody>
    </table></div>
    <h3>Edit outcomes</h3>
    <div class="figure" tabindex="0" role="region" aria-label="Paced edit outcomes"><table>
      <thead><tr><th scope="col">Profile</th><th scope="col">Accepted / attempted</th><th scope="col">Users with an accepted edit</th><th scope="col">409 conflict</th><th scope="col">503 busy</th><th scope="col">Other errors</th><th scope="col">Accepted edit p95</th></tr></thead>
      <tbody>${editsTable}</tbody>
    </table></div>
    <div class="key"><span><i class="accepted"></i>Accepted</span><span><i class="conflict"></i>Conflict</span><span><i class="busy"></i>Busy</span><span><i class="other"></i>Other error</span></div>
    <h3>Successful read latency</h3>
    <div class="figure" tabindex="0" role="region" aria-label="Paced read latency"><table>
      <thead><tr><th scope="col">Profile</th>${methods.map(([, label]) => `<th scope="col">${label}</th>`).join('')}</tr></thead>
      <tbody>${latencyTable}</tbody>
    </table></div>
    <p class="note">Each cell gives the median, 95th percentile, and number of successful calls. Latency covers the request and response decoding on the load client. Slow responses reduce the rate at which these paced clients issue their next requests.</p>
    <p class="note">Every paced read uses the working copy. Its branch lock covers the database head lookup, including during a change-feed poll. The timings include that lookup and any wait for the lock. ${link('server/src/testbed/server/Workspace.java', 'Working-copy request path')} · ${link('server/src/testbed/server/WorkingCopies.java', 'Branch synchronization')}</p>
  </section>
  <section id="burst">
    <h2>100 edits submitted at once</h2>
    <p>All users sent an edit for a different root with the identical epoch and revision. ${fixture.allowRebase ? 'The server accepts each prepared edit if its root has not changed since the submitted revision. Finalization assigns each accepted edit a position in the branch change feed.' : 'The first accepted edit advances the shared revision. A later request reaching the revision check sees a stale revision and returns 409.'} The listener admits up to ${httpMaxRequests} concurrent API requests and returns 503 when all request slots are occupied. ${link('server/src/testbed/server/Draft.java', 'Draft revision check')} · ${link('server/src/testbed/server/HttpApp.java', 'Request admission')}</p>
    <div class="figure" tabindex="0" role="region" aria-label="Synchronized edit burst"><table>
      <thead><tr><th scope="col">Profile</th><th scope="col">Accepted</th><th scope="col">409 conflict</th><th scope="col">503 busy</th><th scope="col">Other errors</th><th scope="col">Peak in flight</th><th scope="col">Burst elapsed</th></tr></thead>
      <tbody>${burstTable}</tbody>
    </table></div>
    <p class="note">Peak in flight counts calls started by the load client before a response, including calls the server rejected.</p>
  </section>
  <section id="verification">
    <h2>Accepted edits survived publication</h2>
    <p>After each phase, the harness verified every acknowledged batch in the branch change feed and compared the complete draft with the expected model. It retried a successful batch and verified that its original result was returned with the revision unchanged. ${fixture.allowRebase ? 'It also checked that two different values submitted for the same property produced one accepted edit and one conflict. ' : ''}It then published the draft and reopened the same commit through a fresh branch to compare every root.</p>
    <div class="figure" tabindex="0" role="region" aria-label="Post-run verification"><table>
      <thead><tr><th scope="col">Profile</th><th scope="col">Published edits</th><th scope="col">Roots compared</th><th scope="col">Publish time, idle server</th><th scope="col">Raw data</th></tr></thead>
      <tbody>${storedTable}</tbody>
    </table></div>
  </section>
  ${lookupSection}
  <section id="method">
    <h2>Test setup</h2>
    <ul>
      <li>${fixture.roots} Agreement roots and ${fixture.historyDepth} generated commits per profile before load. Each profile used a fresh database with the same workload seed ${escape(fixture.seed)}.</li>
      <li>One editor JVM per profile, run sequentially. The client, editor, and database all ran on one Windows host over loopback. The run used a ${host.heapMiB} MiB Java heap limit and 1 KiB block targets.</li>
      ${host.jdbcPoolSize == null ? '' : `<li>Each editor used a JDBC pool of up to ${host.jdbcPoolSize} connections and an HTTP admission limit of ${httpMaxRequests} concurrent API requests.</li>`}
      <li>${fixture.durationMs / 1000} seconds of paced activity per profile. Desktop and browser sessions paused about ${fixture.desktopPollMs} ms and ${fixture.browserPollMs} ms between polls, with jitter. Each client sent one request at a time. The burst launched all ${fixture.users} edit calls together.</li>
      <li>Load timing starts with a warmed draft and ends before the post-run checks. The report lists the idle publication time separately. This run measures the current single-editor server on a shared branch with one trial per profile.</li>
    </ul>
    <p class="note">${escape(testedAt)} Amsterdam time · ${escape(host.cpu ?? 'CPU model unavailable')} · ${host.logicalProcessors} logical processors · Java ${escape(host.java)} · ${escape(host.postgres)} · ${escape(doltVersion)} · Node ${escape(fixture.node)}.</p>
    <p class="note">Server JAR SHA-256 <code>${escape(host.jarSha256)}</code></p>
    <p class="note">${link(join(directory, 'host.json'), 'Run metadata')} · ${link('benchmarks/run-concurrency.ps1', 'Runner')} · ${link('benchmarks/concurrency-workload.mjs', 'Load and verification code')}</p>
  </section>
</main>
</body>
</html>
`;

writeFileSync(reportFile, html, 'utf8');
console.log(reportFile);
