import assert from 'node:assert/strict';
import { profiles, readResults, times, throughput } from './metrics.mjs';

const [directory = 'build/benchmark-1k', phase = 'primary'] = process.argv.slice(2);
const runs = readResults(directory);
const primary = runs.history.get('postgres');
const depth = primary.meta.depthGoal;
for (const [id] of profiles) {
  const result = runs.history.get(id);
  assert.ok(result?.complete, id + ' has an incomplete long-history run');
  assert.deepEqual([result.meta.roots, result.meta.nodes, result.meta.logicalBytes, result.meta.depthGoal, result.meta.targetBytes],
    [primary.meta.roots, primary.meta.nodes, primary.meta.logicalBytes, depth, 1024]);
  for (const at of [0, 100, depth / 4, depth]) {
    for (const operation of ['root-page', 'head-snapshot', 'historical-snapshot', 'history-oldest-page']) {
      assert.equal(times(result, 'history', operation, row => row.depth === at).count, 32);
    }
  }
  assert.equal(times(result, 'growth', null).count, depth);
  assert.equal(times(result, 'branch-commit', null).count, 384);
  assert.equal(times(result, 'fork', null).count, 32);
  assert.equal(throughput(result, 'branched', 'head-snapshot').clients, 4);
  if (id !== 'postgres') assert.equal(times(result, 'merge', 'independent-roots').count, 12);
}
console.log('Primary audit passed: identical corpora, all ' + depth + ' commits per profile, 32 edited topic branches, matched checkpoint samples, and merge validation.');

if (phase === 'primary') {
  console.log('Coverage gaps to measure next: growth in number of roots, API and working-copy loading, and repeatability of mature read rankings in new JVMs.');
} else {
  for (const [id] of profiles) {
    for (const mode of ['scale', 'rest', 'recheck']) assert.ok(runs[mode].get(id)?.complete, id + ' missing ' + mode);
    assert.equal(runs.scale.get(id).meta.roots, 2000);
    assert.equal(times(runs.recheck.get(id), 'repeat', 'head-snapshot').count, 32);
    assert.equal(times(runs.recheck.get(id), 'recording', 'publish-recorded').count, 24);
    assert.equal(times(runs.rest.get(id), 'rest', 'topic-first-open').count, 12);
    assert.equal(throughput(runs.rest.get(id), 'rest', 'root-page').clients, 4);
    const baseline = times(runs.history.get(id), 'branches', 'head-snapshot', row => row.branches === 33);
    const again = times(runs.recheck.get(id), 'repeat', 'head-snapshot');
    console.log(id + ' mature full snapshot medians ' + baseline.p50.toFixed(2) + ' ms and ' + again.p50.toFixed(2) + ' ms.');
  }
  console.log('Expanded coverage passed: 2,000-root sensitivity check, actual Agreement requests, repeated mature reads, and matched recording workload.');
}
