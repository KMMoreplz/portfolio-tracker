"""Run from source root after `mvn -B verify` and `npm run build`. Needs only local images."""
import http.client
from http.cookies import SimpleCookie
from urllib.parse import urlencode
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ENV_NAMES = {'PATH','PATHEXT','SYSTEMROOT','SYSTEMDRIVE','WINDIR','USERPROFILE','HOME',
             'LOCALAPPDATA','APPDATA','TEMP','TMP','LANG','LC_ALL','COMSPEC','PROGRAMFILES'}
ENV = {k: v for k, v in os.environ.items() if k.upper() in ENV_NAMES}
MODULES = {'portfolio': 'portfolio-service', 'market': 'market-data-service', 'bot': 'telegram-bot-service'}
PASSWORDS = ('PG_BOOTSTRAP_PASSWORD', 'PORTFOLIO_RUNTIME_PASSWORD', 'PORTFOLIO_MIGRATOR_PASSWORD',
             'MARKET_RUNTIME_PASSWORD', 'MARKET_MIGRATOR_PASSWORD')
PREFIXES = {'TELEGRAM_FINGERPRINT_KEY': '', 'TELEGRAM_WORKLOAD_KEY': 'pt-workload-', 'PORTFOLIO_EVENTS_KEY': 'pt-p-event-',
            'MARKET_EVENTS_KEY': 'pt-m-event-', 'MARKET_OPERATIONS_KEY': 'pt-market-ops-'}


def run(args, check=True, timeout=150, env=None):
    p = subprocess.run(args, cwd=ROOT, env=ENV if env is None else env, capture_output=True,
                       text=True, encoding='utf-8', errors='replace', timeout=timeout)
    if check and p.returncode:
        raise AssertionError(f'command failed ({p.returncode}): {args[0]} {args[1]}')
    return p


def emit(case, **data):
    print(json.dumps({'case': case, **data}, sort_keys=True), flush=True)


def want(condition, case):
    if not condition:
        raise AssertionError(case)


def wait(func):
    for _ in range(60):
        try:
            if func():
                return
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(1)
    raise AssertionError('HTTP readiness timeout')


def artifacts(dst):
    dst.mkdir()
    for short, module in MODULES.items():
        jar, = (ROOT / module / 'target').glob(f'{module}-*.jar')
        shutil.copyfile(jar, dst / f'{short}.jar')
        if short == 'portfolio':
            with zipfile.ZipFile(jar) as archive:
                driver, = [n for n in archive.namelist() if re.fullmatch(r'BOOT-INF/lib/postgresql-[\d.]+\.jar', n)]
                (dst / 'pgjdbc.jar').write_bytes(archive.read(driver))
    shutil.copytree(ROOT / 'frontend/dist', dst / 'dist')
    want((dst / 'dist/index.html').is_file(), 'frontend index is absent')


def verify(work):
    context = run(['docker','context','show']).stdout.strip()
    host = run(['docker','context','inspect',context,'--format','{{.Endpoints.docker.Host}}']).stdout.strip()
    want(host.startswith(('npipe://','unix://')), 'Docker endpoint is not local')
    for image in ['postgres:17-alpine', 'nginx:1.27-alpine', 'eclipse-temurin:25-jdk', 'eclipse-temurin:25-jre']:
        run(['docker', 'image', 'inspect', '--format', '{{.Id}}', image])
    project = 'e14check' + secrets.token_hex(6)
    env_file = work / 'synthetic.env'
    creds = {key: secrets.token_urlsafe(32) for key in PASSWORDS}
    creds.update({key: prefix + secrets.token_urlsafe(32) for key, prefix in PREFIXES.items()})
    settings = {'BROWSER_ORIGINS': 'https://portfolio.example.invalid',
                'E14_ARTIFACTS': (work / 'artifacts').as_posix(),
                'NOTIFICATIONS_WEBHOOK_URL': 'http://telegram-bot-service:8082/api/events',
                'MARKET_DATA_WEBHOOK_URL': 'http://telegram-bot-service:8082/api/events/price',
                'BOT_PORTFOLIO_URL': 'http://portfolio-service:8080'}

    def write_env(env, values):
        env.write_text(''.join(f'{k}={v}\n' for k, v in values.items()), encoding='utf-8')

    write_env(env_file, creds | settings)
    prefix = ['docker', '--context', context, 'compose', '--project-directory', str(ROOT),
              '--project-name', project, '--env-file', str(env_file), '-f', 'docker-compose.yml']
    compose = prefix + ['-f', 'docker-compose.prod.yml', '-f', 'infra/test/compose.verify.yml', '--profile', 'prod']
    label = 'com.docker.compose.project=' + project

    def dc(*args, **kw):
        return run(compose + list(args), **kw)

    def resources():
        return {kind: run(['docker', *ls, '--filter', 'label=' + label]).stdout.split()
                for kind, ls in {'containers': ['ps','-aq'], 'networks': ['network','ls','-q'],
                                 'volumes': ['volume','ls','-q']}.items()}

    want(not any(resources().values()), 'project collision')
    actual_names = {'postgres','market-cache','portfolio-service','market-data-service','telegram-bot-service','frontend','fixtures'}
    expected_keys = {'portfolio-service': {'TELEGRAM_FINGERPRINT_KEY','TELEGRAM_WORKLOAD_KEY','PORTFOLIO_EVENTS_KEY'},
                     'market-data-service': {'MARKET_OPERATIONS_KEY','MARKET_EVENTS_KEY'},
                     'telegram-bot-service': {'TELEGRAM_WORKLOAD_KEY','PORTFOLIO_EVENTS_KEY','MARKET_EVENTS_KEY'}}
    pure = json.loads(run(prefix + ['-f','docker-compose.prod.yml','--profile','prod','config','--format','json']).stdout)
    ef = json.loads(dc('config','--format','json').stdout)
    dev = json.loads(run(prefix + ['-f','docker-compose.dev.yml','--profile','dev','config','--format','json']).stdout)
    default = run(prefix + ['config','--services']).stdout.split()
    for overlay, wrong in [('docker-compose.prod.yml','dev'),('docker-compose.dev.yml','prod')]:
        mixed = run(prefix + ['-f',overlay,'--profile',wrong,'config','--services']).stdout.split()
        want(not mixed, 'mismatched Compose overlay/profile selected services')
    want(not default, 'base config selected a service without an explicit profile')
    want(not set(pure['services']) - (actual_names - {'fixtures'}), 'unexpected production service')
    want('adminer' in dev['services'] and all(port['host_ip'] == '127.0.0.1' for v in dev['services'].values()
                                             for port in v.get('ports', [])), 'dev ports or Adminer')
    for doc in [pure, ef]:
        want([k for k, v in doc['services'].items() if v.get('ports')] == ['frontend'], 'effective non-web ports')
        for name, cfg in doc['services'].items():
            want(not cfg.get('container_name') and not cfg.get('network_mode'), 'fixed container or network mode')
            e = cfg.get('environment', {})
            want({k for k in e if k in PREFIXES} == expected_keys.get(name, set()), 'key ownership ' + name)
        want(all(not v.get('external') for v in doc.get('volumes', {}).values()), 'external volume')
        want(all(not v.get('external') for v in doc.get('networks', {}).values()), 'external network')
    want(ef['networks']['backend'].get('internal') and ef['networks']['database'].get('internal'), 'egress isolation')
    want(ef['services']['frontend']['ports'][0].get('host_ip') == '127.0.0.1'
         and ef['services']['frontend']['ports'][0].get('published') is None, 'ephemeral loopback')
    emit('effective-config', prod=sorted(pure['services']), dev_adminer=True, default_services=default,
         prod_published=['frontend:80'], isolated_networks=['backend','database'], keys={k: sorted(v) for k,v in expected_keys.items()})
    changed = False
    try:
        changed = True
        up = dc('up','-d','--no-build','--pull','never', check=False)
        if up.returncode:
            for name in ('postgres','market-cache','portfolio-service','market-data-service','telegram-bot-service','frontend','fixtures'):
                # Keep only diagnostic type names, never a log line or property value.
                log = dc('logs','--no-color','--tail','70',name,check=False).stdout
                if log:
                    types = sorted(set(re.findall(r'(?:\w+\.)*(?:[A-Za-z]+Exception|[A-Za-z]+Error)', log)))
                    safe_errors = [token for token in ['permission denied','unhealthy','nginx: [emerg]',
                                  'password authentication failed','Flyway migration','required and must not be blank',
                                  'invalid number of arguments','syntax error','not found', 'database system is ready'] if token in log]
                    emit('startup-diagnostics', service=name, types=types, clues=safe_errors)
            raise AssertionError('compose up failed')
        port_line = dc('port','frontend','80').stdout.strip()
        want(re.fullmatch(r'127\.0\.0\.1:\d+', port_line), 'loopback mapping')
        port = int(port_line.rsplit(':', 1)[1])
        ps = [json.loads(x) for x in dc('ps','--all','--format','json').stdout.splitlines()]
        want({x['Service'] for x in ps} == actual_names, 'unexpected or missing Compose container')
        for item in ps:
            want(item['State'] == 'running', 'container not running: ' + item['Service'])
            bound = json.loads(run(['docker','inspect','--format','{{json .HostConfig.PortBindings}}',item['ID']]).stdout)
            want(bool(bound) == (item['Service'] == 'frontend'), 'non-web container has bound port')
        emit('running-project', project=project, services=sorted(actual_names), loopback_port=port, **resources())

        def edge(method, url, status=None, body=None, session=None, *, form=False, bearer=None):
            headers = {'Accept':'application/json'}
            if session and session.get('cookie'):
                headers['Cookie'] = session['cookie']
            if session is not None and method in ('POST', 'PUT', 'DELETE'):
                csrf = json.loads(edge('GET','/api/auth/csrf',200,session=session)[1])
                headers['Cookie'] = session['cookie']
                headers[csrf['headerName']] = csrf['token']
            if bearer:
                headers['Authorization'] = 'Bearer ' + bearer
            if body is not None:
                headers['Content-Type'] = 'application/x-www-form-urlencoded' if form else 'application/json'
                body = urlencode(body) if form else json.dumps(body)
            conn = http.client.HTTPConnection('127.0.0.1', port, timeout=20)
            try:
                conn.request(method, url, body=body, headers=headers)
                response = conn.getresponse()
                if session is not None and (raw := response.getheader('Set-Cookie')):
                    cookie = SimpleCookie(raw)['PORTFOLIO_SESSION']
                    # Observe the prod attributes on isolated HTTP, but do not use a real browser over HTTP.
                    want(cookie['secure'] and cookie['httponly'] and cookie['samesite'] == 'Lax', 'prod session cookie flags')
                    session['cookie'] = 'PORTFOLIO_SESSION=' + cookie.value
                data = response.read()
                code = response.status
            finally:
                conn.close()
            if status is not None:
                emit('edge', method=method, route=url.partition('?')[0], status=code, expected=status)
                want(code == status, f'edge {method} {url.partition("?")[0]} status {code} expected {status}')
            return code, data

        def inside(service, url, status, key=None, body=None):
            args = ['exec','-T','frontend','wget','-S','-O','-']
            if key: args += ['--header', 'X-Service-Key: ' + key]
            if body is not None: args += ['--header','Content-Type: application/json','--post-data',json.dumps(body)]
            args += ['http://' + service + url]
            p = dc(*args, check=False)
            codes = re.findall(r'HTTP/1\.[01] (\d{3})', p.stderr)
            code = int(codes[-1]) if codes else 0
            emit('internal-http', service=service, route=url.partition('?')[0], status=code, expected=status)
            want(code == status, f'internal {service}{url.partition("?")[0]} status {code} expected {status}')
            return p.stdout

        wait(lambda: edge('GET','/')[0] == 200 and edge('GET','/market/news?tickers=CFGTEST')[0] == 200)
        _, html = edge('GET','/',200)
        want(html == (work/'artifacts/dist/index.html').read_bytes(), 'served SPA is not the local frontend build')
        edge('GET','/settings',200)
        asset = re.search(rb'(?:src|href)="(/assets/[^\"]+)"', html).group(1).decode()
        edge('GET',asset,200)
        owner = {'email':'e14-owner@fixture.invalid','password':secrets.token_urlsafe(18)}
        session = {}
        new_user = json.loads(edge('POST','/api/auth/register',201,owner,session)[1])
        anonymous_cookie = session['cookie']
        edge('POST','/api/auth/login',204,owner,session,form=True)
        want(session['cookie'] != anonymous_cookie, 'session ID rotation')
        edge('GET','/api/auth/me',401)
        edge('GET','/api/auth/me',401,bearer=creds['TELEGRAM_WORKLOAD_KEY'])
        edge('GET','/api/auth/me',200,session=session)
        edge('GET','/api/portfolios',200,session=session)
        pid = json.loads(edge('POST','/api/portfolios',201,{'name':'E14 fixture','baseCurrency':'RUB'},session)[1])['id']
        pbase = f'/api/portfolios/{pid}'
        edge('GET',pbase,200,session=session)
        edge('PUT',pbase,200,{'name':'E14 updated','baseCurrency':'RUB'},session)
        edge('POST',pbase+'/positions',201,{'ticker':'PORTTEST','quantity':2,'averagePrice':10,'currency':'RUB'},session)
        edge('GET',pbase+'/positions',200,session=session)
        edge('POST',pbase+'/transactions',201,{'ticker':'PORTTEST','type':'BUY','quantity':1,'price':10,'currency':'RUB'},session)
        edge('GET',pbase+'/transactions',200,session=session)
        edge('GET',pbase+'/metrics',200,session=session)
        edge('GET',pbase+'/value-history',200,session=session)
        edge('GET',pbase+'/dividend-calendar',200,session=session)
        edge('GET','/api/securities?query=PORT',200,session=session)
        edge('GET','/api/settings',200,session=session)
        edge('PUT','/api/settings',200,{'priceAlertThreshold':3},session)
        issue = json.loads(edge('POST','/api/settings/telegram/link-code',200,session=session)[1])
        edge('POST','/api/settings/telegram/confirm',400,{'code':'000000'},session)
        for path in ['/market/quotes/PORTTEST','/market/quotes/PORTTEST/history',
                     '/market/dividends/PORTTEST','/market/news?tickers=PORTTEST']:
            edge('GET',path,200)
        ops, pk, mk, wk = (creds[name] for name in ('MARKET_OPERATIONS_KEY','PORTFOLIO_EVENTS_KEY',
                                                   'MARKET_EVENTS_KEY','TELEGRAM_WORKLOAD_KEY'))
        market, bot, pf = 'market-data-service:8081','telegram-bot-service:8082','portfolio-service:8080'
        for key in (None,mk):
            inside(market,'/api/tickers',401,key)
            inside(market,'/api/news?tickers=,,',401,key)
        inside(market,'/api/tickers',201,ops,{'tickers':['MANUALTEST']})
        want(set(json.loads(inside(market,'/api/tickers',200,ops))) == {'PORTTEST','MANUALTEST','CFGTEST'}, 'QuoteRefreshService union')
        inside(market,'/api/refresh',202,ops,{})
        news = json.loads(inside(market,'/api/news',200,ops))
        want(set(news[0]['tickers']) == {'PORTTEST','MANUALTEST','CFGTEST'}, 'NewsService union')
        emit('three-tracking-bases', quote_refresh=True, news=True)
        event = {'eventType':'PORTFOLIO_CREATED','portfolioId':pid,'ownerId':new_user['id']}
        price = {'ticker':'PORTTEST','newPrice':11,'changePercent':10}
        for path, valid, wrong, body in [('/api/events',pk,mk,event),('/api/events/price',mk,pk,price)]:
            inside(bot,path,401,body=body)
            inside(bot,path,401,wrong,body)
            inside(bot,path,202,valid,body)
        link = {'code':issue['telegramLinkCode'],'chatId':814814,'proof':secrets.token_urlsafe(32)}
        inside(pf,'/api/telegram/link',401,body=link)
        inside(pf,'/api/telegram/link',401,pk,link)
        pending = json.loads(inside(pf,'/api/telegram/link',202,wk,link))
        edge('POST','/api/settings/telegram/confirm',204,{'code':pending['confirmationCode']},session)
        recovered = json.loads(inside(pf,'/api/telegram/result',200,wk,{'chatId':link['chatId'],'proof':link['proof']}))
        want(recovered.get('userId') == new_user['id'] and recovered.get('token'), 'bot grant for owner')
        denied = [('GET','/api/telegram/portfolios'),('POST','/api/telegram/link'),('POST','/api/events'),
                  ('POST','/api/events/price'),('GET','/market/tickers'),('POST','/market/tickers'),
                  ('DELETE','/market/tickers/PORTTEST'),('POST','/market/refresh'),('GET','/market/quotes'),
                  ('GET','/market/quotes?tickers=PORTTEST'),('GET','/market/news'),
                  ('GET','/market/news?tickers=%20'),('GET','/market/news?tickers=,,,'),
                  ('GET','/market/news?tickers=PORTTEST&tickers='),('GET','/market/news?%74ickers=PORTTEST'),
                  ('POST','/market/news?tickers=PORTTEST'),('POST','/market/quotes/PORTTEST'),
                  ('GET','/actuator/health'),('GET','/market/actuator/health'),('GET','/v3/api-docs'),
                  ('GET','/api/ledger-demo'),('GET','/broker-peer'),('GET','/credential-deposit'),
                  ('GET','/market/instruments/SBER'),('GET','/api/telegram/ledger-accounts'),
                  ('GET','/api/ledger-accounts/not-a-uuid'),('GET','/api/broker-connections/not-a-uuid/imports'),
                  ('POST','/api/broker/connections'),('POST','/api/broker/token'),('POST','/api/settings/broker'),
                  ('GET','/api/settings/telegram/link-code'),('PUT','/api/auth/me'),('GET','/api/telegram%2Fsettings')]
        for method, path in denied:
            edge(method,path,404,session=session)
        nginx = dc('logs','--no-log-prefix','--no-color','frontend').stdout
        blocked = [line for line in nginx.splitlines() if re.fullmatch(r'\w+ \S+ 404 -',line)]
        want(len(blocked) >= len(denied), 'not all blocked requests were recorded as local nginx denials')
        emit('blocked-at-edge', no_upstream=len(blocked), required=len(denied))

        def sql_probe(case):
            cmd = ['--profile','check','run','--rm','--no-deps','--pull','never']
            for k in PASSWORDS[1:]: cmd += ['-e', k]
            p = dc(*cmd, 'jdbc-probe', env=ENV | {k:creds[k] for k in PASSWORDS[1:]}, check=False)
            for line in p.stdout.splitlines():
                if re.fullmatch(r'(portfolio|market)_(runtime|migrator) [a-z0-9-]+ (OK|42501)', line):
                    emit('jdbc', stage=case, result=line)
            emit('jdbc-exit', stage=case, exit=p.returncode)
            if p.returncode:
                # Only a label, exception type or SQLSTATE; no SQL or environment output.
                failure = re.search(r'AssertionError: ([a-z0-9-]+)',p.stderr)
                types = sorted(set(re.findall(r'(?:[\w]+\.)*(?:[A-Za-z]+Exception|[A-Za-z]+Error)', p.stderr)))
                emit('jdbc-diagnostics', label=failure.group(1) if failure else None, types=types)
            want(p.returncode == 0, 'JDBC probe failed: ' + case)

        sql_probe('fresh')
        dc('restart','postgres','portfolio-service','market-data-service','telegram-bot-service','frontend')
        # Docker can allocate a different published port when a dynamically bound container restarts.
        restart_port = dc('port','frontend','80').stdout.strip()
        want(re.fullmatch(r'127\.0\.0\.1:\d+', restart_port), 'restart loopback mapping')
        port = int(restart_port.rsplit(':', 1)[1])
        wait(lambda: edge('GET','/api/auth/me',session=session)[0] == 401
             and edge('GET','/market/news?tickers=PORTTEST')[0] == 200)
        edge('POST','/api/auth/login',204,owner,session,form=True)
        edge('GET',pbase,200,session=session)
        sql_probe('restart')
        emit('restart', persisted_portfolio=True, migrated_versions_unchanged=True, loopback_port=port)

        cases = [('portfolio-service','TELEGRAM_FINGERPRINT_KEY=','TELEGRAM_FINGERPRINT_KEY: required'),
                 ('portfolio-service','TELEGRAM_FINGERPRINT_KEY=invalid-test-only','TELEGRAM_FINGERPRINT_KEY: 32 random bytes'),
                 ('portfolio-service','PORTFOLIO_DB_URL=','PORTFOLIO_DB_URL (spring.datasource.url): required'),
                 ('portfolio-service','PORTFOLIO_MIGRATOR_PASSWORD=','PORTFOLIO_MIGRATOR_PASSWORD: required'),
                 ('market-data-service','SPRING_PROFILES_ACTIVE=prod,dev','spring.profiles.active: select exactly one'),
                 ('market-data-service','MARKET_DB_URL=','MARKET_DB_URL (spring.datasource.url): required'),
                 ('telegram-bot-service','BOT_DB_URL=','BOT_DB_URL (spring.datasource.url): required')]
        for svc, override, expected in cases:
            p = dc('run','--rm','--no-deps','--pull','never','-e',override,svc,check=False,timeout=40)
            observed = p.stdout + p.stderr
            matched = expected in observed and all(value not in observed for value in creds.values())
            emit('negative-start', service=svc, setting=override.partition('=')[0], exit=p.returncode, named_reason=matched)
            want(p.returncode and matched, 'missing named startup reason: ' + expected)
        # Deliberately give market the other role's key. The startup diagnostic must not contain either value.
        p = dc('run','--rm','--no-deps','--pull','never','-e','MARKET_OPERATIONS_KEY', 'market-data-service',
               env=ENV | {'MARKET_OPERATIONS_KEY': mk}, check=False, timeout=40)
        observed = p.stdout + p.stderr
        want(p.returncode and 'MARKET_OPERATIONS_KEY: must use its role prefix' in observed
             and all(value not in observed for value in creds.values()), 'wrong-role-key startup diagnostics')
        emit('negative-start', service='market-data-service',setting='MARKET_OPERATIONS_KEY',exit=p.returncode,named_reason=True)
        write_env(env_file, creds | settings | {'MARKET_OPERATIONS_KEY':''})
        dc('up','-d','--no-deps','--no-build','--pull','never','--force-recreate','market-data-service')
        wait(lambda: dc('exec','-T','frontend','wget','-q','-O','-','http://market-data-service:8081/actuator/health',check=False).returncode == 0)
        inside(market,'/api/tickers',401,ops)
        inside(market,'/api/tickers',401,mk)
        emit('disabled-integration', no_ops_fallback=True)
    except Exception:
        if changed:
            for name in ('postgres','market-cache','portfolio-service','market-data-service','telegram-bot-service','frontend','fixtures'):
                log = dc('logs','--no-color','--tail','60',name,check=False).stdout
                states = sorted(set(re.findall(r'SQL\s*state\s*\[?(\d{5})',log,re.IGNORECASE)))
                permissions = sorted(set(re.findall(r'permission denied for (?:table|schema|sequence) [a-z_]+',log)))
                types = sorted(set(re.findall(r'(?:\w+\.)*(?:[A-Za-z]+Exception|[A-Za-z]+Error)',log)))
                if states or permissions or types: emit('diagnostics',service=name,sqlstates=states,permissions=permissions,types=types)
        raise
    finally:
        if changed:
            before = resources()
            down = dc('--profile','check','down','--volumes','--remove-orphans',check=False)
            after = resources()
            emit('cleanup', project=project, before=before, after=after, exit=down.returncode)
            want(down.returncode == 0 and not any(after.values()), 'isolated resources not cleaned')


def verify_dev(work):
    """Boot dev without ambient credentials or dev host ports; no Adminer is started."""
    project = 'e14dev' + secrets.token_hex(6)
    env_file, safe = work / 'dev.env', work / 'dev-safe.yml'
    env_file.write_text('E14_ARTIFACTS=' + (work / 'artifacts').as_posix() + '\n', encoding='utf-8')
    services = ['postgres','portfolio-service','market-data-service','telegram-bot-service']
    safe.write_text('services:\n' + ''.join('  ' + name + ':\n    ports: !reset []\n' for name in services), encoding='utf-8')
    prefix = ['docker','compose','--project-name',project,'--env-file',str(env_file),
              '-f','docker-compose.yml','-f','docker-compose.dev.yml','-f','infra/test/compose.verify.yml',
              '-f',str(safe),'--profile','dev']
    def dc(*args, **kwargs):
        return run(prefix + list(args), **kwargs)
    def resources():
        filt = ['--filter','label=com.docker.compose.project=' + project]
        return {kind:run(['docker',*ls,*filt]).stdout.split() for kind,ls in
                {'containers':['ps','-aq'],'volumes':['volume','ls','-q'],'networks':['network','ls','-q']}.items()}
    want(not any(resources().values()), 'dev project collision')
    ef = json.loads(dc('config','--format','json').stdout)
    want([n for n, v in ef['services'].items() if v.get('ports') and n != 'adminer'] == ['frontend'], 'dev check boundary')
    try:
        dc('up','-d','--no-build','--pull','never','frontend','telegram-bot-service')
        published = dc('port','frontend','80').stdout.strip()
        want(re.fullmatch(r'127\.0\.0\.1:\d+',published), 'dev loopback')
        port = int(published.rsplit(':',1)[1])
        def dev_request(method, path, payload=None, headers=None):
            cn = http.client.HTTPConnection('127.0.0.1',port,timeout=8)
            try:
                request_headers = ({'Content-Type':'application/json'} if payload else {}) | (headers or {})
                cn.request(method,path,json.dumps(payload) if payload else None,request_headers)
                resp = cn.getresponse()
                return resp.status, resp.getheader('Set-Cookie'), resp.read()
            finally:
                cn.close()
        def bot_ready():
            probe = dc('exec','-T','frontend','wget','-S','-O','-','--post-data={}',
                       'http://telegram-bot-service:8082/api/events',check=False)
            return bool(re.search(r'HTTP/1\.[01] 401',probe.stderr))
        wait(lambda: dev_request('GET','/api/auth/me')[0] == 401 and dev_request('GET','/market/news?tickers=CFGTEST')[0] == 200 and bot_ready())
        code, raw_cookie, raw_csrf = dev_request('GET','/api/auth/csrf')
        cookie_name = f'PORTFOLIO_DEV_{project}'
        cookie = SimpleCookie(raw_cookie)[cookie_name]
        csrf = json.loads(raw_csrf)
        want(code == 200 and not cookie['secure'] and cookie['httponly'] and cookie['samesite'] == 'Lax', 'dev cookie flags')
        headers = {'Cookie': cookie_name + '=' + cookie.value, csrf['headerName']: csrf['token']}
        want(dev_request('POST','/api/auth/register',
                         {'email':'e14-dev@fixture.invalid','password':secrets.token_urlsafe(18)}, headers)[0] == 201,
             'dev session/profile database runtime')
        ddl = dc('exec','-T','postgres','psql','-X','-U','bootstrap_admin','-d','portfolio_dev','-Atc',
                 "SELECT current_database() = 'portfolio_dev' AND to_regclass('public.position') IS NOT NULL "
                 "AND to_regclass('market_data.price_quotes') IS NOT NULL").stdout.strip()
        want(ddl == 't','dev DB/migrations')
        ps = [json.loads(x) for x in dc('ps','--all','--format','json').stdout.splitlines()]
        want({x['Service'] for x in ps} == set(services) | {'fixtures','frontend'}
             and all(x['State'] == 'running' for x in ps), 'dev application status')
        for item in ps:
            bound = json.loads(run(['docker','inspect','--format','{{json .HostConfig.PortBindings}}',item['ID']]).stdout)
            want(bool(bound) == (item['Service'] == 'frontend'), 'dev test extra published port')
        emit('dev-runtime', project=project, dev_session_and_db=True, market_and_telegram=True, **resources())
    finally:
        before = resources()
        down = dc('down','--volumes','--remove-orphans',check=False)
        after = resources()
        emit('dev-cleanup',project=project,before=before,after=after,exit=down.returncode)
        want(down.returncode == 0 and not any(after.values()), 'dev check resources not cleaned')


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='compose-', dir=Path(sys.argv[1]).resolve()) as directory:
        work = Path(directory)
        try:
            artifacts(work / 'artifacts')
            verify(work)
            verify_dev(work)
        except AssertionError as e:
            emit('failure', reason=str(e))
            sys.exit(1)
