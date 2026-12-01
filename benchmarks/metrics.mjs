import { readdirSync, readFileSync } from 'node:fs';
import { basename, join } from 'node:path';

export const profiles = [
  ['postgres', 'PostgreSQL'],
  ['postgres-blocks', 'PostgreSQL Blocks'],
  ['dolt', 'Dolt'],
  ['dolt-blocks', 'Dolt Blocks'],
];

export function readResults(directory) {
  const groups = { history: new Map(), scale: new Map(), rest: new Map(), recheck: new Map() };
  for (const name of readdirSync(directory)) {
    if (!/^(history-main-|scale-main-|recheck-main-|rest-).+\.jsonl$/.test(name)) continue;
    const data = readFileSync(join(directory, name), 'utf8').trim().split(/\r?\n/).filter(Boolean).map(line => JSON.parse(line));
    const meta = data.find(row => row.type === 'meta');
    if (!meta) continue;
    const { mode, profile } = meta;
    groups[mode].set(profile, { file: basename(name), data, meta, complete: data.some(row => row.type === 'complete') });
  }
  return groups;
}

export function summarize(values) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const midpoint = Math.floor(sorted.length / 2);
  const p50 = sorted.length % 2 ? sorted[midpoint] : (sorted[midpoint - 1] + sorted[midpoint]) / 2;
  return { count: sorted.length, p50, p95: sorted[Math.ceil(sorted.length * 0.95) - 1], max: sorted.at(-1) };
}

export function times(result, scenario, operation, filter = () => true) {
  return summarize(result?.data.filter(row => row.type === 'sample' && row.scenario === scenario
    && (operation === null || row.operation === operation) && filter(row)).map(row => row.nanos / 1e6) ?? []);
}

export function footprint(result, stage, depth = undefined, branches = undefined) {
  return result?.data.find(row => row.type === 'storage' && row.stage === stage
    && (depth === undefined || row.depth === depth) && (branches === undefined || row.branches === branches))?.bytes;
}

export function payload(result, operation) {
  const rows = result?.data.filter(row => row.type === 'payload' && row.operation === operation) ?? [];
  return { bytes: summarize(rows.map(row => row.bytes)), rows: summarize(rows.map(row => row.rows)) };
}

export function throughput(result, scenario, operation) {
  const row = result?.data.find(item => item.type === 'throughput' && item.scenario === scenario && item.operation === operation);
  return row ? { ...row, perSecond: row.requests / (row.nanos / 1e9) } : null;
}
