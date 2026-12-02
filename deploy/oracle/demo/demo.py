#!/usr/bin/env python3
"""CalFit 독립형 시연 데이터 CLI. Spring 기동/HTTP/메일/외부 SDK 호출 없음."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone, timedelta
import getpass
import json
import os
from pathlib import Path
import re
import secrets
import sys
import uuid

import bcrypt
import pymysql

from dataset import VERSION, PLAN_REVISION, build, freeze_as_of, identity, parse_as_of, report
from safety import SafetyError, boundary_check, digest, fingerprints, normalized, owned_rows, query, read_all, require, schema_check, validate, validate_temporal

HERE = Path(__file__).resolve().parent


def load_contract():
    return json.loads((HERE / "schema-contract.json").read_text(encoding="utf-8-sig"))


def connect():
    host = os.environ.get("DEMO_DB_HOST", "127.0.0.1")
    require(host in {"127.0.0.1", "::1", "localhost"}, "DB 접속은 로컬 루프백으로만 허용합니다.")
    database = os.environ.get("DEMO_DB_NAME", "")
    user = os.environ.get("DEMO_DB_USER", "")
    require(re.fullmatch(r"[a-zA-Z0-9_]+", database or "") and user, "DEMO_DB_NAME과 DEMO_DB_USER를 지정하세요.")
    if os.environ.pop("DEMO_DB_PASSWORD_STDIN", None) == "1":
        require("DEMO_DB_PASSWORD" not in os.environ, "비대화형 stdin 인증에서는 DEMO_DB_PASSWORD 환경변수를 사용할 수 없습니다.")
        password = sys.stdin.readline().rstrip("\r\n")
        require(bool(password), "표준 입력으로 DB 비밀번호가 전달되지 않았습니다.")
    else:
        password = os.environ.pop("DEMO_DB_PASSWORD", None) or getpass.getpass("DB 비밀번호: ")
    return pymysql.connect(host=host, port=int(os.environ.get("DEMO_DB_PORT", "3306")), user=user, password=password, database=database, charset="utf8mb4", autocommit=False, cursorclass=pymysql.cursors.DictCursor, connect_timeout=10, read_timeout=60, write_timeout=60)


def binding(db):
    return query(db, "SELECT @@server_uuid AS server_uuid, DATABASE() AS database_name")[0]


def write_state(path, value):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary = path.with_suffix(".tmp")
    with open(temporary, "w", encoding="utf-8") as stream:
        if os.name != "nt":
            os.chmod(temporary, 0o600)
        json.dump(normalized(value), stream, ensure_ascii=False, indent=2)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temporary, path)
    if os.name != "nt":
        fd = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


@contextmanager
def local_lock(path):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    lock = path.with_suffix(".lock")
    try:
        fd = os.open(lock, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    except FileExistsError:
        raise SafetyError("상태 파일 잠금이 있습니다. 실행 중 프로세스/복구 절차를 먼저 확인하세요.")
    try:
        os.write(fd, str(os.getpid()).encode())
        os.close(fd)
        yield
    finally:
        lock.unlink(missing_ok=True)


def secrets_for_apply():
    result = {}
    for role, env_name in [("hr", "DEMO_HR_PASSWORD"), ("interviewer", "DEMO_INTERVIEWER_PASSWORD")]:
        value = os.environ.pop(env_name, None)
        if value is None:
            value = getpass.getpass(f"대표 {role} 계정 비밀번호: ")
            require(value == getpass.getpass("비밀번호 확인: "), "비밀번호 확인이 일치하지 않습니다.")
        require(12 <= len(value) and len(value.encode()) <= 72, "시연 비밀번호는 12자 이상, UTF-8 72바이트 이하여야 합니다.")
        result[role] = value
    require(result["hr"] != result["interviewer"], "두 대표 계정에는 서로 다른 비밀번호를 사용하세요.")
    return result


def prepare_password_hashes(plan, passwords):
    hashes = {}
    try:
        for node in plan["nodes"]:
            for field, value in node["values"].items():
                if isinstance(value, tuple) and value[0] == "password":
                    plain = secrets.token_urlsafe(36) if value[1] == "random" else passwords[value[1]]
                    hashes[(node["key"], field)] = bcrypt.hashpw(plain.encode(), bcrypt.gensalt(rounds=10, prefix=b"2a")).decode()
        return hashes
    finally:
        passwords.clear()


def insert_plan(db, plan, hashes, fail_after=None, *, existing_ids=None):
    ids, order = dict(existing_ids or {}), []
    for number, node in enumerate(plan["nodes"], 1):
        if node["key"] in ids:
            order.append([node["table"], ids[node["key"]]])
            continue
        values = {}
        for key, value in node["values"].items():
            if isinstance(value, tuple) and value[0] == "ref":
                value = ids[value[1]]
            elif isinstance(value, tuple) and value[0] == "password":
                value = hashes[(node["key"], key)]
            elif isinstance(value, (dict, list)):
                value = json.dumps(value, ensure_ascii=False)
            values[key] = value
        table = node["table"]
        columns = ",".join(f"`{key}`" for key in values)
        with db.cursor() as cursor:
            cursor.execute(f"INSERT INTO `{table}` ({columns}) VALUES ({','.join(['%s'] * len(values))})", tuple(values.values()))
            ids[node["key"]] = cursor.lastrowid
        order.append([table, ids[node["key"]]])
        if fail_after == number:
            raise SafetyError("격리 테스트용 부분 실패 주입")
    return ids, order


def assert_manifest(manifest, dataset, target, contract):
    tenant, _ = identity(dataset)
    require(manifest["version"] == VERSION and manifest["dataset"] == dataset and manifest["tenant"] == tenant, "데이터셋 상태 파일의 식별자가 다릅니다.")
    require(manifest["binding"] == target and manifest["schema_digest"] == digest(contract), "상태 파일과 대상 DB/스키마가 다릅니다.")
    require(all(table in contract["tables"] and table != "costs" for table in manifest["records"]), "알 수 없는 정리 대상 테이블입니다.")
    require({(t, str(i)) for t, i in manifest["order"]} == {(t, i) for t, rows in manifest["records"].items() for i in rows}, "생성 ID 목록과 지문 목록이 다릅니다.")
    revision = manifest.get("plan_revision", 1)
    require(revision in {1, PLAN_REVISION}, "지원하지 않는 상태 파일 계획 버전입니다.")
    require(manifest["phase"] in {"PREPARED", "APPLIED", "DELETING", "CLEANED", "ABORTED"}, "알 수 없는 상태 파일 단계입니다.")
    if revision >= 2:
        require(bool(manifest.get("as_of")), "상태 파일의 생성 기준 시각이 없습니다.")
        freeze_as_of(manifest["as_of"])


def read_manifest(path, args, target, contract):
    if not path.exists():
        return None
    try:
        manifest = json.loads(path.read_text(encoding="utf-8"))
        assert_manifest(manifest, args.dataset, target, contract)
        return manifest
    except (KeyError, TypeError, ValueError) as error:
        raise SafetyError("상태 파일 형식이 잘못되었습니다. 원본을 복구하세요.") from error


def check_target(args, target):
    expected_uuid, expected_db = args.expected_server_uuid, args.expected_db_name
    require(bool(expected_uuid) == bool(expected_db), "예상 server_uuid와 DB명을 함께 지정하세요.")
    require(args.command not in {"apply", "cleanup"} or bool(expected_uuid), "apply/cleanup에는 --expected-server-uuid와 --expected-db-name이 필수입니다.")
    if expected_uuid:
        try:
            canonical = str(uuid.UUID(expected_uuid))
        except ValueError as error:
            raise SafetyError("예상 server_uuid 형식이 잘못되었습니다.") from error
        require(target["server_uuid"].lower() == canonical and target["database_name"] == expected_db,
                "실제 접속 대상이 예상 MySQL server_uuid/DB명과 다릅니다. 작업을 중단합니다.")


def plan_for(args, manifest, as_of=None):
    if manifest and manifest["phase"] not in {"CLEANED", "ABORTED"}:
        return build(args.dataset, manifest["anchor"], manifest.get("as_of"), revision=manifest.get("plan_revision", 1))
    return build(args.dataset, args.anchor, as_of or freeze_as_of(args.as_of))


def validate_owned(owned, manifest):
    result = validate(owned)
    if manifest.get("plan_revision", 1) >= 2:
        validate_temporal(owned, parse_as_of(manifest["as_of"]).replace(tzinfo=None))
    return result


def assert_empty(all_rows, dataset, expected_workspaces):
    tenant, tag = identity(dataset)
    require(len(all_rows["workspaces"]) == expected_workspaces, "기존 워크스페이스 수가 사전 승인된 수와 다릅니다.")
    require(not any(r.get("tenant_id") == tenant or r.get("workspace_id") == tenant for rows in all_rows.values() for r in rows), "이미 시연 테넌트 데이터가 있습니다. 원래 상태 파일을 복구하세요.")
    require(not any(f".{tag}@example.invalid" in str(r.get("email", "")) for rows in all_rows.values() for r in rows), "시연 계정/양식 이메일 충돌이 있습니다.")


def verify_state(db, manifest, contract, lock=False):
    all_rows = read_all(db, contract, lock=lock)
    owned = boundary_check(all_rows, manifest)
    result = validate_owned(owned, manifest)
    expected = report(build(manifest["dataset"], manifest["anchor"], manifest.get("as_of"), revision=manifest.get("plan_revision", 1)))["counts"]
    actual = {table: len(rows) for table, rows in owned.items() if rows}
    require(expected == actual, "계획과 생성 수량이 다릅니다.")
    return result, owned


def dashboard_queries(db, tenant, anchor):
    day = datetime.fromisoformat(anchor)
    # RecruitmentFacade/FE 모두 일요일부터 토요일까지를 한 주로 사용한다.
    week = day - timedelta(days=(day.weekday() + 1) % 7)
    result = {}
    sql = {
        "진행중_공고": ("SELECT COUNT(*) AS n FROM recruitments WHERE tenant_id=%s AND status='ACTIVE' AND recruitment_status='OPEN'", (tenant,)),
        "신규_지원서_30일": ("SELECT COUNT(*) AS n FROM applications WHERE tenant_id=%s AND status='ACTIVE' AND created_at >= %s", (tenant, day - timedelta(days=30))),
        "현재주_면접": ("SELECT COUNT(*) AS n FROM interview_schedules WHERE tenant_id=%s AND interview_status <> 'CANCELLED' AND scheduled_at >= %s AND scheduled_at < %s", (tenant, week, week + timedelta(days=7))),
        "미래_확정면접": ("SELECT COUNT(*) AS n FROM interview_schedules WHERE tenant_id=%s AND interview_status='CONFIRMED' AND scheduled_at >= %s", (tenant, day)),
        "공지사항": ("SELECT COUNT(*) AS n FROM announcement_boards WHERE tenant_id=%s AND status='ACTIVE'", (tenant,)),
        "대표HR_현재월_일정": ("SELECT COUNT(DISTINCT s.id) AS n FROM schedule s LEFT JOIN schedule_attendees a ON a.schedule_id=s.id AND a.status='ACTIVE' JOIN users u ON u.email=%s WHERE s.tenant_id=%s AND s.status='ACTIVE' AND (s.user_id=u.id OR a.attendee_id=u.id) AND s.start_time >= %s AND s.start_time < %s", (f"hr.{tenant.replace('-', '')[:12]}@example.invalid", tenant, day.replace(day=1), (day.replace(day=28) + timedelta(days=4)).replace(day=1))),
    }
    for label, (statement, params) in sql.items():
        result[label] = query(db, statement, params)[0]["n"]
        require(result[label] > 0, f"대시보드 집계가 비어 있습니다: {label}")
    result["단계별_지원서"] = query(db, "SELECT s.stage_type, COUNT(*) AS n FROM applications a JOIN recruitment_stages s ON s.id=a.recruitment_process_id AND s.tenant_id=a.tenant_id WHERE a.tenant_id=%s AND a.status='ACTIVE' GROUP BY s.stage_type", (tenant,))
    return result


def execute(db, args):
    from reset import execute_reset, assert_no_pending_reset
    if args.command == "reset":
        return execute_reset(db, args, sys.modules[__name__])
    contract = load_contract()
    target = binding(db)
    check_target(args, target)
    schema_check(db, contract)
    path = Path(args.state_dir).resolve() / (args.dataset + ".json")
    assert_no_pending_reset(path)
    if args.command in {"precheck", "dry-run", "verify"}:
        manifest = read_manifest(path, args, target, contract)
        plan = plan_for(args, manifest)
    if args.command in {"precheck", "dry-run"}:
        current = read_all(db, contract)
        rolled_back = manifest and manifest["phase"] == "PREPARED" and not any(owned_rows(current, manifest).values())
        if manifest and manifest["phase"] in {"APPLIED", "PREPARED", "DELETING"} and not rolled_back:
            verify_state(db, manifest, contract)
            state = "이미 생성됨 · 추가 삽입 없음"
        else:
            assert_empty(current, args.dataset, args.expected_workspaces)
            state = "충돌 없음 · 생성 가능"
        db.rollback()
        return dict(결과=state, 접속_대상=target, 스키마="39개 테이블 계약 일치", **report(plan))
    if args.command == "verify":
        require(manifest and manifest["phase"] in {"APPLIED", "PREPARED", "DELETING"}, "검증할 상태 파일이 없습니다.")
        checks, _ = verify_state(db, manifest, contract)
        dashboard = dashboard_queries(db, manifest["tenant"], manifest["anchor"])
        db.rollback()
        return dict(결과="검증 통과", 검증=checks, 대시보드=dashboard, **report(plan))
    # schema 조회로 열린 트랜잭션 종료 후 SERIALIZABLE로 다시 시작.
    db.rollback()
    lock_name = "calfit-demo:" + identity(args.dataset)[0]
    require(query(db, "SELECT GET_LOCK(%s, 0) AS ok", (lock_name,))[0]["ok"] == 1, "같은 데이터셋의 다른 작업이 실행 중입니다.")
    try:
        with local_lock(path):
            assert_no_pending_reset(path)
            # 두 잠금 획득 이후 읽은 파일만 사용한다. 대기 전 상태는 재사용하지 않는다.
            manifest = read_manifest(path, args, target, contract)
            if args.command == "apply" and manifest and manifest["phase"] == "PREPARED":
                current = read_all(db, contract)
                if not any(owned_rows(current, manifest).values()):
                    assert_empty(current, args.dataset, args.expected_workspaces)
                    manifest["phase"] = "ABORTED"
                    write_state(path, manifest)
            db.rollback()
            hashes = {}
            if args.command == "apply" and (not manifest or manifest["phase"] in {"CLEANED", "ABORTED"}):
                passwords = secrets_for_apply()
                try:
                    # 입력 대기 후 서울 시각을 고정하고 모든 120개 해시를 행 잠금 전에 계산한다.
                    plan = plan_for(args, manifest, freeze_as_of(args.as_of))
                    hashes = prepare_password_hashes(plan, passwords)
                finally:
                    passwords.clear()
            else:
                plan = plan_for(args, manifest)
            query(db, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
            db.begin()
            # 모든 행/빈 범위의 잠금은 검사와 COMMIT 사이 신규 역참조를 막는다.
            current = read_all(db, contract, lock=True)
            if args.command == "apply":
                if manifest and manifest["phase"] in {"APPLIED", "PREPARED", "DELETING"}:
                    owned = boundary_check(current, manifest)
                    validate_owned(owned, manifest)
                    manifest["phase"] = "APPLIED"
                    write_state(path, manifest)
                    db.rollback()
                    return dict(결과="이미 생성됨 · 추가 삽입 0건", **report(plan))
                assert_empty(current, args.dataset, args.expected_workspaces)
                _, order = insert_plan(db, plan, hashes)
                hashes.clear()
                pending = dict(version=VERSION, plan_revision=plan["plan_revision"], as_of=plan["as_of"], dataset=args.dataset, tenant=plan["tenant"], anchor=plan["anchor"], binding=target, schema_digest=digest(contract), phase="PREPARED", order=order, records={})
                # users에는 tenant_id가 없으므로 실제 생성 ID를 명시적으로 포함한다.
                pending["records"]["users"] = {str(i): "" for t, i in order if t == "users"}
                rows = owned_rows(read_all(db, contract), pending)
                validate_owned(rows, pending)
                pending["records"] = fingerprints(rows)
                dashboard_queries(db, pending["tenant"], pending["anchor"])
                # COMMIT 전에 ID/지문을 디스크에 fsync. 중단 후 PREPARED 파일로 복구/검증 가능.
                write_state(path, pending)
                db.commit()
                pending["phase"] = "APPLIED"
                write_state(path, pending)
                return dict(결과="시연 데이터 생성 완료", **report(plan))
            require(manifest and manifest["phase"] in {"APPLIED", "PREPARED", "DELETING", "CLEANED"}, "정리할 상태 파일이 없습니다.")
            if manifest["phase"] == "CLEANED":
                require(not any(owned_rows(current, manifest).values()), "정리 완료 후 추가 데이터가 있습니다.")
                db.rollback()
                return {"결과": "이미 정리됨 · 삭제 0건"}
            # cleanup COMMIT 직후 상태 파일 갱신 실패도 안전하게 복구한다.
            if manifest["phase"] == "DELETING" and not any(owned_rows(current, manifest).values()):
                manifest["phase"] = "CLEANED"
                write_state(path, manifest)
                db.rollback()
                return {"결과": "정리 완료 상태 복구 · 삭제 0건"}
            owned = boundary_check(current, manifest)
            validate_owned(owned, manifest)
            token = digest({"records": manifest["records"], "binding": target, "tenant": manifest["tenant"]})
            ticket_path = path.with_suffix(".cleanup.json")
            if not args.approve:
                ticket = dict(token=token, expires=(datetime.now(timezone.utc) + timedelta(minutes=15)).isoformat())
                write_state(ticket_path, ticket)
                db.rollback()
                return {"결과": "사전 조회만 수행 · 삭제 0건", "삭제_예정": {t: len(r) for t, r in owned.items() if r}, "명시적_승인_토큰": token, "승인_유효시간": "15분"}
            require(ticket_path.exists(), "정리 사전 조회를 먼저 실행하세요.")
            ticket = json.loads(ticket_path.read_text(encoding="utf-8"))
            require(secrets.compare_digest(args.approve, token) and ticket["token"] == token and datetime.fromisoformat(ticket["expires"]) > datetime.now(timezone.utc), "정리 승인 토큰이 다르거나 만료되었습니다.")
            manifest["phase"] = "DELETING"
            write_state(path, manifest)
            rows_by_id = {table: {r["id"]: r for r in rows} for table, rows in owned.items()}
            for table, record_id in reversed(manifest["order"]):
                # ID는 실삽입 후 수집한 값만 사용. 경계 검증과 잠금을 유지한 채 삭제한다.
                row = rows_by_id[table][record_id]
                scope_column = "tenant_id" if "tenant_id" in row else "workspace_id" if "workspace_id" in row else "email"
                scope_value = row[scope_column]
                with db.cursor() as cursor:
                    cursor.execute(f"DELETE FROM `{table}` WHERE id=%s AND `{scope_column}`=%s", (record_id, scope_value))
                    require(cursor.rowcount == 1, "정리 중 대상 행이 사라졌습니다.")
            require(not any(owned_rows(read_all(db, contract), manifest).values()), "정리 후 시연 행이 남았습니다.")
            db.commit()
            manifest["phase"] = "CLEANED"
            write_state(path, manifest)
            ticket_path.unlink(missing_ok=True)
            return {"결과": "생성한 시연 데이터만 정리 완료", "삭제_수량": sum(len(r) for r in owned.values())}
    finally:
        db.rollback()
        query(db, "SELECT RELEASE_LOCK(%s)", (lock_name,))


def parser():
    result = argparse.ArgumentParser(description="CalFit 독립형 시연 데이터 생성/검증/정리")
    result.add_argument("command", choices=["precheck", "dry-run", "apply", "verify", "cleanup", "reset"])
    result.add_argument("--dataset", default="coffininess-demo-v1", help="영문 소문자/숫자/하이픈 3~48자")
    result.add_argument("--anchor", default=(datetime.now(timezone(timedelta(hours=9))).date()).isoformat(), help="Asia/Seoul 기준 생성일 YYYY-MM-DD")
    result.add_argument("--state-dir", default=str(HERE / ".state"))
    result.add_argument("--expected-workspaces", type=int, default=3)
    result.add_argument("--expected-server-uuid", help="독립적으로 확인한 예상 MySQL server_uuid (apply/cleanup 필수)")
    result.add_argument("--expected-db-name", help="예상 DB명, server_uuid와 함께 지정 (정확히 일치해야 함)")
    result.add_argument("--as-of", help="서울 시각으로 변환할 시간대 포함 ISO snapshot; 미래 시각 금지, 최초 생성 후 상태 파일 값 재사용")
    result.add_argument("--approve", help="cleanup 사전 조회에서 발급한 승인 토큰")
    reset_mode = result.add_mutually_exclusive_group()
    reset_mode.add_argument("--dry-run", action="store_true", help="reset 사전 조회 (기본값)")
    reset_mode.add_argument("--apply", dest="reset_apply", action="store_true", help="reset 명시적 실행")
    result.add_argument("--recover", action="store_true", help="reset 저널 재검증/상태 파일 복구; 쓰기는 --apply 필요")
    result.add_argument("--confirm-workspace", help="reset 실행 대상 UUID 재확인")
    result.add_argument("--approve-reset", help="동일 --as-of dry-run의 승인 지문")
    result.add_argument("--maintenance-file", help="운영자 wrapper가 발급한 점검 증거 JSON")
    result.add_argument("--backup-receipt", help="점검 시작 후 생성한 백업 성공 기록 JSON")
    return result


def main():
    args = parser().parse_args()
    db = None
    try:
        require(re.fullmatch(r"[a-z0-9][a-z0-9-]{2,47}", args.dataset), "데이터셋 식별자 형식이 잘못되었습니다.")
        require(not args.approve or args.command == "cleanup", "승인 토큰은 cleanup에서만 사용합니다.")
        require(args.command == "reset" or not any((args.dry_run, args.reset_apply, args.recover, args.confirm_workspace, args.approve_reset, args.maintenance_file, args.backup_receipt)), "reset 옵션은 reset 명령에서만 사용할 수 있습니다.")
        datetime.strptime(args.anchor, "%Y-%m-%d")
        db = connect()
        result = execute(db, args)
        print(json.dumps(result, ensure_ascii=False, indent=2, default=str))
        if result.get("실행_가능") is False:
            return 2
    except (SafetyError, ValueError, OSError, pymysql.MySQLError) as error:
        if db:
            db.rollback()
        # DB 예외에는 SQL/인증정보가 포함될 수 있으므로 원문/트레이스백을 출력하지 않는다.
        message = str(error) if isinstance(error, SafetyError) else f"{type(error).__name__}: 작업 실패. 연결/권한/상태 파일을 확인하세요."
        print(json.dumps({"결과": "중단", "이유": message}, ensure_ascii=False), file=sys.stderr)
        return 1
    finally:
        if db:
            db.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
