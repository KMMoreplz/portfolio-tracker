"""E6 opt-in: existing SPA, same-origin real portfolio API, no market or work-stack route."""
import http.client
import mimetypes
import os
import sys
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit
from typing import cast

from playwright.sync_api import sync_playwright, expect

DIST = Path(sys.argv[1]).resolve(strict=True)
PORT = int(sys.argv[2])
CLOSED, PARTIAL = sys.argv[3:5]
API = []


class LocalIngress(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def do_GET(self):
        self.handle_request()

    def do_POST(self):
        self.handle_request()

    def handle_request(self):
        parsed = urlsplit(self.path)
        path = parsed.path
        if parsed.scheme or parsed.netloc or self.headers.get('Host') != f'127.0.0.1:{cast(ThreadingHTTPServer, self.server).server_port}':
            self.send_error(400)
            return
        if path.startswith('/api/'):
            if self.command == 'POST' and path != '/api/auth/login' and not path.endswith('/analytics/recheck'):
                self.send_error(405)
                return
            if path not in ('/api/auth/csrf', '/api/auth/login', '/api/auth/me', '/api/portfolios', '/api/ledger-accounts') and not (
                path.startswith('/api/ledger-accounts/') and '/analytics' in path
            ):
                self.send_error(404)
                return
            if path.startswith('/api/ledger-accounts/') and path.split('/')[3] not in (CLOSED, PARTIAL):
                self.send_error(404)
                return
            conn = http.client.HTTPConnection('127.0.0.1', PORT, timeout=20)
            try:
                headers = {k: v for k, v in self.headers.items() if k.lower() not in ('connection', 'accept-encoding')}
                body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
                conn.request(self.command, self.path, body, headers)
                response = conn.getresponse()
                content = response.read()
                API.append((path, response.status))
                self.send_response(response.status)
                for key, value in response.getheaders():
                    if key.lower() not in ('connection', 'transfer-encoding', 'content-length'):
                        self.send_header(key, value)
                self.send_header('Content-Length', str(len(content)))
                self.end_headers()
                self.wfile.write(content)
            finally:
                conn.close()
            return
        if self.command != 'GET' or path.startswith('/market'):
            self.send_error(404)
            return
        target = (DIST / path.lstrip('/')).resolve()
        if not target.is_relative_to(DIST):
            self.send_error(404)
            return
        if not target.is_file():
            if path not in ('/', '/login', '/calendar'):
                self.send_error(404)
                return
            target = DIST / 'index.html'
        self.send_response(200)
        self.send_header('Content-Type', mimetypes.guess_type(target)[0] or 'application/octet-stream')
        self.end_headers()
        self.wfile.write(target.read_bytes())


with ThreadingHTTPServer(('127.0.0.1', 0), LocalIngress) as ingress:
    server = threading.Thread(target=ingress.serve_forever, daemon=True)
    server.start()
    origin = f'http://127.0.0.1:{ingress.server_port}'
    try:
        for path, code in [('/market/quotes', 404), ('/api/ledger-accounts', 401)]:
            try:
                with urllib.request.urlopen(origin + path, timeout=5) as response:
                    assert response.status == code, (path, response.status)
            except urllib.error.HTTPError as error:
                assert error.code == code, (path, error.code)
        with sync_playwright() as pw:
            browser = pw.chromium.launch(channel='chrome', headless=True)
            context = browser.new_context(service_workers='block', viewport={'width': 1280, 'height': 850})
            errors, blocked = [], []

            def route(request):
                address = urlsplit(request.request.url)
                if f'{address.scheme}://{address.netloc}' != origin:
                    blocked.append(address.netloc)
                    request.abort()
                else:
                    request.continue_()

            context.route('**/*', route)
            page = context.new_page()
            page.on('pageerror', lambda error: errors.append(str(error)))
            page.goto(origin + '/login')
            page.get_by_label('Email').fill(os.environ['E6_FIXTURE_EMAIL'])
            page.get_by_label('Пароль').fill(os.environ['E6_FIXTURE_PASSWORD'])
            with page.expect_response(lambda response: response.url == origin + '/api/auth/login') as login:
                page.get_by_role('button', name='Войти').click()
            assert login.value.status == 204, ('fixture login', login.value.status)
            panel = page.get_by_role('region', name='Аналитика журнала')
            selector = panel.get_by_label('Журнал счёта:')
            expect(selector).to_be_visible(timeout=12_000)
            selector.select_option(CLOSED)
            expect(panel.locator('[data-e6=realized]')).to_have_text('7 RUB')
            expect(panel.locator('[data-e6=holds]')).to_have_text('Открытых позиций нет.')
            expect(panel.locator('[data-e6=xirr]')).to_contain_text('%')
            expect(panel.locator('[data-e6=benchmark]')).to_contain_text('MCFTR')
            expect(panel.locator('[data-e6=benchmark]')).to_contain_text('недоступно')
            recheck_btn = panel.locator('[data-e6=recheck-history]')
            expect(recheck_btn).to_be_visible()
            with page.expect_response(lambda response: response.url.endswith('/analytics/recheck') and response.status == 204):
                recheck_btn.click()
            expect(panel.locator('[data-e6=realized]')).to_have_text('7 RUB')
            selector.select_option(PARTIAL)
            expect(panel.locator('[data-e6=xirr]')).to_contain_text('Недоступно')
            expect(panel.locator('[data-e6=xirr]')).not_to_contain_text('0%')
            expect(panel.locator('[data-e6=gap]')).to_be_visible()
            page.goto(origin + '/calendar')
            panel = page.get_by_role('region', name='Аналитика журнала')
            panel.get_by_label('Журнал счёта:').select_option(CLOSED)
            expect(panel.get_by_text('13,000000001 RUB', exact=False)).to_be_visible()
            assert not blocked and not errors, (blocked, errors)
            assert any(path.endswith('/analytics/history') and code == 200 for path, code in API), API
            assert any(path.endswith('/analytics/recheck') and code == 204 for path, code in API), API
            print(f'E6_BROWSER_OK http={len(API)} outside={len(blocked)} page_errors={len(errors)} '
                  'closed_pnl=7 no_open_positions=true xirr_unavailable=true history_gap=true payout=13.000000001 recheck=204')
            browser.close()
    finally:
        ingress.shutdown()
        server.join(timeout=5)
