"""Standalone isolated E8.4 stand: Postgres + Nginx (real template) + Backend/Bot + Stubs + Playwright E2E."""
from datetime import date, datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import hashlib
import http.client
import json
import os
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import uuid


ROOT = Path(__file__).resolve().parents[2]


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(('127.0.0.1', 0))
        return s.getsockname()[1]


def find_java():
    candidates = [
        shutil.which('java'),
        r'C:\Users\Mi\.jdks\corretto-25.0.4.1\bin\java.exe',
    ]
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            return candidate
    raise FileNotFoundError('Java executable not found')


def find_jar(module):
    jars = [p for p in (ROOT / module / 'target').glob(f'{module}-*.jar') if not p.name.endswith('.original')]
    if not jars:
        raise FileNotFoundError(f'Built JAR for {module} not found; run mvn package first')
    return jars[0]


def make_stub_server():
    state = {
        'outage': False,
        'lock': threading.Lock(),
        'updates': [],
        'next_update_id': 1,
        'sent': [],
    }

    class StubHandler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def send_json(self, code, obj):
            payload = json.dumps(obj).encode('utf-8')
            self.send_response(code)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def read_json(self):
            length = int(self.headers.get('Content-Length', 0))
            if length == 0:
                return {}
            return json.loads(self.rfile.read(length).decode('utf-8'))

        def do_GET(self):
            parsed = urllib.parse.urlsplit(self.path)
            path = parsed.path
            qs = urllib.parse.parse_qs(parsed.query)

            if path == '/__control/telegram/sent':
                with state['lock']:
                    return self.send_json(200, list(state['sent']))

            if '/bot' in path and path.endswith('/getUpdates'):
                with state['lock']:
                    offset = int(qs.get('offset', ['0'])[0])
                    batch = [u for u in state['updates'] if u['update_id'] >= offset]
                    return self.send_json(200, {'ok': True, 'result': batch})

            if state['outage']:
                return self.send_json(503, {'error': 'external_outage'})

            moscow_today = datetime.now(timezone(timedelta(hours=3))).date()
            prev_day = moscow_today - timedelta(days=1)

            if path == '/internal/market-reference/mcftr':
                return self.send_json(200, {
                    'available': True,
                    'series': 'MCFTR',
                    'source': 'МосБиржа (ИСС)',
                    'date': prev_day.isoformat(),
                    'close': 7520.5,
                    'changePercent': 0.95,
                })

            if path == '/internal/market-reference/mcftr/history':
                from_d = date.fromisoformat(qs.get('from', [(moscow_today - timedelta(days=30)).isoformat()])[0])
                through_d = date.fromisoformat(qs.get('through', [prev_day.isoformat()])[0])
                pts = []
                cur = from_d
                val = 7400.0
                while cur <= through_d:
                    if cur.weekday() < 5:
                        pts.append({'date': cur.isoformat(), 'close': round(val, 2)})
                        val += 4.5
                    cur += timedelta(days=1)
                return self.send_json(200, {
                    'available': True,
                    'series': 'MCFTR',
                    'board': 'SNDX',
                    'currency': 'RUB',
                    'source': 'МосБиржа (ИСС)',
                    'points': pts,
                })

            if path.startswith('/api/instruments/'):
                ticker = path.rsplit('/', 1)[-1]
                return self.send_json(200, {
                    'ticker': ticker,
                    'name': 'Сбер E8',
                    'isin': 'RU0009029540',
                    'currency': 'RUB',
                    'lotSize': 10,
                    'source': 't-invest',
                    'identity': {
                        'primary': f'uid-{ticker.lower()}',
                        'tinvestUid': f'uid-{ticker.lower()}',
                        'secid': None,
                        'isin': 'RU0009029540',
                        'tradingClass': 'TQBR',
                        'kind': 'share',
                    },
                })

            if path.startswith('/api/quotes/') and path.endswith('/history'):
                ticker = path.split('/')[3]
                from_d = date.fromisoformat(qs.get('from', [(moscow_today - timedelta(days=30)).isoformat()])[0])
                to_d = date.fromisoformat(qs.get('to', [moscow_today.isoformat()])[0])
                candles = []
                cur = from_d
                while cur <= to_d:
                    if cur.weekday() < 5:
                        candles.append({
                            'date': cur.isoformat(),
                            'open': 300.0,
                            'high': 305.0,
                            'low': 298.0,
                            'close': 300.0,
                            'volume': 1000,
                            'currency': 'RUB',
                            'source': 't-invest',
                            'identity': {
                                'primary': f'uid-{ticker.lower()}',
                                'tinvestUid': f'uid-{ticker.lower()}',
                                'secid': None,
                                'isin': 'RU0009029540',
                                'tradingClass': 'TQBR',
                                'kind': 'share',
                            },
                            'bondPrice': None,
                            'observedAt': datetime.now(timezone.utc).isoformat(),
                            'accrued': 300.0,
                        })
                    cur += timedelta(days=1)
                return self.send_json(200, candles)

            if path.startswith('/api/quotes/'):
                ticker = path.split('/')[3]
                return self.send_json(200, {
                    'ticker': ticker,
                    'price': 300.0,
                    'currency': 'RUB',
                    'timestamp': datetime.now(timezone.utc).isoformat(),
                    'source': 't-invest',
                    'capturedAt': datetime.now(timezone.utc).isoformat(),
                    'freshness': 'FRESH',
                })

            if path.startswith('/api/dividends/'):
                ticker = path.split('/')[3]
                return self.send_json(200, [{
                    'ticker': ticker,
                    'instrumentName': 'Сбер E8',
                    'paymentDate': (moscow_today + timedelta(days=14)).isoformat(),
                    'exDate': (moscow_today + timedelta(days=7)).isoformat(),
                    'amountPerShare': 33.3,
                    'currency': 'RUB',
                }])

            if path == '/api/news':
                return self.send_json(200, [])

            return self.send_json(404, {'error': 'not_found'})

        def do_POST(self):
            path = urllib.parse.urlsplit(self.path).path
            body = self.read_json()

            if path == '/__control/outage':
                state['outage'] = bool(body.get('down'))
                return self.send_json(200, {'outage': state['outage']})

            if path == '/__control/telegram/push':
                with state['lock']:
                    uid = state['next_update_id']
                    state['next_update_id'] += 1
                    state['updates'].append({
                        'update_id': uid,
                        'message': {
                            'message_id': uid,
                            'chat': {'id': int(body['chatId']), 'type': 'private'},
                            'text': str(body['text']),
                        },
                    })
                return self.send_json(200, {'updateId': uid})

            if '/bot' in path and path.endswith('/sendMessage'):
                with state['lock']:
                    state['sent'].append({'chatId': int(body['chat_id']), 'text': str(body['text'])})
                return self.send_json(200, {'ok': True, 'result': {'message_id': 1}})

            if path == '/internal/fx':
                return self.send_json(200, [])

            return self.send_json(404, {'error': 'not_found'})

    server = ThreadingHTTPServer(('0.0.0.0', 0), StubHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


def wait_http(port, path, expected_codes=(200, 401), timeout_s=60):
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        try:
            conn = http.client.HTTPConnection('127.0.0.1', port, timeout=2)
            conn.request('GET', path)
            status = conn.getresponse().status
            conn.close()
            if status in expected_codes:
                return status
        except Exception:
            pass
        time.sleep(0.5)
    raise AssertionError(f'Service on port {port} did not become ready at {path}')


def register_owner(origin, email, password):
    import urllib.error
    import urllib.request

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    jar = []

    def req(path, method='GET', body=None, csrf=None, form=False):
        headers = {'Origin': origin}
        if jar:
            headers['Cookie'] = '; '.join(jar)
        if csrf:
            headers[csrf['headerName']] = csrf['token']
        data = None
        if body is not None:
            if form:
                data = urllib.parse.urlencode(body).encode('utf-8')
                headers['Content-Type'] = 'application/x-www-form-urlencoded'
            else:
                data = json.dumps(body).encode('utf-8')
                headers['Content-Type'] = 'application/json'
        request = urllib.request.Request(origin + path, data=data, headers=headers, method=method)
        try:
            with opener.open(request, timeout=10) as resp:
                for sc in resp.headers.get_all('Set-Cookie') or []:
                    jar.append(sc.split(';', 1)[0])
                raw = resp.read().decode('utf-8')
                return resp.status, (json.loads(raw) if raw else None)
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode('utf-8', errors='replace')
            raise RuntimeError(f'{method} {origin}{path} -> {exc.code}: {err_body}') from exc

    _, csrf = req('/api/auth/csrf')
    _, created = req('/api/auth/register', 'POST', {'email': email, 'password': password}, csrf=csrf)
    return int(created['id'])


def seed_broker_conflict(pg_container, owner_id):
    broker_acc = str(uuid.uuid4())
    broker_ledger = str(uuid.uuid4())
    dep_obs = str(uuid.uuid4())
    buy_obs = str(uuid.uuid4())
    conflict_obs = str(uuid.uuid4())
    dep_op = str(uuid.uuid4())
    buy_op = str(uuid.uuid4())
    dep_dec = str(uuid.uuid4())
    buy_dec = str(uuid.uuid4())
    conflict_dec = str(uuid.uuid4())
    run_id = str(uuid.uuid4())
    moscow_today = datetime.now(timezone(timedelta(hours=3))).date()
    d_dep = (moscow_today - timedelta(days=6)).isoformat()
    d_buy = (moscow_today - timedelta(days=4)).isoformat()
    d_now = (moscow_today - timedelta(days=1)).isoformat()

    h1 = hashlib.sha256(f'dep-{dep_dec}'.encode()).hexdigest()
    h2 = hashlib.sha256(f'buy-{buy_dec}'.encode()).hexdigest()
    h3 = hashlib.sha256(f'cfl-{conflict_dec}'.encode()).hexdigest()
    a1 = hashlib.sha256(f'app1-{dep_dec}'.encode()).hexdigest()
    a2 = hashlib.sha256(f'app2-{buy_dec}'.encode()).hexdigest()

    sql = f"""
    BEGIN;
    INSERT INTO securities (ticker, isin, name, currency)
    VALUES ('E8SBER', 'RU0009029540', 'Сбер E8', 'RUB')
    ON CONFLICT (ticker) DO NOTHING;

    WITH sec AS (SELECT id FROM securities WHERE ticker = 'E8SBER')
    SELECT id FROM sec;
    INSERT INTO ledger_account (id, owner_id, mode) VALUES ('{broker_acc}', {owner_id}, 'BROKER');
    INSERT INTO account_ledger (id, account_id) VALUES ('{broker_ledger}', '{broker_acc}');
    INSERT INTO ledger_broker_scope (ledger_id, broker, environment) VALUES ('{broker_ledger}', 't-invest', 'SANDBOX');
    INSERT INTO ledger_broker_account_ref (ledger_id, external_account_ref) VALUES ('{broker_ledger}', 'ext-e8-account');

    INSERT INTO ledger_broker_observation
        (id, ledger_id, external_account_ref, source_method, request_context, source_status, source_time_text,
         payload_format, payload, original_payment_currency, original_payment_text)
    VALUES
        ('{dep_obs}', '{broker_ledger}', 'ext-e8-account', 'GetOperations', 'internal-secret-ctx', 'EXECUTED', '{d_dep}',
         'json', convert_to('INTERNAL_RAW_BYTES_SECRET', 'UTF8'), 'RUB', '50000'),
        ('{buy_obs}', '{broker_ledger}', 'ext-e8-account', 'GetOperations', 'internal-secret-ctx', 'EXECUTED', '{d_buy}',
         'json', convert_to('INTERNAL_RAW_BYTES_SECRET', 'UTF8'), 'RUB', '-30000'),
        ('{conflict_obs}', '{broker_ledger}', 'ext-e8-account', 'GetOperationsByCursor', 'internal-secret-ctx', 'PENDING_CHECK', '{d_now}',
         'json', convert_to('INTERNAL_RAW_BYTES_SECRET', 'UTF8'), 'RUB', '-30000');

    INSERT INTO ledger_observation_external_ref (observation_id, id_role, external_id)
    VALUES ('{conflict_obs}', 'ORDER', 'e8-ambiguous-order-1');

    INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by)
    VALUES
        ('{dep_op}', '{broker_ledger}', 'DEPOSIT', 'BROKER', 'CONFIRMED', {owner_id}),
        ('{buy_op}', '{broker_ledger}', 'BUY', 'BROKER', 'CONFIRMED', {owner_id});

    INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
    VALUES
        ('{dep_op}', 'RUB', 50000, '{d_dep}'),
        ('{buy_op}', 'RUB', -30000, '{d_buy}');

    INSERT INTO ledger_instrument_movement (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
    SELECT '{buy_op}', id, 100, 300, 'RUB', '{d_buy}' FROM securities WHERE ticker = 'E8SBER';

    INSERT INTO ledger_component_origin (ledger_id, operation_id, component, observation_id, mode, source_field, rule_version, inputs)
    VALUES
        ('{broker_ledger}', '{dep_op}', 'CASH', '{dep_obs}', 'OBSERVED', 'payment', NULL, NULL),
        ('{broker_ledger}', '{buy_op}', 'CASH', '{buy_obs}', 'OBSERVED', 'payment', NULL, NULL),
        ('{broker_ledger}', '{buy_op}', 'INSTRUMENT', '{buy_obs}', 'DERIVED', 'quantity', 'e8:v1', '100');

    INSERT INTO ledger_broker_decision
        (id, ledger_id, observation_id, operation_id, status, basis, request_sha256, application_sha256)
    VALUES
        ('{dep_dec}', '{broker_ledger}', '{dep_obs}', '{dep_op}', 'CONFIRMED', 'Confirmed broker deposit', '{h1}', '{a1}'),
        ('{buy_dec}', '{broker_ledger}', '{buy_obs}', '{buy_op}', 'CONFIRMED', 'Confirmed broker fill', '{h2}', '{a2}');

    INSERT INTO ledger_broker_decision
        (id, ledger_id, observation_id, operation_id, status, basis, request_sha256,
         gap_instrument_id, gap_from, candidate_operations)
    SELECT '{conflict_dec}', '{broker_ledger}', '{conflict_obs}', NULL, 'CONFLICT',
           'Требуется подтверждение связи записи брокера со сделкой E8SBER', '{h3}',
           id, '{d_buy}', ARRAY['{buy_op}'::uuid]
    FROM securities WHERE ticker = 'E8SBER';

    INSERT INTO broker_import_run_identity (run_id, account_id, generation) VALUES ('{run_id}', '{broker_acc}', 1);
    INSERT INTO broker_import_job (run_id, account_id, source_step, reviewed_through, reviewed_pending, reviewed_conflicts)
    VALUES ('{run_id}', '{broker_acc}', 'COMPLETE', 1, 0, 0);
    INSERT INTO broker_import_run (run_id, account_id, generation, status, reason)
    VALUES ('{run_id}', '{broker_acc}', 1, 'applied', 'applied');
    INSERT INTO broker_import_reconciliation (run_id, status, reason, compared, mismatches, last_success)
    VALUES ('{run_id}', 'success', 'reconciled', 2, 0, now());
    COMMIT;
    """
    proc = subprocess.run(
        ['docker', 'exec', '-i', pg_container, 'psql', '-U', 'test', '-d', 'test', '-v', 'ON_ERROR_STOP=1'],
        input=sql, text=True, encoding='utf-8', capture_output=True, check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f'Broker seed failed:\n{proc.stderr}\n{proc.stdout}')
    return broker_acc


def main():
    java = find_java()
    pf_jar = find_jar('portfolio-service')
    bot_jar = find_jar('telegram-bot-service')
    dist_dir = ROOT / 'frontend' / 'dist'
    nginx_tpl = ROOT / 'frontend' / 'nginx.conf.template'
    if not (dist_dir / 'index.html').is_file():
        raise FileNotFoundError('frontend/dist/index.html missing; run npm run build first')

    pg_name = f'e8-pg-{secrets.token_hex(4)}'
    ngx_name = f'e8-nginx-{secrets.token_hex(4)}'
    network = f'e8-net-{secrets.token_hex(4)}'
    bot_work = Path(tempfile.mkdtemp(prefix='e8bot_', dir=ROOT))
    pf_log = bot_log = pf_proc = bot_proc = stub = None
    try:
        stub = make_stub_server()
        stub_port = stub.server_port
        stub_url = f'http://127.0.0.1:{stub_port}'
        subprocess.run(['docker', 'network', 'create', network], check=True, capture_output=True, text=True)

        subprocess.run([
            'docker', 'run', '-d', '--rm', '--name', pg_name, '--network', network,
            '-e', 'POSTGRES_DB=test', '-e', 'POSTGRES_USER=test', '-e', 'POSTGRES_PASSWORD=test',
            '-p', '127.0.0.1::5432', 'postgres:17-alpine',
        ], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        pg_port = int(subprocess.check_output(['docker', 'port', pg_name, '5432'], text=True).strip().rsplit(':', 1)[-1])

        deadline = time.time() + 45
        while time.time() < deadline:
            r = subprocess.run(['docker', 'exec', pg_name, 'pg_isready', '-U', 'test', '-d', 'test'], capture_output=True)
            if r.returncode == 0:
                break
            time.sleep(0.5)
        else:
            raise AssertionError('Postgres container timed out')

        pf_port = free_port()
        bot_port = free_port()

        subprocess.run([
            'docker', 'run', '-d', '--rm', '--name', ngx_name, '--network', network,
            '--add-host=host.docker.internal:host-gateway',
            '-e', f'PORTFOLIO_UPSTREAM=host.docker.internal:{pf_port}',
            '-e', f'MARKET_DATA_UPSTREAM=host.docker.internal:{stub_port}',
            '-v', f'{nginx_tpl.resolve()}:/etc/nginx/templates/default.conf.template:ro',
            '-v', f'{dist_dir.resolve()}:/usr/share/nginx/html:ro',
            '-p', '127.0.0.1::80', 'nginx:1.27-alpine',
        ], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        ngx_port = int(subprocess.check_output(['docker', 'port', ngx_name, '80'], text=True).strip().rsplit(':', 1)[-1])
        origin = f'http://127.0.0.1:{ngx_port}'

        pf_log = open(bot_work / 'portfolio.log', 'w', encoding='utf-8')
        bot_log = open(bot_work / 'bot.log', 'w', encoding='utf-8')

        pf_proc = subprocess.Popen([
            java, '-jar', str(pf_jar),
            '--spring.profiles.active=test',
            f'--server.port={pf_port}',
            '--server.address=0.0.0.0',
            f'--spring.datasource.url=jdbc:postgresql://127.0.0.1:{pg_port}/test',
            '--spring.datasource.username=test',
            '--spring.datasource.password=test',
            f'--app.market-data.base-url={stub_url}',
            f'--app.security.browser-origins={origin}',
            '--e1.telegram.workload-key=pt-workload-e8-stand',
            f'--notifications.webhook-url=http://127.0.0.1:{bot_port}/api/events',
            '--e1.telegram.portfolio-events-key=pt-p-event-e8-stand',
        ], cwd=ROOT, stdout=pf_log, stderr=subprocess.STDOUT)

        rel_bot_dir = bot_work.relative_to(ROOT).as_posix()
        bot_proc = subprocess.Popen([
            java, '-jar', str(bot_jar),
            '--spring.profiles.active=dev',
            f'--server.port={bot_port}',
            '--server.address=127.0.0.1',
            f'--spring.datasource.url=jdbc:h2:file:./{rel_bot_dir}/dev-bot;DB_CLOSE_ON_EXIT=FALSE',
            '--telegram.bot-token=e8-stub-token',
            f'--telegram.api-base-url={stub_url}',
            '--telegram.poll-timeout-seconds=1',
            '--telegram.poll-interval-ms=200',
            '--app.events.payout-interval=PT0.2S',
            f'--portfolio-service.base-url=http://127.0.0.1:{pf_port}',
            '--e1.telegram.workload-key=pt-workload-e8-stand',
            '--e1.telegram.portfolio-events-key=pt-p-event-e8-stand',
            '--e1.telegram.market-events-key=pt-m-event-e8-stand',
        ], cwd=ROOT, stdout=bot_log, stderr=subprocess.STDOUT)

        wait_http(pf_port, '/api/auth/me', (401,))
        wait_http(bot_port, '/api/events', (401, 405))
        wait_http(ngx_port, '/', (200,))

        owner1_email = 'e8-owner1@fixture.invalid'
        owner1_pass = 'Owner1Pass!2026'
        owner1_id = register_owner(origin, owner1_email, owner1_pass)
        broker_id = seed_broker_conflict(pg_name, owner1_id)

        subprocess.run([
            sys.executable, str(ROOT / 'frontend/e2e/e8_browser_e2e.py'),
            '--origin', origin,
            '--stub-url', stub_url,
            '--bot-url', f'http://127.0.0.1:{bot_port}',
            '--owner1-email', owner1_email,
            '--owner1-password', owner1_pass,
            '--broker-account-id', broker_id,
        ], check=True)
    except Exception:
        for cid in (ngx_name,):
            logs = subprocess.run(['docker', 'logs', cid], capture_output=True, text=True, encoding='utf-8', errors='replace')
            print(f'=== logs {cid} ===\n{logs.stdout}\n{logs.stderr}', file=sys.stderr)
        for f_name in ('portfolio.log', 'bot.log'):
            p_log = bot_work / f_name
            if p_log.is_file():
                lines = p_log.read_text(encoding='utf-8', errors='replace').splitlines()[-60:]
                print(f'=== tail {f_name} ===\n' + '\n'.join(lines), file=sys.stderr)
        raise
    finally:
        for p in (pf_proc, bot_proc):
            if p is not None and p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    p.kill()
        for f in (pf_log, bot_log):
            if f is not None:
                f.close()
        if stub is not None:
            stub.shutdown()
        for cid in (ngx_name, pg_name):
            subprocess.run(['docker', 'rm', '-fv', cid], capture_output=True)
        subprocess.run(['docker', 'network', 'rm', network], capture_output=True)
        shutil.rmtree(bot_work, ignore_errors=True)


if __name__ == '__main__':
    main()
