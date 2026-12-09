import test from 'node:test';
import assert from 'node:assert/strict';
import { summarizeInstruction, schemaOf, checkV1Instructions, checkV2Build } from './lib.mjs';

const T = 'Taker11111111111111111111111111111111111111';
const ix = (programId, accounts = [], data = 'AQID') => ({ programId, accounts, data });
const acc = (pubkey, isSigner = false, isWritable = false) => ({ pubkey, isSigner, isWritable });

test('summarizeInstruction counts accounts and data bytes', () => {
  const s = summarizeInstruction(ix('P', [acc(T, true, true), acc('X')], 'AQID'));
  assert.deepEqual(s, { programId: 'P', accounts: 2, signers: 1, writable: 1, dataBytes: 3 });
  assert.equal(summarizeInstruction(null), null);
});

test('schemaOf returns type skeleton', () => {
  assert.deepEqual(schemaOf({ b: 1, a: ['x'], c: null, d: [] }), { a: ['string'], b: 'number', c: 'null', d: [] });
});

test('checkV1Instructions passes for well-formed single-signer response', () => {
  const body = {
    computeBudgetInstructions: [ix('ComputeBudget111111111111111111111111111111')],
    setupInstructions: [ix('ATA', [acc(T, true, true)])],
    swapInstruction: ix('JUP', [acc(T, true, false), acc('Pool', false, true)]),
    cleanupInstruction: null,
    otherInstructions: [],
    addressLookupTableAddresses: ['ALT1'],
  };
  const c = checkV1Instructions(body, T);
  assert.equal(c.rawInstructionsPresent, true);
  assert.equal(c.allInstructionShapesOk, true);
  assert.equal(c.computeBudgetProgramOnly, true);
  assert.equal(c.hasAddressLookupTables, true);
  assert.equal(c.singleSigner, true);
  assert.equal(c.signerIsTaker, true);
});

test('checkV1Instructions flags extra signer', () => {
  const body = { swapInstruction: ix('JUP', [acc(T, true), acc('Other', true)]) };
  const c = checkV1Instructions(body, T);
  assert.equal(c.singleSigner, false);
  assert.equal(c.signerIsTaker, false);
});

test('checkV2Build flags non-ExactIn and missing blockhash', () => {
  const c = checkV2Build({ swapInstruction: ix('JUP', [acc(T, true)]), swapMode: 'ExactOut' }, T);
  assert.equal(c.swapModeIsExactIn, false);
  assert.equal(c.hasBlockhash, false);
});
