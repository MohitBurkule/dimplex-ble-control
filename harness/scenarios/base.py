"""Scenario registry and the small base class every scenario module uses."""
import importlib
import pkgutil
from dataclasses import dataclass
from pathlib import Path


@dataclass
class NodeSpec:
    """One phone in the scenario: what it is configured with and who it talks to."""

    name: str
    heaters: object = "all"          # "all" or a list of heater labels
    peers: object = "all"            # "all", [] or a list of node names
    remote: str | None = None        # poll this node's hub (this node is the remote client)
    hub_enabled: bool = True


class Scenario:
    """Base class: subclasses set class attributes (not dataclass fields, which would shadow them)."""

    name = ""
    description = ""
    poll_seconds = 1.0
    #: wall-clock budget for run(); the driver fails the scenario at this point
    timeout_s = 300.0
    #: scenarios that need the real UI are reduced (or skipped) under --fake
    requires_real = False
    #: keep injected faults at the end (only soak-style scenarios)
    allow_faults_at_end = False
    extra_expectations = {}

    def build(self, node_count=None):
        return [NodeSpec("node1")]

    def expectations(self):
        return dict({"remote_reconnect_s": 15.0, "allow_faults_at_end": self.allow_faults_at_end},
                    **self.extra_expectations)

    async def run(self, ctx):
        raise NotImplementedError

    # ---- small conveniences used by most scenarios
    async def require(self, ctx, condition, detail, **evidence):
        """Record an issue unless `condition` holds; never raises."""
        return await ctx.assert_that(condition, detail, **evidence)


def load(name):
    """Import the scenario module `name` and return its SCENARIO instance."""
    module = importlib.import_module(f"harness.scenarios.{name}")
    scenario = getattr(module, "SCENARIO", None)
    if scenario is None:
        raise KeyError(f"harness/scenarios/{name}.py defines no SCENARIO")
    return scenario


def discover():
    """All scenario modules in this package, by name."""
    names = []
    for info in pkgutil.iter_modules([str(Path(__file__).parent)]):
        if info.name.startswith("_") or info.name in ("base", "common"):
            continue
        names.append(info.name)
    return sorted(names)


def load_all():
    return {name: load(name) for name in discover()}
