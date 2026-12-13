"""Each bot's voice (T-212; spec stories 35 and 36).

In direct mode the phone speaks a bot's reply itself, in that bot's own voice, so Burooj can tell
Otto from Rose by ear. The voice belongs to the bot, so the plugin delivers it in the bot list; the
app holds no list of its own. A voice is named once per engine, because the engines name their
voices differently and the app can switch engine without asking the backend again:

    "voice": {"kokoro": "af_bella", "supertonic": "F3"}

Where the picks live. ``PROVISIONAL`` below is what ships. To change a bot's voice without a code
change, set it in Hermes Agent's ``config.yaml`` and restart the gateway:

    platforms:
      cockpit:
        extra:
          voices:
            rose: {kokoro: bf_emma, supertonic: F5}    # either engine may be left out

A voice the app cannot render is dropped and logged rather than delivered. The two catalogues
below are the voices the app downloads (see ``VoiceAssets`` in the app); extend them together.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Optional

ENGINES = ("kokoro", "supertonic")

# Kokoro's English voices (soniqo/Kokoro-82M-ONNX; the app fetches each ``voices/<id>.bin``).
KOKORO_VOICES = frozenset({
    "af_alloy", "af_bella", "af_heart", "af_nicole", "af_sky",
    "am_adam", "am_michael", "bf_emma", "bm_george",
})
# Supertonic 3's ten preset voice styles.
SUPERTONIC_VOICES = frozenset({"F1", "F2", "F3", "F4", "F5", "M1", "M2", "M3", "M4", "M5"})

_CATALOGUE = {"kokoro": KOKORO_VOICES, "supertonic": SUPERTONIC_VOICES}

# Provisional: chosen from each bot's profile description and the voice's name and gender, before
# anyone has listened. Burooj listens and picks (T-212's `proof: human`); see
# docs/research/2026-12-13-voice-bakeoff.md for the samples and how to change a pick.
PROVISIONAL: dict[str, dict[str, str]] = {
    # The messenger and custodian speaks every cue: the house voice, soniqo's own default.
    "hermes": {"kokoro": "af_heart", "supertonic": "F1"},
    # Otto keeps the day: a steady, even male voice.
    "otto": {"kokoro": "am_michael", "supertonic": "M1"},
    # Rose holds the journal and listens: the softest female voice.
    "rose": {"kokoro": "af_nicole", "supertonic": "F2"},
    # Cook talks him through a recipe one step at a time: warm and bright.
    "cook": {"kokoro": "af_bella", "supertonic": "F3"},
    # Coach gets him moving: energetic.
    "coach": {"kokoro": "am_adam", "supertonic": "M2"},
    # Klaw drives code and the tracker: dry and exact, a British male.
    "klaw": {"kokoro": "bm_george", "supertonic": "M3"},
    # The accountant keeps the books: precise, a British female.
    "accountant": {"kokoro": "bf_emma", "supertonic": "F4"},
    # The librarian recommends what to read and hear next: light and unhurried.
    "librarian": {"kokoro": "af_sky", "supertonic": "F5"},
    # Burooj Inc is his manager: a firm voice, apart from Otto's. Kokoro's bundle has only three
    # English male voices (am_adam, am_michael, bm_george) and Otto, Coach and Klaw hold them, so
    # Kokoro gives this bot the crisp af_alloy; Supertonic's M4 is male.
    "burooj-inc": {"kokoro": "af_alloy", "supertonic": "M4"},
}


@dataclass
class ConfiguredVoices:
    """What ``extra.voices`` holds after checking: the usable overrides and what was refused."""

    voices: dict[str, dict[str, str]] = field(default_factory=dict)
    problems: list[str] = field(default_factory=list)


def parse_config(raw: Any) -> ConfiguredVoices:
    """Check the ``voices`` mapping from the plugin's configuration."""
    out = ConfiguredVoices()
    if raw is None:
        return out
    if not isinstance(raw, dict):
        out.problems.append(f"voices must be a mapping of bot to voices, not {type(raw).__name__}")
        return out
    for bot_id, per_engine in raw.items():
        if not isinstance(per_engine, dict):
            out.problems.append(f"voices.{bot_id} must name a voice per engine, e.g. {{kokoro: af_bella}}")
            continue
        for engine, voice in per_engine.items():
            catalogue = _CATALOGUE.get(str(engine))
            if catalogue is None:
                out.problems.append(f"voices.{bot_id}: unknown engine {engine!r} (use {', '.join(ENGINES)})")
            elif not isinstance(voice, str) or voice not in catalogue:
                out.problems.append(f"voices.{bot_id}.{engine}: {voice!r} is not a voice the app has")
            else:
                out.voices.setdefault(str(bot_id), {})[str(engine)] = str(voice)
    return out


def voice_for(bot_id: str, configured: Optional[dict[str, dict[str, str]]] = None) -> Optional[dict[str, str]]:
    """The bot's voice per engine, configuration over the provisional pick, or None when the bot
    has neither (the app then speaks it in the engine's default voice)."""
    merged = {**PROVISIONAL.get(bot_id, {}), **(configured or {}).get(bot_id, {})}
    return merged or None
