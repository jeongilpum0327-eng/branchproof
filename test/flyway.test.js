'use strict';
// Runs the action against a fake GitHub. Usage: node --test test/flyway.test.js
const { test } = require('node:test');
const assert = require('node:assert');
const { spawn } = require('node:child_process');
const http = require('node:http');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const D = 'src/main/resources/db/migration/';

/** pulls: {number, title?, draft?, add?: [paths], rename?: {old: new}, remove?: [paths]} */
async function run({ base = [], pulls = [], pr, mode = 'fail', texts = {}, truncated = false, status, flaky = 0 }) {
  const calls = [];
  const server = http.createServer((q, s) => {
    let body = '';
    q.on('data', (c) => { body += c; }).on('end', () => {
      const url = decodeURIComponent(q.url);
      calls.push(url);
      const send = (o, c = 200) => { s.writeHead(c, { 'content-type': 'application/json' }); s.end(JSON.stringify(o)); };
      if (status) return send({ message: 'no' }, status);
      if (flaky-- > 0) return send({}, 502);
      const files = (p) => [...(p.add || []).map((x) => ({ path: x, changeType: 'ADDED' })), ...Object.values(p.rename || {}).map((x) => ({ path: x, changeType: 'RENAMED' })),
        ...(p.remove || []).map((x) => ({ path: x, changeType: 'DELETED' })), ...Array(p.noise || 0).fill({ path: 'x', changeType: 'MODIFIED' })];
      const cut = (all, after, n) => { const i = Number(after || 0); return { nodes: all.slice(i, i + n), pageInfo: { hasNextPage: i + n < all.length, endCursor: String(i + n) } }; };
      if (url === '/graphql') {
        const { query, variables: v } = JSON.parse(body);
        if (query.includes('pullRequest(')) return send({ data: { repository: { pullRequest: { files: cut(files(pulls.find((p) => p.number === v.n)).reverse(), v.after, 100) } } } });
        const page = cut(pulls.filter((p) => !p.unlisted), v.after, 50);
        page.nodes = page.nodes.map((p) => ({ number: p.number, title: p.title || 't', isDraft: !!p.draft, files: cut(files(p).reverse(), 0, 100) }));
        return send({ data: { repository: { pullRequests: page } } });
      }
      let m;
      if (url.includes('/git/trees/')) return send({ truncated, tree: truncated ? [] : base.map((x) => ({ path: x, type: 'blob' })) });
      if ((m = /\/pulls\/(\d+)\/files/.exec(url))) {
        const p = pulls.find((x) => x.number === Number(m[1]));
        return send([...(p.add || []).map((x) => ({ status: 'added', filename: x })), ...(p.remove || []).map((x) => ({ status: 'removed', filename: x })), ...Object.entries(p.rename || {}).map(([a, b]) => ({ status: 'renamed', filename: b, previous_filename: a }))]);
      }
      if ((m = /\/contents\/(.*)\?ref=/.exec(url))) {
        if (texts[m[1]]) return send({ content: Buffer.from(texts[m[1]]).toString('base64') });
        const l = base.filter((x) => path.posix.dirname(x) === m[1]);
        return l.length ? send(l.map((x) => ({ type: 'file', path: x }))) : send({}, 404);
      }
      send({}, 404);
    });
  });
  await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
  const url = `http://127.0.0.1:${server.address().port}`;
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'flyway-'));
  fs.writeFileSync(`${dir}/event`, JSON.stringify(pr ? { pull_request: { number: pr, base: { ref: 'main' } } } : { repository: { default_branch: 'main' } }));
  const env = { PATH: process.env.PATH, GITHUB_API_URL: url, GITHUB_GRAPHQL_URL: `${url}/graphql`, GITHUB_REPOSITORY: 'o/r', GITHUB_EVENT_PATH: `${dir}/event`,
    GITHUB_STEP_SUMMARY: `${dir}/summary`, INPUT_MODE: mode, 'INPUT_GITHUB-TOKEN': 't' };
  const child = spawn(process.execPath, [path.join(__dirname, '../action/flyway.js')], { env });
  let out = '';
  child.stdout.on('data', (c) => { out += c; });
  child.stderr.on('data', (c) => { out += c; });
  const code = await new Promise((ok) => child.on('close', ok));
  server.close();
  const summary = fs.existsSync(`${dir}/summary`) ? fs.readFileSync(`${dir}/summary`, 'utf8') : '';
  fs.rmSync(dir, { recursive: true });
  return { code, out, summary, calls };
}

const two = [{ number: 1, add: [`${D}V7__a.sql`] }, { number: 2, add: [`${D}V7__b.sql`] }];

test('newer pull request fails, older one is told', async () => {
  const b = await run({ base: [`${D}V6__x.sql`], pulls: two, pr: 2 });
  assert.equal(b.code, 1);
  assert.match(b.out, /::error file=.*V7__b\.sql,title=.*V7__a\.sql in #1.*next free number is V8/);
  assert.match(b.summary, /Renumber to V8/);
  const a = await run({ base: [`${D}V6__x.sql`], pulls: two, pr: 1 });
  assert.equal(a.code, 0);
  assert.match(a.out, /::warning .*#2 has to change/);
});
test('version already on the base branch', async () => {
  const r = await run({ base: [`${D}V7__a.sql`], pulls: [{ number: 5, add: [`${D}V007__b.sql`] }], pr: 5 });
  assert.equal(r.code, 1);
  assert.match(r.out, /in main.*V008/);
});
test('no migration means no work beyond one request', async () => {
  const r = await run({ pulls: [{ number: 1, add: ['README.md'] }], pr: 1 });
  assert.equal(r.code, 0);
  assert.equal(r.calls.length, 1);
});
test('different versions pass', async () => assert.equal((await run({ pulls: [two[0], { number: 2, add: [`${D}V8__b.sql`] }], pr: 2 })).code, 0));
test('warn mode never fails', async () => {
  const r = await run({ pulls: two, pr: 2, mode: 'warn' });
  assert.equal(r.code, 0);
  assert.match(r.out, /::warning/);
});
test('drafts do not block', async () => assert.equal((await run({ pulls: [{ ...two[0], draft: true }, two[1]], pr: 2 })).code, 0));
test('renaming a migration on the base branch is fine', async () =>
  assert.equal((await run({ base: [`${D}V7__a.sql`], pulls: [{ number: 1, rename: { [`${D}V7__a.sql`]: `${D}V7__better.sql` } }], pr: 1 })).code, 0));
test('stacked pull requests share a file', async () =>
  assert.equal((await run({ pulls: [two[0], { number: 2, add: [`${D}V7__a.sql`, `${D}V8__b.sql`] }], pr: 2 })).code, 0));
test('sibling folders are one history', async () =>
  assert.equal((await run({ pulls: [{ number: 1, add: [`${D}order/V2__a.sql`] }, { number: 2, add: [`${D}pay/V2__b.sql`] }], pr: 2 })).code, 1));
test('folders per database are separate', async () =>
  assert.equal((await run({ pulls: [{ number: 1, add: [`${D}mysql/V2__a.sql`] }, { number: 2, add: [`${D}postgresql/V2__b.sql`] }], pr: 2 })).code, 0));
test('oauth2 is not the H2 database', async () =>
  assert.equal((await run({ pulls: [{ number: 1, add: [`${D}oauth2/V2__a.sql`] }, { number: 2, add: [`${D}pay/V2__b.sql`] }], pr: 2 })).code, 1));
test('folders with their own history are separate', async () =>
  assert.equal((await run({ base: [`${D}a/V1__x.sql`, `${D}b/V1__x.sql`], pulls: [{ number: 1, add: [`${D}a/V2__a.sql`] }, { number: 2, add: [`${D}b/V2__b.sql`] }], pr: 2 })).code, 0));
test('configured locations are respected', async () => {
  const app = 'src/main/resources/application.yml';
  assert.equal((await run({ base: [app], texts: { [app]: 'spring:\n  flyway:\n    locations: x' }, pulls: [{ number: 1, add: [`${D}a/V2__a.sql`] }, { number: 2, add: [`${D}b/V2__b.sql`] }], pr: 2 })).code, 0);
});
test('many pull requests and files are paged', async () => {
  const pulls = Array.from({ length: 120 }, (_, i) => ({ number: i + 1, add: [`${D}V${i + 100}__x.sql`] }));
  pulls[0].noise = 250;
  pulls.push({ number: 500, add: [`${D}V100__y.sql`] });
  const r = await run({ pulls, pr: 500 });
  assert.equal(r.code, 1);
  assert.match(r.out, /in #1\..*V220/);
});
test('huge repositories fall back to listing folders', async () =>
  assert.equal((await run({ truncated: true, base: [`${D}V7__a.sql`], pulls: [{ number: 5, add: [`${D}V7__b.sql`] }], pr: 5 })).code, 1));
test('manual run lists every clash once and does not fail', async () => {
  const r = await run({ pulls: two });
  assert.equal(r.code, 0);
  assert.equal(r.out.match(/::warning|::error/g).length, 1);
  assert.match(r.summary, /#2 /);
});
test('hostile names cannot inject commands or markup', async () => {
  const r = await run({ pulls: [{ number: 1, add: [`${D}V7__a\n::set-output name=x::<img src=x>.sql`, `${D}V7__c|[x](http://e).sql`] }, two[1]], pr: 2 });
  assert.ok(!/^::set-output/m.test(r.out));
  assert.ok(!r.summary.includes('<img') && !r.summary.includes('](http'));
});
test('a pull request missing from the list is still checked', async () =>
  assert.equal((await run({ pulls: [two[0], { ...two[1], unlisted: true }], pr: 2 })).code, 1));
test('a missing permission is explained', async () => {
  const r = await run({ pulls: two, pr: 2, status: 403 });
  assert.equal(r.code, 1);
  assert.match(r.out, /pull-requests: read/);
});
test('server hiccups are retried', async () => assert.equal((await run({ pulls: two, pr: 2, flaky: 1 })).code, 1));
test('versions with dots get a next free number too', async () => {
  const next = async (base, mine) => {
    const r = await run({ base: base.map((v) => `${D}V${v}__x.sql`), pulls: [{ number: 1, add: [`${D}V${mine}__a.sql`] }, { number: 2, add: [`${D}V${mine}__b.sql`] }], pr: 2 });
    assert.equal(r.code, 1);
    return (/next free number is V([\w.]*\w)\./.exec(r.out) || [])[1];
  };
  assert.equal(await next(['1.145.0', '1.146.0'], '1.147.0'), '1.148.0');
  // This project counts up the second part, also right after a new major version.
  assert.equal(await next(['1.7.0', '1.8.0', '1.9.0'], '2.0.0'), '2.1.0');
  assert.equal(await next(['1.9.0', '2.0.0'], '2.0.0.1'), '2.0.0.2');
  assert.equal(await next(['1.1', '1.2'], '1.3'), '1.4');
  assert.equal(await next(['1_1', '1_2'], '1_3'), '1_4');
  assert.equal(await next(['1.08', '1.09'], '1.09'), '1.10');
  assert.equal(await next([], '1.147.0'), '1.148.0');
  // Something higher than the clash is already there.
  assert.equal(await next(['1.145.0', '1.146.0', '1.147.0', '1.150.0'], '1.147.0'), '1.151.0');
  assert.equal(await next(['8'], '9'), '10');
});
