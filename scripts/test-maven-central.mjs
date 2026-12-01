import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';

const settingsOverride = /(?:^|[\s"'])(?:--(?:global-)?settings|-g?s)(?=[\s="']|$)/;

for (const name of ['module-ci.yml', 'authorization-sdk-pairwise.yml']) {
  test(`${name} uses Maven's default settings`, async () => {
    const path = new URL(`../.github/workflows/${name}`, import.meta.url);
    const workflow = await readFile(path, 'utf8');
    assert.equal(settingsOverride.test(workflow), false, 'Maven settings override found');
  });
}
