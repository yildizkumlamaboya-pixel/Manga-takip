import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { parseSeriesPage } from '../lib/parse.js';

const { cases } = JSON.parse(fs.readFileSync(new URL('./fixtures/links.json', import.meta.url)));

for (const c of cases) {
  test('bağlantı: ' + c.name, () => {
    const html = `<html><body><a href="${c.href}">${c.text}</a></body></html>`;
    const got = parseSeriesPage(html, c.page).chapters;
    if (c.num == null) assert.equal(got.length, 0, JSON.stringify(got));
    else {
      assert.equal(got.length, 1);
      assert.equal(got[0].num, c.num);
    }
  });
}
