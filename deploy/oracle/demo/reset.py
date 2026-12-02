"""고정 시연 Dataset 전용 offline reset. 외부 SDK/서비스 제어/DDL 없음."""
from collections import Counter
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import re
import secrets

from dataset import VERSION, PLAN_REVISION, build, freeze_as_of, parse_as_of, report
from safety import SafetyError, TARGETS, digest, fingerprints, query, read_all, references, require, schema_check


DATASET = "coffininess-demo-v1"
TENANT = "16f608ee-c91d-5ff1-a788-da19ef49d81b"
# 기존 식별자/비밀번호/역할/소속 전체 행을 보존한다. 새 그룹만 삭제 가능하다.
PRESERVE = {"workspaces", "users", "workspace_members", "user_groups"}
# 자식 → 부모. 현재 계약의 논리 FK도 포함한다. 지정하지 않은 테이블은 삭제 불가.
DELETE_ORDER = (
    "notifications", "automation_events", "automation_rules", "application_files",
    "application_process_histories", "interview_responses", "interview_schedule_histories",
    "interview_schedule_applicants", "interview_schedule_interviewers", "schedule_attendees",
    "schedule", "meeting_room_histories", "meeting_room_reservations", "interview_schedules",
    "applications", "recruitment_histories", "recruitment_interviewers", "recruitment_reference_teams",
    "recruitment_stages", "recruitments", "application_templates", "applicants", "meeting_rooms",
    "announcement_boards", "external_event", "external_calendars", "google_calendar_oauth_states",
    "workspace_invitations", "email_verification_tokens", "subscriptions", "user_groups",
)
FORBIDDEN = {"payments", "invoices", "billing_keys"}


def journal_path(path):
    return path.with_suffix(".reset.json")


def read_json(path):
    try:
        require(path.is_file() and not path.is_symlink(), "증거/상태 파일이 없거나 심볼릭 링크입니다.")
        value = json.loads(path.read_text(encoding="utf-8"))
        require(isinstance(value, dict), "증거/상태 파일은 JSON 객체여야 합니다.")
        return value
    except (ValueError, OSError) as error:
        raise SafetyError("증거/상태 파일을 읽을 수 없습니다. 원본과 권한을 확인하세요.") from error


def assert_no_pending_reset(path):
    pending = journal_path(path)
    if pending.exists():
        require(read_json(pending).get("phase") in {"COMPLETED", "ROLLED_BACK"},
                "미완료 reset 저널이 있습니다. reset --recover로 먼저 재검증하세요.")


def snapshot(rows):
    # bytes는 safety.normalized의 내용 기반 base64로 직렬화된다. shedlock에는 id가 없다.
    return digest({t: sorted(items, key=lambda r: str(r.get("id", r.get("name")))) for t, items in rows.items()})


def timestamp(value):
    try:
        result = datetime.fromisoformat(value)
        require(result.tzinfo is not None, "증거 시각에는 시간대가 필요합니다.")
        return result.astimezone(timezone.utc)
    except (TypeError, ValueError) as error:
        raise SafetyError("증거 시각 형식이 잘못되었습니다.") from error


def maintenance(db, args, target):
    require(bool(args.maintenance_file), "점검 wrapper의 --maintenance-file이 필요합니다.")
    proof = read_json(Path(args.maintenance_file))
    require(proof.get("version") == 2 and proof.get("binding") == target and
            proof.get("dataset") == DATASET and proof.get("tenant") == TENANT,
            "점검 증거의 대상이 다릅니다.")
    require(all(proof.get(key) is True for key in
                ("backend_stopped", "schedulers_stopped", "sse_closed", "deployment_lock", "backup_lock")),
            "BE/스케줄러/배포/백업 점검 조건이 충족되지 않았습니다.")
    started = timestamp(proof.get("started_at"))
    checked = timestamp(proof.get("checked_at"))
    now = datetime.now(timezone.utc)
    require(started <= checked <= now and now - checked <= timedelta(minutes=30),
            "최근 점검 증거가 미래이거나 30분을 초과했습니다.")
    if not args.recover:
        require(now - started <= timedelta(minutes=30), "신규 reset은 BE 종료 후 30분 이내여야 합니다.")
    backend = proof.get("backend")
    require(isinstance(backend, dict) and isinstance(backend.get("id"), str) and backend["id"] and
            timestamp(backend.get("started_at")) <= started and
            isinstance(backend.get("restart_count"), int) and backend["restart_count"] >= 0,
            "BE 실행 이력 증거가 잘못되었습니다.")
    require_process_privilege(db)
    others = query(db, "SELECT ID FROM information_schema.PROCESSLIST WHERE ID<>CONNECTION_ID() AND COMMAND<>'Daemon'")
    require(not others, "다른 DB 클라이언트가 연결되어 있습니다. 쓰기/백업/관리 연결을 중지하세요.")
    require(not query(db, "SELECT name FROM shedlock WHERE lock_until > CURRENT_TIMESTAMP(3)"),
            "아직 유효한 스케줄러 잠금이 있습니다.")
    return proof


def require_process_privilege(db):
    # 활성 역할의 유효 권한 확장은 지원하지 않는다. 직접 부여된 전역 권한만 허용한다.
    require(query(db, "SELECT CURRENT_ROLE() AS active_role")[0]["active_role"] == "NONE",
            "활성 MySQL 역할은 지원하지 않습니다. 직접 부여된 전역 PROCESS 권한을 사용하세요.")
    allowed = False
    for row in query(db, "SHOW GRANTS"):
        grant = str(next(iter(row.values())))
        # 권한 절을 *.* 범위에서 끝낸다. TO 이후 quoted 계정명은 절대 검색하지 않는다.
        match = re.match(r"\AGRANT ([A-Z_ ,]+) ON \*\.\* TO (?=[`'])", grant, re.ASCII)
        if match:
            privileges = {value.strip() for value in match[1].split(",")}
            allowed |= "PROCESS" in privileges or privileges == {"ALL PRIVILEGES"}
    require(allowed,
            "다른 DB 세션을 숨김 없이 검사할 전역 PROCESS 권한이 필요합니다.")


def sha256_file(path):
    require(path.is_file() and not path.is_symlink(), "백업 파일/로그가 없거나 심볼릭 링크입니다.")
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(block)
    return value.hexdigest()


def backup(args, target, proof):
    require(bool(args.backup_receipt), "--backup-receipt가 필요합니다.")
    receipt = read_json(Path(args.backup_receipt))
    require(receipt.get("version") == 1 and receipt.get("binding") == target and
            receipt.get("status") == "SUCCESS" and receipt.get("dump_exit_code") == 0 and
            receipt.get("age_exit_code") == 0, "백업 성공 기록/대상 DB가 일치하지 않습니다.")
    created = timestamp(receipt.get("created_at"))
    require(timestamp(proof["started_at"]) <= created <= datetime.now(timezone.utc) and
            datetime.now(timezone.utc) - created <= timedelta(minutes=30),
            "점검 시작 이후 30분 이내의 새 백업이 필요합니다.")
    artifact = Path(receipt.get("artifact", ""))
    log = Path(receipt.get("log_file", ""))
    require(artifact.is_absolute() and log.is_absolute() and artifact.suffix == ".age",
            "백업·로그는 절대 경로이며 백업은 .age여야 합니다.")
    require(sha256_file(artifact) == receipt.get("sha256") and sha256_file(log) == receipt.get("log_sha256"),
            "백업/성공 로그 SHA-256이 일치하지 않습니다.")
    with artifact.open("rb") as stream:
        header = stream.read(80)
    require(header.startswith((b"age-encryption.org/v1", b"-----BEGIN AGE ENCRYPTED FILE-----")),
            "age 암호화 파일 헤더가 아닙니다.")
    require("CALFIT_BACKUP_SUCCESS" in log.read_text(encoding="utf-8"), "백업 성공 로그 표식이 없습니다.")
    return digest(receipt)


def ownership(current, manifest, old_plan):
    require(len(manifest["order"]) == len(old_plan["nodes"]), "원본 상태 파일의 생성 행 수가 다릅니다.")
    require(len({(t, i) for t, i in manifest["order"]}) == len(manifest["order"]) and
            {t: len(rows) for t, rows in manifest["records"].items()} == report(old_plan)["counts"] and
            all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value)
                for rows in manifest["records"].values() for value in rows.values()),
            "원본 상태 파일의 ID/수량/지문 형식이 다릅니다.")
    keys, preserved = {}, {t: set() for t in current}
    indexed = {t: {r.get("id", r.get("name")): r for r in rows} for t, rows in current.items()}
    for node, (table, record_id) in zip(old_plan["nodes"], manifest["order"]):
        require(node["table"] == table, "원본 상태 파일의 생성 순서가 다릅니다.")
        if table in PRESERVE:
            row = indexed[table].get(record_id)
            require(row is not None and digest(row) == manifest["records"].get(table, {}).get(str(record_id)),
                    f"보존할 계정/Workspace/멤버십/기본 그룹이 변경·누락됐습니다: {table}")
            if table == "users":
                require(row["email"] == node["values"]["email"] and row["role"] == "MEMBER", "원본 시연 계정이 아닙니다.")
            keys[node["key"]] = record_id
            preserved[table].add(record_id)
    emails = {r["email"] for r in current["users"] if r["id"] in preserved["users"]}
    require(len(emails) == 20, "기존 시연 계정 20명이 필요합니다.")
    owned = {t: [r for r in rows if
                 (t == "users" and r["id"] in preserved["users"]) or
                 (t == "email_verification_tokens" and r["user_email"] in emails) or
                 r.get("tenant_id") == TENANT or r.get("workspace_id") == TENANT]
             for t, rows in current.items()}
    require(len(owned["workspace_members"]) == 20 and len(owned["workspaces"]) == 1, "계정 소유 관계/멤버십 수가 다릅니다.")
    for t in FORBIDDEN:
        require(not owned[t], f"결제 운영 데이터가 있어 reset할 수 없습니다: {t}")
    require(len(owned["subscriptions"]) == 1 and all(
        r["plan_type"] == "BUSINESS" and r["subscription_status"] == "TRIAL" and r["monthly_amount"] == 0
        for r in owned["subscriptions"]), "무료 시연 구독 조건이 아닙니다.")
    sets = {t: {r["id"] for r in rows} for t, rows in owned.items()}
    for t, rows in current.items():
        for row in rows:
            inside = row.get("id") in sets[t]
            if t == "users" and not inside:
                require(not row["email"].endswith(".16f608eec91d@example.invalid"), "미확인 시연 계정이 있습니다.")
            if t == "workspace_invitations" and not inside:
                require(row["email"] not in emails, "다른 Workspace가 시연 계정을 초대하고 있습니다.")
            for column, parent, value in references(t, row):
                if inside:
                    require(value in sets[parent], f"소유 관계 불명/다른 Workspace 참조: {t}.{column}")
                else:
                    require(value not in sets[parent], f"다른 Workspace/전역 행의 시연 역참조: {t}.{column}")
            if inside and t == "notifications" and row.get("target_id") is not None:
                require(row["target_type"] in TARGETS, "미확인 알림 대상 유형입니다.")
        for record_id in manifest["records"].get(t, {}):
            row = indexed[t].get(int(record_id))
            require(row is None or row["id"] in sets[t], f"원본 시연 행이 다른 소유자로 이동했습니다: {t}")
    deleting = {t: [r for r in rows if r["id"] not in preserved[t]] for t, rows in owned.items()}
    require(not any(rows for t, rows in deleting.items() if t not in DELETE_ORDER), "allowlist 밖 삭제 대상이 있습니다.")
    return owned, deleting, keys


def quota_check(plan):
    # 운영 기본값과 일치 여부를 테스트에서 Java enum 전체 28개와 대조한다.
    maxima = dict(recruitments=50, application_templates=30, schedule=500, interview_schedules=150,
                  meeting_room_reservations=200, announcement_boards=100, notifications=5000,
                  schedule_attendees=3000, interview_schedule_applicants=1500, interview_schedule_interviewers=1500,
                  recruitment_stages=500, recruitment_interviewers=500, recruitment_reference_teams=500,
                  recruitment_histories=2000, application_process_histories=5000, interview_schedule_histories=2000,
                  meeting_room_histories=2000, interview_responses=1000, applications=1000, applicants=1000,
                  application_files=1000, automation_events=1000, automation_rules=500, external_calendars=100,
                  external_event=1000, meeting_rooms=50, workspace_members=100, user_groups=100)
    counts = Counter(n["table"] for n in plan["nodes"])
    require(all(counts[t] <= limit for t, limit in maxima.items()), "재생성 계획이 운영 Quota를 초과합니다.")
    return maxima


def delete_rows(db, deleting, fail_after=None):
    number = 0
    for table in DELETE_ORDER:
        for row in deleting[table]:
            with db.cursor() as cursor:
                cursor.execute(f"DELETE FROM `{table}` WHERE id=%s", (row["id"],))
                require(cursor.rowcount == 1, "삭제 중 대상 행이 사라졌습니다.")
            number += 1
            if number == fail_after:
                raise SafetyError("격리 테스트용 삭제 실패")


def recover(db, path, journal, args, api, target, contract, proof):
    require(journal.get("version") == 1 and journal.get("binding") == target and
            journal.get("dataset") == DATASET and journal.get("tenant") == TENANT and
            journal.get("schema_digest") == digest(contract), "reset 저널 식별 정보가 다릅니다.")
    before, after = journal.get("before"), journal.get("after")
    require(isinstance(before, dict), "복구할 원본 manifest가 없습니다.")
    api.assert_manifest(before, DATASET, target, contract)
    if "backend" in journal:
        require(journal["backend"] == proof["backend"] and journal["backend_stopped_at"] == proof["started_at"],
                "reset 이후 BE 실행 이력이 변경됐습니다. 재시작하지 말고 수동 조사하세요.")
    else:
        # 이전 저널에는 실행 이력이 없다. 신뢰한 원본 파일 시각 이후 재종료한 BE는 거절한다.
        require(timestamp(proof["started_at"]).timestamp() <= journal_path(path).stat().st_mtime,
                "기존 저널 저장 이후 BE가 다시 종료됐습니다. 수동 조사하세요.")
    live_manifest = api.read_manifest(path, args, target, contract)
    value = snapshot(read_all(db, contract, lock=args.reset_apply))
    if after and value == journal.get("after_digest"):
        api.assert_manifest(after, DATASET, target, contract)
        require(digest(live_manifest) in {digest(before), digest(after)}, "상태 파일이 reset 전후 어느 쪽과도 다릅니다.")
        result, phase = after, "COMPLETED"
    else:
        require(value == journal.get("before_digest") and digest(live_manifest) == digest(before),
                "DB/상태 파일을 reset 전후로 식별할 수 없습니다. 백업과 저널로 수동 조사하세요.")
        result, phase = before, "ROLLED_BACK"
    db.rollback()
    if args.reset_apply:
        api.write_state(path, result)
        api.write_state(journal_path(path), dict(journal, phase=phase))
    return {"결과": "reset 복구 재검증", "DB_판정": phase, "상태_파일_복구": args.reset_apply}


def execute_reset(db, args, api):
    require(args.dataset == DATASET, "reset은 고정 coffininess-demo-v1 Dataset만 허용합니다.")
    require(args.expected_server_uuid and args.expected_db_name, "reset에는 예상 MySQL UUID/DB명이 필수입니다.")
    target = api.binding(db)
    api.check_target(args, target)
    contract = api.load_contract()
    schema_check(db, contract)
    query(db, "SET SESSION innodb_lock_wait_timeout=10")
    path = Path(args.state_dir).resolve() / (DATASET + ".json")
    if args.reset_apply:
        require(args.confirm_workspace == TENANT, "--confirm-workspace에 고정 시연 UUID를 다시 지정하세요.")
    db.rollback()
    name = "calfit-demo:" + TENANT
    require(query(db, "SELECT GET_LOCK(%s,0) AS ok", (name,))[0]["ok"] == 1, "같은 Dataset의 다른 작업이 실행 중입니다.")
    try:
        # dry-run은 상태 디렉터리/파일조차 생성하지 않는다. advisory lock만 사용한다.
        if not args.reset_apply:
            return preview_or_apply(db, args, api, target, contract, path)
        with api.local_lock(path):
            return preview_or_apply(db, args, api, target, contract, path)
    finally:
        db.rollback()
        query(db, "SELECT RELEASE_LOCK(%s)", (name,))


def preview_or_apply(db, args, api, target, contract, path):
    proof, backup_digest, blocked = None, None, []
    try:
        proof = maintenance(db, args, target)
        if not args.recover:
            backup_digest = backup(args, target, proof)
    except SafetyError as error:
        blocked.append(str(error))
    if args.reset_apply or args.recover:
        require(not blocked, "; ".join(blocked))
    db.rollback()
    if args.reset_apply:
        query(db, "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
        db.begin()
        # 기존 F-01과 동일하게 Workspace를 가장 먼저 잠근다. BE는 중지 상태여야 한다.
        query(db, "SELECT id FROM workspaces WHERE workspace_id=%s FOR UPDATE", (TENANT,))
        schema_check(db, contract)
    current = read_all(db, contract, lock=args.reset_apply)
    manifest = api.read_manifest(path, args, target, contract)
    require(manifest and manifest["phase"] == "APPLIED", "기존 APPLIED 상태 파일이 필요합니다. 기존 생성/정리 복구를 먼저 완료하세요.")
    pending = journal_path(path)
    if args.recover:
        require(pending.exists(), "복구할 reset 저널이 없습니다.")
        return recover(db, path, read_json(pending), args, api, target, contract, proof)
    assert_no_pending_reset(path)
    if pending.exists():
        previous = read_json(pending)
        expected = previous.get("after") if previous["phase"] == "COMPLETED" else previous.get("before")
        require(digest(manifest) == digest(expected), "완료된 reset 저널과 현재 상태 파일이 다릅니다. 원본을 조사하세요.")
    old_plan = api.plan_for(args, manifest)
    cutoff = freeze_as_of(args.as_of)
    plan = build(DATASET, parse_as_of(cutoff).date().isoformat(), cutoff)
    quota_check(plan)
    try:
        owned, deleting, keys = ownership(current, manifest, old_plan)
    except SafetyError as error:
        if args.reset_apply:
            raise
        return {"결과": "reset 사전 조회 차단", "실행_가능": False, "차단_사유": blocked + [str(error)],
                "dataset": DATASET, "tenant": TENANT, "접속_대상": target,
                "현재_테이블별_수량": {t: len(r) for t, r in current.items()}, "다른_Workspace_참조": str(error)}
    token = digest(dict(binding=target, tenant=TENANT, manifest=digest(manifest), current=snapshot(current),
                        as_of=plan["as_of"], backup=backup_digest,
                        maintenance=digest({k: v for k, v in proof.items() if k != "checked_at"} if proof else None)))
    if not args.reset_apply:
        db.rollback()
        return dict(결과="reset 사전 조회 · DB/상태 파일 변경 0건", 실행_가능=not blocked, 차단_사유=blocked,
                    접속_대상=target, 현재_테이블별_수량={t: len(r) for t, r in current.items()},
                    삭제_예정={t: len(r) for t, r in deleting.items() if r},
                    재생성_예정=dict(Counter(n["table"] for n in plan["nodes"] if n["key"] not in keys)),
                    보존_예정={t: len(current[t]) - len(deleting[t]) for t in current},
                    다른_Workspace_참조=False, 승인_지문=token if not blocked else None, **report(plan))
    require(args.as_of and args.approve_reset and secrets.compare_digest(args.approve_reset, token),
            "같은 --as-of의 dry-run 승인 지문이 필요합니다. 현재 DB/백업/점검/상태 파일로 다시 조회하세요.")
    # 해시는 순수 난수 비밀번호를 쓰는 applicants만 생성한다. users 비밀번호는 만지지 않는다.
    hashes = api.prepare_password_hashes(dict(plan, nodes=[n for n in plan["nodes"] if n["key"] not in keys]), {})
    journal = dict(version=1, dataset=DATASET, tenant=TENANT, binding=target, schema_digest=digest(contract),
                   operation_id=secrets.token_hex(16), phase="STARTED", before=manifest,
                   before_digest=snapshot(current), after=None, backup_digest=backup_digest,
                   backend=proof["backend"], backend_stopped_at=proof["started_at"])
    if pending.exists():
        previous = read_json(pending)
        operation = previous.get("operation_id", "")
        require(re.fullmatch(r"[0-9a-f]{32}", operation), "기존 reset 저널 ID가 잘못되었습니다.")
        archived = path.with_suffix(f".reset-{operation}.json")
        require(not archived.exists() or read_json(archived) == previous, "기존 reset 감사 저널이 다릅니다.")
        if not archived.exists():
            api.write_state(archived, previous)
    api.write_state(pending, journal)
    delete_rows(db, deleting)
    _, order = api.insert_plan(db, plan, hashes, existing_ids=keys)
    hashes.clear()
    after = dict(version=VERSION, plan_revision=PLAN_REVISION, as_of=plan["as_of"], dataset=DATASET,
                 tenant=TENANT, anchor=plan["anchor"], binding=target, schema_digest=digest(contract),
                 phase="APPLIED", order=order, records={"users": {str(i): "" for t, i in order if t == "users"}})
    new_rows = read_all(db, contract)
    new_owned = api.owned_rows(new_rows, after)
    api.validate_owned(new_owned, after)
    require({t: len(r) for t, r in new_owned.items() if r} == report(plan)["counts"], "reset 후 수량이 계획과 다릅니다.")
    # 전역/다른 Workspace 및 보존 행은 실제 값 전체로 비교한다.
    retained = {t: [r for r in rows if r not in deleting[t]] for t, rows in current.items()}
    inserted = {t: {i for table, i in order if table == t and i not in {r["id"] for r in retained[t]}} for t in new_rows}
    remaining = {t: [r for r in rows if r.get("id") not in inserted[t]] for t, rows in new_rows.items()}
    require(snapshot(retained) == snapshot(remaining), "보존 데이터 전체 스냅샷이 달라졌습니다.")
    after["records"] = fingerprints(new_owned)
    api.dashboard_queries(db, TENANT, plan["anchor"])
    maintenance(db, args, target)
    backup(args, target, proof)
    journal.update(phase="READY", after=after, after_digest=snapshot(new_rows))
    api.write_state(pending, journal)
    db.commit()
    api.write_state(path, after)
    api.write_state(pending, dict(journal, phase="COMPLETED"))
    return dict(결과="시연 도메인 데이터 reset 완료", 보존_행=len(keys),
                삭제_행=sum(map(len, deleting.values())), **report(plan))
