'use strict';
// Finds Flyway migrations that clash across open pull requests. Reads file names through the GitHub API:
// nothing is checked out, no code from a pull request runs, and nothing is written to the repository.
const fs = require('fs');

const MIGRATION = /^(.*\/)?V([0-9][0-9._]*)__[^/]*\.(sql|java|kt)$/;
const ROOT = /^(.*src\/main\/resources\/db\/migration\/)/;
// A database name as a whole word of the path: oauth2 is not H2.
const VENDOR = /(?<![a-z0-9])(mysql|mariadb|postgres|postgresql|oracle|h2|hsql|hsqldb|sqlserver|mssql|db2|sqlite|derby|cockroach|cockroachdb|redshift|snowflake|sybase|informix|firebird|hana)[0-9]*(?![a-z0-9])/i;

/** 007, 7 and 7.0 are the same version to Flyway. */
function version(raw) {
  const n = raw.replace(/_/g, '.').split('.').filter(Boolean).map((x) => x.replace(/^0+(?=.)/, ''));
  while (n.length > 1 && n[n.length - 1] === '0') n.pop();
  return n.join('.');
}

function parse(path) {
  const m = MIGRATION.exec(path);
  if (!m || /(^|\/)src\/test\//.test(path)) return null;
  const dir = m[1] || '';
  const root = ROOT.exec(dir);
  return { path, dir, raw: m[2], version: version(m[2]), root: root ? root[1] : null };
}

const migrations = (paths) => paths.map(parse).filter(Boolean);

/** Would Flyway read both files as one history? `known` is every migration on the base branch. */
function sameHistory(a, b, known, configured) {
  if (a.dir === b.dir) return true;
  // Flyway reads folders below its location recursively. Folders per database, or folders that already share a
  // version on the base branch, are separate histories; with configured locations we cannot tell, so stay quiet.
  if (!a.root || a.root !== b.root || configured(a.root)) return false;
  if (VENDOR.test(a.dir.slice(a.root.length)) || VENDOR.test(b.dir.slice(b.root.length))) return false;
  const seen = new Set(known.filter((m) => m.dir === a.dir).map((m) => m.version));
  return !known.some((m) => m.dir === b.dir && seen.has(m.version));
}

/** Migrations of `mine` whose version another file in `others` already uses. */
function clashes(mine, others, known, configured) {
  const r = [];
  for (const a of mine) for (const b of others)
    if (a.version === b.version && a.path !== b.path && sameHistory(a, b, known, configured)) r.push([a, b]);
  return r;
}

function compare(a, b) {
  const x = a.split('.').map(BigInt), y = b.split('.').map(BigInt);
  for (let i = 0; i < Math.max(x.length, y.length); i++) {
    const p = x[i] === undefined ? 0n : x[i], q = y[i] === undefined ? 0n : y[i];
    if (p !== q) return p < q ? -1 : 1;
  }
  return 0;
}

/** Versions made of dates land in any order by design, so their order says nothing. */
const dated = (v) => v.split('.').some((n) => /^(19|20)\d\d(\d{4,})?$/.test(n));

/**
 * Migrations of a pull request that come too early or too late. `late`: the base branch already has a higher version,
 * and a database that ran it rejects this one. `after`: a lower version is still waiting in another pull request.
 */
function order(me, pulls, base, configured) {
  const late = [], after = [];
  for (const m of me.added) {
    if (dated(m.version)) continue;
    const there = base.filter((k) => !dated(k.version) && sameHistory(m, k, base, configured));
    const top = there.reduce((a, b) => (!a || compare(b.version, a.version) > 0 ? b : a), null);
    if (there.some((k) => k.version === m.version)) continue;
    if (top && compare(m.version, top.version) < 0) { late.push([m, top]); continue; }
    for (const p of pulls) {
      if (p.number === me.number || p.draft) continue;
      for (const o of p.added)
        if (!dated(o.version) && compare(o.version, m.version) < 0 && (!top || compare(o.version, top.version) > 0)
          && !me.added.some((x) => x.path === o.path) && sameHistory(m, o, base, configured)) after.push([m, o, p]);
    }
  }
  return { late, after };
}

/** Does this text switch on Flyway's outOfOrder? An unreadable value counts as yes: better silent than wrong. */
const allowsAnyOrder = (text) => [...text.matchAll(/out[-_.]?of[-_.]?order["'\s]*[:=(]?["'\s]*([^\s"')]*)/gi)].some((m) => m[1] !== '' && !/^(false|\$\{[^}]*:false\})$/i.test(m[1]));
const SETTINGS = /(^|\/)((application|bootstrap)[^/]*\.(ya?ml|properties)|flyway[^/]*\.(conf|toml|properties)|[^/]*flyway[^/]*\.(java|kt))$/i;

/** Next unused version for a folder, written the way the clashing file writes it: V9 to V10, V1.147.0 to V1.148.0. */
function nextFree(m, all) {
  if (!/^\d+([._]\d+)*$/.test(m.raw)) return null;
  const mine = m.raw.split(/[._]/);
  const near = all.filter((x) => x.dir === m.dir || (m.root && x.root === m.root));
  const pad = (n, like) => String(n).padStart(like.length, '0');
  if (mine.length === 1) {
    const used = near.map((x) => BigInt(x.version.split('.')[0]));
    return pad(used.reduce((a, b) => (b > a ? b : a), BigInt(m.version)) + 1n, m.raw);
  }
  const numbers = (x) => x.version.split('.').map(BigInt);
  const at = (v, i) => (i < v.length ? v[i] : 0n);
  const differ = (a, b) => { let i = 0; while (at(a, i) === at(b, i)) i++; return i; };
  const used = [...new Set([m, ...near].map((x) => x.version))].map((v) => numbers({ version: v }))
    .sort((a, b) => { const i = differ(a, b); return at(a, i) < at(b, i) ? -1 : 1; });
  // Count up the part that this project usually counts up. Without a history, the last part that is not zero.
  const last = used[used.length - 1];
  const steps = used.slice(-10).map((v, i, l) => (i ? differ(l[i - 1], v) : -1)).filter((i) => i >= 0 && i < mine.length);
  const count = (i) => steps.filter((x) => x === i).length;
  const part = steps.length ? steps.reduce((a, b) => (count(b) >= count(a) ? b : a)) : Math.min(last.length, mine.length) - 1;
  // Only a part written with a leading zero has a fixed width.
  const text = mine.map((old, i) => pad(i < part ? at(last, i) : i === part ? at(last, i) + 1n : 0n, /^0\d/.test(old) ? old : ''));
  const marks = m.raw.match(/[._]/g);
  return text.map((x, i) => x + (marks[i] || '')).join('');
}

// --- GitHub ---

function client(env, token) {
  const api = env.GITHUB_API_URL || 'https://api.github.com';
  const graph = env.GITHUB_GRAPHQL_URL || 'https://api.github.com/graphql';
  const [owner, repo] = env.GITHUB_REPOSITORY.split('/');
  async function call(url, body) {
    for (let i = 1; ; i++) {
      let r, why;
      try {
        r = await fetch(url, {
          method: body ? 'POST' : 'GET', body: body && JSON.stringify(body), signal: AbortSignal.timeout(30000),
          headers: { authorization: `Bearer ${token}`, accept: 'application/vnd.github+json', 'user-agent': 'branchproof', 'x-github-api-version': '2022-11-28' },
        });
        if (r.ok) return await r.json();
        why = `HTTP ${r.status}`;
      } catch (e) { why = e.message; }
      if (i === 3 || (r && r.status < 500 && r.status !== 429)) {
        const e = new Error(`GitHub API: ${why} for ${url.replace(api, '')}`);
        e.status = r && r.status;
        throw e;
      }
      await new Promise((ok) => setTimeout(ok, i * 2000));
    }
  }
  async function query(q, variables) {
    const r = await call(graph, { query: q, variables: { owner, repo, ...variables } });
    if (r.errors) throw new Error(`GitHub API: ${r.errors.map((e) => e.message).join('; ')}`);
    return r.data.repository;
  }
  async function changes(n) {
    const all = [];
    for (let page = 1; page <= 30; page++) {
      const files = await call(`${api}/repos/${owner}/${repo}/pulls/${n}/files?per_page=100&page=${page}`);
      all.push(...files);
      if (files.length < 100) break;
    }
    return all;
  }
  const FILES = 'pageInfo{hasNextPage endCursor} nodes{path changeType}';
  return {
    /** Every open pull request into `base` that adds or renames a migration. */
    async pulls(base) {
      const out = [];
      for (let after = null; ;) {
        const page = (await query(`query($owner:String!,$repo:String!,$base:String!,$after:String){repository(owner:$owner,name:$repo){
          pullRequests(states:OPEN,baseRefName:$base,first:50,after:$after,orderBy:{field:CREATED_AT,direction:ASC}){
            pageInfo{hasNextPage endCursor} nodes{number title isDraft files(first:100){${FILES}}}}}}`, { base, after })).pullRequests;
        for (const p of page.nodes) {
          const files = p.files ? [...p.files.nodes] : [];
          for (let f = p.files; f && f.pageInfo.hasNextPage;) {
            f = (await query(`query($owner:String!,$repo:String!,$n:Int!,$after:String){repository(owner:$owner,name:$repo){
              pullRequest(number:$n){files(first:100,after:$after){${FILES}}}}}`, { n: p.number, after: f.pageInfo.endCursor })).pullRequest.files;
            files.push(...f.nodes);
          }
          const added = migrations(files.filter((x) => ['ADDED', 'RENAMED', 'COPIED'].includes(x.changeType)).map((x) => x.path));
          out.push({ number: p.number, title: p.title, draft: p.isDraft, added });
        }
        if (!page.pageInfo.hasNextPage) return out;
        after = page.pageInfo.endCursor;
      }
    },
    /** Paths a pull request takes away from the base branch, by deleting or renaming them. */
    async removed(n) {
      const files = await changes(n);
      return new Set(files.filter((f) => ['removed', 'renamed'].includes(f.status)).map((f) => (f.status === 'removed' ? f.filename : f.previous_filename)));
    },
    async added(n) {
      return migrations((await changes(n)).filter((f) => ['added', 'renamed', 'copied'].includes(f.status)).map((f) => f.filename));
    },
    async tree(ref) {
      const t = await call(`${api}/repos/${owner}/${repo}/git/trees/${encodeURIComponent(ref)}?recursive=1`);
      return { paths: t.tree.filter((x) => x.type === 'blob').map((x) => x.path), truncated: t.truncated };
    },
    async list(dir, ref) {
      try {
        const r = await call(`${api}/repos/${owner}/${repo}/contents/${dir.replace(/\/$/, '').split('/').map(encodeURIComponent).join('/')}?ref=${encodeURIComponent(ref)}`);
        return r.filter((x) => x.type === 'file').map((x) => x.path);
      } catch (e) { if (e.status === 404) return []; throw e; }
    },
    async text(path, ref) {
      const r = await call(`${api}/repos/${owner}/${repo}/contents/${path.split('/').map(encodeURIComponent).join('/')}?ref=${encodeURIComponent(ref)}`);
      return Buffer.from(r.content || '', 'base64').toString('utf8');
    },
  };
}

/** Everything about one base branch that the comparison needs. */
async function load(gh, base, pr) {
  const open = await gh.pulls(base);
  // A pull request opened a moment ago may be missing from the list. Never let that pass for "no migrations".
  if (pr && !open.some((p) => p.number === pr.number)) open.push({ number: pr.number, title: '', draft: false, added: await gh.added(pr.number) });
  const pulls = open.filter((p) => p.added.length);
  if (!pulls.length) return { pulls, known: [], anyOrder: async () => false, configured: () => false };
  const tree = await gh.tree(base);
  let paths = tree.paths;
  if (tree.truncated) {
    // Too many files for one answer: list the folders that matter instead.
    paths = [];
    for (const d of new Set(pulls.flatMap((p) => p.added.map((m) => m.dir)))) paths.push(...await gh.list(d, base));
  }
  const known = migrations(paths);
  const custom = new Map();
  const all = [...known, ...pulls.flatMap((p) => p.added)];
  for (const root of new Set(all.map((m) => m.root).filter(Boolean))) {
    if (new Set(all.filter((m) => m.root === root).map((m) => m.dir)).size < 2) continue;
    const module = root.replace(/db\/migration\/$/, '');
    let found = tree.truncated;
    for (const p of paths) if (p.startsWith(`${module}application`) && /\.(ya?ml|properties)$/.test(p))
      found = found || /flyway[\s\S]*locations/i.test(await gh.text(p, base));
    custom.set(root, found);
  }
  // Only looked up when there is something to say about the order.
  let any;
  const anyOrder = async () => {
    if (any === undefined) {
      any = false;
      for (const p of paths.filter((x) => SETTINGS.test(x) && !/(^|\/)(tests?|\w+Tests?|test[A-Z]\w*)\//.test(x)).slice(0, 30)) if (allowsAnyOrder(await gh.text(p, base))) { any = true; break; }
    }
    return any;
  };
  return { pulls, known, anyOrder, configured: (root) => custom.get(root) === true };
}

/** Clashes of one pull request. `blocks` marks those that this pull request, not the other one, should fix. */
async function examine(gh, me, { pulls, known, configured }) {
  const found = [];
  let onBase = clashes(me.added, known, known, configured);
  if (onBase.length) {
    const gone = await gh.removed(me.number);
    onBase = onBase.filter(([, b]) => !gone.has(b.path));
  }
  for (const [a, b] of onBase) found.push({ a, b, other: null, blocks: true });
  for (const p of pulls) {
    if (p.number === me.number) continue;
    // The same file in both means one builds on the other.
    const theirs = p.added.filter((m) => !me.added.some((x) => x.path === m.path));
    const mine = me.added.filter((m) => !p.added.some((x) => x.path === m.path));
    for (const [a, b] of clashes(mine, theirs, known, configured))
      // The older pull request keeps its number, so that not both have to change. Drafts block nobody.
      found.push({ a, b, other: p, blocks: !p.draft && p.number < me.number });
  }
  return found;
}

// --- Output. File names and titles come from strangers, so everything is escaped. ---

const data = (s) => String(s).replace(/%/g, '%25').replace(/\r/g, '%0D').replace(/\n/g, '%0A');
const prop = (s) => data(s).replace(/:/g, '%3A').replace(/,/g, '%2C');
const html = (s) => String(s).replace(/[&<>"'`|\\*_[\]()#@~!\r\n]/g, (c) => `&#${c.charCodeAt(0)};`);
const file = (p) => p.slice(p.lastIndexOf('/') + 1);

function describe(f, base, all) {
  const free = nextFree(f.a, all);
  const where = f.other ? `#${f.other.number}${f.other.draft ? ' (draft)' : ''}` : base;
  const fix = free ? ` The next free number is V${free}.` : '';
  return { where, free, text: `Flyway version ${f.a.version} is also used by ${file(f.b.path)} in ${where}. With both, Flyway refuses to start.`
    + (f.blocks ? ` Renumber this file.${fix}` : ` #${f.other.number} has to change, unless it lands first.`) };
}

async function main(env = process.env, log = console.log) {
  const input = (n) => (env[`INPUT_${n.toUpperCase()}`] || '').trim();
  const mode = input('mode') || 'fail';
  if (!['fail', 'warn'].includes(mode)) throw new Error(`mode must be fail or warn, not "${mode}"`);
  const sequence = input('order') || 'warn';
  if (!['fail', 'warn', 'off'].includes(sequence)) throw new Error(`order must be fail, warn or off, not "${sequence}"`);
  const event = JSON.parse(fs.readFileSync(env.GITHUB_EVENT_PATH, 'utf8'));
  const gh = client(env, input('github-token'));
  const summary = (s) => { if (env.GITHUB_STEP_SUMMARY) fs.appendFileSync(env.GITHUB_STEP_SUMMARY, `${s}\n`); };
  const pr = event.pull_request;
  const base = pr ? pr.base.ref : (event.repository && event.repository.default_branch) || 'main';
  const state = await load(gh, base, pr);
  const all = [...state.known, ...state.pulls.flatMap((p) => p.added)];
  const mine = pr ? state.pulls.filter((p) => p.number === pr.number) : state.pulls;
  if (!mine.length) {
    log(pr ? 'This pull request adds no Flyway migration.' : `No open pull request into ${base} adds a Flyway migration.`);
    return 0;
  }
  let blocked = false;
  const rows = new Set();
  for (const me of mine) for (const f of await examine(gh, me, state)) {
    // Without a pull request we list everything once, from the side that has to change.
    if (!pr && f.other && f.other.number > me.number) continue;
    const d = describe(f, base, all);
    blocked = blocked || f.blocks;
    log(`::${f.blocks && mode === 'fail' ? 'error' : 'warning'} ${pr ? `file=${prop(f.a.path)},` : ''}title=Flyway version clash::${data(pr ? '' : `#${me.number}: `)}${data(d.text)}`);
    rows.add(`| ${pr ? '' : `#${me.number} `}${html(file(f.a.path))} | ${html(file(f.b.path))} | ${f.other ? d.where : html(base)} | ${f.blocks ? (d.free ? `Renumber to V${d.free}` : 'Renumber') : `#${f.other.number} should change`} |`);
  }
  // Order: a warning when it is already wrong, a remark when it depends on what lands first.
  const lateRows = new Set(), remarks = new Set();
  if (sequence !== 'off') for (const me of mine) {
    let { late, after } = order(me, state.pulls, state.known, state.configured);
    if (!(late.length || after.length) || await state.anyOrder()) continue;
    if (late.length) {
      // A pull request may itself move or delete the higher version.
      const gone = await gh.removed(me.number);
      if (gone.size) ({ late, after } = order(me, state.pulls, state.known.filter((k) => !gone.has(k.path)), state.configured));
    }
    const stop = pr && sequence === 'fail' && mode === 'fail';
    for (const [m, top] of late) {
      const free = nextFree(m, all);
      blocked = blocked || stop;
      log(`::${stop ? 'error' : 'warning'} ${pr ? `file=${prop(m.path)},` : ''}title=Flyway version out of order::${data(`${pr ? '' : `#${me.number}: `}${base} already has V${top.version} (${file(top.path)}). A database that has run it will refuse V${m.version} afterwards.${free ? ` Renumber to V${free}` : ' Renumber'}, unless V${top.version} has not been released yet.`)}`);
      lateRows.add(`| ${pr ? '' : `#${me.number} `}${html(file(m.path))} | ${html(file(top.path))} | ${free ? `Renumber to V${free}` : 'Renumber'} |`);
    }
    for (const [m, o, p] of after) remarks.add(`- V${o.version} in #${p.number} has to be released before or together with V${m.version}${pr ? '' : ` in #${me.number}`}.`);
  }
  if (lateRows.size) summary(`### Flyway version comes too late\n\nA database that has already run the higher version refuses a lower one afterwards.\n\n| Migration | Already on ${html(base)} | What to do |\n|---|---|---|\n${[...lateRows].join('\n')}\n`);
  if (remarks.size) {
    const list = [...remarks], shown = list.slice(0, 20);
    if (list.length > 20) shown.push(`- and ${list.length - 20} more`);
    for (const s of shown) log(s.slice(2));
    summary(`### Order of Flyway versions\n\nNothing is wrong yet, but the order matters:\n\n${shown.join('\n')}\n`);
  }
  if (!rows.size) {
    log(`No clash with ${base} or the ${state.pulls.length - (pr ? 1 : 0)} other open pull request(s) that add migrations.`);
    summary('### Flyway versions\n\nNo clash with the base branch or other open pull requests.');
    return blocked ? 1 : 0;
  }
  summary(`### Flyway versions clash\n\nGit merges these without a conflict, but Flyway refuses to start when both are in.\n\n| Migration | Clashes with | In | What to do |\n|---|---|---|---|\n${[...rows].join('\n')}`);
  return pr && blocked && mode === 'fail' ? 1 : 0;
}

module.exports = { version, parse, clashes, order, allowsAnyOrder, nextFree, main };

if (require.main === module) main().then((c) => { process.exitCode = c; }, (e) => {
  const hint = [403, 404].includes(e.status) ? ' The job needs "permissions: contents: read, pull-requests: read".' : '';
  console.log(`::error title=Branchproof could not run::${data(e.message + hint)}`);
  process.exitCode = 1;
});
