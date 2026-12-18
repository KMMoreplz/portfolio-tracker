"""Exercise the complete browser/broker/Telegram flow on the disposable E8 QA project."""
import argparse
import json
import re
import secrets
import subprocess
import time
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from run import command, compose, wait_for_web

TOKEN = 'synthetic-e8-demo-token'


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('artifacts', type=Path)
    p.add_argument('--chrome', required=True)
    args = p.parse_args()
    out = args.artifacts.resolve()
    state = json.loads((out / 'state.json').read_text(encoding='utf-8'))
    if not state['project'].startswith('portfolio-e8-qa'):
        p.error('Only use a separate QA project (portfolio-e8-qa...)')
    cli, env = compose(out, state)
    web = f"https://127.0.0.1:{state['web']}"
    deposit = f"https://127.0.0.1:{state['deposit']}/credential-deposit"
    chat_id = secrets.randbelow(900_000) + 100_000

    def fixture(method, path, body=None):
        js = ("const [method,path,data]=process.argv.slice(1); "
              "fetch('http://127.0.0.1:8083'+path,{method,headers:{'Content-Type':'application/json'},"
              "body:method==='GET'?undefined:data}).then(async res=>{"
              "if(!res.ok) throw Error(res.status); console.log(JSON.stringify(await res.json()))})")
        return json.loads(command(*cli, 'exec', '-T', 'fixtures', 'node', '-e', js, method,
                                  path, json.dumps(body), env=env, capture=True, timeout=15))

    def chat(text, expected, target=None):
        target = chat_id if target is None else target
        before = len(fixture('GET', '/__control/sent'))
        fixture('POST', '/__control/push', {'chatId': target, 'text': text})
        until = time.monotonic() + 15
        while time.monotonic() < until:
            for m in fixture('GET', '/__control/sent')[before:]:
                if m['chatId'] == target and expected in m['text']:
                    return m['text']
            time.sleep(0.5)
        raise AssertionError(f'No fixture bot reply, expected: {expected}')

    def portfolio_mode(mode):
        command(*cli, 'exec', '-T', 'broker-fixture', 'node', '-e',
                "require('node:fs').writeFileSync('/tmp/e8-portfolio-mode', process.argv[1])",
                mode, env=env, capture=True, timeout=15)

    def seed_mcftr():
        """Real MCFTR closes (MOEX ISS, captured via the NUC root CA) into the disposable QA database.

        The E8 stand has no external DNS; market-data-service still reads PostgreSQL through its
        regular repository, so the analytics read path is the production one.
        """
        closes = json.loads(Path(__file__).with_name('mcftr-closes.json').read_text(encoding='utf-8'))
        assert (closes['series'], closes['board'], closes['currency']) == ('MCFTR', 'RTSI', 'RUB')
        rows = ','.join(f"('{day}',{value},'RTSI','RUB')" for day, value in closes['closes'])
        sql = ('BEGIN; DELETE FROM market_data.mcftr_daily_close; '
               'DELETE FROM market_data.mcftr_history_coverage; '
               'INSERT INTO market_data.mcftr_daily_close(trade_date,close_points,board_id,currency_id) '
               f'VALUES {rows}; '
               "INSERT INTO market_data.mcftr_history_coverage(covered_from,covered_through) "
               "VALUES ('2025-12-01','2026-12-17'); COMMIT;")
        command(*cli, 'exec', '-T', 'postgres', 'psql', '-U', 'bootstrap_admin', '-d', 'portfolio_dev',
                '-v', 'ON_ERROR_STOP=1', '-c', sql, env=env, capture=True, timeout=60)

    portfolio_mode('default')
    suffix = secrets.token_hex(5)
    email = f'e8-{suffix}@fixture.invalid'
    password = secrets.token_urlsafe(24)
    outside, errors, deposits, submissions, old_portfolio_requests = [], [], [], [], []
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=args.chrome, args=[
            '--disable-background-networking', '--no-proxy-server',
            '--ignore-certificate-errors-spki-list=' + state['spki']])
        context = browser.new_context(service_workers='block')

        def restrict(route):
            req = route.request
            url = urlsplit(req.url)
            if url.path.startswith('/api/portfolios'):
                old_portfolio_requests.append(url.path)
            if req.method == 'POST' and req.url in (web + '/api/broker-connections/drafts', deposit):
                submissions.append(req.url)
            if f'{url.scheme}://{url.netloc}' == web and TOKEN not in (req.post_data or '') + req.url:
                route.continue_()
            elif req.url == deposit and req.method in ('POST', 'OPTIONS'):
                route.continue_()
            else:
                outside.append((req.method, url.hostname))
                route.abort()

        context.route('**/*', restrict)
        page = context.new_page()
        page.set_default_timeout(15_000)
        page.on('pageerror', lambda _: errors.append('page exception'))

        def observe(response):
            req = response.request
            if req.url == deposit and req.method == 'POST':
                deposits.append((response.status, req.post_data == TOKEN, 'cookie' not in req.all_headers()))


        page.on('response', observe)
        page.goto(web + '/register')
        page.get_by_label('Email').fill(email)
        page.get_by_label('Пароль').fill(password)
        page.get_by_role('button', name='Создать аккаунт').click()
        page.wait_for_url(web + '/')
        page.goto(web + '/settings')
        expect(page.get_by_role('heading', name='Счета Т-Инвестиций')).to_be_visible()
        expect(page.get_by_text('Демо: доступна только песочница.')).to_be_visible()
        assert page.get_by_label('Среда').locator('option[value="PRODUCTION"]').count() == 0
        expect(page.get_by_role('link', name='@e8_demo_fixture_bot', exact=True)).to_have_count(0)
        expect(page.get_by_role('link', name='Рабочий бот @portfolioTrackerProjbot')).to_have_attribute(
            'href', 'https://t.me/portfolioTrackerProjbot')
        expect(page.locator('a[href*="/credential-deposit"]')).to_have_count(0)
        secret_input = page.get_by_label('Токен только для чтения')
        secret_input.fill('another-synthetic-token')
        page.get_by_role('button', name='Передать токен').click()
        expect(page.get_by_text('На демостенде можно использовать только тестовый токен. Ничего не отправлено.')).to_be_visible()
        assert not submissions, 'Wrong demo token left the form'
        secret_input.fill(TOKEN)
        page.get_by_role('button', name='Передать токен').click()
        field = page.get_by_label('Счёт у брокера')
        expect(field).to_be_visible()
        field.select_option('e8-demo-sandbox-account')
        with page.expect_response(lambda r: r.url.endswith('/choose') and r.request.method == 'POST') as first:
            page.get_by_role('button', name='Подтвердить счёт').click()
        assert first.value.json()['state'] == 'ACTIVE'
        expect(page.get_by_text('Счёт подключён. Историю можно загрузить отдельно.')).to_be_visible()
        account_link = page.get_by_role('link', name='Текущий состав на главной')
        account_path = account_link.get_attribute('href')
        account_id = parse_qs(urlsplit(account_path).query)['broker'][0]
        manual_id = page.evaluate('''async () => {
            const csrf = await (await fetch('/api/auth/csrf')).json();
            const response = await fetch('/api/ledger-accounts', {method: 'POST',
                headers: {'Content-Type': 'application/json', [csrf.headerName]: csrf.token},
                body: JSON.stringify({mode:'MANUAL'})});
            if (!response.ok) throw Error(`manual fixture: ${response.status}`);
            return (await response.json()).accountId;
        }''')
        snapshot_path = f'/api/broker-connections/{account_id}/portfolio'
        history_path = f'/api/broker-connections/{account_id}/history'
        share_path = f'/api/broker-connections/{account_id}/telegram'
        overview_path = f'/api/ledger-accounts/{account_id}'
        rebalance_path = overview_path + '/rebalance'
        analytics_path = f'/api/broker-connections/{account_id}/analytics'
        read_json = 'async p => { const r = await fetch(p); if (!r.ok) throw Error(r.status); return r.json(); }'
        def mutate(tab, path, body, method='POST'):
            return tab.evaluate('''async ([path, body, method]) => {
                const csrf = await (await fetch('/api/auth/csrf')).json();
                return (await fetch(path,{method,headers:{'Content-Type':'application/json',[csrf.headerName]:csrf.token},
                    body:JSON.stringify(body)})).status;
            }''', [path, body, method])

        buy = {'kind':'BUY','ticker':'SBER','instrumentName':'Сбер — демо','currency':'RUB',
               'quantity':'2','unitPrice':'300','date':'2026-01-02'}
        deposit_rub = {'kind':'DEPOSIT','currency':'RUB','amount':'1000','date':'2026-01-02'}
        assert mutate(page, f'/api/ledger-accounts/{manual_id}/operations', deposit_rub) == 201
        assert mutate(page, f'/api/ledger-accounts/{manual_id}/operations', buy) == 201
        assert mutate(page, overview_path + '/operations', buy) == 403
        def ledger_count():
            return page.evaluate('async path => (await (await fetch(path)).json()).operationsCount', overview_path)

        account_link.click()
        expect(page.get_by_role('heading', name='Главная')).to_be_visible()
        with page.expect_response(lambda r: r.url.endswith('/ledger-accounts') and r.request.method == 'GET'):
            page.evaluate("window.dispatchEvent(new Event('focus'))")
        holdings = page.get_by_role('table', name='Позиции по данным Т-Инвестиций')
        expect(holdings.get_by_role('row', name=re.compile(r'E8SBER.*300\.000000001.*6000\.00000002'))).to_be_visible()
        expect(holdings.get_by_role('row', name=re.compile(r'E8OFZ.*1\.25.*1000.*12\.34.*1265\.425'))).to_be_visible()
        expect(holdings.get_by_role('row', name=re.compile('E8FUND.*30 ₽'))).to_be_visible()
        expect(page.get_by_text(re.compile(r'Рублёвый денежный остаток: 29\.5 ₽'))).to_be_visible()
        expect(page.get_by_text('Общая стоимость по данным брокера:', exact=False)).to_be_visible()
        assert ledger_count() == 0
        # Главная берёт состав и аналитику из одного ответа аналитики: отдельного /portfolio больше нет.
        for mode, message in (
            ('partial', 'Снимок неполный:'),
            ('empty', 'Брокер не вернул открытых позиций.'),
            ('error', 'Не удалось получить текущий состав.'),
        ):
            portfolio_mode(mode)
            with page.expect_response(lambda r: r.url.split('?')[0].endswith(analytics_path) and r.status == 200):
                page.get_by_role('button', name='Обновить состав').click()
            expect(page.get_by_text(message, exact=False)).to_be_visible()
            expect(page.get_by_text('Общая стоимость по данным брокера:', exact=False)).to_have_count(0)
            if mode == 'partial':
                expect(holdings.get_by_role('row', name=re.compile('E8UNKNOWN.*Неизвестно'))).to_be_visible()
                expect(holdings.get_by_role('row', name=re.compile('E8FUTURE.*Фьючерс'))).to_be_visible()
                expect(holdings.get_by_text('E8SBER')).to_be_visible()
        portfolio_mode('default')
        with page.expect_response(lambda r: r.url.split('?')[0].endswith(analytics_path) and r.status == 200):
            page.get_by_role('button', name='Обновить состав').click()
        expect(holdings).to_be_visible()
        portfolio_mode('slow')
        with page.expect_request(lambda r: r.url.split('?')[0].endswith(analytics_path)):
            page.get_by_role('button', name='Обновить состав').click()
        page.get_by_label('Текущий счёт').select_option(manual_id)
        expect(page.get_by_label('Аналитика журнала')).to_be_visible()
        expect(holdings).to_have_count(0)
        portfolio_mode('default')
        page.get_by_label('Текущий счёт').select_option(account_id)
        expect(holdings.get_by_text('E8SBER')).to_be_visible()
        assert page.evaluate('async path => (await fetch(path)).status',
                             '/api/telegram/ledger-accounts/' + account_id + '/broker-portfolio') == 404
        foreign = browser.new_context(service_workers='block')
        foreign.route('**/*', restrict)
        stranger = foreign.new_page()
        stranger.goto(web + '/register')
        stranger.get_by_label('Email').fill(f'e8-other-{suffix}@fixture.invalid')
        stranger.get_by_label('Пароль').fill(secrets.token_urlsafe(24))
        stranger.get_by_role('button', name='Создать аккаунт').click()
        stranger.wait_for_url(web + '/')
        assert stranger.evaluate('async path => (await fetch(path)).status', snapshot_path) == 404
        assert stranger.evaluate('async path => (await fetch(path)).status', history_path) == 404
        assert stranger.evaluate('async path => (await fetch(path)).status', share_path) == 404
        assert stranger.evaluate('async path => (await fetch(path)).status', analytics_path + '?period=ALL') == 404
        foreign.close()
        print('DOCKER_BROKER_SNAPSHOT_OK money, partial, empty, source-unavailable, switch, other owner; effects=0', flush=True)
        assert mutate(page, rebalance_path + '/target', {
            'equityPercent': 60, 'bondPercent': 40, 'deviationThresholdPp': 5, 'minAmountRub': 1000,
        }, method='PUT') == 200
        position_table = page.get_by_label('Позиции на дату оценки').get_by_role('table')
        def class_row(name):
            return page.get_by_label('Классы и рекомендации').get_by_role('row').filter(
                has=page.get_by_role('cell', name=name, exact=True))

        for mode, value, equity, bonds, shares, status, reason in (
            ('bonds-only', '20000', 0, 20000, [0, 100], 'partial_alignment', None),
            ('bonds-only-no-totals', '20000', 0, 20000, [0, 100], 'partial_alignment', None),
            ('bonds-balanced', '20000', 30000, 20000, [60, 40], 'within_threshold', 'within_threshold'),
            ('bonds-underweight', '10000', 30000, 10000, [75, 25], 'action_required', None),
            ('bonds-two', '2998.38', 30000, 10960, [73.24, 26.76], 'action_required', None),
            ('bonds-missing-price', None, 0, None, [], 'blocked', 'broker_valuation_unavailable'),
            ('bonds-missing-nkd', None, 0, None, [], 'blocked', 'broker_valuation_unavailable'),
            ('bonds-missing-nkd-with-total', None, 0, 20000, [0, 100], 'partial_alignment', None),
            ('bonds-cash-unavailable', '10000', 30000, 10000, [75, 25], 'blocked', 'broker_cash_unavailable'),
        ):
            portfolio_mode(mode)
            snap = page.evaluate(read_json, snapshot_path)
            calc = page.evaluate(read_json, rebalance_path)
            assert all(p['instrumentType'] != 'etf' for p in snap['positions']), snap
            row = next(p for p in snap['positions'] if p['instrumentId'] == 'E8FIXTURE002')
            holding = next(h for h in calc['holdings'] if h['sourceInstrumentId'] == 'E8FIXTURE002')
            actual = (row['valueRub'], calc['equityValueRub'], calc['bondValueRub'],
                      [c['currentSharePercent'] for c in calc['classes']], calc['status'], calc['reason'])
            print('BOND_CASE', mode, actual, calc['recommendations'], flush=True)
            assert actual == (value, equity, bonds, shares, status, reason), (mode, actual)
            assert holding['valueRub'] == (float(value) if value is not None else None), holding
            assert row['instrumentName'] == holding['instrumentName'] == 'ОФЗ E8 выпуск 1'
            if mode == 'bonds-only-no-totals':
                assert snap['sharesRub'] is None and snap['bondsRub'] is None and snap['cashRub'] == '10000'
            if mode == 'bonds-two':
                assert calc['securitiesValueRub'] == 40960  # confirmed total, not the sum of confirmed total and rows
                assert [(h['instrumentName'], h['valueRub']) for h in calc['holdings'][1:]] == [
                    ('ОФЗ E8 выпуск 1', 2998.38), ('ОФЗ E8 выпуск 2', 7960.96)]
            if mode == 'bonds-cash-unavailable':
                assert calc['freeCashRub'] is None and calc['effectiveBudgetRub'] is None and not calc['recommendations']
                assert page.evaluate(read_json, rebalance_path + '?mode=TRANSFER')['status'] == 'action_required'
                assert page.evaluate(read_json, rebalance_path + '?budgetRub=10000')['status'] == 'action_required'
            elif equity == 0 and value is not None:
                assert [(r['action'], r['amountRub']) for r in calc['recommendations']] == [('BUY', 10000), ('HOLD', 0)]

        for mode in ('first', 'last', 'first-totals', 'last-totals', 'unknown', 'foreign'):
            portfolio_mode('bonds-currency-' + mode)
            snap = page.evaluate(read_json, snapshot_path)
            calc = page.evaluate(read_json, rebalance_path + '?mode=CONTRIBUTION&budgetRub=10000')
            blocked = mode in ('unknown', 'foreign')
            count = 1 if blocked else 20
            assert snap['cashRub'] == '10000' and snap['currencyUnconfirmed'] == blocked, (mode, snap)
            assert len(calc['holdings']) == count and all(h['valueRub'] == 20000 for h in calc['holdings']), (mode, calc)
            assert calc['bondValueRub'] == count * 20000, (mode, calc)
            assert (calc['status'], calc['reason']) == (
                ('blocked', 'broker_currency_unconfirmed') if blocked else ('partial_alignment', None)), (mode, calc)
            assert [(r['assetClass'], r['action'], r['amountRub']) for r in calc['recommendations']] == (
                [] if blocked else [('EQUITY', 'BUY', 10000), ('BOND', 'HOLD', 0)]), (mode, calc)
            if not blocked:
                assert [c['currentSharePercent'] for c in calc['classes']] == [0, 100]
            print('E8_BOND_CURRENCY', mode, calc['status'], calc['reason'], calc['bondValueRub'], flush=True)
        page.goto(web + '/rebalance?accountId=' + account_id)
        expect(page.get_by_text('Не удалось подтвердить, что все валютные позиции в снимке — рублёвые.', exact=False)).to_be_visible()

        for mode, value, fraction, status_text in (
            ('bonds-only-no-totals', '20000', 100, 'Частичное выравнивание'),
            ('bonds-balanced', '20000', 40, 'Отклонение в пределах порога'),
            ('bonds-underweight', '10000', 25, 'Рекомендуется ребалансировка'),
        ):
            portfolio_mode(mode)
            page.goto(web + '/?accountId=' + account_id)
            bond_row = holdings.get_by_role('row').filter(has_text='ОФЗ E8 выпуск 1')
            expect(bond_row.get_by_role('cell').last).to_have_text(value + ' ₽')
            page.goto(web + '/rebalance?accountId=' + manual_id)
            page.get_by_label('Дата оценки (Москва)').fill('2026-01-02')
            page.get_by_label('Текущий счёт').select_option(account_id)
            expect(page.get_by_label('Дата оценки (Москва)')).to_have_count(0)
            expect(page.locator('[data-e7=status]')).to_contain_text(status_text)
            expect(page.locator('[data-e7=blocked-reason]')).to_have_count(0)
            row = position_table.get_by_role('row').filter(has_text='ОФЗ E8 выпуск 1')
            expect(row.get_by_role('cell').last).to_contain_text(re.compile(rf'{value[:-3]}\s*{value[-3:]}'))
            expect(class_row('Облигации').get_by_role('cell').nth(2)).to_have_text(f'{fraction:.2f}%')

        changed = page.evaluate(read_json, rebalance_path)
        assert [(r['action'], r['amountRub']) for r in changed['recommendations']] == [('HOLD', 0), ('BUY', 10000)]
        assert changed['effectiveBudgetRub'] == 10000 and changed['budgetFromFreeCash']
        expect(class_row('Облигации')).to_contain_text('Купить')
        expect(class_row('Облигации').get_by_role('cell').nth(6)).to_contain_text(re.compile(r'10\s*000'))
        page.get_by_label('Режим ребалансировки').select_option('TRANSFER')
        expect(class_row('Акции')).to_contain_text('Продать')
        expect(class_row('Акции').get_by_role('cell').nth(6)).to_contain_text(re.compile(r'6\s*000'))
        expect(class_row('Облигации').get_by_role('cell').nth(6)).to_contain_text(re.compile(r'6\s*000'))
        transfer = page.evaluate(read_json, rebalance_path + '?mode=TRANSFER')
        assert transfer['effectiveBudgetRub'] == 0, transfer
        assert [(r['action'], r['amountRub']) for r in transfer['recommendations']] == [('SELL', 6000), ('BUY', 6000)]
        page.reload()
        expect(page.get_by_label('Текущий счёт')).to_have_value(account_id)
        expect(position_table.get_by_text('ОФЗ E8 выпуск 1')).to_be_visible()
        portfolio_mode('error')
        denied = page.evaluate(read_json, rebalance_path)
        assert (denied['status'], denied['reason'], denied['holdings']) == ('blocked', 'broker_snapshot_unavailable', []), denied
        portfolio_mode('default')
        fund = page.evaluate(read_json, rebalance_path)
        # Свободный остаток 29.5 ₽ меньше минимальной суммы операции 1000 ₽: явный отказ без действий.
        assert (fund['status'], fund['reason'], fund['equityValueRub'], fund['bondValueRub'],
                fund['fundsValueRub'], fund['shareBaseRub'], fund['securitiesValueRub'],
                fund['freeCashRub'], fund['totalAccountValueRub']) == (
                    'no_action', 'below_min_amount', 6000, 1265, 30, 7265, 7295, 29.5, 7325), fund
        assert [c['currentSharePercent'] for c in fund['classes']] == [82.59, 17.41], fund
        assert [(r['assetClass'], r['action'], r['amountRub']) for r in fund['recommendations']] == [
            ('EQUITY', 'HOLD', 0), ('BOND', 'HOLD', 0)], fund
        assert fund['effectiveBudgetRub'] == 29.5 and fund['budgetFromFreeCash'], fund
        assert any('меньше минимальной суммы операции' in w for w in fund['warnings']), fund
        assert any(h['ticker'] == 'E8FUND' and h['assetClass'] == 'UNKNOWN' for h in fund['holdings']), fund
        transfer_fund = page.evaluate(read_json, rebalance_path + '?mode=TRANSFER')
        assert [(r['assetClass'], r['action'], r['amountRub']) for r in transfer_fund['recommendations']] == [
            ('EQUITY', 'SELL', 1641), ('BOND', 'BUY', 1641)], transfer_fund
        explicit_fund = page.evaluate(read_json, rebalance_path + '?budgetRub=10000')
        assert [(r['assetClass'], r['action'], r['amountRub']) for r in explicit_fund['recommendations']] == [
            ('EQUITY', 'BUY', 4359), ('BOND', 'BUY', 5641)], explicit_fund
        assert any('превышает текущий свободный остаток' in w for w in explicit_fund['warnings']), explicit_fund
        page.goto(web + '/rebalance?accountId=' + account_id)
        expect(page.get_by_text('Ребалансировка учитывает только акции и облигации', exact=False)).to_be_visible()
        expect(page.get_by_text('Исключено из долей:', exact=False)).to_be_visible()
        expect(page.get_by_text('Фонды:', exact=False)).to_be_visible()
        expect(page.get_by_role('row').filter(has_text='E8FUND')).to_contain_text('Неизвестный класс')
        portfolio_mode('partial')
        unsupported = page.evaluate(read_json, rebalance_path)
        assert (unsupported['status'], unsupported['reason']) == ('blocked', 'unknown_asset_class'), unsupported
        assert not unsupported['classes'] and not unsupported['recommendations'], unsupported
        portfolio_mode('default')
        assert ledger_count() == 0
        print('E8_REBALANCE_OK via nginx: 0/100, 60/40, 75/25, contribution 0/10000, transfer -6000/+6000, '
              'funds excluded from shares (82.59/17.41, base 7265), below-min budget refused, unsupported type blocked',
              flush=True)
        page.goto(web + '/settings')
        imports_path = f'/api/broker-connections/{account_id}/imports'
        assert page.evaluate('async path => (await (await fetch(path)).json()).status', imports_path) == 'idle'
        page.get_by_role('button', name='Получить код', exact=True).click()
        code = page.locator('.link-code').inner_text().strip()
        expect(page.get_by_text('Этот демо-код нельзя отправлять в рабочий Telegram.')).to_be_visible()
        expect(page.locator('a[href*="?start="]')).to_have_count(0)
        message = chat('/start ' + code, 'Код подтверждения:')
        confirmation = re.search(r'Код подтверждения:\s*(\d{6})', message)
        assert confirmation, 'Fixture did not get a confirmation code'
        page.get_by_label('Код подтверждения из ответа бота').fill(confirmation[1])
        page.get_by_role('button', name='Подтвердить привязку').click()
        expect(page.get_by_role('status').filter(has_text='Чат привязан. Для отвязки: /unlink в боте.')).to_be_visible()
        chat('/linkstatus', 'Чат привязан. Команды:')
        consent = page.get_by_role('checkbox', name='Показывать состав в Telegram')
        expect(consent).to_be_enabled()
        expect(consent).not_to_be_checked()
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2')
        consent.click()
        expect(consent).to_be_checked()
        portfolio = chat('/portfolio', 'Текущий состав по данным Т-Инвестиций')
        assert all(text in portfolio for text in ('E8SBER — 20', 'E8OFZ — 1.25', 'E8FUND — 3', 'Ручной счёт', '• SBER — 2'))
        portfolio_mode('error')
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2')
        portfolio_mode('default')
        print('DOCKER_BROKER_PORTFOLIO_OK before first import; browser and bot agree', flush=True)
        chat('/dividends', 'Выплаты по счетам журнала')
        print('DOCKER_TELEGRAM_LINK_OK', flush=True)

        page.get_by_label('Начало периода').fill('2026-01-02')
        page.get_by_label('Конец периода').fill('2026-01-03')
        page.get_by_role('button', name='Начать импорт').click()
        success = page.get_by_text('Синхронизация завершена', exact=True).first
        expect(success).to_be_visible(timeout=45_000)
        expect(page.get_by_text('Последняя завершённая синхронизация:', exact=False)).to_be_visible()
        expect(page.get_by_text('Страниц получено: 1', exact=False)).to_be_visible()
        page.goto(web + '/accounts/' + account_id)
        observed = page.get_by_role('table', name='Операции Т-Инвестиций')
        expect(observed.locator('tbody tr')).to_have_count(26)
        expect(page.get_by_role('button', name='Следующая страница')).to_be_disabled()
        assert ledger_count() == 0
        page.goto(web + '/calendar')
        expect(page.get_by_role('heading', name='Календарь выплат')).to_be_visible()
        with page.expect_response(lambda r: '/history?calendar=true&month=2026-01' in r.url):
            page.get_by_label('Месяц').fill('2026-01')
        expect(page.get_by_text('В этом месяце исполненных дивидендов и купонов нет.')).to_be_visible()
        assert page.evaluate('async p => (await (await fetch(p+"?month=2026-01")).json()).payments.length', history_path) == 0
        page.goto(web + '/settings')
        page.get_by_label('Начало периода').fill('2026-01-02')
        page.get_by_label('Конец периода').fill('2026-01-03')
        with page.expect_response(lambda r: r.url.endswith(imports_path) and r.request.method == 'POST') as repeat:
            page.get_by_role('button', name='Начать импорт').click()
        assert repeat.value.ok
        page.wait_for_function('''async (path) => {
            const result = await (await fetch(path)).json();
            return result.status === 'success' && result.observed === 26 && result.applied === 0;
        }''', arg=imports_path, polling=500, timeout=45_000)
        expect(success).to_be_visible(timeout=45_000)
        assert page.evaluate('async p => (await (await fetch(p+"?limit=100")).json()).items.length', history_path) == 26
        assert ledger_count() == 0
        page.reload()
        expect(success).to_be_visible()
        print('DOCKER_BROKER_IMPORT_OK', flush=True)

        command(*cli, 'restart', 'portfolio-service', 'broker-sync-service', 'telegram-bot-service', env=env)
        wait_for_web(state['web'], out / 'frontend/server.pem')
        page.goto(web + '/login')
        page.get_by_label('Email').fill(email)
        page.get_by_label('Пароль').fill(password)
        page.get_by_role('button', name='Войти', exact=True).click()
        page.wait_for_url(web + '/')
        page.goto(web + '/settings')
        expect(success).to_be_visible()
        page.goto(web + account_path)
        expect(holdings.get_by_role('row', name=re.compile('E8SBER.*20'))).to_be_visible()
        assert ledger_count() == 0
        assert 'E8OFZ — 1.25' in chat('/portfolio', 'Текущий состав по данным Т-Инвестиций')
        chat('/linkstatus', 'Чат привязан. Команды:')

        assert submissions == [web + '/api/broker-connections/drafts', deposit]
        assert deposits == [(204, True, True)], 'Expected one direct TLS deposit without a portfolio cookie'
        settings = context.new_page()
        settings.on('response', observe)
        settings.on('pageerror', lambda _: errors.append('page exception'))
        settings.goto(web + '/settings')
        settings.get_by_role('button', name='Отозвать доступ').click()
        expect(settings.get_by_text('Доступ отозван. Журнал сохранён.')).to_be_visible(timeout=30_000)
        expect(page.get_by_text('Указанный счёт не найден или больше недоступен', exact=False)).to_be_visible()
        expect(holdings).to_have_count(0)
        expect(settings.get_by_role('button', name='Начать импорт')).to_have_count(0)
        assert settings.evaluate('async path => (await fetch(path)).status', history_path) == 404
        revoked = settings.evaluate(read_json, rebalance_path)
        assert (revoked['status'], revoked['reason'], revoked['holdings']) == ('blocked', 'broker_snapshot_unavailable', []), revoked
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2')
        assert ledger_count() == 0
        settings.get_by_role('button', name='Переподключить').click()
        settings.get_by_label('Токен только для чтения').fill(TOKEN)
        settings.get_by_role('button', name='Передать токен').click()
        settings.get_by_label('Счёт у брокера').select_option('e8-demo-sandbox-account')
        with settings.expect_response(lambda r: r.url.endswith('/choose') and r.request.method == 'POST') as renewal:
            settings.get_by_role('button', name='Подтвердить счёт').click()
        assert renewal.value.json()['state'] == 'SNAPSHOT_ONLY'
        expect(settings.get_by_text('Т-Инвестиции · подключён', exact=False)).to_be_visible()
        expect(settings.get_by_role('row', name=re.compile('E8SBER.*20'))).to_be_visible()
        expect(settings.get_by_role('button', name='Начать импорт')).to_be_enabled()
        assert settings.evaluate('async path => (await fetch(path)).status', snapshot_path) == 200
        expect(page.get_by_role('heading', name='Текущий состав Т-Инвестиций')).to_be_visible()
        expect(holdings.get_by_role('row', name=re.compile('E8SBER.*20'))).to_be_visible()
        consent = settings.get_by_role('checkbox', name='Показывать состав в Telegram')
        expect(consent).not_to_be_checked()
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2')
        # An already selected SNAPSHOT_ONLY connection works without resending the token.
        settings.reload()
        assert settings.evaluate('async p => (await (await fetch(p+"?limit=100")).json()).items.length', history_path) == 26
        portfolio_mode('history-next')
        settings.get_by_label('Начало периода').fill('2026-01-02')
        settings.get_by_label('Конец периода').fill('2026-01-03')
        settings.get_by_role('button', name='Начать импорт').click()
        expect(settings.get_by_text('Записей в ответах: 27', exact=False)).to_be_visible(timeout=45_000)
        expect(settings.get_by_text('Синхронизация завершена', exact=True)).to_be_visible(timeout=45_000)
        settings.goto(web + '/accounts/' + account_id)
        expect(settings.get_by_role('table', name='Операции Т-Инвестиций').get_by_text('777 RUB')).to_be_visible()
        settings.goto(web + '/settings')
        assert settings.evaluate('async p => (await (await fetch(p+"?limit=100")).json()).items.length', history_path) == 27
        assert len(deposits) == 2
        expect(consent).to_be_enabled()
        consent.click()
        expect(consent).to_be_checked()
        assert 'E8OFZ — 1.25' in chat('/portfolio', 'Текущий состав по данным Т-Инвестиций')
        consent.click()
        expect(consent).not_to_be_checked()
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2')
        print('F2A1_EXISTING_SELECTION_OK retained=26 new=777 RUB count=27 same-chat permission on/off', flush=True)

        # Delay the original browser intent until another tab replaces the Telegram binding.
        rebind = context.new_page()
        rebind.on('pageerror', lambda _: errors.append('page exception'))
        rebind.goto(web + '/settings')
        replacement_chat = chat_id + 1_000_000
        rebind.get_by_role('button', name='Получить код', exact=True).click()
        message = chat('/start ' + rebind.locator('.link-code').inner_text().strip(), 'Код подтверждения:', replacement_chat)
        confirmation = re.search(r'Код подтверждения:\s*(\d{6})', message)
        assert confirmation
        rebind.get_by_label('Код подтверждения из ответа бота').fill(confirmation[1])

        read_sharing = 'async p => (await (await fetch(p)).json())'
        displayed = settings.evaluate(read_sharing, share_path)
        writes = []
        held = []

        def capture_write(route):
            if route.request.method != 'PUT':
                route.fallback()
                return
            writes.append(route.request.post_data_json)
            if len(writes) == 1:
                held.append(route)
            else:
                route.fallback()

        settings.route(web + share_path, capture_write)
        with settings.expect_request(lambda r: r.url.endswith(share_path) and r.method == 'PUT'):
            consent.click()
        assert len(held) == 1 and writes[0]['bindingVersion'] == displayed['bindingVersion']
        rebind.get_by_role('button', name='Подтвердить привязку').click()
        expect(rebind.get_by_role('status').filter(has_text='Чат привязан. Для отвязки: /unlink в боте.')).to_be_visible()
        fresh = rebind.evaluate(read_sharing, share_path)
        assert fresh['selection'] == displayed['selection'] and fresh['bindingVersion'] != displayed['bindingVersion']
        assert fresh['chatLinked'] and not fresh['enabled']
        with settings.expect_response(lambda r: r.url.endswith(share_path) and r.request.method == 'GET') as refreshed:
            with settings.expect_response(lambda r: r.url.endswith(share_path) and r.request.method == 'PUT') as stale:
                held.pop().fallback()
        assert stale.value.status == 409 and refreshed.value.json() == fresh
        expect(settings.get_by_role('alert').filter(has_text='Привязка Telegram изменилась')).to_be_visible()
        expect(consent).to_be_enabled()
        expect(consent).not_to_be_checked()
        assert len(writes) == 1, 'The stale consent must not be replayed automatically'
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2', replacement_chat)
        old_portfolio = chat('/portfolio', 'Связь с аккаунтом устарела')
        assert 'E8OFZ' not in old_portfolio and '• SBER — 2' not in old_portfolio
        chat_id = replacement_chat
        consent.click()
        expect(consent).to_be_checked()
        assert len(writes) == 2 and writes[1]['bindingVersion'] == fresh['bindingVersion']
        assert 'E8OFZ — 1.25' in chat('/portfolio', 'Текущий состав по данным Т-Инвестиций')
        consent.click()
        expect(consent).not_to_be_checked()
        assert 'E8OFZ' not in chat('/portfolio', '• SBER — 2')
        settings.unroute(web + share_path, capture_write)
        rebind.close()
        print('F2A1_CHAT_VERSION_OK delayed PUT=409, fresh GET, no auto replay, old chat denied, new opt-in/opt-out', flush=True)

        command(*cli, 'restart', 'portfolio-service', 'broker-sync-service', env=env)
        wait_for_web(state['web'], out / 'frontend/server.pem')
        settings.goto(web + '/login')
        settings.get_by_label('Email').fill(email)
        settings.get_by_label('Пароль').fill(password)
        settings.get_by_role('button', name='Войти', exact=True).click()
        settings.wait_for_url(web + '/')
        settings.goto(web + '/settings')
        expect(settings.get_by_text('Т-Инвестиции · подключён', exact=False)).to_be_visible()
        assert settings.evaluate('async p => (await (await fetch(p+"?limit=100")).json()).items.length', history_path) == 27
        settings.get_by_role('link', name='Текущий состав на главной').click()
        expect(settings.get_by_role('row', name=re.compile('E8SBER.*20'))).to_be_visible()
        settings.get_by_label('Текущий счёт').select_option(manual_id)
        expect(settings.get_by_role('table', name='Позиции по данным Т-Инвестиций')).to_have_count(0)
        settings.goto(web + '/settings')
        settings.get_by_label('Текущий счёт').select_option(account_id)
        portfolio_mode('payment-journal')
        settings.get_by_label('Начало периода').fill('2026-01-30')
        settings.get_by_label('Конец периода').fill('2026-02-02')
        with settings.expect_response(lambda r: r.url.endswith(imports_path) and r.request.method == 'POST') as payout_import:
            settings.get_by_role('button', name='Начать импорт').click()
        assert payout_import.value.ok
        expect(settings.get_by_text('Записей в ответах: 3', exact=False)).to_be_visible(timeout=45_000)
        expect(settings.get_by_text('Синхронизация завершена', exact=True)).to_be_visible(timeout=45_000)
        portfolio_mode('default')
        settings.goto(web + '/calendar?accountId=' + account_id)
        month = settings.get_by_label('Месяц')
        expect(month).to_have_value('2026-02')
        month.fill('2026-01')
        payments = settings.get_by_role('table', name='Исполненные выплаты')
        expect(payments.locator('tbody tr')).to_have_count(2)
        expect(payments.get_by_text('31.01.2026', exact=True)).to_have_count(2)
        selected_payment_ids = set()
        for amount in (11, 12):
            payout = payments.get_by_role('row').filter(has=settings.get_by_text(f'{amount} RUB', exact=True))
            expect(payout).to_contain_text('Сбер E8')
            link = payout.get_by_role('link', name='В журнал')
            operation_id = parse_qs(urlsplit(link.get_attribute('href')).query)['operationId'][0]
            selected_payment_ids.add(operation_id)
            with settings.expect_response(lambda r: urlsplit(r.url).path == history_path and
                    parse_qs(urlsplit(r.url).query).get('operationId') == [operation_id]) as history:
                link.click()
            rows = history.value.json()['items']
            assert len(rows) == 1 and rows[0]['id'] == operation_id and rows[0]['paymentAmount'] == str(amount), rows
            expect(settings.get_by_label('Текущий счёт')).to_have_value(account_id)
            active = settings.get_by_role('table', name='Операции Т-Инвестиций')
            expect(active.locator('tbody tr')).to_have_count(1)
            expect(active.locator('tbody tr')).to_have_attribute('data-operation-id', operation_id)
            expect(active.get_by_text('Из календаря')).to_be_visible()
            expect(active.get_by_text('Сбер E8')).to_be_visible()
            if amount == 11:
                settings.go_back()
            else:
                settings.get_by_role('link', name='Назад к календарю').click()
            expect(month).to_have_value('2026-01')
        assert len(selected_payment_ids) == 2
        for amount in (14, 15):
            assert mutate(settings, f'/api/ledger-accounts/{manual_id}/operations', {
                'kind': 'DIVIDEND', 'ticker': 'SBER', 'currency': 'RUB', 'amount': str(amount), 'date': '2026-01-31',
            }) == 201
        settings.goto(web + f'/calendar?accountId={manual_id}&month=2026-01')
        expect(payments.locator('tbody tr')).to_have_count(2)
        expect(payments.get_by_text('Сбер — демо')).to_have_count(2)
        payments.get_by_role('row').filter(has=settings.get_by_text('15 RUB', exact=True)).get_by_role('link', name='В журнал').click()
        manual_ops = settings.get_by_role('region', name='Операции счёта')
        expect(manual_ops.locator('tbody tr')).to_have_count(1)
        expect(manual_ops.locator('tbody tr')).to_contain_text('15')
        expect(manual_ops.get_by_text('Из календаря')).to_be_visible()
        settings.get_by_role('link', name='Назад к календарю').click()
        expect(month).to_have_value('2026-01')
        expect(settings.get_by_label('Текущий счёт')).to_have_value(manual_id)
        print('E8_PAYMENT_JOURNAL_OK two same-day E8SBER payments exact by ID; January restored; manual payout exact', flush=True)
        settings.goto(web + '/settings')
        settings.get_by_role('button', name='Отозвать доступ').click()
        expect(settings.get_by_text('Доступ отозван. Журнал сохранён.')).to_be_visible()
        assert settings.evaluate('async path => (await fetch(path)).status', snapshot_path) == 404
        settings.get_by_role('button', name='Переподключить').click()
        settings.get_by_label('Токен только для чтения').fill(TOKEN)
        settings.get_by_role('button', name='Передать токен').click()
        settings.get_by_label('Счёт у брокера').select_option('e8-demo-other-account')
        settings.get_by_role('button', name='Подтвердить счёт').click()
        expect(settings.get_by_role('row', name=re.compile('E8OTHER.*7'))).to_be_visible()
        expect(settings.get_by_text('E8SBER', exact=True)).to_have_count(0)
        assert settings.evaluate('async p => (await (await fetch(p)).json()).items.length', history_path) == 0
        settings.get_by_label('Начало периода').fill('2026-01-02')
        settings.get_by_label('Конец периода').fill('2026-01-03')
        settings.get_by_role('button', name='Начать импорт').click()
        expect(settings.get_by_text('Синхронизация завершена', exact=True)).to_be_visible(timeout=45_000)
        settings.goto(web + '/accounts/' + account_id)
        expect(settings.get_by_role('table', name='Операции Т-Инвестиций').get_by_text('888 RUB')).to_be_visible()
        assert settings.evaluate('async p => (await (await fetch(p)).json()).items.length', history_path) == 1
        for old_payment in selected_payment_ids:
            assert settings.evaluate(read_json, history_path + '?operationId=' + old_payment)['items'] == []
        assert 'E8OTHER' not in chat('/portfolio', '• SBER — 2')
        print('F2A1_OTHER_SOURCE_OK different holdings and isolated history', flush=True)

        # BROKER analytics: saved source history over the real PostgreSQL path, MCFTR closes seeded.
        seed_mcftr()
        portfolio_mode('analytics')
        settings.goto(web + '/settings')
        settings.get_by_label('Начало периода').fill('2026-01-02')
        settings.get_by_label('Конец периода').fill('2026-12-17')
        with settings.expect_response(lambda r: r.url.endswith(imports_path) and r.request.method == 'POST') as analytics_import:
            settings.get_by_role('button', name='Начать импорт').click()
        assert analytics_import.value.ok
        expect(settings.get_by_text('Записей в ответах: 11', exact=False)).to_be_visible(timeout=45_000)
        expect(settings.get_by_text('Синхронизация завершена', exact=True)).to_be_visible(timeout=45_000)
        assert settings.evaluate('async p => (await (await fetch(p)).json()).items.length', history_path + '?limit=100') == 11

        month = settings.evaluate(read_json, analytics_path + '?period=MONTH')
        quarter = settings.evaluate(read_json, analytics_path + '?period=QUARTER')
        year = settings.evaluate(read_json, analytics_path + '?period=YEAR')
        whole = settings.evaluate(read_json, analytics_path + '?period=ALL')
        assert month['status'] == 'available' and month['reasons'] == []
        assert (month['current']['totalRub'], month['current']['securitiesRub'],
                month['current']['freeCashRub']) == ('106538', '68200', '38338')
        assert (month['flows']['depositsRub'], month['flows']['depositsCount'],
                month['flows']['netInvestedRub']) == ('5000', 1, '5000')
        assert (month['result']['profitRub'], month['result']['profitPercent']) == ('1600', '1.57')
        assert month['result']['method'] == 'Modified Dietz · ACT/365F · Europe/Moscow'
        assert [(item['ticker'], item['valueRub'], item['sharePercent']) for item in month['structure']] == [
            ('E8SBER', '28000', '41.06'), ('E8OFZ', '20200', '29.62'), ('E8FUND', '20000', '29.33')]
        assert [(item['assetClass'], item['sharePercent']) for item in month['classes']] == [
            ('EQUITY', '26.28'), ('BOND', '18.96'), ('FUND', '18.77'), ('CASH', '35.99')]
        assert month['xirr']['status'] == 'confirmed'
        assert month['xirr']['annualRate'].startswith('0.395520443')
        assert (month['benchmark']['series'], month['benchmark']['status']) == ('MCFTR', 'available')
        assert (month['benchmark']['from'], month['benchmark']['through']) == ('2026-12-01', '2026-12-17')
        assert len(month['benchmark']['points']) == 17
        assert month['benchmark']['indexAnnualRate'].startswith('-0.384555222')
        assert month['benchmark']['deltaPercentagePoints'].startswith('81.0258934')
        assert month['benchmark']['portfolio']['through'] == '2026-12-17'
        assert (quarter['result']['profitRub'], quarter['xirr']['status']) == ('4000', 'confirmed')
        assert (quarter['benchmark']['status'], quarter['benchmark']['from'],
                quarter['benchmark']['through']) == ('available', '2026-10-01', '2026-12-17')
        assert quarter['benchmark']['deltaPercentagePoints'].startswith('25.0628791')
        assert (year['result']['profitRub'], year['xirr']['reason']) == ('5650', 'root_count_unconfirmed')
        assert year['benchmark']['reason'] == 'benchmark:root_count_unconfirmed'
        assert (whole['flows']['depositsRub'], whole['flows']['depositsCount'],
                whole['flows']['withdrawalsRub'], whole['flows']['withdrawalsCount']) == ('105888', 3, '5000', 1)
        assert (whole['payouts']['dividendsRub'], whole['payouts']['couponsRub'],
                whole['expenses']['taxesRub'], whole['expenses']['commissionsRub']) == ('500', '400', '50', '16')
        assert whole['result']['profitPercent'] == '5.92'
        assert [(item['month'], item['dividendsRub'], item['couponsRub'])
                for item in whole['monthlyPayouts']] == [('2026-04', '500', '0'), ('2026-05', '0', '400')]

        page.goto(web + account_path)
        panel = page.get_by_role('region', name='Аналитика брокерского счёта')
        expect(panel).to_be_visible()
        def dom_text(selector):
            return re.sub(r'\s+', ' ', page.locator(selector).first.inner_text()).strip()
        assert dom_text('[data-b12="period-bounds"]').startswith('2026-12-01 — 2026-12-18')
        assert dom_text('[data-b12="current-total"]') == '106 538 ₽'
        assert dom_text('[data-b12="free-cash"]') == '38 338 ₽'
        assert dom_text('[data-b12="net-invested"]') == '5 000 ₽'
        assert dom_text('[data-b12="profit"]') == '1 600 ₽'
        assert dom_text('[data-b12="xirr"]') == '39,55%'
        assert dom_text('[data-b12="benchmark-rate"]') == '-38,46%'
        assert dom_text('[data-b12="benchmark-delta"]') == '+81,03 п.п.'
        assert page.locator('[data-b12="structure-row"]').count() == 3
        assert page.locator('[data-b12="class-row"]').count() == 4
        assert page.locator('.recharts-responsive-container').count() == 5
        expect(page.locator('[data-b12="structure-chart"] svg').first).to_be_visible(timeout=10_000)
        expect(page.locator('[data-b12="classes-chart"] svg').first).to_be_visible(timeout=10_000)
        expect(page.locator('[data-b12="structure-chart"] .recharts-rectangle')).to_have_count(3, timeout=10_000)
        expect(page.locator('[data-b12="classes-chart"] .recharts-rectangle')).to_have_count(4, timeout=10_000)
        page.locator('[data-b12="structure-chart"] .recharts-rectangle').first.hover()
        tooltip = page.locator('[data-b12="structure-chart"] [role="status"]')
        expect(tooltip).to_contain_text('41,06%', timeout=5_000)
        bar_tooltip = re.sub(r'\s+', ' ', tooltip.inner_text())
        assert '41,06%' in bar_tooltip and '28 000 ₽' in bar_tooltip, bar_tooltip

        period = page.locator('[data-b12="period"]')
        with page.expect_response(lambda r: 'period=QUARTER' in r.url):
            period.select_option('QUARTER')
        assert dom_text('[data-b12="period-bounds"]').startswith('2026-10-01 — 2026-12-18')
        assert dom_text('[data-b12="profit"]') == '4 000 ₽'
        assert dom_text('[data-b12="benchmark-delta"]') == '+25,06 п.п.'
        with page.expect_response(lambda r: 'period=YEAR' in r.url):
            period.select_option('YEAR')
        assert dom_text('[data-b12="xirr"]') == '—'
        panel_text = re.sub(r'\s+', ' ', panel.inner_text())
        assert 'Единственность корня' in panel_text, panel_text
        assert 'root_count_unconfirmed' not in panel_text
        with page.expect_response(lambda r: 'period=ALL' in r.url):
            period.select_option('ALL')
        assert dom_text('[data-b12="net-invested"]') == '100 888 ₽'
        assert dom_text('[data-b12="profit"]') == '5 650 ₽'
        # На «Всё время» выплаты помесячные есть, а сравнение MCFTR недоступно; видимых графиков столько же.
        assert page.locator('.recharts-responsive-container').count() == 5
        page.reload()
        expect(panel).to_be_visible()
        assert page.locator('[data-b12="period"]').input_value() == 'ALL'
        layout = {}
        for width, height in ((1280, 850), (375, 812)):
            page.set_viewport_size({'width': width, 'height': height})
            page.wait_for_timeout(400)
            metrics = page.evaluate('''() => {
                const doc = document.documentElement;
                const main = document.querySelector('.app-main');
                const charts = Array.from(document.querySelectorAll('.recharts-responsive-container')).map(el => {
                    const r = el.getBoundingClientRect();
                    return [Math.round(r.left), Math.round(r.right), Math.round(r.width)];
                });
                const wrappers = Array.from(document.querySelectorAll('.page .table-wrap')).map(el => {
                    const r = el.getBoundingClientRect();
                    return [Math.round(r.left), Math.round(r.right), Math.round(r.width)];
                });
                return { inner: window.innerWidth, doc: doc.scrollWidth, main: main ? main.scrollWidth : 0,
                         client: main ? main.clientWidth : 0, charts, wrappers };
            }''')
            assert metrics['doc'] <= width, metrics
            assert metrics['main'] <= metrics['client'], metrics
            assert len(metrics['charts']) == 5, metrics
            assert all(left >= 0 and right <= width for left, right, _ in metrics['charts']), metrics
            assert all(left >= 0 and right <= width + 1 for left, right, _ in metrics['wrappers']), metrics
            layout[f'{width}x{height}'] = (metrics['doc'], metrics['main'], metrics['client'])
        page.set_viewport_size({'width': 1280, 'height': 850})
        print('F2A2_LAYOUT_OK', json.dumps(layout), flush=True)
        with page.expect_response(lambda r: r.url.endswith('/ledger-accounts') and r.request.method == 'GET'):
            page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(panel).to_be_visible()
        page.get_by_label('Текущий счёт').select_option(manual_id)
        expect(panel).to_have_count(0)
        expect(page.get_by_label('Аналитика журнала')).to_be_visible()
        page.get_by_label('Текущий счёт').select_option(account_id)
        expect(panel).to_be_visible()

        held_analytics = []
        def hold_month(route):
            if 'period=MONTH' in route.request.url and not held_analytics:
                held_analytics.append(route)
            else:
                route.continue_()
        page.route(re.compile(r'.*/api/broker-connections/[^/]+/analytics.*'), hold_month)
        period.select_option('MONTH')
        page.wait_for_timeout(300)
        assert held_analytics, 'месячный запрос аналитики не удержан'
        page.locator('[data-b12="period"]').select_option('QUARTER')
        expect(page.locator('[data-b12="period-bounds"]')).to_contain_text('2026-10-01')
        try:
            held_analytics.pop().continue_()
        except Exception:
            pass
        page.wait_for_timeout(700)
        assert dom_text('[data-b12="period-bounds"]').startswith('2026-10-01')
        assert dom_text('[data-b12="profit"]') == '4 000 ₽'
        page.unroute(re.compile(r'.*/api/broker-connections/[^/]+/analytics.*'), hold_month)

        command(*cli, 'exec', '-T', 'postgres', 'psql', '-U', 'bootstrap_admin', '-d', 'portfolio_dev',
                '-v', 'ON_ERROR_STOP=1', '-c',
                "DELETE FROM market_data.mcftr_daily_close WHERE trade_date = '2026-12-08'",
                env=env, capture=True, timeout=30)
        gap = settings.evaluate(read_json, analytics_path + '?period=MONTH')
        assert gap['result']['profitRub'] == '1600'
        assert (gap['benchmark']['status'], gap['benchmark']['reason']) == ('unavailable', 'missing_expected_close')
        seed_mcftr()
        restored = settings.evaluate(read_json, analytics_path + '?period=MONTH')
        assert restored['benchmark']['status'] == 'available'
        portfolio_mode('analytics')
        settings.goto(web + '/settings')
        settings.get_by_role('button', name='Начать импорт').click()
        expect(settings.get_by_text('Записей в ответах: 11', exact=False)).to_be_visible(timeout=45_000)
        assert settings.evaluate('async p => (await (await fetch(p)).json()).items.length', history_path + '?limit=100') == 11
        repeated = settings.evaluate(read_json, analytics_path + '?period=ALL')
        assert (repeated['current']['totalRub'], repeated['result']['profitRub']) == ('106538', '5650')
        print('F2A2_ANALYTICS_OK months/quarters verified, MCFTR real closes, 5 charts, MANUAL switch, stale MONTH after QUARTER', flush=True)

        settings.goto(web + '/settings')
        # Отзыв доступа уже внутри серверного чтения: рыночный запрос MCFTR удерживается
        # блокировкой таблицы закрытий, пока аналитика ждёт market-data-service.
        def sql_scalar(query):
            return command(*cli, 'exec', '-T', 'postgres', 'psql', '-U', 'bootstrap_admin',
                           '-d', 'portfolio_dev', '-At', '-c', query,
                           env=env, capture=True, timeout=15).strip()

        lock = subprocess.Popen(
            cli + ['exec', '-T', 'postgres', 'psql', '-U', 'bootstrap_admin', '-d', 'portfolio_dev',
                   '-v', 'ON_ERROR_STOP=1'],
            stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
            text=True, encoding='utf-8', env=env)
        stdin = lock.stdin
        assert stdin is not None
        try:
            stdin.write('BEGIN;\nLOCK TABLE market_data.mcftr_daily_close IN ACCESS EXCLUSIVE MODE;\n')
            stdin.flush()
            locked = False
            for _ in range(100):
                if sql_scalar("SELECT count(*) FROM pg_locks WHERE mode='AccessExclusiveLock' "
                              "AND relation='market_data.mcftr_daily_close'::regclass AND granted") == '1':
                    locked = True
                    break
                settings.wait_for_timeout(100)
            assert locked, 'таблица закрытий MCFTR не заблокирована для гонки'
            settings.evaluate('''p => { window.__serverRace = null; window.__serverRaceBody = '';
                fetch(p).then(async r => { window.__serverRace = r.status; window.__serverRaceBody = await r.text() })
                    .catch(() => { window.__serverRace = -1 }) }''', analytics_path + '?period=MONTH')
            waiting = False
            for _ in range(150):
                if sql_scalar("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' "
                              "AND query LIKE '%mcftr_daily_close%'") != '0':
                    waiting = True
                    break
                settings.wait_for_timeout(100)
            assert waiting, 'аналитика не дошла до ожидания рыночного чтения MCFTR'
            settings.get_by_role('button', name='Отозвать доступ').click()
            expect(settings.get_by_text('Доступ отозван. Журнал сохранён.')).to_be_visible()
        finally:
            stdin.write('ROLLBACK;\n\\q\n')
            stdin.flush()
            stdin.close()
            lock.wait(timeout=15)
        for _ in range(100):
            if settings.evaluate('() => window.__serverRace') is not None:
                break
            settings.wait_for_timeout(100)
        assert settings.evaluate('() => window.__serverRace') == 404, settings.evaluate('() => window.__serverRace')
        body_after_revoke = settings.evaluate('() => window.__serverRaceBody')
        assert not any(token in body_after_revoke for token in ('E8SBER', 'E8OFZ', 'E8FUND')), body_after_revoke
        print('F2A2_SERVER_REVOKE_OK revoke during server MCFTR read, HTTP 404, no old positions', flush=True)
        chat('/unlink', 'отвязан')
        chat('/portfolio', 'Чат не привязан')
        assert submissions == [web + '/api/broker-connections/drafts', deposit] * 3
        assert deposits == [(204, True, True)] * 3
        assert ledger_count() == 0
        assert not outside and not errors and not old_portfolio_requests, (outside, errors, old_portfolio_requests)
        assert not page.evaluate('(s) => JSON.stringify([localStorage,sessionStorage,document.body.innerText]).includes(s)', TOKEN)
        context.close()
        browser.close()
        print('F2A1_DOCKER_DEMO_OK deposit=3 browser_outside=0 page_errors=0 restart=ok revoke=ok reconnect=source-only', flush=True)


if __name__ == '__main__':
    main()