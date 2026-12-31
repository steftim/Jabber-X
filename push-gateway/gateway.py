#!/usr/bin/env python3
"""XEP-0357 push gateway for UnifiedPush: an external XMPP component (XEP-0114).

The XMPP server publishes a notification to this component, the gateway sends an empty Web Push message (RFC 8030,
encrypted per RFC 8291) to the endpoint of the phone. The endpoint and the key come in the `node`, base64url JSON
{"endpoint", "p256dh", "auth"}, so nothing is stored here and no text, sender or address is ever forwarded.
"""
import asyncio, base64, ipaddress, json, logging, os, socket, sys, time
from urllib.parse import urlsplit

import aiohttp, http_ece
from aiohttp.abc import AbstractResolver
from aiohttp.resolver import DefaultResolver
from cryptography.hazmat.primitives.asymmetric import ec
from slixmpp import ComponentXMPP
from slixmpp.xmlstream import ET
from slixmpp.xmlstream.handler import CoroutineCallback
from slixmpp.xmlstream.matcher import MatchXPath

PUBSUB, PUSH, DISCO = "http://jabber.org/protocol/pubsub", "urn:xmpp:push:0", "http://jabber.org/protocol/disco#info"
STANZAS = "urn:ietf:params:xml:ns:xmpp-stanzas"
log = logging.getLogger("gateway")


class Refused(Exception):
    """The condition of the stanza error, and its type."""
    def __init__(self, condition, kind="cancel"):
        super().__init__(condition)
        self.condition, self.kind = condition, kind


def unbase64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def is_public(address):
    ip = ipaddress.ip_address(address)
    ip = getattr(ip, "ipv4_mapped", None) or ip
    return ip.is_global and not ip.is_multicast


class PublicResolver(AbstractResolver):
    """Keeps the gateway from being used to reach the internal network of the server."""
    def __init__(self): self.resolver = DefaultResolver()

    async def resolve(self, host, port=0, family=socket.AF_INET):
        found = [a for a in await self.resolver.resolve(host, port, family) if is_public(a["host"])]
        if not found: raise OSError(f"{host} has no public address")
        return found

    async def close(self): await self.resolver.close()


class Sender:
    def __init__(self, allow_private=False, interval=2.0):
        self.allow_private, self.interval = allow_private, interval
        self.last, self.waiting, self.session = {}, {}, None

    def parse(self, node):
        try:
            data = json.loads(unbase64(node))
            url, key, auth = data["endpoint"], unbase64(data["p256dh"]), unbase64(data["auth"])
            parts = urlsplit(url)
            host, _ = parts.hostname, parts.port
            ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), key)
        except (ValueError, KeyError, TypeError, AttributeError):
            raise Refused("item-not-found") from None
        if len(url) > 1000 or len(auth) != 16 or not host: raise Refused("item-not-found")
        if not self.allow_private:
            if parts.scheme != "https": raise Refused("not-acceptable")
            try: public = is_public(host)
            except ValueError: public = True  # a name: checked by the resolver
            if not public: raise Refused("not-acceptable")
        elif parts.scheme not in ("http", "https"): raise Refused("not-acceptable")
        return url, key, auth

    async def push(self, node):
        """One request per endpoint and interval; what comes in between is covered by one more at its end and shares its result."""
        target = self.parse(node)
        url, now = target[0], time.monotonic()
        if url in self.waiting: return await asyncio.shield(self.waiting[url])
        delay = self.last.get(url, -self.interval) + self.interval - now
        if delay > 0:
            self.waiting[url] = asyncio.ensure_future(self.later(delay, target))
            return await asyncio.shield(self.waiting[url])
        await self.send(*target)

    async def later(self, delay, target):
        await asyncio.sleep(delay)
        del self.waiting[target[0]]
        await self.send(*target)

    async def send(self, url, key, auth):
        now = time.monotonic()
        # Oldest first, since every push moves its endpoint to the end
        self.last.pop(url, None)
        self.last[url] = now
        while now - self.last[first := next(iter(self.last))] >= self.interval and first != url: del self.last[first]
        body = http_ece.encrypt(b"{}", private_key=ec.generate_private_key(ec.SECP256R1()), dh=key, auth_secret=auth, version="aes128gcm")
        if self.session is None:
            connector = None if self.allow_private else aiohttp.TCPConnector(resolver=PublicResolver())
            self.session = aiohttp.ClientSession(connector=connector, timeout=aiohttp.ClientTimeout(total=15))
        headers = {"TTL": "86400", "Urgency": "high", "Content-Encoding": "aes128gcm", "Content-Type": "application/octet-stream"}
        try:
            async with self.session.post(url, data=body, headers=headers, allow_redirects=False) as r: status = r.status
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
            log.warning("%s: %s", urlsplit(url).hostname, type(e).__name__)
            raise Refused("remote-server-timeout", "wait") from None
        log.info("%s: %s", urlsplit(url).hostname, status)
        if status in (404, 410): raise Refused("item-not-found")
        if not 200 <= status < 300: raise Refused("service-unavailable", "wait")


class Gateway(ComponentXMPP):
    def __init__(self, jid, secret, host, port, sender, allowed):
        super().__init__(jid, secret, host, port)
        self.sender, self.allowed = sender, allowed
        self.register_handler(CoroutineCallback("iq", MatchXPath("{jabber:component:accept}iq"), self.on_iq))
        self.add_event_handler("session_start", lambda _: log.info("connected as %s", jid))

    async def on_iq(self, iq):
        if iq["type"] not in ("get", "set"): return
        try: payload = await self.answer(iq)
        except Refused as e:
            payload = ET.Element("{jabber:component:accept}error", {"type": e.kind})
            ET.SubElement(payload, f"{{{STANZAS}}}{e.condition}")
            reply = self.make_iq(id=iq["id"], ito=iq["from"], ifrom=iq["to"], itype="error")
        else: reply = self.make_iq(id=iq["id"], ito=iq["from"], ifrom=iq["to"], itype="result")
        if payload is not None: reply.xml.append(payload)
        reply.send()

    async def answer(self, iq):
        if iq["type"] == "get" and iq.xml.find(f"{{{DISCO}}}query") is not None:
            query = ET.Element(f"{{{DISCO}}}query")
            ET.SubElement(query, f"{{{DISCO}}}identity", {"category": "pubsub", "type": "push", "name": "UnifiedPush gateway"})
            for feature in (DISCO, PUSH): ET.SubElement(query, f"{{{DISCO}}}feature", {"var": feature})
            return query
        publish = iq.xml.find(f"{{{PUBSUB}}}pubsub/{{{PUBSUB}}}publish")
        if iq["type"] != "set" or publish is None: raise Refused("service-unavailable")
        if self.allowed and iq["from"].domain not in self.allowed: raise Refused("forbidden", "auth")
        await self.sender.push(publish.get("node", ""))


def main():
    env = os.environ
    logging.basicConfig(level=env.get("LOG_LEVEL", "INFO"), format="%(levelname)s %(name)s: %(message)s")
    missing = [n for n in ("COMPONENT_JID", "COMPONENT_SECRET") if not env.get(n)]
    if missing: sys.exit("set " + ", ".join(missing))
    asyncio.set_event_loop(asyncio.new_event_loop())
    gateway = Gateway(env["COMPONENT_JID"], env["COMPONENT_SECRET"], env.get("XMPP_HOST", "127.0.0.1"), int(env.get("XMPP_PORT", "5347")),
                      Sender(env.get("ALLOW_PRIVATE") == "1"), set(env.get("ALLOWED_DOMAINS", "").split()))
    gateway.connect()
    asyncio.get_event_loop().run_forever()


if __name__ == "__main__": main()
