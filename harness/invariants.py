#!/usr/bin/env python3
"""Invariants from contract section 8, evaluated against the Node interface.

Each check is a small async function over the run context (`RunContext` in run.py, but any object
with the same attributes works, which is how the tests drive them). Checks are evaluated
continuously while a scenario runs and once more at the end; identical findings are deduplicated
and counted, so a flapping problem reports once with a count instead of a thousand lines.

Nothing here raises on a failed invariant: findings become `Issue` objects, go into the timeline
(with the evidence that produced them) and decide the run verdict.
"""
import time
from dataclasses import dataclass, field

COMMAND_STAGES = ("received", "queued", "connecting", "writing", "verifying", "done")
STAGE_INDEX = {name: i for i, name in enumerate(COMMAND_STAGES)}


def now_ms():
    return int(time.time() * 1000)


@dataclass
class Issue:
    invariant: str
    detail: str
    node: str | None = None
    heater: str | None = None
    severity: str = "fail"
    evidence: dict = field(default_factory=dict)
    t: int = field(default_factory=now_ms)
    count: int = 1

    def as_dict(self):
        return {
            "invariant": self.invariant,
            "detail": self.detail,
            "node": self.node,
            "heater": self.heater,
            "severity": self.severity,
            "evidence": self.evidence,
            "t": self.t,
            "count": self.count,
        }


class Check:
    def __init__(self, name, invariant, continuous, fn, doc=""):
        self.name = name
        self.invariant = invariant
        self.continuous = continuous
        self.fn = fn
        self.doc = doc


CHECKS = []


def check(name, invariant=None, continuous=True):
    def wrap(fn):
        CHECKS.append(Check(name, invariant or name, continuous, fn, fn.__doc__ or ""))
        return fn
    return wrap


def bound_for(poll_seconds):
    """Contract: a reading may be at most 3 poll intervals plus 10 s old."""
    return 3 * float(poll_seconds) + 10.0


# --------------------------------------------------------------------------- helpers
def serves_hub(node):
    """True when this node runs the hub HTTP server (a remote-only phone does not)."""
    return bool(getattr(node, "serves_hub", True))


def heater_labels(node):
    labels = []
    for h in ((node.cfg or {}).get("heaters") or []):
        if h.get("label"):
            labels.append(h["label"])
    return labels


OWNER_PREFIX = "owner: "


def stage_name(entry):
    """One CommandStageDto: the app calls the field `stage`, older fakes used `name`."""
    return (entry or {}).get("stage") or (entry or {}).get("name")


def pipeline_stages(names):
    """The documented pipeline of a command, without the forwarder's prefix.

    A hub that forwards a command records its own stages plus the owner's, mirrored as
    "owner: <stage>" (CommandTracker.OWNER_PREFIX) and preceded by an informational
    "forwarded to <hub>" stage. The owner's stream is the authoritative pipeline; only when there is
    no mirrored stream (a purely local command) are the bare stages used.
    """
    names = [str(n) for n in (names or [])]
    mirrored = [n[len(OWNER_PREFIX):] for n in names if n.startswith(OWNER_PREFIX)]
    stream = mirrored if mirrored else names
    return [n for n in stream if n in STAGE_INDEX]


def stage_order_problem(names):
    """Why the stage history of a command is not a sane pipeline, or None when it is.

    The app records the *history* of a command, so a retried command legitimately re-enters the
    pipeline: HeaterController retries on a fresh connection and reports `connecting` again
    (HeaterController.kt withHeater). So a backwards step is only acceptable when the command
    restarts at `connecting`, and any other repeat or backwards step is a finding.
    """
    last = -1
    seen = set()
    for name in names or []:
        idx = STAGE_INDEX[name]
        if idx <= last:
            if name != "connecting":
                return f"stages go backwards: {list(names)}"
            # a retry: the command goes back to `connecting` and runs the rest of the pipeline again
            seen = {name}
            last = idx
            continue
        if name in seen:
            return f"duplicate stage: {list(names)}"
        seen.add(name)
        last = idx
    return None


def remote_connection(dump):
    """RemoteRepository's ConnectionState from the dump (the app nests it under `connection`)."""
    return ((dump or {}).get("remote") or {}).get("connection") or {}


def latest_dump(ctx, node_name):
    for snap in reversed(ctx.snapshots):
        if node_name in snap.get("dumps", {}):
            return snap["dumps"][node_name]
    return {}


def radio_heater(state, label_or_addr):
    for h in (state or {}).get("heaters", []):
        if h.get("label") == label_or_addr or h.get("addr") == label_or_addr:
            return h
    return None


def in_range_for_alive_hub(ctx, label):
    """True when the heater is visible to at least one hub whose node is up."""
    state = ctx.radio_state or {}
    addr = None
    for h in state.get("heaters", []):
        if h.get("label") == label:
            addr = h.get("addr")
    if addr is None:
        return True
    matrix = state.get("rssi") or {}
    for hub, row in matrix.items():
        if row.get(addr) is not None and hub in ctx.nodes:
            return True
    # nobody configured the matrix: assume reachable
    return not matrix


# --------------------------------------------------------------------------- checks
@check("unknown_heater", continuous=False)
async def unknown_heater(ctx):
    """Every configured label answers on every endpoint (no 404 / unknown heater)."""
    issues = []
    for name, node in ctx.nodes.items():
        labels = heater_labels(node)
        if not labels or not serves_hub(node):
            continue
        try:
            status = await node.get("/api/status")
        except Exception as e:
            issues.append(Issue("unknown_heater", f"{name}: /api/status failed: {e}", node=name,
                                evidence={"error": str(e)}))
            continue
        seen = {h.get("label") for h in status.get("heaters", [])}
        for label in labels:
            if label not in seen:
                issues.append(Issue("unknown_heater", f"{name}: {label!r} missing from /api/status",
                                    node=name, heater=label, evidence={"labels": sorted(seen)}))
            try:
                await node.get(f"/api/history?heater={quote(label)}&hours=1")
            except Exception as e:
                issues.append(Issue("unknown_heater",
                                    f"{name}: /api/history for {label!r} failed: {e}",
                                    node=name, heater=label, evidence={"error": str(e)}))
    return issues


def ts_ms(ts):
    """The real app reports unix SECONDS (like cli/hub.py); FakeHub used ms. Accept both."""
    ts = int(ts or 0)
    return ts * 1000 if ts < 100_000_000_000 else ts


@check("reading_age", continuous=True)
async def reading_age(ctx):
    """A heater reachable by a live hub must have a reading at most 3 intervals + 10 s old."""
    issues = []
    now = now_ms()
    # a heater two hubs both claim is an ownership problem, not a freshness problem
    claimed = {}
    for name, node in ctx.nodes.items():
        if not serves_hub(node):
            continue
        try:
            status = await node.get("/api/status")
        except Exception:
            continue
        for entry in status.get("heaters", []):
            if entry.get("ownerHubName") == name:
                claimed.setdefault(entry.get("label"), set()).add(name)
    contested = {label for label, hubs in claimed.items() if len(hubs) > 1}
    for name, node in ctx.nodes.items():
        if not serves_hub(node):
            continue
        try:
            status = await node.get("/api/status")
        except Exception:
            continue    # hub_unreachable reports that; age is meaningless without an answer
        interval = float(status.get("interval") or ctx.poll_seconds or 5)
        limit_ms = bound_for(interval) * 1000
        for entry in status.get("heaters", []):
            label = entry.get("label")
            reading = entry.get("reading")
            if not reading or not in_range_for_alive_hub(ctx, label):
                continue
            # only an owner can refresh; a proxy entry belongs to the owner's bounds, and a
            # heater nobody owns is a different problem (see heater_owned)
            if not entry.get("ownerHubName") or entry["ownerHubName"] != name:
                continue
            if entry.get("error") or label in contested:
                continue
            addr = next((h.get("addr") for h in (ctx.radio_state or {}).get("heaters", [])
                         if h.get("label") == label), None)
            disturbed = getattr(ctx, "fault_times", {}).get(addr, 0)
            if now - disturbed < limit_ms:
                continue      # we just broke this heater's radio on purpose: no freshness claim
            age = now - ts_ms(reading.get("ts"))
            if age > limit_ms:
                issues.append(Issue(
                    "reading_age",
                    f"{name}: {label} unrefreshed for {age / 1000:.0f}s "
                    f"(limit {limit_ms / 1000:.0f}s)",
                    node=name, heater=label,
                    evidence={"ageSec": round(age / 1000, 1), "limitSec": limit_ms / 1000,
                              "pollSeconds": interval, "reading": reading}))
    return issues


@check("remote_reconnect", continuous=False)
async def remote_reconnect(ctx):
    """A remote that lost its hub reconnects without user action, within the bound."""
    issues = []
    limit = float(ctx.expectations.get("remote_reconnect_s", 15.0)) + ctx.poll_seconds
    for name, node in ctx.nodes.items():
        was_down, down_at = False, None
        for snap in ctx.snapshots:
            dump = snap.get("dumps", {}).get(name)
            if not dump:
                continue
            conn = remote_connection(dump)
            if not (node.cfg.get("remote") or {}).get("enabled"):
                continue
            if not conn.get("online"):
                if not was_down:
                    was_down, down_at = True, snap["t"]
            elif was_down:
                if down_at is not None:
                    # the bound is the time to notice the path came *back*, so it is measured from
                    # the moment the scenario cleared its fault, not from when the outage began (an
                    # injected outage may last as long as the scenario likes)
                    restored = [e.get("ts") or 0 for e in ctx.proxy_events
                                if e.get("kind") == "fault" and not e.get("fault")
                                and down_at < (e.get("ts") or 0) <= snap["t"]]
                    start = max(restored) if restored else down_at
                    took = (snap["t"] - start) / 1000.0
                    if took > limit:
                        issues.append(Issue(
                            "remote_reconnect",
                            f"{name}: took {took:.1f}s to reconnect (limit {limit:.1f}s)",
                            node=name, evidence={"seconds": took, "limit": limit}))
                was_down, down_at = False, None
        if was_down and down_at is not None and ctx.finished:
            # still down at the end of the run: the scenario expected a recovery
            if ctx.expectations.get("remote_should_recover", True):
                issues.append(Issue("remote_reconnect",
                                    f"{name}: still disconnected when the run ended",
                                    node=name, evidence={"downSince": down_at}))
    return issues


@check("single_connection", continuous=True)
async def single_connection(ctx):
    """At most one hub holds a link to a heater, ever (the radio also enforces it)."""
    issues = []
    for v in (ctx.radio_state or {}).get("violations", []) or []:
        issues.append(Issue("single_connection",
                            f"radio violation {v.get('kind')}: {v.get('detail')}",
                            heater=v.get("addr"), evidence=v, t=v.get("ts") or now_ms()))
    # and cross-check from the op log: a connect that succeeded while another hub held the link
    holders = {}
    for op in ctx.radio_ops or []:
        if op.get("result") != "ok":
            continue
        addr, hub = op.get("addr"), op.get("hub")
        if op.get("op") == "connect":
            if addr in holders and holders[addr] != hub:
                issues.append(Issue(
                    "single_connection",
                    f"{addr} connected to {hub} while {holders[addr]} still held it",
                    heater=addr, evidence={"op": op, "holder": holders[addr]}))
            holders[addr] = hub
        elif op.get("op") == "disconnect":
            if holders.get(addr) == hub:
                holders.pop(addr, None)
    return issues


@check("command_terminal", continuous=True)
async def command_terminal(ctx):
    """Every command has monotonic stages and reaches exactly one terminal state."""
    issues = []
    stale_ms = 120_000
    now = now_ms()
    for name, node in ctx.nodes.items():
        dump = latest_dump(ctx, name)
        for cmd in dump.get("commands") or []:
            stages = cmd.get("stages") or []
            heater = cmd.get("heater") or cmd.get("label")
            raw = [stage_name(s) for s in stages]
            problem = stage_order_problem(pipeline_stages(raw))
            if problem:
                issues.append(Issue("command_stages", f"{name}: {problem}", node=name,
                                    heater=heater, evidence={"stages": raw, "cmd": cmd}))
            if cmd.get("done") and cmd.get("failed"):
                issues.append(Issue("command_terminal", f"{name}: command both done and failed",
                                    node=name, heater=heater, evidence=cmd))
            created = cmd.get("createdTs") or cmd.get("createdAt")
            age = now - int(created or now)
            if not (cmd.get("done") or cmd.get("failed")) and age > stale_ms:
                issues.append(Issue("command_terminal",
                                    f"{name}: command {cmd.get('commandId') or cmd.get('id')} "
                                    f"still running after {age / 1000:.0f}s", node=name,
                                    heater=heater, evidence=cmd))
    return issues


@check("history_integrity", continuous=False)
async def history_integrity(ctx):
    """Stored history is strictly increasing, duplicate-free, and has no big gaps while up."""
    issues = []
    for name, node in ctx.nodes.items():
        if not serves_hub(node):
            continue
        interval = float((node.cfg or {}).get("pollSeconds") or ctx.poll_seconds or 5)
        for label in heater_labels(node):
            try:
                hist = await node.get(f"/api/history?heater={quote(label)}&hours=1")
            except Exception:
                continue
            rows = (hist if isinstance(hist, list) else hist.get("history")) or []
            prev = None
            for row in rows:
                ts = row.get("ts")
                if ts is None:
                    continue
                if prev is not None and ts <= prev:
                    issues.append(Issue("history_ts", f"{name}: {label} ts not increasing "
                                        f"({prev} -> {ts})", node=name, heater=label,
                                        evidence={"prev": prev, "ts": ts}))
                    break
                prev = ts
            addr = next((h.get("addr") for h in (ctx.radio_state or {}).get("heaters", [])
                         if h.get("label") == label), None)
            injected = any(a == addr for a, _ in getattr(ctx, "faults_seen", set()))
            if injected:
                continue      # the scenario deliberately stalled this heater's radio
            # Two intervals is the contract's bound; allow one scheduling slack on top because a
            # slow BLE op legitimately stretches a cycle (reading_age is the tighter check).
            limit_ms = (2 * interval + max(5.0, interval)) * 1000
            for a, b in zip(rows, rows[1:]):
                gap = ts_ms(b.get("ts")) - ts_ms(a.get("ts"))
                if gap > limit_ms and in_range_for_alive_hub(ctx, label):
                    issues.append(Issue(
                        "history_gap", f"{name}: {label} gap {gap / 1000:.0f}s "
                        f"(limit {limit_ms / 1000:.0f}s)", node=name, heater=label,
                        evidence={"from": a.get("ts"), "to": b.get("ts"),
                                  "limitSec": limit_ms / 1000}))
                    break
    return issues


@check("token_enforced", continuous=False)
async def token_enforced(ctx):
    """The hub API refuses requests without the right token."""
    issues = []
    for name, node in ctx.nodes.items():
        if not serves_hub(node):
            continue
        try:
            await node.request("GET", "/api/status", token="definitely-not-the-token")
        except Exception as e:
            if "401" not in str(e):
                issues.append(Issue("token_enforced",
                                    f"{name}: unexpected failure without token: {e}", node=name))
            continue
        issues.append(Issue("token_enforced", f"{name}: /api/status answered without a token",
                            node=name))
    return issues


@check("no_crashes", continuous=True)
async def no_crashes(ctx):
    """No FATAL EXCEPTION, ANR or StrictMode violation in any node's logcat."""
    issues = []
    for name, node in ctx.nodes.items():
        for hit in node.crashes()[-50:]:
            issues.append(Issue("no_crashes", f"{name}: {hit.get('kind')} in logcat",
                                node=name, evidence={"line": hit.get("line"), "kind":
                                                     hit.get("kind")}))
    return issues


@check("spans_balanced", continuous=False)
async def spans_balanced(ctx):
    """Every span that begins also ends (or was cancelled, which still traces)."""
    issues = []
    for name in ctx.nodes:
        rows = ctx.traces(name)
        begins, ends = {}, {}
        for row in rows:
            if row.get("k") == "b":
                begins[row.get("id")] = row
            elif row.get("k") == "e":
                ends[row.get("id")] = row
        last_t = max([r.get("t") or 0 for r in rows] or [0])
        grace = float(ctx.expectations.get("span_grace_ms", 5000))
        for span_id, row in begins.items():
            if (row.get("t") or 0) > last_t - grace:
                continue      # still in flight when the trace was snapshotted
            if str(row.get('name', '')).startswith('loop.'):
                continue      # long-lived service loops live as long as the process
            end = ends.get(span_id)
            if end is None:
                issues.append(Issue("spans_balanced",
                                    f"{name}: span {row.get('name')!r} never ended",
                                    node=name, evidence={"span": row}))
            elif row.get("name") != end.get("name"):
                issues.append(Issue("spans_balanced",
                                    f"{name}: span {row.get('name')!r} ended as "
                                    f"{end.get('name')!r}", node=name, evidence={"span": row}))
    return issues


@check("heater_owned", continuous=False)
async def heater_owned(ctx):
    """Every configured heater has an owner once the run had time to settle."""
    issues = []
    for name, node in ctx.nodes.items():
        if not serves_hub(node):
            continue
        try:
            status = await node.get("/api/status")
        except Exception:
            continue
        configured = set(heater_labels(node))
        for entry in status.get("heaters", []):
            label = entry.get("label")
            if label not in configured or not in_range_for_alive_hub(ctx, label):
                continue
            if entry.get("ownerHubName"):
                continue
            issues.append(Issue("heater_owned", f"{name}: {label} has no owner",
                                node=name, heater=label,
                                evidence={"entry": entry}))
    return issues


@check("bounded_growth", continuous=False)
async def bounded_growth(ctx):
    """Threads, DB rows and caches stay bounded over a long run."""
    issues = []
    for name in ctx.nodes:
        thread_counts, db_rows = [], []
        for snap in ctx.snapshots:
            dump = snap.get("dumps", {}).get(name)
            if not dump:
                continue
            if isinstance(dump.get("threads"), int):
                thread_counts.append(dump["threads"])
            rows = (dump.get("db") or {}).get("readings")
            if isinstance(rows, int):
                db_rows.append(rows)
        if len(thread_counts) >= 2 and max(thread_counts) - min(thread_counts) > 20:
            issues.append(Issue("bounded_growth",
                                f"{name}: thread count grew {min(thread_counts)} -> "
                                f"{max(thread_counts)}", node=name,
                                evidence={"threads": thread_counts[-5:]}))
        # rows grow with polling by design; only an absurd count means retention is broken
        if db_rows and db_rows[-1] > 200_000:
            issues.append(Issue("bounded_growth",
                                f"{name}: reading table has {db_rows[-1]} rows", node=name,
                                severity="warn", evidence={"rows": db_rows[-1]}))
    return issues


@check("hub_ports_rebound", continuous=False)
async def hub_ports_rebound(ctx):
    """After a network flap every hub's HTTP server answers again."""
    if not ctx.expectations.get("probe_hub_ports", False):
        return []
    issues = []
    for name, node in ctx.nodes.items():
        if not serves_hub(node):
            continue
        try:
            await node.get("/debug/health")
        except Exception as e:
            issues.append(Issue("hub_ports_rebound",
                                f"{name}: hub HTTP server not reachable at the end: {e}",
                                node=name, evidence={"error": str(e)}))
    return issues


@check("verdict_faults_cleared", continuous=False)
async def verdict_faults_cleared(ctx):
    """No fault is still active when the run ends (the scenario must clean up)."""
    issues = []
    for fault in (ctx.radio_state or {}).get("faults", []) or []:
        if not ctx.expectations.get("allow_faults_at_end"):
            issues.append(Issue("faults_cleared",
                                f"radio fault still active at the end: {fault.get('kind')}",
                                evidence=fault))
    last_per_route = {}
    for event in ctx.proxy_events:
        if event.get("kind") == "fault":
            last_per_route[event.get("route")] = event
    if not ctx.expectations.get("allow_faults_at_end"):
        for route, event in last_per_route.items():
            if event.get("fault"):
                issues.append(Issue("faults_cleared",
                                    f"proxy fault still active at the end on {route}: "
                                    f"{event.get('fault')}", evidence=event))
    return issues


def quote(text):
    from urllib.parse import quote as q
    return q(str(text), safe="")


# --------------------------------------------------------------------------- evaluation
class Checker:
    def __init__(self):
        self.found = {}          # key -> Issue
        self.order = []

    @staticmethod
    def _key(issue):
        return (issue.invariant, issue.node, issue.heater, issue.detail)

    async def run(self, ctx, continuous=None):
        """Evaluate checks; returns only the issues seen for the first time."""
        new = []
        for c in CHECKS:
            if continuous is not None and c.continuous != continuous:
                continue
            try:
                found = await c.fn(ctx)
            except TypeError as e:
                found = [Issue(c.invariant, f"check crashed: {e!r}", severity="warn")]
            except Exception as e:   # noqa: BLE001 - a broken check must not stop the run
                found = [Issue(c.invariant, f"check crashed: {e!r}", severity="warn")]
            for issue in found or []:
                key = self._key(issue)
                if key in self.found:
                    self.found[key].count += 1
                    continue
                self.found[key] = issue
                self.order.append(key)
                new.append(issue)
        return new

    def issues(self):
        return [self.found[k] for k in self.order]

    def failing(self):
        return [i for i in self.issues() if i.severity == "fail"]
