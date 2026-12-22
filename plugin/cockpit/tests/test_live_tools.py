"""The live voice's read tools (T-226; ADR 0002: read tools only), over HTTP, against fake sources: no network, no
Google, no tududi, no billing. Every tool reads; none starts a run or writes; the phone only relays their output."""

from __future__ import annotations

import asyncio
import json
import logging
from datetime import datetime
from zoneinfo import ZoneInfo

import pytest
from aiohttp.test_utils import TestClient, TestServer

from cockpit import contract, live, live_tools
from cockpit.history import MessageLog
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.ntfy import NtfyToken
from cockpit.server import create_app

from .conftest import FIXED_EPOCH, FIXED_LOG_ID, check_fixture, fixed_clock, run
from .test_contract import auth
from .test_live import BOTS_WITH_HERMES, LiveBridge, _memories

ZONE = ZoneInfo("America/Toronto")
NOW = datetime(2026, 12, 15, 9, 30, tzinfo=ZONE)
HOME = live_tools.Place("Toronto", 43.65, -79.38)
CONFIGURED = live_tools.ToolSettings(home=HOME, cities=("Hamilton",), gog="/opt/gog", tududi_url="https://tududi.example",
                                     tududi_token_file="/secret/agent.env")
TOKEN = "tududi-test-token"

FORECAST = {
    "timezone": "America/Toronto",
    "current_units": {"temperature_2m": "°C", "apparent_temperature": "°C", "precipitation": "mm", "wind_speed_10m": "km/h"},
    "daily_units": {"temperature_2m_max": "°C", "temperature_2m_min": "°C", "precipitation_probability_max": "%"},
    "current": {"time": "2026-12-15T09:15", "temperature_2m": -3.1, "apparent_temperature": -8.0, "precipitation": 0.2, "weather_code": 71,
                "wind_speed_10m": 18.0},
    "daily": {"time": ["2026-12-15", "2026-12-16"], "temperature_2m_max": [-1.0, 2.0],
              "temperature_2m_min": [-6.5, -3.0], "precipitation_probability_max": [60, 25], "weather_code": [73, 3]},
}
GEOCODED = {"results": [{"name": "Hamilton", "admin1": "Ontario", "country": "Canada", "latitude": 43.25,
                         "longitude": -79.84}]}
EVENTS = [{"summary": "Dentist", "start": {"dateTime": "2026-12-15T14:00:00-05:00"},
           "end": {"dateTime": "2026-12-15T15:00:00-05:00"}, "location": "Main St"}]
# The shape tududi's own client declares for GET /api/daily-plan (DailyPlanResponse): the plan sits under "plan".
PLAN = {"date": "2026-12-15", "plan": {"started_at": "2026-12-15T08:00:00Z", "items": [
    {"start_minute": 600, "task": {"name": "Buy cat food", "status": "not_started"}},
    {"start_minute": None, "task": {"name": "Call the depot", "status": "in_progress"}}]}}


class Sources:
    """What the tools would reach, scripted, with every request kept."""

    def __init__(self):
        self.fetched: list[tuple[str, dict, dict]] = []
        self.ran: list[list[str]] = []
        self.tokens: list[str] = []
        self.fail = False

    async def fetch(self, url, params, headers):
        self.fetched.append((url, dict(params), dict(headers)))
        if self.fail:
            raise live_tools.ToolUnavailable("unreachable")
        if url == live_tools.GEOCODING_URL:
            return GEOCODED if params["name"] != "Nowhereville" else {}
        if url == live_tools.FORECAST_URL:
            daily = {k: v[:params["forecast_days"]] for k, v in FORECAST["daily"].items()}
            return {**FORECAST, "daily": daily}
        if url.endswith("/api/daily-plan"):
            return PLAN if params["date"] == PLAN["date"] else {"date": params["date"], "plan": None}
        raise AssertionError(url)

    async def run(self, args):
        self.ran.append(args)
        if self.fail:
            raise live_tools.ToolUnavailable("timed out")
        # The fixture has one event today. With positive --days, gog v0.34.1
        # uses today even when the command also specifies a different --from.
        today = any(a.startswith("--days=") or a.startswith("--from=2026-12-15") for a in args)
        return json.dumps(EVENTS if today else [])

    def token(self, path):
        self.tokens.append(path)
        return TOKEN

    def tools(self, settings=CONFIGURED):
        return live_tools.Tools(settings, fetch=self.fetch, run=self.run, token=self.token, now=lambda: NOW)


def _call(tools, name, arguments=None):
    return run(tools.call(name, arguments or {}))


# The tools ----------------------------------------------------------------------------------------


def test_calendar_text_cannot_be_forwarded_to_geocoding():
    sources = Sources()
    tools = sources.tools()
    private = _call(tools, "calendar")["events"][0]["place"]
    for place in (private, "Hamilton " + private, "Hamilton", "Confidential appointment"):
        target = sources.tools(live_tools.ToolSettings()) if place == "Hamilton" else tools
        with pytest.raises(live_tools.ToolBadArguments) as refused:
            _call(target, "weather", {"place": place})
        assert place not in str(refused.value)
    assert not sources.fetched


def test_weather_only_sends_the_configured_name():
    settings, problems = live_tools.settings_from_config({"cities": ["Hamilton"]})
    assert not problems
    sources = Sources()
    _call(sources.tools(settings), "weather", {"place": " HAMILTON "})
    assert sources.fetched[0][1]["name"] == "Hamilton"
    for invalid in ("Hamilton", ["Hamilton", None], [" "], ["x" * 101]):
        settings, problems = live_tools.settings_from_config({"cities": invalid})
        assert problems and not settings.cities


def test_weather_units_request_matches_the_labels():
    sources = Sources()
    _call(sources.tools(), "weather")
    _, params, _ = sources.fetched[0]
    assert params["temperature_unit"] == "celsius"
    assert params["wind_speed_unit"] == "kmh"
    assert params["precipitation_unit"] == "mm"


@pytest.mark.parametrize(("section", "field", "unit"), [
    ("current_units", "temperature_2m", "°F"), ("current_units", "wind_speed_10m", "mph"),
    ("current_units", "precipitation", "inch"), ("current_units", "apparent_temperature", None),
    ("daily_units", "temperature_2m_max", "°F"), ("daily_units", "temperature_2m_min", "°F"),
    ("daily_units", "precipitation_probability_max", "fraction"),
])
def test_weather_units_reject_conflicting_labels(monkeypatch, section, field, unit):
    monkeypatch.setitem(FORECAST[section], field, unit)
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather")


@pytest.mark.parametrize("section", ["current_units", "daily_units"])
def test_weather_units_are_required_before_using_the_measurements(monkeypatch, section):
    monkeypatch.delitem(FORECAST, section)
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather")


def test_forecast_requires_a_complete_row_for_each_requested_day(monkeypatch):
    daily = FORECAST["daily"]
    tools = Sources().tools()
    assert [day["date"] for day in _call(tools, "weather", {"days": 2})["days"]] == daily["time"]
    for field in daily:
        monkeypatch.setitem(FORECAST, "daily", {**daily, field: daily[field][:1]})
        with pytest.raises(live_tools.ToolUnavailable):
            _call(tools, "weather", {"days": 2})
    monkeypatch.setitem(FORECAST, "daily", {key: values[:1] for key, values in daily.items()})
    with pytest.raises(live_tools.ToolUnavailable):
        _call(tools, "weather", {"days": 2})


@pytest.mark.parametrize("second", ["2026-12-15", "2026-12-14", "2026-12-17", "not-a-date", None])
def test_forecast_requires_distinct_consecutive_dates(monkeypatch, second):
    monkeypatch.setitem(FORECAST["daily"], "time", ["2026-12-15", second])
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather", {"days": 2})


def test_forecast_probability_includes_both_endpoints(monkeypatch):
    monkeypatch.setitem(FORECAST["daily"], "precipitation_probability_max", [0, 100])
    days = _call(Sources().tools(), "weather", {"days": 2})["days"]
    assert [day["chance_of_precipitation_percent"] for day in days] == [0, 100]


@pytest.mark.parametrize("chances", [[0, 125], [-0.1, 100], [100.1, 50]])
def test_forecast_probability_cannot_leave_the_percentage_range(monkeypatch, chances):
    monkeypatch.setitem(FORECAST["daily"], "precipitation_probability_max", chances)
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather", {"days": 2})


@pytest.mark.parametrize(("section", "field", "bad"), [
    ("current", "wind_speed_10m", -1),
    ("current", "precipitation", -0.01),
    ("daily", "temperature_2m_min", [-6.5, 2.5]),
    ("daily", "temperature_2m_max", [-7, 2]),
])
def test_weather_bounds_reject_inconsistent_measurements(monkeypatch, section, field, bad):
    monkeypatch.setitem(FORECAST[section], field, bad)
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather", {"days": 2})


def test_weather_bounds_allow_calm_dry_days_and_equal_freezing_temperatures(monkeypatch):
    monkeypatch.setitem(FORECAST["current"], "wind_speed_10m", 0)
    monkeypatch.setitem(FORECAST["current"], "precipitation", 0)
    monkeypatch.setitem(FORECAST["daily"], "temperature_2m_min", [-1.0, 2.0])
    report = _call(Sources().tools(), "weather", {"days": 2})
    assert report["observed"]["wind_kmh"] == report["observed"]["precipitation_mm"] == 0
    assert report["days"][0]["low_c"] == report["days"][0]["high_c"] == -1.0


@pytest.mark.parametrize("missing", [None, "2", False, float("nan"), float("inf")])
def test_forecast_requires_finite_measurements_in_every_row(monkeypatch, missing):
    for key, values in FORECAST["daily"].items():
        if key != "time":
            with monkeypatch.context() as patch:
                patch.setitem(FORECAST["daily"], key, [values[0], missing])
                with pytest.raises(live_tools.ToolUnavailable):
                    _call(Sources().tools(), "weather", {"days": 2})
    for key in FORECAST["current"]:
        with monkeypatch.context() as patch:
            patch.setitem(FORECAST["current"], key, missing)
            with pytest.raises(live_tools.ToolUnavailable):
                _call(Sources().tools(), "weather", {"days": 2})


@pytest.mark.parametrize("days", [1, 2])
@pytest.mark.parametrize("zone", ["America/Toronto", "Not/AZone", None])
def test_forecast_must_start_today_where_requested(monkeypatch, days, zone):
    monkeypatch.setitem(FORECAST, "timezone", zone)
    monkeypatch.setitem(FORECAST["daily"], "time", ["2026-12-14", "2026-12-15"])
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather", {"days": days})


def test_forecast_today_can_differ_from_the_callers_day(monkeypatch):
    monkeypatch.setitem(FORECAST, "timezone", "Pacific/Auckland")
    monkeypatch.setitem(FORECAST["current"], "time", "2026-12-16T03:15")
    monkeypatch.setitem(FORECAST["daily"], "time", ["2026-12-16", "2026-12-17"])
    assert _call(Sources().tools(), "weather")["days"][0]["date"] == "2026-12-16"


@pytest.mark.parametrize("stamp", ["2026-12-14T09:15", "2026-12-15T12:15", "2026-12-15", None])
def test_weather_requires_a_timed_reading_from_today(monkeypatch, stamp):
    monkeypatch.setitem(FORECAST["current"], "time", stamp)
    with pytest.raises(live_tools.ToolUnavailable):
        _call(Sources().tools(), "weather")


def test_the_read_tools_return_data():
    sources = Sources()
    tools = sources.tools()

    assert _call(tools, "current_time") == {"now": "2026-12-15T09:30-05:00", "weekday": "Tuesday",
                                            "timezone": "America/Toronto"}
    weather = _call(tools, "weather")
    assert weather["place"] == "Toronto"
    assert weather["observed"] == {"at": "2026-12-15T09:15", "timezone": "America/Toronto",
                              "temperature_c": -3.1, "feels_like_c": -8.0, "precipitation_mm": 0.2, "wind_kmh": 18.0,
                              "sky": "light snow"}
    assert weather["days"] == [{"date": "2026-12-15", "high_c": -1.0, "low_c": -6.5, "chance_of_precipitation_percent": 60,
                                "sky": "snow"}]
    assert _call(tools, "weather", {"place": "Hamilton"})["place"] == "Hamilton, Ontario, Canada"
    assert _call(tools, "calendar") == {"from": "2026-12-15", "days": 1, "possibly_incomplete": True, "events": [
        {"title": "Dentist", "start": "2026-12-15T14:00:00-05:00", "end": "2026-12-15T15:00:00-05:00",
         "place": "Main St"}]}
    assert _call(tools, "todays_plan") == {"date": "2026-12-15", "started": True, "items": [
        {"task": "Buy cat food", "status": "not_started", "starts": "10:00"},
        {"task": "Call the depot", "status": "in_progress", "starts": None}]}


@pytest.mark.parametrize("count,envelope", [(0, False), (0, True), (14, False), (14, True), (15, False), (16, False)])
def test_calendar_discloses_incomplete_coverage_even_when_empty(count, envelope):
    async def events(args):
        assert "--all" in args and "--max=15" in args
        entries = [dict(EVENTS[0], summary=f"Meeting {i}") for i in range(count)]
        # Results-only output can look just like a complete list after a source failed.
        return json.dumps({"events": entries, "nextPageTokens": ["private-cursor"]} if envelope else entries)

    tools = live_tools.Tools(CONFIGURED, now=lambda: NOW, run=events)
    result = _call(tools, "calendar")
    assert len(result["events"]) == min(count, 15)
    assert "Meeting 15" not in str(result) and "private-cursor" not in str(result)
    assert result.get("possibly_incomplete") is True


@pytest.mark.parametrize("count,partial", [(20, False), (21, True)])
def test_plan_discloses_an_omitted_task_without_revealing_it(count, partial):
    async def plan(url, params, headers):
        return {"date": params["date"], "plan": {"items": [{"name": f"Task {i}"} for i in range(count)]}}

    tools = live_tools.Tools(CONFIGURED, now=lambda: NOW, fetch=plan, token=Sources().token)
    result = _call(tools, "todays_plan")
    assert len(result["items"]) == 20 and "Task 20" not in str(result)
    assert result.get("possibly_incomplete", False) is partial


@pytest.mark.parametrize("minute", [True, False, -1, 1440, 1500, 1.5, "480"])
def test_plan_rejects_an_invalid_minute(minute):
    async def plan(url, params, headers):
        return {"date": params["date"], "plan": {"items": [{"start_minute": minute}]}}

    with pytest.raises(live_tools.ToolUnavailable):
        _call(live_tools.Tools(CONFIGURED, now=lambda: NOW, fetch=plan, token=Sources().token), "todays_plan")


def test_each_source_is_reached_read_only():
    sources = Sources()
    tools = sources.tools()
    answer = _call(tools, "calendar", {"date": "2026-12-16", "days": 2})
    assert answer == {"from": "2026-12-16", "days": 2, "events": [], "possibly_incomplete": True}
    _call(tools, "todays_plan", {"date": "2026-12-16"})

    # gog runs one command, read-only, and itself refuses every other command.
    assert len(sources.ran) == 1
    args = sources.ran[0]
    assert args[:3] == ["/opt/gog", "calendar", "events"]
    assert "--readonly" in args and "--no-input" in args and "--enable-commands-exact=calendar.events" in args
    assert "--from=2026-12-16T00:00:00-05:00" in args and "--to=2026-12-18T00:00:00-05:00" in args
    assert not any(a.startswith("--days") for a in args)
    # tududi is read with GET only (the fetch seam has no other method), with its token from the protected file.
    url, params, headers = sources.fetched[-1]
    assert url == "https://tududi.example/api/daily-plan" and params == {"date": "2026-12-16"}
    assert headers == {"Authorization": f"Bearer {TOKEN}"}
    assert sources.tokens == ["/secret/agent.env"]


@pytest.mark.parametrize("day,start,end", [
    ("2026-03-08", "2026-03-08T00:00:00-05:00", "2026-03-09T00:00:00-04:00"),
    ("2026-11-01", "2026-11-01T00:00:00-04:00", "2026-11-02T00:00:00-05:00"),
])
def test_calendar_uses_local_midnights_across_clock_changes(day, start, end):
    sources = Sources()
    _call(sources.tools(), "calendar", {"date": day})
    args, = sources.ran
    assert f"--from={start}" in args and f"--to={end}" in args


def test_calendar_rejects_an_unrepresentable_end_before_reading():
    sources = Sources()
    with pytest.raises(live_tools.ToolBadArguments):
        _call(sources.tools(), "calendar", {"date": "9999-12-31"})
    assert sources.ran == []


def test_calendar_does_not_return_another_days_private_event():
    async def wrong_day(args):
        return json.dumps(EVENTS)

    tools = live_tools.Tools(CONFIGURED, now=lambda: NOW, run=wrong_day)
    with pytest.raises(live_tools.ToolUnavailable) as exc:
        _call(tools, "calendar", {"date": "2026-12-16"})
    assert "Dentist" not in str(exc.value) and "Main St" not in str(exc.value)


def test_calendar_includes_overlapping_and_all_day_events():
    async def events(args):
        return json.dumps([
            {"summary": "Night shift", "start": {"dateTime": "2026-12-15T04:00:00Z"},
             "end": {"dateTime": "2026-12-15T06:00:00Z"}},
            {"summary": "All day", "start": {"date": "2026-12-15"}, "end": {"date": "2026-12-16"}},
        ])

    result = _call(live_tools.Tools(CONFIGURED, now=lambda: NOW, run=events), "calendar")
    assert [event["title"] for event in result["events"]] == ["Night shift", "All day"]


@pytest.mark.parametrize("start,end", [
    ("2026-12-14", "2026-12-15"), ("2026-12-16", "2026-12-17"),
    ("2026-12-15T09:00:00", "2026-12-15T10:00:00"), (None, None),
    ({"dateTime": "2026-12-15"}, {"dateTime": "2026-12-16"}),
    ({"date": "2026-12-15T09:00:00-05:00"}, {"date": "2026-12-15T10:00:00-05:00"}),
    ({"date": "2026-12-15"}, EVENTS[0]["end"]),
    (EVENTS[0]["start"], {"date": "2026-12-16"}),
    ({"dateTime": "2026-12-15T09:00:00"}, EVENTS[0]["end"]),
    ({"dateTime": "2026-12-15T09:00:00-05:00", "date": "2026-12-17"}, EVENTS[0]["end"]),
    (EVENTS[0]["start"], {"dateTime": "2026-12-15T17:00:00-05:00", "date": "2026-12-14"}),
])
def test_calendar_withholds_the_whole_result_on_unverified_bounds(start, end):
    async def events(args):
        return json.dumps(EVENTS + [{"summary": "Outside", "start": start, "end": end}])

    with pytest.raises(live_tools.ToolUnavailable):
        _call(live_tools.Tools(CONFIGURED, now=lambda: NOW, run=events), "calendar")


@pytest.mark.parametrize("tool", ["calendar", "todays_plan"])
def test_nested_fields_never_become_spoken_text(tool):
    nested = {"private": "synthetic-marker"}

    async def events(args):
        return json.dumps([dict(EVENTS[0], summary=nested, location=[nested])])

    async def plan(url, params, headers):
        return {"date": PLAN["date"], "plan": {"items": [{"task": {"name": nested, "status": [nested]}}]}}

    tools = live_tools.Tools(CONFIGURED, now=lambda: NOW, run=events, fetch=plan, token=lambda _: TOKEN)
    result = _call(tools, tool)
    assert "synthetic-marker" not in json.dumps(result)
    if tool == "calendar":
        assert result["events"][0]["title"] == result["events"][0]["place"] == ""
    else:
        assert result["items"][0]["task"] == result["items"][0]["status"] == ""


def test_plan_does_not_relabel_another_days_private_tasks():
    async def wrong_day(url, params, headers):
        return PLAN

    tools = live_tools.Tools(CONFIGURED, now=lambda: NOW, fetch=wrong_day, token=lambda _: TOKEN)
    with pytest.raises(live_tools.ToolUnavailable):
        _call(tools, "todays_plan", {"date": "2026-12-16"})


def test_calendar_and_the_plan_are_off_until_configured():
    tools = Sources().tools(live_tools.ToolSettings())
    assert tools.names == ["current_time", "weather"]
    assert [d["name"] for d in tools.definitions()] == ["current_time", "weather"]
    for name in ("calendar", "todays_plan", "create_task", "send_message"):
        try:
            _call(tools, name)
        except live_tools.ToolUnknown:
            continue
        raise AssertionError(f"{name} ran")


@pytest.mark.parametrize("name", ["calendar", "todays_plan"])
@pytest.mark.parametrize("value", ["2026-W51-1", "20261215"])
def test_noncanonical_dates_cannot_read_a_private_source(name, value):
    sources = Sources()
    with pytest.raises(live_tools.ToolBadArguments, match="YYYY-MM-DD"):
        _call(sources.tools(), name, {"date": value})
    assert not sources.ran and not sources.fetched and not sources.tokens


def test_bad_arguments_are_refused_by_name_only():
    tools = Sources().tools()
    for name, arguments in (("weather", {"days": 0}), ("weather", {"place": "Nowhereville"}),
                            ("calendar", {"date": "tomorrow"}), ("calendar", {"days": 30})):
        try:
            _call(tools, name, arguments)
        except live_tools.ToolBadArguments as exc:
            assert "Nowhereville" not in str(exc) and "tomorrow" not in str(exc)
            continue
        raise AssertionError(f"{name} {arguments} ran")
    # An argument the tool doesn't declare is refused, as the contract says, without repeating it (PR #45 round 2).
    for name, arguments in (("current_time", {"zone": "UTC"}), ("weather", {"city": "Hamilton"}),
                            ("todays_plan", {"date": "2026-12-16", "list": "work"})):
        try:
            _call(tools, name, arguments)
        except live_tools.ToolBadArguments as exc:
            assert "city" not in str(exc) and "Hamilton" not in str(exc) and "work" not in str(exc)
            continue
        raise AssertionError(f"{name} {arguments} ran")
    # Weather with no place and no home asks for a place.
    try:
        _call(Sources().tools(live_tools.ToolSettings()), "weather")
    except live_tools.ToolBadArguments as exc:
        assert "place" in str(exc)
    else:
        raise AssertionError("weather ran without a place")


def test_a_tool_call_has_one_deadline_for_every_source_it_reaches(monkeypatch):
    # PR #45 round 2 (Opus 7, Sonnet 7): a named place's weather is two fetches in a row, each once allowed 4 s, against
    # the app's 5 s. Each fetch here is within the deadline; the two together are not.
    monkeypatch.setattr(live_tools, "TOOL_TIMEOUT", 0.2)
    sources = Sources()
    slow = sources.fetch

    async def fetch(url, params, headers):
        await asyncio.sleep(0.15)
        return await slow(url, params, headers)

    tools = live_tools.Tools(CONFIGURED, fetch=fetch, run=sources.run, token=sources.token, now=lambda: NOW)
    try:
        _call(tools, "weather", {"place": "Hamilton"})
    except live_tools.ToolUnavailable as exc:
        assert str(exc) == "timed out"
    else:
        raise AssertionError("ran past the deadline")
    assert [url for url, _p, _h in sources.fetched] == [live_tools.GEOCODING_URL]


def test_a_command_the_tool_call_deadline_cuts_off_is_killed(monkeypatch):
    # PR #45 round 3 (Sonnet 5, Opus N7): the call's own deadline cancels run_command before its inner timeout fires,
    # and a CancelledError skipped the kill, so a hung `gog` outlived the call. Whatever ends the wait, it is killed.
    made = []
    spawn = asyncio.create_subprocess_exec

    async def keep(*args, **kwargs):
        proc = await spawn(*args, **kwargs)
        made.append(proc)
        return proc

    monkeypatch.setattr(asyncio, "create_subprocess_exec", keep)

    async def go():
        try:
            await asyncio.wait_for(live_tools.run_command(["sleep", "30"]), 0.3)
        except (asyncio.TimeoutError, live_tools.ToolUnavailable):
            pass
        return await asyncio.wait_for(made[0].wait(), 2)

    assert run(go()) != 0


def test_a_geocoding_answer_with_no_coordinates_is_the_source_failing():
    sources = Sources()

    async def fetch(url, params, headers):
        if url == live_tools.GEOCODING_URL:
            return {"results": [{"name": "Hamilton"}]}
        return await sources.fetch(url, params, headers)

    tools = live_tools.Tools(CONFIGURED, fetch=fetch, run=sources.run, token=sources.token, now=lambda: NOW)
    try:
        _call(tools, "weather", {"place": "Hamilton"})
    except live_tools.ToolUnavailable as exc:
        assert str(exc) == "unexpected geocoding output"
    else:
        raise AssertionError("a place with no coordinates was used")


def test_a_day_with_no_plan_is_an_empty_day_and_an_odd_answer_is_the_source_failing():
    sources = Sources()
    answer = {}

    async def fetch(url, params, headers):
        if url.endswith("/api/daily-plan"):
            return answer["plan"]
        return await sources.fetch(url, params, headers)

    tools = live_tools.Tools(CONFIGURED, fetch=fetch, run=sources.run, token=sources.token, now=lambda: NOW)
    answer["plan"] = {"date": "2026-12-15", "plan": None}
    assert _call(tools, "todays_plan") == {"date": "2026-12-15", "started": False, "items": []}
    for odd in ({"items": []}, {"plan": {"items": "x"}}, [], None):
        answer["plan"] = odd
        try:
            _call(tools, "todays_plan")
        except live_tools.ToolUnavailable as exc:
            assert str(exc) == "unexpected plan"
        else:
            raise AssertionError(f"an odd plan answer was read: {odd!r}")


@pytest.mark.parametrize("field,bad", [
    ("latitude", True), ("longitude", False), ("latitude", 91), ("longitude", -181),
    ("latitude", float("nan")), ("longitude", float("inf")), ("latitude", "43.25"),
])
def test_invalid_coordinates_cannot_request_a_forecast(monkeypatch, field, bad):
    monkeypatch.setitem(GEOCODED["results"][0], field, bad)
    sources = Sources()
    with pytest.raises(live_tools.ToolUnavailable, match="unexpected geocoding output"):
        _call(sources.tools(), "weather", {"place": "Hamilton"})
    assert [url for url, _, _ in sources.fetched] == [live_tools.GEOCODING_URL]


def test_odd_geocoding_answers_are_the_source_failing():
    sources = Sources()
    answer = {}

    async def fetch(url, params, headers):
        if url == live_tools.GEOCODING_URL:
            return answer["geo"]
        return await sources.fetch(url, params, headers)

    tools = live_tools.Tools(CONFIGURED, fetch=fetch, run=sources.run, token=sources.token, now=lambda: NOW)
    for odd in ([], "x", {"results": "x"}, {"results": ["x"]}, {"results": [{"name": "X", "latitude": "bad", "longitude": 0}]}):
        answer["geo"] = odd
        try:
            _call(tools, "weather", {"place": "Hamilton"})
        except live_tools.ToolUnavailable as exc:
            assert str(exc) == "unexpected geocoding output", odd
        else:
            raise AssertionError(f"an odd geocoding answer was used: {odd!r}")


def test_a_token_file_that_is_not_utf8_is_no_token_file(tmp_path):
    secret = tmp_path / "agent.env"
    secret.write_bytes(b"TUDUDI_API_TOKEN=\xff\xfe\n")
    secret.chmod(0o600)
    sources = Sources()
    tools = live_tools.Tools(CONFIGURED, fetch=sources.fetch, run=sources.run,
                             token=lambda path: live_tools.read_token(str(secret)), now=lambda: NOW)
    try:
        _call(tools, "todays_plan")
    except live_tools.ToolUnavailable as exc:
        assert str(exc) == "no token file"
    else:
        raise AssertionError("an undecodable token file was read")


def test_the_token_file_must_be_owner_only(tmp_path):
    secret = tmp_path / "agent.env"
    secret.write_text("TUDUDI_API_TOKEN='abc123'\n", "utf-8")
    secret.chmod(0o600)
    assert live_tools.read_token(str(secret)) == "abc123"
    secret.chmod(0o644)
    try:
        live_tools.read_token(str(secret))
    except live_tools.ToolUnavailable:
        pass
    else:
        raise AssertionError("a world-readable token was read")


@pytest.mark.parametrize("bad", [True, False, "43.25", float("nan"), float("inf"), 181])
def test_invalid_home_coordinates_disable_unnamed_forecasts(bad):
    for field in ("latitude", "longitude"):
        settings, problems = live_tools.settings_from_config({"home": {"name": "Home", "latitude": 43, "longitude": -79, field: bad}})
        assert settings.home is None and len(problems) == 1
        sources = Sources()
        with pytest.raises(live_tools.ToolBadArguments, match="place is needed"):
            _call(sources.tools(settings), "weather")
        assert not sources.fetched


def test_config_turns_tools_on_and_names_its_problems():
    settings, problems = live_tools.settings_from_config({
        "timezone": "America/Toronto", "home": {"name": "Toronto", "latitude": 43.65, "longitude": -79.38},
        "calendar": {"gog": "/home/admin/.local/bin/gog"},
        "tududi": {"url": "https://tududi.example/", "token_file": "~/.config/tududi/agent.env"}})
    assert problems == []
    assert settings.tududi_url == "https://tududi.example" and settings.gog == "/home/admin/.local/bin/gog"
    off, problems = live_tools.settings_from_config({"timezone": "Mars/Base", "home": {"name": "x"},
                                                     "calendar": {}, "tududi": {"url": "http://plain"}})
    assert off == live_tools.ToolSettings()
    assert len(problems) == 4
    whole, _ = live.from_config({"tools": {"calendar": {"gog": "/opt/gog"}}})
    assert whole.tools.gog == "/opt/gog"


# Over HTTP ----------------------------------------------------------------------------------------


def _setup(tmp_path, sources):
    keys = DeviceKeyStore(tmp_path / "devices.json")
    device_key = keys.issue("radio-test")
    hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH, log=MessageLog(log_id=FIXED_LOG_ID))
    bridge = LiveBridge(hub, _memories(tmp_path))

    async def listed():
        return BOTS_WITH_HERMES

    bridge.list_bots = listed
    livemode = live.Live(live.Settings(tools=CONFIGURED), key=NtfyToken(env={}, env_name=live.KEY_ENV, label="key"),
                         tools=sources.tools())
    return create_app(bridge, keys, hub, heartbeat_seconds=0.2, live=livemode), device_key, hub, bridge


def _over_http(tmp_path, go, sources=None):
    sources = sources or Sources()
    app, device_key, hub, bridge = _setup(tmp_path, sources)

    async def main():
        client = TestClient(TestServer(app))
        await client.start_server()
        try:
            return await go(client, device_key)
        finally:
            await client.close()

    return run(main()), app, hub, bridge


def test_a_tool_call_over_http_returns_its_result(tmp_path):
    async def go(client, key):
        resp = await client.post("/cockpit/v0/live/tools/todays_plan", json={"arguments": {}}, headers=auth(key))
        return resp.status, resp.headers.get("Cache-Control"), await resp.json()

    (status, cache, body), _app, _hub, _bridge = _over_http(tmp_path, go)
    assert status == 200 and cache == "no-store"
    assert body["contract"] == contract.CONTRACT_VERSION and body["tool"] == "todays_plan"
    assert body["result"]["items"][0]["task"] == "Buy cat food"
    check_fixture("live-tool.json", body)


@pytest.mark.parametrize("name,field", [("weather", "place"), ("calendar", "date"), ("todays_plan", "date")])
@pytest.mark.parametrize("value", [None, 20261216, False, [], {}])
def test_non_string_place_or_date_is_rejected_before_reading(tmp_path, name, field, value):
    sources = Sources()

    async def go(client, key):
        data = {"arguments": {field: value}}
        resp = await client.post(f"/cockpit/v0/live/tools/{name}", json=data, headers=auth(key))
        return resp.status, await resp.json()

    (status, body), _app, _hub, _bridge = _over_http(tmp_path, go, sources)
    assert status == 400 and body["error"]["code"] == "bad_request"
    assert field in body["error"]["message"] and json.dumps(value) not in body["error"]["message"]
    assert "result" not in body
    assert sources.fetched == sources.ran == sources.tokens == []


def test_a_tool_call_starts_no_run_and_writes_nothing(tmp_path, caplog):
    caplog.set_level(logging.INFO, logger="cockpit")

    async def go(client, key):
        statuses = []
        for name, arguments in CALLS_WITH_ARGUMENTS:
            r = await client.post(f"/cockpit/v0/live/tools/{name}", json={"arguments": arguments}, headers=auth(key))
            statuses.append(r.status)
        return statuses

    statuses, app, hub, bridge = _over_http(tmp_path, go)
    pages = [run(hub.log.page(bot["id"])) for bot in BOTS_WITH_HERMES]
    radio = run(hub.log.page(contract.RADIO_CONVERSATION))
    assert statuses == [200, 200, 200, 200]
    # No bot was sent anything, no Hermes Agent session was reached, and nothing went into the log.
    assert bridge.sent == []
    assert not hasattr(bridge, "append_transcript")
    assert all(not page["messages"] for page in pages) and not radio["messages"]
    # The log has each tool's name and outcome, never what it returned or was asked.
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert logged.count("no run started") == 4
    for secret in ("Dentist", "Buy cat food", "Main St", TOKEN, "Toronto", *ARGUMENT_WORDS):
        assert secret not in logged


# What each tool was asked, and the words of it that must never reach a log line (Sonnet P4b, P4c on #45).
CALLS_WITH_ARGUMENTS = (("current_time", {}), ("weather", {"place": "Hamilton", "days": 2}),
                        ("calendar", {"date": "2026-12-16", "days": 3}), ("todays_plan", {"date": "2026-12-17"}))
ARGUMENT_WORDS = ("Hamilton", "2026-12-16", "2026-12-17")


def test_a_tool_that_fails_logs_neither_what_it_was_asked_nor_why_in_its_words(tmp_path, caplog):
    caplog.set_level(logging.INFO, logger="cockpit")
    sources = Sources()
    sources.fail = True

    async def go(client, key):
        statuses = []
        for name, arguments in CALLS_WITH_ARGUMENTS[1:]:
            r = await client.post(f"/cockpit/v0/live/tools/{name}", json={"arguments": arguments}, headers=auth(key))
            statuses.append(r.status)
        return statuses

    statuses, _app, _hub, _bridge = _over_http(tmp_path, go, sources)
    assert statuses == [503, 503, 503]
    logged = "\n".join(r.getMessage() for r in caplog.records)
    assert logged.count("cockpit: live tool") >= 3
    for secret in (*ARGUMENT_WORDS, TOKEN):
        assert secret not in logged


def test_the_tools_route_only_reads(tmp_path):
    async def go(client, key):
        writes = []
        for method in ("GET", "PUT", "PATCH", "DELETE"):
            r = await client.request(method, "/cockpit/v0/live/tools/todays_plan", headers=auth(key), json={})
            writes.append(r.status)
        unauthenticated = await client.post("/cockpit/v0/live/tools/current_time", json={"arguments": {}})
        return writes, unauthenticated.status

    (writes, unauthenticated), app, _hub, _bridge = _over_http(tmp_path, go)
    assert writes == [405, 405, 405, 405]
    assert unauthenticated == 401
    # Every live route, and what it may do: mint, read a tool or a summary, keep Radio's own conversation.
    live_routes = {(r.method, r.resource.canonical) for r in app.router.routes()
                   if "/live/" in r.resource.canonical or r.resource.canonical.endswith("/summary")}
    assert live_routes - {("HEAD", "/cockpit/v0/bots/{bot}/summary")} == {
        ("POST", "/cockpit/v0/live/credential"), ("POST", "/cockpit/v0/live/tools/{name}"),
        ("POST", "/cockpit/v0/live/transcript"), ("GET", "/cockpit/v0/bots/{bot}/summary")}


def test_a_tool_that_fails_says_so_and_an_unknown_one_is_refused(tmp_path):
    sources = Sources()
    sources.fail = True

    async def go(client, key):
        out = []
        for name, arguments in (("weather", {}), ("create_task", {"name": "buy cat food"}), ("weather", {"days": 99})):
            r = await client.post(f"/cockpit/v0/live/tools/{name}", json={"arguments": arguments}, headers=auth(key))
            out.append((r.status, (await r.json())["error"]["code"]))
        return out

    out, _app, _hub, bridge = _over_http(tmp_path, go, sources)
    assert out == [(503, "tool_unavailable"), (404, "unknown_tool"), (400, "bad_request")]
    assert bridge.sent == []


def test_the_minted_session_declares_only_the_read_tools():
    sources = Sources()
    seen = {}

    class Provider:
        async def client_secret(self, key, session, ttl_seconds):
            seen.update(session)
            return live.Credential("ek_test", 1_800_000_600)

    livemode = live.Live(live.Settings(tools=CONFIGURED), provider=Provider(),
                         key=NtfyToken(env={live.KEY_ENV: "sk-test"}, env_name=live.KEY_ENV, label="key"),
                         tools=sources.tools())

    async def summary_of(_bot):
        return {"summary": ""}

    credential = run(livemode.mint("otto", "Otto", summary_of))
    assert credential["read_tools"] == [t["name"] for t in seen["tools"]]
    assert [t["name"] for t in seen["tools"]] == ["current_time", "weather", "calendar", "todays_plan"]
    assert all(t["type"] == "function" for t in seen["tools"]) and seen["tool_choice"] == "auto"
    assert "only look things up" in seen["instructions"]
    assert "possibly_incomplete" in seen["instructions"] and "Never infer availability" in seen["instructions"]
    assert "passing it on" in seen["instructions"] and "has finished" in seen["instructions"]
