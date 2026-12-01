"""격리 MySQL 8.4.13 reset 회귀. 운영 DB/외부 연결은 기존 audit hook이 거절한다."""
import copy
import argparse
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import demo
import dataset
import reset
import reset_operator
from safety import SafetyError, digest, query, read_all
from test_integration import MySQLIntegration


class ResetIntegration(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        MySQLIntegration.setUpClass.__func__(cls)
        cls.original_baseline = copy.deepcopy(cls.baseline)
        query(cls.db, "INSERT INTO shedlock(name,lock_until,locked_at,locked_by) VALUES ('reset-preserve-test','2000-01-01','2000-01-01','virtual-test')")
        cls.db.commit()
        cls.baseline = read_all(cls.db, cls.contract)
        cls.db.rollback()
        cls.dataset = reset.DATASET
        plan = dataset.build(cls.dataset, cls.anchor)
        cls.hashes = demo.prepare_password_hashes(plan, {"hr": cls.hr, "interviewer": cls.interviewer})
        # 일반 테넌트에도 JSON/지원서/공고/단계/이력/회의실 등 실제 연결 데이터를 둔다.
        normal = dataset.build("normal-preservation-fixture", cls.anchor)
        selected = {"template0", "job0", "applicant0", "application0", "room0", "roomhistory0"}
        normal["nodes"] = [n for n in normal["nodes"] if n["key"] in selected or
                           n["key"].startswith(("group", "stage0_", "apphistory0_"))]
        for node in normal["nodes"]:
            node["values"]["tenant_id"] = "existing-test-0"
        demo.insert_plan(cls.db, normal, cls.hashes,
                         existing_ids={f"user{i}": cls.baseline["users"][0]["id"] for i in range(20)})
        cls.db.commit()
        cls.baseline = read_all(cls.db, cls.contract)
        cls.db.rollback()

    @classmethod
    def restore_baseline(cls, rows):
        # 새 테스트 전용 DB fixture. 실제 reset은 이 전체 테이블 DELETE/명시 ID 삽입을 사용하지 않는다.
        for table in cls.contract["tables"]:
            query(cls.db, f"DELETE FROM `{table}`")
        for table, items in rows.items():
            for row in items:
                values = {k: v for k, v in row.items() if k != "active_user_id"}
                columns = ",".join(f"`{k}`" for k in values)
                query(cls.db, f"INSERT INTO `{table}` ({columns}) VALUES ({','.join(['%s'] * len(values))})", tuple(values.values()))
        cls.db.commit()

    @classmethod
    def tearDownClass(cls):
        cls.restore_baseline(cls.original_baseline)
        cls.db.close()

    def setUp(self):
        self.restore_baseline(self.baseline)
        self.temporary = tempfile.TemporaryDirectory(prefix="reset-test-")
        self.addCleanup(self.temporary.cleanup)
        self.state = self.temporary.name
        self.path = Path(self.state) / (reset.DATASET + ".json")
        self.cutoff = dataset.freeze_as_of()
        old = dataset.parse_as_of(self.cutoff) - timedelta(days=2)
        args = self.args("apply", "--anchor", old.date().isoformat(), "--as-of", old.isoformat())
        os.environ["DEMO_HR_PASSWORD"] = self.hr
        os.environ["DEMO_INTERVIEWER_PASSWORD"] = self.interviewer
        # 이미 실제 bcrypt로 만든 가상 fixture 해시 재사용. reset 코드의 해시 생성은 mock하지 않는다.
        with patch.object(demo, "prepare_password_hashes", return_value=dict(self.hashes)):
            demo.execute(self.db, args)
        self.before = read_all(self.db, self.contract)
        self.db.rollback()
        self.old_manifest = json.loads(self.path.read_text(encoding="utf-8"))
        self.proof = Path(self.state) / "maintenance.json"
        self.receipt = Path(self.state) / "backup.json"
        self.proof_value = dict(version=2, dataset=reset.DATASET, tenant=reset.TENANT, binding=self.target,
                                started_at=(datetime.now(timezone.utc) - timedelta(minutes=2)).isoformat(),
                                checked_at=datetime.now(timezone.utc).isoformat(),
                                backend=dict(id="virtual-stopped-backend", restart_count=0,
                                             started_at=(datetime.now(timezone.utc) - timedelta(hours=1)).isoformat()),
                                backend_stopped=True, schedulers_stopped=True, sse_closed=True,
                                deployment_lock=True, backup_lock=True)
        self.proof.write_text(json.dumps(self.proof_value), encoding="utf-8")
        # 제어 흐름/무결성 검사용 가상 백업. 실제 운영 암호화·복원 성공을 주장하지 않는다.
        artifact = Path(self.state) / "virtual.sql.age"
        artifact.write_bytes(b"age-encryption.org/v1\nvirtual isolated fixture\n")
        log = Path(self.state) / "backup.log"
        log.write_text("CALFIT_BACKUP_SUCCESS virtual isolated fixture", encoding="utf-8")
        self.receipt_value = dict(version=1, status="SUCCESS", binding=self.target, dump_exit_code=0,
                                  age_exit_code=0, created_at=datetime.now(timezone.utc).isoformat(), artifact=str(artifact),
                                  sha256=reset.sha256_file(artifact), log_file=str(log), log_sha256=reset.sha256_file(log))
        self.receipt.write_text(json.dumps(self.receipt_value), encoding="utf-8")

    def tearDown(self):
        self.db.rollback()

    def args(self, command="reset", *extra):
        return demo.parser().parse_args([command, "--dataset", reset.DATASET, "--state-dir", self.state,
                                        "--expected-server-uuid", self.target["server_uuid"],
                                        "--expected-db-name", self.target["database_name"], *extra])

    def reset_args(self, *extra):
        return self.args("reset", "--as-of", self.cutoff, "--maintenance-file", str(self.proof),
                         "--backup-receipt", str(self.receipt), *extra)

    def preview(self):
        return demo.execute(self.db, self.reset_args())

    def apply_args(self):
        preview = self.preview()
        self.assertTrue(preview["실행_가능"], preview.get("차단_사유"))
        return self.reset_args("--apply", "--confirm-workspace", reset.TENANT,
                               "--approve-reset", preview["승인_지문"])

    def snap(self):
        rows = read_all(self.db, self.contract)
        self.db.rollback()
        return reset.snapshot(rows)

    def recover(self, apply=True):
        extra = ["--recover"] + (["--apply", "--confirm-workspace", reset.TENANT] if apply else [])
        return demo.execute(self.db, self.reset_args(*extra))

    def assert_blocked(self, change):
        before, state = self.snap(), self.path.read_bytes()
        args = self.apply_args()
        change(args)
        with self.assertRaises(SafetyError):
            demo.execute(self.db, args)
        self.assertEqual(self.snap(), before)
        self.assertEqual(self.path.read_bytes(), state)

    def test_default_dry_run_changes_neither_rows_nor_files(self):
        before, files = self.snap(), {f.name: f.read_bytes() for f in Path(self.state).iterdir()}
        result = self.preview()
        self.assertEqual(sum(result["counts"].values()), 1397)
        self.assertEqual(sum(result["재생성_예정"].values()), 1351)
        self.assertEqual(sum(result["삭제_예정"].values()), 1351)
        self.assertFalse(result["다른_Workspace_참조"])
        self.assertEqual(self.snap(), before)
        self.assertEqual(files, {f.name: f.read_bytes() for f in Path(self.state).iterdir()})
        self.assertFalse(self.reset_args().reset_apply)

    def test_reset_restores_changed_added_deleted_domain_data_and_accounts(self):
        query(self.db, "UPDATE recruitments SET recruitment_status='CLOSED' WHERE tenant_id=%s", (reset.TENANT,))
        query(self.db, "UPDATE applicants SET name='평가자 변경' WHERE tenant_id=%s", (reset.TENANT,))
        query(self.db, "INSERT INTO announcement_boards(tenant_id,title,content,is_pinned,status) VALUES(%s,'평가자 추가','가상',0,'DELETED')", (reset.TENANT,))
        # 실제 면접/예약 구조를 복사한 추가 행; 새 PK 및 논리 참조를 사용한다.
        interview = query(self.db, "SELECT * FROM interview_schedules WHERE tenant_id=%s LIMIT 1", (reset.TENANT,))[0]
        def clone(table, row):
            values = {k: v for k, v in row.items() if k != "id"}
            query(self.db, f"INSERT INTO `{table}` ({','.join('`'+k+'`' for k in values)}) VALUES ({','.join(['%s'] * len(values))})", tuple(values.values()))
            return query(self.db, "SELECT LAST_INSERT_ID() AS id")[0]["id"]
        new_interview = clone("interview_schedules", interview)
        reservation = query(self.db, "SELECT * FROM meeting_room_reservations WHERE interview_schedule_id=%s", (interview["id"],))[0]
        clone("meeting_room_reservations", dict(reservation, interview_schedule_id=new_interview))
        self.db.commit()
        result = demo.execute(self.db, self.apply_args())
        self.assertEqual(result["보존_행"], 46)
        self.assertEqual(result["anchor"], dataset.parse_as_of(self.cutoff).date().isoformat())
        self.assertNotEqual(result["anchor"], self.old_manifest["anchor"])
        after = read_all(self.db, self.contract)
        self.db.rollback()
        for table in ("workspaces", "users", "workspace_members", "user_groups", "costs", "shedlock"):
            self.assertEqual(reset.snapshot({table: self.before[table]}), reset.snapshot({table: after[table]}), table)
        old_ids = {r["id"] for r in self.before["recruitments"] if r.get("tenant_id") == reset.TENANT}
        new_ids = {r["id"] for r in after["recruitments"] if r.get("tenant_id") == reset.TENANT}
        self.assertTrue(old_ids.isdisjoint(new_ids))
        demo_users = {u["id"] for u in self.before["users"] if u["email"].endswith('.16f608eec91d@example.invalid')}
        def normal_rows(all_rows):
            return {t: [r for r in rows if r.get("tenant_id") != reset.TENANT and r.get("workspace_id") != reset.TENANT
                        and not (t == "users" and r["id"] in demo_users)] for t, rows in all_rows.items()}
        normal_before, normal_after = normal_rows(self.before), normal_rows(after)
        self.assertEqual(reset.snapshot(normal_before), reset.snapshot(normal_after))
        self.assertEqual(demo.execute(self.db, self.args("verify"))["counts"], result["counts"])
        evidence = os.environ.get("DEMO_RESET_PRESERVATION_EVIDENCE")
        if evidence:
            proof = dict(normal_before=reset.snapshot(normal_before), normal_after=reset.snapshot(normal_after),
                         normal_counts={t: len(r) for t, r in normal_before.items()},
                         table_before={t: reset.snapshot({t: r}) for t, r in normal_before.items()},
                         table_after={t: reset.snapshot({t: r}) for t, r in normal_after.items()},
                         accounts_and_memberships_exactly_preserved=True, preserved_demo_rows=46,
                         old_and_new_domain_ids_disjoint=True, dataset_counts=result["counts"],
                         old_anchor=self.old_manifest["anchor"], new_anchor=result["anchor"])
            with Path(evidence).open("x", encoding="utf-8") as stream:
                json.dump(proof, stream, ensure_ascii=False, indent=2)

    def test_wrong_dataset_uuid_database_and_confirmation_rejected(self):
        for field, value in (("dataset", "another-demo"), ("expected_server_uuid", "00000000-0000-0000-0000-000000000000"),
                             ("expected_db_name", "wrong"), ("confirm_workspace", "another")):
            with self.subTest(field=field):
                self.assert_blocked(lambda args: setattr(args, field, value))

    def test_no_maintenance_or_stopped_writer_evidence_rejected(self):
        args = self.reset_args()
        args.maintenance_file = None
        result = demo.execute(self.db, args)
        self.assertFalse(result["실행_가능"])
        self.assertFalse(reset.journal_path(self.path).exists())
        for key in ("backend_stopped", "schedulers_stopped", "sse_closed", "deployment_lock", "backup_lock"):
            with self.subTest(key=key):
                self.proof.write_text(json.dumps(dict(self.proof_value, **{key: False})), encoding="utf-8")
                self.assertFalse(self.preview()["실행_가능"])
        self.proof.write_text(json.dumps(self.proof_value), encoding="utf-8")

    def test_backup_integrity_success_age_and_binding_checked(self):
        for changes in ({"sha256": "0" * 64}, {"log_sha256": "0" * 64}, {"status": "FAILED"},
                        {"age_exit_code": 1}, {"binding": dict(self.target, database_name="wrong")},
                        {"created_at": (datetime.now(timezone.utc) - timedelta(days=1)).isoformat()}):
            with self.subTest(changes=changes):
                self.receipt.write_text(json.dumps(dict(self.receipt_value, **changes)), encoding="utf-8")
                self.assertFalse(self.preview()["실행_가능"])

    def test_peer_connection_and_live_scheduler_rejected(self):
        peer = demo.pymysql.connect(host="127.0.0.1", port=33384, user="root", password=self.db.password, database="calfit_demo_test")
        try:
            self.assertFalse(self.preview()["실행_가능"])
        finally:
            peer.close()
        query(self.db, "UPDATE shedlock SET lock_until=DATE_ADD(NOW(),INTERVAL 1 HOUR)")
        self.db.commit()
        self.assertFalse(self.preview()["실행_가능"])

    def test_shared_or_outward_references_and_moved_rows_rejected(self):
        user = next(r["id"] for r in self.before["users"] if r["email"].startswith("hr."))
        query(self.db, "INSERT INTO notifications(tenant_id,status,recipient_user_id,title,content,is_read,target_type,notification_type) VALUES('existing-test-0','ACTIVE',%s,'역참조','가상',0,'ANNOUNCEMENT','ANNOUNCEMENT_CREATED')", (user,))
        self.db.commit()
        self.assertFalse(self.preview()["실행_가능"])
        query(self.db, "DELETE FROM notifications WHERE tenant_id='existing-test-0'")
        outsider = self.baseline["users"][0]["id"]
        query(self.db, "UPDATE schedule SET user_id=%s WHERE tenant_id=%s LIMIT 1", (outsider, reset.TENANT))
        self.db.commit()
        self.assertFalse(self.preview()["실행_가능"])

    def test_changed_identity_and_corrupt_manifest_rejected(self):
        query(self.db, "UPDATE users SET name='변경 계정' WHERE email LIKE 'hr.16f608eec91d%%'")
        self.db.commit()
        self.assertFalse(self.preview()["실행_가능"])
        self.path.write_text('{invalid', encoding="utf-8")
        with self.assertRaises(SafetyError):
            self.preview()

    def test_financial_records_refuse_without_touching_data(self):
        query(self.db, "INSERT INTO billing_keys(status,active,billing_key,customer_key,workspace_id) VALUES('ACTIVE',0,'virtual-unused-key','virtual-unused-customer',%s)", (reset.TENANT,))
        self.db.commit()
        before, state = self.snap(), self.path.read_bytes()
        self.assertFalse(self.preview()["실행_가능"])
        self.assertEqual(self.snap(), before)
        self.assertEqual(self.path.read_bytes(), state)

    def test_moved_rows_and_other_workspace_membership_refused(self):
        record_id = int(next(iter(self.old_manifest["records"]["applicants"])))
        query(self.db, "UPDATE applicants SET tenant_id='existing-test-0' WHERE id=%s", (record_id,))
        self.db.commit()
        self.assertFalse(self.preview()["실행_가능"])
        query(self.db, "UPDATE applicants SET tenant_id=%s WHERE id=%s", (reset.TENANT, record_id))
        user = int(next(iter(self.old_manifest["records"]["users"])))
        query(self.db, "INSERT INTO workspace_members(status,tenant_id,user_id,member_type) VALUES('DELETED','existing-test-0',%s,'HR')", (user,))
        self.db.commit()
        before = self.snap()
        self.assertFalse(self.preview()["실행_가능"])
        self.assertEqual(self.snap(), before)

    def test_unknown_table_and_actual_schema_drift_rejected(self):
        query(self.db, "CREATE TABLE reset_unknown_test(id BIGINT)")
        try:
            with self.assertRaises(SafetyError):
                self.preview()
        finally:
            query(self.db, "DROP TABLE reset_unknown_test")
        bad = copy.deepcopy(self.contract)
        bad["tables"]["users"] = bad["tables"]["users"].replace("varchar(50)", "varchar(51)")
        with patch.object(demo, "load_contract", return_value=bad), self.assertRaises(SafetyError):
            self.preview()

    def test_advisory_and_local_locks_prevent_duplicate_execution(self):
        name = "calfit-demo:" + reset.TENANT
        peer = demo.pymysql.connect(host="127.0.0.1", port=33384, user="root", password=self.db.password, database="calfit_demo_test")
        try:
            query(peer, "SELECT GET_LOCK(%s,0)", (name,))
            with self.assertRaises(SafetyError):
                self.preview()
        finally:
            query(peer, "SELECT RELEASE_LOCK(%s)", (name,))
            peer.close()
        args = self.apply_args()
        with demo.local_lock(self.path), self.assertRaises(SafetyError):
            demo.execute(self.db, args)
        self.assertEqual(query(self.db, "SELECT IS_FREE_LOCK(%s) AS free", (name,))[0]["free"], 1)
        self.db.rollback()

    def test_stale_dry_run_approval_rejected(self):
        args = self.apply_args()
        query(self.db, "UPDATE announcement_boards SET title='dry-run 이후 변경' WHERE tenant_id=%s LIMIT 1", (reset.TENANT,))
        self.db.commit()
        before = self.snap()
        with self.assertRaises(SafetyError):
            demo.execute(self.db, args)
        self.assertEqual(self.snap(), before)

    def test_mid_delete_failure_rolls_back_every_row(self):
        args, before, original = self.apply_args(), self.snap(), reset.delete_rows
        with patch.object(reset, "delete_rows", side_effect=lambda db, rows: original(db, rows, fail_after=3)):
            with self.assertRaisesRegex(SafetyError, "삭제 실패"):
                demo.execute(self.db, args)
        self.assertEqual(self.snap(), before)
        self.assertEqual(self.recover()["DB_판정"], "ROLLED_BACK")

    def test_mid_insert_failure_rolls_back_every_row(self):
        args, before, original = self.apply_args(), self.snap(), demo.insert_plan
        def failing(db, plan, hashes, **kwargs):
            return original(db, plan, hashes, fail_after=350, **kwargs)
        with patch.object(demo, "insert_plan", side_effect=failing), self.assertRaisesRegex(SafetyError, "부분 실패"):
            demo.execute(self.db, args)
        self.assertEqual(self.snap(), before)
        self.assertEqual(self.recover()["DB_판정"], "ROLLED_BACK")

    def test_ready_journal_before_commit_failure_recovers_rollback(self):
        args, before, original = self.apply_args(), self.snap(), demo.write_state
        def fail_after_ready(path, value):
            original(path, value)
            if path == reset.journal_path(self.path) and value["phase"] == "READY":
                raise OSError("virtual process stop before commit")
        with patch.object(demo, "write_state", side_effect=fail_after_ready), self.assertRaises(OSError):
            demo.execute(self.db, args)
        self.assertEqual(self.snap(), before)
        self.assertEqual(self.recover()["DB_판정"], "ROLLED_BACK")

    def test_commit_then_state_save_failure_explicitly_recovers(self):
        args, original = self.apply_args(), demo.write_state
        before, old_state = self.snap(), self.path.read_bytes()
        def fail_state(path, value):
            if path == self.path:
                raise OSError("virtual state disk failure after commit")
            original(path, value)
        with patch.object(demo, "write_state", side_effect=fail_state), self.assertRaises(OSError):
            demo.execute(self.db, args)
        after = self.snap()
        self.assertNotEqual(after, before)
        self.assertEqual(self.path.read_bytes(), old_state)
        with self.assertRaises(SafetyError):
            demo.execute(self.db, self.args("verify"))
        self.assertFalse(self.recover(False)["상태_파일_복구"])
        self.assertEqual(self.path.read_bytes(), old_state)
        self.assertEqual(self.recover()["DB_판정"], "COMPLETED")
        self.assertEqual(self.snap(), after)
        self.assertEqual(demo.execute(self.db, self.args("verify"))["counts"]["applications"], 120)

    def test_journal_write_failure_before_delete_preserves_database(self):
        args, before = self.apply_args(), self.snap()
        with patch.object(demo, "write_state", side_effect=OSError("virtual journal disk failure")), self.assertRaises(OSError):
            demo.execute(self.db, args)
        self.assertEqual(self.snap(), before)
        self.assertFalse(reset.journal_path(self.path).exists())

    def crash_process(self, after_commit):
        args, before = self.apply_args(), self.snap()
        password = self.db.password
        env = os.environ.copy()
        env["DEMO_DB_PASSWORD"] = password.decode() if isinstance(password, bytes) else password
        env["RESET_TEST_AFTER_COMMIT"] = str(int(after_commit))
        script = '''import argparse,json,os,sys
import demo
args=argparse.Namespace(**json.loads(sys.stdin.read()))
db=demo.connect()
if os.environ["RESET_TEST_AFTER_COMMIT"] == "1":
 original=db.commit
 def commit():
  original()
  os._exit(73)
 db.commit=commit
else:
 original=demo.write_state
 def write(path,value):
  original(path,value)
  if path.name.endswith(".reset.json") and value["phase"]=="READY":os._exit(73)
 demo.write_state=write
demo.execute(db,args)
'''
        self.db.close()
        try:
            result = subprocess.run([sys.executable, "-c", script], input=json.dumps(vars(args)),
                                    text=True, capture_output=True, env=env, timeout=120)
        finally:
            self.__class__.db = demo.pymysql.connect(host="127.0.0.1", port=33384, user="root", password=password,
                                                    database="calfit_demo_test", cursorclass=demo.pymysql.cursors.DictCursor)
        self.assertEqual(result.returncode, 73, result.stderr)
        name = "calfit-demo:" + reset.TENANT
        deadline = time.monotonic() + 10
        while True:
            free = query(self.db, "SELECT IS_FREE_LOCK(%s) AS free", (name,))[0]["free"]
            if free == 1 or time.monotonic() >= deadline:
                break
            time.sleep(0.05)
        self.assertEqual(free, 1)
        self.db.rollback()
        with self.assertRaises(SafetyError):
            self.recover()
        # 종료한 자식 프로세스 및 해제된 DB 잠금을 확인한 테스트만 자신의 stale lock을 제거한다.
        self.path.with_suffix(".lock").unlink()
        self.assertEqual(self.recover()["DB_판정"], "COMPLETED" if after_commit else "ROLLED_BACK")
        self.assertEqual(self.snap() == before, not after_commit)

    def test_process_exit_before_commit_mysql_rolls_back(self):
        self.crash_process(False)

    def test_process_exit_after_commit_recovers_file_only(self):
        self.crash_process(True)

    def test_repeat_reset_and_legacy_manifest_compatibility(self):
        legacy = dict(self.old_manifest)
        legacy.pop("as_of")
        legacy.pop("plan_revision")
        demo.write_state(self.path, legacy)
        first = demo.execute(self.db, self.apply_args())
        ids = set(json.loads(self.path.read_text(encoding="utf-8"))["records"]["recruitments"])
        second = demo.execute(self.db, self.apply_args())
        self.assertEqual(first["counts"], second["counts"])
        self.assertTrue(ids.isdisjoint(json.loads(self.path.read_text(encoding="utf-8"))["records"]["recruitments"]))
        self.assertEqual(len(list(Path(self.state).glob("*.reset-*.json"))), 1)
        self.assertTrue(demo.execute(self.db, self.args("verify"))["counts"])


class ResetPureSafety(unittest.TestCase):
    def test_operator_proof_requires_stopped_backend_and_matching_mysql(self):
        args = argparse.Namespace(backup_timer="calfit-backup.timer", backup_service="calfit-backup.service",
                                  mysql_container="virtual-mysql", expected_server_uuid="00000000-0000-0000-0000-000000000001",
                                  expected_db_name="virtual", recover=False)
        labels = lambda service: {"com.docker.compose.project": "calfit-oracle", "com.docker.compose.service": service}
        backend = dict(Id="virtual-backend", RestartCount=0, Config=dict(Labels=labels("core-api")),
                       State=dict(Status="exited", Running=False, Restarting=False,
                                  StartedAt=(datetime.now(timezone.utc) - timedelta(hours=1)).isoformat(),
                                  FinishedAt=datetime.now(timezone.utc).isoformat()))
        mysql = dict(Config=dict(Labels=labels("mysql")), State=dict(Running=True))
        with patch.object(reset_operator, "stopped_unit"), patch.object(reset_operator, "checked", return_value="virtual-backend"), \
                patch.object(reset_operator, "inspect_one", side_effect=[backend, mysql]):
            proof = reset_operator.maintenance_proof(args)
            self.assertTrue(proof["backend_stopped"])
            self.assertEqual(proof["tenant"], reset.TENANT)
        backend["State"]["Running"] = True
        with patch.object(reset_operator, "stopped_unit"), patch.object(reset_operator, "checked", return_value="virtual-backend"), \
                patch.object(reset_operator, "inspect_one", return_value=backend), self.assertRaises(RuntimeError):
            reset_operator.maintenance_proof(args)

    def test_operator_holds_deployment_and_backup_flocks_until_helper_exits(self):
        import fcntl
        with tempfile.TemporaryDirectory(prefix="guard-lock-test-") as temporary:
            base = Path(temporary)
            for name in ("source", "state", "backups", ".oracle-deploy"):
                (base / name).mkdir()
            locks = [base / ".oracle-deploy/lock", base / "backup.lock"]
            for path in locks:
                path.write_text("", encoding="utf-8")
            args = argparse.Namespace(root=str(base), source_dir=str(base / "source"), state_dir=str(base / "state"),
                                      backup_dir=str(base / "backups"), backup_lock=str(locks[1]), helper_image="sha256:" + "1" * 64,
                                      mysql_container="virtual-mysql", db_user="virtual-operator", expected_db_name="virtual",
                                      expected_server_uuid="00000000-0000-0000-0000-000000000001", backup_receipt="success.json",
                                      as_of=None, confirm_workspace=None, approve_reset=None, apply=False, recover=False)
            def child(*values):
                command = reset_operator.helper_command(*values[:4], base, "virtual-helper", "1" * 32)
                self.assertIn("--dry-run", command)
                self.assertFalse(any("docker.sock" in word or ".env.prod" in word for word in command))
                for path in locks:
                    with path.open("r") as stream, self.assertRaises(BlockingIOError):
                        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return 0
            with patch.object(reset_operator, "checked", return_value='{"Architecture":"arm64","Os":"linux"}'), \
                    patch.object(reset_operator, "maintenance_proof", return_value={"version": 1}), \
                    patch.object(reset_operator, "run_supervised", side_effect=child):
                self.assertEqual(reset_operator.run(args), 0)
            for path in locks:
                with path.open("r") as stream:
                    fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def test_quota_matches_all_28_java_defaults_and_plan(self):
        java = demo.HERE.parents[2] / "storage/db-core/src/main/java/com/coffiness/calfit/storage/db/core/security/DemoQuotaResource.java"
        live = dict((name, int(n)) for name, n in re.findall(r'\("([a-z_]+)", (\d+)\)', java.read_text(encoding="utf-8")))
        plan = dataset.build(reset.DATASET, "2026-11-30", "2026-11-30T23:59:59+09:00")
        self.assertEqual(reset.quota_check(plan), live)
        self.assertEqual(len(live), 28)

    def test_seoul_midnight_month_boundary_and_no_future_history(self):
        for now in ("2026-11-30T23:59:59+09:00", "2026-12-01T00:00:00+09:00"):
            cutoff = dataset.parse_as_of(now)
            with patch.object(dataset, "now_seoul", return_value=cutoff):
                plan = dataset.build(reset.DATASET, cutoff.date().isoformat(), dataset.freeze_as_of())
                self.assertEqual(plan["anchor"], cutoff.date().isoformat())
                for node in plan["nodes"]:
                    for key in ("created_at", "updated_at", "occurred_at", "responded_at", "read_at"):
                        if isinstance(node["values"].get(key), datetime):
                            self.assertLessEqual(node["values"][key], cutoff.replace(tzinfo=None))

    def test_operator_rejects_running_or_unknown_service(self):
        for output in ("LoadState=loaded\nActiveState=active", "LoadState=not-found\nActiveState=inactive"):
            with patch.object(reset_operator, "checked", return_value=output), self.assertRaises(RuntimeError):
                reset_operator.stopped_unit("calfit-deploy.timer")

    def test_snapshot_compares_byte_contents_and_shedlock_keys(self):
        left = {"json": [{"id": 1, "value": bytes([1, 2])}], "shedlock": [{"name": "global", "value": b"x"}]}
        self.assertEqual(reset.snapshot(left), reset.snapshot(copy.deepcopy(left)))
        right = copy.deepcopy(left)
        right["json"][0]["value"] = bytes([1, 3])
        self.assertNotEqual(reset.snapshot(left), reset.snapshot(right))


if __name__ == "__main__":
    unittest.main(verbosity=2)
