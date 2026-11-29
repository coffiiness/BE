"""스키마 계약, 논리 참조, 행 지문 및 보수적인 삭제 경계 검사."""
import base64
from collections import defaultdict
from datetime import date, datetime, timedelta
import hashlib
import json
import re


class SafetyError(RuntimeError):
    pass


HISTORICAL_FIELDS = ("created_at", "updated_at", "occurred_at", "responded_at", "read_at")


def validate_temporal(owned, cutoff):
    """새 데이터셋의 역사적 기록과 완료 면접은 저장한 서울 시각 snapshot을 넘지 않는다."""
    require(isinstance(cutoff, datetime) and cutoff.tzinfo is None, "시간 검증에는 서울 벽시계 시각이 필요합니다.")
    for table, rows in owned.items():
        for row in rows:
            for field in HISTORICAL_FIELDS:
                value = row.get(field)
                if isinstance(value, datetime):
                    require(value <= cutoff, f"미래의 과거 기록이 있습니다: {table}.{field}")
            for field in ("read_at", "responded_at", "occurred_at"):
                if row.get(field) is not None and row.get("created_at") is not None:
                    require(row["created_at"] <= row[field] <= row["updated_at"], f"발생/읽음/응답 시각 순서 불일치: {table}.{field}")
    for row in owned.get("interview_schedules", []):
        if row["interview_status"] == "COMPLETED":
            require(row["scheduled_at"] + timedelta(minutes=row["duration_minutes"]) <= cutoff,
                    "아직 종료되지 않은 미래 면접이 COMPLETED입니다.")


def require(condition, message):
    if not condition:
        raise SafetyError(message)


def normalized(value):
    if isinstance(value, bytes):
        return {"bytes": base64.b64encode(value).decode()}
    if isinstance(value, (datetime, date)):
        return value.isoformat()
    if isinstance(value, dict):
        return {k: normalized(v) for k, v in sorted(value.items())}
    if isinstance(value, (list, tuple)):
        return [normalized(v) for v in value]
    return value


def digest(value):
    return hashlib.sha256(json.dumps(normalized(value), ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def canonical_ddl(sql):
    sql = re.sub(r" AUTO_INCREMENT=\d+", "", sql)
    # MySQL SHOW CREATE는 서버 설정에 따라 동일 문자셋을 컬럼마다 명시한다.
    sql = sql.replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_", " COLLATE utf8mb4_")
    sql = re.sub(r"\s+", " ", sql.strip().rstrip(";"))
    return sql


def query(db, sql, args=()):
    with db.cursor() as cursor:
        cursor.execute(sql, args)
        return cursor.fetchall()


def schema_check(db, contract):
    version = query(db, "SELECT VERSION() AS version")[0]["version"]
    require(version.split("-")[0] == "8.4.13", "MySQL 8.4.13 서버만 지원합니다.")
    flags = query(db, "SELECT @@foreign_key_checks AS fk, @@unique_checks AS uq, @@sql_mode AS mode")[0]
    require(flags["fk"] == flags["uq"] == 1, "외래키/UNIQUE 검증이 비활성화되어 있습니다.")
    require("STRICT_TRANS_TABLES" in flags["mode"] or "STRICT_ALL_TABLES" in flags["mode"], "엄격한 SQL 모드가 필요합니다.")
    # 권한이 없으면 information_schema가 트리거/이벤트를 숨기므로 부재를 검증할 수 없다.
    database = query(db, "SELECT DATABASE() AS name")[0]["name"]
    metadata_privileges = set()
    for item in query(db, "SHOW GRANTS"):
        grant = next(iter(item.values())).upper()
        match = re.match(r"GRANT (.+) ON (.+) TO ", grant)
        if match and match[2].replace("`", "") in {"*.*", database.upper() + ".*"}:
            metadata_privileges.update(p.strip() for p in match[1].split(","))
    require("ALL PRIVILEGES" in metadata_privileges or {"TRIGGER", "EVENT"} <= metadata_privileges, "트리거/이벤트 부재를 확인할 메타데이터 권한(TRIGGER, EVENT)이 필요합니다.")
    tables = query(db, "SELECT TABLE_NAME AS name, ENGINE AS engine, TABLE_TYPE AS kind FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() ORDER BY TABLE_NAME")
    require({t["name"] for t in tables} == set(contract["tables"]), "39개 테이블 집합이 승인된 스키마와 다릅니다.")
    for table in tables:
        require(table["engine"] == "InnoDB" and table["kind"] == "BASE TABLE", "트랜잭션 불가능한 테이블/뷰가 있습니다.")
        live = query(db, f"SHOW CREATE TABLE `{table['name']}`")[0]["Create Table"]
        require(canonical_ddl(live) == canonical_ddl(contract["tables"][table["name"]]), f"스키마 계약 불일치: {table['name']}")
    triggers = query(db, "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE()")
    events = query(db, "SELECT EVENT_NAME FROM information_schema.EVENTS WHERE EVENT_SCHEMA=DATABASE()")
    require(not triggers and not events, "검토되지 않은 DB 트리거/이벤트가 있습니다.")
    return version


def read_all(db, contract, lock=False):
    # cleanup 때 전체 범위를 잠가 논리 FK가 없는 다른 테넌트의 신규 역참조도 방지한다.
    # 작은 시연 데이터와 별개로 기존 테이블을 스캔하므로 점검 창에서만 cleanup을 실행한다.
    return {table: query(db, f"SELECT * FROM `{table}`" + (" FOR UPDATE" if lock else "")) for table in sorted(contract["tables"])}


USER_COLUMNS = {"user_id", "actor_id", "created_by", "creator_id", "attendee_id", "recipient_user_id", "invited_by", "active_user_id"}
REFS = {
    "applicant_id": "applicants", "application_id": "applications",
    "template_id": "application_templates", "application_template_id": "application_templates",
    "recruitment_id": "recruitments", "recruitment_process_id": "recruitment_stages",
    "recruitment_stage_id": "recruitment_stages", "stage_id": "recruitment_stages",
    "from_recruitment_process_id": "recruitment_stages", "to_recruitment_process_id": "recruitment_stages",
    "interview_schedule_id": "interview_schedules", "meeting_room_id": "meeting_rooms",
    "room_id": "meeting_rooms", "reservation_id": "meeting_room_reservations",
    "meeting_room_resevation_id": "meeting_room_reservations", "schedule_id": "schedule",
    "group_id": "user_groups", "lead_group_id": "user_groups", "rule_id": "automation_rules",
    "subscription_id": "subscriptions", "invoice_id": "invoices", "external_calendar_id": "external_calendars",
}
TARGETS = {"ANNOUNCEMENT": "announcement_boards", "APPLICATION": "applications", "INTERVIEW_REQUEST": "interview_schedules", "INTERVIEW_SCHEDULE": "interview_schedules", "MEETING_ROOM_RESERVATION": "meeting_room_reservations", "SCHEDULE": "schedule"}


def references(table, row):
    for column, value in row.items():
        if value is None:
            continue
        target = "users" if column in USER_COLUMNS else REFS.get(column)
        if column == "target_id" and table == "notifications":
            target = TARGETS.get(row["target_type"])
        if target:
            yield column, target, value


def owned_rows(all_rows, manifest):
    tenant = manifest["tenant"]
    ids = set(manifest["records"].get("users", {}))
    return {table: [row for row in rows if row.get("tenant_id") == tenant or row.get("workspace_id") == tenant or (table == "users" and str(row["id"]) in ids)] for table, rows in all_rows.items()}


def fingerprints(rows):
    return {table: {str(row["id"]): digest(row) for row in items} for table, items in rows.items() if items}


def boundary_check(all_rows, manifest):
    owned = owned_rows(all_rows, manifest)
    require(fingerprints(owned) == manifest["records"], "생성 이후 추가/변경/누락된 행이 있습니다. 자동 정리를 중단합니다.")
    sets = {table: {row["id"] for row in rows} for table, rows in owned.items()}
    users = {row["email"] for row in owned["users"]}
    for table, rows in all_rows.items():
        for row in rows:
            if row in owned[table]:
                continue
            for _, target, value in references(table, row):
                require(value not in sets.get(target, set()), f"시연 밖 행이 시연 데이터를 참조합니다: {table}")
            require(not (table == "email_verification_tokens" and row["user_email"] in users), "시연 계정에 새 이메일 인증정보가 있습니다.")
            require(not (table == "workspace_invitations" and row["email"] in users), "시연 계정에 새 초대가 있습니다.")
    return owned


def validate(owned):
    indexed = {table: {row["id"]: row for row in rows} for table, rows in owned.items()}
    for table, rows in owned.items():
        for row in rows:
            if row.get("created_at") and row.get("updated_at"):
                require(row["created_at"] <= row["updated_at"], f"생성/수정 시각 역전: {table}")
            for column, target, value in references(table, row):
                require(value in indexed[target], f"테넌트/논리 참조 불일치: {table}.{column}")
    active = defaultdict(int)
    for row in owned["workspace_members"]:
        if row["status"] == "ACTIVE":
            active[row["user_id"]] += 1
            require(row["active_user_id"] == row["user_id"], "생성 컬럼 불일치")
    require(len(active) == 20 and all(n == 1 for n in active.values()), "계정당 ACTIVE 멤버십은 정확히 1개여야 합니다.")
    require(all(row["role"] == "MEMBER" for row in owned["users"]), "일반 계정에 ADMIN 권한이 있습니다.")
    pairs = set()
    for app in owned["applications"]:
        job = indexed["recruitments"][app["recruitment_id"]]
        require(app["template_id"] == job["application_template_id"], "지원서/공고 양식 불일치")
        stage = indexed["recruitment_stages"][app["recruitment_process_id"]]
        require(stage["recruitment_id"] == job["id"], "지원서/단계 공고 불일치")
        candidate = indexed["applicants"][app["applicant_id"]]
        require(app["email"] == candidate["email"] and app["name"] == candidate["name"], "지원자 인적 사항 불일치")
        pair = app["applicant_id"], app["recruitment_id"]
        require(pair not in pairs, "중복 지원자/공고 조합")
        pairs.add(pair)
        fields = json.loads(indexed["application_templates"][app["template_id"]]["form_fields"])
        answers = json.loads(app["form_fields"])
        require(set(answers) == {"shortBio"} | {f["id"] for f in fields}, "양식/답변 구조 불일치")
        require(all(answers[f["id"]] for f in fields if f["required"]), "필수 답변 누락")
        history = sorted([h for h in owned["application_process_histories"] if h["application_id"] == app["id"]], key=lambda h: (h["created_at"], h["id"]))
        previous = None
        for h in history:
            require(h["from_recruitment_process_id"] == previous, "단계 이력 연결 불일치")
            dest = indexed["recruitment_stages"][h["to_recruitment_process_id"]]
            require(dest["recruitment_id"] == job["id"], "이력 단계의 공고 불일치")
            previous = dest["id"]
        require(previous == app["recruitment_process_id"], "최종 이력/현재 단계 불일치")
    for interview in owned["interview_schedules"]:
        job = interview["recruitment_id"]
        stage = indexed["recruitment_stages"][interview["recruitment_stage_id"]]
        require(stage["recruitment_id"] == job and stage["stage_type"] == "INTERVIEW", "면접 단계 불일치")
        applicants = [m["applicant_id"] for m in owned["interview_schedule_applicants"] if m["interview_schedule_id"] == interview["id"]]
        panel = [m["user_id"] for m in owned["interview_schedule_interviewers"] if m["interview_schedule_id"] == interview["id"]]
        require(len(applicants) == 1 and len(panel) == 2, "면접 참여자 누락/중복")
        require(indexed["meeting_rooms"][interview["meeting_room_id"]]["capacity"] >= len(applicants) + len(panel), "회의실 수용 인원 초과")
        require(all((p, job) in pairs for p in applicants), "면접 지원서 없음")
        require(all(any(a["applicant_id"] == p and a["recruitment_id"] == job and a["created_at"] <= interview["created_at"] for a in owned["applications"]) for p in applicants), "지원 전 면접 생성")
        require(all(any(m["user_id"] == u and m["recruitment_id"] == job for m in owned["recruitment_interviewers"]) for u in panel), "공고 면접관/면접 배정 불일치")
        rs = [r for r in owned["meeting_room_reservations"] if r["interview_schedule_id"] == interview["id"]]
        require(len(rs) == 1, "면접 예약은 정확히 1개여야 합니다.")
        reservation = rs[0]
        require(reservation["meeting_room_id"] == interview["meeting_room_id"] and reservation["start_datetime"] == interview["scheduled_at"] and reservation["end_datetime"] == interview["scheduled_at"] + timedelta(minutes=interview["duration_minutes"]), "면접/예약 시간 불일치")
        calendars = [s for s in owned["schedule"] if s["interview_schedule_id"] == interview["id"]]
        require({s["user_id"] for s in calendars} == set(panel), "면접관 캘린더 누락")
        for s in calendars:
            require(s["reservation_id"] == reservation["id"] and s["room_id"] == reservation["meeting_room_id"] and s["start_time"] == reservation["start_datetime"] and s["end_time"] == reservation["end_datetime"], "파생 일정/예약 불일치")
            require((s["status"] == "DELETED") == (interview["interview_status"] == "CANCELLED"), "취소 면접 캘린더 상태 불일치")
        expected = "EXPIRED" if interview["interview_status"] == "COMPLETED" else "DELETED" if interview["interview_status"] == "CANCELLED" else "RESERVED"
        require(reservation["reservation_status"] == expected, "면접/예약 상태 불일치")
        responses = [r for r in owned["interview_responses"] if r["interview_schedule_id"] == interview["id"]]
        require({r["user_id"] for r in responses} == set(panel), "면접관 응답 불일치")
    reservations = [r for r in owned["meeting_room_reservations"] if r["reservation_status"] != "DELETED"]
    for i, a in enumerate(reservations):
        for b in reservations[i + 1:]:
            require(not (a["meeting_room_id"] == b["meeting_room_id"] and a["start_datetime"] < b["end_datetime"] and b["start_datetime"] < a["end_datetime"]), "회의실 중복 예약")
    attendees = defaultdict(set)
    for row in owned["schedule_attendees"]:
        require(row["attendee_id"] not in attendees[row["schedule_id"]], "중복 일정 참석자")
        attendees[row["schedule_id"]].add(row["attendee_id"])
    busy = [s for s in owned["schedule"] if s["status"] == "ACTIVE" and int.from_bytes(s["is_busy"], "big")]
    for i, a in enumerate(busy):
        for b in busy[i + 1:]:
            people_a = {a["user_id"]} | attendees[a["id"]]
            people_b = {b["user_id"]} | attendees[b["id"]]
            require(not (people_a & people_b and a["start_time"] < b["end_time"] and b["start_time"] < a["end_time"]), "면접관/일정 참석자 시간 충돌")
    require(all(r["status"] == "DELETED" for r in owned["automation_rules"]), "활성 자동화 규칙이 있습니다.")
    for table in ["automation_events", "billing_keys", "payments", "invoices", "external_calendars", "external_event", "google_calendar_oauth_states", "application_files"]:
        require(not owned[table], f"금지된 외부 연동/실제 결제/허위 파일 데이터: {table}")
    require(all(s["plan_type"] == "BUSINESS" and s["subscription_status"] == "TRIAL" and s["monthly_amount"] == 0 for s in owned["subscriptions"]), "결제 안전 구독 조건 불일치")
    return {"논리_참조": "통과", "활성_멤버십": len(active), "회의실_충돌": 0, "참석자_충돌": 0, "외부_실행_대기행": 0}
