"""Each bot's voice comes from the plugin's configuration and is delivered in the bot list
(T-212, spec stories 35 and 36). No Hermes Agent needed: these run the contract and the
voice table on their own."""

from __future__ import annotations

from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract, voices
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import create_app

from .conftest import FIXED_EPOCH, check_fixture, fixed_clock, run

# Every bot profile on bjslab when T-212 was written.
EVERY_BOT = ["accountant", "burooj-inc", "coach", "cook", "hermes", "klaw", "librarian", "otto", "rose"]


def test_every_bot_has_a_provisional_voice_in_each_engine():
    for bot_id in EVERY_BOT:
        voice = voices.voice_for(bot_id)
        assert voice is not None, bot_id
        assert set(voice) == set(voices.ENGINES), bot_id
        assert voice["kokoro"] in voices.KOKORO_VOICES, bot_id
        assert voice["supertonic"] in voices.SUPERTONIC_VOICES, bot_id


def test_no_two_bots_share_a_voice_within_an_engine():
    # Otto and Rose must be told apart by ear (story 35): the provisional picks never repeat.
    for engine in voices.ENGINES:
        picks = [voices.voice_for(bot_id)[engine] for bot_id in EVERY_BOT]
        assert len(set(picks)) == len(picks), f"{engine} repeats a voice: {picks}"


def test_a_bot_nobody_chose_a_voice_for_has_none_and_the_app_uses_the_engine_default():
    assert voices.voice_for("a-new-bot") is None


def test_configuration_overrides_a_bots_voice_one_engine_at_a_time():
    configured = voices.parse_config({"otto": {"kokoro": "bm_george"}, "a-new-bot": {"supertonic": "F5"}})
    assert configured.problems == []
    assert voices.voice_for("otto", configured.voices) == {"kokoro": "bm_george", "supertonic": voices.PROVISIONAL["otto"]["supertonic"]}
    assert voices.voice_for("a-new-bot", configured.voices) == {"supertonic": "F5"}
    assert voices.voice_for("rose", configured.voices) == voices.PROVISIONAL["rose"]


def test_configuration_naming_an_unknown_engine_or_voice_is_ignored_and_reported():
    configured = voices.parse_config({"otto": {"kokoro": "af_nonexistent", "festival": "x"}, "rose": "af_bella"})
    assert len(configured.problems) == 3
    assert voices.voice_for("otto", configured.voices) == voices.PROVISIONAL["otto"]
    assert voices.voice_for("rose", configured.voices) == voices.PROVISIONAL["rose"]


def test_configuration_with_a_list_or_mapping_for_a_voice_is_reported_not_a_crash():
    # YAML lets someone write `kokoro: [af_bella]` or `kokoro: {voice: af_bella}`; an unhashable value
    # used to raise TypeError out of the adapter's constructor and stop the gateway starting.
    configured = voices.parse_config({"rose": {"kokoro": ["af_bella"], "supertonic": {"voice": "F3"}}, "otto": {"kokoro": None}})
    assert len(configured.problems) == 3
    assert configured.voices == {}
    assert voices.voice_for("rose", configured.voices) == voices.PROVISIONAL["rose"]


def test_the_voices_the_plugin_allows_are_recorded_for_the_app_to_check_against():
    # The app downloads its own list of Kokoro voices (VoiceAssets.KOKORO_ENGLISH_VOICES) and its
    # tests compare that list with this recording, so the two catalogues cannot drift apart unseen.
    check_fixture("voice-catalogue.json", {
        "kokoro": sorted(voices.KOKORO_VOICES),
        "supertonic": sorted(voices.SUPERTONIC_VOICES),
    })


def test_a_missing_configuration_is_just_the_provisional_picks():
    assert voices.parse_config(None).problems == []
    assert voices.parse_config({}).voices == {}


def test_the_bot_list_carries_each_bots_voice(tmp_path):
    bots = [
        contract.bot("otto", "Otto", is_default=True, voice=voices.voice_for("otto")),
        contract.bot("rose", "Rose", voice=voices.voice_for("rose")),
        contract.bot("a-new-bot", "A new bot", voice=voices.voice_for("a-new-bot")),
    ]

    class Bridge:
        async def list_bots(self):
            return bots

        async def send_text(self, *args, **kwargs):
            raise AssertionError("not used")

    keys = DeviceKeyStore(tmp_path / "devices.json")
    key = keys.issue("radio-test")
    app = create_app(Bridge(), keys, EventHub(clock=fixed_clock, epoch=FIXED_EPOCH))

    async def go():
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            resp = await client.get("/cockpit/v0/bots", headers={"Authorization": f"Bearer {key}"})
            return resp.status, await resp.json()
        finally:
            await client.close()

    status, body = run(go())
    by_id = {b["id"]: b for b in body["bots"]}
    assert status == 200
    assert by_id["otto"]["voice"] == voices.PROVISIONAL["otto"]
    assert by_id["rose"]["voice"] == voices.PROVISIONAL["rose"]
    assert by_id["otto"]["voice"] != by_id["rose"]["voice"]
    assert by_id["a-new-bot"]["voice"] is None
