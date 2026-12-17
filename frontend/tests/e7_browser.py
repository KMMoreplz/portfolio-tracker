"""E7 browser verification: bundled SPA + real portfolio API + isolated Chrome."""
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
MULTI, CASH_ONLY, BROKER_PARTIAL, EVAL_DAY = sys.argv[3:7]
API = []


class LocalIngress(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def do_GET(self):
        self.handle_request()

    def do_POST(self):
        self.handle_request()

    def do_PUT(self):
        self.handle_request()

    def handle_request(self):
        parsed = urlsplit(self.path)
        path = parsed.path
        if parsed.scheme or parsed.netloc or self.headers.get('Host') != f'127.0.0.1:{cast(ThreadingHTTPServer, self.server).server_port}':
            self.send_error(400)
            return
        if path.startswith('/api/'):
            allowed_get = path in ('/api/auth/csrf', '/api/auth/login', '/api/auth/me', '/api/portfolios', '/api/ledger-accounts') or (
                path.startswith('/api/ledger-accounts/') and ('/analytics' in path or '/rebalance' in path)
            )
            if self.command == 'POST' and path != '/api/auth/login':
                self.send_error(405)
                return
            if self.command == 'PUT' and not (path.startswith('/api/ledger-accounts/') and path.endswith('/rebalance/target')):
                self.send_error(405)
                return
            if not allowed_get and self.command == 'GET':
                self.send_error(404)
                return
            conn = http.client.HTTPConnection('127.0.0.1', PORT, timeout=20)
            try:
                headers = {k: v for k, v in self.headers.items() if k.lower() not in ('connection', 'accept-encoding')}
                body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
                conn.request(self.command, self.path, body, headers)
                response = conn.getresponse()
                content = response.read()
                API.append((self.command, path, response.status))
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
            if path not in ('/', '/login', '/rebalance', '/calendar', '/transactions', '/settings'):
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
        try:
            with urllib.request.urlopen(origin + '/api/ledger-accounts', timeout=5):
                raise AssertionError('Anonymous request unexpectedly succeeded')
        except urllib.error.HTTPError as err:
            assert err.code == 401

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
            page.get_by_label('Email').fill(os.environ['E7_FIXTURE_EMAIL'])
            page.get_by_label('Пароль').fill(os.environ['E7_FIXTURE_PASSWORD'])
            with page.expect_response(lambda r: r.url == origin + '/api/auth/login') as login:
                page.get_by_role('button', name='Войти').click()
            assert login.value.status == 204, ('login status', login.value.status)

            # Navigate to /rebalance via visible nav link
            page.get_by_role('link', name='Ребалансировка').first.click()
            expect(page.get_by_role('heading', name='Ребалансировка')).to_be_visible(timeout=12_000)

            selector = page.get_by_label('Текущий счёт')
            selector.select_option(MULTI)
            page.get_by_label('Дата оценки (Москва)').fill(EVAL_DAY)

            expect(page.locator('[data-e7=blocked-reason]')).to_contain_text('Сначала сохраните целевое правило', timeout=10_000)

            # Save target 60/40, threshold 5.00, minAmount 1000.00 (verifies CSRF PUT -> 200)
            page.get_by_label('Акции, %').fill('60')
            page.get_by_label('Облигации, %').fill('40')
            page.get_by_label('Порог отклонения, п.п.').fill('5.00')
            page.get_by_label('Мин. сумма операции, ₽').fill('1000.00')
            with page.expect_response(lambda r: r.request.method == 'PUT' and r.url.endswith('/rebalance/target')) as put_resp:
                page.get_by_role('button', name='Сохранить правило').click()
            assert put_resp.value.status == 200, put_resp.value.status
            expect(page.locator('[data-e7=target-saved]')).to_have_text('Правило сохранено')

            # Reload and re-set date to verify persistence
            page.reload()
            selector = page.get_by_label('Текущий счёт')
            selector.select_option(MULTI)
            page.get_by_label('Дата оценки (Москва)').fill(EVAL_DAY)
            expect(page.get_by_label('Акции, %')).to_have_value('60')
            expect(page.locator('[data-e7=status]')).to_contain_text('Частичное выравнивание без продаж', timeout=10_000)
            expect(page.locator('[data-e7=securities-value]')).to_contain_text('80')
            expect(page.locator('[data-e7=free-cash]')).to_contain_text('10')

            # Select held OFZ chip for lot estimation
            page.get_by_role('button', name='OFZ').click()
            expect(page.locator('[data-e7=lot-estimate]')).to_contain_text('10 лот. (10 шт.)', timeout=10_000)

            # Switch to TRANSFER mode + SBER sell lots + cost warnings
            page.get_by_label('Режим ребалансировки').select_option('TRANSFER')
            page.get_by_role('button', name='SBER').click()
            expect(page.locator('[data-e7=status]')).to_contain_text('Рекомендуется ребалансировка', timeout=10_000)
            expect(page.locator('[data-e7=warnings]')).to_contain_text('комиссии брокера')
            expect(page.locator('[data-e7=lot-estimate]')).to_contain_text('4 лот. (40 шт.)', timeout=10_000)

            # Switch to CASH_ONLY account
            selector.select_option(CASH_ONLY)
            expect(page.locator('[data-e7=blocked-reason]')).to_contain_text('свободные денежные средства', timeout=10_000)
            expect(page.locator('[data-e7=free-cash]')).to_contain_text('50')

            # Switch to BROKER_PARTIAL account
            selector.select_option(BROKER_PARTIAL)
            expect(page.locator('[data-e7=blocked-reason]')).to_contain_text('Текущий состав брокера недоступен', timeout=10_000)

            # Responsive check at 375 px width
            page.set_viewport_size({'width': 375, 'height': 812})
            selector.select_option(MULTI)
            page.get_by_label('Дата оценки (Москва)').fill(EVAL_DAY)
            expect(page.locator('[data-e7=status]')).to_be_visible(timeout=10_000)
            scroll_width = page.evaluate('document.documentElement.scrollWidth')
            client_width = page.evaluate('document.documentElement.clientWidth')
            assert scroll_width <= client_width, f'Mobile overflow: scrollWidth={scroll_width} > clientWidth={client_width}'

            assert not blocked and not errors, (blocked, errors)
            assert any(m == 'PUT' and p.endswith('/rebalance/target') and s == 200 for m, p, s in API), API
            print(f'E7_BROWSER_OK http={len(API)} outside={len(blocked)} page_errors={len(errors)} mobile_w={scroll_width}/{client_width}')
            browser.close()
    finally:
        ingress.shutdown()
        server.join(timeout=5)
