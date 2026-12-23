"""Identity gate for Tailscale Serve. Start only on a private Unix socket."""
import ipaddress
import os
from pathlib import Path

import httpx
import uvicorn
from starlette.datastructures import Headers
from starlette.responses import Response

from .app import application

LOCAL_API = "/run/tailscale/tailscaled.sock"
TAILNETS = (ipaddress.ip_network("100.64.0.0/10"), ipaddress.ip_network("fd7a:115c:a1e0::/48"))


async def node_id(address):
    transport = httpx.AsyncHTTPTransport(uds=LOCAL_API)
    async with httpx.AsyncClient(transport=transport, timeout=2, trust_env=False) as client:
        result = await client.get("http://local-tailscaled.sock/localapi/v0/whois", params={"addr":str(address)})
        result.raise_for_status()
        return result.json()["Node"]["StableID"]


class PixelGate:
    def __init__(self, app, peer_id, authority, lookup=node_id):
        if not peer_id or not authority:
            raise ValueError("Identità e destinazione richieste")
        self.app, self.peer_id, self.authority, self.lookup = app, peer_id, authority, lookup

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        headers = Headers(scope=scope)
        allowed = False
        # Serve overwrites these headers from the actual TLS connection. Only
        # tailscaled and the Fedora user may reach our private socket.
        if (headers.getlist("x-forwarded-proto") == ["https"]
                and headers.getlist("x-forwarded-host") == [self.authority]
                and "tailscale-funnel-request" not in headers
                and len(headers.getlist("x-forwarded-for")) == 1):
            try:
                peer = ipaddress.ip_address(headers["x-forwarded-for"])
                if any(peer in network for network in TAILNETS):
                    allowed = await self.lookup(peer) == self.peer_id
            except (httpx.HTTPError, ValueError, TypeError, KeyError):
                pass
        if not allowed:
            return await Response(status_code=403, headers={"Cache-Control":"no-store"})(scope, receive, send)
        return await self.app(scope, receive, send)


if __name__ == "__main__":
    runtime = Path(os.environ["RUNTIME_DIRECTORY"])
    if runtime.stat().st_mode & 0o077 or runtime.stat().st_uid != os.getuid():
        raise SystemExit("Directory del socket non privata")
    gateway = PixelGate(application(), os.environ["PH_PIXEL_NODE_ID"], os.environ["PH_PIXEL_AUTHORITY"])
    uvicorn.run(gateway, uds=str(runtime/"http.sock"), proxy_headers=False,
                access_log=False, log_level="critical", server_header=False)
