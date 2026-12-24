// Local only: an https front for the test browser, which maps clozest.in and photos.clozest.in to this machine.
// Also the test's own "edge": the apps' calls reach the backend through it with the sample edge value.
import { readFileSync } from 'node:fs'
import http from 'node:http'
import https from 'node:https'
const [dir, store, back, edge, ...sites] = process.argv.slice(2)   // sites: port=wranglerPort
const tls = { key: readFileSync(`${dir}/key.pem`), cert: readFileSync(`${dir}/cert.pem`) }
const pass = (req, res, port, path, headers) => {
  const p = http.request({ host: '127.0.0.1', port, path, method: req.method, headers }, (r) => { res.writeHead(r.statusCode, r.headers); r.pipe(res) })
  p.on('error', () => { res.writeHead(502); res.end() }); req.pipe(p)
}
for (const s of sites) {
  const [port, to] = s.split('=')
  https.createServer(tls, (req, res) => (req.headers.host ?? '').startsWith('photos.')
    ? pass(req, res, store, `/photos${req.url}`, { ...req.headers, host: 'localhost' })
    : pass(req, res, to, req.url, { ...req.headers, host: 'clozest.in' })).listen(+port, '127.0.0.1')
}
http.createServer((req, res) => pass(req, res, back, req.url, { ...req.headers, 'x-clozest-edge': edge })).listen(58080, '127.0.0.1')
