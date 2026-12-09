// B3: simulate a Direct USDC Solana Pay transfer on DEVNET. Never signs, never sends.
// Run (from repo root):
//   node --disable-warning=ExperimentalWarning --experimental-strip-types \
//     worker/scripts/simulate-direct.mjs --payer <pubkey> [--recipient <pubkey>] [--amount 1.5] [--memo text]
// If --recipient is omitted a random merchant is generated (exercises T11: missing merchant ATA).
import { buildDirectUsdcTx, ata, MEMO_PROGRAM } from '../src/directUsdc.ts';
import { USDC_MINTS, parseAmount } from '../src/solanaPay.ts';
import { generateKeyPairSigner, address } from '@solana/kit';

const RPC = 'https://api.devnet.solana.com';
const args = Object.fromEntries(process.argv.slice(2).reduce((a, v, i, arr) => (v.startsWith('--') ? [...a, [v.slice(2), arr[i + 1]]] : a), []));
if (!args.payer) { console.error('usage: --payer <pubkey> [--recipient] [--amount] [--memo]'); process.exit(2); }

async function rpc(method, params) {
  const r = await fetch(RPC, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }) });
  const j = await r.json();
  if (j.error) throw new Error(`${method}: ${JSON.stringify(j.error)}`);
  return j.result;
}
const short = (s) => `${s.slice(0, 4)}…${s.slice(-4)}`;

const mint = USDC_MINTS.devnet.mint;
const recipient = args.recipient ?? (await generateKeyPairSigner()).address;
const reference = (await generateKeyPairSigner()).address;
const amountAtomic = parseAmount(args.amount ?? '1', 6);

const payerAta = await ata(address(args.payer), address(mint));
const merchantAta = await ata(address(recipient), address(mint));
const [sol, payerTok, merchInfo, bh] = await Promise.all([
  rpc('getBalance', [args.payer, { commitment: 'confirmed' }]),
  rpc('getTokenAccountBalance', [payerAta, { commitment: 'confirmed' }]).catch((e) => ({ error: e.message })),
  rpc('getAccountInfo', [merchantAta, { encoding: 'base64', commitment: 'confirmed' }]),
  rpc('getLatestBlockhash', [{ commitment: 'confirmed' }]),
]);
const rentAta = await rpc('getMinimumBalanceForRentExemption', [165]);

const built = await buildDirectUsdcTx({
  payer: args.payer, recipient, mint, decimals: 6, amountAtomic, reference,
  memo: args.memo ?? null, blockhash: bh.value.blockhash, lastValidBlockHeight: BigInt(bh.value.lastValidBlockHeight),
});
const sim = await rpc('simulateTransaction', [built.transactionBase64, {
  encoding: 'base64', sigVerify: false, replaceRecentBlockhash: true, commitment: 'confirmed',
  accounts: { encoding: 'jsonParsed', addresses: [payerAta, merchantAta] },
}]);

const [pAfter, mAfter] = sim.value.accounts ?? [];
const amt = (a) => a?.data?.parsed?.info?.tokenAmount?.amount ?? null;
const summary = {
  network: 'devnet', mint, memoProgram: MEMO_PROGRAM,
  payer: short(args.payer), recipient: short(recipient), reference: short(reference),
  amountAtomic: amountAtomic.toString(),
  pre: {
    payerLamports: sol.value,
    payerUsdcAtomic: payerTok.value?.amount ?? `MISSING (${payerTok.error ?? ''})`.slice(0, 80),
    merchantAtaExists: merchInfo.value !== null,
    ataRentLamportsIfCreated: merchInfo.value === null ? rentAta : 0,
  },
  tx: { sizeBytes: built.sizeBytes, instructionCount: built.instructionCount },
  sim: {
    err: sim.value.err, unitsConsumed: sim.value.unitsConsumed,
    payerUsdcAfter: amt(pAfter), merchantUsdcAfter: amt(mAfter),
    logsTail: (sim.value.logs ?? []).slice(-8),
  },
};
if (summary.sim.err === null) {
  const before = merchInfo.value === null ? 0n : BigInt((await rpc('getTokenAccountBalance', [merchantAta])).value.amount);
  summary.sim.merchantDeltaAtomic = (BigInt(amt(mAfter) ?? 0) - before).toString();
  summary.sim.merchantDeltaMatches = summary.sim.merchantDeltaAtomic === amountAtomic.toString();
}
console.log(JSON.stringify(summary, null, 2));
