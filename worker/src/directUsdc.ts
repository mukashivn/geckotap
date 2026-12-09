// Direct USDC (no swap) Solana Pay transfer, built as an unsigned v0 transaction.
// Instruction order (ADR-003, final transfer LAST):
//   [0] CreateAssociatedTokenIdempotent(merchant USDC ATA)   payer funds rent if missing
//   [1] Memo (optional, immediately before transfer)
//   [2] TransferChecked(amount A) + reference as read-only non-signer   <- last
import {
  AccountRole,
  address,
  appendTransactionMessageInstructions,
  compileTransaction,
  createNoopSigner,
  createTransactionMessage,
  getBase64EncodedWireTransaction,
  pipe,
  setTransactionMessageFeePayerSigner,
  setTransactionMessageLifetimeUsingBlockhash,
  type Address,
  type Blockhash,
  type Instruction,
} from '@solana/kit';
import {
  findAssociatedTokenPda,
  getCreateAssociatedTokenIdempotentInstruction,
  getTransferCheckedInstruction,
  TOKEN_PROGRAM_ADDRESS,
} from '@solana-program/token';
import { getAddMemoInstruction, LEGACY_MEMO_PROGRAM_ADDRESS_V3 } from '@solana-program/memo';

// Pin SPL Memo v3 (MemoSq...). Lib default is the newer Memo4c2p... program,
// which wallets/explorers/our Android decoder do not universally recognize.
export const MEMO_PROGRAM = LEGACY_MEMO_PROGRAM_ADDRESS_V3;

export interface DirectUsdcParams {
  payer: string;
  recipient: string;
  mint: string;
  decimals: number;
  amountAtomic: bigint;
  reference: string;
  memo: string | null;
  /** Default true. Worker passes false when the merchant ATA already exists (smaller tx, no no-op ix). */
  createMerchantAta?: boolean;
  blockhash: string;
  lastValidBlockHeight: bigint;
  /** When both are set the tx carries its own ComputeBudget (limit first, then price) so wallets keep it instead of adding their own. */
  computeUnitLimit?: number;
  computeUnitPriceMicroLamports?: bigint;
}

const COMPUTE_BUDGET_PROGRAM = 'ComputeBudget111111111111111111111111111111';
function cbIx(kind: 2 | 3, size: 4 | 8, value: bigint): Instruction {
  const data = new Uint8Array(1 + size);
  data[0] = kind;
  for (let i = 0; i < size; i++) data[1 + i] = Number((value >> BigInt(8 * i)) & 0xffn);
  return { programAddress: address(COMPUTE_BUDGET_PROGRAM), accounts: [], data };
}

export interface BuiltTx {
  transactionBase64: string; // wire format with one empty signature slot
  payerAta: string;
  merchantAta: string;
  instructionCount: number;
  sizeBytes: number;
}

export async function ata(owner: Address, mint: Address): Promise<Address> {
  const [pda] = await findAssociatedTokenPda({ owner, mint, tokenProgram: TOKEN_PROGRAM_ADDRESS });
  return pda;
}

export async function buildDirectUsdcTx(p: DirectUsdcParams): Promise<BuiltTx> {
  if (p.amountAtomic <= 0n) throw new Error('amount must be positive');
  const payer = address(p.payer);
  const recipient = address(p.recipient);
  const mint = address(p.mint);
  const reference = address(p.reference);
  const payerSigner = createNoopSigner(payer);
  const payerAta = await ata(payer, mint);
  const merchantAta = await ata(recipient, mint);

  const createAta = getCreateAssociatedTokenIdempotentInstruction({ payer: payerSigner, ata: merchantAta, owner: recipient, mint });
  const transfer = getTransferCheckedInstruction({
    source: payerAta, mint, destination: merchantAta, authority: payerSigner, amount: p.amountAtomic, decimals: p.decimals,
  });
  const transferWithRef: Instruction = { ...transfer, accounts: [...transfer.accounts, { address: reference, role: AccountRole.READONLY }] };

  const ixs: Instruction[] = [];
  if (p.computeUnitLimit !== undefined && p.computeUnitPriceMicroLamports !== undefined) {
    ixs.push(cbIx(2, 4, BigInt(p.computeUnitLimit)), cbIx(3, 8, p.computeUnitPriceMicroLamports));
  }
  if (p.createMerchantAta !== false) ixs.push(createAta);
  if (p.memo !== null) ixs.push(getAddMemoInstruction({ memo: p.memo }, { programAddress: MEMO_PROGRAM }));
  ixs.push(transferWithRef);

  const message = pipe(
    createTransactionMessage({ version: 0 }),
    (m) => setTransactionMessageFeePayerSigner(payerSigner, m),
    (m) => setTransactionMessageLifetimeUsingBlockhash({ blockhash: p.blockhash as Blockhash, lastValidBlockHeight: p.lastValidBlockHeight }, m),
    (m) => appendTransactionMessageInstructions(ixs, m),
  );
  const tx = compileTransaction(message);
  const transactionBase64 = getBase64EncodedWireTransaction(tx);
  return { transactionBase64, payerAta, merchantAta, instructionCount: ixs.length, sizeBytes: base64ByteLength(transactionBase64) };
}

function base64ByteLength(b64: string): number {
  const pad = b64.endsWith('==') ? 2 : b64.endsWith('=') ? 1 : 0;
  return (b64.length / 4) * 3 - pad;
}
