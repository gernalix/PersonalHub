"""Non-mutating check of the installed loopback dashboard, using a disposable browser profile."""
import argparse
import json
import shutil
import sys
from contextlib import closing
from time import perf_counter
from urllib.parse import parse_qs,urlencode,urlsplit
from playwright.sync_api import sync_playwright
from .storage import STATE,connect,current,db_path


def verify(port):
    sha = current()
    origin = f"http://127.0.0.1:{port}"
    base = f"{origin}/s/{sha}/"
    with closing(connect(db_path(STATE,sha))) as db:
        row = db.execute("select uuid from places order by uuid limit 1 offset 35").fetchone()
    if not row:
        raise ValueError("Questa verifica richiede un export con almeno 36 luoghi")
    key = row[0]
    rec = {"table":"places","key":json.dumps([key])}
    external,errors = [],[]
    step = "avvio"
    times = {}
    try:
        executable = (shutil.which("chromium-browser") or shutil.which("google-chrome")
                      or shutil.which("chromium"))
        if not executable:
            raise RuntimeError("Chromium non disponibile")
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=executable)
            page = browser.new_page(viewport={"width":1280,"height":880})
            page.set_default_timeout(6000)
            def guarded(route):
                if urlsplit(route.request.url).netloc!=urlsplit(origin).netloc:
                    external.append(1)
                    return route.abort()
                return route.continue_()
            page.route("**/*",guarded)
            page.on("pageerror",lambda _:errors.append(1))
            def visit(name,params=None):
                nonlocal step
                step = name
                start = perf_counter()
                r = page.goto(base+name+("?"+urlencode(params) if params else ""))
                assert r and r.status==200, "HTTP"
                assert page.locator("#main h1").count(), "missing-heading"
                times[name]=round((perf_counter()-start)*1000)
            for name in ("home","table","technical","schema","anomalies","random","timeline","day","heatmap","compare","query","pivot"):
                visit(name)
            for name in ("record","graph","history"):
                visit(name,rec)
            visit("path",{**rec,"to_table":"places","to_key":rec["key"]})
            visit("search",{"q":key,"table":"places","column":"uuid"})
            assert page.locator(".result").count()==1
            page.locator(".result a").first.click()
            assert key in page.locator("#hit").inner_text()
            assert page.get_by_text("Torna ai risultati",exact=False).count()
            visit("table",{**rec,"sort":"nickname","dir":"desc","column":"uuid","value":key,"cell":"uuid"})
            assert key in page.locator("#hit").inner_text()
            visit("record",rec)
            page.locator('a[href^="/resolve?"]').first.click()
            assert page.get_by_text("Apri il record risolto",exact=False).count()==1
            page.get_by_text("Apri il record risolto",exact=False).click()
            assert json.loads(parse_qs(urlsplit(page.url).query)["key"][0])==[key]
            visit("search",{"q":key,"table":"places"})
            page.locator("#save-search").click()
            visit("saved")
            assert page.locator("#saved li a").count()==1
            page.locator("#saved li a").first.click()
            assert page.locator(".result").count()
            visit("gallery")
            page.locator("main img").first.wait_for(state="visible")
            thumb = page.locator("main img").first
            thumb.scroll_into_view_if_needed()
            assert thumb.evaluate("img => img.decode().then(() => img.naturalWidth > 0)")
            visit("space")
            page.locator("#at-tree button").first.wait_for(state="attached")
            visit("places")
            page.locator("[data-center]").first.click()
            page.locator(".leaflet-popup-content a").first.wait_for(state="visible")
            page.locator("#at-cluster").uncheck()
            page.locator("#at-heat").check()
            page.set_viewport_size({"width":390,"height":844})
            for name in ("home","places","gallery","timeline","pivot","space","table"):
                visit(name)
                if page.evaluate("document.documentElement.scrollWidth>innerWidth+2"):
                    raise AssertionError("mobile-overflow")
            page.locator("#theme").click()
            assert page.locator("html").get_attribute("data-theme") in ("light","dark")
            browser.close()
        assert not errors and not external
    except Exception as err:
        # Playwright exceptions can contain personal keys, URLs or fragments.
        print("FAIL_LOCAL",step,type(err).__name__,
              str(err) if type(err) is AssertionError and str(err) in ("mobile-overflow","HTTP","missing-heading") else "",
              file=sys.stderr)
        return 1
    print("PASS_LOCAL",json.dumps({"view_ms":times,"external_requests":len(external),"javascript_errors":len(errors)}))
    return 0


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--port",type=int,default=8784)
    raise SystemExit(verify(parser.parse_args().port))
