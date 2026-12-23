"""python3 -m explorer.app import PATH | serve [--port 8784]"""
import argparse
import json
import os
import sqlite3
import sys
from contextlib import closing
from urllib.parse import urlencode

import uvicorn
from starlette.applications import Starlette
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.middleware.trustedhost import TrustedHostMiddleware
from starlette.responses import HTMLResponse, RedirectResponse, Response
from starlette.routing import Mount, Route
from starlette.staticfiles import StaticFiles

from .browse import random_page, search, table_page
from .context import Context, HERE, NAMES
from .storage import STATE, connect, current, db_path, install


def application(state=STATE):
    def home(request):
        try:
            sha = current(state)
            db_path(state,sha)
        except (FileNotFoundError,ValueError):
            return HTMLResponse("Importa un export SAF con python3 -m explorer.app import FILE.db",status_code=503)
        page = "resolve" if request.url.path=="/resolve" else "home"
        return RedirectResponse(f"/s/{sha}/{page}" + ("?"+urlencode(dict(request.query_params)) if request.query_params else ""))

    def view(request):
        sha,page = request.path_params["sha"],request.path_params["page"]
        if page not in NAMES and page!="media":
            return Response(status_code=404)
        p = dict(request.query_params)
        if len(p)>50 or any(len(k)>128 or len(v)>20000 for k,v in p.items()):
            return Response(status_code=400)
        try:
            with closing(connect(db_path(state,sha))) as db:
                ctx = Context(state,sha,db,page,p)
                if page=="home":
                    content = ctx.render("home.html")
                elif page=="saved":
                    content = ctx.render("saved.html")
                elif page=="technical":
                    from .technical import inspect
                    content = inspect(ctx,p)
                elif page=="table":
                    content = table_page(ctx,p)
                elif page=="search":
                    content = search(ctx,p)
                elif page=="random":
                    content = random_page(ctx,p)
                elif page in {"places","gallery","media","space"}:
                    from .atlas import handle
                    content = handle(ctx,page,p)
                elif page in {"timeline","day","heatmap","compare","history","query","pivot"}:
                    from .insights import handle
                    content = handle(ctx,page,p)
                else:
                    from .semantics import handle
                    content = handle(ctx,page,p)
                if isinstance(content,tuple):
                    data,mime = content
                    return Response(data,media_type=mime)
                return HTMLResponse(content)
        except FileNotFoundError:
            return HTMLResponse("Snapshot o risorsa assente.",status_code=404)
        except (ValueError,KeyError,TypeError,sqlite3.Error,OverflowError):
            # Embedded values, search terms and SQL parameters must not enter logs or error pages.
            return HTMLResponse("Richiesta non valida o dati indisponibili in questo snapshot.",status_code=400)

    app = Starlette(routes=[Route("/",home),Route("/resolve",home),Route("/s/{sha}/{page}",view),
                            Mount("/static",app=StaticFiles(directory=HERE / "static"))])
    app.add_middleware(TrustedHostMiddleware,allowed_hosts=["127.0.0.1","localhost","[::1]"])

    async def privacy(request,call_next):
        response = await call_next(request)
        response.headers.update({"Cache-Control":"no-store","Referrer-Policy":"no-referrer",
          "X-Content-Type-Options":"nosniff","X-Frame-Options":"DENY",
          "Content-Security-Policy":"default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"})
        return response
    app.add_middleware(BaseHTTPMiddleware, dispatch=privacy)
    return app


def main():
    parser = argparse.ArgumentParser(description="PH Explorer")
    commands = parser.add_subparsers(dest="command",required=True)
    commands.add_parser("import").add_argument("path",type=__import__("pathlib").Path)
    commands.add_parser("index")
    commands.add_parser("serve").add_argument("--port",type=int,default=8784)
    args = parser.parse_args()
    os.umask(0o077)
    if args.command=="import":
        try:
            sha,meta = install(args.path)
        except (OSError,ValueError,sqlite3.Error) as err:
            parser.exit(1,"Importazione rifiutata · "+type(err).__name__+"\n")
        print(sha[:12],json.dumps(meta),flush=True)
        from .search_index import build
        try:
            build(STATE,sha)
        except (OSError,sqlite3.Error):
            print("Snapshot importato. La ricerca usa la scansione diretta perché l’indice non è disponibile.",
                  file=sys.stderr)
    elif args.command=="index":
        from .search_index import build
        build(STATE,current(STATE))
    else:
        uvicorn.run(application(),host="127.0.0.1",port=args.port,access_log=False,log_level="critical",
                    proxy_headers=False,server_header=False)


if __name__=="__main__":
    main()
