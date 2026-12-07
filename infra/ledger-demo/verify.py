"""Start disposable E2.6 projects, run real browser and restore, and write evidence.

Usage from the repo root: python infra/ledger-demo/verify.py <new-output-dir> <chrome-exe>
The demo JAR and static bundle must already be built; uses no working Compose project.
"""
import argparse
from http.cookies import SimpleCookie
import os
import socket
import hashlib
import json
from pathlib import Path
import subprocess
import time
from urllib.parse import urlencode
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4

from browser_check import check as browser_check

ROOT = Path(__file__).resolve().parents[2]
DB = "portfolio_ledger_demo"
TABLES = (
    "ledger_account", "account_ledger", "ledger_operation", "ledger_instrument_movement",
    "ledger_cash_movement", "ledger_fee", "ledger_manual_operation_revision", "ledger_broker_observation",
    "ledger_broker_decision", "portfolio", "position", "transactions",
)
HTTP = build_opener(ProxyHandler({}))
ENV_NAMES = ("PATH", "PATHEXT", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "HOME", "USERPROFILE",
             "LOCALAPPDATA", "APPDATA", "TEMP", "TMP", "COMSPEC", "DOCKER_HOST", "DOCKER_CONTEXT",
             "ProgramFiles", "ProgramData", "ALLUSERSPROFILE", "CommonProgramFiles")
ENV = {name: value for name in ENV_NAMES if (value := os.getenv(name)) is not None}


def run(*args, data=None, env=None):
    p = subprocess.run(args, cwd=ROOT, input=data, env=ENV if env is None else env, capture_output=True, timeout=100, check=False)
    if p.returncode:
        raise RuntimeError(f"{args[:7]}: exit {p.returncode}\n{p.stderr.decode(errors='replace')}")
    return p.stdout


class Stack:
    def __init__(self, project):
        self.project = project
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            self.local_port = reservation.getsockname()[1]
        self.cookie_name = f"PORTFOLIO_LEDGER_DEMO_{project}_{self.local_port}"
        self.env = ENV | {"LEDGER_DEMO_PORT": str(self.local_port)}
        self.cmd = ("docker", "compose", "--env-file", "infra/ledger-demo/compose.env",
                    "-f", "compose.ledger-demo.yml", "-p", project)

    def compose(self, *args, data=None):
        return run(*self.cmd, *args, data=data, env=self.env)

    def port(self):
        addr, port = self.compose("port", "proxy", "8080").decode().strip().split(":")
        assert addr == "127.0.0.1" and int(port) == self.local_port, (addr, port)
        return int(port)

    def topology(self):
        config = json.loads(self.compose("config", "--format", "json"))
        assert set(config["services"]) == {"db", "portfolio-service", "proxy"}
        mapped = {}
        for service in config["services"]:
            cid = self.compose("ps", "-q", service).decode().strip()
            inspect = json.loads(run("docker", "inspect", cid))[0]
            assert inspect["Config"]["Labels"]["com.docker.compose.project"] == self.project
            mapped[service] = inspect
        isolated = self.project + "_isolated"
        ingress = self.project + "_ingress"
        network = json.loads(run("docker", "network", "inspect", isolated))[0]
        assert network["Internal"] is True
        for service in ("db", "portfolio-service"):
            assert set(mapped[service]["NetworkSettings"]["Networks"]) == {isolated}
            assert not mapped[service]["HostConfig"]["PortBindings"]
        assert set(mapped["proxy"]["NetworkSettings"]["Networks"]) == {isolated, ingress}
        ports = mapped["proxy"]["NetworkSettings"]["Ports"]
        assert ports == {"8080/tcp": [{"HostIp": "127.0.0.1", "HostPort": str(self.port())}]}, ports
        volumes = [mount["Name"] for mount in mapped["db"]["Mounts"] if mount["Type"] == "volume"]
        assert volumes == [self.project + "_database"], volumes
        return {"published": ports, "internal": isolated, "ingress": ingress, "volume": volumes[0]}

    def sql(self, query):
        return self.compose("exec", "-T", "db", "psql", "-X", "-U", "postgres", "-d", DB,
                            "-v", "ON_ERROR_STOP=1", "-Atc", query).decode("utf-8").strip()

    def facts(self):
        fields = ", ".join(f"'{table}', (SELECT COALESCE(jsonb_agg(to_jsonb(r) ORDER BY to_jsonb(r)::text), "
                           f"'[]'::jsonb) FROM {table} r)" for table in TABLES)
        return json.loads(self.sql(f"SELECT json_build_object({fields})"))

    def request(self, path, session=None, *, method="GET", body=None, direct=False, form=False, capture_cookie=False):
        headers = {} if not session else {"Cookie": session}
        if method not in ("GET", "HEAD", "OPTIONS") and session:
            csrf = get(self, "/api/auth/csrf", session)
            headers[csrf["headerName"]] = csrf["token"]
        payload = None
        if body is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded" if form else "application/json"
            payload = urlencode(body) if form else json.dumps(body)
        if direct:
            args = ["exec", "-T", "proxy", "curl", "--silent", "--show-error", "--max-time", "8",
                    "-o", "/dev/null", "-w", "%{http_code}", "-X", method]
            for name, value in headers.items():
                args += ["-H", f"{name}: {value}"]
            if payload is not None:
                args += ["--data", payload]
            return int(self.compose(*args, "http://portfolio-service:8080" + path)), None
        req = Request(f"http://127.0.0.1:{self.port()}" + path, headers=headers,
                      data=payload.encode() if payload is not None else None, method=method)
        try:
            response = HTTP.open(req, timeout=8)
        except HTTPError as exc:
            response = exc
        with response:
            raw = response.read()
            if capture_cookie:
                cookie = SimpleCookie(response.headers.get("Set-Cookie", ""))
                if self.cookie_name not in cookie:
                    return response.status, None
                received = cookie[self.cookie_name]
                assert received["httponly"] and received["samesite"] == "Lax" and not received["secure"]
                return response.status, self.cookie_name + "=" + received.value
            return response.status, json.loads(raw) if response.headers.get_content_type() == "application/json" else None

    def login(self, who="owner"):
        status, anonymous = self.request("/api/auth/csrf", capture_cookie=True)
        assert status == 200 and anonymous, f"demo CSRF: HTTP {status}"
        status, authenticated = self.request("/api/auth/login", anonymous, method="POST", form=True, capture_cookie=True,
                                             body={"email": f"{who}@ledger-demo.invalid", "password": "ledger-demo-only"})
        assert status == 204 and authenticated and anonymous != authenticated, f"demo login: HTTP {status}"
        return authenticated

    def ready(self):
        deadline = time.monotonic() + 70
        while time.monotonic() < deadline:
            try:
                return self.login()
            except (URLError, AssertionError, TimeoutError) as exc:
                last = str(exc)
                time.sleep(1)
        raise RuntimeError(f"Demo not ready: {last}")


def get(stack, path, session):
    status, result = stack.request(path, session)
    assert status == 200 and result is not None, (path, status)
    return result


def readback(stack, session):
    catalog = get(stack, "/api/ledger-demo", session)
    accounts = {acct["mode"]: acct for acct in catalog["accounts"]}
    assert set(accounts) == {"MANUAL", "BROKER"}, accounts.keys()
    manual, broker = accounts["MANUAL"], accounts["BROKER"]
    assert [op["kind"] for op in manual["operations"]] == ["DEPOSIT", "BUY", "SELL"]
    assert broker["operations"] == []
    sale = manual["operations"][-1]
    day = catalog["asOf"]
    instrument = catalog["instrument"]["id"]
    paths = {
        "position": f"/api/ledger-accounts/{manual['id']}/positions/{instrument}?asOf={day}",
        "unknown": f"/api/ledger-accounts/{broker['id']}/positions/{instrument}?asOf={day}",
        "cash": f"/api/ledger-demo/accounts/{manual['id']}/cash",
        "history": f"/api/ledger-accounts/{manual['id']}/operations/{sale['id']}/revisions",
    }
    return {"catalog": catalog, **{key: get(stack, path, session) for key, path in paths.items()}}, paths


def verify(artifacts, chrome):
    suffix = uuid4().hex[:12]
    source = Stack("portfolio-e26-check-" + suffix)
    restored = Stack("portfolio-e26-restore-" + suffix)
    trace = {}
    started = []
    try:
        assert not run("docker", "ps", "-q", "--filter", "label=com.docker.compose.project=portfolio-tracker").strip()
        for stack in (source, restored):
            assert not run("docker", "volume", "ls", "-q", "--filter",
                           "label=com.docker.compose.project=" + stack.project).strip()

        started.append(source)
        source.compose("up", "-d", "--pull", "never")
        session = source.ready()
        trace["cleanProject"] = source.topology()
        steps = {path.name.split("__", 1)[0][1:] for folder in ("migration", "roles")
                 for path in (ROOT / "portfolio-service" / "src" / "main" / "resources" / "db" / folder).glob("V*__*.sql")}
        executed = source.sql("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL")
        assert set(executed.splitlines()) == steps
        before, paths = readback(source, session)
        initial_rows = source.facts()
        assert all(not initial_rows[t] for t in ("portfolio", "position", "transactions"))
        assert len(initial_rows["ledger_operation"]) == 3
        assert before["position"]["quantity"] == "0" and before["position"]["quantityStatus"] == "ESTABLISHED"
        assert before["cash"] == {"RUB": "112"} and before["history"]["revisions"] == []
        assert before["unknown"].get("quantity") is None and before["unknown"]["quantityStatus"] == "PARTIAL_HISTORY"
        assert [x["reason"] for x in before["unknown"]["incompleteness"]] == ["UNSUPPORTED_ACTION"]
        trace["before"] = before

        statuses = {}
        for legacy, payload in (("positions", {"ticker": "DEMO-E26", "quantity": 3, "averagePrice": 10}),
                                ("transactions", {"ticker": "DEMO-E26", "type": "BUY", "quantity": 3, "price": 10})):
            for method in ("POST", "PUT", "DELETE"):
                path = f"/api/portfolios/1/{legacy}" + ("" if method == "POST" else "/1")
                statuses[method + " " + path] = source.request(path, session, method=method,
                                         body=payload if method != "DELETE" else None, direct=True)[0]
        for path in ("/", "/app.js", "/transactions"):
            statuses["GET " + path] = source.request(path, session, direct=True)[0]
        assert set(statuses.values()) == {403}, statuses
        assert source.facts() == initial_rows and readback(source, session)[0] == before
        trace["directDenials"] = statuses
        assert source.request("/transactions")[0] == 404
        assert source.request("/market/quotes/DEMO-E26")[0] == 404
        assert source.request("/api/ledger-demo")[0] == 401
        other = source.login("other")
        foreign = get(source, "/api/ledger-demo", other)
        assert foreign["accounts"] == [] and foreign.get("instrument") is None
        assert source.request("/api/auth/logout", other, method="POST")[0] == 204
        assert source.request("/api/ledger-demo", other)[0] == 401
        other = source.login("other")
        trace["foreignReads"] = {key: source.request(path, other)[0] for key, path in paths.items()}
        assert set(trace["foreignReads"].values()) == {404}, trace["foreignReads"]

        source.compose("stop", "portfolio-service")
        trace["proxyWithoutBackend"] = source.request("/api/ledger-demo")[0]
        # DNS failure/refusal gives 502; a recently removed upstream address can time out (504).
        assert trace["proxyWithoutBackend"] in (502, 504) and source.request("/journal")[0] == 200
        source.compose("up", "-d", "--pull", "never", "--force-recreate", "portfolio-service")
        session = source.ready()
        assert source.facts() == initial_rows and readback(source, session)[0] == before
        trace["seedReplayBeforeCorrection"] = "unchanged"

        trace["browser"] = browser_check(f"http://127.0.0.1:{source.port()}", chrome, artifacts)
        after, _ = readback(source, session)
        rows = source.facts()
        assert after["catalog"] == before["catalog"] and after["unknown"] == before["unknown"]
        assert after["position"]["quantity"] == "3"
        assert after["position"]["basis"]["totalCost"] == {"numerator": "31", "denominator": "1"}
        assert after["cash"] == {"RUB": "69"}
        assert len(after["history"]["revisions"]) == 1 and after["history"]["revisions"][0]["action"] == "CANCEL"
        assert after["history"]["revisions"][0]["versionId"] == trace["browser"]["revision"]
        assert len(rows["ledger_manual_operation_revision"]) == 1
        assert all(rows[t] == initial_rows[t] for t in TABLES if t != "ledger_manual_operation_revision")
        trace["after"] = after
        source.compose("restart", "portfolio-service")
        assert readback(source, source.ready())[0] == after and source.facts() == rows
        trace["seedReplayAfterCorrection"] = "unchanged"

        archive = source.compose("exec", "-T", "db", "pg_dump", "-U", "postgres", "-Fc", DB)
        (artifacts / "ledger-demo.pgdump").write_bytes(archive)
        trace["backupSha256"] = hashlib.sha256(archive).hexdigest()
        started.append(restored)
        restored.compose("up", "-d", "--wait", "--pull", "never", "db")
        restored.compose("exec", "-T", "db", "pg_restore", "-U", "postgres", "-d", DB,
                         "--clean", "--if-exists", "--exit-on-error", data=archive)
        restored.compose("up", "-d", "--pull", "never")
        trace["restoreProject"] = restored.topology()
        assert trace["restoreProject"]["volume"] != trace["cleanProject"]["volume"]
        assert restored.facts() == rows and readback(restored, restored.ready())[0] == after
        trace["restoreMatch"] = list(TABLES) + ["catalog", "position", "unknown", "cash", "history"]
    finally:
        for stack in reversed(started):
            (artifacts / (stack.project + ".log")).write_bytes(stack.compose("logs", "--no-color"))
            stack.compose("down", "--volumes")
            assert not run("docker", "volume", "ls", "-q", "--filter",
                           "label=com.docker.compose.project=" + stack.project).strip()
        (artifacts / "trace.json").write_text(json.dumps(trace, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"cleanProject": source.project, "restoreProject": restored.project,
                      "restoredSlices": len(trace["restoreMatch"]), "proxyWithoutBackend": trace["proxyWithoutBackend"],
                      "idempotentPosts": trace["browser"]["identicalPosts"]}, ensure_ascii=False))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("artifacts", type=Path)
    cli.add_argument("chrome")
    args = cli.parse_args()
    args.artifacts.mkdir(parents=True, exist_ok=False)
    verify(args.artifacts, args.chrome)
