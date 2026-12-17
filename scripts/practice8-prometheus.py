"""Export Prometheus observations for the measurement window of practice8.py."""
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

folder = Path('docs/practice-8')
run = json.loads((folder/'load.json').read_text())['measurement']
end = run['epoch'] + run['seconds']
time.sleep(max(0, end + 16 - time.time()))
route = '{application="gateway",method="POST",uri="UNKNOWN"}'
queries = {
    'gateway_rps': f'sum(rate(http_server_requests_seconds_count{route}[1m]))',
    'gateway_p95_s': 'histogram_quantile(0.95, sum by(le) (rate('
                     f'http_server_requests_seconds_bucket{route}[1m])))',
    'cpu': 'max by(application) (process_cpu_usage)',
    'pool_active': 'max by(application) (hikaricp_connections_active)',
    'pool_max': 'max by(application) (hikaricp_connections_max)',
    'pool_pending': 'max by(application) (hikaricp_connections_pending)',
}
results = {}
for name, query in queries.items():
    params = urllib.parse.urlencode(dict(query=query, start=run['epoch']+60, end=end, step=15))
    with urllib.request.urlopen('http://127.0.0.1:9090/api/v1/query_range?'+params, timeout=10) as res:
        series = json.load(res)['data']['result']
    results[name] = {item['metric'].get('application', 'gateway'):
                     [round(float(v), 5) if v != 'NaN' else None for _, v in item['values']]
                     for item in series}
    print(name, list(results[name]))
(folder/'prometheus.json').write_text(json.dumps(results, indent=2, allow_nan=False)+'\n')
