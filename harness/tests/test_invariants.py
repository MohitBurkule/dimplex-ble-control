"""Invariant checks and the driver CLI, driven by small stubs (fast, no radio or emulator)."""
import asyncio
import json
import time

from harness import run as driver_mod
from harness.invariants import Checker, reading_age


def ms(offset=0):
    return int(time.time() * 1000) + offset


class StubNode:
    def __init__(self, name, labels=("Living room",), hub_enabled=True, poll=1.0):
        self.name = name
        self.cfg = {"hubEnabled": hub_enabled, "pollSeconds": poll,
                    "heaters": [{"label": label, "address": f"AA:{label[:2]}",
                                 "pin": "000000"} for label in labels]}
        self.status = {"hub": name, "interval": int(poll), "heaters": []}
        self.history = {}
        self.dump_data = {"node": name, "heaters": [], "commands": [], "remote": {},
                          "db": {"readings": 0}, "threads": 1}
        self.crashes_data = []
        self.token_protected = True
        self.calls = []

    async def get(self, path, **kw):
        self.calls.append(("GET", path))
        if path.startswith("/api/status"):
            if kw.get("token") not in (None, "harness-token") and self.token_protected:
                raise RuntimeError("GET /api/status -> 401: unauthorized")
            return self.status
        if path.startswith("/api/history"):
            return {"history": self.history.get(_heater_of(path), [])}
        if path.startswith("/debug/health"):
            return {"ok": True}
        raise RuntimeError(f"unexpected GET {path}")

    async def request(self, method, path, body=None, token=None, **kw):
        return await self.get(path, token=token)

    async def dump(self):
        return self.dump_data

    def crashes(self):
        return self.crashes_data

    def traces(self):
        return []


def _heater_of(path):
    from urllib.parse import parse_qs, urlparse
    return (parse_qs(urlparse(path).query).get("heater") or [""])[0]


class StubCtx:
    def __init__(self, nodes, poll_seconds=1.0, **kw):
        self.nodes = {n.name: n for n in nodes}
        self.poll_seconds = poll_seconds
        self.snapshots = []
        self.radio_state = {"heaters": [], "violations": [], "rssi": {}}
        self.radio_ops = []
        self.proxy_events = []
        self.expectations = {}
        self.faults_seen = set()
        self.fault_times = {}
        self.finished = False
        for key, value in kw.items():
            setattr(self, key, value)

    def traces(self, name):
        return self.nodes[name].traces()


def status_entry(label, owner, age_s, node="node1", error=None):
    return {"label": label, "ownerHubName": owner, "error": error,
            "reading": None if age_s is None else {"ts": ms(-int(age_s * 1000)), "room": 18.0}}


# --------------------------------------------------------------------------- reading_age
def test_reading_age_flags_a_stale_owner_reading():
    node = StubNode("node1")
    node.status["heaters"] = [status_entry("Living room", "node1", 40)]
    ctx = StubCtx([node])
    issues = asyncio.run(reading_age(ctx))
    assert issues and issues[0].invariant == "reading_age"
    assert "unrefreshed" in issues[0].detail


def test_reading_age_ignores_fresh_proxied_and_ownerless_entries():
    node = StubNode("node1")
    node.status["heaters"] = [
        status_entry("Living room", "node1", 0.5),          # fresh
        status_entry("Store room", "node2", 40),            # owned by a peer
        status_entry("Bedroom", None, 40),                  # nobody owns it
        status_entry("Hallway", "node1", 40, error="boom"), # owner unreachable
    ]
    ctx = StubCtx([node])
    assert asyncio.run(reading_age(ctx)) == []


def test_reading_age_ignores_a_recently_injected_fault():
    node = StubNode("node1")
    node.status["heaters"] = [status_entry("Living room", "node1", 40)]
    ctx = StubCtx([node])
    ctx.radio_state["heaters"] = [{"label": "Living room", "addr": "AA:Li"}]
    ctx.fault_times = {"AA:Li": ms(-1000)}
    assert asyncio.run(reading_age(ctx)) == []


def test_reading_age_ignores_a_contested_heater():
    one, two = StubNode("node1"), StubNode("node2")
    for node in (one, two):
        node.status["heaters"] = [status_entry("Living room", node.name, 60)]
    ctx = StubCtx([one, two])
    assert asyncio.run(reading_age(ctx)) == []


# --------------------------------------------------------------------------- other checks
def test_single_connection_detects_two_hubs_on_one_heater():
    ctx = StubCtx([StubNode("node1")])
    ctx.radio_ops = [
        {"ts": ms(), "hub": "node1", "addr": "AA:BB", "op": "connect", "result": "ok"},
        {"ts": ms(1), "hub": "node2", "addr": "AA:BB", "op": "connect", "result": "ok"},
    ]
    issues = asyncio.run(_run("single_connection", ctx))
    assert issues and "still held" in issues[0].detail


def test_single_connection_reports_radio_violations():
    ctx = StubCtx([StubNode("node1")])
    ctx.radio_state["violations"] = [{"ts": ms(), "kind": "two_connections",
                                      "detail": "AA:BB claimed by node1 and node2"}]
    issues = asyncio.run(_run("single_connection", ctx))
    assert any("two_connections" in (i.detail or "") for i in issues)


def test_command_terminal_flags_bad_stages_and_state():
    node = StubNode("node1")
    node.dump_data["commands"] = [
        {"commandId": "a", "heater": "Living room", "stages": [{"stage": "received"},
                                                               {"stage": "writing"},
                                                               {"stage": "queued"}],
         "createdTs": ms(-1000)},
        {"commandId": "b", "heater": "Living room", "stages": [{"stage": "received"}],
         "done": True, "failed": True, "createdTs": ms(-1000)},
        {"commandId": "c", "heater": "Living room", "stages": [{"stage": "received"}],
         "createdTs": ms(-300_000)},
    ]
    ctx = StubCtx([node])
    ctx.snapshots = [{"t": ms(), "dumps": {"node1": node.dump_data}}]
    issues = asyncio.run(_run("command_terminal", ctx))
    kinds = " ".join(i.detail for i in issues)
    assert "go backwards" in kinds
    assert "both done and failed" in kinds
    assert "still running" in kinds


def test_token_enforced_flags_an_open_api():
    node = StubNode("node1")
    node.token_protected = False
    ctx = StubCtx([node])
    issues = asyncio.run(_run("token_enforced", ctx))
    assert issues and "without a token" in issues[0].detail


def test_spans_balanced_flags_a_missing_end_but_not_an_in_flight_span():
    class TraceNode(StubNode):
        def __init__(self, rows):
            super().__init__("node1")
            self.rows = rows

        def traces(self):
            return self.rows

    now = ms()
    rows = [
        {"t": now - 20000, "node": "node1", "k": "b", "name": "poll_cycle", "id": 1, "p": None,
         "kv": {}},   # began long before the snapshot and never ended: a real leak
        {"t": now - 19000, "node": "node1", "k": "b", "name": "gatt_read", "id": 2, "p": 1,
         "kv": {}},
        {"t": now - 18900, "node": "node1", "k": "e", "name": "gatt_read", "id": 2, "p": 1,
         "kv": {"ms": 1}},
        {"t": now - 100, "node": "node1", "k": "b", "name": "poll_heater", "id": 3, "p": 1,
         "kv": {}},   # still in flight when the trace was snapshotted
    ]
    ctx = StubCtx([TraceNode(rows)])
    issues = asyncio.run(_run("spans_balanced", ctx))
    assert len(issues) == 1 and "poll_cycle" in issues[0].detail


def test_no_crashes_flags_logcat_evidence():
    node = StubNode("node1")
    node.crashes_data = [{"kind": "fatal", "line": "FATAL EXCEPTION: main"}]
    ctx = StubCtx([node])
    issues = asyncio.run(_run("no_crashes", ctx))
    assert issues and "fatal" in issues[0].detail


def test_history_integrity_flags_non_increasing_ts():
    node = StubNode("node1")
    node.history["Living room"] = [{"ts": 2000}, {"ts": 2000}, {"ts": 3000}]
    ctx = StubCtx([node])
    issues = asyncio.run(_run("history_integrity", ctx))
    assert issues and "not increasing" in issues[0].detail


def test_heater_owned_flags_a_heater_nobody_polls():
    node = StubNode("node1")
    node.status["heaters"] = [status_entry("Living room", None, 5)]
    ctx = StubCtx([node])
    issues = asyncio.run(_run("heater_owned", ctx))
    assert issues and "no owner" in issues[0].detail


def test_checker_dedupes_and_counts():
    node = StubNode("node1")
    node.status["heaters"] = [status_entry("Living room", "node1", 60)]
    ctx = StubCtx([node])
    checker = Checker()
    first = asyncio.run(checker.run(ctx))
    second = asyncio.run(checker.run(ctx))
    assert first and not second
    aged = [i for i in checker.issues() if i.invariant == "reading_age"]
    assert aged and aged[0].count >= 2


async def _run(name, ctx):
    from harness.invariants import CHECKS
    check = next(c for c in CHECKS if c.name == name)
    return await check.fn(ctx)


# --------------------------------------------------------------------------- CLI
def test_cli_lists_scenarios(capsys):
    assert driver_mod.main(["--list"]) == 0
    out = capsys.readouterr().out
    for name in ("basic_local", "two_hubs_ownership", "chaos_soak", "ui_scope"):
        assert name in out


def test_cli_rejects_unknown_scenario(capsys):
    assert driver_mod.main(["no_such_scenario", "--fake"]) == 2
    assert "unknown scenario" in capsys.readouterr().err


def test_real_mode_without_the_apk_explains_what_to_build(tmp_path, capsys):
    missing = tmp_path / "app-debug.apk"
    code = driver_mod.main(["basic_local", "--apk", str(missing), "--out", str(tmp_path)])
    assert code == 2
    err = capsys.readouterr().err
    assert "gradlew" in err and "--fake" in err


def test_run_one_scenario_end_to_end(tmp_path, monkeypatch):
    """The driver wiring: radio + proxy + fake node + scenario + report, in a temp dir."""
    # the scenario registry imports modules lazily; keep ports off the defaults to stay isolated
    code = driver_mod.main(["basic_local", "--fake", "--out", str(tmp_path),
                            "--radio-port", "0", "--radio-http-port", "0", "--proxy-port", "0"])
    assert code == 0
    runs = list(tmp_path.iterdir())
    assert len(runs) == 1
    out = runs[0]
    assert (out / "report.html").is_file()
    assert (out / "timeline.jsonl").is_file()
    summary = json.loads((out / "summary.json").read_text())
    assert summary["verdict"] == "pass"
    assert summary["meta"]["fake"] is True
    rows = [json.loads(line) for line in (out / "timeline.jsonl").read_text().splitlines()]
    assert any(r["lane"] == "node:node1" and r["kind"] == "trace:b" for r in rows)
    assert any(r["lane"] == "driver" for r in rows)
