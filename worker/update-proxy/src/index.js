/**
 * OpenUltron Private Update Proxy (Cloudflare Worker)
 *
 * Flow: App -> Cloudflare Worker (UPDATE_PASSWORD) -> Private GitHub Releases (GITHUB_TOKEN) -> APK stream
 * Secrets (set via `wrangler secret put`, NEVER hardcoded in repo or APK):
 *   - GITHUB_TOKEN     : Fine-grained GitHub PAT with Contents: Read access to the private repo
 *   - UPDATE_PASSWORD  : Password you create and enter once in Ultron app Settings
 *
 * Endpoints:
 *   GET /latest                 -> JSON { version, versionName, tag, changelog, apkName, size, assetId, publishedAt }
 *   GET /download[?assetId=...] -> Streams the APK binary directly from GitHub Assets API
 */

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'Authorization, X-Update-Password, Content-Type',
  'Access-Control-Allow-Methods': 'GET, OPTIONS',
};

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', ...CORS },
  });
}

function timingSafeEqual(a, b) {
  const enc = new TextEncoder();
  const ab = enc.encode(String(a || ''));
  const bb = enc.encode(String(b || ''));
  const len = Math.max(ab.length, bb.length);
  let diff = ab.length ^ bb.length;
  for (let i = 0; i < len; i++) {
    diff |= (ab[i] ?? 0) ^ (bb[i] ?? 0);
  }
  return diff === 0;
}

function checkAuth(request, env) {
  const expected = env.UPDATE_PASSWORD || '';
  if (!expected) return { ok: false, status: 500, error: 'Worker secret UPDATE_PASSWORD is not configured' };
  const auth = request.headers.get('Authorization') || '';
  const bearer = auth.toLowerCase().startsWith('bearer ') ? auth.slice(7).trim() : '';
  const supplied = bearer || (request.headers.get('X-Update-Password') || '').trim();
  if (!supplied || !timingSafeEqual(supplied, expected)) {
    return { ok: false, status: 401, error: 'Invalid or missing update password' };
  }
  return { ok: true };
}

async function fetchReleases(env) {
  const repo = env.GITHUB_REPO || 'haritrader25-source/OpenUltron';
  const token = env.GITHUB_TOKEN || '';
  if (!token) throw new Error('Worker secret GITHUB_TOKEN is not configured');
  const res = await fetch(`https://api.github.com/repos/${repo}/releases?per_page=10`, {
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: 'application/vnd.github+json',
      'User-Agent': 'OpenUltron-Update-Proxy/1.0',
      'X-GitHub-Api-Version': '2022-11-28',
    },
  });
  if (!res.ok) {
    throw new Error(`GitHub API HTTP ${res.status}`);
  }
  return res.json();
}

function pickApkRelease(releases) {
  if (!Array.isArray(releases)) return null;
  for (const r of releases) {
    if (r.draft || r.prerelease) continue;
    const asset = (r.assets || []).find((a) => /^Ultron-.*\.apk$/i.test(a.name || ''));
    if (asset) return { release: r, asset };
  }
  return null;
}

export default {
  async fetch(request, env) {
    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: CORS });
    }
    if (request.method !== 'GET') {
      return json({ error: 'Method not allowed' }, 405);
    }

    const auth = checkAuth(request, env);
    if (!auth.ok) return json({ error: auth.error }, auth.status);

    const url = new URL(request.url);
    const repo = env.GITHUB_REPO || 'haritrader25-source/OpenUltron';

    if (url.pathname === '/latest') {
      try {
        const releases = await fetchReleases(env);
        const picked = pickApkRelease(releases);
        if (!picked) return json({ error: 'No APK release found' }, 404);
        const { release, asset } = picked;
        const version = String(release.tag_name || '').replace(/^v/i, '').trim();
        return json({
          version,
          versionName: version,
          tag: release.tag_name || '',
          changelog: String(release.body || '').trim(),
          apkName: asset.name,
          size: asset.size || 0,
          assetId: String(asset.id),
          publishedAt: release.published_at || '',
        });
      } catch (err) {
        return json({ error: err?.message || 'Failed to fetch latest release' }, 502);
      }
    }

    if (url.pathname === '/download') {
      try {
        let assetId = (url.searchParams.get('assetId') || '').replace(/[^\d]/g, '');
        let apkName = 'Ultron-update.apk';
        let size = 0;

        if (!assetId) {
          const releases = await fetchReleases(env);
          const picked = pickApkRelease(releases);
          if (!picked) return json({ error: 'No APK release found' }, 404);
          assetId = String(picked.asset.id);
          apkName = picked.asset.name || apkName;
          size = picked.asset.size || 0;
        } else {
          // Look up filename/size from recent releases (also validates asset belongs to this repo's releases).
          const releases = await fetchReleases(env);
          let found = null;
          for (const r of releases || []) {
            const a = (r.assets || []).find((x) => String(x.id) === assetId);
            if (a) {
              found = a;
              break;
            }
          }
          if (!found) return json({ error: 'Release asset not found' }, 404);
          apkName = found.name || apkName;
          size = found.size || 0;
        }

        const assetRes = await fetch(`https://api.github.com/repos/${repo}/releases/assets/${assetId}`, {
          headers: {
            Authorization: `Bearer ${env.GITHUB_TOKEN}`,
            Accept: 'application/octet-stream',
            'User-Agent': 'OpenUltron-Update-Proxy/1.0',
            'X-GitHub-Api-Version': '2022-11-28',
          },
          redirect: 'follow',
        });

        if (!assetRes.ok || !assetRes.body) {
          return json({ error: `GitHub asset download HTTP ${assetRes.status}` }, 502);
        }

        const headers = new Headers(CORS);
        headers.set('Content-Type', 'application/vnd.android.package-archive');
        headers.set('Content-Disposition', `attachment; filename="${apkName.replace(/[^A-Za-z0-9._-]/g, '_')}"`);
        headers.set('Cache-Control', 'no-store');
        const contentLen = assetRes.headers.get('Content-Length') || (size ? String(size) : '');
        if (contentLen) headers.set('Content-Length', contentLen);

        return new Response(assetRes.body, { status: 200, headers });
      } catch (err) {
        return json({ error: err?.message || 'Download proxy error' }, 502);
      }
    }

    return json({ error: 'Not found. Use GET /latest or GET /download' }, 404);
  },
};
