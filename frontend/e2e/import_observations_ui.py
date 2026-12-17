"""Built-UI regression for broker history, filters, calendar and current-snapshot rebalance."""
from pathlib import Path
from uuid import UUID
from urllib.parse import parse_qs, urlsplit
from playwright.sync_api import expect, sync_playwright
from e8_browser_e2e import launch_browser

DIST = Path(__file__).resolve().parents[1] / 'dist'
ORIGIN = 'http://import-observations.fixture.invalid'
ACCOUNT = 'ca1b6793-497d-423a-bacc-99e9a1cd66b8'
MANUAL = 'ba1b6793-497d-423a-bacc-99e9a1cd66b8'
RUN = 'b282bb70-0c30-45de-b778-71054c057105'
BASE = f'/api/broker-connections/{ACCOUNT}/imports'
VIEW = dict(runId=RUN, status='success', stage='closed', reason=None, fetched=7, staged=7,
            published=7, received=7, observed=604, applied=0, pending=0, rejected=0, retryable=False,
            reconciliation=None, lastSynchronization='2026-12-16T10:00:00Z',
            **{'from': '2026-01-01T00:00:00Z', 'to': '2026-12-17T00:00:00Z'})
TARGET = dict(accountId=ACCOUNT, configured=True, equityPercent=60, bondPercent=40,
              deviationThresholdPp=5, minAmountRub=1000, updatedAt='2026-12-16T10:00:00Z')
EVALUATION = dict(accountId=ACCOUNT, accountMode='BROKER', asOf='2026-12-16', currency='RUB', mode='CONTRIBUTION',
                  status='action_required', reason='action_required', target=TARGET, equityValueRub=60000,
                  bondValueRub=20000, securitiesValueRub=80000, freeCashRub=25000, totalAccountValueRub=105000,
                  effectiveBudgetRub=25000, budgetFromFreeCash=True, actionNeeded=True, withinThreshold=False,
                  partialAlignment=False, requiredExtraBudgetRub=None,
                  classes=[dict(assetClass='EQUITY', valueRub=60000, currentSharePercent=75, targetSharePercent=60,
                                deviationPp=15, projectedValueRub=63000, projectedSharePercent=60),
                           dict(assetClass='BOND', valueRub=20000, currentSharePercent=25, targetSharePercent=40,
                                deviationPp=-15, projectedValueRub=42000, projectedSharePercent=40)],
                  recommendations=[dict(assetClass='EQUITY', action='BUY', amountRub=3000),
                                   dict(assetClass='BOND', action='BUY', amountRub=22000)],
                  holdings=[dict(instrumentId=None, sourceInstrumentId='fixture-share', ticker='SBER', isin=None,
                                 assetClass='EQUITY', quantity=200, tradingCurrency='RUB', valueRub=60000),
                            dict(instrumentId=None, sourceInstrumentId='fixture-bond', ticker='OFZ', isin=None,
                                 assetClass='BOND', quantity=20, tradingCurrency=None, valueRub=None)],
                  instrumentEstimate=None, warnings=[], snapshotAt='2026-12-16T10:00:00Z')


def operation(index):
    canceled = index < 78
    executed = index - 78
    kind = 'OPERATION_TYPE_BUY' if canceled or executed < 0 or executed >= 163 else (
        'OPERATION_TYPE_DIVIDEND' if executed < 42 else 'OPERATION_TYPE_COUPON' if executed < 121 else 'OPERATION_TYPE_DIVIDEND_TAX')
    date = '2026-12-15T20:30:00Z' if kind in ('OPERATION_TYPE_DIVIDEND', 'OPERATION_TYPE_DIVIDEND_TAX') else (
        '2026-12-15T21:30:00Z' if kind == 'OPERATION_TYPE_COUPON' else '2026-01-02T03:04:05Z')
    amount = {'OPERATION_TYPE_DIVIDEND': '10.25', 'OPERATION_TYPE_COUPON': '20.50',
              'OPERATION_TYPE_DIVIDEND_TAX': '-1.33'}.get(kind, '-100')
    ticker = 'DIV' if kind in ('OPERATION_TYPE_DIVIDEND', 'OPERATION_TYPE_DIVIDEND_TAX') else 'BOND' if kind == 'OPERATION_TYPE_COUPON' else 'SHARE'
    return dict(id=str(UUID(int=index + 1)), type=kind, sourceStatus='OPERATION_STATE_CANCELED' if canceled else 'OPERATION_STATE_EXECUTED',
                sourceTime=date, figi=None, ticker=ticker, instrumentName=f'Fixture {ticker}', quantity='1' if kind == 'OPERATION_TYPE_BUY' else None,
                unitPrice='100' if kind == 'OPERATION_TYPE_BUY' else None, priceCurrency='RUB' if kind == 'OPERATION_TYPE_BUY' else None,
                paymentAmount=amount, paymentCurrency='RUB', applied=False)


ITEMS = [operation(index) for index in range(604)]


def main():
    errors, unexpected, offsets = [], [], []
    with sync_playwright() as pw:
        browser = launch_browser(pw)
        context = browser.new_context(service_workers='block')

        def intercept(route):
            target = urlsplit(route.request.url)
            if f'{target.scheme}://{target.netloc}' != ORIGIN or route.request.method != 'GET':
                unexpected.append((route.request.method, target.path)); route.abort(); return
            if target.path.startswith('/api/'):
                path, params = target.path, parse_qs(target.query)
                data = {
                    '/api/auth/csrf': {'headerName': 'X-CSRF-TOKEN', 'token': 'fixture-csrf'},
                    '/api/auth/me': {'id': 42, 'email': 'fixture@example.invalid'},
                    '/api/ledger-accounts': [dict(accountId=ACCOUNT, mode='BROKER'), dict(accountId=MANUAL, mode='MANUAL')],
                    '/api/broker-connections': [dict(accountId=ACCOUNT, state='ACTIVE', environment='PRODUCTION', selection='fixture-selection')],
                    '/api/securities': [], BASE: VIEW,
                    f'/api/ledger-accounts/{ACCOUNT}/rebalance/target': TARGET,
                    f'/api/ledger-accounts/{ACCOUNT}/rebalance': EVALUATION,
                }.get(path)
                if path == f'/api/broker-connections/{ACCOUNT}/history' and not params.get('calendar') and not params.get('month'):
                    offset = int(params.get('offset', ['0'])[0]); offsets.append(offset)
                    assert params['limit'] == ['100']
                    filtered = ITEMS
                    if params.get('operationId'): filtered = [row for row in filtered if row['id'] == params['operationId'][0]]
                    if params.get('type'): filtered = [row for row in filtered if row['type'] == params['type'][0]]
                    if params.get('status'): filtered = [row for row in filtered if row['sourceStatus'] == params['status'][0]]
                    if params.get('instrument'): filtered = [row for row in filtered if params['instrument'][0].lower() in (row['ticker'] + row['instrumentName']).lower()]
                    data = dict(items=filtered[offset:offset + 100], hasMore=offset + 100 < len(filtered), total=604,
                                executed=526, canceled=78, filtered=len(filtered))
                if path == f'/api/broker-connections/{ACCOUNT}/history' and (params.get('calendar') or params.get('month')):
                    payments = [dict(id=row['id'], type=row['type'], ticker=row['ticker'], instrumentName=row['instrumentName'],
                                     day='2026-12-16' if row['type'] == 'OPERATION_TYPE_COUPON' else '2026-12-15',
                                     amount=row['paymentAmount'], currency=row['paymentCurrency'])
                                for row in ITEMS if row['type'] in ('OPERATION_TYPE_DIVIDEND', 'OPERATION_TYPE_COUPON')]
                    taxes = [dict(id=row['id'], type=row['type'], ticker=row['ticker'], instrumentName=row['instrumentName'],
                                  day='2026-12-15', amount=row['paymentAmount'], currency=row['paymentCurrency'])
                             for row in ITEMS if row['type'] == 'OPERATION_TYPE_DIVIDEND_TAX']
                    data = dict(month='2026-12', payments=payments, taxes=taxes,
                                totals=[dict(type='OPERATION_TYPE_DIVIDEND', currency='RUB', amount='430.50'),
                                        dict(type='OPERATION_TYPE_COUPON', currency='RUB', amount='1619.50'),
                                        dict(type='OPERATION_TYPE_DIVIDEND_TAX', currency='RUB', amount='-55.86')],
                                lastSynchronization='2026-12-16T10:00:00Z')
                if data is None:
                    unexpected.append(('GET', path)); route.abort(); return
                route.fulfill(json=data, headers={'X-Session-User': '42'}); return
            rel = target.path.lstrip('/') if target.path.startswith('/assets/') else 'index.html'
            asset = (DIST / rel).resolve()
            if not asset.is_relative_to(DIST) or not asset.is_file():
                unexpected.append(('GET', target.path)); route.abort(); return
            route.fulfill(path=asset)

        context.route('**/*', intercept)
        page = context.new_page()
        page.on('pageerror', lambda error: errors.append(str(error)))
        page.goto(ORIGIN + f'/accounts/{ACCOUNT}')
        expect(page.get_by_text('Синхронизация завершена.', exact=False).first).to_be_visible(timeout=7000)
        expect(page.locator('[data-history-summary]')).to_contain_text('Всего записей: 604')
        expect(page.locator('[data-history-summary]')).to_contain_text('Исполнено: 526')
        expect(page.locator('[data-history-summary]')).to_contain_text('Отменено: 78')
        expect(page.get_by_role('table', name='Операции Т-Инвестиций').locator('tbody tr')).to_have_count(100)
        expect(page.get_by_text('Брокер может предоставить неполную историю', exact=False)).to_have_count(0)
        expect(page.get_by_text('Полнота не доказана', exact=False)).to_have_count(0)
        page.get_by_text('Загрузить или обновить период', exact=True).click()
        page.get_by_label('Начало периода').fill('2026-01-01')
        page.get_by_label('Конец периода').fill('2026-12-16')
        with page.expect_response(lambda r: urlsplit(r.url).path == BASE and r.request.method == 'GET'):
            page.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(page.get_by_label('Начало периода')).to_have_value('2026-01-01')
        expect(page.get_by_label('Конец периода')).to_have_value('2026-12-16')
        for expected_offset in (100, 200, 300, 400, 500, 600):
            page.get_by_role('button', name='Следующая страница').click()
            expect(page.get_by_text(f'Страница {expected_offset // 100 + 1}', exact=True)).to_be_visible()
        expect(page.get_by_role('table', name='Операции Т-Инвестиций').locator('tbody tr')).to_have_count(4)
        page.get_by_role('button', name='Предыдущая страница').click()
        expect(page.get_by_role('table', name='Операции Т-Инвестиций').locator('tbody tr')).to_have_count(100)
        page.locator('.history-filters select').nth(0).select_option('OPERATION_TYPE_DIVIDEND')
        page.get_by_role('button', name='Применить', exact=True).click()
        expect(page.locator('[data-history-summary]')).to_contain_text('По фильтру: 42')
        page.get_by_label('Инструмент', exact=True).fill('DIV')
        page.get_by_role('button', name='Применить', exact=True).click()
        expect(page.locator('[data-history-summary]')).to_contain_text('По фильтру: 42')
        assert 600 in offsets and 500 in offsets, offsets

        page.locator('.account-links').get_by_role('link', name='Календарь').click()
        expect(page.get_by_role('table', name='Исполненные выплаты').locator('tbody tr')).to_have_count(121)
        expect(page.get_by_text('1 619,50 RUB', exact=True)).to_be_visible()
        expect(page.get_by_text('15.12.2026', exact=True).first).to_be_visible()
        expect(page.get_by_text('16.12.2026', exact=True).first).to_be_visible()
        expect(page.get_by_text('Налоги на дивиденды за месяц (42)', exact=True)).to_be_visible()
        page.get_by_text('Налоги на дивиденды за месяц (42)', exact=True).click()
        expect(page.get_by_text('-55,86 RUB', exact=True)).to_be_visible()

        page.locator('input[type="month"]').fill('2026-12')
        dividends = page.get_by_role('table', name='Исполненные выплаты').get_by_role('row').filter(has_text='Дивиденд')
        for index in (78, 79):
            payment = dividends.nth(index - 78)
            with page.expect_response(lambda r: parse_qs(urlsplit(r.url).query).get('operationId') == [ITEMS[index]['id']]):
                payment.get_by_role('link', name='В журнал').click()
            expect(page.get_by_label('Текущий счёт')).to_have_value(ACCOUNT)
            selected_row = page.get_by_role('table', name='Операции Т-Инвестиций').locator('tbody tr')
            expect(selected_row).to_have_count(1)
            expect(selected_row).to_have_attribute('data-operation-id', ITEMS[index]['id'])
            expect(selected_row).to_contain_text('Дивиденд')
            if index == 78:
                page.go_back()
            else:
                page.get_by_role('link', name='Назад к календарю').click()
            expect(page.locator('input[type="month"]')).to_have_value('2026-12')

        page.locator('.account-links').get_by_role('link', name='Ребалансировка').click()
        expect(page.locator('[data-e7=status]')).to_contain_text('Рекомендуется ребалансировка')
        expect(page.locator('[data-e7=free-cash]')).to_contain_text('25')
        expect(page.get_by_text('Расчёт по текущему составу брокера', exact=False)).to_be_visible()
        expect(page.get_by_text('Текущие позиции брокера', exact=True)).to_be_visible()
        expect(page.get_by_role('row').filter(has_text='OFZ')).to_contain_text('Недоступно')
        expect(page.get_by_text('broker_import_partial', exact=False)).to_have_count(0)
        assert not errors and not unexpected, (errors, unexpected)
        browser.close()
    print('LEDGER_BROKER_UI_OK 604 records, 7 pages, filters, Moscow calendar ↔ exact journal rows, current rebalance; no outbound requests')


if __name__ == '__main__':
    main()
