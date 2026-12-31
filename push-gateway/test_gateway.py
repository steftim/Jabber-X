"""python3 -m unittest test_gateway"""
import asyncio, base64, json, os, unittest
import http_ece
from aiohttp import web
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from gateway import PublicResolver, Refused, Sender, is_public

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
        for url in (self.url, "https://127.0.0.1/x", "https://10.0.0.1/x", "https://[::1]/x", "https://[::ffff:127.0.0.1]/x", "file:///etc/passwd"):
            self.assertIn(await self.refused(sender, self.node(url)), ("not-acceptable", "item-not-found"), url)
        with self.assertRaises(OSError): await PublicResolver().resolve("localhost", 443)
        self.assertEqual(await self.refused(sender, self.node("https://localhost/x")), "remote-server-timeout")
        await sender.session.close()
        self.assertTrue(is_public("1.1.1.1"))


if __name__ == "__main__": unittest.main()
