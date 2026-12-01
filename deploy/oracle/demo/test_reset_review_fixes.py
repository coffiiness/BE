"""독립 감리 R-01/R-03 회귀. 기존 27개와 별도 집계하는 격리 MySQL 검사."""
import argparse
import copy
from datetime import datetime, timedelta, timezone
import json
import os
import secrets
import unittest
from unittest.mock import patch

import demo
import reset
import reset_operator
from safety import SafetyError, query
from test_reset import ResetIntegration


# demo.connect는 일회성 비밀번호 환경변수를 소비한다. 독립 클래스의 가상 root 연결용으로만 보관한다.
TEST_DB_PASSWORD = os.environ.get("DEMO_DB_PASSWORD")


class Clock(datetime):
    value = datetime.now(timezone.utc)

    @classmethod
    def now(cls, tz=None):
        return cls.value.astimezone(tz) if tz else cls.value.replace(tzinfo=None)


class RecoveryPolicy(unittest.TestCase):
    def proof(self, minutes, recover=True, running=False):
        now = datetime.now(timezone.utc)
        args = argparse.Namespace(backup_timer="virtual.timer", backup_service="virtual.service",
                                  mysql_container="virtual-mysql", expected_server_uuid="virtual",
                                  expected_db_name="virtual", recover=recover)
        labels = lambda s: {"com.docker.compose.project": "calfit-oracle", "com.docker.compose.service": s}
        backend = dict(Id="virtual-be", RestartCount=0, Config=dict(Labels=labels("core-api")),
                       State=dict(Status="exited", Running=running, Restarting=False,
                                  StartedAt=(now - timedelta(days=2)).isoformat(),
                                  FinishedAt=(now - timedelta(minutes=minutes)).isoformat()))
        mysql = dict(Config=dict(Labels=labels("mysql")), State=dict(Running=True))
        Clock.value = now
        with patch.object(reset_operator, "datetime", Clock), patch.object(reset_operator, "stopped_unit"), \
                patch.object(reset_operator, "checked", return_value="virtual-be"), \
                patch.object(reset_operator, "inspect_one", side_effect=[backend, mysql]):
            return reset_operator.maintenance_proof(args)

    def test_fresh_and_delayed_recovery_proofs(self):
        for minutes in (1, 30, 31, 120, 1440):
            with self.subTest(minutes=minutes):
                proof = self.proof(minutes)
                self.assertEqual(proof["version"], 2)
                self.assertEqual(proof["checked_at"], Clock.value.isoformat())
                self.assertEqual(reset.timestamp(proof["started_at"]), Clock.value - timedelta(minutes=minutes))

    def test_new_reset_keeps_stop_age_boundary(self):
        self.proof(30, recover=False)
        for minutes in (31, 120, 1440):
            with self.subTest(minutes=minutes), self.assertRaises(RuntimeError):
                self.proof(minutes, recover=False)

    def test_future_stop_and_running_backend_are_rejected(self):
        with self.assertRaises(RuntimeError):
            self.proof(-1)
        with self.assertRaises(RuntimeError):
            self.proof(120, running=True)

    def test_backend_restart_after_initial_check_prevents_helper_creation(self):
        from pathlib import Path
        import tempfile
        before = self.proof(120)
        after = copy.deepcopy(before)
        after["backend"]["restart_count"] += 1
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(reset_operator, "maintenance_proof", return_value=after), \
                patch.object(reset_operator, "container_state", return_value=None), \
                patch.object(reset_operator, "helper_command") as create:
            self.assertEqual(reset_operator.supervise(None, Path(tmp), Path(tmp), Path(tmp), before, "a" * 32), 1)
            create.assert_not_called()


class RecoveryMySQL(unittest.TestCase):
    # fixture만 재사용한다. 기존 테스트 메서드는 상속/재집계하지 않는다.
    setUpClass = classmethod(ResetIntegration.setUpClass.__func__)
    tearDownClass = classmethod(ResetIntegration.tearDownClass.__func__)
    restore_baseline = classmethod(ResetIntegration.restore_baseline.__func__)
    setUp = ResetIntegration.setUp
    tearDown = ResetIntegration.tearDown
    args = ResetIntegration.args
    reset_args = ResetIntegration.reset_args
    preview = ResetIntegration.preview
    apply_args = ResetIntegration.apply_args
    snap = ResetIntegration.snap
    recover = ResetIntegration.recover

    def write_proof(self, value):
        self.proof.write_text(json.dumps(value), encoding="utf-8")

    def fail_reset(self, ready):
        args = self.apply_args()
        if ready:
            original = demo.write_state
            def fail_manifest(path, value):
                if path == self.path:
                    raise OSError("virtual post-commit manifest failure")
                original(path, value)
            with patch.object(demo, "write_state", side_effect=fail_manifest), self.assertRaises(OSError):
                demo.execute(self.db, args)
        else:
            with patch.object(reset, "delete_rows", side_effect=SafetyError("virtual delete failure")), \
                    self.assertRaises(SafetyError):
                demo.execute(self.db, args)
        return json.loads(reset.journal_path(self.path).read_text(encoding="utf-8"))

    def check_delayed_journal(self, ready):
        journal = self.fail_reset(ready)
        self.assertEqual(journal["phase"], "READY" if ready else "STARTED")
        before = self.snap()
        stopped = reset.timestamp(self.proof_value["started_at"])
        for minutes in (1, 30, 31, 120, 1440):
            with self.subTest(minutes=minutes):
                Clock.value = stopped + timedelta(minutes=minutes)
                self.write_proof(dict(self.proof_value, checked_at=Clock.value.isoformat()))
                with patch.object(reset, "datetime", Clock):
                    result = self.recover()
                self.assertEqual(result["DB_판정"], "COMPLETED" if ready else "ROLLED_BACK")
                self.assertEqual(self.snap(), before)

    def test_started_journal_recovers_after_1_30_31_120_1440_minutes(self):
        self.check_delayed_journal(False)

    def test_ready_committed_journal_recovers_after_1_30_31_120_1440_minutes(self):
        self.check_delayed_journal(True)

    def test_stale_future_or_running_evidence_is_rejected_without_writes(self):
        self.fail_reset(False)
        before, state = self.snap(), self.path.read_bytes()
        now = datetime.now(timezone.utc)
        variants = [dict(checked_at=(now - timedelta(minutes=31)).isoformat()),
                    dict(checked_at=(now + timedelta(minutes=1)).isoformat()),
                    dict(started_at=(now + timedelta(minutes=1)).isoformat()), dict(backend_stopped=False)]
        for change in variants:
            with self.subTest(change=change):
                self.write_proof(dict(self.proof_value, **change))
                with self.assertRaises(SafetyError):
                    self.recover()
                self.assertEqual(self.snap(), before)
                self.assertEqual(self.path.read_bytes(), state)

    def test_backend_restart_even_without_data_changes_is_rejected(self):
        self.fail_reset(False)
        before = self.snap()
        for change in (dict(id="replacement-be"), dict(restart_count=1),
                       dict(started_at=self.proof_value["started_at"])):
            with self.subTest(change=change):
                backend = dict(self.proof_value["backend"], **change)
                self.write_proof(dict(self.proof_value, backend=backend))
                with self.assertRaisesRegex(SafetyError, "실행 이력"):
                    self.recover()
                self.assertEqual(self.snap(), before)

    def test_global_data_change_blocks_recovery(self):
        self.fail_reset(False)
        query(self.db, "UPDATE costs SET amount=amount+1")
        self.db.commit()
        before = self.snap()
        with self.assertRaisesRegex(SafetyError, "전후"):
            self.recover()
        self.assertEqual(self.snap(), before)

    def test_old_stop_cannot_start_new_reset_even_with_recent_check_and_backup(self):
        self.proof_value["started_at"] = (datetime.now(timezone.utc) - timedelta(hours=2)).isoformat()
        self.proof_value["backend"]["started_at"] = (datetime.now(timezone.utc) - timedelta(hours=3)).isoformat()
        self.write_proof(self.proof_value)
        before = self.snap()
        result = self.preview()
        self.assertFalse(result["실행_가능"])
        self.assertIsNone(result["승인_지문"])
        with self.assertRaises(SafetyError):
            demo.execute(self.db, self.reset_args("--apply", "--confirm-workspace", reset.TENANT))
        self.assertEqual(self.snap(), before)

    def test_new_reset_exact_30_minute_boundary_then_rejects(self):
        Clock.value = datetime.now(timezone.utc)
        value = dict(self.proof_value, started_at=(Clock.value - timedelta(minutes=30)).isoformat(),
                     checked_at=Clock.value.isoformat())
        self.write_proof(value)
        with patch.object(reset, "datetime", Clock):
            self.assertEqual(reset.maintenance(self.db, self.reset_args(), self.target), value)
            Clock.value += timedelta(microseconds=1)
            with self.assertRaisesRegex(SafetyError, "BE 종료 후 30분"):
                reset.maintenance(self.db, self.reset_args(), self.target)

    def test_legacy_journal_without_lifecycle_still_requires_original_file_time(self):
        journal = self.fail_reset(False)
        journal.pop("backend")
        journal.pop("backend_stopped_at")
        demo.write_state(reset.journal_path(self.path), journal)
        self.assertEqual(self.recover()["DB_판정"], "ROLLED_BACK")
        recent = dict(self.proof_value, started_at=datetime.now(timezone.utc).isoformat(),
                      checked_at=datetime.now(timezone.utc).isoformat())
        self.write_proof(recent)
        with self.assertRaisesRegex(SafetyError, "저널 저장 이후"):
            self.recover()


class PrivilegeMySQL(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.environ.get("DEMO_DB_NAME") != "calfit_demo_test" or os.environ.get("DEMO_DB_PORT") != "33384":
            raise RuntimeError("전용 격리 DB만 허용합니다.")
        if not TEST_DB_PASSWORD:
            raise RuntimeError("격리 실행 launcher의 가상 DB 비밀번호가 필요합니다.")
        cls.db = demo.pymysql.connect(host="127.0.0.1", port=33384, user=os.environ["DEMO_DB_USER"],
                                     password=TEST_DB_PASSWORD, database="calfit_demo_test",
                                     cursorclass=demo.pymysql.cursors.DictCursor)
        cls.password = secrets.token_urlsafe(32)
        cls.users = ["review_direct", "review_all", "review_db", "ALL PRIVILEGES ON *.*", "PROCESS ON *.* odd`name"]
        for user in cls.users:
            query(cls.db, "CREATE USER %s@'%%' IDENTIFIED BY %s", (user, cls.password))
            query(cls.db, "GRANT ALL PRIVILEGES ON calfit_demo_test.* TO %s@'%%'", (user,))
        query(cls.db, "GRANT PROCESS ON *.* TO %s@'%%'", ("review_direct",))
        query(cls.db, "GRANT ALL PRIVILEGES ON *.* TO %s@'%%'", ("review_all",))
        query(cls.db, "CREATE ROLE 'review_process_role'")
        query(cls.db, "GRANT PROCESS ON *.* TO 'review_process_role'")
        query(cls.db, "GRANT 'review_process_role' TO %s@'%%'", ("review_db",))
        cls.db.commit()

    @classmethod
    def tearDownClass(cls):
        for user in cls.users:
            query(cls.db, "DROP USER %s@'%%'", (user,))
        query(cls.db, "DROP ROLE 'review_process_role'")
        cls.db.close()

    def connect(self, user):
        db = demo.pymysql.connect(host="127.0.0.1", port=33384, user=user, password=self.password,
                                  database="calfit_demo_test", cursorclass=demo.pymysql.cursors.DictCursor)
        self.addCleanup(lambda: db.close() if db.open else None)
        return db

    def test_direct_global_process_and_all_privileges_are_allowed(self):
        for user in self.users[:2]:
            with self.subTest(user=user):
                reset.require_process_privilege(self.connect(user))

    def test_db_scope_and_special_account_names_are_rejected_equally(self):
        for user in self.users[2:]:
            with self.subTest(user=user), self.assertRaises(SafetyError):
                reset.require_process_privilege(self.connect(user))

    def test_active_role_is_explicitly_rejected(self):
        db = self.connect("review_db")
        query(db, "SET ROLE ALL")
        self.assertNotEqual(query(db, "SELECT CURRENT_ROLE() AS active_role")[0]["active_role"], "NONE")
        with self.assertRaisesRegex(SafetyError, "활성 MySQL 역할"):
            reset.require_process_privilege(db)

    def test_global_process_sees_other_connection_and_maintenance_rejects(self):
        from pathlib import Path
        import tempfile
        db = self.connect("review_direct")
        root_id = query(self.db, "SELECT CONNECTION_ID() AS id")[0]["id"]
        self.assertIn(root_id, [r["ID"] for r in query(db, "SELECT ID FROM information_schema.PROCESSLIST")])
        now = datetime.now(timezone.utc)
        proof = dict(version=2, dataset=reset.DATASET, tenant=reset.TENANT, binding=demo.binding(db),
                     started_at=(now - timedelta(minutes=1)).isoformat(), checked_at=now.isoformat(),
                     backend=dict(id="virtual", restart_count=0, started_at=(now-timedelta(hours=1)).isoformat()),
                     backend_stopped=True, schedulers_stopped=True, sse_closed=True, deployment_lock=True, backup_lock=True)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"proof.json"
            path.write_text(json.dumps(proof), encoding="utf-8")
            with self.assertRaisesRegex(SafetyError, "다른 DB 클라이언트"):
                reset.maintenance(db, argparse.Namespace(maintenance_file=str(path), recover=True), proof["binding"])

    def test_privilege_query_failure_aborts(self):
        db = self.connect("review_direct")
        def fail_grants(connection, sql, *args, **kwargs):
            if sql == "SHOW GRANTS":
                raise demo.pymysql.OperationalError(1142, "virtual privilege metadata failure")
            return query(connection, sql, *args, **kwargs)
        with patch.object(reset, "query", side_effect=fail_grants), self.assertRaises(demo.pymysql.OperationalError):
            reset.require_process_privilege(db)
        db.close()
        with self.assertRaises(demo.pymysql.MySQLError):
            reset.require_process_privilege(db)


if __name__ == "__main__":
    unittest.main(verbosity=2)
