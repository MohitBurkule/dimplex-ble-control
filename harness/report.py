#!/usr/bin/env python3
"""Merge everything a run produced into one timeline and a self-contained HTML report.

Inputs (all optional, all merged in time order):

* app traces: contract-section-6 rows from logcat tag DIMTRACE, or the FakeNode sink,
* radio: every GATT op plus /state snapshots (room, target, who is connected),
* netproxy: route/fault/open/close events,
* the driver: scenario start, faults injected, waits, assertions,
* invariant violations, each pointing at the row that is the evidence.

Outputs, per run directory:

  timeline.jsonl  one JSON object per line, time ordered, every source normalised
  report.html     self-contained viewer (no CDN, no network): swimlanes, expandable span trees,
                  search/filter by node/kind/name/heater, state timelines and highlighted
                  invariant violations linking to their evidence
  summary.json    machine-readable verdict and counts

The HTML is deliberately dependency-free: it embeds the data as JSON and renders with a few
dozen lines of vanilla JavaScript, so the file survives being copied off the machine.
"""
import html
import json
import time
from pathlib import Path

def now_ms():
    return int(time.time() * 1000)


class Timeline:
    """Everything that happened, in one ordered list, plus derived state series."""

    def __init__(self, run="run", started_at=None):
        self.run = run
        self.started_at = started_at or now_ms()
        self.ended_at = None
        self.rows = []
        self.series = {}      # key -> [(t, value)]
        self.issues = []
        self.violations = []
        self.meta = {}

    # ------------------------------------------------------------------ ingest
    def _add(self, row):
        # one uniform shape for every source, so the viewer can bucket and nest without checks
        row.setdefault("k", None)
        row.setdefault("id", None)
        row.setdefault("p", None)
        row.setdefault("node", None)
        row.setdefault("detail", None)
        row.setdefault("kv", {})
        row.setdefault("heater", (row.get("kv") or {}).get("heater"))
        self.rows.append(row)
        return row

    def trace_rows(self, rows):
        for r in rows or []:
            kv = r.get("kv") or {}
            node = r.get("node") or "unknown"
            self._add({
                "t": r.get("t") or self.started_at,
                "lane": f"node:{node}",
                "node": node,
                "kind": f"trace:{r.get('k')}",
                "k": r.get("k"),
                "name": r.get("name") or "",
                "id": r.get("id"),
                "p": r.get("p"),
                "th": r.get("th"),
                "kv": kv,
                "ms": kv.get("ms"),
                "heater": kv.get("heater"),
                "detail": r.get("err") or None,
            })
            if r.get("k") == "st":
                self._series(f"{node}|{r.get('name')}", r.get("t"), kv)
            reading = kv.get("room")
            if reading is not None and r.get("name") in ("reading", "latest_reading"):
                self._series(f"readings|{kv.get('heater') or r.get('name')}", r.get("t"),
                             kv.get("room"))
            if r.get("name") == "owners":
                for heater, hub in (kv or {}).items():
                    self._series(f"owner|{heater}", r.get("t"), hub)
            if r.get("name") == "adv_rssi":
                self._series(f"rssi|{kv.get('heater')}|{node}", r.get("t"), kv.get("rssi"))

    def radio_ops(self, ops):
        for op in ops or []:
            self._add({
                "t": op.get("ts"),
                "lane": "radio",
                "node": op.get("hub"),
                "kind": "radio:op",
                "name": op.get("op"),
                "hub": op.get("hub"),
                "addr": op.get("addr"),
                "heater": op.get("label") or op.get("addr"),
                "uuid": op.get("uuid"),
                "value": op.get("value"),
                "ms": op.get("ms"),
                "detail": op.get("detail"),
                "kv": {k: v for k, v in op.items()
                       if k not in ("ts", "hub", "addr", "op", "uuid", "value", "ms", "result",
                                    "detail")},
                "result": op.get("result"),
            })

    def radio_state(self, state):
        """A /state snapshot: heater readings + who holds each link."""
        t = state.get("t") or now_ms()
        for h in state.get("heaters", []):
            label = h.get("label") or h.get("addr")
            self._series(f"readings|{label}", t, h.get("room"))
            self._series(f"target|{label}", t, h.get("target"))
            self._series(f"connected|{label}", t, h.get("connected_hub") or "")
            self._series(f"mode|{label}", t, h.get("mode"))
        for v in state.get("violations", []) or []:
            self.violations.append(dict(v, t=v.get("ts") or t))
        self._add({"t": t, "lane": "radio", "kind": "radio:state", "name": "state",
                   "kv": {"heaters": len(state.get("heaters", [])),
                          "faults": len(state.get("faults", []))}})

    def proxy_events(self, events):
        for ev in events or []:
            self._add({
                "t": ev.get("ts"),
                "lane": "proxy",
                "kind": f"proxy:{ev.get('kind')}",
                "name": ev.get("route") or "",
                "route": ev.get("route"),
                "fault": ev.get("fault"),
                "detail": ev.get("reason"),
                "kv": {k: v for k, v in ev.items() if k not in ("ts", "kind", "route", "reason")},
            })

    def driver_action(self, name, **kv):
        t = kv.pop("t", None) or now_ms()
        return self._add({"t": t, "lane": "driver", "kind": "driver", "name": name,
                          "kv": {k: v for k, v in kv.items() if v is not None}})

    def issue(self, issue):
        """Record an invariant violation; returns the row so callers can link evidence."""
        if hasattr(issue, "as_dict"):
            issue = issue.as_dict()
        issue = dict(issue)
        t = issue.get("t") or now_ms()
        self.issues.append(issue)
        return self._add({
            "t": t,
            "lane": "invariant",
            "kind": "issue",
            "name": issue.get("invariant") or issue.get("name") or "invariant",
            "severity": issue.get("severity", "fail"),
            "detail": issue.get("detail"),
            "heater": issue.get("heater"),
            "node": issue.get("node"),
            "kv": issue.get("evidence") or {},
        })

    def _series(self, key, t, value):
        if t is None:
            return
        self.series.setdefault(key, []).append((t, value))

    # ------------------------------------------------------------------ finalize
    def finalize(self):
        self.rows.sort(key=lambda r: (r.get("t") or 0, r.get("kind") != "trace:b"))
        for i, row in enumerate(self.rows):
            row["i"] = i
        self.ended_at = self.ended_at or max([r.get("t") or self.started_at for r in self.rows] or
                                             [self.started_at])
        return self

    @property
    def duration_ms(self):
        return max(0, (self.ended_at or self.started_at) - self.started_at)

    def lanes(self):
        seen = []
        for row in self.rows:
            lane = row.get("lane")
            if lane and lane not in seen:
                seen.append(lane)
        return seen

    def summary(self):
        by_lane, by_kind = {}, {}
        nodes = {}
        spans_open, spans_closed = {}, {}
        for row in self.rows:
            by_lane[row.get("lane")] = by_lane.get(row.get("lane"), 0) + 1
            by_kind[row.get("kind")] = by_kind.get(row.get("kind"), 0) + 1
            node = row.get("node")
            if row.get("lane", "").startswith("node:") and node:
                entry = nodes.setdefault(node, {"rows": 0, "spans": 0, "events": 0, "states": 0})
                entry["rows"] += 1
                if row.get("k") == "b":
                    entry["spans"] += 1
                    spans_open[(node, row.get("id"))] = row
                elif row.get("k") == "e":
                    spans_closed[(node, row.get("id"))] = row
                elif row.get("k") == "ev":
                    entry["events"] += 1
                elif row.get("k") == "st":
                    entry["states"] += 1
        unclosed = [{"node": node, "id": sid, "name": row.get("name"), "t": row.get("t")}
                    for (node, sid), row in spans_open.items() if (node, sid) not in spans_closed]
        failed = [i for i in self.issues if i.get("severity", "fail") == "fail"]
        return {
            "run": self.run,
            "startedAt": self.started_at,
            "startedAtIso": time.strftime("%Y-%m-%dT%H:%M:%S%z", time.localtime(self.started_at / 1000)),
            "endedAt": self.ended_at,
            "durationMs": self.duration_ms,
            "verdict": "fail" if (failed or self.violations) else "pass",
            "counts": {"rows": len(self.rows), "byLane": by_lane, "byKind": by_kind,
                       "issues": len(self.issues), "violations": len(self.violations),
                       "unclosedSpans": len(unclosed)},
            "nodes": nodes,
            "unclosedSpans": unclosed[:50],
            "issues": self.issues,
            "radioViolations": self.violations,
            "series": {k: len(v) for k, v in self.series.items()},
            "meta": self.meta,
        }

    # ------------------------------------------------------------------ outputs
    def write(self, out_dir):
        out = Path(out_dir)
        out.mkdir(parents=True, exist_ok=True)
        self.finalize()
        self._write_jsonl(out / "timeline.jsonl")
        (out / "report.html").write_text(self.html())
        summary = self.summary()
        (out / "summary.json").write_text(json.dumps(summary, indent=2, sort_keys=False))
        (out / "console.txt").write_text(self.console_summary(summary))
        return out

    def _write_jsonl(self, path):
        with open(path, "w") as f:
            for row in self.rows:
                f.write(json.dumps(row, sort_keys=False) + "\n")

    def console_summary(self, summary=None):
        summary = summary or self.summary()
        lines = [
            f"run {summary['run']}: {summary['verdict'].upper()}  "
            f"({summary['durationMs'] / 1000:.1f}s, {summary['counts']['rows']} timeline rows)",
        ]
        for node, entry in summary["nodes"].items():
            lines.append(f"  {node}: {entry['spans']} spans, {entry['events']} events, "
                         f"{entry['states']} states")
        if summary["unclosedSpans"]:
            lines.append(f"  spans that never ended: {len(summary['unclosedSpans'])} "
                         f"(e.g. {summary['unclosedSpans'][0]['name']})")
        for issue in summary["issues"][:20]:
            label = "WARN" if issue.get("severity") == "warn" else "FAIL"
            lines.append(f"  {label} {issue.get('invariant')}: {issue.get('detail')}")
        if len(summary["issues"]) > 20:
            lines.append(f"  ... {len(summary['issues']) - 20} more issues")
        for v in summary["radioViolations"][:5]:
            lines.append(f"  RADIO VIOLATION {v.get('kind')}: {v.get('detail')}")
        return "\n".join(lines) + "\n"

    # ------------------------------------------------------------------ html
    def html(self, title=None):
        self.finalize()
        payload = {
            "run": self.run,
            "start": self.started_at,
            "end": self.ended_at,
            "rows": self.rows,
            "issues": self.issues,
            "lanes": self.lanes(),
            "series": {k: [[t, v] for t, v in points[-400:]] for k, points in self.series.items()},
            "summary": {k: v for k, v in self.summary().items()
                        if k in ("verdict", "counts", "durationMs", "nodes", "unclosedSpans",
                                 "radioViolations")},
        }
        data = json.dumps(payload, separators=(",", ":")).replace("</", "<\\/")
        name = title or f"Dimplex harness run {self.run}"
        return HTML_TEMPLATE.replace("__TITLE__", html.escape(name)).replace("__DATA__", data)


HTML_TEMPLATE = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>__TITLE__</title>
<style>
:root{--bg:#111418;--panel:#171c22;--line:#2a333d;--fg:#dde3ea;--dim:#8b98a5;--accent:#4aa8ff;
--fail:#ff5d5d;--warn:#ffb454;--ok:#5ad19a;--span:#35597c}
*{box-sizing:border-box}
body{margin:0;font:13px/1.45 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;background:var(--bg);color:var(--fg)}
header{padding:14px 18px;border-bottom:1px solid var(--line);background:#0d1014}
h1{font-size:15px;margin:0 0 6px}
.meta{color:var(--dim);font-size:12px}
.verdict{font-weight:700}.pass{color:var(--ok)}.fail{color:var(--fail)}
section{padding:12px 18px;border-bottom:1px solid var(--line)}
h2{font-size:13px;margin:0 0 8px;color:var(--accent);text-transform:uppercase;letter-spacing:.08em}
#filters{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:8px}
input,select,button{background:var(--panel);color:var(--fg);border:1px solid var(--line);padding:5px 8px;border-radius:4px;font:inherit}
input[type=search]{min-width:260px}
button{cursor:pointer}button:hover{border-color:var(--accent)}
.lane-label{color:var(--dim);font-size:11px;margin:6px 0 2px}
.strip{position:relative;height:16px;background:#0e1318;border:1px solid var(--line);border-radius:3px;overflow:hidden}
.bar{position:absolute;top:2px;height:10px;background:var(--span);border-radius:2px;min-width:2px;cursor:pointer}
.bar.ev{background:var(--accent);height:4px;top:5px}
.bar.st{background:#7a5cff;height:3px;top:6px}
.bar.issue{background:var(--fail);height:12px;top:1px}
.bar:hover{outline:1px solid #fff}
.row{display:flex;gap:10px;padding:2px 4px;border-bottom:1px solid #1a2128;align-items:baseline}
.row:hover{background:#161c23}
.row.hl{background:#1d2a38;outline:1px solid var(--accent)}
.row.issue{background:#2a1416;color:#ffd5d5}
.row .t{color:var(--dim);min-width:84px}
.row .lane{min-width:120px;color:#9fb4c9}
.row .kind{min-width:120px;color:var(--dim)}
.row .nm{min-width:220px;white-space:pre-wrap}
.row .kv{color:var(--dim);word-break:break-word;flex:1}
details.span{margin:1px 0 1px 14px;border-left:1px solid var(--line);padding-left:6px}
details.span>summary{cursor:pointer;padding:1px 2px;color:#cfe0f0}
details.span>summary:hover{color:#fff}
.ms{color:var(--dim);font-size:11px;margin-left:6px}
.tag{display:inline-block;padding:0 5px;border-radius:3px;background:#222a33;color:var(--dim);margin-right:4px}
.issue-card{border-left:3px solid var(--fail);padding:8px 10px;margin:6px 0;background:#1d1416}
.issue-card a{color:var(--accent)}
.charts{display:flex;flex-wrap:wrap;gap:16px}
.chart{border:1px solid var(--line);border-radius:4px;padding:6px;background:var(--panel)}
.chart h3{font-size:11px;margin:0 0 4px;color:var(--dim);font-weight:500}
svg{display:block;background:#0e1318;border-radius:3px}
.legend span{margin-right:10px;font-size:11px;color:var(--dim)}
.legend i{display:inline-block;width:8px;height:8px;border-radius:2px;margin-right:4px}
</style></head><body>
<header>
  <h1>__TITLE__</h1>
  <div class="meta" id="meta"></div>
</header>
<section>
  <h2>Invariant violations</h2>
  <div id="issues"></div>
</section>
<section>
  <h2>Swimlanes</h2>
  <div class="legend"><span><i style="background:var(--span)"></i>span begin</span>
  <span><i style="background:var(--accent)"></i>event</span>
  <span><i style="background:#7a5cff"></i>state</span>
  <span><i style="background:var(--fail)"></i>violation</span></div>
  <div id="swim"></div>
</section>
<section>
  <h2>State timelines</h2>
  <div class="charts" id="charts"></div>
</section>
<section>
  <h2>Timeline</h2>
  <div id="filters">
    <input type="search" id="q" placeholder="search name / heater / detail / data">
    <select id="lane"><option value="">all lanes</option></select>
    <select id="kind"><option value="">all kinds</option></select>
    <select id="heater"><option value="">all heaters</option></select>
    <button id="clear">clear</button>
    <button id="expand">expand all</button>
    <button id="collapse">collapse all</button>
    <span class="meta" id="count"></span>
  </div>
  <div id="list"></div>
</section>
<script>
const DATA = __DATA__;
const T0 = DATA.start, T1 = Math.max(DATA.end, DATA.start + 1), SPAN = T1 - T0;
const ENDS = {};
DATA.rows.forEach(r => { if (r.k === 'e') ENDS[(r.node||'') + '#' + r.id] = r; });
const BODY = DATA.rows.filter(r => r.k !== 'e');   // ends fold into their begin row
const fmt = t => { const d = new Date(t), p = n => String(n).padStart(2,'0');
  return p(d.getHours())+':'+p(d.getMinutes())+':'+p(d.getSeconds())+'.'+p(d.getMilliseconds()).slice(0,3); };
const esc = s => String(s === undefined || s === null ? '' : s)
  .replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
const pct = t => Math.max(0, Math.min(100, (t - T0) / SPAN * 100));
const heatOf = r => r.heater || (r.kv && r.kv.heater) || '';
const nodeOf = r => r.node || String(r.lane || '').replace(/^node:/, '');

document.getElementById('meta').innerHTML =
  'verdict <b class="verdict ' + esc(DATA.summary.verdict) + '">' + esc(DATA.summary.verdict).toUpperCase() +
  '</b> &middot; ' + (DATA.summary.durationMs/1000).toFixed(1) + 's &middot; ' + DATA.rows.length +
  ' rows &middot; ' + DATA.issues.length + ' issues &middot; ' +
  (DATA.summary.unclosedSpans || []).length + ' unclosed spans';

// ---------- issues, each linking to its evidence row
const issuesEl = document.getElementById('issues');
if (!DATA.issues.length) issuesEl.innerHTML = '<div class="meta">none</div>';
DATA.issues.forEach(iss => {
  const row = DATA.rows.find(r => r.kind === 'issue' && r.name === iss.invariant &&
    (r.detail || '') === (iss.detail || ''));
  issuesEl.insertAdjacentHTML('beforeend', '<div class="issue-card"><b>' + esc(iss.invariant) +
    '</b> <span class="tag">' + esc(iss.severity || 'fail') + '</span>' +
    (iss.node ? ' <span class="tag">' + esc(iss.node) + '</span>' : '') +
    '<br>' + esc(iss.detail) + ' ' +
    (row ? '<a href="#row-' + row.i + '" onclick="jumpTo(' + row.i + ');return false;">evidence: row ' +
      row.i + '</a>' : '') +
    (iss.evidence ? '<div class="kv">' + esc(JSON.stringify(iss.evidence)) + '</div>' : '') + '</div>');
});

// ---------- swimlanes
const swim = document.getElementById('swim');
DATA.lanes.forEach(lane => {
  swim.insertAdjacentHTML('beforeend', '<div class="lane-label">' + esc(lane) + '</div>' +
    '<div class="strip" id="strip-' + encodeURIComponent(lane) + '"></div>');
  const strip = swim.lastElementChild;
  DATA.rows.filter(r => r.lane === lane).forEach(r => {
    let cls = 'bar', width = 0.4;
    if (r.kind === 'issue') { cls += ' issue'; width = 0.9; }
    else if (r.k === 'ev') { cls += ' ev'; width = 0.25; }
    else if (r.k === 'st') { cls += ' st'; width = 0.25; }
    else if (r.k === 'b') { width = 0.8; }
    const bar = document.createElement('div');
    bar.className = cls;
    bar.style.left = pct(r.t) + '%';
    bar.style.width = width + '%';
    bar.title = fmt(r.t) + '  ' + (r.name || '') + (r.detail ? '  ' + r.detail : '');
    bar.onclick = () => jumpTo(r.i);
    strip.appendChild(bar);
  });
});

function jumpTo(i) {
  const el = document.getElementById('row-' + i);
  if (!el) {                       // hidden by a filter: clear filters first
    document.getElementById('clear').click();
    return jumpTo(i);
  }
  let p = el.parentElement;
  while (p) { if (p.tagName === 'DETAILS') p.open = true; p = p.parentElement; }
  el.scrollIntoView({block: 'center'});
  document.querySelectorAll('.row.hl').forEach(x => x.classList.remove('hl'));
  el.classList.add('hl');
}

// ---------- state timelines
const charts = document.getElementById('charts');
const keys = Object.keys(DATA.series || {});
const numeric = keys.filter(k => (DATA.series[k] || []).some(p => typeof p[1] === 'number'));
const categorical = keys.filter(k => !numeric.includes(k));
function lineChart(points) {
  const W = 260, H = 54, pad = 4;
  const vals = points.map(p => p[1]).filter(v => typeof v === 'number');
  if (!vals.length) return '';
  const lo = Math.min.apply(null, vals), hi = Math.max.apply(null, vals), span = (hi - lo) || 1;
  const pts = points.filter(p => typeof p[1] === 'number').map(p =>
    (pad + (p[0] - T0) / SPAN * (W - pad * 2)).toFixed(1) + ',' +
    (H - pad - (p[1] - lo) / span * (H - pad * 2)).toFixed(1)).join(' ');
  return '<svg width="' + W + '" height="' + H + '" preserveAspectRatio="none"><polyline ' +
    'fill="none" stroke="#4aa8ff" stroke-width="1.2" points="' + pts + '"/></svg>' +
    '<div class="meta">min ' + lo.toFixed(1) + ' &middot; max ' + hi.toFixed(1) + '</div>';
}
function bandChart(points) {
  const W = 260, H = 14, palette = ['#35597c','#5ad19a','#ffb454','#c07dff','#ff5d5d','#4aa8ff'];
  const colors = {};
  let out = '<div style="position:relative;width:' + W + 'px;height:' + H + 'px;background:#0e1318">';
  points.forEach((p, i) => {
    const key = String(p[1] === null || p[1] === undefined ? '' : p[1]);
    if (!(key in colors)) colors[key] = palette[Object.keys(colors).length % palette.length];
    const next = i + 1 < points.length ? points[i + 1][0] : T1;
    const left = pct(p[0]), right = pct(Math.max(next, p[0] + 1));
    if (right <= left) return;
    out += '<div style="position:absolute;left:' + left + '%;width:' + (right - left) +
      '%;height:100%;background:' + colors[key] + '" title="' + esc(key) + ' @ ' + fmt(p[0]) +
      '"></div>';
  });
  return out + '</div><div class="meta">' + Object.keys(colors).map(k =>
    '<span class="tag">' + (esc(k) || 'none') + '</span>').join(' ') + '</div>';
}
numeric.slice(0, 24).forEach(k => charts.insertAdjacentHTML('beforeend',
  '<div class="chart"><h3>' + esc(k) + '</h3>' + lineChart(DATA.series[k]) + '</div>'));
categorical.slice(0, 16).forEach(k => charts.insertAdjacentHTML('beforeend',
  '<div class="chart"><h3>' + esc(k) + '</h3>' + bandChart(DATA.series[k]) + '</div>'));

// ---------- filters + span tree
const q = document.getElementById('q'), laneSel = document.getElementById('lane'),
  kindSel = document.getElementById('kind'), heatSel = document.getElementById('heater'),
  countEl = document.getElementById('count');
const uniq = arr => arr.filter((v, i) => v && arr.indexOf(v) === i).sort();
uniq(DATA.rows.map(r => r.lane)).forEach(v => laneSel.add(new Option(v, v)));
uniq(DATA.rows.map(r => r.kind)).forEach(v => kindSel.add(new Option(v, v)));
uniq(DATA.rows.map(heatOf)).forEach(v => heatSel.add(new Option(v, v)));

const haystack = r => [r.name, r.detail, r.lane, r.kind, r.node, heatOf(r), r.uuid, r.value,
  r.result, JSON.stringify(r.kv || {})].join(' ').toLowerCase();
function matches(r) {
  const text = q.value.trim().toLowerCase();
  return (!text || haystack(r).includes(text)) &&
    (!laneSel.value || r.lane === laneSel.value) &&
    (!kindSel.value || r.kind === kindSel.value) &&
    (!heatSel.value || heatOf(r) === heatSel.value);
}
function rowHtml(r) {
  const kv = r.kv && Object.keys(r.kv).length ? JSON.stringify(r.kv) : '';
  const end = ENDS[(r.node || '') + '#' + r.id];
  const ms = (r.k === 'b' && end && end.kv && end.kv.ms) ? '<span class="ms">' +
    esc(end.kv.ms) + ' ms</span>' : '';
  return '<div class="row' + (r.kind === 'issue' ? ' issue' : '') + '" id="row-' + r.i + '">' +
    '<span class="t">' + fmt(r.t) + '</span>' +
    '<span class="lane">' + esc(r.lane) + '</span>' +
    '<span class="kind">' + esc(r.kind) + '</span>' +
    '<span class="nm">' + esc(r.name) + ms + '</span>' +
    '<span class="kv">' + esc(kv) +
      (r.detail ? ' &middot; ' + esc(r.detail) : '') +
      (r.result && r.result !== 'ok' ? ' <span class="tag">' + esc(r.result) + '</span>' : '') +
    '</span></div>';
}
function renderTree(rows, depth, out) {
  rows.forEach(r => {
    const kids = childrenOf[nodeOf(r) + '#' + r.id] || [];
    if (kids.length) {
      const end = ENDS[(r.node || '') + '#' + r.id];
      out.push('<details class="span" id="wrap-' + r.i + '"><summary>' + fmt(r.t) + ' ' +
        esc(r.name) + (end && end.kv && end.kv.ms ? '<span class="ms">' + esc(end.kv.ms) +
        ' ms</span>' : '') + ' <span class="tag">' + kids.length + '</span></summary>' +
        rowHtml(r));
      renderTree(kids, depth + 1, out);
      out.push('</details>');
    } else out.push(rowHtml(r));
  });
}
let childrenOf = {};
function render() {
  const shown = BODY.filter(matches);
  countEl.textContent = shown.length + ' / ' + BODY.length + ' rows';
  const list = document.getElementById('list');
  if (q.value.trim() || laneSel.value || kindSel.value || heatSel.value) {
    list.innerHTML = shown.map(rowHtml).join('') ||
      '<div class="meta">no rows match</div>';
    return;
  }
  childrenOf = {};
  const byId = {};
  BODY.forEach(r => { if (r.id !== null && r.id !== undefined) byId[nodeOf(r) + '#' + r.id] = r; });
  BODY.forEach(r => {
    const key = (r.p === null || r.p === undefined) ? '__root__' : nodeOf(r) + '#' + r.p;
    (childrenOf[key] = childrenOf[key] || []).push(r);
  });
  // roots: no parent, or a parent that never started a span (still must be visible)
  const roots = BODY.filter(r => r.p === null || r.p === undefined ||
    !byId[nodeOf(r) + '#' + r.p]);
  const out = [];
  renderTree(roots, 0, out);
  list.innerHTML = out.join('') || '<div class="meta">no rows</div>';
}
[q, laneSel, kindSel, heatSel].forEach(el => el.addEventListener('input', render));
document.getElementById('clear').onclick = () => {
  q.value = ''; laneSel.value = ''; kindSel.value = ''; heatSel.value = ''; render();
};
document.getElementById('expand').onclick = () =>
  document.querySelectorAll('details').forEach(d => d.open = true);
document.getElementById('collapse').onclick = () =>
  document.querySelectorAll('details').forEach(d => d.open = false);
render();
if (location.hash.startsWith('#row-')) jumpTo(parseInt(location.hash.slice(5), 10));
</script>
</body></html>
"""
