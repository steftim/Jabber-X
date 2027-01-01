"""python3 -m unittest test_gateway"""
import asyncio, base64, json, os, unittest
import http_ece
from aiohttp import web
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from slixmpp.xmlstream import ET
from gateway import DISCO, PUBSUB, PUSH, STANZAS, Gateway, PublicResolver, Refused, Sender, is_public

b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()


class GatewayTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.got, self.status = [], 201
        async def post(request):
            self.got.append((dict(request.headers), await request.read()))
            return web.Response(status=self.status)
        app = web.Application(); app.router.add_post("/up", post)
        self.runner = web.AppRunner(app); await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0); await site.start()
        self.url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}/up"
        self.key, self.auth = ec.generate_private_key(ec.SECP256R1()), os.urandom(16)
        self.sender = Sender(allow_private=True, interval=0.2)

    async def asyncTearDown(self):
        if self.sender.session: await self.sender.session.close()
        await self.runner.cleanup()

    def node(self, url=None, **change):
        public = self.key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        return b64(json.dumps({"endpoint": url or self.url, "p256dh": b64(public), "auth": b64(self.auth), **change}).encode())

    async def refused(self, sender, node):
        with self.assertRaises(Refused) as e: await sender.push(node)
        return e.exception.condition

    async def test_phone_can_decrypt(self):
        await self.sender.push(self.node())
        headers, body = self.got[0]
        self.assertEqual(headers["Content-Encoding"], "aes128gcm"); self.assertIn("TTL", headers)
        self.assertEqual(http_ece.decrypt(body, private_key=self.key, auth_secret=self.auth, version="aes128gcm"), b"{}")

    async def test_burst_is_merged(self):
        await self.sender.push(self.node())
        burst = asyncio.gather(*(self.sender.push(self.node()) for _ in range(9)))
        await asyncio.sleep(0)
        self.assertEqual(len(self.got), 1)
        await burst
        self.assertEqual(len(self.got), 2)

    async def test_delayed_refusal_reaches_everyone(self):
        await self.sender.push(self.node())
        self.status = 410
        results = await asyncio.gather(*(self.sender.push(self.node()) for _ in range(3)), return_exceptions=True)
        self.assertEqual([r.condition for r in results], ["item-not-found"] * 3)
        self.assertEqual(len(self.got), 2)
        self.assertFalse(self.sender.waiting)

    async def test_old_endpoints_are_forgotten(self):
        sender = Sender(allow_private=True, interval=0.05)
        try:
            for i in range(5): await sender.push(self.node(f"{self.url}?{i}"))
            await asyncio.sleep(0.1)
            await sender.push(self.node())
            self.assertEqual(list(sender.last), [self.url])
        finally: await sender.session.close()

    async def test_gone(self):
        self.status = 410
        self.assertEqual(await self.refused(self.sender, self.node()), "item-not-found")

    async def test_bad_nodes(self):
        for node in ("", "!!!", b64(b"[]"), b64(b"{}"), self.node(p256dh="AAAA"), self.node(auth="AAAA"), self.node(endpoint=5), self.node("https://[x")):
            self.assertEqual(await self.refused(self.sender, node), "item-not-found", node)

    async def test_internal_network_is_closed(self):
        sender = Sender()
        for url in (
            self.url, "https://127.0.0.1/x", "https://10.0.0.1/x", "https://[::1]/x",
            "https://[::ffff:127.0.0.1]/x", "https://[64:ff9b::127.0.0.1]/x",
            "https://[64:ff9b::169.254.169.254]/x", "https://[64:ff9b:1::10.0.0.1]/x",
            "https://[::ffff:0:127.0.0.1]/x", "https://u:p@1.1.1.1/x",
            "https://1.1.1.1:8443/x", "file:///etc/passwd",
        ):
            self.assertIn(await self.refused(sender, self.node(url)), ("not-acceptable", "item-not-found"), url)
        self.assertEqual(await self.refused(sender, "A" * 2049), "item-not-found")
        with self.assertRaises(OSError): await PublicResolver().resolve("localhost", 443)
        self.assertEqual(await self.refused(sender, self.node("https://localhost/x")), "remote-server-timeout")
        await sender.session.close()
        self.assertTrue(is_public("1.1.1.1"))
        self.assertFalse(is_public("64:ff9b::127.0.0.1"))
        self.assertFalse(is_public("::ffff:0:127.0.0.1"))


class StanzaTest(unittest.IsolatedAsyncioTestCase):
    async def ask(self, kind, payload, allowed=(), refusal=None, sender="example.org"):
        self.pushed, self.answers = [], []
        test = self
        class FakeSender:
            async def push(self, node):
                test.pushed.append(node)
                if refusal: raise refusal
        gateway = Gateway("push.example.org", "secret", "localhost", 0, FakeSender(), allowed)
        gateway.send = gateway.send_raw = lambda stanza, *_, **__: self.answers.append(stanza)
        iq = gateway.make_iq(id="q1", ito="push.example.org", ifrom=sender, itype=kind)
        iq.xml.append(ET.fromstring(payload))
        await gateway.on_iq(iq)
        if not self.answers: return None
        answer, = self.answers
        self.assertEqual((answer["id"], str(answer["to"]), str(answer["from"])), ("q1", sender, "push.example.org"))
        return answer

    def error(self, answer):
        self.assertEqual(answer["type"], "error")
        error = answer.xml.find("{jabber:component:accept}error")
        return error.get("type"), [e.tag for e in error]

    PUBLISH = f"<pubsub xmlns='{PUBSUB}'><publish node='abc'/></pubsub>"

    async def test_disco(self):
        answer = await self.ask("get", f"<query xmlns='{DISCO}'/>")
        self.assertEqual(answer["type"], "result")
        self.assertIn(PUSH, [f.get("var") for f in answer.xml.iter(f"{{{DISCO}}}feature")])

    async def test_publish(self):
        answer = await self.ask("set", self.PUBLISH)
        self.assertEqual((answer["type"], self.pushed), ("result", ["abc"]))

    async def test_refusals(self):
        gone = await self.ask("set", self.PUBLISH, refusal=Refused("item-not-found"))
        self.assertEqual(self.error(gone)[1], [f"{{{STANZAS}}}item-not-found"])
        late = await self.ask("set", self.PUBLISH, refusal=Refused("remote-server-timeout", "wait"))
        self.assertEqual(self.error(late), ("wait", [f"{{{STANZAS}}}remote-server-timeout"]))
        unknown = await self.ask("get", "<query xmlns='jabber:iq:version'/>")
        self.assertEqual(self.error(unknown)[1], [f"{{{STANZAS}}}service-unavailable"])

    async def test_foreign_servers(self):
        answer = await self.ask("set", self.PUBLISH, allowed=("example.net",))
        self.assertEqual(self.error(answer), ("auth", [f"{{{STANZAS}}}forbidden"]))
        self.assertEqual(self.pushed, [])
        # Користувач дозволеного домену не є самим сервером
        user = await self.ask("set", self.PUBLISH, allowed=("example.org",), sender="mallory@example.org")
        self.assertEqual(self.error(user), ("auth", [f"{{{STANZAS}}}forbidden"]))
        self.assertEqual(self.pushed, [])
        self.assertEqual((await self.ask("set", self.PUBLISH, allowed=("example.org",)))["type"], "result")

    async def test_answers_are_not_answered(self):
        self.assertIsNone(await self.ask("result", self.PUBLISH))


if __name__ == "__main__": unittest.main()
