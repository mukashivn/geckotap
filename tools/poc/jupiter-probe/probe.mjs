#!/usr/bin/env node
// T05: live Jupiter schema probe (keyless, read-only, no signing, no broadcast).
// Usage: node tools/poc/jupiter-probe/probe.mjs [--taker <pubkey>] [--out evidence/jupiter]
// Calls:
//   V1 GET  /swap/v1/quote?swapMode=ExactOut        (primary, ADR-009)
//   V1 POST /swap/v1/swap-instructions              (primary, ADR-009)
//   V2 GET  /swap/v2/build (ExactIn)                (fallback)
// Writes sanitized samples + schema summary. Respects 0.5 RPS keyless limit.
import { mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { summarizeInstruction, schemaOf, checkV1Instructions, checkV2Build, sleep } from './lib.mjs';

const BASE = 'https://api.jup.ag';
const SOL = 'So11111111111111111111111111111111111111112';
const USDC = 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v';
const OUT_AMOUNT = 5_000_000; // 5 USDC (6 decimals)
const SLIPPAGE_BPS = 50;

const args = Object.fromEntries(process.argv.slice(2).reduce((acc, v, i, a) => (v.startsWith('--') ? [...acc, [v.slice(2), a[i + 1]]] : acc), []));
// Taker = a PUBLIC wallet address (never a key). Required; not hardcoded in repo.
const TAKER = args.taker;
if (!TAKER || !/^[1-9A-HJ-NP-Za-km-z]{32,44}$/.test(TAKER)) { console.error('usage: --taker <base58 public address>'); process.exit(2); }
const OUT_DIR = args.out ?? 'evidence/jupiter';

async function call(label, url, init) {
  const t0 = Date.now();
  const res = await fetch(url, init);
  const text = await res.text();
  let body;
  try { body = JSON.parse(text); } catch { body = { nonJson: text.slice(0, 300) }; }
  const rec = { label, method: init?.method ?? 'GET', url: url.replace(/api-key=[^&]+/g, 'api-key=REDACTED').replace(/taker=[^&]+/g, 'taker=REDACTED'), status: res.status, ms: Date.now() - t0, at: new Date().toISOString() };
  console.log(`${label}: HTTP ${res.status} in ${rec.ms}ms`);
  await sleep(2100); // keyless 0.5 RPS
  return { rec, body };
}

const results = [];
await mkdir(OUT_DIR, { recursive: true });

// 1) V1 ExactOut quote
const q = new URL(`${BASE}/swap/v1/quote`);
Object.entries({ inputMint: SOL, outputMint: USDC, amount: OUT_AMOUNT, swapMode: 'ExactOut', slippageBps: SLIPPAGE_BPS, maxAccounts: 40 }).forEach(([k, v]) => q.searchParams.set(k, String(v)));
const quote = await call('v1.quote.ExactOut', q.toString());
results.push(quote.rec);

// 2) V1 swap-instructions
let v1ix = null;
if (quote.rec.status === 200) {
  v1ix = await call('v1.swap-instructions', `${BASE}/swap/v1/swap-instructions`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ quoteResponse: quote.body, userPublicKey: TAKER, wrapAndUnwrapSol: true, dynamicComputeUnitLimit: true }),
  });
  results.push(v1ix.rec);
}

// 3) V2 build ExactIn: feed V1 inAmount (if available) so outputs are comparable
const inAmount = quote.body?.inAmount ?? '40000000';
const b = new URL(`${BASE}/swap/v2/build`);
Object.entries({ inputMint: SOL, outputMint: USDC, amount: inAmount, taker: TAKER, slippageBps: SLIPPAGE_BPS, maxAccounts: 40 }).forEach(([k, v]) => b.searchParams.set(k, String(v)));
const build = await call('v2.build.ExactIn', b.toString());
results.push(build.rec);

// Summaries
const summary = {
  probe: 'T05 jupiter-probe', at: new Date().toISOString(), taker: `${TAKER.slice(0, 4)}…${TAKER.slice(-4)}`, pair: 'SOL->USDC', outAmountRequested: OUT_AMOUNT,
  calls: results,
  v1Quote: quote.rec.status === 200 ? {
    swapMode: quote.body.swapMode, inAmount: quote.body.inAmount, outAmount: quote.body.outAmount,
    otherAmountThreshold: quote.body.otherAmountThreshold, slippageBps: quote.body.slippageBps,
    priceImpactPct: quote.body.priceImpactPct, routeLabels: (quote.body.routePlan ?? []).map(r => r.swapInfo?.label),
    schema: schemaOf(quote.body),
  } : { error: quote.body },
  v1SwapInstructions: v1ix && v1ix.rec.status === 200 ? {
    checks: checkV1Instructions(v1ix.body, TAKER),
    computeBudget: (v1ix.body.computeBudgetInstructions ?? []).map(summarizeInstruction),
    setup: (v1ix.body.setupInstructions ?? []).map(summarizeInstruction),
    swap: summarizeInstruction(v1ix.body.swapInstruction),
    cleanup: v1ix.body.cleanupInstruction ? summarizeInstruction(v1ix.body.cleanupInstruction) : null,
    other: (v1ix.body.otherInstructions ?? []).map(summarizeInstruction),
    altCount: (v1ix.body.addressLookupTableAddresses ?? []).length,
    schema: schemaOf(v1ix.body),
  } : { error: v1ix?.body ?? 'skipped' },
  v2Build: build.rec.status === 200 ? {
    checks: checkV2Build(build.body, TAKER),
    inAmount: build.body.inAmount, outAmount: build.body.outAmount, otherAmountThreshold: build.body.otherAmountThreshold,
    swapMode: build.body.swapMode, transactionVersion: build.body.transactionVersion,
    altCount: Object.keys(build.body.addressesByLookupTableAddress ?? {}).length,
    swap: summarizeInstruction(build.body.swapInstruction),
    schema: schemaOf(build.body),
  } : { error: build.body },
};

const stamp = summary.at.replace(/[:.]/g, '-');
await writeFile(join(OUT_DIR, `t05-summary-${stamp}.json`), JSON.stringify(summary, null, 2));
console.log(JSON.stringify({ v1Checks: summary.v1SwapInstructions.checks, v2Checks: summary.v2Build.checks }, null, 2));
console.log(`written ${join(OUT_DIR, `t05-summary-${stamp}.json`)}`);
