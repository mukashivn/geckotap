import { test } from 'node:test';
import assert from 'node:assert/strict';
import worker from '../src/index.ts';

const env = { COINGECKO_API_KEY: 'test-only' };

test('health check does not disclose secrets or claim upstream readiness', async () => {
  const response = await worker.fetch(new Request('http://localhost/health'), env);
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), { status: 'ok' });
});

test('unimplemented routes return 404', async () => {
  const response = await worker.fetch(new Request('http://localhost/v1/nope'), env);
  assert.equal(response.status, 404);
});
