"""Prepare and run the isolated E8 Docker demo, using already built application artifacts."""
import argparse
import base64
import json
import os
import re
import secrets
import shutil
import subprocess
import time
from datetime import datetime, timedelta, timezone
from hashlib import sha256
from ipaddress import ip_network
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
DEMO_TELEGRAM_BOT = 'portfolioTrackerProjbot'
SERVICES = {
    'portfolio-service': 'portfolio', 'market-data-service': 'market',
    'telegram-bot-service': 'telegram', 'broker-sync-service': 'broker',
}
FILES = ('docker-compose.yml', 'docker-compose.dev.yml', 'compose.kafka.yml',
         'docker-compose.kafka-dev.yml', 'infra/e8-demo/compose.yml')
# Compose interpolation must not inherit a developer's real integration settings.
ENV_KEYS = {'PATH', 'PATHEXT', 'SYSTEMROOT', 'WINDIR', 'USERPROFILE', 'HOME', 'APPDATA',
            'LOCALAPPDATA', 'TEMP', 'TMP', 'DOCKER_CONTEXT', 'DOCKER_CONFIG', 'COMSPEC',
            'PROGRAMDATA', 'PROGRAMFILES', 'PROGRAMFILES(X86)', 'PROGRAMW6432', 'HOMEDRIVE', 'HOMEPATH'}


def write(path, content):
    path.write_text(content, encoding='utf-8', newline='\n')


def command(*args, env=None, capture=False, **kw):
    result = subprocess.run(args, cwd=ROOT, env=env, text=True, encoding='utf-8',
                            capture_output=capture, **kw)
    if result.returncode and capture and result.stderr:
        raise RuntimeError(result.stderr.strip())
    result.check_returncode()
    return result.stdout


def stage_frontend(out):
    source = ROOT / 'frontend/dist'
    index = source / 'index.html'
    if not index.is_file():
        raise RuntimeError('Build frontend/dist first')
    template = index.read_text(encoding='utf-8')
    if template.count('</head>') != 1:
        raise RuntimeError('Expected exactly one frontend HTML head')
    dest = out / 'dist'
    shutil.copytree(source, dest, dirs_exist_ok=True, ignore=lambda directory, _: ['index.html'] if Path(directory) == source else [])
    temp = dest / 'index.html.new'
    write(temp, template.replace('</head>', f'  <meta name="portfolio-e8-demo" content="{DEMO_TELEGRAM_BOT}">\n  </head>'))
    temp.replace(dest / 'index.html')


def prepare(out, keytool):
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization as ser
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import pkcs12
    from ipaddress import ip_address

    for folder in ('portfolio', 'broker', 'keys', 'frontend', 'broker-fixture'):
        (out / folder).mkdir()
    for module, name in SERVICES.items():
        jars = []
        for jar in (ROOT / module / 'target').glob(f'{module}-*.jar'):
            with ZipFile(jar) as archive:
                if 'org/springframework/boot/loader/launch/JarLauncher.class' in archive.namelist():
                    jars.append(jar)
        if len(jars) != 1:
            raise RuntimeError(f'Expected exactly one executable JAR for {module}; run Maven package first')
        shutil.copyfile(jars[0], out / (name + '.jar'))
    stage_frontend(out)
    credentials = {role: secrets.token_urlsafe(24) for role in ('portfolio', 'broker', 'keys')}
    for role, password in credentials.items():
        write(out / role / 'pass', password)

    def issue(name, hostname, folder, store=False, pem=False):
        key = ec.generate_private_key(ec.SECP256R1())
        ident = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, name)])
        try:
            host = x509.IPAddress(ip_address(hostname))
        except ValueError:
            host = x509.DNSName(hostname)
        now = datetime.now(timezone.utc)
        from cryptography.hazmat.primitives import hashes
        cert = (x509.CertificateBuilder().subject_name(ident).issuer_name(ident).public_key(key.public_key())
                .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=5))
                .not_valid_after(now + timedelta(days=7)).add_extension(x509.SubjectAlternativeName([host]), False)
                .sign(key, hashes.SHA256()))
        dest = out / folder
        if store:
            (dest / f'{name}.p12').write_bytes(pkcs12.serialize_key_and_certificates(
                name.encode(), key, cert, None, ser.BestAvailableEncryption(credentials[folder].encode())))
        if pem:
            (dest / 'server.pem').write_bytes(cert.public_bytes(ser.Encoding.PEM))
            (dest / 'server.key').write_bytes(key.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8, ser.NoEncryption()))
        return cert.public_bytes(ser.Encoding.DER), key.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)

    portfolio, _ = issue('portfolio', 'portfolio-service', 'portfolio', store=True)
    broker, _ = issue('broker', 'broker-sync-service', 'broker', store=True)
    keys, _ = issue('keys', 'broker-keys', 'keys', store=True)
    _, deposit_pin = issue('deposit', '127.0.0.1', 'broker', store=True)
    _, front_pin = issue('frontend', '127.0.0.1', 'frontend', pem=True)
    issue('sandbox-fixture', 'sandbox-invest-public-api.tbank.ru', 'broker-fixture', pem=True)
    for folder, name, cert in (('portfolio', 'broker', broker), ('broker', 'portfolio', portfolio),
                                ('broker', 'keys', keys), ('keys', 'broker', broker)):
        (out / folder / f'{name}.cer').write_bytes(cert)
    for alias in ('sandbox.v1', 'production.v1'):
        command(keytool, '-genseckey', '-keyalg', 'AES', '-keysize', '256', '-alias', alias, '-storetype', 'PKCS12',
                '-keystore', str(out / 'keys/kek.p12'), '-storepass:file', str(out / 'keys/pass'), capture=True)
    command(keytool, '-importcert', '-noprompt', '-alias', 'sandbox-fixture', '-storetype', 'PKCS12',
            '-keystore', str(out / 'broker/sandbox-trust.p12'), '-storepass', 'changeit', '-file',
            str(out / 'broker-fixture/server.pem'), capture=True)
    authority_password = secrets.token_urlsafe(24)
    write(out / 'portfolio/authority-pass', authority_password)
    write(out / 'authority-grants.sql', f'''BEGIN;
SET LOCAL log_statement = 'none';
CREATE ROLE portfolio_authority LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS PASSWORD '{authority_password}';
REVOKE ALL ON DATABASE authority_demo FROM PUBLIC;
GRANT CONNECT ON DATABASE authority_demo TO portfolio_authority;
GRANT USAGE ON SCHEMA broker_authority TO portfolio_authority;
GRANT SELECT, INSERT, UPDATE ON broker_authority.connection TO portfolio_authority;
GRANT SELECT, INSERT ON broker_authority.read_grant, broker_authority.import_grant TO portfolio_authority;
GRANT SELECT ON broker_authority.continuity_evidence TO portfolio_authority;
COMMIT;
''')
    write(out / 'broker-init.sh', '''#!/usr/bin/env bash
set -eu
psql -X -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \\
    -v runtime_password="$BROKER_RUNTIME_PASSWORD" -v migrator_password="$BROKER_MIGRATOR_PASSWORD" \\
    -f /opt/broker-bootstrap.sql
''')
    render_nginx(out)
    write(out / 'demo.env', '')
    return ','.join(base64.b64encode(sha256(pin).digest()).decode() for pin in (front_pin, deposit_pin))


def render_nginx(out):
    template = (ROOT / 'frontend/nginx.conf.template').read_text(encoding='utf-8')
    assert template.count('    listen 80;') == 1 and template.count('        proxy_set_header Host $http_host;') == 1
    for service, variable in (('portfolio', 'PORTFOLIO_UPSTREAM'), ('market', 'MARKET_DATA_UPSTREAM')):
        original = f'upstream {service}_backend {{ server ${{{variable}}}; }}'
        if template.count(original) != 1:
            raise RuntimeError(f'Update demo upstream rendering for {service}')
        template = template.replace(original, f'upstream {service}_backend {{ '
                                    f'zone {service}_demo 64k; server ${{{variable}}} resolve; }}')
    template = template.replace('    listen 80;', '''    listen 443 ssl;
    ssl_certificate /app/tls/server.pem;
    ssl_certificate_key /app/tls/server.key;
    add_header Content-Security-Policy "default-src 'self'; connect-src 'self' https://127.0.0.1:${E8_DEPOSIT_PORT}; style-src 'self' 'unsafe-inline'; img-src 'self' data:" always;''')
    template = template.replace('        proxy_set_header Host $http_host;', '''        proxy_set_header Host $http_host;
        proxy_set_header Forwarded "";
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header X-Forwarded-Host "";
        proxy_set_header X-Forwarded-Port "";
        proxy_set_header X-Forwarded-Prefix "";''')
    write(out / 'frontend/default.conf.template', template)
    write(out / 'frontend/nginx.conf', '''events {}
http {
    resolver 127.0.0.11 valid=5s ipv6=off;
    include /etc/nginx/mime.types;
    include /etc/nginx/conf.d/*.conf;
}
stream {
    resolver 127.0.0.11 valid=5s ipv6=off;
    upstream deposit_backend {
        zone deposit_demo 64k;
        server broker-sync-service:9443 resolve;
    }
    server {
        listen 9443;
        proxy_pass deposit_backend;
    }
}
''')


def compose(out, state):
    env = {k: v for k, v in os.environ.items() if k.upper() in ENV_KEYS}
    env.update(E8_ARTIFACTS=out.as_posix(), E8_WEB_PORT=str(state['web']), E8_DEPOSIT_PORT=str(state['deposit']),
               E8_NET_PREFIX=state.get('subnet', '10.245.80.0/24').rsplit('.', 1)[0])
    if os.name == 'nt':
        env['MSYS2_ARG_CONV_EXCL'] = '*'
    args = ['docker', 'compose', '--env-file', str(out / 'demo.env'), '-p', state['project'], '--profile', 'dev']
    for path in FILES:
        args += ['-f', path]
    return args, env


def validate(config, state):
    def require(condition, reason):
        if not condition:
            raise RuntimeError('Unsafe E8 demo configuration: ' + reason)

    services = config['services']
    require(set(services) == {'postgres', 'portfolio-service', 'market-cache', 'market-data-service', 'telegram-bot-service',
                              'broker-db', 'authority-db', 'broker-keys', 'broker-sync-service', 'fixtures', 'broker-fixture',
                              'frontend', 'kafka', 'kafka-topics', 'bot-storage'}, 'unexpected service set')
    published = {(name, p['host_ip'], str(p['published']), p['target']) for name, service in services.items()
                 for p in service.get('ports', [])}
    require(published == {('frontend', '127.0.0.1', str(state['web']), 443),
                          ('frontend', '127.0.0.1', str(state['deposit']), 9443)}, 'unexpected published ports')
    require(config['name'] == state['project'], 'unexpected project name')
    for name, service in services.items():
        require(not service.get('privileged'), f'privileged workload {name}')
        if name == 'bot-storage':
            require(service.get('network_mode') == 'none' and not service.get('networks'), 'networked bot storage init')
            continue
        require(not service.get('network_mode'), f'network mode override on {name}')
        if name != 'frontend':
            require(all(config['networks'][net].get('internal', False) for net in service['networks']),
                    f'external network on {name}')
    require(services['telegram-bot-service']['environment']['TELEGRAM_API_BASE_URL'] == 'http://fixtures:8083',
            'Telegram source is not the local fixture')


def wait_for_web(port, certificate):
    import http.client
    import ssl
    tls = ssl.create_default_context(cafile=str(certificate))
    deadline = time.monotonic() + 90
    last = 'no response'
    while time.monotonic() < deadline:
        conn = http.client.HTTPSConnection('127.0.0.1', port, context=tls, timeout=2)
        try:
            conn.request('GET', '/api/auth/csrf')
            code = conn.getresponse().status
            if code == 200:
                return
            last = f'HTTP {code}'
        except ssl.SSLError:
            raise
        except OSError as error:
            last = type(error).__name__
        finally:
            conn.close()
        time.sleep(1)
    raise RuntimeError(f'Demo frontend did not become ready ({last}); inspect compose logs for this project')


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('action', choices=('prepare', 'up', 'ps', 'down', 'open', 'refresh-web'))
    p.add_argument('artifacts', type=Path, help='Dedicated output folder outside the repo')
    p.add_argument('--project', default='portfolio-e8-demo')
    p.add_argument('--web', type=int, default=18484)
    p.add_argument('--deposit', type=int, default=18485)
    p.add_argument('--subnet', type=ip_network, default='10.245.80.0/24', help='Unused private IPv4 /24 for demo networks')
    p.add_argument('--keytool', default='keytool')
    p.add_argument('--chrome')
    args = p.parse_args()
    out = args.artifacts.resolve()
    state_file = out / 'state.json'
    if out.is_relative_to(ROOT):
        p.error('Choose an artifacts folder outside the checkout')
    if args.action == 'prepare':
        if out.exists():
            p.error('Choose a new, empty demo folder that does not yet exist')
        if args.web == args.deposit or not all(1024 <= n <= 65535 for n in (args.web, args.deposit)):
            p.error('Choose two different unprivileged ports')
        if args.subnet.prefixlen != 24 or not any(args.subnet.subnet_of(ip_network(net)) for net in
                                                 ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16') if args.subnet.version == 4):
            p.error('Choose an unused RFC 1918 IPv4 /24')
        out.mkdir(parents=True)
        state = {'project': args.project, 'web': args.web, 'deposit': args.deposit, 'subnet': str(args.subnet)}
    else:
        state = json.loads(state_file.read_text(encoding='utf-8'))
    if not re.fullmatch(r'portfolio-e8-(?:[a-z0-9][a-z0-9-]{0,32})', state['project']):
        p.error('Expected an isolated project name starting with portfolio-e8-')
    if args.action == 'prepare':
        state['spki'] = prepare(out, args.keytool)
        write(state_file, json.dumps(state))
    cli, env = compose(out, state)
    origin = f"https://127.0.0.1:{state['web']}"
    match args.action:
        case 'prepare' | 'up' | 'refresh-web':
            config = json.loads(command(*cli, 'config', '--format', 'json', env=env, capture=True))
            validate(config, state)
            if args.action == 'refresh-web':
                stage_frontend(out)
            elif args.action == 'up':
                endpoint = command('docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}',
                                   env=env, capture=True).strip()
                if not endpoint.startswith(('npipe://', 'unix://')):
                    raise RuntimeError('This demo requires a local Docker Engine')
                command(*cli, 'up', '-d', '--no-build', '--pull', 'never', env=env)
                wait_for_web(state['web'], out / 'frontend/server.pem')
            print(origin)
        case 'open':
            chrome = args.chrome or shutil.which('chrome') or shutil.which('chromium')
            if not chrome:
                p.error('Supply --chrome with the installed browser path')
            # Trust exactly the two demo public keys, only in a separate local profile.
            wait_for_web(state['web'], out / 'frontend/server.pem')
            subprocess.Popen([chrome, f'--user-data-dir={out / "browser-profile"}', '--disable-background-networking',
                              '--no-first-run', '--no-default-browser-check',
                              f'--ignore-certificate-errors-spki-list={state["spki"]}', origin + '/register'],
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        case _:
            command(*cli, args.action, env=env)


if __name__ == '__main__':
    main()
