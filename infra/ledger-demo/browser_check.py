"""Real Chrome against the demo proxy; no API mocking or fallback targets."""
import argparse
import json
from pathlib import Path

from playwright.sync_api import expect, sync_playwright


def check(base, chrome, artifacts):
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=chrome, args=["--disable-background-networking"])
        context = browser.new_context(service_workers="block", viewport={"width": 1100, "height": 800})
        outside = []

        def restrict(route):
            if route.request.url.startswith(base + "/"):
                route.continue_()
            else:
                outside.append(route.request.url)
                route.abort()

        context.route("**/*", restrict)
        page = context.new_page()
        errors, revisions, responses = [], [], []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        page.on("request", lambda req: revisions.append((req.url, req.post_data))
                if req.method == "POST" and req.url.endswith("/revisions") else None)
        page.on("response", lambda rsp: responses.append(rsp.json())
                if rsp.request.method == "POST" and rsp.url.endswith("/revisions") else None)
        page.goto(base + "/journal")
        expect(page.get_by_role("heading", name="Журнал (демо)")).to_be_visible()
        expect(page.get_by_test_id("quantity")).to_have_text("0")
        expect(page.get_by_test_id("cash")).to_have_text("112 RUB")
        expect(page.get_by_test_id("operation")).to_have_count(3)
        page.screenshot(path=str(artifacts / "01-sold.png"))

        page.get_by_role("button", name="Отменить продажу", exact=True).click()
        expect(page.get_by_test_id("quantity")).to_have_text("3")
        expect(page.get_by_test_id("cost")).to_have_text("31 RUB")
        expect(page.get_by_test_id("cash")).to_have_text("69 RUB")
        expect(page.get_by_test_id("revision-count")).to_have_text("1")
        page.screenshot(path=str(artifacts / "02-cancelled.png"))

        page.get_by_role("button", name="Повторить ту же команду").click()
        expect(page.get_by_role("status")).to_have_text("Тот же результат: новой ревизии нет")
        expect(page.get_by_test_id("revision-count")).to_have_text("1")
        expect(page.get_by_test_id("quantity")).to_have_text("3")
        assert len(revisions) == len(responses) == 2, (revisions, responses)
        assert revisions[0] == revisions[1] and responses[0] == responses[1], (revisions, responses)
        assert responses[0]["versionId"] == json.loads(revisions[0][1])["commandId"]

        page.get_by_label("Счёт").select_option(label="Брокерский (синтетический)")
        expect(page.get_by_test_id("quantity")).to_have_text("Неизвестно")
        expect(page.get_by_test_id("gap")).to_have_text("Неподдерживаемое действие по бумаге")
        expect(page.get_by_test_id("operation")).to_have_count(0)
        page.screenshot(path=str(artifacts / "03-incomplete.png"))
        assert not errors and not outside, (errors, outside)
        browser.close()
        return {"revision": responses[0]["versionId"], "identicalPosts": len(revisions),
                "pageErrors": errors, "outOfOrigin": outside}


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("port", type=int)
    cli.add_argument("chrome")
    cli.add_argument("artifacts", type=Path)
    args = cli.parse_args()
    print(json.dumps(check(f"http://127.0.0.1:{args.port}", args.chrome, args.artifacts)))
