#!/usr/bin/env python3
"""CalFit 시연 데이터 자동 초기화 통합/단위/보안/MySQL/Docker 검증 스위트."""
import argparse
import copy
from datetime import datetime, timedelta, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import dataset
import reset
import reset_auto
import reset_operator
from safety import SafetyError, query, read_all

TEST_UUID = "915b7796-e9a3-11f1-aeb2-86694c815c72"
TEST_IMAGE = "sha256:" + "4" * 64
SEOUL = timezone(timedelta(hours=9))


def load_contract():
    return json.loads((HERE / "schema-contract.json").read_text(encoding="utf-8-sig"))


def make_secret_file(directory, password, mode=0o400, name="db-password"):
    path = Path(directory) / name
    path.write_text(password + "\n", encoding="utf-8")
    if os.name != "nt":
        os.chmod(path, mode)
    return path


def sample_dry_run_output(as_of=None, target=None, delete_override=None, recreate_override=None):
    cutoff = as_of or dataset.freeze_as_of()
    anchor = dataset.parse_as_of(cutoff).date().isoformat()
    plan = dataset.build(reset.DATASET, anchor, cutoff)
    rep = dataset.report(plan)
    counts = rep["counts"]
    preserved_demo = {"workspaces": 1, "users": 20, "workspace_members": 20, "user_groups": 5}
    normal_counts = {"workspaces": 2, "users": 3, "workspace_members": 3, "schedule": 3, "costs": 1, "shedlock": 1}
    contract_tables = sorted(load_contract()["tables"].keys())
    current = {}
    deleting = {}
    recreating = {}
    preserving = {}
    for t in contract_tables:
        demo_n = counts.get(t, 0)
        norm_n = normal_counts.get(t, 0)
        pres_demo_n = preserved_demo.get(t, 0)
        cur_n = demo_n + norm_n
        del_n = demo_n - pres_demo_n
        current[t] = cur_n
        if del_n > 0:
            deleting[t] = del_n
            recreating[t] = del_n
        preserving[t] = cur_n - del_n
    if delete_override:
        deleting.update(delete_override)
        for t in contract_tables:
            preserving[t] = current[t] - deleting.get(t, 0)
    if recreate_override:
        recreating.update(recreate_override)
    return {
        "결과": "reset 사전 조회 · DB/상태 파일 변경 0건",
        "실행_가능": True,
        "차단_사유": [],
        "접속_대상": target or {"server_uuid": TEST_UUID, "database_name": "calfit"},
        "현재_테이블별_수량": current,
        "삭제_예정": deleting,
        "재생성_예정": recreating,
        "보존_예정": preserving,
        "다른_Workspace_참조": False,
        "승인_지문": "a" * 64,
        **rep,
    }


class NonInteractiveGuardTests(unittest.TestCase):
    def base_args(self, base, **extra):
        defaults = dict(
            root=str(base), source_dir=str(base / "source"), state_dir=str(base / "state"),
            backup_dir=str(base / "backups"), backup_lock=str(base / "backup.lock"),
            backup_timer="calfit-backup.timer", backup_service="calfit-backup.service",
            backup_receipt="receipt.json", mysql_container="calfit-oracle-mysql-1",
            helper_image=TEST_IMAGE, db_user="calfit_demo_operator",
            expected_server_uuid=TEST_UUID, expected_db_name="calfit",
            as_of=None, confirm_workspace=None, approve_reset=None,
            apply=False, recover=False, non_interactive=False,
            db_password_file=None, db_password_credential=None,
        )
        defaults.update(extra)
        return argparse.Namespace(**defaults)

    def test_helper_command_interactive_vs_non_interactive_no_secret_in_env_or_args(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            secret = "SuperSecret-Test-Pass-" + secrets.token_hex(8)
            pw_file = make_secret_file(base, secret)

            inter = self.base_args(base, non_interactive=False)
            cmd_inter = reset_operator.helper_command(inter, base, base, base, base, "h-inter", "1" * 32)
            self.assertIn("-it", cmd_inter)
            self.assertNotIn("-i", cmd_inter)
            self.assertFalse(any("DEMO_DB_PASSWORD" in token for token in cmd_inter))

            auto = self.base_args(base, non_interactive=True, db_password_file=str(pw_file))
            cmd_auto = reset_operator.helper_command(auto, base, base, base, base, "h-auto", "2" * 32)
            self.assertIn("-i", cmd_auto)
            self.assertNotIn("-it", cmd_auto)
            self.assertIn("DEMO_DB_PASSWORD_STDIN=1", cmd_auto)
            self.assertFalse(any(token.startswith("DEMO_DB_PASSWORD=") for token in cmd_auto))
            self.assertFalse(any(secret in token for token in cmd_auto))

    def test_credential_resolution_and_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            secret = "CredPass-" + secrets.token_hex(8)
            pw_file = make_secret_file(base, secret, mode=0o400)

            # Credential file via --db-password-file
            args = self.base_args(base, non_interactive=True, db_password_file=str(pw_file))
            resolved = reset_operator.resolve_password_path(args)
            self.assertEqual(resolved, pw_file)
            self.assertEqual(bytes(reset_operator.read_password_bytes(resolved)), secret.encode())

            # Credential via CREDENTIALS_DIRECTORY
            args_cred = self.base_args(base, non_interactive=True, db_password_credential="db-password")
            with patch.dict(os.environ, {"CREDENTIALS_DIRECTORY": str(base)}, clear=False):
                self.assertEqual(reset_operator.resolve_password_path(args_cred), pw_file)

            # Reject missing password source
            with self.assertRaises(RuntimeError):
                reset_operator.resolve_password_path(self.base_args(base, non_interactive=True))

            # Reject password file without --non-interactive
            with self.assertRaises(RuntimeError):
                reset_operator.resolve_password_path(self.base_args(base, non_interactive=False, db_password_file=str(pw_file)))

            # Reject DEMO_DB_PASSWORD in env during non-interactive mode
            with patch.dict(os.environ, {"DEMO_DB_PASSWORD": "leaked"}, clear=False), self.assertRaises(RuntimeError):
                reset_operator.resolve_password_path(args)

            # Reject symlink
            if os.name != "nt":
                link = base / "link-pass"
                link.symlink_to(pw_file)
                with self.assertRaises(RuntimeError):
                    reset_operator.resolve_password_path(self.base_args(base, non_interactive=True, db_password_file=str(link)))
                # Reject world-readable 0644
                wide = make_secret_file(base, secret, mode=0o644, name="wide-pass")
                with self.assertRaises(RuntimeError):
                    reset_operator.resolve_password_path(self.base_args(base, non_interactive=True, db_password_file=str(wide)))

            # Reject empty / multi-line password
            empty = make_secret_file(base, "", mode=0o400, name="empty-pass")
            with self.assertRaises(RuntimeError):
                reset_operator.read_password_bytes(empty)
            multi = make_secret_file(base, "line1\nline2", mode=0o400, name="multi-pass")
            with self.assertRaises(RuntimeError):
                reset_operator.read_password_bytes(multi)

    def test_supervise_non_interactive_pipes_stdin_and_never_leaks_secret(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            secret = "PipeOnlySecret-" + secrets.token_hex(12)
            pw_file = make_secret_file(base, secret)
            args = self.base_args(base, non_interactive=True, db_password_file=str(pw_file))
            proof = dict(backend={"id": "be-1", "started_at": "2026-12-01T00:00:00+00:00", "restart_count": 0},
                         started_at="2026-12-02T00:00:00+00:00")
            captured = {}

            def fake_run(cmd, **kwargs):
                captured["cmd"] = cmd
                captured["input"] = kwargs.get("input")
                return subprocess.CompletedProcess(cmd, 0)

            stderr_buf = io.StringIO()
            with patch.object(reset_operator, "maintenance_proof", return_value=proof), \
                    patch.object(reset_operator, "checked", return_value="") as checked_mock, \
                    patch.object(reset_operator.subprocess, "run", side_effect=fake_run), \
                    patch.object(reset_operator, "wait_stopped", return_value={"running": False, "status": "exited", "exit": 0}), \
                    patch("sys.stderr", stderr_buf):
                rc = reset_operator.supervise(args, base, base, base, proof, "a" * 32)
            self.assertEqual(rc, 0)
            self.assertEqual(captured["cmd"], ["docker", "start", "--attach", "--interactive", "calfit-demo-reset-" + "a" * 32])
            self.assertEqual(captured["input"], (secret + "\n").encode())
            self.assertNotIn(secret, stderr_buf.getvalue())
            for call in checked_mock.call_args_list:
                self.assertFalse(any(secret in str(tok) for tok in call.args[0]))

    def test_demo_connect_stdin_mode(self):
        try:
            import demo
        except ImportError:
            self.skipTest("pymysql/bcrypt가 설치된 helper 환경에서 실행")
        secret = "StdinSecret-" + secrets.token_hex(8)
        captured = {}

        def fake_connect(**kwargs):
            captured.update(kwargs)
            return object()

        env = {"DEMO_DB_HOST": "127.0.0.1", "DEMO_DB_PORT": "3306", "DEMO_DB_USER": "calfit_demo_operator",
               "DEMO_DB_NAME": "calfit", "DEMO_DB_PASSWORD_STDIN": "1"}
        with patch.dict(os.environ, env, clear=False), \
                patch.object(demo.pymysql, "connect", side_effect=fake_connect), \
                patch("sys.stdin", io.StringIO(secret + "\n")):
            os.environ.pop("DEMO_DB_PASSWORD", None)
            demo.connect()
        self.assertEqual(captured["password"], secret)
        self.assertNotIn("DEMO_DB_PASSWORD_STDIN", os.environ)

        with patch.dict(os.environ, {**env, "DEMO_DB_PASSWORD": "forbidden"}, clear=False), \
                self.assertRaises(SafetyError):
            demo.connect()

        with patch.dict(os.environ, env, clear=False), patch("sys.stdin", io.StringIO("")), \
                self.assertRaises(SafetyError):
            os.environ.pop("DEMO_DB_PASSWORD", None)
            demo.connect()


class BackupVerificationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="backup-verify-test-")
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.backup_dir = self.base / "backups"
        self.backup_dir.mkdir(mode=0o700)
        self.backup_lock = self.base / "backup.lock"
        self.backup_lock.touch()
        self.backup_script = self.base / "calfit-mysql-backup"
        self.backup_script.write_text(
            '#!/usr/bin/env bash\nCONTAINER="calfit-oracle-mysql-1"\nmysqldump --databases calfit\n',
            encoding="utf-8",
        )
        self.args = argparse.Namespace(
            backup_dir=str(self.backup_dir),
            backup_lock=str(self.backup_lock),
            backup_script=str(self.backup_script),
            backup_service="calfit-backup.service",
            backup_timeout=60,
            mysql_container="calfit-oracle-mysql-1",
            expected_server_uuid=TEST_UUID,
            expected_db_name="calfit",
        )

    def create_backup_files(self, base_name, *, corrupt_age_sha=False, corrupt_gz_sha=False,
                            bad_age_header=False, create_r2_ok=True, mtime=None):
        gz = self.backup_dir / base_name
        gz.write_bytes(b"\x1f\x8b\x08virtual-gzip-payload")
        gz_sha = hashlib.sha256(gz.read_bytes()).hexdigest()
        (self.backup_dir / f"{base_name}.sha256").write_text(
            f"{('0' * 64 if corrupt_gz_sha else gz_sha)}  {base_name}\n", encoding="utf-8",
        )
        age = self.backup_dir / f"{base_name}.age"
        age.write_bytes(
            (b"NOT-AGE-HEADER\n" if bad_age_header else b"age-encryption.org/v1\nvirtual-age-payload\n")
        )
        age_sha = hashlib.sha256(age.read_bytes()).hexdigest()
        (self.backup_dir / f"{base_name}.age.sha256").write_text(
            f"{('f' * 64 if corrupt_age_sha else age_sha)}  {base_name}.age\n", encoding="utf-8",
        )
        r2 = self.backup_dir / f"{base_name}.r2-ok"
        if create_r2_ok:
            r2.touch()
        if mtime is not None:
            for p in (gz, age, r2):
                if p.exists():
                    os.utime(p, (mtime, mtime))

    def good_journal(self, base_name):
        return "\n".join([
            "[2026-12-03 04:46:01 KST] Backup started",
            "[2026-12-03 04:46:02 KST] MySQL dump: OK",
            "[2026-12-03 04:46:02 KST] Original backup integrity: OK",
            "[2026-12-03 04:46:02 KST] Backup encryption: OK",
            "[2026-12-03 04:46:02 KST] Local backup saved: OK",
            "[2026-12-03 04:46:03 KST] R2 upload: OK",
            "[2026-12-03 04:46:04 KST] R2 download verification: OK",
            "[2026-12-03 04:46:04 KST] External backup verified: OK",
            "[2026-12-03 04:46:04 KST] Local retention cleanup: OK",
            "[2026-12-03 04:46:04 KST] Backup completed successfully",
            "[2026-12-03 04:46:04 KST] Backup duration: 3 seconds",
            f"[2026-12-03 04:46:04 KST] Backup name: {base_name}",
        ])

    def run_case(self, *, start_rc=0, show_props=None, journal_text=None, create_kwargs=None,
                 be_offset_sec=-10, lock_held=False, dbus_exit_usec=None, dbus_exit_payload=None,
                 dbus_get_unit_rc=0, dbus_inv_before=None, dbus_inv_after=None, dbus_invalid_json=False):
        base_name = "calfit_20261203_044601.sql.gz"
        inv_id = "b" * 32
        now_dt = datetime.now(timezone.utc)
        now_usec = int(now_dt.timestamp() * 1_000_000)
        exit_usec = now_usec if dbus_exit_usec is None else dbus_exit_usec
        props = {
            "ActiveState": "inactive", "SubState": "dead", "Result": "success",
            "ExecMainCode": "1", "ExecMainStatus": "0",
            "ExecMainExitTimestamp": now_dt.astimezone(SEOUL).strftime("%a %Y-%m-%d %H:%M:%S KST"),
            "InvocationID": inv_id,
        }
        if show_props:
            props.update(show_props)

        unit_path = "/org/freedesktop/systemd1/unit/calfit_2dbackup_2eservice"
        inv_reads = {"count": 0}

        def fake_systemd_show(unit, requested_props):
            self.assertNotIn("ExecMainExitTimestampUSec", requested_props)
            return {k: props[k] for k in requested_props if k in props}

        def fake_run_cmd(cmd, **kwargs):
            if cmd[:2] == ["systemctl", "start"]:
                if start_rc == 0:
                    self.create_backup_files(base_name, **(create_kwargs or {}))
                return subprocess.CompletedProcess(cmd, start_rc, b"", b"")
            if cmd[0] == "busctl":
                if "GetUnit" in cmd:
                    if dbus_get_unit_rc != 0:
                        return subprocess.CompletedProcess(cmd, dbus_get_unit_rc, b"", b"Unit not loaded")
                    if dbus_invalid_json:
                        return subprocess.CompletedProcess(cmd, 0, b"not-json", b"")
                    return subprocess.CompletedProcess(cmd, 0, json.dumps({"type": "o", "data": [unit_path]}).encode(), b"")
                if cmd[-1] == "InvocationID":
                    inv_reads["count"] += 1
                    chosen = inv_id
                    if inv_reads["count"] == 1 and dbus_inv_before is not None:
                        chosen = dbus_inv_before
                    elif inv_reads["count"] >= 2 and dbus_inv_after is not None:
                        chosen = dbus_inv_after
                    return subprocess.CompletedProcess(
                        cmd, 0, json.dumps({"type": "ay", "data": list(bytes.fromhex(chosen))}).encode(), b"",
                    )
                if cmd[-1] == "ExecMainExitTimestamp":
                    if dbus_invalid_json:
                        return subprocess.CompletedProcess(cmd, 0, b"{invalid", b"")
                    payload = {"type": "t", "data": exit_usec} if dbus_exit_payload is None else dbus_exit_payload
                    return subprocess.CompletedProcess(cmd, 0, json.dumps(payload).encode(), b"")
            if cmd[0] == "journalctl":
                text = self.good_journal(base_name) if journal_text is None else journal_text
                return subprocess.CompletedProcess(cmd, 0, text.encode(), b"")
            raise AssertionError(f"Unexpected cmd: {cmd}")

        be_finished = now_dt + timedelta(seconds=be_offset_sec)
        with patch.object(reset_auto, "run_cmd", side_effect=fake_run_cmd), \
                patch.object(reset_auto, "systemd_show", side_effect=fake_systemd_show), \
                patch.object(reset_auto, "check_flock_free", return_value=not lock_held):
            return reset_auto.run_and_verify_backup(self.args, be_finished, "20261203T044600-abcd1234")

    def test_valid_backup_produces_reset_md_compliant_receipt(self):
        info = self.run_case()
        receipt_path = self.backup_dir / info["receipt_filename"]
        log_path = self.backup_dir / info["log_filename"]
        self.assertTrue(receipt_path.is_file())
        self.assertTrue(log_path.is_file())
        receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
        self.assertEqual(receipt["version"], 1)
        self.assertEqual(receipt["status"], "SUCCESS")
        self.assertEqual(receipt["binding"], {"server_uuid": TEST_UUID, "database_name": "calfit"})
        self.assertTrue(receipt["artifact"].startswith("/backup/calfit_"))
        self.assertTrue(receipt["artifact"].endswith(".sql.gz.age"))

        # Verify against actual reset.backup() logic (rewriting /backup -> local backup_dir)
        local_receipt = dict(receipt,
                             artifact=str(self.backup_dir / Path(receipt["artifact"]).name),
                             log_file=str(self.backup_dir / Path(receipt["log_file"]).name))
        local_receipt_path = self.base / "local-receipt.json"
        local_receipt_path.write_text(json.dumps(local_receipt), encoding="utf-8")
        proof = {"started_at": (datetime.now(timezone.utc) - timedelta(seconds=30)).isoformat()}
        digest_val = reset.backup(
            argparse.Namespace(backup_receipt=str(local_receipt_path)),
            {"server_uuid": TEST_UUID, "database_name": "calfit"},
            proof,
        )
        self.assertEqual(len(digest_val), 64)

    def test_backup_failures_are_all_blocked(self):
        cases = [
            ("service_nonzero", dict(start_rc=1)),
            ("result_failed", dict(show_props={"Result": "exit-code", "ExecMainStatus": "1"})),
            ("lock_still_held", dict(lock_held=True)),
            ("journal_has_error", dict(journal_text=self.good_journal("calfit_20261203_044601.sql.gz") + "\nERROR: failed")),
            ("missing_r2_marker_log", dict(journal_text="Backup completed successfully\nBackup name: calfit_20261203_044601.sql.gz")),
            ("missing_r2_ok_file", dict(create_kwargs={"create_r2_ok": False})),
            ("corrupt_age_sha", dict(create_kwargs={"corrupt_age_sha": True})),
            ("corrupt_gz_sha", dict(create_kwargs={"corrupt_gz_sha": True})),
            ("bad_age_header", dict(create_kwargs={"bad_age_header": True})),
            ("stale_backup_before_be_stop", dict(
                create_kwargs={"mtime": (datetime.now(timezone.utc) - timedelta(minutes=5)).timestamp()},
                be_offset_sec=-5,
            )),
            ("missing_show_exit_timestamp", dict(show_props={"ExecMainExitTimestamp": ""})),
            ("na_show_exit_timestamp", dict(show_props={"ExecMainExitTimestamp": "n/a"})),
            ("dbus_get_unit_failed", dict(dbus_get_unit_rc=1)),
            ("dbus_invalid_json", dict(dbus_invalid_json=True)),
            ("dbus_exit_timestamp_zero", dict(dbus_exit_usec=0)),
            ("dbus_exit_timestamp_bad_type", dict(dbus_exit_payload={"type": "s", "data": "123456"})),
            ("dbus_invocation_id_mismatch_before", dict(dbus_inv_before="c" * 32)),
            ("dbus_invocation_id_mismatch_after", dict(dbus_inv_after="d" * 32)),
            ("past_service_exit_timestamp", dict(
                dbus_exit_usec=int((datetime.now(timezone.utc) - timedelta(minutes=2)).timestamp() * 1_000_000),
                be_offset_sec=-10,
            )),
            ("future_service_exit_timestamp", dict(
                dbus_exit_usec=int((datetime.now(timezone.utc) + timedelta(minutes=2)).timestamp() * 1_000_000),
            )),
            ("expired_backup_over_30_minutes", dict(
                dbus_exit_usec=int((datetime.now(timezone.utc) - timedelta(minutes=35)).timestamp() * 1_000_000),
                create_kwargs={"mtime": (datetime.now(timezone.utc) - timedelta(minutes=35)).timestamp()},
                be_offset_sec=-40 * 60,
            )),
        ]
        for label, kwargs in cases:
            with self.subTest(case=label):
                for p in list(self.backup_dir.iterdir()):
                    p.unlink()
                with self.assertRaises(reset_auto.OrchestratorError) as ctx:
                    self.run_case(**kwargs)
                self.assertEqual(ctx.exception.code, "BACKUP_FAILED")


class PolicyGateTests(unittest.TestCase):
    def make_args(self, **extra):
        defaults = dict(
            expected_server_uuid=TEST_UUID,
            expected_db_name="calfit",
            max_delete_rows=5000,
        )
        defaults.update(extra)
        return argparse.Namespace(**defaults)

    def test_valid_dry_run_passes_policy_gate(self):
        dr = sample_dry_run_output()
        approved = reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})
        self.assertEqual(approved["preserved_demo_rows"], 46)
        self.assertEqual(approved["recreate_total"], 1351)
        self.assertEqual(approved["delete_total"], 1351)
        self.assertEqual(approved["approve_reset"], "a" * 64)

    def test_policy_gate_rejects_unauthorized_or_anomalous_dry_run(self):
        # 1) wrong tenant
        dr = sample_dry_run_output()
        dr["tenant"] = "00000000-0000-0000-0000-000000000000"
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})

        # 2) cross-workspace reference
        dr = sample_dry_run_output()
        dr["다른_Workspace_참조"] = True
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})

        # 3) forbidden table in delete list
        dr = sample_dry_run_output(delete_override={"users": 1})
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})

        # 4) preserved table in recreate list
        dr = sample_dry_run_output(recreate_override={"users": 1})
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})

        # 5) delete exceeds max_delete_rows
        dr = sample_dry_run_output(delete_override={"notifications": 5000})
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(max_delete_rows=2000), dr, dataset, reset, {})

        # 6) quota override lower than plan
        dr = sample_dry_run_output()
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {"recruitments": 5})

        # 7) blocked precheck
        dr = sample_dry_run_output()
        dr["실행_가능"] = False
        dr["차단_사유"] = ["보존 행 변경"]
        with self.assertRaises(reset_auto.OrchestratorError) as ctx:
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})
        self.assertEqual(ctx.exception.code, "PRECHECK_REJECTED")

        # 8) per-table recreate table skew even with same sum 1,351
        dr = sample_dry_run_output()
        dr["재생성_예정"]["notifications"] += 1
        dr["재생성_예정"]["announcement_boards"] -= 1
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {})

        # 9) preservation mismatch against pre_summary normal_row_counts
        dr = sample_dry_run_output()
        pre_summary = {"normal_row_counts": {"workspaces": 2, "users": 3, "workspace_members": 3,
                                             "schedule": 4, "costs": 1, "shedlock": 1}}
        with self.assertRaises(reset_auto.OrchestratorError):
            reset_auto.validate_dry_run_policy(self.make_args(), dr, dataset, reset, {}, pre_summary=pre_summary)


class OrchestrationTests(unittest.TestCase):
    """12단계 오케스트레이션 및 실패·복구·동시성 시나리오 (실제 Linux flock 사용)."""

    def setUp(self):
        if os.name == "nt":
            self.skipTest("Linux flock 전용 오케스트레이션 테스트")
        self.tmp = tempfile.TemporaryDirectory(prefix="auto-reset-orch-")
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / "BE"
        self.root.mkdir()
        (self.root / ".env.prod").write_text("DUMMY=1\n", encoding="utf-8")
        (self.root / ".env.image").write_text("BACKEND_IMAGE=local\n", encoding="utf-8")
        (self.root / "docker-compose.prod.yml").write_text("name: calfit-oracle\n", encoding="utf-8")
        (self.root / ".oracle-deploy").mkdir(mode=0o700)
        self.deploy_lock = self.root / ".oracle-deploy/lock"
        self.deploy_lock.touch()

        self.state_dir = self.base / "state"
        self.state_dir.mkdir(mode=0o700)
        self.manifest_path = self.state_dir / (reset.DATASET + ".json")
        self.manifest = {
            "version": 1, "plan_revision": 2, "as_of": "2026-11-29T15:00:00+09:00",
            "dataset": reset.DATASET, "tenant": reset.TENANT, "anchor": "2026-11-29",
            "binding": {"server_uuid": TEST_UUID, "database_name": "calfit"},
            "phase": "APPLIED", "order": [], "records": {},
        }
        self.manifest_path.write_text(json.dumps(self.manifest), encoding="utf-8")

        self.backup_dir = self.base / "backups"
        self.backup_dir.mkdir(mode=0o700)
        self.backup_lock = self.base / "backup.lock"
        self.backup_lock.touch()
        self.backup_script = self.base / "calfit-mysql-backup"
        self.backup_script.write_text(
            '#!/usr/bin/env bash\nCONTAINER="calfit-oracle-mysql-1"\nmysqldump --databases calfit\n',
            encoding="utf-8",
        )
        self.secret = "OrchSecret-" + secrets.token_hex(12)
        self.cred_file = make_secret_file(self.base, self.secret, mode=0o400)
        self.orch_lock = self.base / "demo-reset.lock"
        self.marker = self.base / "maintenance.state"

        self.unit_states = {
            "cloudflared.service": "active",
            "calfit-deploy.timer": "active",
            "calfit-backup.timer": "active",
            "calfit-deploy.service": "inactive",
            "calfit-backup.service": "inactive",
        }
        self.events = []
        self.be_running = True
        self.be_finished_at = None

    def make_args(self, **extra):
        defaults = dict(
            root=str(self.root), source_dir=str(HERE), state_dir=str(self.state_dir),
            backup_dir=str(self.backup_dir), backup_lock=str(self.backup_lock),
            backup_script=str(self.backup_script), backup_timer="calfit-backup.timer",
            backup_service="calfit-backup.service", deploy_timer="calfit-deploy.timer",
            deploy_service="calfit-deploy.service", ingress_service="cloudflared.service",
            compose_project="calfit-oracle", mysql_container="calfit-oracle-mysql-1",
            helper_image=TEST_IMAGE, db_user="calfit_demo_operator",
            db_password_file=str(self.cred_file), db_password_credential=None,
            expected_server_uuid=TEST_UUID, expected_db_name="calfit",
            orchestrator_lock=str(self.orch_lock), maintenance_marker=str(self.marker),
            docker_host="unix:///var/run/docker.sock", api_port=8080, actuator_port=8081,
            external_health_url="https://api.calfit.co.kr/health", external_health_timeout=2,
            quota_overrides=None, max_delete_rows=5000, drain_seconds=0, drain_timeout=1,
            wait_jobs_timeout=2, be_stop_timeout=5, db_drain_timeout=2, backup_timeout=10,
            reset_timeout=10, be_health_timeout=5, healthcheck_retries=2,
            check_only=False, dry_run=False, apply=True,
        )
        defaults.update(extra)
        return argparse.Namespace(**defaults)

    def run_orchestrated(self, args, *, backup_side_effect=None, guard_side_effect=None,
                         preflight_side_effect=None, be_healthy=True):
        dr = sample_dry_run_output()
        pre_digest = {"normal_digest": "1" * 64, "preserved_demo_digest": "2" * 64,
                      "normal_workspace_count": 2, "preserved_demo_count": 46, "ready_for_backup": True,
                      "normal_row_counts": {"workspaces": 2, "users": 3, "workspace_members": 3,
                                            "schedule": 3, "costs": 1, "shedlock": 1}}

        def fake_systemd_show(unit, props):
            return {"LoadState": "loaded", "ActiveState": self.unit_states.get(unit, "inactive")}

        def fake_run_cmd(cmd, **kwargs):
            self.events.append(cmd[:3])
            if cmd[0] == "systemctl" and cmd[1] == "stop":
                self.unit_states[cmd[2]] = "inactive"
                return subprocess.CompletedProcess(cmd, 0, b"", b"")
            if cmd[0] == "systemctl" and cmd[1] == "start":
                self.unit_states[cmd[2]] = "active"
                return subprocess.CompletedProcess(cmd, 0, b"", b"")
            if cmd[0] == "ss":
                return subprocess.CompletedProcess(cmd, 0, b"", b"")
            if cmd[0] == "curl":
                return subprocess.CompletedProcess(cmd, 0, b"200", b"")
            return subprocess.CompletedProcess(cmd, 0, b"", b"")

        def fake_compose(a, *cargs, **kwargs):
            self.events.append(["compose", *cargs])
            if cargs[0] == "stop":
                self.be_running = False
                self.be_finished_at = datetime.now(timezone.utc).isoformat()
            elif cargs[0] == "start":
                self.be_running = True
            return subprocess.CompletedProcess(["compose", *cargs], 0, b"", b"")

        def fake_docker(a, *dargs, **kwargs):
            if dargs[0] == "image" and dargs[1] == "inspect":
                return subprocess.CompletedProcess(dargs, 0, b'{"Architecture":"arm64","Os":"linux"}', b"")
            if dargs[0] == "ps":
                if any("calfit-demo-reset-" in x for x in dargs):
                    return subprocess.CompletedProcess(dargs, 0, b"", b"")
                if any("service=mysql" in x for x in dargs):
                    return subprocess.CompletedProcess(dargs, 0, b"mysql-id-1\n", b"")
                if any("service=core-api" in x for x in dargs):
                    return subprocess.CompletedProcess(dargs, 0, b"api-id-1\n", b"")
            if dargs[0] == "inspect":
                target = dargs[-1]
                if "Ends" in dargs[2]:
                    return subprocess.CompletedProcess(dargs, 0, b'{"Interval":0,"Ends":[]}', b"")
                if target in {"mysql-id-1", "calfit-oracle-mysql-1"}:
                    payload = {"Id": "mysql-id-1", "RestartCount": 0,
                               "State": {"Status": "running", "Running": True, "Restarting": False,
                                         "StartedAt": "2026-12-01T00:00:00Z", "FinishedAt": "0001-01-01T00:00:00Z",
                                         "HealthStatus": "healthy"},
                               "Config": {"Labels": {"com.docker.compose.project": "calfit-oracle",
                                                     "com.docker.compose.service": "mysql"}}}
                else:
                    payload = {"Id": "api-id-1", "RestartCount": 0,
                               "State": {"Status": "running" if self.be_running else "exited",
                                         "Running": self.be_running, "Restarting": False,
                                         "StartedAt": "2026-12-01T00:00:00Z",
                                         "FinishedAt": self.be_finished_at or "2026-12-02T00:00:00Z",
                                         "HealthStatus": "healthy" if be_healthy else "unhealthy"},
                               "Config": {"Labels": {"com.docker.compose.project": "calfit-oracle",
                                                     "com.docker.compose.service": "core-api"}}}
                return subprocess.CompletedProcess(dargs, 0, json.dumps(payload).encode(), b"")
            if dargs[0] == "exec":
                body = b'{"status":"UP"}' if be_healthy else b'{"status":"DOWN"}'
                return subprocess.CompletedProcess(dargs, 0 if be_healthy else 1, body, b"")
            return subprocess.CompletedProcess(dargs, 0, b"", b"")

        def default_backup(a, be_fin, run_id):
            self.events.append(["backup", run_id])
            return {"receipt_filename": f"reset-receipt-{run_id}.json", "backup_base": "calfit_20261203_044601.sql.gz"}

        def default_preflight(a, cp, mode, extra_args=None):
            self.events.append(["preflight", mode])
            if mode == "pre-check":
                return 0, pre_digest, ""
            return 0, {**pre_digest, "총_행수": 1397}, ""

        def default_guard(a, cp, receipt, *, apply_mode=False, as_of=None, approve_reset=None):
            self.events.append(["guard", "apply" if apply_mode else "dry-run"])
            if not apply_mode:
                return 0, dr, ""
            return 0, {"결과": "시연 도메인 데이터 reset 완료", "보존_행": 46, "삭제_행": 1351,
                       "counts": dr["counts"], "as_of": as_of, "anchor": dr["anchor"]}, ""

        stderr_buf = io.StringIO()
        with patch.object(reset_auto, "systemd_show", side_effect=fake_systemd_show), \
                patch.object(reset_auto, "run_cmd", side_effect=fake_run_cmd), \
                patch.object(reset_auto, "compose_cmd", side_effect=fake_compose), \
                patch.object(reset_auto, "docker_cmd", side_effect=fake_docker), \
                patch.object(reset_auto, "run_and_verify_backup", side_effect=backup_side_effect or default_backup), \
                patch.object(reset_auto, "run_preflight_helper", side_effect=preflight_side_effect or default_preflight), \
                patch.object(reset_auto, "run_reset_guard", side_effect=guard_side_effect or default_guard), \
                patch("sys.stderr", stderr_buf):
            rc, summary = reset_auto.orchestrate(args)
        # Verify secret never appears in stderr, summary, or marker
        self.assertNotIn(self.secret, stderr_buf.getvalue())
        self.assertNotIn(self.secret, json.dumps(summary))
        if self.marker.exists():
            self.assertNotIn(self.secret, self.marker.read_text(encoding="utf-8"))
        return rc, summary

    def test_full_12_step_apply_success_and_respects_inactive_timer(self):
        # calfit-deploy.timer was intentionally inactive -> must NOT be started in step 12
        self.unit_states["calfit-deploy.timer"] = "inactive"
        rc, summary = self.run_orchestrated(self.make_args(apply=True))
        self.assertEqual(rc, 0)
        self.assertEqual(summary["status"], "SUCCESS")
        self.assertEqual(summary["code"], "SUCCESS")
        self.assertTrue(summary["be_restarted"])
        self.assertTrue(summary["services_restored"])
        self.assertTrue(self.be_running)
        self.assertEqual(self.unit_states["cloudflared.service"], "active")
        self.assertEqual(self.unit_states["calfit-backup.timer"], "active")
        self.assertEqual(self.unit_states["calfit-deploy.timer"], "inactive")
        self.assertFalse(self.marker.exists())

    def test_dry_run_mode_never_calls_apply_and_restores_services(self):
        rc, summary = self.run_orchestrated(self.make_args(apply=False, dry_run=True))
        self.assertEqual(rc, 0)
        self.assertEqual(summary["code"], "DRY_RUN_OK")
        self.assertNotIn(["guard", "apply"], self.events)
        self.assertTrue(self.be_running)
        self.assertEqual(self.unit_states["cloudflared.service"], "active")
        self.assertEqual(self.unit_states["calfit-deploy.timer"], "active")
        self.assertEqual(self.unit_states["calfit-backup.timer"], "active")

    def test_backup_failure_blocks_reset_and_restores_services(self):
        def fail_backup(*a, **kw):
            raise reset_auto.OrchestratorError("BACKUP_FAILED", "R2 검증 실패")
        rc, summary = self.run_orchestrated(self.make_args(apply=True), backup_side_effect=fail_backup)
        self.assertEqual(rc, 1)
        self.assertEqual(summary["code"], "BACKUP_FAILED")
        self.assertFalse(any(e[0] == "guard" for e in self.events))
        self.assertTrue(summary["be_restarted"])
        self.assertTrue(summary["services_restored"])
        self.assertTrue(self.be_running)
        self.assertEqual(self.unit_states["cloudflared.service"], "active")

    def test_duplicate_orchestrator_lock_blocks_without_touching_services(self):
        import fcntl
        self.orch_lock.touch()
        with self.orch_lock.open("r+") as stream:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(reset_auto.OrchestratorError) as ctx:
                self.run_orchestrated(self.make_args(apply=True))
            self.assertEqual(ctx.exception.code, "LOCK_CONTENTION")
        self.assertEqual(self.events, [])
        self.assertTrue(self.be_running)

    def test_concurrent_deploy_or_backup_flock_aborts_before_stopping_be(self):
        import fcntl
        for lock_file in (self.deploy_lock, self.backup_lock):
            with self.subTest(lock=lock_file.name):
                self.events.clear()
                self.unit_states.update({"cloudflared.service": "active", "calfit-deploy.timer": "active",
                                         "calfit-backup.timer": "active"})
                with lock_file.open("r+") as stream:
                    fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    rc, summary = self.run_orchestrated(self.make_args(apply=True, wait_jobs_timeout=1))
                self.assertEqual(rc, 1)
                self.assertEqual(summary["code"], "CONCURRENT_JOB_TIMEOUT")
                self.assertFalse(any(e[0] == "compose" for e in self.events))
                self.assertTrue(self.be_running)
                self.assertEqual(self.unit_states["cloudflared.service"], "active")
                self.assertEqual(self.unit_states["calfit-deploy.timer"], "active")
                self.assertEqual(self.unit_states["calfit-backup.timer"], "active")

    def test_preexisting_incomplete_journal_aborts_before_stopping_anything(self):
        for phase in ("STARTED", "READY"):
            with self.subTest(phase=phase):
                (self.state_dir / (reset.DATASET + ".reset.json")).write_text(
                    json.dumps({"phase": phase, "operation_id": "a" * 32}), encoding="utf-8",
                )
                with self.assertRaises(reset_auto.OrchestratorError) as ctx:
                    self.run_orchestrated(self.make_args(apply=True))
                self.assertEqual(ctx.exception.code, "INCOMPLETE_JOURNAL_PREEXISTING")
                self.assertTrue(self.be_running)
                self.assertEqual(self.unit_states["cloudflared.service"], "active")

    def test_apply_failure_with_started_or_ready_journal_never_restarts_be(self):
        for phase, expected_code in (("STARTED", "APPLY_FAILED_BEFORE_COMMIT"),
                                     ("READY", "APPLY_FAILED_AFTER_COMMIT")):
            with self.subTest(phase=phase):
                self.events.clear()
                self.be_running = True
                self.unit_states.update({"cloudflared.service": "active", "calfit-deploy.timer": "active",
                                         "calfit-backup.timer": "active"})
                jpath = self.state_dir / (reset.DATASET + ".reset.json")
                jpath.unlink(missing_ok=True)
                self.marker.unlink(missing_ok=True)
                dr = sample_dry_run_output()

                def failing_guard(a, cp, receipt, *, apply_mode=False, **kw):
                    if not apply_mode:
                        return 0, dr, ""
                    jpath.write_text(json.dumps({"phase": phase, "operation_id": "c" * 32}), encoding="utf-8")
                    return 1, None, "simulated failure"

                rc, summary = self.run_orchestrated(self.make_args(apply=True), guard_side_effect=failing_guard)
                self.assertEqual(rc, 1)
                self.assertEqual(summary["code"], expected_code)
                self.assertFalse(summary["be_restarted"])
                self.assertFalse(summary["services_restored"])
                self.assertFalse(self.be_running)
                self.assertEqual(self.unit_states["cloudflared.service"], "inactive")
                self.assertEqual(self.unit_states["calfit-deploy.timer"], "inactive")
                self.assertEqual(self.unit_states["calfit-backup.timer"], "inactive")
                marker = json.loads(self.marker.read_text(encoding="utf-8"))
                self.assertEqual(marker["phase"], "HALTED_MANUAL_RECOVERY_REQUIRED")
                self.assertEqual(marker["code"], expected_code)

    def test_post_verify_failure_never_restarts_be(self):
        def failing_post(a, cp, mode, extra_args=None):
            if mode == "pre-check":
                return 0, {"normal_digest": "1" * 64, "preserved_demo_digest": "2" * 64,
                           "normal_workspace_count": 2, "preserved_demo_count": 46, "ready_for_backup": True}, ""
            return 1, None, "일반 Workspace 스냅샷 불일치"

        rc, summary = self.run_orchestrated(self.make_args(apply=True), preflight_side_effect=failing_post)
        self.assertEqual(rc, 1)
        self.assertEqual(summary["code"], "POST_VERIFY_FAILED")
        self.assertFalse(summary["be_restarted"])
        self.assertFalse(self.be_running)
        self.assertEqual(self.unit_states["cloudflared.service"], "inactive")

    def test_healthcheck_transient_collision_on_dry_run_retries_and_succeeds(self):
        dr = sample_dry_run_output()
        calls = {"dry": 0}

        def flaky_guard(a, cp, receipt, *, apply_mode=False, as_of=None, approve_reset=None):
            if not apply_mode:
                calls["dry"] += 1
                if calls["dry"] == 1:
                    return 2, {"실행_가능": False, "차단_사유": [reset_auto.TRANSIENT_PEER_MESSAGE]}, ""
                return 0, dr, ""
            return 0, {"결과": "시연 도메인 데이터 reset 완료", "보존_행": 46, "삭제_행": 1351,
                       "counts": dr["counts"], "as_of": as_of, "anchor": dr["anchor"]}, ""

        rc, summary = self.run_orchestrated(self.make_args(apply=True), guard_side_effect=flaky_guard)
        self.assertEqual(rc, 0)
        self.assertEqual(calls["dry"], 2)
        self.assertEqual(summary["status"], "SUCCESS")

    def test_precheck_rejection_distinguished_and_restores_services(self):
        def blocked_guard(a, cp, receipt, *, apply_mode=False, **kw):
            return 2, {"실행_가능": False, "차단_사유": ["보존할 계정/Workspace/멤버십/기본 그룹이 변경·누락됐습니다: users"]}, ""

        rc, summary = self.run_orchestrated(self.make_args(apply=True), guard_side_effect=blocked_guard)
        self.assertEqual(rc, 2)
        self.assertEqual(summary["code"], "PRECHECK_REJECTED")
        self.assertTrue(summary["be_restarted"])
        self.assertTrue(summary["services_restored"])
        self.assertTrue(self.be_running)
        self.assertEqual(self.unit_states["cloudflared.service"], "active")

    def test_backend_health_failure_does_not_restore_cloudflared_or_timers(self):
        rc, summary = self.run_orchestrated(self.make_args(apply=True, be_health_timeout=1), be_healthy=False)
        self.assertEqual(rc, 1)
        self.assertEqual(summary["code"], "BACKEND_HEALTH_FAILED")
        self.assertEqual(self.unit_states["cloudflared.service"], "inactive")
        self.assertEqual(self.unit_states["calfit-deploy.timer"], "inactive")
        self.assertEqual(self.unit_states["calfit-backup.timer"], "inactive")
        self.assertTrue(self.marker.exists())

    def test_preexisting_halt_state_blocks_without_touching_services(self):
        self.marker.write_text(json.dumps({"phase": "APPLY_IN_PROGRESS"}), encoding="utf-8")
        with self.assertRaises(reset_auto.OrchestratorError) as ctx:
            self.run_orchestrated(self.make_args(apply=True))
        self.assertEqual(ctx.exception.code, "HALT_STATE_PREEXISTING")
        self.assertEqual(self.events, [])
        self.assertTrue(self.be_running)
        self.assertEqual(self.unit_states["cloudflared.service"], "active")


class RealDockerNonInteractiveTests(unittest.TestCase):
    """실제 Linux + Docker 비대화형 stdin 자격증명 전달 및 공용 flock/비밀 미노출 검증."""

    def test_real_docker_non_interactive_stdin_no_tty_no_env_secret_and_locks_held(self):
        if os.name == "nt" or not os.environ.get("CALFIT_RESET_TEST_IMAGE"):
            self.skipTest("CALFIT_RESET_TEST_IMAGE가 설정된 Linux+Docker 환경 전용")
        import fcntl
        image = os.environ["CALFIT_RESET_TEST_IMAGE"]
        label = os.environ.get("CALFIT_RESET_TEST_LABEL", "calfit.reset.postfix=auto-test")
        with tempfile.TemporaryDirectory(prefix="calfit-noninteractive-docker-") as tmp:
            base = Path(tmp)
            for name in ("source", "state", "backups", ".oracle-deploy"):
                (base / name).mkdir(mode=0o700)
            deploy_lock = base / ".oracle-deploy/lock"
            backup_lock = base / "backup.lock"
            deploy_lock.touch()
            backup_lock.touch()
            secret = "DockerStdinSecret-" + secrets.token_hex(12)
            pw_file = make_secret_file(base, secret, mode=0o400)
            args = argparse.Namespace(
                root=str(base), source_dir=str(base / "source"), state_dir=str(base / "state"),
                backup_dir=str(base / "backups"), backup_lock=str(backup_lock),
                backup_timer="virtual.timer", backup_service="virtual.service", backup_receipt="virtual.json",
                mysql_container="unused", helper_image=image, db_user="calfit_demo_operator",
                expected_server_uuid=TEST_UUID, expected_db_name="calfit",
                as_of=None, confirm_workspace=None, approve_reset=None,
                apply=False, recover=True, non_interactive=True,
                db_password_file=str(pw_file), db_password_credential=None,
            )
            real_checked = reset_operator.checked
            real_helper_command = reset_operator.helper_command

            def custom_command(a, source, state, backups, temporary, name, operation):
                # Validate real helper_command first (no -it, has -i, no secret in args/env)
                real_cmd = real_helper_command(a, source, state, backups, temporary, name, operation)
                self.assertIn("-i", real_cmd)
                self.assertNotIn("-it", real_cmd)
                self.assertIn("DEMO_DB_PASSWORD_STDIN=1", real_cmd)
                self.assertFalse(any(secret in tok for tok in real_cmd))
                program = (
                    "import os, pathlib, sys; "
                    "assert os.environ.get('DEMO_DB_PASSWORD_STDIN') == '1'; "
                    "assert 'DEMO_DB_PASSWORD' not in os.environ; "
                    "pw = sys.stdin.readline().rstrip('\\r\\n'); "
                    "assert pw == pathlib.Path('/case/expected.txt').read_text().strip(); "
                    "(pathlib.Path('/case') / 'verified').write_text('ok')"
                )
                return [
                    "docker", "create", "-i",
                    "--name", name,
                    "--label", "calfit.demo.reset.operation=" + operation,
                    "--label", label,
                    "--pull=never", "--network", "none", "--read-only",
                    "--mount", f"type=bind,source={base},target=/case",
                    "-e", "DEMO_DB_PASSWORD_STDIN=1",
                    "--entrypoint", "python", image, "-c", program,
                ]

            (base / "expected.txt").write_text(secret, encoding="utf-8")

            def spy_checked(cmd):
                out = real_checked(cmd)
                if cmd[:2] == ["docker", "create"]:
                    cname = cmd[cmd.index("--name") + 1]
                    raw_inspect = subprocess.check_output(["docker", "inspect", cname], text=True)
                    (base / "inspect.json").write_text(raw_inspect, encoding="utf-8")
                    # Locks must be held while container is created
                    for lk in (deploy_lock, backup_lock):
                        with lk.open("r") as st, self.assertRaises(BlockingIOError):
                            fcntl.flock(st, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return out

            proof = dict(backend={"id": "be-1", "started_at": "2026-12-01T00:00:00+00:00", "restart_count": 0},
                         started_at="2026-12-02T00:00:00+00:00")
            with patch.object(reset_operator, "maintenance_proof", return_value=proof), \
                    patch.object(reset_operator, "helper_command", side_effect=custom_command), \
                    patch.object(reset_operator, "checked", side_effect=spy_checked):
                rc = reset_operator.run(args)
            self.assertEqual(rc, 0)
            self.assertEqual((base / "verified").read_text(), "ok")
            raw_inspect = (base / "inspect.json").read_text(encoding="utf-8")
            # Secret must NOT appear anywhere in docker inspect JSON (Config.Env, Cmd, Mounts, etc.)
            self.assertNotIn(secret, raw_inspect)
            info = json.loads(raw_inspect)[0]
            self.assertFalse(info["Config"]["Tty"])
            self.assertTrue(info["Config"]["OpenStdin"])
            # Both locks must be released cleanly after helper exited & removed
            for lk in (deploy_lock, backup_lock):
                with lk.open("r") as st:
                    fcntl.flock(st, fcntl.LOCK_EX | fcntl.LOCK_NB)


class RealMySQLOperatorIntegrationTests(unittest.TestCase):
    """격리 MySQL 8.4.13에서 최소 권한 calfit_demo_operator 계정 + 비대화형 stdin + Policy Gate + 전후 보존 검증."""

    def test_least_privilege_operator_full_noninteractive_reset_and_preservation(self):
        db_port = int(os.environ.get("DEMO_DB_PORT", "0") or "0")
        if os.environ.get("DEMO_DB_NAME") != "calfit_demo_test" or db_port not in {3306, 33384}:
            self.skipTest("격리 MySQL 8.4.13(calfit_demo_test) 환경 전용")
        root_pw = os.environ.get("DEMO_TEST_ROOT_PASSWORD")
        if not root_pw:
            self.skipTest("DEMO_TEST_ROOT_PASSWORD 미설정")

        import demo
        import pymysql
        root_db = pymysql.connect(host="127.0.0.1", port=db_port, user="root", password=root_pw,
                                  database="calfit_demo_test", cursorclass=pymysql.cursors.DictCursor)
        self.addCleanup(lambda: root_db.close() if root_db.open else None)
        contract = demo.load_contract()
        target = demo.binding(root_db)
        if not query(root_db, "SHOW TABLES"):
            for ddl in contract["tables"].values():
                query(root_db, ddl)
            root_db.commit()

        # Backup existing DB rows so we leave the isolated DB clean
        original_rows = read_all(root_db, contract)
        root_db.rollback()

        op_user = "calfit_demo_operator"
        op_pw = secrets.token_urlsafe(32)
        query(root_db, "DROP USER IF EXISTS %s@'127.0.0.1'", (op_user,))
        query(root_db, "CREATE USER %s@'127.0.0.1' IDENTIFIED BY %s", (op_user, op_pw))
        query(root_db, "GRANT SELECT, INSERT, DELETE, TRIGGER, EVENT ON `calfit_demo_test`.* TO %s@'127.0.0.1'", (op_user,))
        query(root_db, "GRANT PROCESS ON *.* TO %s@'127.0.0.1'", (op_user,))
        root_db.commit()

        def cleanup_db():
            c = pymysql.connect(host="127.0.0.1", port=db_port, user="root", password=root_pw,
                                database="calfit_demo_test", cursorclass=pymysql.cursors.DictCursor)
            try:
                query(c, "DROP USER IF EXISTS %s@'127.0.0.1'", (op_user,))
                for tbl in contract["tables"]:
                    query(c, f"DELETE FROM `{tbl}`")
                for tbl, rows in original_rows.items():
                    for row in rows:
                        vals = {k: v for k, v in row.items() if k != "active_user_id"}
                        cols = ",".join(f"`{k}`" for k in vals)
                        query(c, f"INSERT INTO `{tbl}` ({cols}) VALUES ({','.join(['%s'] * len(vals))})", tuple(vals.values()))
                c.commit()
            finally:
                c.close()
        self.addCleanup(cleanup_db)

        # Seed normal workspace + global rows + demo dataset
        for tbl in contract["tables"]:
            query(root_db, f"DELETE FROM `{tbl}`")
        query(root_db, "INSERT INTO workspaces (created_at,updated_at,status,name,workspace_id) VALUES (NOW(),NOW(),'ACTIVE','일반 기업','normal-ws-1')")
        query(root_db, "INSERT INTO users (created_at,updated_at,status,email,name,password,role) VALUES (NOW(),NOW(),'ACTIVE','normal@example.invalid','일반 사용자','preserved-hash','MEMBER')")
        norm_uid = query(root_db, "SELECT LAST_INSERT_ID() AS id")[0]["id"]
        query(root_db, "INSERT INTO workspace_members (created_at,updated_at,status,tenant_id,member_type,user_id) VALUES (NOW(),NOW(),'ACTIVE','normal-ws-1','HR',%s)", (norm_uid,))
        query(root_db, "INSERT INTO costs (created_at,updated_at,status,amount,category,cost_month,cost_year,name) VALUES (NOW(),NOW(),'ACTIVE',5000,'OTHER',12,2026,'일반 비용')")
        query(root_db, "INSERT INTO shedlock (name,lock_until,locked_at,locked_by) VALUES ('auto-reset-test','2000-01-01','2000-01-01','test')")
        root_db.commit()

        with tempfile.TemporaryDirectory(prefix="mysql-op-test-") as tmp:
            state_dir = Path(tmp) / "state"
            state_dir.mkdir(mode=0o700)
            old_cutoff = (datetime.now(SEOUL) - timedelta(days=2)).isoformat()
            old_anchor = (datetime.now(SEOUL) - timedelta(days=2)).date().isoformat()
            os.environ["DEMO_HR_PASSWORD"] = secrets.token_urlsafe(24)
            os.environ["DEMO_INTERVIEWER_PASSWORD"] = secrets.token_urlsafe(24)
            apply_initial = demo.parser().parse_args([
                "apply", "--dataset", reset.DATASET, "--anchor", old_anchor, "--as-of", old_cutoff,
                "--state-dir", str(state_dir), "--expected-workspaces", "1",
                "--expected-server-uuid", target["server_uuid"], "--expected-db-name", target["database_name"],
            ])
            demo.execute(root_db, apply_initial)
            # Simulate evaluator edits & additions in demo workspace
            query(root_db, "UPDATE recruitments SET recruitment_status='CLOSED' WHERE tenant_id=%s", (reset.TENANT,))
            query(root_db, "INSERT INTO announcement_boards(tenant_id,title,content,is_pinned,status) VALUES(%s,'평가자 추가 공지','내용',0,'ACTIVE')", (reset.TENANT,))
            query(root_db, "INSERT INTO user_groups(created_at,updated_at,status,tenant_id,name,color) VALUES(NOW(),NOW(),'ACTIVE',%s,'평가자 추가 그룹','#000000')", (reset.TENANT,))
            root_db.commit()
            # Close root connection so PROCESSLIST sees 0 other clients!
            root_db.close()

            # Prepare maintenance proof & backup receipt
            proof_path = Path(tmp) / "maintenance.json"
            proof = {
                "version": 2, "dataset": reset.DATASET, "tenant": reset.TENANT, "binding": target,
                "started_at": (datetime.now(timezone.utc) - timedelta(seconds=30)).isoformat(),
                "checked_at": datetime.now(timezone.utc).isoformat(),
                "backend": {"id": "be-stopped", "restart_count": 0,
                            "started_at": (datetime.now(timezone.utc) - timedelta(hours=1)).isoformat()},
                "backend_stopped": True, "schedulers_stopped": True, "sse_closed": True,
                "deployment_lock": True, "backup_lock": True,
            }
            proof_path.write_text(json.dumps(proof), encoding="utf-8")
            artifact = Path(tmp) / "calfit_test.sql.gz.age"
            artifact.write_bytes(b"age-encryption.org/v1\nvirtual\n")
            log_file = Path(tmp) / "backup.log"
            log_file.write_text("CALFIT_BACKUP_SUCCESS\n", encoding="utf-8")
            receipt_path = Path(tmp) / "receipt.json"
            receipt_path.write_text(json.dumps({
                "version": 1, "binding": target, "status": "SUCCESS", "dump_exit_code": 0, "age_exit_code": 0,
                "created_at": datetime.now(timezone.utc).isoformat(), "artifact": str(artifact),
                "sha256": reset.sha256_file(artifact), "log_file": str(log_file),
                "log_sha256": reset.sha256_file(log_file),
            }), encoding="utf-8")

            base_env = {
                "PATH": os.environ.get("PATH", ""),
                "DEMO_DB_HOST": "127.0.0.1", "DEMO_DB_PORT": str(db_port),
                "DEMO_DB_USER": op_user, "DEMO_DB_NAME": "calfit_demo_test",
                "DEMO_DB_PASSWORD_STDIN": "1", "PYTHONUTF8": "1",
            }
            # 1) Pre-check as calfit_demo_operator via stdin
            pre_res = subprocess.run(
                [sys.executable, str(HERE / "reset_preflight.py"), "pre-check",
                 "--state-dir", str(state_dir),
                 "--expected-server-uuid", target["server_uuid"],
                 "--expected-db-name", "calfit_demo_test"],
                input=op_pw + "\n", text=True, capture_output=True, env=base_env, timeout=60,
            )
            self.assertEqual(pre_res.returncode, 0, pre_res.stdout + "\n" + pre_res.stderr)
            pre_json = json.loads(pre_res.stdout)
            self.assertTrue(pre_json["ready_for_backup"])
            self.assertEqual(pre_json["normal_workspace_count"], 1)
            self.assertEqual(pre_json["preserved_demo_count"], 46)

            # 2) Dry-run as calfit_demo_operator via stdin
            dr_res = subprocess.run(
                [sys.executable, str(HERE / "demo.py"), "reset",
                 "--state-dir", str(state_dir),
                 "--expected-server-uuid", target["server_uuid"],
                 "--expected-db-name", "calfit_demo_test",
                 "--maintenance-file", str(proof_path),
                 "--backup-receipt", str(receipt_path),
                 "--dry-run"],
                input=op_pw + "\n", text=True, capture_output=True, env=base_env, timeout=60,
            )
            self.assertEqual(dr_res.returncode, 0, dr_res.stderr)
            dr_json = json.loads(dr_res.stdout)
            self.assertTrue(dr_json["실행_가능"])
            self.assertEqual(sum(dr_json["삭제_예정"].values()), 1353)  # 1351 + 1 announcement + 1 user_group

            # 3) Policy gate validation
            approved = reset_auto.validate_dry_run_policy(
                argparse.Namespace(expected_server_uuid=target["server_uuid"], expected_db_name="calfit_demo_test",
                                   max_delete_rows=5000),
                dr_json, dataset, reset, {},
            )
            self.assertEqual(approved["preserved_demo_rows"], 46)
            self.assertEqual(approved["recreate_total"], 1351)

            # 4) Apply as calfit_demo_operator via stdin (NO UPDATE/ALL/root!)
            ap_res = subprocess.run(
                [sys.executable, str(HERE / "demo.py"), "reset",
                 "--state-dir", str(state_dir),
                 "--expected-server-uuid", target["server_uuid"],
                 "--expected-db-name", "calfit_demo_test",
                 "--maintenance-file", str(proof_path),
                 "--backup-receipt", str(receipt_path),
                 "--as-of", approved["as_of"],
                 "--confirm-workspace", reset.TENANT,
                 "--approve-reset", approved["approve_reset"],
                 "--apply"],
                input=op_pw + "\n", text=True, capture_output=True, env=base_env, timeout=120,
            )
            self.assertEqual(ap_res.returncode, 0, ap_res.stderr)
            ap_json = json.loads(ap_res.stdout)
            self.assertEqual(ap_json["보존_행"], 46)
            self.assertEqual(ap_json["삭제_행"], 1353)
            self.assertEqual(sum(ap_json["counts"].values()), 1397)

            # 5) Post-verify as calfit_demo_operator via stdin: verifies 1,397 + normal_digest + 46 preserved demo rows!
            post_res = subprocess.run(
                [sys.executable, str(HERE / "reset_preflight.py"), "post-verify",
                 "--state-dir", str(state_dir),
                 "--expected-server-uuid", target["server_uuid"],
                 "--expected-db-name", "calfit_demo_test",
                 "--expected-normal-digest", pre_json["normal_digest"],
                 "--expected-preserved-demo-digest", pre_json["preserved_demo_digest"]],
                input=op_pw + "\n", text=True, capture_output=True, env=base_env, timeout=60,
            )
            self.assertEqual(post_res.returncode, 0, post_res.stderr)
            post_json = json.loads(post_res.stdout)
            self.assertEqual(post_json["총_행수"], 1397)
            self.assertEqual(post_json["normal_digest"], pre_json["normal_digest"])
            self.assertEqual(post_json["preserved_demo_digest"], pre_json["preserved_demo_digest"])
            # Password never leaked in any output
            for out in (pre_res.stdout, pre_res.stderr, dr_res.stdout, dr_res.stderr,
                        ap_res.stdout, ap_res.stderr, post_res.stdout, post_res.stderr):
                self.assertNotIn(op_pw, out)


if __name__ == "__main__":
    unittest.main(verbosity=2)
