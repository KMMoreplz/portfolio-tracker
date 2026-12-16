"""Opt-in Chromium check launched by BrokerLifecycleIntegrationTest, with real APIs."""
import base64

import hashlib
import http.client
import json
import os
import ssl
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.serialization import pkcs12
from playwright.sync_api import expect, sync_playwright


def main(temp, backend, port, deposit):
    root = Path(os.environ['E52_FRONTEND_DIST']).resolve(strict=True)
    front = f'https://127.0.0.1:{port}'
    endpoint = f'https://127.0.0.1:{deposit}/credential-deposit'
    secret = 'synthetic-e52-lifecycle-token'
    key, cert, _ = pkcs12.load_key_and_certificates((temp / 'portfolio.p12').read_bytes(),
                                                    (temp / 'pass').read_bytes().strip())
    assert key is not None and cert is not None
    tls_pem = temp / 'browser-fixture.pem'
    tls_pem.write_bytes(cert.public_bytes(serialization.Encoding.PEM) + key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    deposit_cert = x509.load_der_x509_certificate((temp / 'deposit.cer').read_bytes())
    pins = ','.join(base64.b64encode(hashlib.sha256(c.public_key().public_bytes(serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo)).digest()).decode() for c in (cert, deposit_cert))
    api_requests, bad = [], []

    class Front(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def forward(self):
            target = urlsplit(self.path)
            if target.scheme or target.netloc or target.path.startswith('/market'):
                self.send_error(404)
                return
            if target.path.startswith('/api/'):
                size = int(self.headers.get('Content-Length', '0'))
                if not 0 <= size <= 8192:
                    self.send_error(413)
                    return
                data = self.rfile.read(size)
                assert secret.encode() not in data and secret.encode() not in self.path.encode(), 'Secret reached portfolio'
                headers = {n: v for n, v in self.headers.items()
                           if n.lower() in {'origin', 'content-type', 'cookie', 'x-csrf-token', 'accept'}}
                headers['Forwarded'] = f'proto=https;host="127.0.0.1:{port}"'
                upstream = http.client.HTTPConnection('127.0.0.1', backend, timeout=12)
                try:
                    upstream.request(self.command, self.path, data or None, headers)
                    res = upstream.getresponse()
                    body = res.read()
                    assert secret.encode() not in body, 'Secret was returned by portfolio'
                    api_requests.append((self.command, target.path, res.status))
                    self.send_response(res.status)
                    for n, v in res.getheaders():
                        if n.lower() in {'content-type', 'cache-control', 'set-cookie', 'x-session-user'}:
                            self.send_header(n, v)
                    self.send_header('Content-Length', str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                finally:
                    upstream.close()
                return
            if self.command != 'GET':
                self.send_error(404)
                return
            file = (root / target.path.lstrip('/')).resolve()
            if not file.is_relative_to(root):
                self.send_error(404)
                return
            if target.path in {'/', '/login', '/register', '/settings'}:
                file = root / 'index.html'
            if not file.is_file():
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header('Content-Type', {'.html': 'text/html; charset=utf-8', '.js': 'text/javascript',
                                                 '.css': 'text/css'}.get(file.suffix, 'application/octet-stream'))
            self.send_header('Content-Security-Policy', f"default-src 'self'; connect-src 'self' {endpoint.rsplit('/',1)[0]}; style-src 'self' 'unsafe-inline'")
            self.end_headers()
            self.wfile.write(file.read_bytes())

        do_GET = do_POST = do_DELETE = do_PUT = forward

    with ThreadingHTTPServer(('127.0.0.1', port), Front) as httpd:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(tls_pem)
        httpd.socket = tls.wrap_socket(httpd.socket, server_side=True)
        server = threading.Thread(target=httpd.serve_forever, daemon=True)
        server.start()
        try:
            with sync_playwright() as pw:
                chrome = pw.chromium.launch(executable_path=os.environ['E52_CHROME'], args=[
                    '--disable-background-networking', '--ignore-certificate-errors-spki-list=' + pins])
                context = chrome.new_context(service_workers='block', viewport={'width': 1100, 'height': 850})

                def restrict(route):
                    req = route.request
                    u = urlsplit(req.url)
                    if (u.scheme, u.netloc) == ('https', f'127.0.0.1:{port}'):
                        if secret in (req.post_data or '') or secret in req.url:
                            bad.append('secret on portfolio route')
                            route.abort()
                        else:
                            route.continue_()
                    elif req.url == endpoint and req.method in {'OPTIONS', 'POST'}:
                        route.continue_()
                    else:
                        bad.append('out-of-scope request')
                        route.abort()

                context.route('**/*', restrict)
                page = context.new_page()
                deposits, errors = [], []
                page.on('pageerror', lambda _: errors.append('page exception'))

                def observe(response):
                    req = response.request
                    if req.url == endpoint and req.method == 'POST':
                        headers = req.all_headers()
                        deposits.append((response.status, req.post_data == secret, 'cookie' not in headers))

                page.on('response', observe)
                page.goto(front + '/register')
                page.get_by_label('Email').fill('browser-e52@fixture.invalid')
                page.get_by_label('Пароль').fill('synthetic-browser-only-pass')
                page.get_by_role('button', name='Создать аккаунт').click()
                page.wait_for_url(front + '/', timeout=10000)
                page.goto(front + '/settings')
                page.set_default_timeout(12000)
                expect(page.get_by_role('heading', name='Счета Т-Инвестиций')).to_be_visible(timeout=12000)
                field = page.get_by_label('Токен только для чтения')
                field.fill(secret)
                page.get_by_role('button', name='Передать токен').click()
                expect(field).to_have_value('', timeout=12000)
                choose = page.get_by_label('Счёт у брокера')
                expect(choose).to_be_visible(timeout=12000)
                choose.select_option('fixture-account')
                page.get_by_role('button', name='Подтвердить счёт').click()
                expect(page.get_by_text('Счёт подключён. Историю можно загрузить отдельно.')).to_be_visible(timeout=12000)
                if os.environ.get('E5_BROWSER_IMPORT') == '1':
                    page.get_by_label('Начало периода').fill('2026-01-02')
                    page.get_by_label('Конец периода').fill('2026-01-03')
                    page.get_by_role('button', name='Начать импорт').click()
                    expect(page.get_by_text('Результат частичный', exact=True)).to_be_visible(timeout=25_000)
                    expect(page.get_by_text('Записи за выбранный период загружены из API.', exact=False)).to_be_visible()
                    expect(page.get_by_text('Последняя завершённая синхронизация:', exact=False)).to_be_visible()
                    expect(page.get_by_text('Страниц получено: 1',exact=False)).to_be_visible()
                    page.reload()
                    expect(page.get_by_text('Результат частичный', exact=True)).to_be_visible(timeout=12_000)
                    print('E5_BROWSER_IMPORT_OK real HTTP + loopback broker + Kafka; partial status survives reload')
                page.get_by_role('button', name='Отозвать доступ').click()
                expect(page.get_by_text('Доступ отозван. Журнал сохранён.')).to_be_visible(timeout=12000)
                page.reload()
                expect(page.get_by_text('Доступ отозван', exact=False)).to_be_visible(timeout=12000)
                assert deposits == [(204, True, True)], 'Expected exactly one direct TLS deposit without portfolio cookie'
                assert not bad and not errors, (bad, errors)
                assert not page.evaluate('(s) => JSON.stringify([localStorage,sessionStorage,document.body.innerText]).includes(s)', secret)
                assert any(method == 'DELETE' and status == 204 for method, _, status in api_requests)
                if artifacts := os.environ.get('E52_BROWSER_ARTIFACTS'):
                    page.screenshot(path=str(Path(artifacts) / 'revoked-settings.png'))
                print('E52_BROWSER_OK ' + json.dumps({'directDeposits': len(deposits), 'actualPortfolioResponses': len(api_requests),
                                                     'outside': len(bad), 'pageErrors': len(errors)}), flush=True)
                chrome.close()
        except Exception:
            print('E52_BROWSER_FAIL ' + json.dumps(api_requests), flush=True)
            raise
        finally:
            httpd.shutdown()
            server.join(timeout=3)


if __name__ == '__main__':
    main(Path(sys.argv[1]), *map(int, sys.argv[2:]))
