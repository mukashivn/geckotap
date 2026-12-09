// Generates fixtures/wallet-tail-vectors.json: wallet-modified MESSAGES (what a wallet returns after signing)
// derived from the shared direct/swap fixtures. Shared by the Android review tests (T012) and the Worker verifier (T018).
// Run: node worker/scripts/gen-wallet-tail-vectors.mjs
import { readFileSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..')
const direct = JSON.parse(readFileSync(join(root, 'fixtures/direct-usdc/cases.json'), 'utf8'))
const swap = JSON.parse(readFileSync(join(root, 'fixtures/swap/cases.json'), 'utf8'))

const ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'
function b58decode(s) {
  let n = 0n
  for (const c of s) n = n * 58n + BigInt(ALPHABET.indexOf(c))
  const out = []
  while (n > 0n) { out.unshift(Number(n & 0xffn)); n >>= 8n }
  for (const c of s) { if (c === '1') out.unshift(0); else break }
  return Uint8Array.from(out)
}
const b58encode = (b) => {
  let n = 0n
  for (const x of b) n = n * 256n + BigInt(x)
  let s = ''
  while (n > 0n) { s = ALPHABET[Number(n % 58n)] + s; n /= 58n }
  for (const x of b) { if (x === 0) s = '1' + s; else break }
  return s
}

const CB = 'ComputeBudget111111111111111111111111111111'
const LIGHTHOUSE = 'L2TExMFKdjpN9kozasaurPirfHy9P8sbXoAN1qA3S95'
const MEMO = 'MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr'

function readCompact(b, o) {
  let v = 0, shift = 0
  for (;;) { const x = b[o.i++]; v |= (x & 0x7f) << shift; if (!(x & 0x80)) return v; shift += 7 }
}
function compact(v) {
  const out = []
  for (;;) { const x = v & 0x7f; v >>= 7; if (v) out.push(x | 0x80); else { out.push(x); return out } }
}
function decodeMessage(b) {
  const o = { i: 0 }
  if (b[o.i++] !== 0x80) throw new Error('expected v0')
  const header = [b[o.i++], b[o.i++], b[o.i++]]
  const keys = Array.from({ length: readCompact(b, o) }, () => { const k = b.slice(o.i, o.i + 32); o.i += 32; return k })
  const blockhash = b.slice(o.i, o.i + 32); o.i += 32
  const ixs = Array.from({ length: readCompact(b, o) }, () => {
    const program = b[o.i++]
    const accounts = Array.from({ length: readCompact(b, o) }, () => b[o.i++])
    const n = readCompact(b, o)
    const data = b.slice(o.i, o.i + n); o.i += n
    return { program, accounts, data }
  })
  const lookups = Array.from({ length: readCompact(b, o) }, () => {
    const key = b.slice(o.i, o.i + 32); o.i += 32
    const w = Array.from({ length: readCompact(b, o) }, () => b[o.i++])
    const r = Array.from({ length: readCompact(b, o) }, () => b[o.i++])
    return { key, w, r }
  })
  if (o.i !== b.length) throw new Error('trailing bytes')
  return { header, keys, blockhash, ixs, lookups }
}
function encodeMessage(m) {
  const out = [0x80, ...m.header, ...compact(m.keys.length)]
  m.keys.forEach((k) => out.push(...k))
  out.push(...m.blockhash, ...compact(m.ixs.length))
  for (const ix of m.ixs) out.push(ix.program, ...compact(ix.accounts.length), ...ix.accounts, ...compact(ix.data.length), ...ix.data)
  out.push(...compact(m.lookups.length))
  for (const l of m.lookups) out.push(...l.key, ...compact(l.w.length), ...l.w, ...compact(l.r.length), ...l.r)
  return Uint8Array.from(out)
}

/** Index of [address] in static keys, appending it as a readonly unsigned key (and shifting ALT-loaded indexes) if absent. */
function keyIndex(m, address) {
  const raw = b58decode(address)
  const found = m.keys.findIndex((k) => k.length === 32 && k.every((x, i) => x === raw[i]))
  if (found >= 0) return found
  const n = m.keys.length
  m.keys.push(raw)
  m.header[2] += 1
  for (const ix of m.ixs) ix.accounts = ix.accounts.map((a) => (a >= n ? a + 1 : a))
  return n
}
const le = (v, len) => Array.from({ length: len }, (_, i) => Number((BigInt(v) >> BigInt(8 * i)) & 0xffn))
const cbPrice = (p) => ({ accounts: [], data: [3, ...le(p, 8)], program: CB })
const cbLimit = (u) => ({ accounts: [], data: [2, ...le(u, 4)], program: CB })
const lighthouse = (accounts, tag = 5) => ({ accounts, data: [tag, 1, 2, 3, 4], program: LIGHTHOUSE })

function withIxs(baseMessage, build) {
  const m = decodeMessage(baseMessage)
  const make = (spec) => ({ program: keyIndex(m, spec.program), accounts: spec.accounts.map((a) => keyIndex(m, a)), data: Uint8Array.from(spec.data) })
  const { prepend = [], append = [], replaceCb } = build
  if (replaceCb) {
    for (const ix of m.ixs) {
      if (b58encode(m.keys[ix.program]) === CB) ix.data = Uint8Array.from(ix.data[0] === 3 ? [3, ...le(replaceCb.price, 8)] : [2, ...le(replaceCb.limit, 4)])
    }
  }
  const pre = prepend.map(make)
  const post = append.map(make)
  m.ixs = [...pre, ...m.ixs, ...post]
  return Buffer.from(encodeMessage(m)).toString('base64')
}

const messageOf = (txB64) => {
  const tx = Buffer.from(txB64, 'base64')
  // single-signature transaction: 1 compact byte + 64-byte signature, then the message
  return tx.subarray(65)
}

const bases = {
  direct: { c: direct.valid[0], payer: direct.payer, payerAta: direct.payerAta, other: direct.merchantAta },
  swap: { c: swap.valid[0], payer: swap.payer, payerAta: swap.payerUsdcAta, other: swap.recipient },
}

const accept = []
const reject = []
for (const [base, b] of Object.entries(bases)) {
  const m0 = messageOf(b.c.tx)
  const payerAccts = [b.payer, b.payerAta]
  const add = (list, name, build, code) => list.push({ name: `${base}: ${name}`, base, baseIndex: 0, signedMessage: withIxs(m0, build), ...(code ? { code } : {}) })

  add(accept, 'no change', {})
  // Direct fixture has no ComputeBudget: a wallet adds price + limit. Swap fixture already has them: a wallet replaces the values.
  const cbChange = base === 'direct' ? { prepend: [cbPrice(375), cbLimit(200_000)] } : { replaceCb: { price: 1_000, limit: 120_000 } }
  add(accept, base === 'direct' ? 'ComputeBudget add (price + limit)' : 'ComputeBudget replace (new price + limit)', cbChange)
  add(accept, '1 trailing Lighthouse assert (payer)', { append: [lighthouse([b.payer])] })
  add(accept, '2 trailing Lighthouse asserts (payer, payer USDC account)', { append: [lighthouse([b.payer]), lighthouse([b.payerAta])] })
  add(accept, '4 trailing Lighthouse asserts (max)', { append: [lighthouse([b.payer]), lighthouse([b.payerAta]), lighthouse(payerAccts), lighthouse([b.payer], 6)] })
  add(accept, 'ComputeBudget change + 2 Lighthouse asserts', { ...cbChange, append: [lighthouse([b.payer]), lighthouse([b.payerAta])] })

  add(reject, '5 trailing Lighthouse asserts', { append: Array.from({ length: 5 }, () => lighthouse([b.payer])) }, 'LIGHTHOUSE_POLICY')
  add(reject, 'Lighthouse assert on non-payer account', { append: [lighthouse([b.other])] }, 'LIGHTHOUSE_POLICY')
  add(reject, 'Lighthouse assert mixing payer and non-payer account', { append: [lighthouse([b.payer, b.other])] }, 'LIGHTHOUSE_POLICY')
  add(reject, 'Lighthouse assert with no accounts', { append: [lighthouse([])] }, 'LIGHTHOUSE_POLICY')
  add(reject, 'Lighthouse assert before the transfer', { prepend: [lighthouse([b.payer])] }, 'LIGHTHOUSE_POLICY')
  add(reject, 'instruction after the Lighthouse tail', { append: [lighthouse([b.payer]), { program: CB, accounts: [], data: [2, ...le(200_000, 4)] }] }, 'LIGHTHOUSE_POLICY')
  add(reject, 'non-Lighthouse tail (memo after transfer)', { append: [{ program: MEMO, accounts: [], data: [0x78] }] }, 'SIGNED_TX_CHANGED')
}

writeFileSync(
  join(root, 'fixtures/wallet-tail-vectors.json'),
  JSON.stringify({ note: 'Generated by worker/scripts/gen-wallet-tail-vectors.mjs. signedMessage = v0 message bytes (base64) as returned by a wallet for base fixture base/baseIndex.', accept, reject }, null, 2) + '\n',
)
console.log(`accept=${accept.length} reject=${reject.length}`)
