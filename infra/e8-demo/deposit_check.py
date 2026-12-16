"""Exercise deposit outcome handling with the real disposable HTTPS ingress and vault."""
import argparse
import json
import secrets
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

from browser_check import TOKEN


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('artifacts', type=Path)
    parser.add_argument('--chrome', required=True)
    parser.add_argument('--case', choices=('not-sent', 'rejected', 'lost'), required=True)
    args = parser.parse_args()
    state = json.loads((args.artifacts / 'state.json').read_text(encoding='utf-8'))
    if not state['project'].startswith('portfolio-e8-qaab'):
        parser.error('Only use a disposable portfolio-e8-qaab project')
    web = f"https://127.0.0.1:{state['web']}"
    receiver = f"https://127.0.0.1:{state['deposit']}/credential-deposit"
    draft_url = web + '/api/broker-connections/drafts'
    sent, responses = [], []
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=args.chrome, args=[
            '--disable-background-networking', '--no-proxy-server',
            '--ignore-certificate-errors-spki-list=' + state['spki']])
        context = browser.new_context(service_workers='block')
        # Native fetch goes through Chrome TLS/CORS for both origins; only what reaches the UI is mutated.
        context.add_init_script(f'''const fetchReal = window.fetch.bind(window);
            const scenario = {json.dumps(args.case)};
            window.__e8DraftIds = [];
            window.fetch = async (target, options) => {{
                const url = new URL(target, location.href).href;
                const response = await fetchReal(target, options);
                if (options?.method !== 'POST') return response;
                if (url === {json.dumps(receiver)} && response.status === 204 && scenario === 'lost')
                    throw new TypeError('Synthetic response loss');
                if (url !== {json.dumps(draft_url)} || response.status !== 200) return response;
                const draft = await response.json();
                window.__e8DraftIds.push(draft.depositId);
                if (scenario === 'not-sent') draft.endpoint = location.origin + '/credential-deposit';
                if (scenario === 'rejected') draft.proof = (draft.proof[0] === 'a' ? 'b' : 'a') + draft.proof.slice(1);
                return new Response(JSON.stringify(draft), {{status: response.status, headers: response.headers}});
            }};''')

        def restrict(route):
            request = route.request
            if request.url == receiver and request.method in ('POST', 'OPTIONS'):
                if request.method == 'POST':
                    sent.append(request.method)
                    assert 'cookie' not in request.all_headers()
                return route.continue_()
            target = urlsplit(request.url)
            if f'{target.scheme}://{target.netloc}' != web or TOKEN in (request.post_data or '') + request.url:
                return route.abort()
            return route.continue_()

        context.route('**/*', restrict)
        page = context.new_page()
        page.on('response', lambda r: responses.append(r.status) if r.url == receiver and r.request.method == 'POST' else None)
        page.goto(web + '/register')
        page.get_by_label('Email').fill(f'e8-ab-{secrets.token_hex(6)}@fixture.invalid')
        page.get_by_label('Пароль').fill(secrets.token_urlsafe(24))
        page.get_by_role('button', name='Создать аккаунт').click()
        page.wait_for_url(web + '/')
        page.goto(web + '/settings')
        field = page.get_by_label('Токен только для чтения')
        field.fill(TOKEN)
        page.get_by_role('button', name='Передать токен').click()
        choice = page.get_by_label('Счёт у брокера')
        wanted = {'not-sent': 'AWAITING_DEPOSIT', 'rejected': 'AWAITING_DEPOSIT', 'lost': 'STORED'}[args.case]
        if args.case == 'lost':
            expect(choice).to_be_visible(timeout=15_000)
        else:
            expect(page.get_by_role('button', name='Передать токен')).to_be_enabled(timeout=15_000)
            expect(choice).to_have_count(0)
        draft_ids = page.evaluate('window.__e8DraftIds')
        assert len(draft_ids) == 1
        status = page.evaluate('async id => (await (await fetch(`/api/broker-connections/drafts/${id}`)).json()).state', draft_ids[0])
        assert status == wanted, (status, wanted)
        assert (sent, responses) == {'not-sent': ([], []), 'rejected': (['POST'], [403]), 'lost': (['POST'], [204])}[args.case]
        if args.case == 'not-sent':
            expect(page.get_by_text('Токен не отправлен: некорректный адрес защищённого приёмника.', exact=False)).to_be_visible(timeout=1000)
        elif args.case == 'rejected':
            expect(page.get_by_text('Приёмник отклонил передачу. Токен не сохранён.', exact=False)).to_be_visible(timeout=1000)
        else:
            choice.select_option('e8-demo-sandbox-account')
            page.get_by_role('button', name='Подтвердить счёт').click()
            expect(page.get_by_text('Счёт подключён. Историю можно загрузить отдельно.')).to_be_visible()
            assert page.evaluate('async id => (await (await fetch(`/api/broker-connections/drafts/${id}`)).json()).state', draft_ids[0]) == 'ACTIVE'
            assert len(sent) == 1
        print(f'E8_DEPOSIT_{args.case.upper()} post={len(sent)} readback={status}', flush=True)
        context.close()
        browser.close()


if __name__ == '__main__':
    main()
