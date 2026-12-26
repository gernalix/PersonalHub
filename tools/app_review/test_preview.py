"""Exercise the proposed product interfaces with fictional data, in the public Chrome job."""
import json
import os
from pathlib import Path
import shutil

from playwright.sync_api import sync_playwright

from review_output import emit

BASE = Path(__file__).parent
APPS = {
    "timer": 4, "soldi": 4, "people": 3, "places": 3, "shipments": 3, "substances": 4,
    "notifications": 4, "wordpulse": 4, "sesso": 3,
}
FIRST_TAB_WITH_LIST = {"places": 1, "substances": 1, "wordpulse": 1}
OUT = Path(os.environ["RUNNER_TEMP"]) / "interface-review"
FRAGMENT = (BASE / "anteprime.html").read_text(encoding="utf-8")
if len(FRAGMENT.encode()) >= 1_000_000 or '\\"' in FRAGMENT or "\\n" in FRAGMENT:
    raise ValueError("The embeddable interface must stay below 1 MB and contain literal markup")
DOC = '<!doctype html><html lang="it"><meta charset="utf-8"><meta name="color-scheme" content="light dark"><meta name="viewport" content="width=device-width, initial-scale=1"><style>body{margin:0}</style><body>' + FRAGMENT + "</body></html>"
BROWSER = shutil.which("google-chrome") or shutil.which("chromium-browser") or shutil.which("chromium")
if not BROWSER:
    raise RuntimeError("The hosted Chrome installation is required")


class Review:
    def __init__(self, browser, width, dark=False, coarse=False):
        self.errors = []
        self.visited = set()
        self.page = browser.new_page(viewport={"width": width, "height": 1060},
                                     is_mobile=coarse, has_touch=coarse,
                                     color_scheme="dark" if dark else "light", offline=True)
        self.page.on("pageerror", lambda exc: self.errors.append(str(exc)))
        self.page.on("request", lambda req: self.errors.append("Unexpected outside request") if req.url.startswith(("http:", "https:")) else None)
        self.page.set_default_timeout(3700)
        self.page.set_content(DOC)
        self.phone = self.page.locator(".nv-phone")
        self.page.locator(".nv-bar h1").wait_for()
        self.app = "timer"
        self.check("home")

    def check(self, view=None):
        if self.errors:
            raise AssertionError(self.errors)
        screen = self.phone.get_attribute("data-view")
        if view and screen != view:
            raise AssertionError((self.app, view, screen))
        assert self.phone.get_attribute("data-app") == self.app
        assert self.page.locator(".nv-bar h1").inner_text().strip()
        assert self.page.locator(".nv-content").inner_text().strip()
        self.visited.add((self.app, screen, self.page.locator(".nv-tabs [aria-current]").all_inner_texts().__str__()))
        result = self.page.evaluate("""() => {
            const overflow = [];
            for (const el of document.querySelectorAll('html,body,#nove-app,.nv-rail,.nv-picker,.nv-content,.nv-bar,.nv-tabs,.entry,.pane,.act,.editor,.grow,.chart,.calendar,.filters,.spread,.nv-feedback,.nv-phone .actions,.nv-phone strong,.nv-phone h2')) {
                if (el.clientWidth > 0 && el.scrollWidth > el.clientWidth + 3 && !el.classList.contains('balance')) {
                    overflow.push([el.className || el.nodeName, el.scrollWidth - el.clientWidth]);
                }
            }
            return overflow;
        }""")
        if result:
            raise AssertionError((self.app, screen, "overflow", result))

    def select(self, product):
        if self.page.locator(".nv-small-picker").is_visible():
            self.page.locator(".nv-small-picker").select_option(product)
        else:
            self.page.locator('[data-pick="' + product + '"]').click()
        self.app = product
        self.check("home")

    def action(self, act, view=None):
        target = self.phone.locator('[data-act="' + act + '"]').first
        target.click()
        self.check(view)

    def form(self, values, destination=None):
        for key, value in values.items():
            f = self.page.locator('[name="' + key + '"]')
            if f.evaluate("el=>el.tagName") == "SELECT":
                f.select_option(label=value)
            else:
                f.fill(value)
        self.phone.locator("form .primary[type=submit]").click()
        self.check(destination)

    def capture(self, name):
        self.phone.screenshot(path=OUT / (self.app + "-" + name + ".png"), animations="disabled")

    def screens(self, mobile=False):
        for product, count in APPS.items():
            self.select(product)
            self.action("tab:0")
            assert self.phone.locator(".nv-tabs button").count() == count
            self.capture("02-narrow" if mobile else "01-main")
            for n in range(count):
                self.action("tab:" + str(n), "home")
                assert self.phone.locator("[aria-current=page]").count() == 1
            self.action("tab:" + str(FIRST_TAB_WITH_LIST.get(product, 0)))
            self.phone.locator('button[data-act^="item:"]').first.click()
            self.check("item")
            if not mobile:
                self.capture("03-item")
            self.action("edit", "edit")
            if not mobile:
                self.capture("04-edit")
            self.form({}, "item")
            self.action("remove", "confirm")
            self.action("back", "item")
            self.action("remove", "confirm")
            self.action("accept", "home")
            self.action("undo", "home")
            self.action("tab:0")
            self.action("settings", "settings")
            for view in ("profiles", "local", "backup", "guide", "privacy", "shortcuts", "diagnostics"):
                self.action(view, view)
                self.action("back", "settings")
            self.action("back", "home")
            print("Checked navigation, edit, deletion, undo and settings:", product, flush=True)

    def profiles_and_backups(self):
        self.select("timer")
        self.action("settings")
        self.action("profiles")
        self.action("createProfile")
        self.form({"name": "Blank review"}, "profiles")
        self.action("switch:1")
        self.action("accept", "profiles")
        self.action("back")
        self.action("back")
        assert "Design review" not in self.phone.inner_text()
        self.action("settings")
        self.action("profiles")
        self.action("switch:0")
        self.action("accept")
        self.action("copyProfile")
        self.form({"name": "My test copy"}, "profiles")
        self.action("rename:2")
        self.form({"name": "Personal"}, "profileEdit")
        assert "unique" in self.page.locator(".err").inner_text()
        self.form({"name": "Renamed copy"}, "profiles")
        self.action("deleteProfile:2")
        self.action("accept")
        self.action("rollback")
        self.action("accept")
        assert "Renamed copy" in self.phone.inner_text()
        self.action("back")
        self.action("backup")
        self.action("encrypt", "confirm")
        self.action("back")
        self.action("recipient")
        self.action("sampleKey")
        self.action("folder")
        self.action("accept")
        self.action("backupNow")
        assert "Last verified" in self.phone.inner_text()
        for act in ("raw", "replace", "addInactive", "restore", "importLog"):
            self.action(act, "confirm")
            self.action("accept", "backup")
        self.action("monitor")
        self.action("sampleMonitor")
        self.action("monitorOff")
        self.action("disconnect", "confirm")
        self.action("accept")
        self.action("back")
        self.action("back")
        self.select("soldi")
        self.action("settings")
        self.action("profiles")
        assert "Blank review" not in self.phone.inner_text()
        self.action("back")
        self.action("backup")
        assert "No folder selected" in self.phone.inner_text()
        assert "Add recipient" in self.phone.inner_text()
        self.action("back")
        self.action("back")

    def journeys(self):
        a, f = self.action, self.form
        self.select("timer")
        a("run")
        a("run")
        a("finish")
        a("accept")
        a("undo")
        a("quick:0")
        a("undo")
        a("tab:2")
        a("newChain")
        f({"name": "Small steps"}, "home")
        a("chain:0")
        a("accept")
        a("unlink")
        a("new")
        f({"name": "Review <session>"}, "home")
        assert "Review <session>" in self.phone.inner_text()

        self.select("soldi")
        a("new")
        f({"name": "Train", "amount": "5.45"}, "home")
        assert "5.45" in self.phone.inner_text()
        a("tab:1")
        a("transfer")
        f({"to": "Everyday", "amount": "10.00"}, "transfer")
        f({"to": "Cash"}, "home")
        a("tab:2")
        a("newRepeat")
        f({"name": "Tickets", "amount": "6.55"}, "home")
        a("tab:3")
        a("limit")
        f({"limit": "1500"}, "home")

        self.select("people")
        a("new")
        f({"name": "Sample Name", "phone": "001122"}, "home")
        search = self.phone.locator("[data-search]")
        search.fill("001122")
        assert self.phone.locator(".entry:visible").count() == 1
        self.phone.locator(".entry:visible").click()
        a("favorite")
        a("occasion")
        f({}, "item")
        a("back")
        a("tab:2")
        a("group:0")
        a("back")

        self.select("places")
        a("pin:1")
        a("visit:1")
        a("undo")
        a("new")
        f({"name": "Sample place", "address": "West Street"}, "home")
        a("item:0")
        a("geofence")
        a("mapPlace")

        self.select("shipments")
        a("new")
        f({"name": "Books", "carrier": "Example", "code": "TEST-12345"}, "home")
        a("item:0")
        for _ in range(3):
            a("advance")
        a("undo")
        a("back")

        self.select("substances")
        a("new")
        f({"name": "Test measure", "quantity": "1.5", "stock": "0.5"}, "home")
        a("item:0")
        a("take:0")
        assert "1.5 unit" in self.phone.inner_text() and "zero" in self.phone.inner_text()
        a("adjust")
        f({"quantity": "2"}, "item")
        a("take:0")
        assert "2.5 unit" in self.phone.inner_text()
        a("back")

        self.select("notifications")
        a("new")
        f({"name": "Sample notice", "body": "Fictional message"}, "home")
        a("item:0")
        a("star")
        a("unread")
        a("tab:3")
        a("toggle:previews")
        a("filterSources")
        a("exclude:0")
        a("back")
        a("tab:0")
        assert "Fictional message" not in self.phone.inner_text()

        self.select("wordpulse")
        a("new")
        f({"name": "sunrise"}, "home")
        a("item:0")
        a("trainWord")
        f({"words": "sunrise"}, "corrections")
        assert "100%" in self.phone.inner_text()
        a("tab:3", "home")
        a("tab:2")
        a("reaction")
        a("hit", "trial")
        a("reaction")
        self.phone.locator(".nv-practice.hit").wait_for(timeout=5500)
        a("hit", "trial")
        a("tab:2")

        self.select("sesso")
        assert "Quiet evening" not in self.phone.inner_text()
        a("new")
        self.phone.locator('[name="body"]').fill("Fictional journal entry")
        a("saveDraft")
        a("draft")
        f({}, "home")
        assert "Fictional journal entry" not in self.phone.inner_text()
        a("mask")
        assert "Fictional journal entry" in self.phone.inner_text()
        a("tab:1")
        a("calendar:2026-12-20")
        a("entryOnDate")
        a("back")
        a("back")
        a("month:-1")
        a("month:1")
        a("tab:0")
        self.page.locator("[data-vote=revise]").click()
        self.page.locator(".nv-feedback textarea").fill("Nota di prova")
        self.select("timer")
        self.page.locator("[data-vote=approve]").click()
        self.page.locator(".nv-review").click()
        assert "Nota di prova" in self.page.locator(".nv-summary").inner_text()
        assert "Timer · Mi piace" in self.page.locator(".nv-summary").inner_text()
        self.page.keyboard.press("Escape")
        assert self.page.locator(".nv-summary").is_hidden()
        assert not self.errors, self.errors


def main():
    if os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted" or json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())["repository"]["visibility"] != "public":
        raise RuntimeError("Requires a standard public hosted run")
    OUT.mkdir(exist_ok=True)
    with sync_playwright() as runtime:
        browser = runtime.chromium.launch(executable_path=BROWSER, headless=True, args=["--disable-background-networking"])
        try:
            normal = Review(browser, 736)
            normal.screens()
            narrow = Review(browser, 320, dark=True, coarse=True)
            narrow.screens(mobile=True)
            print(f"Checked {len(normal.visited)} distinct app screens in both conditions", flush=True)
            detail = Review(browser, 716)
            detail.profiles_and_backups()
            detail.journeys()
            print("All 9 synthetic product journeys passed, including profile and backup simulations", flush=True)
        finally:
            browser.close()


if __name__ == "__main__":
    try:
        main()
    finally:
        if os.environ.get("GITHUB_REF") == "refs/heads/task/standalone-settings-20261226" and OUT.is_dir() and list(OUT.glob("*.png")):
            emit("proposal")
