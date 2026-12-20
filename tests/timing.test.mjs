import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

test('timing.json keeps session limits and transport handshake budget', () => {
  const timing = JSON.parse(readFileSync(new URL('../kernel/runtime/skydive/timing.json', import.meta.url)));
  assert.equal(timing.transport.skydiveCallMs, 600000);
  assert.equal(timing.transport.skydiveHandshakeMs, 15000);
  assert.ok(timing.overlay.announcementMs > 0);
  assert.ok(timing.input.skydiveHoldMs > 0);
});
