"""제공 스키마를 사용한 실제 격리 MySQL 통합 테스트. 운영 DB 사용 불가."""
from collections import Counter
from contextlib import contextmanager
import copy
from datetime import date, datetime, timedelta
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import unittest
from unittest.mock import patch

import demo
from dataset import build, identity, report, parse_as_of
from safety import SafetyError, boundary_check, canonical_ddl, digest, fingerprints, owned_rows, query, read_all, schema_check, validate, validate_temporal


class MySQLIntegration(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # 테스트 런처가 label/network를 검증한 컨테이너의 임시 자격증명만 전달한다.
        if os.environ.get("DEMO_DB_NAME") != "calfit_demo_test" or os.environ.get("DEMO_DB_PORT") != "33384":
            raise RuntimeError("격리 테스트 전용 DB/포트만 허용합니다.")
        cls.db = demo.connect()
        cls.external_attempts = []
        def guard_network(event, values):
            if event == "socket.connect":
                address = values[1]
                if not (isinstance(address, tuple) and address[0] in {"127.0.0.1", "::1"} and address[1] == 33384):
                    cls.external_attempts.append("차단된 외부 연결")
                    raise RuntimeError("통합 테스트에서는 외부 네트워크 연결을 허용하지 않습니다.")
        sys.addaudithook(guard_network)
        cls.contract = demo.load_contract()
        tables = query(cls.db, "SHOW TABLES")
        reuse_baseline = False
        if tables:
            schema_check(cls.db, cls.contract)
            rows = read_all(cls.db, cls.contract)
            if any(rows.values()):
                expected = {"workspaces": 3, "users": 3, "workspace_members": 3, "schedule": 3, "costs": 1}
                if {t: len(r) for t, r in rows.items() if r} != expected or {r["workspace_id"] for r in rows["workspaces"]} != {f"existing-test-{i}" for i in range(3)} or {r["email"] for r in rows["users"]} != {f"existing{i}@example.invalid" for i in range(3)} or rows["costs"][0]["name"] != "보존 비용":
                    raise RuntimeError("빈 스키마 또는 이 테스트가 만든 정확한 보존 fixture만 재사용할 수 있습니다.")
                reuse_baseline = True
        else:
            for statement in cls.contract["tables"].values():
                query(cls.db, statement)
        cls.db.commit()
        schema_check(cls.db, cls.contract)
        # 기존 테넌트 3개 및 기존 사용자/일정/전역 비용 보존용 가상 기준 데이터.
        for i in range(0 if reuse_baseline else 3):
            query(cls.db, "INSERT INTO workspaces (created_at,updated_at,status,name,workspace_id) VALUES (NOW(),NOW(),'ACTIVE',%s,%s)", (f"보존 대상 가상 기업 {i}", f"existing-test-{i}"))
            query(cls.db, "INSERT INTO users (created_at,updated_at,status,email,name,password,role) VALUES (NOW(),NOW(),'ACTIVE',%s,%s,%s,'MEMBER')", (f"existing{i}@example.invalid", f"기존 가상 사용자 {i}", "인증 불가 테스트 전용"))
            user_id = query(cls.db, "SELECT LAST_INSERT_ID() AS id")[0]["id"]
            query(cls.db, "INSERT INTO workspace_members (created_at,updated_at,status,tenant_id,member_type,user_id) VALUES (NOW(),NOW(),'ACTIVE',%s,'HR',%s)", (f"existing-test-{i}", user_id))
            query(cls.db, "INSERT INTO schedule (created_at,updated_at,status,tenant_id,user_id,title,schedule_type,start_time,end_time,is_all_day,is_busy) VALUES (NOW(),NOW(),'ACTIVE',%s,%s,'보존 일정','BUSINESS',NOW(),DATE_ADD(NOW(),INTERVAL 1 HOUR),0,1)", (f"existing-test-{i}", user_id))
        if not reuse_baseline:
            query(cls.db, "INSERT INTO costs (created_at,updated_at,status,amount,category,cost_month,cost_year,name) VALUES (NOW(),NOW(),'ACTIVE',1000,'OTHER',11,2026,'보존 비용')")
        cls.db.commit()
        cls.baseline = read_all(cls.db, cls.contract)
        cls.db.rollback()
        cls.state = str(demo.HERE / ".state" / ("integration-" + demo.binding(cls.db)["server_uuid"]))
        cls.target = demo.binding(cls.db)
        Path(cls.state).mkdir(parents=True, exist_ok=True)
        cls.dataset = "integration-demo-v1"
        cls.hr = secrets.token_urlsafe(24)
        cls.interviewer = secrets.token_urlsafe(24)
        cls.anchor = datetime.now(demo.timezone(timedelta(hours=9))).date().isoformat()
        cls.results = []

    @classmethod
    def tearDownClass(cls):
        cls.db.close()

    def args(self, command, *extra):
        return demo.parser().parse_args([command, "--dataset", self.dataset, "--anchor", self.anchor, "--state-dir", self.state, "--expected-server-uuid", self.target["server_uuid"], "--expected-db-name", self.target["database_name"], *extra])

    def execute(self, command, *extra):
        return demo.execute(self.db, self.args(command, *extra))

    def manifest(self):
        return json.loads((Path(self.state) / (self.dataset + ".json")).read_text(encoding="utf-8"))

    def test_01_precheck_and_dry_run(self):
        before = fingerprints(read_all(self.db, self.contract))
        self.db.rollback()
        self.assertIn("생성 가능", self.execute("precheck")["결과"])
        output = self.execute("dry-run")
        self.assertEqual(output["counts"]["applications"], 120)
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), before)
        self.db.rollback()

    def test_02_partial_failure_rolls_back(self):
        original_insert = demo.insert_plan
        os.environ["DEMO_HR_PASSWORD"] = self.hr
        os.environ["DEMO_INTERVIEWER_PASSWORD"] = self.interviewer
        def insert_then_fail(db, plan, passwords):
            return original_insert(db, plan, passwords, fail_after=350)
        with patch.object(demo, "insert_plan", side_effect=insert_then_fail):
            with self.assertRaisesRegex(SafetyError, "부분 실패"):
                self.execute("apply")
        # execute의 finally가 롤백했는지 검사한다. 테스트가 대신 rollback하지 않는다.
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), fingerprints(self.baseline))
        self.db.rollback()

    def test_03_first_apply_and_idempotency(self):
        os.environ["DEMO_HR_PASSWORD"] = self.hr
        os.environ["DEMO_INTERVIEWER_PASSWORD"] = self.interviewer
        events = []
        original_hash, original_read, original_secrets = demo.bcrypt.hashpw, demo.read_all, demo.secrets_for_apply
        def hash_first(*args, **kwargs):
            self.assertNotIn("row-lock", events)
            events.append("hash")
            return original_hash(*args, **kwargs)
        def read_after_hash(*args, **kwargs):
            if kwargs.get("lock"):
                self.assertEqual(events.count("hash"), 120)
                self.assertEqual(events[0], "passwords")
                events.append("row-lock")
            return original_read(*args, **kwargs)
        def passwords_first():
            self.assertNotIn("row-lock", events)
            events.append("passwords")
            return original_secrets()
        with patch.object(demo.bcrypt, "hashpw", side_effect=hash_first), patch.object(demo, "read_all", side_effect=read_after_hash), patch.object(demo, "secrets_for_apply", side_effect=passwords_first):
            result = self.execute("apply")
        self.assertEqual(result["counts"]["users"], 20)
        self.assertEqual(result["counts"]["applicants"], 100)
        before = fingerprints(read_all(self.db, self.contract))
        self.db.rollback()
        again = self.execute("apply")
        self.assertIn("추가 삽입 0건", again["결과"])
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), before)
        self.db.rollback()

    def test_04_all_relations_counts_and_dashboard(self):
        result = self.execute("verify")
        self.assertEqual(result["검증"]["활성_멤버십"], 20)
        for key, value in result["대시보드"].items():
            if isinstance(value, int):
                self.assertGreater(value, 0, key)
        self.assertEqual(result["counts"]["meeting_room_reservations"], 30)
        self.assertEqual(result["counts"]["automation_rules"], 5)
        rows = owned_rows(read_all(self.db, self.contract), self.manifest())
        validate_temporal(rows, parse_as_of(self.manifest()["as_of"]).replace(tzinfo=None))
        self.db.rollback()
        self.__class__.verification = result

    def test_05_password_matches_actual_spring_encoder(self):
        manifest = self.manifest()
        rows = owned_rows(read_all(self.db, self.contract), manifest)
        self.db.rollback()
        jar = os.environ.get("DEMO_SPRING_CRYPTO_JAR")
        jcl = os.environ.get("DEMO_SPRING_JCL_JAR")
        self.assertTrue(jar and jcl, "실제 Spring BCrypt 검증용 jar가 필요합니다.")
        emails = report(build(self.dataset, self.anchor))["accounts"]
        for role, password in [("HR", self.hr), ("INTERVIEWER", self.interviewer)]:
            hashed = next(u["password"] for u in rows["users"] if u["email"] == emails[role])
            env = os.environ.copy()
            env["DEMO_CHECK_PASSWORD"] = password
            env["DEMO_CHECK_HASH"] = hashed
            result = subprocess.run(["java", "-cp", os.pathsep.join([jar, jcl]), str(demo.HERE / "PasswordCompatibility.java")], env=env, capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, "실제 Spring BCryptPasswordEncoder 검증 실패")
            self.assertIn("SPRING_BCRYPT_OK", result.stdout)

    def test_06_no_external_job_rows(self):
        manifest = self.manifest()
        owned = owned_rows(read_all(self.db, self.contract), manifest)
        self.db.rollback()
        for table in ["payments", "billing_keys", "invoices", "automation_events", "external_calendars", "external_event", "application_files", "google_calendar_oauth_states"]:
            self.assertEqual(owned[table], [])
        self.assertTrue(all(r["status"] == "DELETED" for r in owned["automation_rules"]))
        self.assertTrue(all(r["role"] == "MEMBER" for r in owned["users"]))
        self.assertTrue(all(u["email"].endswith("@example.invalid") for u in owned["users"] + owned["applicants"]))
        self.assertEqual(self.external_attempts, [])

    def assert_cleanup_blocked(self):
        try:
            with self.assertRaises(SafetyError):
                self.execute("cleanup")
        finally:
            self.db.rollback()

    def test_07_preview_and_explicit_approval_required(self):
        before = fingerprints(read_all(self.db, self.contract))
        self.db.rollback()
        preview = self.execute("cleanup")
        self.assertIn("삭제 0건", preview["결과"])
        with self.assertRaises(SafetyError):
            self.execute("cleanup", "--approve", "invalid-token")
        self.db.rollback()
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), before)
        self.db.rollback()

    def test_08_new_tenant_data_blocks_cleanup(self):
        tenant = self.manifest()["tenant"]
        query(self.db, "INSERT INTO announcement_boards (tenant_id,title,content,is_pinned,status) VALUES (%s,'사용자가 추가한 가상 공지','보존',0,'ACTIVE')", (tenant,))
        extra = query(self.db, "SELECT LAST_INSERT_ID() AS id")[0]["id"]
        self.db.commit()
        try:
            self.assert_cleanup_blocked()
        finally:
            query(self.db, "DELETE FROM announcement_boards WHERE id=%s", (extra,))
            self.db.commit()

    def test_09_cross_tenant_back_reference_blocks_cleanup(self):
        manifest = self.manifest()
        user = int(next(iter(manifest["records"]["users"])))
        query(self.db, "INSERT INTO notifications (tenant_id,status,recipient_user_id,title,content,is_read,target_type,notification_type) VALUES ('existing-test-0','ACTIVE',%s,'역참조 공격 가상 행','보존',0,'ANNOUNCEMENT','ANNOUNCEMENT_CREATED')", (user,))
        extra = query(self.db, "SELECT LAST_INSERT_ID() AS id")[0]["id"]
        self.db.commit()
        try:
            self.assert_cleanup_blocked()
        finally:
            query(self.db, "DELETE FROM notifications WHERE id=%s", (extra,))
            self.db.commit()

    def test_10_modified_owned_data_blocks_cleanup(self):
        record_id = int(next(iter(self.manifest()["records"]["announcement_boards"])))
        title = query(self.db, "SELECT title FROM announcement_boards WHERE id=%s", (record_id,))[0]["title"]
        query(self.db, "UPDATE announcement_boards SET title='수정된 시연 공지' WHERE id=%s", (record_id,))
        self.db.commit()
        try:
            self.assert_cleanup_blocked()
        finally:
            query(self.db, "UPDATE announcement_boards SET title=%s WHERE id=%s", (title, record_id))
            self.db.commit()

    def test_11_schema_drift_rejected_constraints_remain_enabled(self):
        flags = query(self.db, "SELECT @@foreign_key_checks AS fk, @@unique_checks AS uq")[0]
        self.assertEqual(flags, {"fk": 1, "uq": 1})
        bad_contract = dict(self.contract, tables=dict(self.contract["tables"]))
        bad_contract["tables"]["users"] = bad_contract["tables"]["users"].replace("varchar(50)", "varchar(51)")
        with self.assertRaises(SafetyError):
            schema_check(self.db, bad_contract)
        self.db.rollback()

    def test_11b_actual_active_membership_unique_constraint(self):
        import pymysql
        manifest = self.manifest()
        user = int(next(iter(manifest["records"]["users"])))
        try:
            with self.assertRaises(pymysql.IntegrityError):
                query(self.db, "INSERT INTO workspace_members (status,tenant_id,user_id,member_type) VALUES ('ACTIVE','existing-test-0',%s,'HR')", (user,))
        finally:
            self.db.rollback()

    def test_11c_prepared_journal_recovers_after_rollback(self):
        import copy
        path = Path(self.state) / (self.dataset + ".json")
        original = self.manifest()
        # COMMIT 전 종료의 저널 모양과 실제 DB 상태를 별도 데이터셋으로 재현.
        dataset = "integration-recovery-v1"
        plan = build(dataset, self.anchor)
        stale = copy.deepcopy(original)
        stale.update(dataset=dataset, tenant=plan["tenant"], phase="PREPARED")
        # 실제 행과 겹치지 않는, 롤백으로 소비된 AUTO_INCREMENT ID를 모사한다.
        stale["records"] = {"users": {"9223372036854775800": "uncommitted"}}
        stale["order"] = [["users", 9223372036854775800]]
        recovery_path = path.with_name(dataset + ".json")
        demo.write_state(recovery_path, stale)
        args = self.args("dry-run", "--dataset", dataset, "--expected-workspaces", "4")
        self.assertIn("생성 가능", demo.execute(self.db, args)["결과"])
        args.command = "apply"
        # 복구 후 삽입 직전까지 도달했는지 확인하고 고의로 중단. 실제 부분 행 없음.
        with patch.object(demo, "secrets_for_apply", side_effect=SafetyError("복구 후 비밀번호 입력 직전 중단")):
            with self.assertRaisesRegex(SafetyError, "입력 직전"):
                demo.execute(self.db, args)
        self.db.rollback()
        self.assertEqual(json.loads(recovery_path.read_text(encoding="utf-8"))["phase"], "ABORTED")
        self.assertEqual(self.manifest(), original)

    def test_11d_target_mismatch_and_missing_pins_stop_before_locks(self):
        before = fingerprints(read_all(self.db, self.contract))
        self.db.rollback()
        for changes in ({"expected_server_uuid": "00000000-0000-0000-0000-000000000000"}, {"expected_db_name": "wrong_db"}, {"expected_server_uuid": None}, {"expected_server_uuid": None, "expected_db_name": None}):
            for command in ("apply", "cleanup"):
                args = self.args(command)
                for key, value in changes.items():
                    setattr(args, key, value)
                with patch.object(demo, "schema_check") as schema, patch.object(demo, "local_lock") as lock, patch.object(demo, "secrets_for_apply") as passwords:
                    with self.assertRaises(SafetyError):
                        demo.execute(self.db, args)
                    schema.assert_not_called()
                    lock.assert_not_called()
                    passwords.assert_not_called()
                self.db.rollback()
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), before)
        self.db.rollback()

    def test_11e_manifest_read_after_both_locks(self):
        path = Path(self.state) / (self.dataset + ".json")
        original = self.manifest()
        stale = dict(original, phase="CLEANED")
        demo.write_state(path, stale)
        real_lock, real_read = demo.local_lock, demo.read_manifest
        @contextmanager
        def refreshed_lock(p):
            with real_lock(p):
                # 다른 실행이 잠금 해제 직전에 최신 파일을 저장한 상황을 재현한다.
                demo.write_state(p, original)
                yield
        def read_locked(p, args, target, contract):
            self.assertTrue(p.with_suffix(".lock").exists())
            owner = query(self.db, "SELECT IS_USED_LOCK(%s) AS owner, CONNECTION_ID() AS connection_id", ("calfit-demo:" + original["tenant"],))[0]
            self.assertEqual(owner["owner"], owner["connection_id"])
            return real_read(p, args, target, contract)
        try:
            with patch.object(demo, "local_lock", side_effect=refreshed_lock), patch.object(demo, "read_manifest", side_effect=read_locked), patch.object(demo, "secrets_for_apply") as passwords:
                self.assertIn("추가 삽입 0건", self.execute("apply")["결과"])
                passwords.assert_not_called()
        finally:
            demo.write_state(path, original)

    def test_11f_manifest_tampering_after_lock_is_rejected(self):
        path = Path(self.state) / (self.dataset + ".json")
        original = self.manifest()
        real_lock = demo.local_lock
        @contextmanager
        def changed_lock(p):
            with real_lock(p):
                invalid = copy.deepcopy(original)
                invalid["binding"]["database_name"] = "wrong_db"
                demo.write_state(p, invalid)
                yield
        try:
            with patch.object(demo, "local_lock", side_effect=changed_lock), patch.object(demo, "read_all") as reads:
                with self.assertRaisesRegex(SafetyError, "대상 DB"):
                    self.execute("apply")
                reads.assert_not_called()
        finally:
            demo.write_state(path, original)

    def test_11g_password_and_hash_failures_never_take_row_locks(self):
        args = self.args("apply", "--dataset", "integration-hash-failure", "--expected-workspaces", "4")
        before = fingerprints(read_all(self.db, self.contract))
        self.db.rollback()
        for failure in ("input", "hash"):
            with patch.object(demo, "read_all") as reads, patch.object(demo, "secrets_for_apply", side_effect=SafetyError("input failed") if failure == "input" else None, return_value={"hr": self.hr, "interviewer": self.interviewer}), patch.object(demo.bcrypt, "hashpw", side_effect=SafetyError("hash failed")):
                with self.assertRaisesRegex(SafetyError, "failed"):
                    demo.execute(self.db, args)
                reads.assert_not_called()
            self.assertFalse((Path(self.state) / (args.dataset + ".lock")).exists())
            self.assertEqual(query(self.db, "SELECT IS_FREE_LOCK(%s) AS free", ("calfit-demo:" + identity(args.dataset)[0],))[0]["free"], 1)
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), before)
        self.db.rollback()

    def test_11h_snapshot_is_reused_and_legacy_manifest_still_works(self):
        import dataset
        path = Path(self.state) / (self.dataset + ".json")
        original = self.manifest()
        before = fingerprints(read_all(self.db, self.contract))
        self.db.rollback()
        later = parse_as_of(original["as_of"]) + timedelta(days=2)
        with patch.object(dataset, "now_seoul", return_value=later), patch.object(demo, "secrets_for_apply") as passwords, patch.object(demo.bcrypt, "hashpw") as hashes:
            self.assertIn("추가 삽입 0건", self.execute("apply")["결과"])
            self.assertEqual(self.manifest()["as_of"], original["as_of"])
            passwords.assert_not_called()
            hashes.assert_not_called()
        legacy = dict(original)
        legacy.pop("as_of")
        legacy.pop("plan_revision")
        try:
            demo.write_state(path, legacy)
            with patch.object(demo, "secrets_for_apply") as passwords:
                self.assertIn("추가 삽입 0건", self.execute("apply")["결과"])
                self.assertEqual(self.execute("verify")["plan_revision"], 1)
                passwords.assert_not_called()
            self.assertNotIn("as_of", self.manifest())
            self.assertEqual(fingerprints(read_all(self.db, self.contract)), before)
            self.db.rollback()
        finally:
            demo.write_state(path, original)

    def test_11i_advisory_and_local_lock_contention(self):
        manifest = self.manifest()
        name = "calfit-demo:" + manifest["tenant"]
        # 同 세션의 재진입 대신 별도 로컬 테스트 연결로 실제 DB 잠금 경합을 확인한다.
        peer = demo.pymysql.connect(host="127.0.0.1", port=33384, user="root", password=self.db.password, database="calfit_demo_test", cursorclass=demo.pymysql.cursors.DictCursor)
        try:
            query(peer, "SELECT GET_LOCK(%s,0)", (name,))
            with patch.object(demo, "read_manifest") as reads:
                with self.assertRaisesRegex(SafetyError, "다른 작업"):
                    self.execute("apply")
                reads.assert_not_called()
        finally:
            query(peer, "SELECT RELEASE_LOCK(%s)", (name,))
            peer.close()
        path = Path(self.state) / (self.dataset + ".json")
        with demo.local_lock(path):
            with patch.object(demo, "read_manifest") as reads:
                with self.assertRaisesRegex(SafetyError, "상태 파일 잠금"):
                    self.execute("apply")
                reads.assert_not_called()
        self.assertEqual(query(self.db, "SELECT IS_FREE_LOCK(%s) AS free", (name,))[0]["free"], 1)
        self.db.rollback()

    def test_12_cleanup_preserves_existing_data(self):
        preview = self.execute("cleanup")
        result = self.execute("cleanup", "--approve", preview["명시적_승인_토큰"])
        self.assertGreater(result["삭제_수량"], 1000)
        self.assertEqual(fingerprints(read_all(self.db, self.contract)), fingerprints(self.baseline))
        self.db.rollback()
        self.assertIn("이미 정리됨", self.execute("cleanup")["결과"])


if __name__ == "__main__":
    import test_safety_regressions
    suite = unittest.TestSuite([unittest.defaultTestLoader.loadTestsFromTestCase(MySQLIntegration), unittest.defaultTestLoader.loadTestsFromModule(test_safety_regressions)])
    result = unittest.TextTestRunner(verbosity=2, failfast=True).run(suite)
    output = dict(테스트_수=result.testsRun, 실패=len(result.failures), 오류=len(result.errors), 건너뜀=len(result.skipped), 성공=result.wasSuccessful(), MySQL="8.4.13", DB="calfit_demo_test", 운영_접속=False, 대시보드=getattr(MySQLIntegration, "verification", {}).get("대시보드", {}), 생성_수량=getattr(MySQLIntegration, "verification", {}).get("counts", {}))
    (demo.HERE / "test-results.local.json").write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding="utf-8")
    raise SystemExit(0 if result.wasSuccessful() else 1)
