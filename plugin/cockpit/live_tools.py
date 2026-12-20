"""The live voice's read tools (T-226; glossary: Live voice; ADR 0002: the live voice has read tools only).

The live voice (Radio, the app) can look things up while it talks, and nothing else: every tool here reads, and
none writes, starts a bot's run, or reaches a Hermes Agent session. Asks and changes go to a bot as a hand-off,
which the call engine starts (ADR 0002), never a tool.

- ``current_time``: the date and time where Burooj is (``extra.live.tools.timezone``).
- ``weather``: Open-Meteo's forecast (free, no key) for a configured city or ``home``.
- ``calendar``: his Google Calendar events, through ``gog`` with ``--readonly`` and only ``calendar events``
  enabled. Off until ``tools.calendar`` is set.
- ``todays_plan``: tududi's daily plan for a day (``GET /api/daily-plan``), with the owner token read from its
  protected file. Off until ``tools.tududi`` is set.

The phone's own location isn't a tool here: Radio holds no location permission (that is a phone tool's job).

**What leaves bjslab.** A tool's output goes to OpenAI as the live voice's input: calendar event titles and
places, and the plan's task names. That is why calendar and tududi are off until configured.

    platforms:
      cockpit:
        extra:
          live:
            tools:
              timezone: America/Toronto        # the default
              cities: [Hamilton]  # city names allowed to reach the geocoder
              home: {name: Toronto, latitude: 43.65, longitude: -79.38}   # weather's place when none is named
              calendar: {gog: /home/admin/.local/bin/gog}               # off when absent
              tududi: {url: https://tududi.burooj.dev, token_file: ~/.config/tududi/agent.env}   # off when absent

Logs carry the tool's name, outcome and time only, never its arguments or output.
"""

from __future__ import annotations

import asyncio
import json
import logging
import math
import os
import re
import stat
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta
from pathlib import Path
from typing import Any, Awaitable, Callable, Mapping, Optional
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

logger = logging.getLogger(__name__)

DEFAULT_TIMEZONE = "America/Toronto"
GEOCODING_URL = "https://geocoding-api.open-meteo.com/v1/search"
FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
# One deadline for a whole tool call, every source it reaches included (the weather's place, then its forecast):
# the app gives up at 5 s, and the reply waits on it (PR #45 round 2).
TOOL_TIMEOUT = 3.5
MAX_DAYS = 7
MAX_EVENTS = 15
MAX_ITEMS = 20
MAX_TEXT = 200

# Labels in the tool result assume these units. Check both observations and forecasts.
FORECAST_UNITS = {
    "current_units": {"temperature_2m": "°C", "apparent_temperature": "°C", "precipitation": "mm", "wind_speed_10m": "km/h"},
    "daily_units": {"temperature_2m_max": "°C", "temperature_2m_min": "°C", "precipitation_probability_max": "%"},
}

# WMO weather codes, in words the live voice can say.
WEATHER_WORDS = {
    0: "clear", 1: "mainly clear", 2: "partly cloudy", 3: "overcast", 45: "fog", 48: "freezing fog",
    51: "light drizzle", 53: "drizzle", 55: "heavy drizzle", 56: "freezing drizzle", 57: "freezing drizzle",
    61: "light rain", 63: "rain", 65: "heavy rain", 66: "freezing rain", 67: "freezing rain",
    71: "light snow", 73: "snow", 75: "heavy snow", 77: "snow grains", 80: "light showers", 81: "showers",
    82: "heavy showers", 85: "snow showers", 86: "heavy snow showers", 95: "thunderstorm",
    96: "thunderstorm with hail", 99: "thunderstorm with hail",
}


class ToolUnknown(Exception):
    """No such tool, or one that is off here."""


class ToolBadArguments(Exception):
    """The arguments don't fit the tool. Safe to show: it names the argument, never its value."""


class ToolUnavailable(Exception):
    """The tool's source didn't answer. Safe to log: it carries no data."""


@dataclass(frozen=True)
class Place:
    name: str
    latitude: float
    longitude: float

    def __post_init__(self) -> None:
        if (type(self.latitude) not in (int, float) or type(self.longitude) not in (int, float)
                or not -90 <= self.latitude <= 90 or not -180 <= self.longitude <= 180):
            raise ValueError("invalid coordinates")


@dataclass(frozen=True)
class ToolSettings:
    timezone: str = DEFAULT_TIMEZONE
    home: Optional[Place] = None
    gog: Optional[str] = None  # the gog wrapper's path: calendar is on
    tududi_url: Optional[str] = None  # with tududi_token_file: todays_plan is on
    tududi_token_file: Optional[str] = None
    cities: tuple[str, ...] = ()  # Only these configured strings may leave for geocoding.


def settings_from_config(raw: Any) -> tuple[ToolSettings, list[str]]:
    """``extra.live.tools`` as ToolSettings, and what was wrong with it (each problem leaves that tool off)."""
    problems: list[str] = []
    if raw is None:
        return ToolSettings(), problems
    if not isinstance(raw, Mapping):
        return ToolSettings(), ["live.tools must be a mapping; only the time and the weather are on"]
    timezone = raw.get("timezone", DEFAULT_TIMEZONE)
    try:
        ZoneInfo(str(timezone))
    except (ZoneInfoNotFoundError, ValueError):
        problems.append(f"live.tools.timezone is not a time zone; using {DEFAULT_TIMEZONE}")
        timezone = DEFAULT_TIMEZONE
    home = None
    if raw.get("home") is not None:
        h = raw["home"]
        try:
            home = Place(str(h["name"]), h["latitude"], h["longitude"])
        except (KeyError, TypeError, ValueError):
            problems.append("live.tools.home must have a name, a latitude and a longitude; the weather needs a place")
            home = None
    gog = None
    if raw.get("calendar") is not None:
        gog = (raw["calendar"] or {}).get("gog") if isinstance(raw["calendar"], Mapping) else None
        if not isinstance(gog, str) or not gog.strip():
            problems.append("live.tools.calendar.gog must be the gog wrapper's path; the calendar is off")
            gog = None
    url = token_file = None
    if raw.get("tududi") is not None:
        t = raw["tududi"] if isinstance(raw["tududi"], Mapping) else {}
        url, token_file = t.get("url"), t.get("token_file")
        if not (isinstance(url, str) and url.startswith("https://") and isinstance(token_file, str) and token_file):
            problems.append("live.tools.tududi needs an https url and a token_file; the plan is off")
            url = token_file = None
    cities = raw.get("cities", [])
    if not isinstance(cities, list) or any(not isinstance(city, str) or not city.strip() or len(city) > 100 for city in cities):
        problems.append("live.tools.cities must be a list of city names; named geocoding is off")
        cities = []
    return ToolSettings(str(timezone), home, gog, url.rstrip("/") if url else None, token_file,
                        tuple(city.strip() for city in cities)), problems


# What the tools reach, as seams the tests replace.
FetchJson = Callable[[str, Mapping[str, Any], Mapping[str, str]], Awaitable[Any]]
RunCommand = Callable[[list[str]], Awaitable[str]]


async def fetch_json(url: str, params: Mapping[str, Any], headers: Mapping[str, str]) -> Any:
    import aiohttp

    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TOOL_TIMEOUT)) as http:
            async with http.get(url, params=dict(params), headers=dict(headers)) as resp:
                if resp.status != 200:
                    raise ToolUnavailable(f"status {resp.status}")
                return await resp.json(content_type=None)
    except (aiohttp.ClientError, asyncio.TimeoutError, ValueError):
        raise ToolUnavailable("unreachable") from None


async def run_command(args: list[str]) -> str:
    try:
        proc = await asyncio.create_subprocess_exec(*args, stdout=asyncio.subprocess.PIPE,
                                                    stderr=asyncio.subprocess.DEVNULL, stdin=asyncio.subprocess.DEVNULL)
    except OSError:
        raise ToolUnavailable("not runnable") from None
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), TOOL_TIMEOUT)
    except asyncio.TimeoutError:
        raise ToolUnavailable("timed out") from None
    finally:
        # Timed out here, or the tool call's own deadline cancelled us first: either way the command must not
        # outlive the call (PR #45 round 3, Sonnet 5 and Opus N7).
        if proc.returncode is None:
            proc.kill()
    if proc.returncode != 0:
        raise ToolUnavailable(f"exit {proc.returncode}")
    return out.decode("utf-8", "replace")


def read_token(path: str) -> str:
    """``TUDUDI_API_TOKEN`` from its owner-only file, read as data (never executed or logged)."""
    file = Path(os.path.expanduser(path))
    mode = file.stat().st_mode
    if not stat.S_ISREG(mode) or mode & 0o077:
        raise ToolUnavailable("token file is not owner-only")
    for line in file.read_text("utf-8").splitlines():
        key, _, value = line.strip().removeprefix("export ").partition("=")
        if key.strip() == "TUDUDI_API_TOKEN" and value.strip():
            return value.strip().strip("'\"")
    raise ToolUnavailable("no token")


def _text(value: Any) -> str:
    return value.strip()[:MAX_TEXT] if isinstance(value, str) else ""


def _day(arguments: Mapping[str, Any], today: date) -> date:
    raw = arguments.get("date")
    if raw is None:
        return today
    try:
        day = date.fromisoformat(raw)
        if day.isoformat() != raw:
            raise ValueError
        return day
    except ValueError:
        raise ToolBadArguments("date must be YYYY-MM-DD") from None


def _days(arguments: Mapping[str, Any], default: int = 1) -> int:
    raw = arguments.get("days", default)
    if isinstance(raw, bool) or not isinstance(raw, int) or not 1 <= raw <= MAX_DAYS:
        raise ToolBadArguments(f"days must be 1-{MAX_DAYS}")
    return raw


def _function(name: str, description: str, properties: dict[str, Any]) -> dict[str, Any]:
    return {"type": "function", "name": name, "description": description,
            "parameters": {"type": "object", "properties": properties, "additionalProperties": False}}


DATE = {"type": "string", "description": "A day, as YYYY-MM-DD. Today when left out."}
DAYS = {"type": "integer", "minimum": 1, "maximum": MAX_DAYS, "description": "How many days from that day. 1 when left out."}


class Tools:
    """The read tools a live call may use, as this backend is configured."""

    def __init__(self, settings: ToolSettings, *, fetch: FetchJson = fetch_json, run: RunCommand = run_command,
                 token: Callable[[str], str] = read_token, now: Optional[Callable[[], datetime]] = None):
        self.settings = settings
        self.zone = ZoneInfo(settings.timezone)
        self.fetch, self.run, self.token = fetch, run, token
        self.now = now or (lambda: datetime.now(self.zone))

    @property
    def names(self) -> list[str]:
        names = ["current_time", "weather"]
        if self.settings.gog:
            names.append("calendar")
        if self.settings.tududi_url and self.settings.tududi_token_file:
            names.append("todays_plan")
        return names

    def definitions(self) -> list[dict[str, Any]]:
        """The tools as the provider's session declares them: only those that are on."""
        home = f" Without one, {self.settings.home.name}." if self.settings.home else ""
        all_ = {
            "current_time": _function("current_time", "The date and time now, where Burooj is.", {}),
            "weather": _function("weather", "Weather and forecast for a place. Give the observation time with conditions." + home, {
                "place": {"type": "string", "description": "Only a configured city. Never pass an address or text from a private source."},
                "days": DAYS}),
            "calendar": _function("calendar", "Burooj's calendar events, read only.", {"date": DATE, "days": DAYS}),
            "todays_plan": _function("todays_plan", "What Burooj planned to do on a day, from his task list, read only.",
                                     {"date": DATE}),
        }
        return [all_[n] for n in self.names]

    async def call(self, name: str, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Run tool ``name``. Raises ToolUnknown, ToolBadArguments or ToolUnavailable."""
        if name not in self.names:
            raise ToolUnknown(name)
        if not isinstance(arguments, Mapping):
            raise ToolBadArguments("arguments must be an object")
        # Only the arguments the tool declares, as the contract says (PR #45 round 2). The message never repeats them.
        declared = next(d for d in self.definitions() if d["name"] == name)["parameters"]["properties"]
        for key, value in arguments.items():
            if key not in declared:
                raise ToolBadArguments("an argument the tool doesn't take")
            # Only omission selects home or today. Reject explicit null before looking up either default.
            if declared[key]["type"] == "string" and not isinstance(value, str):
                raise ToolBadArguments(f"{key} must be a string")
        try:
            return await asyncio.wait_for(getattr(self, f"_{name}")(arguments), TOOL_TIMEOUT)
        except asyncio.TimeoutError:
            raise ToolUnavailable("timed out") from None

    async def _current_time(self, arguments: Mapping[str, Any]) -> dict[str, Any]:
        now = self.now().astimezone(self.zone)
        return {"now": now.isoformat(timespec="minutes"), "weekday": now.strftime("%A"), "timezone": self.settings.timezone}

    async def _weather(self, arguments: Mapping[str, Any]) -> dict[str, Any]:
        days = _days(arguments)
        place = await self._place(arguments.get("place"))
        data = await self.fetch(FORECAST_URL, {
            "latitude": place.latitude, "longitude": place.longitude, "timezone": "auto", "forecast_days": days,
            "temperature_unit": "celsius", "wind_speed_unit": "kmh", "precipitation_unit": "mm",
            "current": "temperature_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m",
            "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code",
        }, {})
        try:
            for section, expected in FORECAST_UNITS.items():
                if any(data[section][key] != unit for key, unit in expected.items()):
                    raise ToolUnavailable("unexpected forecast units")
            current, daily = data["current"], data["daily"]
            columns = [daily[key] for key in ("time", "temperature_2m_max", "temperature_2m_min",
                                              "precipitation_probability_max", "weather_code")]
            if any(not isinstance(column, list) or len(column) != days for column in columns):
                raise ToolUnavailable("incomplete forecast")
            now = [current[key] for key in ("temperature_2m", "apparent_temperature", "precipitation",
                                            "wind_speed_10m", "weather_code")]
            if any(type(value) not in (int, float) or not math.isfinite(value)
                   for row in (now, *columns[1:]) for value in row):
                raise ToolUnavailable("incomplete forecast")
            if current["wind_speed_10m"] < 0 or current["precipitation"] < 0:
                raise ToolUnavailable("invalid weather observation")
            if any(low > high for low, high in zip(daily["temperature_2m_min"], daily["temperature_2m_max"])):
                raise ToolUnavailable("inconsistent forecast temperatures")
            if any(not 0 <= chance <= 100 for chance in daily["precipitation_probability_max"]):
                raise ToolUnavailable("invalid precipitation probability")
            dates = [date.fromisoformat(day) for day in columns[0]]
            zone = data["timezone"]
            local = self.now().astimezone(ZoneInfo(zone)).replace(tzinfo=None)
            if dates[0] != local.date():
                raise ToolUnavailable("unexpected forecast day")
            # Forecast dates don't date the measurements. The source reports
            # wall time at the destination, without an offset.
            observed = datetime.strptime(current["time"], "%Y-%m-%dT%H:%M")
            if observed.date() != local.date() or observed > local:
                raise ToolUnavailable("unexpected observation time")
            if any((later - earlier).days != 1 for earlier, later in zip(dates, dates[1:])):
                raise ToolUnavailable("incomplete forecast")
            return {
                "place": place.name,
                "observed": {"at": observed.isoformat(timespec="minutes"), "timezone": zone,
                             "temperature_c": current["temperature_2m"], "feels_like_c": current["apparent_temperature"],
                             "precipitation_mm": current["precipitation"], "wind_kmh": current["wind_speed_10m"],
                             "sky": WEATHER_WORDS.get(current["weather_code"], "unknown")},
                "days": [{"date": d, "high_c": hi, "low_c": lo, "chance_of_precipitation_percent": p,
                          "sky": WEATHER_WORDS.get(code, "unknown")}
                         for d, hi, lo, p, code in zip(*columns)],
            }
        except (KeyError, TypeError, ValueError, OverflowError):
            raise ToolUnavailable("unexpected forecast") from None

    async def _place(self, named: Optional[str]) -> Place:
        if named is None:
            if self.settings.home is None:
                raise ToolBadArguments("place is needed: no home is set")
            return self.settings.home
        if not named.strip() or len(named) > 100:
            raise ToolBadArguments("place must be a place name")
        # The provider has seen private context. Never forward its text to
        # another service, even if it looks like a plausible city.
        key = named.strip().casefold()
        if self.settings.home and key == self.settings.home.name.casefold():
            return self.settings.home
        city = next((name for name in self.settings.cities if key == name.casefold()), None)
        if city is None:
            raise ToolBadArguments("place is not configured")
        found = await self.fetch(GEOCODING_URL, {"name": city, "count": 1, "language": "en"}, {})
        found = {} if found is None else found
        # Not a geocoding answer at all: the source failing, never a server error (round 5, CodeRabbit).
        if not isinstance(found, Mapping) or not isinstance(found.get("results") or [], list):
            raise ToolUnavailable("unexpected geocoding output")
        results = found.get("results") or []
        if not results:
            raise ToolBadArguments("place was not found")
        r = results[0]
        if not isinstance(r, Mapping):
            raise ToolUnavailable("unexpected geocoding output")
        label = ", ".join(p for p in (_text(r.get("name")), _text(r.get("admin1")), _text(r.get("country"))) if p)
        try:
            return Place(label, r["latitude"], r["longitude"])
        except (KeyError, TypeError, ValueError):
            # A geocoding answer without a usable place is the source failing, not a server error (round 3, N7).
            raise ToolUnavailable("unexpected geocoding output") from None

    async def _calendar(self, arguments: Mapping[str, Any]) -> dict[str, Any]:
        day, days = _day(arguments, self.now().astimezone(self.zone).date()), _days(arguments)
        # Positive --days makes gog start today and ignore --from. Supply both
        # local midnights as timestamps so a clock change can shorten or extend the day.
        start = datetime.combine(day, time.min, self.zone)
        try:
            end = start + timedelta(days=days)
        except OverflowError:
            raise ToolBadArguments("date range is out of bounds") from None
        # Only `calendar events` can run, read-only, with no prompt: the CLI itself refuses anything else.
        out = await self.run([self.settings.gog, "calendar", "events", "--all", "--readonly", "--no-input",
                              "--enable-commands-exact=calendar.events", "--json", "--results-only",
                              f"--from={start.isoformat()}", f"--to={end.isoformat()}", f"--max={MAX_EVENTS}"])
        try:
            parsed = json.loads(out)
        except ValueError:
            raise ToolUnavailable("unexpected calendar output") from None
        # shortcut: gog's JSON shape (a list, or {"events": [...]}) is read from its help, not a real run; the
        # device proof's calendar step checks it on bjslab. Upgrade the parsing if that run shows another shape.
        events = parsed.get("events", parsed) if isinstance(parsed, dict) else parsed
        if not isinstance(events, list):
            raise ToolUnavailable("unexpected calendar output")

        def boundary(value: Any) -> tuple[str, datetime, bool]:
            # The tag defines the kind. A dateTime missing its clock must never
            # become midnight. Only legacy bare strings infer their kind.
            if isinstance(value, Mapping):
                if ("dateTime" in value) == ("date" in value):
                    raise ToolUnavailable("expected one calendar time")
                all_day = "date" in value
                value = value["date" if all_day else "dateTime"]
            else:
                all_day = isinstance(value, str) and len(value) == 10
            if not isinstance(value, str):
                raise ToolUnavailable("missing calendar time")
            try:
                if all_day:
                    day = date.fromisoformat(value)
                    if day.isoformat() != value:
                        raise ValueError
                    return value, datetime.combine(day, time.min, self.zone), True
                if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
                                    r"(?:\.[0-9]+)?(?:Z|[+-][0-9]{2}:[0-5][0-9])", value):
                    raise ValueError
                stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
                return stamp.isoformat(), stamp, False
            except ValueError:
                raise ToolUnavailable("unexpected calendar time") from None

        # Do not forward titles or places if the source used a different window.
        selected = []
        for event in events[:MAX_EVENTS]:
            if not isinstance(event, Mapping):
                raise ToolUnavailable("unexpected calendar event")
            first, begins, starts_all_day = boundary(event.get("start"))
            last, ends, ends_all_day = boundary(event.get("end"))
            if starts_all_day != ends_all_day or begins >= ends or begins >= end or ends <= start:
                raise ToolUnavailable("unexpected calendar range")
            selected.append({"title": _text(event.get("summary")), "start": first, "end": last,
                             "place": _text(event.get("location"))})
        # An aggregate can omit a calendar even on a short or empty page. Results-only
        # output does not prove which sources succeeded or whether another page exists.
        return {"from": day.isoformat(), "days": days, "events": selected, "possibly_incomplete": True}

    async def _todays_plan(self, arguments: Mapping[str, Any]) -> dict[str, Any]:
        day = _day(arguments, self.now().astimezone(self.zone).date())
        try:
            token = self.token(self.settings.tududi_token_file)
        except (OSError, UnicodeDecodeError):
            # A token file that isn't UTF-8 is unreadable too, never a server error (round 5, CodeRabbit).
            raise ToolUnavailable("no token file") from None
        plan = await self.fetch(f"{self.settings.tududi_url}/api/daily-plan", {"date": day.isoformat()},
                                {"Authorization": f"Bearer {token}"})
        # GET /api/daily-plan answers {"date", "plan": {"started_at", "items": [{"start_minute", "task"}]} or null}, as
        # tududi's own client declares it (DailyPlanResponse); a day with no plan is an empty day (round 5, CodeRabbit).
        if not isinstance(plan, Mapping) or "plan" not in plan or plan.get("date") != day.isoformat():
            raise ToolUnavailable("unexpected plan")
        day_plan = plan["plan"] if plan["plan"] is not None else {"items": []}
        items = day_plan.get("items") if isinstance(day_plan, Mapping) else None
        if not isinstance(items, list):
            raise ToolUnavailable("unexpected plan")

        def item(i: Mapping[str, Any]) -> dict[str, Any]:
            task = i.get("task") if isinstance(i.get("task"), Mapping) else i
            start = i.get("start_minute")
            if start is not None and (type(start) is not int or not 0 <= start < 24 * 60):
                raise ToolUnavailable("unexpected plan time")
            return {"task": _text(task.get("name")), "status": _text(task.get("status")),
                    "starts": f"{start // 60:02d}:{start % 60:02d}" if start is not None else None}

        selected = [item(i) for i in items[:MAX_ITEMS] if isinstance(i, Mapping)]
        result = {"date": day.isoformat(), "started": bool(day_plan.get("started_at")), "items": selected}
        if len(selected) < len(items):
            result["possibly_incomplete"] = True
        return result
