"""Exercise the proposed product interfaces with fictional data, in the public Chrome job."""
import json
import os
from pathlib import Path
import shutil

from playwright.sync_api import sync_playwright

from review_output import emit

BASE = Path(__file__).parent
APPS = {
    "timer": 5, "soldi": 5, "people": 4, "places": 4, "shipments": 4, "substances": 5,
    "notifications": 5, "wordpulse": 5, "sesso": 4,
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
        self.visited.add((self.app, screen, self.page.locator(".nv-bar h1").inner_text(), self.page.locator(".nv-tabs [aria-current]").all_inner_texts().__str__()))
        result = self.page.evaluate("""() => {
            const overflow = [];
            for (const el of document.querySelectorAll('html,body,#nove-app,.nv-rail,.nv-picker,.nv-content,.nv-bar,.nv-tabs,.nv-tabs button,.entry,.pane,.act,.editor,.pair,.paper,.tag-cloud,.grow,.chart,.calendar,.filters,.spread,.nv-feedback,.nv-phone .actions,.nv-phone strong,.nv-phone h2')) {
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
            routes = self.phone.locator('[data-act^="extra:"]').evaluate_all("els=>els.map(el=>el.dataset.act)")
            assert len(routes) >= 3, (product, routes)
            if product == "timer":
                assert "extra:periods" not in routes and "extra:timerAlerts" not in routes
            for route in routes:
                self.action(route, "extra")
                assert self.phone.locator(".nv-content").inner_text().strip() != "undefined", (product, route)
                self.action("back", "home")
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

    def banking(self, capture=False):
        a = self.action
        self.select("soldi")
        a("tab:0")
        a("banks", "banks")
        assert "Bank access is off" in self.phone.inner_text()
        if capture:
            self.capture("05-banks")
        a("bankConnect", "confirm")
        a("back", "banks")
        a("bankConnect")
        a("accept", "banks")
        switch = self.phone.locator('[data-act="bankAuto"]')
        assert switch.get_attribute("aria-checked") == "false"
        a("bankAuto", "confirm")
        a("accept", "banks")
        assert switch.get_attribute("aria-checked") == "true"
        assert not self.phone.locator('[data-act="bankNow"]').count()
        assert "2 banks" in self.phone.inner_text() and "Next eligible check" in self.phone.inner_text()
        assert self.phone.locator('[data-act^="bankAccount:"]').count() == 2
        a("hide")
        if capture:
            self.capture("06-automatic")
        a("bankAccount:1", "bankAccount")
        assert "DKK" in self.phone.inner_text()
        assert not self.phone.locator('[data-act="bankMap"]').count()
        a("back")
        a("bankAccount:0")
        a("bankMap")
        a("bankMatch:0")
        assert "Difference" in self.phone.inner_text()
        if capture:
            self.capture("07-mapping")
        a("bankHistory:0")
        a("bankStatus:2")
        a("bankMovement:0:0")
        assert not self.phone.locator('[data-act="bankImport"]').count()
        a("back")
        a("bankStatus:1")
        a("bankMovement:0:2")
        a("bankImport")
        a("accept")
        assert "Matches one local entry" in self.phone.inner_text()
        a("undo")
        a("back")
        a("back")
        a("back")
        a("bankHistory")
        if capture:
            self.capture("08-movements")
        search = self.phone.locator("[data-search]")
        search.fill("Metro pass")
        assert self.phone.locator(".entry:visible").count() == 1
        a("back")
        a("bankAuto")
        a("bankDisconnect")
        a("accept")
        assert "Offline copy" in self.phone.inner_text()
        a("bankClear")
        a("accept")
        assert not self.phone.locator('[data-act^="bankAccount:"]').count()
        a("back")
        a("settings")
        a("banks")
        a("back")
        a("back")

    def additional_tools(self):
        a, f = self.action, self.form

        def more(product, route):
            self.select(product)
            a(f"tab:{APPS[product]-1}")
            a("extra:" + route, "extra")

        more("timer", "random")
        f({"lo": "8", "hi": "6"}, "extra")
        assert "at least" in self.phone.locator(".err").inner_text()
        f({"lo": "8", "hi": "8"})
        a("more:reveal")
        assert "8 min" in self.phone.inner_text()
        a("back")
        a("extra:eventKit")
        self.phone.locator('[name="check0"]').check()
        self.phone.locator('[name="check1"]').check()
        f({"name": "First group"})
        a("more:macro:0")
        a("undo")
        a("back")
        a("extra:widgets")
        a("quick:0")
        a("undo")
        a("shortcuts", "shortcuts")
        print("Timer groups and widget passed", flush=True)

        more("soldi", "receipt")
        a("more:attach:0")
        a("more:takePhoto")
        assert "Remove photo" in self.phone.inner_text()
        a("hide")
        self.capture("11-photo")
        a("more:removePhoto")
        a("accept")
        a("back")
        a("more:scan")
        self.capture("12-scan")
        f({"total": "13.25"}, "home")
        assert self.phone.locator('[data-act^="item:"]').count() == 7
        a("item:0")
        assert "Pears" in self.phone.inner_text() and "13.25" in self.phone.inner_text()
        a("back")
        a("tab:4")
        a("extra:assets")
        assert "Sourdough" in self.phone.inner_text()
        a("back")
        a("extra:cards")
        f({"name": "Example card", "digits": "0123"})
        a("more:card:1")
        assert "Paused" in self.phone.inner_text()
        a("back")
        a("extra:fx")
        f({"fee": "5", "rate": "1.25"})
        assert "118.75" in self.phone.inner_text()
        a("back")
        a("extra:mailReview")
        a("more:match:2")
        a("more:unmatch:2")
        a("back")
        a("extra:moneyAlerts")
        f({"name": "Example"})
        a("more:stopAlert:0")
        print("Soldi photo-only, receipt, one posting, card, quote, mail and reminder passed", flush=True)

        more("people", "plans")
        f({"name": "Project"})
        a("more:plan:0")
        a("back")
        a("extra:savedQuery")
        f({"name": "Ada"})
        a("more:query:0")
        a("item:0", "item")
        more("places", "visitLog")
        f({"until": "2026-12-19T13:00"})
        assert "order" in self.phone.locator(".err").inner_text()
        f({"until": "2026-12-19T15:15"})
        assert "75 min" in self.phone.inner_text()
        a("hide")
        self.capture("05-visit")
        a("back")
        a("extra:boundaries")
        a("toggle:overlap")
        assert self.phone.locator('[data-act="toggle:overlap"]').get_attribute("aria-checked") == "false"
        more("shipments", "pickup")
        f({"mode": "On"})
        assert "Reminder ·" in self.phone.inner_text()
        a("back")
        a("extra:orders")
        f({"name": "Office"})
        a("back")
        a("extra:parcelImport")
        f({}, "home")
        assert "Reading light" in self.phone.inner_text()
        print("Contacts, past visits and order controls passed", flush=True)

        more("substances", "prescription")
        f({"count": "4"})
        assert "4 remaining" in self.phone.inner_text()
        a("back")
        a("extra:adjustments")
        a("more:stock:1")
        f({"quantity": "3", "reason": "Test"})
        assert "8 → 11" in self.phone.inner_text()
        a("undo")
        a("back")
        a("extra:bundles")
        self.phone.locator('[name="check0"]').check()
        self.phone.locator('[name="check1"]').check()
        f({"name": "Example pair"})
        a("more:bundle:0")
        a("accept")
        a("undo")
        a("back")
        a("tab:1")
        assert "21 left" in self.phone.inner_text() and "8 left" in self.phone.inner_text()
        more("notifications", "threads")
        a("back")
        a("tab:3")
        a("toggle:previews")
        a("tab:4")
        for route in ("threads", "sourceLog"):
            a("extra:" + route)
            assert "Studio team" not in self.phone.inner_text()
            a("back")
        print("Stock group, undo, and hidden notification text passed", flush=True)

        more("wordpulse", "wordsBySession")
        a("practice")
        f({"words": "small sample"}, "corrections")
        a("tab:3", "home")
        a("tab:4")
        a("extra:wordsBySession")
        f({"goal": "small sample", "words": "small sample"})
        assert "100%" in self.phone.inner_text()
        a("back")
        a("extra:sleep")
        a("more:sleep")
        a("accept")
        assert "7 h 38" in self.phone.inner_text()
        a("more:sleep")
        more("sesso", "journalDraft")
        a("new")
        f({"when": "2026-12-20T14:00", "until": "2026-12-20T13:00"})
        assert "end" in self.phone.locator(".err").inner_text()
        self.phone.locator(".nv-optional summary").click()
        f({"until": "2026-12-20T14:45", "rating": "8", "group": "Yes", "groupDetail": "Example"}, "home")
        a("tab:3")
        a("extra:intimacy")
        assert "Average rating" not in self.phone.inner_text()
        a("mask")
        assert "8.0 / 10" in self.phone.inner_text()
        a("back")
        a("tab:0")
        a("item:1")
        a("edit")
        stamp = self.phone.locator("[name=when]").get_attribute("data-epoch-ms")
        assert int(stamp) % 60000 == 17243
        f({"mood": "Calm"}, "item")
        a("edit")
        assert stamp == self.phone.locator("[name=when]").get_attribute("data-epoch-ms")
        print("Session editing, discreet mode, conditional details and epoch precision passed", flush=True)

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
        a("custom")
        f({"dose": "0"}, "custom")
        assert "positive" in self.phone.inner_text()
        f({"dose": "3,5"}, "item")
        a("back")
        a("tab:2")
        assert "3.5 units" in self.phone.inner_text()
        a("intakeEdit:0:0")
        field = self.phone.locator('[name="when"]')
        previous = field.get_attribute("data-epoch-ms")
        f({}, "home")
        a("intakeEdit:0:0")
        assert field.get_attribute("data-epoch-ms") == previous
        f({"dose": "1.25"}, "home")
        a("intakeEdit:0:0")
        a("deleteIntake")
        a("accept", "home")
        a("undo")
        a("intakeEdit:0:0")
        assert "1.25" == self.phone.locator('[name="dose"]').input_value()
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


def review_gallery(browser, width, dark=False):
    """Test the personal review shell using offline placeholder image URLs, never a bank session."""
    import re
    mock = re.sub(r'^  if\(window.openai\?\.sendFollowUpMessage\).*?$\n  else ', "  ", FRAGMENT, flags=re.MULTILINE)
    mock = mock.replace('window.openai?.sendFollowUpMessage?"Invia il giudizio in chat":', "")
    assert "sendFollowUpMessage" not in mock
    template = (BASE / "review.html").read_text(encoding="utf-8")
    page = browser.new_page(viewport={"width": width, "height": 996}, offline=True,
                            is_mobile=width < 400, has_touch=width < 400,
                            color_scheme="dark" if dark else "light")
    errors = []
    page.on("pageerror", lambda exc: errors.append(str(exc)))
    page.on("request", lambda req: errors.append("Unexpected outside request") if req.url.startswith(("http:", "https:")) else None)
    page.set_default_timeout(3700)
    page.set_content(template.replace("<!-- PROTOTYPES -->", mock))

    def fitting():
        assert not errors, errors
        overflow = page.evaluate("""() => [...document.querySelectorAll('html,body,#studio,.studio-inner,.studio-nav,main,.studio-page,.studio-note,.nv-content,.nv-phone,.screen-menu,.shot-frame,.audit-box,.review-list button,.review-heading,.study,.study figure,.study figcaption')]
            .filter(el => el.clientWidth && el.scrollWidth > el.clientWidth+3).map(el=>[el.id||el.className,el.clientWidth,el.scrollWidth])""")
        assert not overflow, (width, overflow)

    fitting()
    page.locator("#theme").click()
    page.locator("#theme").click()
    page.locator('[data-section="audit"]').click()
    fitting()
    assert page.locator(".review-list button").count() == len(APPS)
    for product in APPS:
        page.locator("#walkthrough").select_option(product)
        assert page.locator("#observations img").count() >= 4
        assert f"proposal/{product}-" in page.locator("#observations img").first.get_attribute("src")
        fitting()
        page.locator('[data-open="' + product + '"]').click()
        assert page.locator(".nv-phone").get_attribute("data-app") == product
        assert product in page.locator("#review-notes .overline").inner_text().lower()
        page.locator('[data-visit="flow"]').click()
        fitting()
        if product == "soldi":
            assert page.locator(".nv-phone").get_attribute("data-view") == "banks"
        page.locator('[data-visit="native"]').click()
        assert page.locator("#shot").get_attribute("src") == f"android/{product}-01-settings.webp"
        fitting()
        page.locator("#next").click()
        expected = "soldi-17-banks" if product == "soldi" else product + "-22-narrow"
        assert expected in page.locator("#shot").get_attribute("src")
        if product == "soldi":
            assert page.locator("#shots button").count() == 24
            page.keyboard.press("ArrowRight")
            assert "soldi-20-consent" in page.locator("#shot").get_attribute("src")
        page.locator("#prev").click()
        index = 16 if product == "soldi" else 11
        if width < 400:
            page.locator("#mini-shots").select_option(str(index))
        else:
            page.locator(f'[data-shot="{index}"]').click()
        assert f"{product}-23-verified" in page.locator("#shot").get_attribute("src")
        fitting()
        page.locator('[data-visit="prototype"]').click()
        assert page.locator(".nv-phone").get_attribute("data-app") == product
        page.locator('[data-section="audit"]').click()
    page.locator('[data-open="soldi"]').click()
    page.locator('[data-visit="flow"]').click()
    page.locator('.nv-phone [data-act="bankConnect"]').click()
    page.locator('.nv-phone [data-act="accept"]').click()
    page.locator('.nv-phone [data-act="bankAuto"]').click()
    page.locator('.nv-phone [data-act="accept"]').click()
    page.locator('.nv-phone [data-act="hide"]').click()
    fitting()
    page.screenshot(path=OUT / ("soldi-10-mobile.png" if width < 400 else "soldi-09-studio.png"),
                    animations="disabled")
    page.locator('[data-visit="scontrini"]').click()
    assert "Receipt photos" == page.locator(".nv-bar h1").inner_text()
    fitting()
    page.locator('[data-section="audit"]').click()
    page.locator('[data-open="places"]').click()
    page.locator('[data-visit="visite"]').click()
    assert "Add a past visit" == page.locator(".nv-bar h1").inner_text()
    fitting()
    page.close()
    print(f"Review gallery passed at {width}px", flush=True)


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
            normal.banking(capture=True)
            narrow.banking()
            print("Bank connection, consent, rate limit, matching and offline review passed", flush=True)
            detail = Review(browser, 716)
            detail.profiles_and_backups()
            detail.journeys()
            print("All 9 synthetic product journeys passed, including profile and backup simulations", flush=True)
            Review(browser, 320, dark=True, coarse=True).additional_tools()
            review_gallery(browser, 1240)
            review_gallery(browser, 320, dark=True)
        finally:
            browser.close()


if __name__ == "__main__":
    try:
        main()
    finally:
        if os.environ.get("GITHUB_REF") == "refs/heads/task/standalone-settings-20261226" and OUT.is_dir() and list(OUT.glob("*.png")):
            emit("proposal")
