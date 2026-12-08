"""Tests for the emulator/adb layer that need no emulator: argument builders, logcat and trace
parsing, crash detection, the debug broadcast client and the port policy."""
import asyncio
import json

import pytest

from harness import emulators as emu

TRACE = json.dumps({"t": 1, "n": 2, "node": "node1", "th": "main", "k": "b", "name": "poll",
                    "id": 7, "p": None, "kv": {"heater": "Living room"}})
LOGCAT = [
    "12-06 10:54:53.123  1234  1250 I DIMTRACE: " + TRACE,
    "12-06 10:54:53.200  1234  1250 I DIMDBG  : {\"cmd\":\"dump\"}",
    "12-06 10:54:54.000  1234  1250 E AndroidRuntime: FATAL EXCEPTION: main",
    "12-06 10:54:54.010  1234  1250 E AndroidRuntime: Process: com.mohit.dimplex, PID: 1234",
    "12-06 10:54:54.100  1234  1250 I ActivityManager: ANR in com.mohit.dimplex",
    "12-06 10:54:55.000  1234  1250 E StrictMode: StrictMode policy violation; ~duration=50 ms",
    "12-06 10:54:55.500   560  2993 E ActivityManager: ANR in com.android.systemui",
    "--------- beginning of crash",
    "12-06 10:54:56.000  1234  1250 W DIMDBG  : a continuation line that is not a log header",
]


def test_emulator_args_are_headless_read_only_and_on_our_ports():
    args = emu.emulator_args("node0", 5562)
    assert args[:4] == ["-avd", "node0", "-port", "5562"]
    for flag in ("-read-only", "-no-window", "-no-audio", "-no-snapshot", "-no-boot-anim"):
        assert flag in args
    assert args[args.index("-gpu") + 1] == "swiftshader_indirect"
    assert args[args.index("-memory") + 1] == "1536"


def test_ports_never_collide_with_the_other_agent():
    ports = [emu.port_for_index(i) for i in range(4)]
    assert ports == [5560, 5562, 5564, 5566]
    assert 5554 not in ports
    assert emu.serial_for(5560) == "emulator-5560"


def test_emulator_refuses_port_5554():
    async def run():
        e = emu.Emulator(index=0, port=5554, runner=FakeRunner())
        with pytest.raises(RuntimeError):
            await e.start(wait=False)
    asyncio.run(run())


def test_logcat_argv_and_parsing():
    argv = emu.logcat_argv()
    assert argv[:2] == ["logcat", "-T"]
    assert "DIMTRACE:V" in argv and "AndroidRuntime:E" in argv and "*:S" in argv

    rec = emu.parse_logcat_line(LOGCAT[0])
    assert rec["tag"] == "DIMTRACE" and rec["level"] == "I"
    assert emu.parse_logcat_line(LOGCAT[6]) is None or emu.parse_logcat_line(LOGCAT[6])["tag"]
    trace = emu.parse_trace_line(LOGCAT[0])
    assert trace["k"] == "b" and trace["id"] == 7 and trace["kv"]["heater"] == "Living room"
    assert emu.parse_trace_line(LOGCAT[1]) is None       # DIMDBG is not a trace
    assert emu.parse_trace_line("garbage") is None


def test_crash_detection():
    hits = emu.scan_crashes(LOGCAT, pids=emu.trace_pids(LOGCAT))
    # the systemui ANR in the fixture is another process's problem, not the app's
    assert {h["kind"] for h in hits} == {"fatal", "anr", "strictmode"}
    assert all("systemui" not in h["line"] for h in hits)
    assert emu.scan_crashes(LOGCAT[:2]) == []


def test_logcat_collector_reads_a_file(tmp_path):
    path = tmp_path / "node1-logcat.txt"
    path.write_text("\n".join(LOGCAT))
    collector = emu.LogcatCollector(FakeAdb(), path)
    assert len(collector.traces()) == 1
    assert len(collector.crashes()) == 3


def test_debug_receiver_waits_for_the_reply_file():
    async def run():
        adb = FakeAdb(reply_seq=1, payload={"node": "node1", "ok": True, "seq": 1})
        receiver = emu.DebugReceiver(adb)
        reply = await receiver.send("dump", timeout=2, settle=0.01, poll=0.01)
        assert reply["node"] == "node1"
        assert adb.calls[0][:6] == ["am", "broadcast", "-n", emu.DEBUG_RECEIVER, "-a",
                                    "com.mohit.dimplex.DEBUG"]
        assert "seq" in adb.calls[0][-2]
        assert adb.calls[0][-1] == "1"
    asyncio.run(run())


def test_debug_receiver_falls_back_to_the_newest_reply_file():
    async def run():
        adb = FakeAdb(reply_seq=None, files=["debug-reply-4.json"],
                      payload_by_file={"debug-reply-4.json": {"cmd": "dump", "seq": 2}})
        receiver = emu.DebugReceiver(adb)
        reply = await receiver.send("dump", timeout=1, settle=0.01, poll=0.01)
        assert reply["cmd"] == "dump"
    asyncio.run(run())


def test_debug_receiver_times_out_with_the_broadcast_output():
    async def run():
        adb = FakeAdb(reply_seq=None, broadcast_out="Broadcast completed: result=0")
        receiver = emu.DebugReceiver(adb)
        with pytest.raises(TimeoutError) as e:
            await receiver.send("dump", timeout=0.2, settle=0.01, poll=0.01)
        assert "no debug reply for dump" in str(e.value)
    asyncio.run(run())


def test_adb_command_construction():
    async def run():
        runner = FakeRunner()
        adb = emu.Adb("emulator-5560", runner)
        await adb.shell("getprop", "sys.boot_completed")
        assert runner.calls[-1][1:5] == ["-s", "emulator-5560", "shell", "getprop"]
        assert runner.calls[-1][0].endswith("platform-tools/adb")
        await adb.install("/tmp/app-debug.apk")
        assert "install" in runner.calls[-1] and "-r" in runner.calls[-1]
        await adb.forward(9410, 8099)
        assert runner.calls[-1][-2:] == ["tcp:9410", "tcp:8099"]
        await adb.broadcast("start", {"a": 1}, seq=3)
        line = runner.calls[-1]
        joined = " ".join(line)
        assert "--es" in joined and "start" in joined and json.dumps({"a": 1}) in joined
    asyncio.run(run())


def test_apk_helpers(tmp_path):
    missing = tmp_path / "nope.apk"
    assert not emu.apk_available(missing)
    msg = emu.apk_missing_message(missing)
    assert "gradlew" in msg and str(missing) in msg
    real = tmp_path / "app-debug.apk"
    real.write_bytes(b"PK\3\4")
    assert emu.apk_available(real)


# ------------------------------------------------------------------ fakes
class FakeRunner:
    """Stands in for CommandRunner: records argv, answers like a healthy toolchain."""

    def __init__(self, out="1\n", rc=0):
        self.env = emu.toolchain_env({"HOME": "/home/x", "PATH": "/bin"})
        self.calls = []
        self.out, self.rc = out, rc

    async def run(self, argv, timeout=60.0, stdin=None):
        self.calls.append(list(argv))
        if argv and "adb" in argv[0]:
            return emu.Result(0, "Success\n" if "install" in argv else "package:android\n", "")
        return emu.Result(self.rc, self.out, "")


class FakeAdb:
    """Stand-in for emulators.Adb used by DebugReceiver."""

    def __init__(self, reply_seq=1, payload=None, files=(), payload_by_file=None,
                 broadcast_out="Broadcast completed: result=0"):
        self.reply_seq = reply_seq
        self.payload = payload or {}
        self.files = list(files)
        self.payload_by_file = payload_by_file or {}
        self.broadcast_out = broadcast_out
        self.calls = []
        self.serial = "emulator-5560"
        self.adb = "/adb"
        self.runner = FakeRunner()

    async def broadcast(self, cmd, payload=None, seq=None, timeout=30.0):
        argv = ["am", "broadcast", "-n", emu.DEBUG_RECEIVER, "-a",
                "com.mohit.dimplex.DEBUG", "--es", "cmd", cmd]
        if payload is not None:
            argv += ["--es", "json", json.dumps(payload)]
        if seq is not None:
            argv += ["--es", "seq", str(seq)]
        self.calls.append(argv)
        return emu.Result(0, self.broadcast_out, "")

    async def cat(self, path, timeout=30.0):
        name = path.rsplit("/", 1)[-1]
        if self.reply_seq is not None and name == f"debug-reply-{self.reply_seq}.json":
            return emu.Result(0, json.dumps(self.payload), "")
        if name in self.payload_by_file:
            return emu.Result(0, json.dumps(self.payload_by_file[name]), "")
        return emu.Result(1, "", "cat: no such file")

    async def ls(self, path, timeout=20.0):
        return emu.Result(0, " ".join(self.files), "")

    async def shell(self, *args, timeout=60.0):
        self.calls.append(list(args))
        return emu.Result(0, "", "")


def test_avd_clone_helpers(tmp_path):
    avd_home = tmp_path / "avd"
    (avd_home / "node0.avd").mkdir(parents=True)
    (avd_home / "node0.avd/config.ini").write_text(
        "abi.type = x86_64\nhw.device.name = pixel_6\n"
        "image.sysdir.1 = system-images/android-34/google_apis/x86_64/\n")
    config = emu.read_avd_config(avd_home, "node0")
    assert config["hw.device.name"] == "pixel_6"
    assert emu.system_image_package(config) == "system-images;android-34;google_apis;x86_64"
    assert emu.private_avd_name(5560) == "harness-5560"
    assert emu.avd_conflict("ERROR | Another emulator instance is running. Please close it")
    assert not emu.avd_conflict("INFO | booted fine")


def test_emulator_clones_a_locked_avd(tmp_path):
    """A locked shared AVD must lead to a private clone via avdmanager, not a hang."""
    async def run():
        avd_home = tmp_path / "avd"
        (avd_home / "node0.avd").mkdir(parents=True)
        (avd_home / "node0.avd/config.ini").write_text(
            "hw.device.name = pixel_6\n"
            "image.sysdir.1 = system-images/android-34/google_apis/x86_64/\n")

        class Runner(FakeRunner):
            def __init__(self):
                super().__init__()
                self.env["ANDROID_AVD_HOME"] = str(avd_home)

            async def run(self, argv, timeout=60.0, stdin=None):
                self.calls.append(list(argv))
                if "avdmanager" in str(argv[0]):
                    return emu.Result(0, "", "")
                return emu.Result(0, "", "")

        e = emu.Emulator(index=1, avd="node0", runner=Runner(), log_dir=tmp_path)
        name = await e._create_private_avd()
        assert name == "harness-5562"
        call = e.runner.calls[-1]
        assert "create" in call and "avd" in call and "-n" in call
        assert call[call.index("-k") + 1] == "system-images;android-34;google_apis;x86_64"
        assert call[call.index("--device") + 1] == "pixel_6"
        assert e.cloned_from == "node0"
    asyncio.run(run())
