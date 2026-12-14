"""T-221: a new reply is published to ntfy for each registered device, and nothing else is.

The ntfy server is a small aiohttp server of our own that records what it is sent, so these tests
show what Burooj's real server would receive. No test touches the network.
"""

from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
import struct

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from cockpit import contract
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit import webpush
from cockpit.ntfy import NtfyPublisher, NtfyToken, PushNotifier
from cockpit.push import InvalidEndpoint, PushRegistry, validate_endpoint
from cockpit.server import create_app

from .conftest import FIXED_EPOCH, fixed_clock, run
from .test_contract import BOTS, ScriptedBridge, auth

SECRET = "tk_thisisnotarealtokenbutitmustneverbelogged"


def b64e(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def b64d(text: str) -> bytes:
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


class Phone:
    """What a phone holds for one registration: the P-256 key pair and auth secret the UnifiedPush
    connector makes. It can decrypt a push the way the connector does (RFC 8291), written here
    independently of the plugin's own encryption so the two check each other."""

    def __init__(self):
        self.private = ec.generate_private_key(ec.SECP256R1())
        self.public = self.private.public_key().public_bytes(
            serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        self.auth = os.urandom(16)
        self.p256dh_b64, self.auth_b64 = b64e(self.public), b64e(self.auth)

    def decrypt(self, body: bytes) -> bytes:
        salt, record_size, id_len = body[:16], struct.unpack(">I", body[16:20])[0], body[20]
        assert id_len == 65 and record_size == 4096, (record_size, id_len)
        as_public, sealed = body[21:21 + id_len], body[21 + id_len:]
        shared = self.private.exchange(
            ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), as_public))
        ikm = HKDF(hashes.SHA256(), 32, self.auth, b"WebPush: info\0" + self.public + as_public).derive(shared)
        cek = HKDF(hashes.SHA256(), 16, salt, b"Content-Encoding: aes128gcm\0").derive(ikm)
        nonce = HKDF(hashes.SHA256(), 12, salt, b"Content-Encoding: nonce\0").derive(ikm)
        padded = AESGCM(cek).decrypt(nonce, sealed, None)
        record = padded.rstrip(b"\x00")  # RFC 8188: zero padding follows the delimiter
        assert record.endswith(b"\x02"), "one record, delimiter last before any padding"
        return record[:-1]


def register(registry: PushRegistry, keys: DeviceKeyStore, device: str, endpoint: str, phone: Phone | None = None) -> Phone:
    """Registers as the device's current key does: the registration is bound to that key's hash."""
    phone = phone or Phone()
    current = [d for d in keys.devices() if d.device_id == device and d.active]
    registry.register(device, endpoint, phone.p256dh_b64, phone.auth_b64, current[-1].key_sha256)
    return phone


class FakeNtfy:
    """Burooj's ntfy server, as far as the plugin can tell: it records every publish."""

    def __init__(self, status: int = 200):
        self.posts: list[dict] = []
        self.status = status
        self.statuses: list[int] = []  # answers to give first, one per request
        self.server: TestServer | None = None

    async def _handle(self, request: web.Request) -> web.Response:
        self.posts.append({
            "path": request.path,
            "query": dict(request.query),
            "auth": request.headers.get("Authorization"),
            "body": await request.read(),
            "content_encoding": request.headers.get("Content-Encoding"),
        })
        status = self.statuses.pop(0) if self.statuses else self.status
        return web.json_response({"id": "x"}, status=status)

    async def start(self) -> str:
        app = web.Application()
        app.router.add_post("/{topic}", self._handle)
        self.server = TestServer(app)
        await self.server.start_server()
        return f"http://127.0.0.1:{self.server.port}"

    async def stop(self) -> None:
        if self.server:
            await self.server.close()


class FixedToken(NtfyToken):
    """A token source that hands out a list of values, one per fetch (a rotated token)."""

    def __init__(self, *values: str):
        self.values = list(values)
        self.fetches = 0

    async def get(self, *, refresh: bool = False) -> str | None:
        if refresh or self.fetches == 0:
            self.fetches += 1
            return self.values[min(self.fetches - 1, len(self.values) - 1)]
        return self.values[min(self.fetches - 1, len(self.values) - 1)]


def _wire(tmp_path, base_url: str, token: NtfyToken | None = None):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
    registry = PushRegistry(tmp_path / "push.json")
    notifier = PushNotifier(
        registry, NtfyPublisher(base_url, token or FixedToken(SECRET), retry_delays=(0, 0)),
        is_active=keys.key_active)
    hub.add_listener(notifier.on_event)
    app = create_app(ScriptedBridge(hub), keys, hub, heartbeat_seconds=0.2, push=registry, ntfy_base_url=base_url)
    return app, keys, key, hub, registry, notifier


def _reply(hub: EventHub, text: str = "Done: the dentist is moved to Tuesday.", message_id: str = "m1", bot: str = "otto"):
    hub.publish(bot, contract.MESSAGE_COMPLETED, {"message_id": message_id, "turn_id": "t1", "role": "assistant", "text": text})


def test_a_new_reply_is_published_to_the_registered_devices_topic(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        app, keys, key, hub, registry, notifier = _wire(tmp_path, base)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz?up=1")
        try:
            _reply(hub)
            await notifier.drain()
            assert len(ntfy.posts) == 1
            post = ntfy.posts[0]
            assert post["path"] == "/upAbCd1234xyz"
            assert post["auth"] == f"Bearer {SECRET}"
            assert post["content_encoding"] == "aes128gcm"
            body = json.loads(phone.decrypt(post["body"]))
            assert body == {
                "v": 0, "kind": "reply", "bot": "otto", "message_id": "m1",
                "text": "Done: the dentist is moved to Tuesday.", "at": "2026-12-13T00:00:00.000Z",
            }
            # What reaches ntfy (and Cloudflare, and the backups of ntfy's cache) is ciphertext.
            for word in (b"dentist", b"Tuesday", b"otto", b"reply"):
                assert word not in post["body"], word
        finally:
            await ntfy.stop()
    run(go())


def test_a_reply_to_a_voice_message_is_pushed_marked_voice_and_any_other_reply_is_not(tmp_path):
    """T-224: the phone decides from the push alone whether to play the reply or only show it, because
    when the app is closed it has nothing else to go on. A typed message's reply never carries the mark."""
    phone = Phone()
    posts: list[dict] = []

    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        app, keys, key, hub, registry, notifier = _wire(tmp_path, base)
        register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz?up=1", phone)
        try:
            hub.publish("otto", contract.MESSAGE_COMPLETED, {
                "message_id": "m1", "turn_id": "t1", "role": "assistant", "text": "Booked it.", "kind": contract.VOICE_REPLY})
            _reply(hub, "Here you go.", message_id="m2")
            await notifier.drain()
            posts.extend(json.loads(phone.decrypt(p["body"])) for p in ntfy.posts)
        finally:
            await ntfy.stop()

    run(go())
    assert [(p["message_id"], p.get("voice")) for p in posts] == [("m1", True), ("m2", None)]


def test_each_registered_device_gets_its_own_publish_on_its_own_topic(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        keys.issue("radio-s23")
        keys.issue("radio-tablet")
        register(registry, keys, "radio-s23", f"{base}/upPhoneTopic111")
        register(registry, keys, "radio-tablet", f"{base}/upTabletTopic22")
        try:
            _reply(hub)
            await notifier.drain()
            assert sorted(p["path"] for p in ntfy.posts) == ["/upPhoneTopic111", "/upTabletTopic22"]
        finally:
            await ntfy.stop()
    run(go())


def test_only_a_finished_reply_from_a_bot_is_worth_a_push(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            hub.publish("otto", contract.MESSAGE_USER, {"message_id": "c1", "client_message_id": "c1", "text": "hello", "kind": "text"})
            hub.publish("otto", contract.TURN_STARTED, {"turn_id": "t1", "client_message_id": "c1"})
            hub.publish("otto", contract.MESSAGE_DELTA, {"message_id": "m1", "turn_id": "t1", "role": "assistant", "text": "Do", "delta": "Do"})
            hub.publish("otto", contract.STATUS, {"state": "working", "turn_id": "t1"})
            _reply(hub, text="   ")  # nothing to say
            hub.publish("otto", contract.TURN_COMPLETED, {"turn_id": "t1", "client_message_id": "c1", "outcome": "success"})
            await notifier.drain()
            assert ntfy.posts == []

            _reply(hub)
            _reply(hub)  # a message completed twice is one reply
            await notifier.drain()
            assert len(ntfy.posts) == 1
        finally:
            await ntfy.stop()
    run(go())


def test_with_no_device_registered_nothing_is_published(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, _keys, _key, hub, _registry, notifier = _wire(tmp_path, base)
        try:
            _reply(hub)
            await notifier.drain()
            assert ntfy.posts == []
        finally:
            await ntfy.stop()
    run(go())


def _code_reply(lines: int = 200) -> str:
    """A reply heavy in what JSON must escape: quotes, backslashes, newlines and tabs."""
    return "\n".join(f'\tprint("line {i}: \\"quoted\\" and a \\\\ backslash", {{"k": "v"}})' for i in range(lines))


def test_the_message_ntfy_receives_fits_its_limit_after_escaping_and_encryption(tmp_path):
    """ntfy cuts a UnifiedPush body at 4096 bytes and still answers 200, so the limit is checked on
    the bytes actually sent, not on the text before escaping."""
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            texts = [_code_reply(), '"' * 6000, "\\" * 6000, "a\n" * 3000, "é" * 5000, "😀" * 2000, "a" * 100_000]
            for index, text in enumerate(texts):
                _reply(hub, text=text, message_id=f"m{index}")
            await notifier.drain()
            assert len(ntfy.posts) == len(texts)
            for post in ntfy.posts:
                assert len(post["body"]) <= 4096, len(post["body"])
                payload = json.loads(phone.decrypt(post["body"]))  # whole JSON, never cut mid-way
                assert payload["truncated"] is True
                assert payload["message_id"].startswith("m") and payload["text"].endswith("…")
                assert payload["text"].strip("…"), "a preview, not nothing"
        finally:
            await ntfy.stop()
    run(go())


def test_a_reply_that_fits_is_sent_whole_and_not_marked_truncated(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            text = _code_reply(20)
            _reply(hub, text=text)
            await notifier.drain()
            payload = json.loads(phone.decrypt(ntfy.posts[0]["body"]))
            assert payload["text"] == text.strip()
            assert "truncated" not in payload
        finally:
            await ntfy.stop()
    run(go())


def test_a_revoked_devices_registration_gets_no_pushes(tmp_path):
    """Revoking a key stops the API, so it must stop the content too."""
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        keys.issue("radio-tablet")
        register(registry, keys, "radio-test", f"{base}/upLostPhone1111")
        register(registry, keys, "radio-tablet", f"{base}/upTabletTopic22")
        try:
            keys.revoke("radio-test")
            _reply(hub)
            await notifier.drain()
            assert [p["path"] for p in ntfy.posts] == ["/upTabletTopic22"]
        finally:
            await ntfy.stop()
    run(go())


def test_a_new_key_under_the_same_device_id_does_not_inherit_the_lost_phones_topic(tmp_path):
    """Rotating a lost phone's key (`issue` revokes the old key and makes a new one under the same
    device id) must not resume pushes to the lost phone, encrypted to its keys."""
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        register(registry, keys, "radio-test", f"{base}/upLostPhone1111")
        try:
            keys.issue("radio-test")  # the replacement phone's key; the lost phone's is revoked by it
            _reply(hub)
            await notifier.drain()
            assert ntfy.posts == [], "the lost phone's topic got a push"
            assert registry.endpoints() == [], "the registration the revoked key made is gone"

            # The replacement registers with its own key and gets pushes, and only on its own topic.
            new_phone = register(registry, keys, "radio-test", f"{base}/upNewPhone22222")
            _reply(hub, message_id="m2")
            await notifier.drain()
            assert [p["path"] for p in ntfy.posts] == ["/upNewPhone22222"]
            assert json.loads(new_phone.decrypt(ntfy.posts[0]["body"]))["message_id"] == "m2"
        finally:
            await ntfy.stop()
    run(go())


def test_revoke_then_issue_the_same_id_also_gets_nothing_until_the_new_phone_registers(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        register(registry, keys, "radio-test", f"{base}/upLostPhone1111")
        try:
            keys.revoke("radio-test")
            keys.issue("radio-test")
            _reply(hub)
            await notifier.drain()
            assert ntfy.posts == []
        finally:
            await ntfy.stop()
    run(go())


def test_a_registration_that_does_not_say_which_key_made_it_gets_nothing(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        phone = Phone()
        (tmp_path / "push.json").write_text(json.dumps({"devices": {"radio-test": {
            "endpoint": f"{base}/upAbCd1234xyz", "p256dh": phone.p256dh_b64, "auth": phone.auth_b64}}}))
        try:
            _reply(hub)
            await notifier.drain()
            assert ntfy.posts == []
        finally:
            await ntfy.stop()
    run(go())


def test_the_registration_the_app_sends_is_bound_to_the_key_that_sent_it(tmp_path):
    async def go():
        app, keys, key, hub, registry, notifier = _wire(tmp_path, "https://ntfy.example.test")
        async with TestClient(TestServer(app)) as client:
            phone = Phone()
            resp = await client.put("/cockpit/v0/push", json=_body("https://ntfy.example.test/upAbCd1234xyz", phone), headers=auth(key))
            assert resp.status == 200
        [(device_id, registration)] = registry.endpoints()
        assert device_id == "radio-test"
        assert keys.key_active("radio-test", registration.key_sha256)
    run(go())


def test_every_device_gets_a_push_only_it_can_read(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        keys.issue("radio-tablet")
        phone = register(registry, keys, "radio-test", f"{base}/upPhoneTopic111")
        tablet = register(registry, keys, "radio-tablet", f"{base}/upTabletTopic22")
        try:
            _reply(hub)
            await notifier.drain()
            by_path = {p["path"]: p["body"] for p in ntfy.posts}
            assert json.loads(phone.decrypt(by_path["/upPhoneTopic111"]))["text"].startswith("Done")
            assert json.loads(tablet.decrypt(by_path["/upTabletTopic22"]))["text"].startswith("Done")
            try:
                tablet.decrypt(by_path["/upPhoneTopic111"])
            except Exception:
                pass
            else:
                raise AssertionError("one device read another's push")
        finally:
            await ntfy.stop()
    run(go())


def test_a_registration_without_keys_is_never_sent_in_the_clear(tmp_path, caplog):
    """A registration from before pushes were encrypted has no keys: it gets nothing until the app registers again."""
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, _keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        (tmp_path / "push.json").write_text(json.dumps({"devices": {"radio-test": f"{base}/upAbCd1234xyz"}}))
        try:
            with caplog.at_level(logging.WARNING):
                _reply(hub)
                await notifier.drain()
            assert ntfy.posts == []
            assert "no encryption keys" in caplog.text
        finally:
            await ntfy.stop()
    run(go())


def test_an_ntfy_that_says_the_topic_is_gone_drops_that_registration(tmp_path):
    async def go():
        ntfy = FakeNtfy(status=404)
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            _reply(hub)
            await notifier.drain()
            assert len(ntfy.posts) == 1
            assert registry.endpoints() == []
        finally:
            await ntfy.stop()
    run(go())


def test_a_blip_at_ntfy_is_retried_but_a_long_outage_is_given_up_on(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            ntfy.statuses = [502, 503]
            _reply(hub, message_id="m1")
            await notifier.drain()
            assert len(ntfy.posts) == 3, "two failures, then the third attempt went through"
            assert json.loads(phone.decrypt(ntfy.posts[-1]["body"]))["message_id"] == "m1"

            ntfy.posts.clear()
            ntfy.status = 500
            _reply(hub, message_id="m2")
            await notifier.drain()
            assert len(ntfy.posts) == 3, "one try and two retries, then it stops"
            assert len(registry.endpoints()) == 1, "a failing server is not a gone topic"
        finally:
            await ntfy.stop()
    run(go())


def test_an_ntfy_outage_never_reaches_the_event_stream_or_the_log(tmp_path, caplog):
    async def go():
        ntfy = FakeNtfy(status=503)
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        await ntfy.stop()  # the server is gone: connection refused
        with caplog.at_level(logging.DEBUG):
            _reply(hub)  # must not raise
            await notifier.drain()
        assert [e["type"] for e in hub.replay("otto")] == [contract.MESSAGE_COMPLETED]
        assert SECRET not in caplog.text
    run(go())


def test_a_rejected_token_is_fetched_again_once_and_the_publish_retried(tmp_path):
    async def go():
        ntfy = FakeNtfy()
        ntfy.statuses = [401]
        base = await ntfy.start()
        token = FixedToken("tk_old", "tk_new")
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base, token)
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            _reply(hub)
            await notifier.drain()
            assert [p["auth"] for p in ntfy.posts] == ["Bearer tk_old", "Bearer tk_new"]
        finally:
            await ntfy.stop()
    run(go())


def test_with_no_token_nothing_is_published_and_the_gap_is_logged_without_a_secret(tmp_path, caplog):
    class NoToken(NtfyToken):
        def __init__(self):
            pass

        async def get(self, *, refresh: bool = False):
            return None

    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base, NoToken())
        phone = register(registry, keys, "radio-test", f"{base}/upAbCd1234xyz")
        try:
            with caplog.at_level(logging.WARNING):
                _reply(hub)
                await notifier.drain()
            assert ntfy.posts == []
            assert "no ntfy token" in caplog.text.lower()
        finally:
            await ntfy.stop()
    run(go())


def test_a_registry_row_whose_key_hash_is_not_a_string_is_treated_as_missing_not_a_crash(tmp_path, caplog):
    """push.json is edited by hand sometimes. A hash that is a number or a list is as good as none:
    that row gets no push, and does not take the other devices' pushes down with it."""
    async def go():
        ntfy = FakeNtfy()
        base = await ntfy.start()
        _app, keys, _key, hub, registry, notifier = _wire(tmp_path, base)
        keys.issue("radio-tablet")
        register(registry, keys, "radio-tablet", f"{base}/upTabletTopic22")
        phone = Phone()
        data = json.loads((tmp_path / "push.json").read_text())
        for device, bad in (("radio-test", 12345), ("radio-hand", ["abc"])):
            data["devices"][device] = {"endpoint": f"{base}/up{device.title().replace('-', '')}00", "p256dh": phone.p256dh_b64,
                                       "auth": phone.auth_b64, "key_sha256": bad}
        (tmp_path / "push.json").write_text(json.dumps(data))
        try:
            with caplog.at_level(logging.ERROR, logger="cockpit"):
                _reply(hub)
                await notifier.drain()
            assert [p["path"] for p in ntfy.posts] == ["/upTabletTopic22"]
            assert not [r for r in caplog.records if r.levelno >= logging.ERROR], "nothing failed into the log"
            assert [device for device, _r in registry.endpoints()] == ["radio-tablet"], "the two bad rows were dropped"
        finally:
            await ntfy.stop()
    run(go())


def test_a_registration_stalled_while_its_key_is_replaced_does_not_overwrite_the_new_phones(tmp_path):
    """A PUT can sit waiting for its body while the key that sent it is revoked and the replacement
    phone registers. When the body finally arrives it must be refused, not written over the new phone's."""
    async def go():
        app, keys, key, hub, registry, notifier = _wire(tmp_path, "https://ntfy.example.test")
        async with TestClient(TestServer(app)) as client:
            payload = json.dumps(_body("https://ntfy.example.test/upStaleOldPhone1")).encode()
            release = asyncio.Event()
            started = asyncio.Event()

            async def stalled():
                yield payload[:12]
                started.set()
                await release.wait()
                yield payload[12:]

            put = asyncio.ensure_future(client.put(
                "/cockpit/v0/push", data=stalled(), headers={**auth(key), "Content-Type": "application/json"}))
            await started.wait()
            await asyncio.sleep(0.1)  # the server has the head of the request and is waiting for the rest
            keys.issue("radio-test")  # the lost phone's key is revoked; the replacement is another phone
            new_endpoint = "https://ntfy.example.test/upNewPhone22222"
            register(registry, keys, "radio-test", new_endpoint)
            release.set()
            response = await put
            assert response.status == 401
            assert (await response.json())["error"]["code"] == "unauthorized"
            assert [reg.endpoint for _d, reg in registry.endpoints()] == [new_endpoint]
    run(go())


# Registration -------------------------------------------------------------------------------------

def _body(endpoint: str, phone: Phone | None = None) -> dict:
    phone = phone or Phone()
    return {"endpoint": endpoint, "p256dh": phone.p256dh_b64, "auth": phone.auth_b64}


def test_a_device_registers_and_unregisters_its_endpoint(tmp_path):
    async def go():
        app, keys, key, hub, registry, notifier = _wire(tmp_path, "https://ntfy.example.test")
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            endpoint = "https://ntfy.example.test/upAbCd1234xyz?up=1"
            phone = Phone()
            r = await client.put("/cockpit/v0/push", json=_body(endpoint, phone), headers=auth(key))
            assert r.status == 200
            assert await r.json() == {"registered": True}
            [(device, registration)] = registry.endpoints()
            assert device == "radio-test"
            assert (registration.endpoint, registration.p256dh, registration.auth) == (endpoint, phone.p256dh_b64, phone.auth_b64)

            # Registering again from the same device replaces its registration rather than adding a second.
            again = "https://ntfy.example.test/upZzZz9999xyz?up=1"
            r = await client.put("/cockpit/v0/push", json=_body(again), headers=auth(key))
            assert r.status == 200
            assert [reg.endpoint for _d, reg in registry.endpoints()] == [again]

            r = await client.delete("/cockpit/v0/push", headers=auth(key))
            assert r.status == 200
            assert registry.endpoints() == []
        finally:
            await client.close()
    run(go())


def test_registration_needs_a_device_key(tmp_path):
    async def go():
        app, keys, key, hub, registry, notifier = _wire(tmp_path, "https://ntfy.example.test")
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            for headers in ({}, auth("cpr_wrong")):
                r = await client.put("/cockpit/v0/push", json=_body("https://ntfy.example.test/upAbCd1234xyz"), headers=headers)
                assert r.status == 401
            assert registry.endpoints() == []
        finally:
            await client.close()
    run(go())


def test_an_endpoint_that_is_not_on_burooj_ntfy_server_is_refused(tmp_path):
    """The plugin posts to whatever it is given, so a device must not be able to aim it elsewhere."""
    async def go():
        app, keys, key, hub, registry, notifier = _wire(tmp_path, "https://ntfy.example.test")
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            bad = [
                "https://ntfy.sh/upAbCd1234xyz",                      # someone else's ntfy
                "https://ntfy.example.test.evil.test/upAbCd1234xyz",   # a lookalike host
                "https://evil@ntfy.example.test/upAbCd1234xyz",        # userinfo tricks
                "https://@ntfy.example.test/upAbCd1234xyz",            # empty userinfo
                "https://ntfy.example.test/upAbCd1234xyz\n",           # a trailing newline the URL parser drops
                "https://ntfy.example.test/upAbCd1234\txyz",           # a tab inside
                "http://ntfy.example.test/upAbCd1234xyz",              # wrong scheme
                "https://ntfy.example.test/agents",                    # a topic that is not a UnifiedPush one
                "https://ntfy.example.test/up",                        # too short to be random
                "https://ntfy.example.test/upAbCd1234xyz/extra",       # more than a topic
                "https://127.0.0.1:8080/upAbCd1234xyz",                # an internal address
                "ftp://ntfy.example.test/upAbCd1234xyz",
                "",
            ]
            for endpoint in bad:
                r = await client.put("/cockpit/v0/push", json=_body(endpoint), headers=auth(key))
                assert r.status == 400, endpoint
                assert (await r.json())["error"]["code"] == "bad_request"
            for body in (b"not json", b"[]", b"{}", b'{"endpoint": 5}'):
                r = await client.put("/cockpit/v0/push", data=body, headers=auth(key))
                assert r.status == 400
            assert registry.endpoints() == []
        finally:
            await client.close()
    run(go())


def test_a_registration_needs_the_keys_the_push_is_encrypted_to(tmp_path):
    async def go():
        app, keys, key, hub, registry, notifier = _wire(tmp_path, "https://ntfy.example.test")
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            endpoint = "https://ntfy.example.test/upAbCd1234xyz"
            phone = Phone()
            off_curve = b64e(b"\x04" + os.urandom(64))
            bad = [
                {"endpoint": endpoint},                                                    # no keys: would be sent in the clear
                {"endpoint": endpoint, "p256dh": phone.p256dh_b64},                        # no auth secret
                {"endpoint": endpoint, "auth": phone.auth_b64},                            # no public key
                {"endpoint": endpoint, "p256dh": phone.p256dh_b64, "auth": b64e(b"short")},
                {"endpoint": endpoint, "p256dh": b64e(b"\x04" + b"\0" * 10), "auth": phone.auth_b64},
                {"endpoint": endpoint, "p256dh": off_curve, "auth": phone.auth_b64},       # not a point on P-256
                {"endpoint": endpoint, "p256dh": 5, "auth": phone.auth_b64},
                {"endpoint": endpoint, "p256dh": "not base64!!", "auth": phone.auth_b64},
            ]
            for body in bad:
                r = await client.put("/cockpit/v0/push", json=body, headers=auth(key))
                assert r.status == 400, body
            assert registry.endpoints() == []
        finally:
            await client.close()
    run(go())


def test_validate_endpoint_keeps_the_up_flag_ntfy_needs_and_nothing_else(tmp_path):
    assert validate_endpoint("https://ntfy.example.test/upAbCd1234xyz?up=1", "https://ntfy.example.test") == \
        "https://ntfy.example.test/upAbCd1234xyz?up=1"
    assert validate_endpoint("https://ntfy.example.test/upAbCd1234xyz", "https://ntfy.example.test") == \
        "https://ntfy.example.test/upAbCd1234xyz"
    for bad in ("https://ntfy.example.test/upAbCd1234xyz?secret=1", "https://ntfy.example.test/upAbCd1234xyz#frag"):
        try:
            validate_endpoint(bad, "https://ntfy.example.test")
        except InvalidEndpoint:
            continue
        raise AssertionError(f"{bad} was accepted")


def test_the_registry_survives_a_restart_and_is_private_to_the_plugin(tmp_path):
    path = tmp_path / "push.json"
    phone = Phone()
    PushRegistry(path).register("radio-s23", "https://ntfy.example.test/upAbCd1234xyz", phone.p256dh_b64, phone.auth_b64, "hash-of-key")
    [(device, registration)] = PushRegistry(path).endpoints()
    assert (device, registration.endpoint, registration.auth) == ("radio-s23", "https://ntfy.example.test/upAbCd1234xyz", phone.auth_b64)
    assert (path.stat().st_mode & 0o077) == 0, "the topics are the only secret a push has: owner only"


# The encryption --------------------------------------------------------------------------------------

def test_keys_that_are_not_exactly_base64url_are_refused():
    phone = Phone()
    for bad in (phone.auth_b64 + "!!!!", phone.auth_b64 + "====", "=" + phone.auth_b64, phone.auth_b64 + "\n", phone.auth_b64 + " "):
        try:
            webpush.check_keys(phone.p256dh_b64, bad)
        except webpush.InvalidKeys:
            continue
        raise AssertionError(f"accepted {bad!r}")
    try:
        webpush.check_keys(phone.p256dh_b64 + "!!!!", phone.auth_b64)
    except webpush.InvalidKeys:
        pass
    else:
        raise AssertionError("junk after the public key was dropped silently")


def test_a_reply_is_padded_so_its_exact_length_is_not_visible(tmp_path):
    phone = Phone()
    short = webpush.encrypt(b'{"text":"ok"}', phone.p256dh_b64, phone.auth_b64)
    middling = webpush.encrypt(b'{"text":"' + b"a" * 150 + b'"}', phone.p256dh_b64, phone.auth_b64)
    assert len(short) == len(middling), "two different lengths in one bucket look alike"
    assert (len(short) - 86 - 16) % webpush.PAD_BUCKET == 0
    assert phone.decrypt(short) == b'{"text":"ok"}', "and the padding is stripped on the other side"
    assert phone.decrypt(middling) == b'{"text":"' + b"a" * 150 + b'"}'
    longer = webpush.encrypt(b"x" * 600, phone.p256dh_b64, phone.auth_b64)
    assert len(longer) > len(short), "a longer reply is in a bigger bucket"
    for size in (1, 255, 256, 257, 3000, 3736, 3737, 3992, 3993):
        body = webpush.encrypt(b"y" * size, phone.p256dh_b64, phone.auth_b64)
        assert len(body) <= webpush.MAX_MESSAGE_BYTES, (size, len(body))
        assert phone.decrypt(body) == b"y" * size
    assert len(webpush.encrypt(b"y" * 3993, phone.p256dh_b64, phone.auth_b64)) == 4096


def test_the_encryption_matches_the_worked_example_in_rfc_8291():
    """RFC 8291 section 5 and appendix A: the same inputs must give the same bytes."""
    plaintext = b64d("V2hlbiBJIGdyb3cgdXAsIEkgd2FudCB0byBiZSBhIHdhdGVybWVsb24")
    assert plaintext == b"When I grow up, I want to be a watermelon"
    ua_public = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    auth_secret = "BTBZMqHH6r4Tts7J_aSIgg"  # gitleaks:allow (RFC 8291 appendix A test vector, published)
    as_private = ec.derive_private_key(int.from_bytes(b64d("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"), "big"), ec.SECP256R1())
    # The message as RFC 8291 section 5 prints it (its 86-byte header, then the AES-GCM ciphertext of appendix A).
    expected = (
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml"
        "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT"
        "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
    )

    body = webpush.encrypt(plaintext, ua_public, auth_secret, as_private=as_private, salt=b64d("DGv6ra1nlYgDCS1FRnbzlw"), bucket=0)

    assert b64e(body) == expected


def test_a_message_that_would_not_fit_is_refused_by_the_encryption_not_sent_cut():
    phone = Phone()
    ok = webpush.encrypt(b"x" * webpush.MAX_PLAINTEXT, phone.p256dh_b64, phone.auth_b64)
    assert len(ok) == 4096
    try:
        webpush.encrypt(b"x" * (webpush.MAX_PLAINTEXT + 1), phone.p256dh_b64, phone.auth_b64)
    except ValueError:
        return
    raise AssertionError("an oversize message was encrypted")


# The token ----------------------------------------------------------------------------------------

def test_the_token_comes_from_the_environment_or_from_bitwarden_at_the_time_it_is_needed(tmp_path):
    async def go():
        assert await NtfyToken(env={"COCKPIT_NTFY_TOKEN": "tk_from_env"}).get() == "tk_from_env"

        script = tmp_path / "bws"
        script.write_text("#!/bin/sh\necho \"$@\" > \"$0.args\"\necho '{\"value\": \"tk_from_bitwarden\"}'\n")
        script.chmod(0o755)
        token = NtfyToken(env={}, secret_id="11111111-2222-3333-4444-555555555555", command=[str(script), "secret", "get"])
        assert await token.get() == "tk_from_bitwarden"
        assert (tmp_path / "bws.args").read_text().split() == ["secret", "get", "11111111-2222-3333-4444-555555555555", "-o", "json"]
        assert await NtfyToken(env={}).get() is None
    run(go())


# Faces ----------------------------------------------------------------------------------------------

def test_a_bots_face_is_served_to_a_device_and_only_to_a_device(tmp_path):
    class FaceBridge(ScriptedBridge):
        async def face(self, bot_id):
            return (b"\x89PNG-otto", "image/png") if bot_id == "otto" else None

    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)

    async def go():
        client = TestClient(TestServer(create_app(FaceBridge(hub), keys, hub)))
        await client.start_server()
        try:
            r = await client.get("/cockpit/v0/bots/otto/face")
            assert r.status == 401
            r = await client.get("/cockpit/v0/bots/otto/face", headers=auth(key))
            assert r.status == 200
            assert r.headers["Content-Type"] == "image/png"
            assert await r.read() == b"\x89PNG-otto"
            r = await client.get("/cockpit/v0/bots/rose/face", headers=auth(key))
            assert r.status == 404
            assert (await r.json())["error"]["code"] == "not_found"
        finally:
            await client.close()
    run(go())


def test_a_bridge_without_faces_answers_not_found(tmp_path):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)

    async def go():
        client = TestClient(TestServer(create_app(ScriptedBridge(hub), keys, hub)))
        await client.start_server()
        try:
            r = await client.get("/cockpit/v0/bots/otto/face", headers=auth(key))
            assert r.status == 404
        finally:
            await client.close()
    run(go())
