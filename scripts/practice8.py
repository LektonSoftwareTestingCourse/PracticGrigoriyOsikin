"""Run against an isolated, empty practice8 stack. No PANs in output."""
import base64
import collections
import http.client
import http.server
import json
import math
import os
import threading
import time
import urllib.request
from pathlib import Path

out = Path('docs/practice-8')
rows = []
terminal = '8085/api/simulator/terminal/'


def call(path, data=None, auth=None):
    req = urllib.request.Request('http://127.0.0.1:' + path)
    if auth:
        req.add_header('Authorization', 'Basic ' + auth)
    if data is not None:
        req.add_header('Content-Type', 'application/json')
        req.data = json.dumps(data).encode()
    with urllib.request.urlopen(req, timeout=15) as response:
        return json.loads(response.read() or 'null')


class Meter(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != '/api/transactions':
            return self.send_error(404)
        if self.headers.get('Transfer-Encoding') == 'chunked':
            body = bytearray()
            while size := int(self.rfile.readline().split(b';')[0], 16):
                body.extend(self.rfile.read(size))
                self.rfile.read(2)
            self.rfile.readline()
        else:
            body = self.rfile.read(int(self.headers['Content-Length']))
        tx = json.loads(body)
        conn = http.client.HTTPConnection('127.0.0.1', 8080, timeout=10)
        start = time.monotonic()
        status, raw, code = 502, b'{}', 'network'
        try:
            conn.request('POST', self.path, body, {'Content-Type': 'application/json'})
            resp = conn.getresponse()
            status, raw = resp.status, resp.read()
            code = json.loads(raw).get('responseCode') if status == 200 else str(status)
        except (OSError, ValueError, http.client.HTTPException):
            pass
        finally:
            conn.close()
            rows.append((start, tx['stan'], code, (time.monotonic()-start)*1000))
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def trace():
    return call('8080/api/transactions/search?limit=1')['total']


def run():
    auth = base64.b64encode(os.environ['MQ_LOGIN'].encode()).decode()
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 18080), Meter)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    existing = call('8081/api/cards?status=ACTIVE&limit=1')['total']
    if existing not in (0, 50) or trace() != 0:
        raise RuntimeError("Expected an isolated stack with no transactions")
    for _ in range(50-existing):
        call('8080/api/cards', dict(bin='400000', cardholderName='PRACTICE CARD',
                                    currencyCode='643', initialBalance=1000000000,
                                    dailyLimit=1000000000, monthlyLimit=1000000000))
    print('cards ready', trace())
    samples = []
    for seconds in [60, 305]:
        rows.clear()
        before = trace()
        epoch = time.time()
        begin = time.monotonic()
        call(terminal+'start-continuous', dict(tps=10, transactionType='NORMAL'))
        try:
            for t in range(5, seconds+1, 5):
                time.sleep(max(0, begin+t-time.monotonic()))
                if t == seconds:
                    break
                if not rows:
                    raise RuntimeError('no traffic through meter')
                queue = call('15672/api/queues/%2F/transaction-log', auth=auth)
                sample = [t, len(rows), trace()-before, queue['messages_ready'],
                          queue['messages_unacknowledged']]
                print(sample, collections.Counter(r[2] for r in rows))
                if seconds > 60:
                    samples.append(sample)
        finally:
            call(terminal+'stop', {})
        elapsed = time.monotonic()-begin
        time.sleep(6)
        if not rows:
            raise RuntimeError('no transactions recorded')
        summary = dict(epoch=epoch, seconds=elapsed, requests=len(rows),
                       unique=len(set(r[1] for r in rows)), codes=collections.Counter(r[2] for r in rows),
                       p95_ms=sorted(r[3] for r in rows)[math.ceil(.95*len(rows))-1],
                       trace_delta=trace()-before)
        print(summary)
        if seconds == 60:
            if summary['trace_delta'] != len(rows):
                raise RuntimeError('warmup trace is incomplete')
            warmup = summary
    (out/'load.json').write_text(json.dumps(dict(warmup=warmup, measurement=summary,
                                                samples=samples), indent=2)+'\n')


if __name__ == '__main__':
    run()
