"""A tiny stand-in for the file storage, for local tests only: keeps objects in memory, checks no signatures."""
import re, struct, sys, zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse
OBJ = {}

def png():
    raw = b''.join(b'\0' + b'\xe6\xea\xf0' * 256 for _ in range(256))
    def chunk(t, d): return struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 256, 256, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(raw)) + chunk(b'IEND', b'')
TILE = png()

def unchunk(b):
    out, i = b'', 0
    while i < len(b):
        j = b.index(b'\r\n', i); n = int(b[i:j].split(b';')[0], 16)
        if n == 0: break
        out += b[j + 2:j + 2 + n]; i = j + 2 + n + 2
    return out

class H(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def log_message(self, *a): pass
    def key(self): return unquote(urlparse(self.path).path)
    def out(self, code, body=b'', ctype='application/xml', extra=()):
        self.send_response(code)
        self.send_header('Access-Control-Allow-Origin', '*'); self.send_header('Access-Control-Allow-Headers', '*')
        self.send_header('Access-Control-Allow-Methods', 'GET,PUT,HEAD'); self.send_header('ETag', '"x"')
        self.send_header('Content-Type', ctype); self.send_header('Content-Length', str(len(body)))
        for k, v in extra: self.send_header(k, v)
        self.end_headers()
        if self.command != 'HEAD': self.wfile.write(body)
    def do_OPTIONS(self): self.out(204)
    def do_PUT(self):
        src = self.headers.get('x-amz-copy-source')
        if 'chunked' in (self.headers.get('Transfer-Encoding') or ''):
            data = b''
            while True:
                n = int(self.rfile.readline().split(b';')[0], 16); part = self.rfile.read(n); self.rfile.readline()
                if n == 0: break
                data += part
        else: data = self.rfile.read(int(self.headers.get('Content-Length') or 0))
        if (self.headers.get('x-amz-content-sha256') or '').startswith('STREAMING'): data = unchunk(data)
        if src:
            s = OBJ.get('/' + unquote(src).lstrip('/'))
            if not s: return self.out(404, b'<Error><Code>NoSuchKey</Code></Error>')
            OBJ[self.key()] = s
            return self.out(200, b'<CopyObjectResult><ETag>"x"</ETag><LastModified>2026-01-01T00:00:00.000Z</LastModified></CopyObjectResult>')
        OBJ[self.key()] = (data, self.headers.get('Content-Type') or 'application/octet-stream'); self.out(200)
    def do_GET(self):
        if self.key().startswith('/tiles/'): return self.out(200, TILE, 'image/png')
        o = OBJ.get(self.key())
        if not o: return self.out(404, b'<Error><Code>NoSuchKey</Code></Error>')
        m = re.match(r'bytes=(\d+)-(\d*)', self.headers.get('Range') or '')
        if m:
            a = int(m[1]); b = min(int(m[2]) if m[2] else len(o[0]) - 1, len(o[0]) - 1)
            return self.out(206, o[0][a:b + 1], o[1], [('Content-Range', f'bytes {a}-{b}/{len(o[0])}')])
        self.out(200, *o)
    do_HEAD = do_GET
    def do_DELETE(self): OBJ.pop(self.key(), None); self.out(204)
ThreadingHTTPServer(('127.0.0.1', int(sys.argv[1])), H).serve_forever()
