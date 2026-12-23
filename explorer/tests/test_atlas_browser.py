"""Exercise the actual local Leaflet/D3 distributions without a running service."""
import mimetypes
import shutil
import unittest
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urlsplit

from jinja2 import ChoiceLoader, DictLoader, Environment, FileSystemLoader, select_autoescape

try:
    from playwright.sync_api import sync_playwright
except ImportError:
    sync_playwright = None

BASE = Path(__file__).resolve().parents[1]
FALLBACK = """<html><head><meta charset="utf-8">{% block head %}{% endblock %}</head><body>{% block content %}{% endblock %}{% block scripts %}{% endblock %}</body></html>"""
BROWSER = shutil.which("chromium-browser") or shutil.which("google-chrome") or shutil.which("chromium")


@unittest.skipUnless(sync_playwright and BROWSER, "Chromium/Playwright non disponibili")
class AtlasBrowserTest(unittest.TestCase):
    def test_offline_map_popup_cluster_heat_playback_and_treemap(self):
        env = Environment(loader=ChoiceLoader([FileSystemLoader(BASE/"templates"), DictLoader({"base.html": FALLBACK})]),
                          autoescape=select_autoescape())
        ctx = SimpleNamespace(schema={}, url=lambda page, **p: "/"+page, snap="a"*64,meta={"schema":28})
        markers = [dict(name="Piazza <A>",lat=45.1,lon=10.3,tags=["Parco"],count=2,previous=1,status="Visite",
                        incomplete=0,last="01/01/2025",address="A",archived=False,visits="/visite",row="/riga",
                        gallery="/galleria",url="/luogo",transactions="/transazioni")]
        markers.append(markers[0] | dict(name="Stazione", lat=45.101, lon=10.303, count=1))
        def render(template, page, **kw):
            return env.get_template(template).render(ctx=ctx, page=page, names={}, p={}, **kw)
        pages = {"/places": render("atlas_places.html", "places",markers=markers, ranked=[0,1],route=[[1,0],[2,1]],unmapped=[],
                                   available=True,available_places=True,categories=["Parco"],compare=True),
                 "/space": render("atlas_space.html","space", physical=[dict(name="t",size=4096,group="Tabelle",unused=100)],
                                  logical=[dict(name="t",size=60,group="BLOB")],size=str,db_size=4096)}
        network = []
        errors = []
        with sync_playwright() as runtime:
            browser = runtime.chromium.launch(executable_path=BROWSER, headless=True, args=["--disable-background-networking"])
            try:
                page = browser.new_page(viewport={"width":390,"height":820}, color_scheme="dark")
                def intercept(route):
                    u = urlsplit(route.request.url)
                    if u.netloc != "ph.local":
                        network.append(u.netloc)
                        route.abort()
                    elif u.path.startswith("/static/"):
                        f = BASE/u.path.lstrip("/")
                        if f.is_file():
                            route.fulfill(body=f.read_bytes(), content_type=mimetypes.guess_type(f.name)[0] or "application/octet-stream")
                        else:
                            route.fulfill(status=404)
                    else:
                        route.fulfill(body=pages[u.path],content_type="text/html",headers={
                            "Content-Security-Policy": "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; object-src 'none'"})
                page.route("**/*",intercept)
                page.on("pageerror",lambda error: errors.append(type(error).__name__ + ": " + str(error)))
                page.goto("http://ph.local/places")
                page.locator(".at-cluster").first.wait_for()
                page.locator("#at-find").fill("Stazione")
                page.locator("#at-go").click()
                page.locator(".at-popup").wait_for()
                self.assertIn("Stazione",page.locator(".at-popup").inner_text())
                self.assertEqual(page.locator(".at-popup a").count(),5)
                page.locator("#at-cluster").uncheck()
                page.locator("#at-heat").check()
                self.assertEqual(page.locator(".at-marker").count(),2)
                self.assertGreaterEqual(page.locator(".leaflet-heatmap-layer").count(),1)
                page.locator("#at-sequence summary").click()
                page.locator("#at-play").click()
                page.locator("#at-time").filter(has_text="Stazione").wait_for()
                self.assertIn("Stazione",page.locator("#at-time").inner_text())
                page.goto("http://ph.local/space")
                page.locator("#at-tree button").first.click()
                self.assertIn("4096",page.locator("#at-selection").inner_text().replace(".", ""))
                page.locator("#at-measure").select_option("logical")
                page.locator("#at-tree button").first.click()
                self.assertIn("60 byte",page.locator("#at-selection").inner_text())
                self.assertEqual(network,[])
                self.assertEqual(errors,[])
            finally:
                browser.close()


if __name__ == "__main__":
    unittest.main()
