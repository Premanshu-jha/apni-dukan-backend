"""A stand-in for the WhatsApp provider, on this machine only: writes down what it is asked to send, sends nothing."""
import json, os, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_POST(self):
        d = self.rfile.read(int(self.headers.get('Content-Length') or 0)).decode(); open(os.environ['OUT'] + '/wa.jsonl', 'a').write(json.dumps(json.loads(d)) + '\n'); b = b'{"status":"success","hasError":false,"request_id":"local-1"}'
        self.send_response(200); self.send_header('Content-Type', 'application/json'); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
ThreadingHTTPServer(('127.0.0.1', int(sys.argv[1])), H).serve_forever()
