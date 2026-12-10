"""Fixture-only browser check; server has no upstream or working database route."""
import json
import mimetypes
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

DIST = (Path(__file__).resolve().parents[1] / 'dist').resolve(strict=True)
mode = {'available': True}
unknown = []
requests = []

class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        parsed = urlsplit(self.path)
        path = parsed.path
        requests.append(self.path)
        if self.headers.get('Host') != f'127.0.0.1:{self.server.server_port}':
            self.send_error(400); return
        payload = None
        if path == '/api/auth/csrf' and not parsed.query:
            payload = {'headerName': 'X-CSRF-TOKEN', 'token': 'fixture'}
        elif path == '/api/auth/me' and not parsed.query:
            payload = {'id': 1, 'email': 'fixture@example.invalid'}
        elif path == '/api/portfolios' and not parsed.query:
            payload = [{'id': 1, 'name': 'Первый', 'baseCurrency': 'RUB'}, {'id': 2, 'name': 'Второй', 'baseCurrency': 'RUB'}]
        elif path == '/api/ledger-accounts' and not parsed.query:
            payload = []
        elif path == '/api/market-reference/mcftr' and not parsed.query:
            payload = {'available': mode['available'], 'close': '6463.10' if mode['available'] else None,
                       'changePercent': '-0.26' if mode['available'] else None,
                       'date': '2026-12-08' if mode['available'] else None, 'source': 'МосБиржа (ИСС)'}
        elif path in ('/api/portfolios/1/metrics', '/api/portfolios/2/metrics') and not parsed.query:
            number = int(path.split('/')[3])
            payload = {'portfolioId': number, 'baseCurrency': 'RUB', 'valuationStatus': 'FRESH', 'totalValue': 100 * number,
                       'totalCost': 0, 'profit': 0, 'profitPercent': 0, 'dividendsReceived': 0, 'positions': [], 'calculatedAt': '2026-12-08T12:00:00Z'}
        elif path in ('/api/portfolios/1/value-history', '/api/portfolios/2/value-history') and parsed.query == 'days=30':
            payload = {'points': []}
        elif path.startswith('/api/') or path.startswith('/market'):
            unknown.append(self.path); self.send_error(404); return
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('X-Session-User', '1')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers(); self.wfile.write(body); return
        target = (DIST / path.lstrip('/')).resolve()
        if not target.is_relative_to(DIST): self.send_error(404); return
        if not target.is_file():
            if path != '/': self.send_error(404); return
            target = DIST / 'index.html'
        body = target.read_bytes()
        self.send_response(200); self.send_header('Content-Type', mimetypes.guess_type(target)[0] or 'application/octet-stream')
        self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)

    def do_POST(self):
        unknown.append('POST ' + self.path); self.send_error(405)

with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
    thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
    origin = f'http://127.0.0.1:{server.server_port}'
    errors, blocked = [], []
    try:
        with sync_playwright() as pw:
            browser = pw.chromium.launch(channel='chrome', headless=True)
            context = browser.new_context(service_workers='block', viewport={'width': 1280, 'height': 850})
            def route_handler(route):
                u = urlsplit(route.request.url)
                if f'{u.scheme}://{u.netloc}' != origin:
                    blocked.append(route.request.url); route.abort()
                else: route.continue_()
            context.route('**/*', route_handler)
            page = context.new_page(); page.on('pageerror', lambda error: errors.append(str(error)))
            page.goto(origin, wait_until='domcontentloaded')
            card = page.get_by_role('region', name='Справочный индекс MCFTR')
            expect(card).to_contain_text('6 463,10 п.')
            expect(card).to_contain_text('−0,26% к предыдущему закрытию')
            expect(card).to_contain_text('08.12.2026')
            expect(card).to_contain_text('МосБиржа (ИСС)')
            expect(page.locator('.stat-card').first).to_contain_text('100,00')
            before = len([x for x in requests if x == '/api/market-reference/mcftr'])
            page.get_by_label('Портфель:').select_option('2')
            expect(page.locator('.stat-card').first).to_contain_text('200,00')
            expect(card).to_contain_text('6 463,10 п.')
            assert len([x for x in requests if x == '/api/market-reference/mcftr']) == before
            mode['available'] = False
            page.reload(wait_until='domcontentloaded')
            expect(card).to_contain_text('Недоступно')
            expect(card).not_to_contain_text('6 463,10')
            expect(page.locator('.stat-card').first).to_contain_text('200,00')
            assert not unknown, unknown
            assert not blocked, blocked
            assert not errors, errors
            print(f'MCFTR_BROWSER_OK requests={len(requests)} unknown={len(unknown)} outside={len(blocked)} errors={len(errors)}')
            browser.close()
    finally:
        server.shutdown(); thread.join()
