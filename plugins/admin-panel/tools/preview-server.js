'use strict';

const fs = require('fs');
const http = require('http');
const path = require('path');

const root = path.join(__dirname, '..', 'build', 'web', 'panel');
const port = Number(process.env.TSERVER_PREVIEW_PORT || 4173);
const apiTarget = process.env.TSERVER_PREVIEW_API;
const types = { '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8', '.js': 'text/javascript; charset=utf-8' };
const server = http.createServer((request, response) => {
  if (request.url.startsWith('/admin/api/') || request.url.startsWith('/plugins/tserver-admin/api/')) {
    if (apiTarget) {
      const upstream = http.request(new URL(request.url, apiTarget), {
        method: request.method,
        headers: { ...request.headers, host: new URL(apiTarget).host },
      }, (upstreamResponse) => {
        response.writeHead(upstreamResponse.statusCode || 502, upstreamResponse.headers);
        upstreamResponse.pipe(response);
      });
      upstream.on('error', () => {
        response.writeHead(502, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ error: 'PREVIEW_API', message: 'Preview API is unavailable' }));
      });
      request.pipe(upstream);
      return;
    }
    response.writeHead(503, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify({ error: 'PREVIEW', message: 'Preview server has no live API' }));
    return;
  }
  const name = request.url.endsWith('/') || request.url.endsWith('/index.html') ? 'index.html' : path.basename(request.url);
  const file = path.join(root, name);
  if (!file.startsWith(root) || !fs.existsSync(file)) {
    response.writeHead(404).end();
    return;
  }
  response.writeHead(200, { 'Content-Type': types[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-store' });
  fs.createReadStream(file).pipe(response);
});
server.listen(port, '127.0.0.1', () => console.log(`Admin panel preview: http://127.0.0.1:${port}/admin/index.html`));
