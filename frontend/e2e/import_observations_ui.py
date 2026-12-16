"""Exercise the built settings UI with a fully intercepted, read-only broker import fixture."""
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from playwright.sync_api import expect, sync_playwright
from e8_browser_e2e import launch_browser

DIST = Path(__file__).resolve().parents[1] / 'dist'
ORIGIN = 'http://import-observations.fixture.invalid'
ACCOUNT = 'ca1b6793-497d-423a-bacc-99e9a1cd66b8'
RUN = 'b282bb70-0c30-45de-b778-71054c057105'
BASE = f'/api/broker-connections/{ACCOUNT}/imports'
SETTINGS = {'priceAlertThreshold': None, 'telegramBotUsername': None}
VIEW = dict(runId=RUN, status='partial', stage='closed', reason='evidence_needed', fetched=6, staged=6,
            published=6, received=6, observed=581, applied=0, pending=581, rejected=0, retryable=False,
            reconciliation=dict(status='partial', compared=0, mismatches=0, lastSuccess=None))


def main():
    api_calls, errors, unexpected, offsets = [], [], [], []
    with sync_playwright() as pw:
        browser = launch_browser(pw)
        context = browser.new_context(service_workers='block')

        def intercept(route):
            target = urlsplit(route.request.url)
            if f'{target.scheme}://{target.netloc}' != ORIGIN or route.request.method != 'GET':
                unexpected.append((route.request.method, target.path))
                route.abort()
                return
            if target.path.startswith('/api/'):
                api_calls.append(target.path)
                data = {
                    '/api/auth/csrf': {'headerName': 'X-CSRF-TOKEN', 'token': 'fixture-csrf'},
                    '/api/auth/me': {'id': 42, 'email': 'fixture@example.invalid'},
                    '/api/portfolios': [], '/api/settings': SETTINGS,
                    '/api/broker-connections/status': {'enabled': True},
                    '/api/broker-connections': [dict(accountId=ACCOUNT, state='ACTIVE', environment='PRODUCTION')],
                    BASE: VIEW,
                }.get(target.path)
                if target.path == f'{BASE}/{RUN}/observations':
                    params = parse_qs(target.query)
                    offset = int(params['offset'][0]); offsets.append(offset)
                    assert params['limit'] == ['25']
                    payment = '12.25' if offset == 0 else '-43.5'
                    data = {'items': [dict(id=str(n), type='OPERATION_TYPE_INPUT' if offset == 0 else 'OPERATION_TYPE_OUTPUT',
                                           sourceStatus='OPERATION_STATE_EXECUTED', sourceTime='2026-01-02T03:04:05Z',
                                           figi=None, paymentAmount=payment, paymentCurrency='RUB', applied=False)
                                      for n in range(offset, offset+(25 if offset == 0 else 1))], 'hasMore': offset == 0}
                if data is None:
                    unexpected.append(('GET', target.path)); route.abort(); return
                route.fulfill(json=data, headers={'X-Session-User': '42'}); return
            rel = target.path.lstrip('/') if target.path.startswith('/assets/') else 'index.html'
            asset = (DIST / rel).resolve()
            if not asset.is_relative_to(DIST) or not asset.is_file():
                unexpected.append(('GET', target.path)); route.abort(); return
            route.fulfill(path=asset)

        context.route('**/*', intercept)
        page = context.new_page()
        page.on('pageerror', lambda error: errors.append(str(error)))
        page.goto(ORIGIN + '/settings')
        panel = page.get_by_role('region', name='Импорт истории')
        expect(panel.get_by_text('Результат частичный')).to_be_visible(timeout=5000)
        panel.get_by_role('button', name='Посмотреть данные брокера').click(timeout=5000)
        table = panel.get_by_role('table', name='Загруженные данные брокера')
        expect(table.get_by_text('12.25 RUB').first).to_be_visible()
        expect(table.get_by_text('Не проведено').first).to_be_visible()
        expect(panel.get_by_text('Ожидают подтверждения:', exact=False)).to_have_count(0)
        panel.get_by_role('button', name='Следующая страница').click()
        expect(table.get_by_text('-43.5 RUB')).to_be_visible()
        panel.get_by_role('button', name='Предыдущая страница').click()
        expect(table.get_by_text('12.25 RUB').first).to_be_visible()
        assert offsets == [0, 25, 0] and not errors and not unexpected, (offsets, errors, unexpected, api_calls)
        browser.close()
    print('IMPORT_OBSERVATIONS_UI_OK read-only, two pages, no outbound requests')


if __name__ == '__main__':
    main()
