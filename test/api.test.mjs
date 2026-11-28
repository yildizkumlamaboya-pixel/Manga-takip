import { test } from 'node:test';
import assert from 'node:assert/strict';
import { apiSeries, isApiSite, fetchSeries } from '../lib/fetch-series.js';

// mangaportali API yanıtlarını taklit eder
function mockFetch(pages) {
  return async (url) => {
    const u = new URL(url);
    let body;
    if (u.pathname === '/api/series/kotulerin-efendisi') body = { slug: 'kotulerin-efendisi', title: 'Kötülerin Efendisi', coverImageUrl: '/uploads/kapak.webp' };
    else if (u.pathname === '/api/series/kotulerin-efendisi/chapters') {
      const p = Number(u.searchParams.get('page'));
      body = { items: pages[p - 1] || [], page: p, totalPages: pages.length };
    } else return new Response('yok', { status: 404 });
    return new Response(JSON.stringify(body), { status: 200 });
  };
}

test('mangaportali API sitesi tanınır', () => {
  assert.equal(isApiSite('https://www.mangaportali.com/series/x'), true);
  assert.equal(isApiSite('https://mangaportali.com/series/x'), true);
  assert.equal(isApiSite('https://uzaymanga.com/manga/x/'), false);
});

test('bölümler sayfa sayfa okunur, kilitliler atlanır', async () => {
  const ch = (n, extra = {}) => ({ id: 'id' + n, slug: 'bolum-' + n, title: 'Bölüm ' + n, number: n, publishedAt: '2026-11-01T00:00:00Z', isChapterLocked: false, ...extra });
  const page1 = Array.from({ length: 100 }, (_, i) => ch(150 - i));
  const page2 = [ch(50), ch(49.5), ch(49), ch(151, { isChapterLocked: true })];
  const orig = globalThis.fetch;
  globalThis.fetch = mockFetch([page1, page2]);
  try {
    const s = await fetchSeries('https://www.mangaportali.com/series/kotulerin-efendisi');
    assert.equal(s.title, 'Kötülerin Efendisi');
    assert.equal(s.cover, 'https://www.mangaportali.com/uploads/kapak.webp');
    assert.equal(s.chapters.length, 103);
    assert.equal(s.chapters[0].num, 150);
    assert.equal(s.chapters[0].url, 'https://www.mangaportali.com/reader/kotulerin-efendisi/bolum-150');
    assert.ok(!s.chapters.some((c) => c.num === 151), 'kilitli bölüm alınmamalı');
    assert.ok(s.chapters.some((c) => c.num === 49.5));
  } finally {
    globalThis.fetch = orig;
  }
});

test('bot korumasında anlaşılır hata', async () => {
  const orig = globalThis.fetch;
  globalThis.fetch = async () => new Response('<title>Just a moment...</title>', { status: 403 });
  try {
    await assert.rejects(apiSeries('https://www.mangaportali.com/series/kotulerin-efendisi'), /bot korumas/);
  } finally {
    globalThis.fetch = orig;
  }
});
