"""E8.4 full browser E2E verification against real nginx, backend services, and stubs."""
import argparse
from datetime import datetime, timedelta, timezone
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from playwright.sync_api import sync_playwright, expect


_NO_PROXY_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def http_json(url, method='GET', body=None, headers=None):
    req_headers = dict(headers or {})
    data = None
    if body is not None:
        data = json.dumps(body).encode('utf-8')
        req_headers.setdefault('Content-Type', 'application/json')
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with _NO_PROXY_OPENER.open(req, timeout=10) as resp:
            raw = resp.read().decode('utf-8')
            return resp.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as err:
        raw = err.read().decode('utf-8', errors='replace')
        return err.code, raw


def wait_until(fn, label, timeout_s=25):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        try:
            val = fn()
            if val:
                return val
        except Exception as exc:
            last = exc
        time.sleep(0.35)
    raise AssertionError(f'Timed out waiting for: {label} (last={last})')


def launch_browser(pw):
    if os.environ.get('E8_BROWSER') == 'firefox':
        return pw.firefox.launch(headless=True)
    args = ['--no-proxy-server']
    try:
        return pw.chromium.launch(headless=True, args=args)
    except Exception:
        return pw.chromium.launch(channel='chrome', headless=True, args=args)


def assert_header_during_scroll(page):
    page.evaluate("""() => {
      const main = document.querySelector('.app-main');
      window.e8Scroll = main.scrollHeight > main.clientHeight + 10 ? main : document.scrollingElement;
    }""")
    maximum = page.evaluate('e8Scroll.scrollHeight - e8Scroll.clientHeight')
    assert maximum > 100, f'Expected a long journal page, scroll range: {maximum}'
    results = []
    for position in (0, maximum // 2, maximum):
        page.evaluate('y => { e8Scroll.scrollTop = y }', position)
        page.wait_for_function('y => Math.abs(e8Scroll.scrollTop - y) <= 1', arg=position)
        state = page.evaluate("""() => {
          const header = document.querySelector('.app-header');
          const link = header.querySelector('.nav-link');
          const h = header.getBoundingClientRect(), l = link.getBoundingClientRect();
          return {top: h.top, nav: link.contains(document.elementFromPoint(l.x + l.width / 2, l.y + l.height / 2)),
                  scroll: e8Scroll.scrollTop};
        }""")
        assert abs(state['top']) <= 1 and state['nav'], state
        results.append(state)
    page.evaluate('e8Scroll.scrollTop = 0')
    print(f'E8_HEADER viewport={page.viewport_size} browser={os.environ.get("E8_BROWSER", "chromium")} {results}', flush=True)


def run_e2e(origin, stub_url, bot_url, owner1_email, owner1_pass, broker_id):
    with sync_playwright() as pw:
        browser = launch_browser(pw)
        try:
            context = browser.new_context(service_workers='block', viewport={'width': 1280, 'height': 850})
            page_errors, outside_requests = [], []

            def guard_route(route):
                parsed = urllib.parse.urlsplit(route.request.url)
                if f'{parsed.scheme}://{parsed.netloc}' != origin:
                    outside_requests.append(route.request.url)
                    route.abort()
                else:
                    route.continue_()

            context.route('**/*', guard_route)
            page = context.new_page()
            page.on('pageerror', lambda err: page_errors.append(str(err)))

            # 1. Login as Owner 1
            page.goto(origin + '/login')
            page.get_by_label('Email').fill(owner1_email)
            page.get_by_label('Пароль').fill(owner1_pass)
            with page.expect_response(lambda r: r.url == origin + '/api/auth/login') as login_resp:
                page.get_by_role('button', name='Войти').click()
            assert login_resp.value.status == 204, ('login failed', login_resp.value.status)

            expect(page.get_by_role('heading', name='Главная')).to_be_visible(timeout=10_000)

            # 2. Create manual account & operations -> Rebalance -> Dashboard Analytics
            page.get_by_role('link', name='Счета и журнал', exact=True).click()
            expect(page.get_by_role('heading', name='Счета и журнал операций')).to_be_visible(timeout=10_000)

            recent_weekday = (datetime.now(timezone(timedelta(hours=3))).date() - timedelta(days=1))
            while recent_weekday.weekday() >= 5:
                recent_weekday -= timedelta(days=1)
            eval_day_iso = recent_weekday.isoformat()

            with page.expect_response(lambda r: r.request.method == 'POST' and r.url == origin + '/api/ledger-accounts') as create_acc:
                page.get_by_role('button', name='Создать ручной счёт').click()
            assert create_acc.value.status == 201
            manual_id = create_acc.value.json()['accountId']
            expect(page).to_have_url(f'{origin}/accounts/{manual_id}', timeout=10_000)

            # Record DEPOSIT 50000 RUB on 2026-02-01
            op_form = page.get_by_label('Добавить ручную операцию')
            op_form.get_by_label('Тип операции').select_option('DEPOSIT')
            op_form.get_by_label('Дата операции').fill('2026-02-01')
            op_form.get_by_label('Валюта операции').fill('RUB')
            op_form.get_by_label('Сумма').fill('50000')
            op_form.get_by_role('button', name='Записать операцию').click()
            expect(page.locator('[role=status]')).to_contain_text('записана в ручной журнал', timeout=10_000)

            # Record BUY 10 E8SBER @ 300 on 2026-02-03
            op_form.get_by_label('Тип операции').select_option('BUY')
            op_form.get_by_label('Дата операции').fill('2026-02-03')
            op_form.get_by_label('Тикер').fill('E8SBER')
            op_form.get_by_label('Название бумаги').fill('Сбер E8')
            op_form.get_by_label('Количество').fill('10')
            op_form.get_by_label('Цена').fill('300')
            op_form.get_by_label('Комиссия').fill('30')
            op_form.get_by_role('button', name='Записать операцию').click()
            expect(page.get_by_label('Позиции счёта')).to_contain_text('E8SBER', timeout=10_000)

            # Record DIVIDEND 250 RUB on 2026-02-05
            op_form.get_by_label('Тип операции').select_option('DIVIDEND')
            op_form.get_by_label('Дата операции').fill('2026-02-05')
            op_form.get_by_label('Тикер').fill('E8SBER')
            op_form.get_by_label('Сумма').fill('250')
            op_form.get_by_role('button', name='Записать операцию').click()
            operations = page.get_by_label('Операции счёта')
            expect(operations.get_by_role('row').filter(has_text='Дивиденд')).to_contain_text('Сбер E8', timeout=10_000)
            rejected = page.evaluate("""async id => {
                const c = await (await fetch('/api/auth/csrf')).json();
                return (await fetch(`/api/ledger-accounts/${id}/operations`, {
                    method: 'POST', headers: {'Content-Type': 'application/json', [c.headerName]: c.token},
                    body: JSON.stringify({kind:'SELL', ticker:'E8SBER', currency:'RUB', quantity:'20', unitPrice:'300', date:'2026-02-06'})
                })).status;
            }""", manual_id)
            assert rejected == 400, rejected
            page.reload()
            expect(operations.get_by_role('row')).to_have_count(4)  # header + three accepted operations

            assert_header_during_scroll(page)
            page.set_viewport_size({'width': 375, 'height': 812})
            assert_header_during_scroll(page)
            page.set_viewport_size({'width': 1280, 'height': 850})

            # Navigate to Rebalance for manual account
            page.get_by_role('link', name='Ребалансировка', exact=True).first.click()
            expect(page.get_by_role('heading', name='Ребалансировка')).to_be_visible(timeout=10_000)
            page.get_by_label('Текущий счёт').select_option(manual_id)
            page.get_by_label('Дата оценки (Москва)').fill(eval_day_iso)
            page.get_by_label('Акции, %').fill('60')
            page.get_by_label('Облигации, %').fill('40')
            page.get_by_role('button', name='Сохранить правило').click()
            expect(page.locator('[data-e7=target-saved]')).to_be_visible(timeout=10_000)

            # Open the explicit manual account on the dashboard.
            page.goto(f'{origin}/?accountId={manual_id}')
            expect(page.get_by_label('Аналитика журнала')).to_be_visible(timeout=10_000)

            # A historical BROKER account without an active source is not selectable.
            page.goto(f'{origin}/accounts/{broker_id}')
            expect(page.get_by_text('Указанный счёт не найден или больше недоступен.', exact=False)).to_be_visible(timeout=10_000)
            expect(page.get_by_label('Текущий счёт')).to_have_value('')
            expect(page.get_by_label('Добавить ручную операцию')).to_have_count(0)

            # Browser direct POST to broker operations fails cleanly (403)
            direct_write_status = page.evaluate("""async (id) => {
                const c = await (await fetch('/api/auth/csrf')).json();
                const r = await fetch(`/api/ledger-accounts/${id}/operations`, {
                    method: 'POST',
                    headers: {'Content-Type': 'application/json', [c.headerName]: c.token},
                    body: JSON.stringify({kind:'DEPOSIT', currency:'RUB', amount:'100', date:'2026-02-05'})
                });
                return r.status;
            }""", broker_id)
            assert direct_write_status == 403, direct_write_status

            # Neither the old conflict nor its ledger positions become current source data.
            expect(page.get_by_label('Конфликты', exact=True)).to_have_count(0)
            expect(page.get_by_role('button', name='Корректировать позицию')).to_have_count(0)
            expect(page.get_by_text('INTERNAL_RAW_BYTES_SECRET', exact=False)).to_have_count(0)
            page.goto(f'{origin}/rebalance?accountId={broker_id}')
            expect(page.get_by_text('Указанный счёт не найден или больше недоступен.', exact=False)).to_be_visible(timeout=10_000)
            result = page.evaluate("async id => (await fetch(`/api/ledger-accounts/${id}/rebalance`)).json()", broker_id)
            assert (result['status'], result['reason'], result['holdings']) == (
                'blocked', 'broker_snapshot_unavailable', []), result

            # 4. External outage check
            http_json(f'{stub_url}/__control/outage', 'POST', {'down': True})
            try:
                page.goto(f'{origin}/security/E8SBER')
                expect(page.get_by_role('heading', name='E8SBER')).to_be_visible(timeout=10_000)
                expect(page.locator('body')).to_contain_text('Ошибка запроса (503)', timeout=10_000)
            finally:
                http_json(f'{stub_url}/__control/outage', 'POST', {'down': False})

            # 5. Telegram link -> /portfolio & /dividends -> bootstrap suppression -> /unlink
            page.goto(origin + '/settings')
            page.get_by_role('button', name='Получить код').click()
            code_box = page.locator('.link-code')
            expect(code_box).to_be_visible(timeout=10_000)
            link_code = code_box.inner_text().strip()

            http_json(f'{stub_url}/__control/telegram/push', 'POST', {'chatId': 777001, 'text': f'/link {link_code}'})
            sent = wait_until(lambda: [m for m in (http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
                                       if m['chatId'] == 777001 and 'Код подтверждения:' in m['text']],
                              'bot challenge message')
            confirm_digits = ''.join(ch for ch in sent[-1]['text'].split('Код подтверждения:')[1].splitlines()[0] if ch.isdigit())
            page.get_by_label('Код подтверждения из ответа бота').fill(confirm_digits)
            page.get_by_role('button', name='Подтвердить привязку').click()
            expect(page.get_by_text('Чат привязан.')).to_be_visible(timeout=10_000)

            before_status = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            http_json(f'{stub_url}/__control/telegram/push', 'POST', {'chatId': 777001, 'text': '/linkstatus'})
            status_msgs = wait_until(lambda: (http_json(f'{stub_url}/__control/telegram/sent')[1] or [])[before_status:],
                                     'bot /linkstatus confirmed reply')
            assert any('Чат привязан' in m['text'] for m in status_msgs), status_msgs

            before_portfolio = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            http_json(f'{stub_url}/__control/telegram/push', 'POST', {'chatId': 777001, 'text': '/portfolio'})
            wait_until(lambda: any('Счета единого журнала' in m['text'] for m in (http_json(f'{stub_url}/__control/telegram/sent')[1] or [])[before_portfolio:]),
                       'bot /portfolio ledger reply')

            before_dividends = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            http_json(f'{stub_url}/__control/telegram/push', 'POST', {'chatId': 777001, 'text': '/dividends'})
            wait_until(lambda: any('Выплаты по счетам журнала' in m['text'] for m in (http_json(f'{stub_url}/__control/telegram/sent')[1] or [])[before_dividends:]),
                       'bot /dividends ledger reply')

            # Historical bootstrap / replay payout events must never spam Telegram
            before_replay = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            for replay_mode in ('bootstrap', 'replay'):
                code, _ = http_json(
                    f'{bot_url}/api/events/payout',
                    method='POST',
                    headers={'X-Service-Key': 'pt-p-event-e8-stand'},
                    body={
                        'schemaVersion': 1,
                        'eventId': str(uuid.uuid4()),
                        'ownerId': 1,
                        'effectId': str(uuid.uuid4()),
                        'kind': 'dividend',
                        'mode': replay_mode,
                    },
                )
                assert code == 202, f'Unexpected webhook code for {replay_mode}: {code}'
            time.sleep(1.0)
            after_replay = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            assert after_replay == before_replay, 'Historical bootstrap/replay sent unexpected Telegram message'

            # Revoke via /unlink and verify subsequent /portfolio says not bound
            before_unlink = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            http_json(f'{stub_url}/__control/telegram/push', 'POST', {'chatId': 777001, 'text': '/unlink'})
            wait_until(lambda: len(http_json(f'{stub_url}/__control/telegram/sent')[1] or []) > before_unlink, 'bot unlink reply')
            before_denied = len(http_json(f'{stub_url}/__control/telegram/sent')[1] or [])
            http_json(f'{stub_url}/__control/telegram/push', 'POST', {'chatId': 777001, 'text': '/portfolio'})
            denied_msgs = wait_until(lambda: (http_json(f'{stub_url}/__control/telegram/sent')[1] or [])[before_denied:], 'bot denied after unlink')
            assert any('не привязан' in m['text'] for m in denied_msgs), denied_msgs

            # 6. Second user isolation
            page.get_by_role('button', name='Выйти').click()
            expect(page).to_have_url(origin + '/login', timeout=10_000)
            page.goto(origin + '/register')
            page.get_by_label('Email').fill('e8-second@fixture.invalid')
            page.get_by_label('Пароль').fill('SecondPass!2026')
            page.get_by_role('button', name='Создать аккаунт').click()
            expect(page.get_by_role('heading', name='Главная')).to_be_visible(timeout=10_000)

            for foreign_id in (manual_id, broker_id):
                page.goto(f'{origin}/accounts/{foreign_id}')
                expect(page.get_by_text('Счетов пока нет.', exact=False)).to_be_visible(timeout=10_000)
                status_check = page.evaluate("""async (id) => {
                    const a = await fetch(`/api/ledger-accounts/${id}`);
                    const c = await fetch(`/api/ledger-accounts/${id}/conflicts`);
                    const r = await fetch(`/api/ledger-accounts/${id}/rebalance`);
                    return [a.status, c.status, r.status];
                }""", foreign_id)
                assert status_check == [404, 404, 404], status_check

            # 7. Mobile viewport responsive check + Negative Nginx Edge Probes
            page.set_viewport_size({'width': 375, 'height': 812})
            page.goto(origin + '/accounts')
            expect(page.get_by_role('heading', name='Счета и журнал операций')).to_be_visible(timeout=10_000)
            scroll_w = page.evaluate('document.documentElement.scrollWidth')
            client_w = page.evaluate('document.documentElement.clientWidth')
            assert scroll_w <= client_w, f'Mobile overflow: {scroll_w} > {client_w}'

            blocked_paths = [
                ('GET', '/api/telegram/ledger-accounts'),
                ('GET', '/api/telegram/portfolios'),
                ('GET', '/api/ledger-demo'),
                ('GET', '/internal/market/tracked-instruments'),
                ('GET', '/actuator/health'),
                ('GET', '/broker-peer'),
                ('GET', '/credential-deposit'),
                ('GET', '/market/tickers'),
                ('POST', '/market/refresh'),
                ('GET', '/market/instruments/E8SBER'),
                ('GET', '/api/ledger-accounts/not-a-uuid'),
                ('GET', '/api/broker-connections/not-a-uuid/imports'),
            ]
            for method, path in blocked_paths:
                code, _ = http_json(origin + path, method=method)
                assert code == 404, f'Expected 404 from nginx for {method} {path}, got {code}'

            assert not page_errors, f'Page JS errors: {page_errors}'
            assert not outside_requests, f'Unexpected external requests: {outside_requests}'
            print(f'E8_BROWSER_E2E_OK manual={manual_id} broker={broker_id} mobile={scroll_w}/{client_w} probes={len(blocked_paths)}')
        finally:
            browser.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--origin', required=True)
    parser.add_argument('--stub-url', required=True)
    parser.add_argument('--bot-url', required=True)
    parser.add_argument('--owner1-email', required=True)
    parser.add_argument('--owner1-password', required=True)
    parser.add_argument('--broker-account-id', required=True)
    args = parser.parse_args()
    run_e2e(args.origin, args.stub_url, args.bot_url,
            args.owner1_email, args.owner1_password, args.broker_account_id)
