"""Synthetic browser regression for the selected ledger on the dashboard.

The supplied origin must be an isolated fail-closed frontend server. API traffic is
fulfilled in the browser; unknown endpoints and external requests are rejected.
"""
import json
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

A = '11111111-1111-4111-8111-111111111111'
B = '22222222-2222-4222-8222-222222222222'
C = '33333333-3333-4333-8333-333333333333'
origin = sys.argv[1].rstrip('/')
requests = []
state = {'connection': 'ACTIVE', 'connection_error': False, 'empty': None}
summary = {
    'status': 'confirmed', 'reasons': [], 'currency': 'RUB', 'asOf': '2026-12-15',
    'firstFactDay': '2026-01-01', 'costBasis': '23', 'realizedPnl': '0',
    'unrealizedPnl': None, 'valuationReason': None, 'priceEffect': None, 'fxEffect': None,
    'realizedPriceEffect': None, 'realizedFxEffect': None, 'unrealizedPriceEffect': None,
    'unrealizedFxEffect': None, 'cashFxEffect': None, 'cash': {'RUB': '9'}, 'fees': {},
    'taxes': {}, 'payoutCredits': {}, 'grossPayouts': {}, 'netPayouts': {},
    'accruedInterest': {}, 'principalCredits': {},
}

def route_request(route):
    req = route.request
    parsed = urlsplit(req.url)
    if f'{parsed.scheme}://{parsed.netloc}' != origin:
        route.abort(); return
    if not parsed.path.startswith(('/api/', '/market/')):
        route.continue_(); return
    requests.append(parsed.path)
    headers = {'X-Session-User': '1'}
    path = parsed.path
    if path == '/api/auth/csrf': data = {'headerName': 'X-CSRF-TOKEN', 'token': 'fixture'}
    elif path == '/api/auth/me': data = {'id': 1, 'email': 'fixture@example.invalid'}
    elif path == '/api/ledger-accounts': data = [{'accountId': A, 'mode': 'MANUAL'}, {'accountId': B, 'mode': 'MANUAL'}, {'accountId': C, 'mode': 'BROKER'}]
    elif path == '/api/broker-connections':
        if state['connection_error']:
            route.fulfill(status=503, headers=headers, content_type='application/json', body='{}'); return
        data = [{'accountId': C, 'state': state['connection']}]
    elif path == '/api/portfolios': data = [{'id': 77, 'name': 'LEGACY', 'baseCurrency': 'RUB'}]
    elif path == '/api/securities': data = []
    elif path in (f'/api/ledger-accounts/{A}', f'/api/ledger-accounts/{B}'):
        account = A if path.endswith(A) else B
        data = {'accountId': account, 'mode': 'MANUAL', 'firstFactDay': None, 'operationsCount': 0, 'openConflictsCount': 0, 'broker': None, 'positions': [], 'cash': []}
    elif path in (f'/api/ledger-accounts/{A}/operations', f'/api/ledger-accounts/{B}/operations'): data = []
    elif path in (f'/api/ledger-accounts/{A}/conflicts', f'/api/ledger-accounts/{B}/conflicts'): data = {'decisions': [], 'importConflicts': [], 'openCount': 0}
    elif path == f'/api/broker-connections/{C}/portfolio':
        data = {'receivedAt': '2026-12-15T10:00:00Z', 'positions': [{'instrumentId': 'fixture', 'ticker': 'BROKER', 'instrumentType': 'share', 'quantity': '4', 'unitPriceRub': '10', 'accruedInterestRub': None, 'valueRub': '40'}], 'sharesRub': '40', 'bondsRub': None, 'fundsRub': None, 'totalRub': '40', 'cashRub': '0', 'cashReceivedAt': None, 'partial': True}
    elif path in (f'/api/ledger-accounts/{A}/analytics', f'/api/ledger-accounts/{B}/analytics'):
        data = {**summary, 'positions': [{'instrumentId': 1, 'ticker': 'FIRST' if A in path else 'SECOND', 'quantity': '2.5', 'costBasis': '23', 'nominal': None, 'nominalCurrency': None, 'cleanTradeBasis': None, 'paidAccruedInterest': None}]}
        if state['empty']:
            data.update(status=state['empty'], reasons=['incomplete_history'] if state['empty'] == 'unavailable' else [], positions=[])
    elif path.endswith('/analytics/history'): data = {'currency': 'RUB', 'zone': 'Europe/Moscow', 'points': []}
    elif path.endswith('/analytics/xirr'): data = {'status': 'unavailable', 'reason': 'incomplete_history', 'currency': 'RUB', 'method': 'XIRR', 'annualRate': None}
    elif path.endswith('/analytics/benchmark'): data = {'status': 'unavailable', 'reason': 'incomplete_history', 'series': 'MCFTR', 'source': 'fixture'}
    else:
        route.fulfill(status=404, headers=headers, content_type='application/json', body='{}'); return
    route.fulfill(status=200, headers=headers, content_type='application/json', body=json.dumps(data))

with sync_playwright() as pw:
    browser = pw.chromium.launch(channel='chrome', headless=True, args=['--no-proxy-server'])
    context = browser.new_context(service_workers='block')
    context.route('**/*', route_request)
    page = context.new_page()
    page.goto(f'{origin}/?accountId={B}')
    expect(page.get_by_text('SECOND', exact=True)).to_be_visible(timeout=10000)
    assert not any('/portfolios/' in p and (p.endswith('/metrics') or '/value-history' in p) for p in requests), requests
    page.get_by_label('Источник портфеля').select_option(A)
    expect(page.get_by_text('FIRST', exact=True)).to_be_visible()
    expect(page.get_by_text('SECOND', exact=True)).to_have_count(0)
    page.get_by_label('Источник портфеля').select_option(B)
    expect(page.get_by_text('SECOND', exact=True)).to_be_visible()
    page.reload()
    expect(page.get_by_text('SECOND', exact=True)).to_be_visible()
    expect(page.get_by_text('Нет данных за выбранный период.')).to_be_visible()
    assert page.get_by_role('link', name='Журнал и конфликты').get_attribute('href') == f'/accounts/{B}'
    assert page.get_by_role('link', name='Ребалансировка').last.get_attribute('href') == f'/rebalance?accountId={B}'
    assert page.get_by_role('link', name='Счета и журнал').get_attribute('href') == f'/accounts/{B}'
    page.goto(f'{origin}/?accountId=99999999-9999-4999-8999-999999999999')
    expect(page.get_by_role('alert')).to_contain_text('Запрошенный счёт недоступен')
    expect(page.get_by_text('FIRST', exact=True)).to_have_count(0)
    page.goto(f'{origin}/?broker={C}')
    expect(page.get_by_text('BROKER', exact=True)).to_be_visible()
    page.get_by_role('link', name='Дашборд', exact=True).click()
    expect(page.get_by_text('BROKER', exact=True)).to_be_visible()
    with page.expect_response(lambda r: urlsplit(r.url).path == '/api/broker-connections'):
        page.evaluate("window.dispatchEvent(new Event('focus'))")
    expect(page.get_by_label('Источник портфеля')).to_have_value(C)
    expect(page.get_by_text('BROKER', exact=True)).to_be_visible()
    expect(page.get_by_text('Снимок неполный:', exact=False)).to_be_visible()
    requests.clear()
    state['connection'] = 'REVOKED'
    with page.expect_response(lambda r: urlsplit(r.url).path == '/api/broker-connections'):
        page.evaluate("window.dispatchEvent(new Event('focus'))")
    expect(page.get_by_text('Выбранный счёт недоступен. Выберите счёт явно.')).to_be_visible()
    expect(page.get_by_label('Источник портфеля')).to_have_value('')
    expect(page.get_by_text('BROKER', exact=True)).to_have_count(0)
    assert not any(p in (f'/api/ledger-accounts/{A}/analytics', f'/api/ledger-accounts/{B}/analytics') for p in requests), requests
    page.get_by_label('Источник портфеля').select_option(A)
    expect(page.get_by_text('FIRST', exact=True)).to_be_visible()
    page.goto(f'{origin}/?accountId={B}')
    expect(page.get_by_text('SECOND', exact=True)).to_be_visible()
    page.get_by_label('Начало периода').fill('2026-03-05')
    with page.expect_response(lambda r: urlsplit(r.url).path == '/api/broker-connections'):
        page.evaluate("window.dispatchEvent(new Event('focus'))")
    expect(page.get_by_label('Начало периода')).to_have_value('2026-03-05')
    state['connection'] = 'ACTIVE'
    page.goto(f'{origin}/?broker={C}')
    expect(page.get_by_text('BROKER', exact=True)).to_be_visible()
    state['connection'] = 'SNAPSHOT_ONLY'
    page.reload()
    expect(page.get_by_text('Т-Инвестиции · подключён', exact=True)).to_be_visible()
    expect(page.get_by_text('BROKER', exact=True)).to_be_visible()
    assert not any(p.startswith(f'/api/ledger-accounts/{C}/analytics') for p in requests)
    state['connection'] = 'REVOKED'
    page.goto(f'{origin}/?broker={C}')
    expect(page.get_by_role('alert')).to_contain_text('Запрошенный счёт недоступен')
    expect(page.get_by_text('BROKER', exact=True)).to_have_count(0)
    state['connection_error'] = True
    page.goto(f'{origin}/?accountId={B}')
    expect(page.get_by_text('SECOND', exact=True)).to_be_visible()
    expect(page.get_by_role('alert')).to_contain_text('Не удалось загрузить подключения брокера')
    state['empty'] = 'partial'
    page.reload()
    expect(page.get_by_text('Состав не подтверждён.')).to_be_visible()
    state['empty'] = 'confirmed'
    page.reload()
    expect(page.get_by_text('Открытых позиций нет.')).to_be_visible()
    unknown = '99999999-9999-4999-8999-999999999999'
    requests.clear()
    page.goto(f'{origin}/accounts/{unknown}')
    expect(page.get_by_text('Запрошенный счёт недоступен. Выберите счёт явно.')).to_be_visible()
    assert not any(p.startswith(f'/api/ledger-accounts/{unknown}') for p in requests), requests
    with page.expect_response(lambda r: urlsplit(r.url).path == f'/api/ledger-accounts/{B}'):
        page.goto(f'{origin}/accounts/{B}')
    expect(page.get_by_role('heading', name='Счета и журнал операций')).to_be_visible()
    expect(page.get_by_text('Запрошенный счёт недоступен. Выберите счёт явно.')).to_have_count(0)
    assert f'/api/ledger-accounts/{B}' in requests
    print('PASS: A/B, reload, exact links, missing ID, broker active/snapshot/revoked, partial, broker error and request isolation')
    browser.close()
