"""Linux + 실제 Docker 전용 R-02 회귀. 운영 unit/백업/DB에는 연결하지 않는다."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import pty
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import reset_operator as operator


def until(predicate, seconds=60):
    deadline = time.monotonic() + seconds
    while True:
        value = predicate()
        if value:
            return value
        if time.monotonic() >= deadline:
            raise AssertionError("프로세스/컨테이너 상태 확인 시간 초과")
        time.sleep(0.05)


def guard_child(base):
    config = json.loads((base / "config.json").read_text())
    args = argparse.Namespace(root=str(base), source_dir=str(base), state_dir=str(base / "state"),
                              backup_dir=str(base), backup_lock=str(base / "backup.lock"),
                              helper_image=config["image"], mysql_container="unused-isolated-no-database",
                              db_user="virtual", expected_db_name="virtual", expected_server_uuid="virtual",
                              backup_timer="virtual.timer", backup_service="virtual.service", backup_receipt="virtual.json",
                              as_of=None, confirm_workspace=None, approve_reset=None, apply=False, recover=True)
    calls = 0
    removed_once = False
    real_checked = operator.checked
    real_state = operator.container_state
    status_failed = False
    def state(name, operation):
        nonlocal status_failed
        if config.get("closed_diagnostics") and not status_failed:
            status_failed = True
            (base / "status-error").touch()
            sys.stderr.close()
            raise RuntimeError("virtual transient daemon query error")
        return real_state(name, operation)
    def checked(command):
        nonlocal removed_once
        result = real_checked(command) if command[:2] != ["docker", "rm"] else None
        if result is not None:
            if command[:2] == ["docker", "create"] and config.get("created_barrier"):
                (base / "container-created").touch()
                until(lambda: (base / "start-gate").exists())
            return result
        if config.get("remove_error_gate") and not removed_once:
            removed_once = True
            (base / "remove-error").touch()
            until(lambda: (base / "remove-gate").exists())
            raise RuntimeError("virtual transient remove failure")
        return real_checked(command)
    def proof(_):
        nonlocal calls
        calls += 1
        if calls == 2 and config.get("startup_barrier"):
            (base / "supervisor-ready").touch()
            until(lambda: (base / "start-gate").exists())
        return dict(backend={"id": "virtual-stopped-be"}, started_at="2000-01-01T00:00:00+00:00")
    def command(args, source, state, backups, temporary, name, operation):
        program = ("import pathlib,time,signal,sys; p=pathlib.Path('/case'); "
                   "signal.signal(signal.SIGTERM,lambda *a:sys.exit(143)); (p/'helper-ready').touch();\n")
        if config.get("stop_gate"):
            program = program.replace("signal.signal(signal.SIGTERM,lambda *a:sys.exit(143)); ",
                                      "\ndef stop(*args):\n (p/'stop-requested').touch()\n end=time.monotonic()+25\n"
                                      " while not (p/'allow-stop').exists():\n"
                                      "  if time.monotonic()>end:sys.exit(98)\n  time.sleep(.02)\n"
                                      " sys.exit(143)\nsignal.signal(signal.SIGTERM,stop); ")
        if config.get("tty"):
            program += ("import getpass\n"
                        "assert getpass.getpass('virtual-input:')=='virtual-input-only'\n"
                        "(p/'input-ok').touch()\n")
        program += ("end=time.monotonic()+90\n"
                   "while not (p/'release').exists():\n"
                   " if time.monotonic()>end:sys.exit(99)\n"
                   " time.sleep(.02)\n"
                   "sys.exit(" + str(config["exit"]) + ")")
        return ["docker", "create", *(["-it"] if config.get("tty") else []),
                "--name", name, "--label", "calfit.demo.reset.operation=" + operation,
                "--label", config["label"], "--pull=never", "--network", "none", "--read-only",
                "--mount", "type=bind,source=" + str(base) + ",target=/case", "--entrypoint", "python",
                config["image"], "-c", program]
    # 운영 메타데이터만 가상화한다. flock/fork/Docker CLI/daemon/container는 실제로 실행한다.
    with patch.object(operator, "maintenance_proof", side_effect=proof), \
            patch.object(operator, "helper_command", side_effect=command), \
            patch.object(operator, "checked", side_effect=checked), patch.object(operator, "container_state", side_effect=state):
        try:
            return operator.run(args)
        except (OSError, RuntimeError, subprocess.SubprocessError):
            return 1


class DockerLifetime(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.image = os.environ["CALFIT_RESET_TEST_IMAGE"]
        cls.label = os.environ["CALFIT_RESET_TEST_LABEL"]
        if not cls.label.startswith("calfit.reset.postfix=") or not cls.image.startswith("sha256:"):
            raise RuntimeError("명시된 격리 이미지·소유 label만 허용합니다.")
        subprocess.run(["docker", "version"], check=True, capture_output=True, timeout=30)

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="calfit-reset-lifetime-")
        self.base = Path(self.tmp.name)
        (self.base / "state").mkdir()
        (self.base / ".oracle-deploy").mkdir()
        self.locks = [self.base / ".oracle-deploy/lock", self.base / "backup.lock"]
        for path in self.locks:
            path.touch()
        self.config = dict(image=self.image, label=self.label, exit=0)
        self.children = []
        self.logs = []
        self.ptyfds = []

    def launch(self, **changes):
        self.config.update(changes)
        (self.base / "config.json").write_text(json.dumps(self.config))
        log = (self.base / ("guard-" + str(len(self.children)) + ".log")).open("w+")
        self.logs.append(log)
        stdin = subprocess.DEVNULL
        if self.config.get("tty"):
            master, stdin = pty.openpty()
            self.ptyfds.extend([master, stdin])
        child = subprocess.Popen([sys.executable, str(Path(__file__).resolve()), "--guard-child", str(self.base)],
                                 stdin=stdin, stdout=log, stderr=log)
        self.children.append(child)
        return child

    def metadata(self):
        files = list((self.base / "state").glob(".reset-operator-*/supervisor.json"))
        return json.loads(files[0].read_text()) if files else None

    def ready(self):
        until(lambda: (self.base / "helper-ready").exists())
        meta = until(self.metadata)
        self.assertTrue(operator.container_state(meta["container"], meta["operation"])["running"])
        return meta

    def assert_locks_held(self):
        for path in self.locks:
            with path.open() as stream, self.assertRaises(BlockingIOError):
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def locks_free(self):
        for path in self.locks:
            with path.open() as stream:
                try:
                    fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    return False
        return True

    def finish(self, child, meta, killed_parent=False):
        (self.base / "release").touch()
        (self.base / "remove-gate").touch()
        (self.base / "allow-stop").touch()
        if not killed_parent:
            self.assertEqual(child.wait(timeout=60), self.config["exit"])
        until(self.locks_free)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))
        until(lambda: not Path("/proc/" + str(meta["supervisor_pid"])).exists() or
              Path("/proc/" + str(meta["supervisor_pid"]) + "/stat").read_text().split()[2] == "Z")

    def tearDown(self):
        (self.base / "start-gate").touch()
        (self.base / "release").touch()
        (self.base / "remove-gate").touch()
        (self.base / "allow-stop").touch()
        meta = self.metadata()
        if meta:
            value = operator.container_state(meta["container"], meta["operation"])
            if value and value["running"]:
                subprocess.run(["docker", "stop", "--time", "5", meta["container"]], check=True, capture_output=True, timeout=15)
        for child in self.children:
            if child.poll() is None:
                child.wait(timeout=60)
        until(self.locks_free)
        for log in self.logs:
            log.close()
        for fd in self.ptyfds:
            os.close(fd)
        self.tmp.cleanup()

    def test_normal_helper_holds_both_locks_then_releases(self):
        child = self.launch()
        meta = self.ready()
        self.assert_locks_held()
        self.finish(child, meta)

    def test_helper_error_exit_is_reported_after_unlock(self):
        child = self.launch(exit=7)
        meta = self.ready()
        self.assert_locks_held()
        self.finish(child, meta)

    def test_interactive_getpass_survives_independent_supervisor_session(self):
        child = self.launch(tty=True)
        meta = self.ready()
        log = self.base / "guard-0.log"
        until(lambda: "virtual-input:" in log.read_text())
        os.write(self.ptyfds[0], b"virtual-input-only\n")
        until(lambda: (self.base / "input-ok").exists())
        self.assertNotIn("virtual-input-only", log.read_text())
        self.assert_locks_held()
        self.finish(child, meta)

    def kill_guard(self, sig):
        child = self.launch()
        meta = self.ready()
        os.kill(child.pid, sig)
        self.assertEqual(child.wait(timeout=10), -sig)
        self.assertTrue(operator.container_state(meta["container"], meta["operation"])["running"])
        self.assert_locks_held()
        self.finish(child, meta, killed_parent=True)

    def test_guard_only_sigterm(self):
        self.kill_guard(signal.SIGTERM)

    def test_guard_only_sigkill(self):
        self.kill_guard(signal.SIGKILL)

    def test_supervisor_only_sigkill_parent_stops_helper_before_unlock(self):
        child = self.launch(stop_gate=True)
        meta = self.ready()
        os.kill(meta["supervisor_pid"], signal.SIGKILL)
        until(lambda: (self.base / "stop-requested").exists())
        self.assertIsNone(child.poll())
        self.assertTrue(operator.container_state(meta["container"], meta["operation"])["running"])
        self.assert_locks_held()
        (self.base / "allow-stop").touch()
        self.assertNotEqual(child.wait(timeout=60), 0)
        until(self.locks_free)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))

    def test_docker_cli_only_sigkill_stops_actual_helper_before_unlock(self):
        child = self.launch()
        meta = self.ready()
        children = Path("/proc/" + str(meta["supervisor_pid"]) + "/task/" + str(meta["supervisor_pid"]) + "/children")
        cli = until(lambda: [int(v) for v in children.read_text().split()
                             if b"start\x00--attach" in Path("/proc/" + v + "/cmdline").read_bytes()])
        self.assertEqual(len(cli), 1)
        self.assert_locks_held()
        os.kill(cli[0], signal.SIGKILL)
        self.assertNotEqual(child.wait(timeout=60), 0)
        until(self.locks_free)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))

    def test_daemon_query_error_with_closed_stderr_keeps_locks_until_actual_stop(self):
        child = self.launch(closed_diagnostics=True, stop_gate=True)
        meta = self.ready()
        children = Path("/proc/" + str(meta["supervisor_pid"]) + "/task/" + str(meta["supervisor_pid"]) + "/children")
        cli = until(lambda: [int(v) for v in children.read_text().split()
                             if b"start\x00--attach" in Path("/proc/" + v + "/cmdline").read_bytes()])
        self.assertEqual(len(cli), 1)
        os.kill(cli[0], signal.SIGKILL)
        until(lambda: (self.base / "status-error").exists())
        until(lambda: (self.base / "stop-requested").exists())
        self.assertIsNone(child.poll())
        self.assertTrue(operator.container_state(meta["container"], meta["operation"])["running"])
        self.assert_locks_held()
        (self.base / "allow-stop").touch()
        self.assertNotEqual(child.wait(timeout=60), 0)
        until(self.locks_free)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))

    def test_actual_helper_sigkill_before_unlock(self):
        child = self.launch()
        meta = self.ready()
        self.assert_locks_held()
        subprocess.run(["docker", "kill", "--signal", "KILL", meta["container"]], check=True, capture_output=True, timeout=15)
        self.assertNotEqual(child.wait(timeout=60), 0)
        until(self.locks_free)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))

    def test_guard_sigkill_at_fork_and_start_boundary(self):
        child = self.launch(startup_barrier=True)
        until(lambda: (self.base / "supervisor-ready").exists())
        meta = until(self.metadata)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))
        self.assert_locks_held()
        os.kill(child.pid, signal.SIGKILL)
        self.assertEqual(child.wait(timeout=10), -signal.SIGKILL)
        self.assert_locks_held()
        (self.base / "start-gate").touch()
        self.ready()
        self.assert_locks_held()
        self.finish(child, meta, killed_parent=True)

    def test_guard_sigkill_after_actual_create_before_start(self):
        child = self.launch(created_barrier=True)
        until(lambda: (self.base / "container-created").exists())
        meta = until(self.metadata)
        self.assertEqual(operator.container_state(meta["container"], meta["operation"])["status"], "created")
        os.kill(child.pid, signal.SIGKILL)
        self.assertEqual(child.wait(timeout=10), -signal.SIGKILL)
        self.assert_locks_held()
        (self.base / "start-gate").touch()
        self.ready()
        self.assert_locks_held()
        self.finish(child, meta, killed_parent=True)

    def test_failed_remove_and_late_restart_cannot_release_locks(self):
        child = self.launch(remove_error_gate=True)
        meta = self.ready()
        (self.base / "release").touch()
        until(lambda: (self.base / "remove-error").exists())
        self.assert_locks_held()
        self.assertFalse(operator.container_state(meta["container"], meta["operation"])["running"])
        (self.base / "release").unlink()
        (self.base / "helper-ready").unlink()
        subprocess.run(["docker", "start", meta["container"]], check=True, capture_output=True, timeout=15)
        self.ready()
        self.assert_locks_held()
        (self.base / "remove-gate").touch()
        self.assertNotEqual(child.wait(timeout=60), 0)
        until(self.locks_free)
        self.assertIsNone(operator.container_state(meta["container"], meta["operation"]))

    def competitor(self, index):
        child = self.launch()
        meta = self.ready()
        program = "import fcntl,sys; f=open(sys.argv[1]); fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)"
        result = subprocess.run([sys.executable, "-c", program, str(self.locks[index])], capture_output=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b"BlockingIOError", result.stderr)
        self.assertTrue(operator.container_state(meta["container"], meta["operation"])["running"])
        self.finish(child, meta)

    def test_competing_deployment_process_is_blocked(self):
        self.competitor(0)

    def test_competing_backup_process_is_blocked(self):
        self.competitor(1)

    def occupied(self, index):
        with self.locks[index].open() as stream:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
            child = self.launch()
            self.assertEqual(child.wait(timeout=30), 1)
            self.assertIsNone(self.metadata())

    def test_occupied_deployment_lock_rejects(self):
        self.occupied(0)

    def test_occupied_backup_lock_rejects(self):
        self.occupied(1)

    def test_duplicate_guard_rejects_while_original_helper_runs(self):
        child = self.launch()
        meta = self.ready()
        other = self.launch()
        self.assertEqual(other.wait(timeout=30), 1)
        self.assertTrue(operator.container_state(meta["container"], meta["operation"])["running"])
        self.assert_locks_held()
        self.finish(child, meta)


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--guard-child":
        raise SystemExit(guard_child(Path(sys.argv[2])))
    unittest.main(verbosity=2)
