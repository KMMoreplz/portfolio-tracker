"""Exercise the complete browser/broker/Telegram flow on the disposable E8 QA project."""
import argparse
import json
import re
import secrets
import time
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
        for mode, status, message in (
            ('partial', 200, 'Снимок неполный:'),
            ('empty', 200, 'Брокер не вернул открытых позиций.'),
            ('error', 503, 'Не удалось получить текущий состав.'),
        ):
            portfolio_mode(mode)
            with page.expect_response(lambda r: r.url.endswith(snapshot_path) and r.status == status):
                page.get_by_role('button', name='Обновить состав').click()
            expect(page.get_by_text(message, exact=False)).to_be_visible()
            expect(page.get_by_text('Общая стоимость по данным брокера:', exact=False)).to_have_count(0)
            if mode == 'partial':
                expect(holdings.get_by_role('row', name=re.compile('E8UNKNOWN.*Неизвестно'))).to_be_visible()
                expect(holdings.get_by_role('row', name=re.compile('E8FUTURE.*Фьючерс'))).to_be_visible()
                expect(holdings.get_by_text('E8SBER')).to_be_visible()
        portfolio_mode('default')
        with page.expect_response(lambda r: r.url.endswith('/portfolio') and r.status == 200):
            page.get_by_role('button', name='Обновить состав').click()
        expect(holdings).to_be_visible()
        portfolio_mode('slow')
        with page.expect_request(lambda r: r.url.endswith(snapshot_path)):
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
        assert (fund['status'], fund['reason'], fund['equityValueRub'], fund['bondValueRub'],
                fund['fundsValueRub'], fund['freeCashRub'], fund['totalAccountValueRub']) == (
                    'blocked', 'unknown_asset_class', 6000, 1265, 30, 29.5, 7325), fund
        assert not fund['classes'] and not fund['recommendations'], fund
        assert any(h['ticker'] == 'E8FUND' and h['assetClass'] == 'UNKNOWN' for h in fund['holdings']), fund
        page.goto(web + '/rebalance?accountId=' + account_id)
        expect(page.get_by_text('Источники не сообщают состав активов фондов', exact=False)).to_be_visible()
        expect(page.get_by_text('Фонды:', exact=False)).to_be_visible()
        expect(page.get_by_role('row').filter(has_text='E8FUND')).to_contain_text('Неизвестный класс')
        assert ledger_count() == 0
        print('E8_REBALANCE_OK via nginx: 0/100, 60/40, 75/25, contribution 0/10000, transfer -6000/+6000, funds=30, failure closed', flush=True)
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
        settings.goto(web + '/settings')
        settings.get_by_role('button', name='Отозвать доступ').click()
        expect(settings.get_by_text('Доступ отозван. Журнал сохранён.')).to_be_visible()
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
