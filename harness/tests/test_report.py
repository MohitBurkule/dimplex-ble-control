"""Report tests: the timeline merge, the summary verdict and the self-contained HTML."""
import json

from harness.report import Timeline


def sample_trace(node="node1"):
    base = 1_760_000_000_000
    return [
        {"t": base + 10, "n": 1, "node": node, "th": "poll", "k": "b", "name": "poll_cycle",
         "id": 1, "p": None, "kv": {"pollSeconds": 5}},
        {"t": base + 20, "n": 2, "node": node, "th": "poll", "k": "b", "name": "poll_heater",
         "id": 2, "p": 1, "kv": {"heater": "Living room"}},
        {"t": base + 30, "n": 3, "node": node, "th": "poll", "k": "b", "name": "gatt_read",
         "id": 3, "p": 2, "kv": {"heater": "Living room", "uuid": "00001023-0000-1000-8000-00805f9b34fb"}},
        {"t": base + 35, "n": 4, "node": node, "th": "poll", "k": "e", "name": "gatt_read",
         "id": 3, "p": 2, "kv": {"heater": "Living room", "ms": 4.2}},
        {"t": base + 40, "n": 5, "node": node, "th": "poll", "k": "ev", "name": "reading",
         "id": 4, "p": 2, "kv": {"heater": "Living room", "room": 18.4, "target": 21}},
        {"t": base + 45, "n": 6, "node": node, "th": "poll", "k": "st", "name": "latest_reading",
         "id": 5, "p": 2, "kv": {"heater": "Living room", "room": 18.4}},
        {"t": base + 50, "n": 7, "node": node, "th": "poll", "k": "e", "name": "poll_heater",
         "id": 2, "p": 1, "kv": {"heater": "Living room", "ms": 30.1}},
        {"t": base + 60, "n": 8, "node": node, "th": "poll", "k": "e", "name": "poll_cycle",
         "id": 1, "p": None, "kv": {"pollSeconds": 5, "ms": 50.0}},
        {"t": base + 70, "n": 9, "node": node, "th": "remote", "k": "st", "name": "owners",
         "id": 6, "p": None, "kv": {"Living room": "node1"}},
    ]


def radio_ops():
    base = 1_760_000_000_000
    return [
        {"ts": base + 15, "hub": "node1", "addr": "AA:BB", "op": "connect", "uuid": None,
         "value": None, "result": "ok", "ms": 12.0},
        {"ts": base + 25, "hub": "node1", "addr": "AA:BB", "op": "read",
         "uuid": "00001023-0000-1000-8000-00805f9b34fb", "value": "1500", "result": "ok", "ms": 3.1},
        {"ts": base + 26, "hub": "node1", "addr": "AA:BB", "op": "write",
         "uuid": "00001002-0000-1000-8000-00805f9b34fb", "value": "01030000", "result": "gatt_133",
         "ms": 2.0, "detail": "31 bytes over mtu 23"},
    ]


def radio_state(t=1_760_000_000_080):
    return {
        "t": t,
        "heaters": [{"addr": "AA:BB", "label": "Living room", "room": 18.5, "target": 21,
                     "mode": "manual", "connected_hub": "node1", "heating": True}],
        "faults": [],
        "violations": [],
    }


def build(issues=()):
    tl = Timeline(run="unit", started_at=1_760_000_000_000)
    tl.trace_rows(sample_trace())
    tl.radio_ops(radio_ops())
    tl.radio_state(radio_state())
    tl.proxy_events([{"ts": 1_760_000_000_050, "kind": "open", "route": "hub",
                      "peer": "127.0.0.1:5000"},
                     {"ts": 1_760_000_000_055, "kind": "fault", "route": "hub",
                      "fault": {"kind": "down"}}])
    tl.driver_action("scenario_start", scenario="basic_local")
    for issue in issues:
        tl.issue(issue)
    tl.ended_at = 1_760_000_001_000
    return tl


def test_timeline_jsonl_is_merged_and_ordered(tmp_path):
    tl = build()
    out = tl.write(tmp_path / "run")
    rows = [json.loads(l) for l in (out / "timeline.jsonl").read_text().splitlines()]
    assert len(rows) == len(tl.rows)
    assert [r["t"] for r in rows] == sorted(r["t"] for r in rows)
    lanes = {r["lane"] for r in rows}
    assert {"node:node1", "radio", "proxy", "driver"} <= lanes
    kinds = {r["kind"] for r in rows}
    assert {"trace:b", "trace:ev", "trace:st", "radio:op", "radio:state", "proxy:open",
            "proxy:fault", "driver"} <= kinds
    read_op = [r for r in rows if r["kind"] == "radio:op" and r["name"] == "read"][0]
    assert read_op["result"] == "ok" and read_op["node"] == "node1"
    assert all("i" in r for r in rows)


def test_summary_and_console_for_a_passing_run(tmp_path):
    tl = build()
    out = tl.write(tmp_path / "run")
    summary = json.loads((out / "summary.json").read_text())
    assert summary["verdict"] == "pass"
    assert summary["counts"]["rows"] == len(tl.rows)
    assert summary["nodes"]["node1"]["spans"] == 3
    assert summary["unclosedSpans"] == []
    assert summary["durationMs"] == 1000
    assert "PASS" in tl.console_summary()


def test_issue_fails_the_run_and_links_its_evidence(tmp_path):
    tl = build(issues=[{"invariant": "reading_age", "node": "node1", "severity": "fail",
                        "detail": "Living room unrefreshed for 40s",
                        "evidence": {"heater": "Living room", "age": 40}}])
    out = tl.write(tmp_path / "run")
    summary = json.loads((out / "summary.json").read_text())
    assert summary["verdict"] == "fail"
    assert summary["issues"][0]["invariant"] == "reading_age"
    html = (out / "report.html").read_text()
    assert "FAIL" in tl.console_summary()
    assert "reading_age" in html
    assert "Living room unrefreshed for 40s" in html
    assert 'href="#row-' in html                      # evidence link
    issue_row = [r for r in tl.rows if r["kind"] == "issue"][0]
    assert issue_row["i"] is not None and '" id="row-' in html


def test_html_is_self_contained_and_has_every_view(tmp_path):
    tl = build()
    out = tl.write(tmp_path / "run")
    html = (out / "report.html").read_text()
    assert "<script" in html and "src=" not in html.split("<style>")[0]
    assert "http://" not in html.replace("http://127.0.0.1", "")   # nothing remote
    assert "cdn" not in html.lower()
    assert "<style>" in html
    # swimlanes, state timelines, filters, search, heater filter
    for needle in ("Swimlanes", "State timelines", "all lanes", "all kinds", "all heaters",
                   "search name", "Invariant violations"):
        assert needle in html, needle
    payload = html.split("const DATA = ", 1)[1].split(";\nconst T0", 1)[0]
    data = json.loads(payload.replace("<\\/", "</"))
    assert data["rows"][0]["t"] <= data["rows"][-1]["t"]
    assert any(k.startswith("readings|") for k in data["series"])
    assert any(k.startswith("connected|") for k in data["series"])
    assert "node1" in data["lanes"] or "node:node1" in data["lanes"]
    # span parentage survives so the viewer can nest
    span = [r for r in data["rows"] if r["k"] == "b" and r["name"] == "gatt_read"][0]
    assert span["p"] is not None


def test_unclosed_spans_are_reported(tmp_path):
    tl = Timeline(run="unclosed", started_at=1_760_000_000_000)
    tl.trace_rows([{"t": 1_760_000_000_010, "n": 1, "node": "node1", "th": "t", "k": "b",
                    "name": "orphan", "id": 9, "p": None, "kv": {}}])
    tl.ended_at = 1_760_000_000_500
    out = tl.write(tmp_path / "run")
    summary = json.loads((out / "summary.json").read_text())
    assert summary["counts"]["unclosedSpans"] == 1
    assert summary["unclosedSpans"][0]["name"] == "orphan"


def test_radio_violations_fail_the_run(tmp_path):
    tl = Timeline(run="violations", started_at=1_760_000_000_000)
    tl.radio_state({"t": 1_760_000_000_100, "heaters": [], "faults": [],
                    "violations": [{"ts": 1_760_000_000_100, "kind": "two_connections",
                                    "detail": "AA:BB claimed by node1 and node2"}]})
    tl.ended_at = 1_760_000_000_500
    out = tl.write(tmp_path / "run")
    summary = json.loads((out / "summary.json").read_text())
    assert summary["verdict"] == "fail"
    assert summary["radioViolations"][0]["kind"] == "two_connections"


NODE_STUB = r"""
// Minimal DOM stub: enough to execute report.html's script and prove it renders.
const fs = require('fs');
const html = fs.readFileSync(process.argv[2], 'utf8');
const script = html.split('<script>')[1].split('</script>')[0];
class ClassList {
  constructor() { this.set = new Set(); }
  add(...c) { c.forEach(x => this.set.add(x)); }
  remove(...c) { c.forEach(x => this.set.delete(x)); }
  contains(c) { return this.set.has(c); }
}
class El {
  constructor(tag = 'div', id = '') {
    this.tagName = tag.toUpperCase(); this.id = id; this._html = ''; this.children = [];
    this.style = {}; this.dataset = {}; this.value = ''; this.open = false;
    this.classList = new ClassList(); this.parentElement = null; this.options = [];
  }
  set innerHTML(v) { this._html = String(v); this.children = []; }
  get innerHTML() { return this._html; }
  set textContent(v) { this._text = String(v); }
  get textContent() { return this._text || ''; }
  addEventListener() {}
  insertAdjacentHTML(_pos, h) { this._html += h; }
  appendChild(c) { this.children.push(c); this._html += '<div class="' +
    [...c.classList.set].join(' ') + '"></div>'; return c; }
  get lastElementChild() {
    if (!this.children.length) this.children.push(new El('div'));
    return this.children[this.children.length - 1];
  }
  querySelectorAll() { return []; }
  scrollIntoView() {}
  add(option) { this.options.push(option); }
  click() {}
  matches() { return false; }
}
const registry = new Map();
global.document = {
  getElementById(id) {
    if (!registry.has(id)) registry.set(id, new El('div', id));
    return registry.get(id);
  },
  querySelectorAll() { return []; },
  createElement(tag) { return new El(tag); },
  addEventListener() {},
};
global.Option = class { constructor(text, value) { this.text = text; this.value = value; } };
global.location = { hash: '', href: '' };
global.window = global;
try { eval(script); } catch (e) { console.error('RENDER ERROR', e.stack || e); process.exit(1); }
const get = id => (registry.get(id) || new El()).innerHTML;
const out = {
  rows: (get('list').match(/id="row-/g) || []).length,
  issues: (get('issues').match(/issue-card/g) || []).length,
  charts: (get('charts').match(/class="chart"/g) || []).length,
  strips: (get('swim').match(/class="strip/g) || []).length,
  meta: get('meta').length,
};
console.log(JSON.stringify(out));
if (!out.rows || !out.meta || !out.charts) process.exit(2);
"""


def test_report_html_actually_renders(tmp_path):
    """Run the viewer's JavaScript in node against a DOM stub: rows, charts and issues appear."""
    import shutil
    import subprocess

    node = shutil.which("node")
    if not node:
        import pytest
        pytest.skip("node is not installed")
    tl = build(issues=[{"invariant": "reading_age", "node": "node1", "severity": "fail",
                        "detail": "Living room unrefreshed", "evidence": {"age": 40}}])
    out = tl.write(tmp_path / "run")
    stub = tmp_path / "render.js"
    stub.write_text(NODE_STUB)
    res = subprocess.run([node, str(stub), str(out / "report.html")],
                         capture_output=True, text=True, timeout=60)
    assert res.returncode == 0, res.stderr
    rendered = json.loads(res.stdout)
    assert rendered["rows"] > 0
    assert rendered["charts"] > 0
    assert rendered["strips"] > 0
    assert rendered["issues"] >= 1
