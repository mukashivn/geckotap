// Pure helpers for the Jupiter probe (unit-tested in lib.test.mjs).
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const COMPUTE_BUDGET = 'ComputeBudget111111111111111111111111111111';

/** Compact, non-secret view of a Jupiter instruction ({programId, accounts[], data}). */
export function summarizeInstruction(ix) {
  if (!ix || typeof ix !== 'object') return null;
  const accounts = ix.accounts ?? [];
  const dataLen = typeof ix.data === 'string' ? Buffer.from(ix.data, 'base64').length : Array.isArray(ix.data) ? ix.data.length : null;
  return {
    programId: ix.programId,
    accounts: accounts.length,
    signers: accounts.filter((a) => a.isSigner).length,
    writable: accounts.filter((a) => a.isWritable).length,
    dataBytes: dataLen,
  };
}

/** Type skeleton of a JSON value; arrays use the first element; depth-limited. */
export function schemaOf(v, depth = 0) {
  if (v === null) return 'null';
  if (Array.isArray(v)) return v.length ? [schemaOf(v[0], depth + 1)] : [];
  if (typeof v === 'object') {
    if (depth >= 4) return 'object';
    return Object.fromEntries(Object.keys(v).sort().map((k) => [k, schemaOf(v[k], depth + 1)]));
  }
  return typeof v;
}

function instructionShapeOk(ix) {
  return !!ix && typeof ix.programId === 'string' && Array.isArray(ix.accounts) && typeof ix.data === 'string'
    && ix.accounts.every((a) => typeof a.pubkey === 'string' && typeof a.isSigner === 'boolean' && typeof a.isWritable === 'boolean');
}

/** Policy checks used by ADR-005/009 on V1 swap-instructions. */
export function checkV1Instructions(body, taker) {
  const all = [...(body.computeBudgetInstructions ?? []), ...(body.setupInstructions ?? []), body.swapInstruction, body.cleanupInstruction, ...(body.otherInstructions ?? [])].filter(Boolean);
  const signerKeys = new Set(all.flatMap((ix) => (ix.accounts ?? []).filter((a) => a.isSigner).map((a) => a.pubkey)));
  return {
    rawInstructionsPresent: instructionShapeOk(body.swapInstruction),
    allInstructionShapesOk: all.every(instructionShapeOk),
    computeBudgetProgramOnly: (body.computeBudgetInstructions ?? []).every((ix) => ix.programId === COMPUTE_BUDGET),
    hasAddressLookupTables: Array.isArray(body.addressLookupTableAddresses) && body.addressLookupTableAddresses.length > 0,
    singleSigner: signerKeys.size <= 1,
    signerIsTaker: taker ? [...signerKeys].every((k) => k === taker) : null,
  };
}

/** Policy checks on V2 /build. */
export function checkV2Build(body, taker) {
  const all = [...(body.computeBudgetInstructions ?? []), ...(body.setupInstructions ?? []), body.swapInstruction, body.cleanupInstruction, ...(body.otherInstructions ?? []), body.tipInstruction].filter(Boolean);
  const signerKeys = new Set(all.flatMap((ix) => (ix.accounts ?? []).filter((a) => a.isSigner).map((a) => a.pubkey)));
  return {
    rawInstructionsPresent: instructionShapeOk(body.swapInstruction),
    allInstructionShapesOk: all.every(instructionShapeOk),
    swapModeIsExactIn: body.swapMode === 'ExactIn',
    hasBlockhash: !!body.blockhashWithMetadata,
    hasAddressLookupTables: !!body.addressesByLookupTableAddress && Object.keys(body.addressesByLookupTableAddress).length > 0,
    singleSigner: signerKeys.size <= 1,
    signerIsTaker: taker ? [...signerKeys].every((k) => k === taker) : null,
  };
}
