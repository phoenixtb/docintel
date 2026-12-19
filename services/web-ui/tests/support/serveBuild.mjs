/**
 * Serves the built app (build/) the way nginx does in the image: files as they are, every
 * other path the SPA's index.html, and the response headers of csp.mjs. The Playwright tests
 * run against this, so they exercise the artefact that ships under the policy it ships with.
 * `vite preview` cannot stand in: SvelteKit renders its own page there, whose inline script
 * is not the one in build/index.html that the policy's hash admits.
 *
 *   node tests/support/serveBuild.mjs [port]     CSP_CONNECT_SRC: origins for connect-src
 */
import { readFile } from 'node:fs/promises';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { extname, join, normalize, resolve, sep } from 'node:path';
import { securityHeaders } from '../../csp.mjs';

const root = resolve('build');
const port = Number(process.argv[2] ?? 4173);
const connect = (process.env.CSP_CONNECT_SRC ?? '').split(/\s+/).filter(Boolean);
const headers = securityHeaders(readFileSync(join(root, 'index.html'), 'utf8'), connect);

const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.webp': 'image/webp',
  '.woff2': 'font/woff2',
};

/** The file a request path names, or null when it is not a file inside build/. */
async function fileFor(pathname) {
  let decoded;
  try {
    decoded = decodeURIComponent(pathname);
  } catch {
    return null;
  }
  const path = normalize(join(root, decoded));
  if (path !== root && !path.startsWith(root + sep)) return null;
  try {
    return { path, body: await readFile(path) };
  } catch {
    return null;
  }
}

createServer(async (request, response) => {
  const { pathname } = new URL(request.url ?? '/', 'http://localhost');
  const asset = extname(pathname) ? await fileFor(pathname) : null;
  if (extname(pathname) && !asset) {
    // As nginx: a missing file is 404, only a route falls back to the page.
    response.writeHead(404, headers).end();
    return;
  }
  const file = asset ?? { path: join(root, 'index.html'), body: await readFile(join(root, 'index.html')) };
  response.writeHead(200, {
    ...headers,
    'Content-Type': TYPES[extname(file.path)] ?? 'application/octet-stream',
    'Cache-Control': 'no-store',
  });
  response.end(request.method === 'HEAD' ? undefined : file.body);
}).listen(port, () => {
  process.stdout.write(`serving ${root} on http://localhost:${port}\n`);
});
