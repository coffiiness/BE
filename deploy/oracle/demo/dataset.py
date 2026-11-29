"""운영 커밋의 실제 컬럼/Enum/양식에 맞춘 순수 생성 계획. DB/외부 API 호출 없음."""
from collections import Counter
from datetime import date, datetime, time, timedelta, timezone
import calendar
import uuid
from safety import HISTORICAL_FIELDS, require

VERSION = 1
PLAN_REVISION = 2
SEOUL = timezone(timedelta(hours=9))
GROUPS = [("인사팀", 3), ("개발팀", 7), ("서비스기획팀", 4), ("디자인팀", 3), ("마케팅팀", 3)]
COLORS = ["#10B981", "#3B82F6", "#F59E0B", "#EC4899", "#8B5CF6"]
JOBS = ["백엔드 개발자", "프론트엔드 개발자", "클라우드 엔지니어", "정보보안 담당자", "DevOps 엔지니어", "데이터 엔지니어", "UI/UX 디자이너", "서비스 기획자", "HR 매니저", "디지털 마케팅 담당자"]
STAGES = [("서류 검토 대기", "DOCUMENT"), ("서류 합격", "DOCUMENT"), ("실무 면접", "INTERVIEW"), ("최종 면접", "INTERVIEW"), ("처우 협의", "OFFER"), ("최종 합격", "PASS"), ("불합격", "FAIL")]
SURNAMES = ["김", "이", "박", "최", "정", "강", "조", "윤", "장", "임"]
GIVEN = ["서준", "하윤", "도윤", "지우", "서연", "시우", "수빈", "예린", "민재", "지안"]
PAST_OFFSETS = [-80, -65, -50, -35, -21, -14, -7, -4, -3, -2, -1, 0]


def ref(key):
    return ("ref", key)


def shift_month(day, months):
    number = day.year * 12 + day.month - 1 + months
    year, month = divmod(number, 12)
    return date(year, month + 1, min(day.day, calendar.monthrange(year, month + 1)[1]))


def identity(dataset):
    tenant = str(uuid.uuid5(uuid.NAMESPACE_URL, "calfit-demo/v1/" + dataset))
    tag = tenant.replace("-", "")[:12]
    return tenant, tag


def now_seoul():
    return datetime.now(SEOUL)


def parse_as_of(value):
    result = datetime.fromisoformat(value) if isinstance(value, str) else value
    require(isinstance(result, datetime) and result.tzinfo is not None and result.utcoffset() is not None,
            "--as-of에는 시간대가 포함된 ISO 시각이 필요합니다.")
    return result.astimezone(SEOUL)


def freeze_as_of(value=None):
    current = now_seoul()
    result = current if value is None else parse_as_of(value)
    require(result <= current, "미래의 생성 기준 시각은 사용할 수 없습니다.")
    return result.isoformat()


def build(dataset, anchor, as_of=None, *, revision=PLAN_REVISION):
    require(revision in {1, PLAN_REVISION}, "지원하지 않는 생성 계획 버전입니다.")
    tenant, tag = identity(dataset)
    day = date.fromisoformat(anchor)
    # 명시된 snapshot은 순수 입력으로 사용한다. CLI는 freeze_as_of로 실제 현재 시각을 검사한다.
    cutoff = parse_as_of(as_of or freeze_as_of()).replace(tzinfo=None) if revision >= 2 else None
    if cutoff is not None:
        require(day <= cutoff.date(), "생성 기준일은 서울 기준 snapshot 날짜보다 미래일 수 없습니다.")
    oldest = shift_month(day, -3)
    latest = shift_month(day, 1)
    stamp = datetime.combine(oldest - timedelta(days=7), time(8))
    nodes = []
    offsets = PAST_OFFSETS + [2, 4, 6, 9, 15, 25] + [1, 1, 2, 3, 4, 5, 7, 10, 14, 21, 25, 28]
    interview_times = []
    for i, offset in enumerate(offsets):
        when = datetime.combine(max(oldest, min(latest, day + timedelta(days=offset))), time(9 + i % 4 * 2))
        # COMPLETED 12개를 유지하되, 실제 종료 시각이 snapshot보다 늦으면 전날 같은 시간으로 이동.
        if cutoff is not None and i < 12:
            while when + timedelta(minutes=60) > cutoff:
                when -= timedelta(days=1)
        interview_times.append(when)

    def add(table, key, **values):
        values = dict(created_at=stamp, updated_at=stamp, status="ACTIVE", **values)
        if table not in {"workspaces", "users", "subscriptions"}:
            values["tenant_id"] = tenant
        nodes.append(dict(table=table, key=key, values=values))
        return ref(key)

    add("workspaces", "workspace", workspace_id=tenant, name="코피니스 (시연용)", contact_phone="000-0000-0000", employee_scale="10-50")
    groups = [add("user_groups", f"group{i}", name=name, color=COLORS[i]) for i, (name, _) in enumerate(GROUPS)]
    users = []
    index = 0
    for g, (_, count) in enumerate(GROUPS):
        for _ in range(count):
            email = f"{'hr' if index == 0 else 'interviewer' if index == 3 else 'staff' + str(index + 1).zfill(2)}.{tag}@example.invalid"
            user = add("users", f"user{index}", email=email, name=SURNAMES[index % 10] + GIVEN[index // 10 + index % 10 if index // 10 + index % 10 < 10 else 0], password=("password", "hr" if index == 0 else "interviewer" if index == 3 else "random"), role="MEMBER")
            users.append(user)
            add("workspace_members", f"member{index}", user_id=user, group_id=groups[g], member_type="HR" if g == 0 else "INTERVIEWER")
            index += 1
    # 실제 Workspace 생성 경로와 같은 무료 BUSINESS TRIAL. 결제 대상 ACTIVE ENTERPRISE 아님.
    add("subscriptions", "subscription", workspace_id=tenant, plan_type="BUSINESS", subscription_status="TRIAL", monthly_amount=0, start_date=day, end_date=None, cancelled_at=None)
    templates = []
    for i, title in enumerate(["개발 직군 지원서", "인프라 직군 지원서", "디자인 지원서", "기획 지원서"]):
        fields = [dict(id="motivation", label="지원 동기", type="text", required=True, multiline=True, maxLength=1000, options=[]), dict(id="experience", label="관련 경력", type="text", required=True, multiline=True, maxLength=1000, options=[])]
        templates.append(add("application_templates", f"template{i}", name=title, gender="MALE", birth_date=datetime(2000, 1, 1), phone="000-0000-0000", email=f"tpl{i}.{tag}@example.invalid", form_fields=fields, is_default=1))
    jobs, stages, interviewers = [], [], []
    for i, title in enumerate(JOBS):
        state = "OPEN" if i < 6 else "CLOSED" if i < 8 else "DRAFT"
        start = oldest if i < 8 else day + timedelta(days=7)
        created_day = min(day - timedelta(days=2), start - timedelta(days=1))
        end = day + timedelta(days=14) if i < 6 else day - timedelta(days=3) if i < 8 else day + timedelta(days=28)
        group = 1 if i < 6 else 3 if i == 6 else 2 if i == 7 else 0 if i == 8 else 4
        career = ["EXPERIENCED", "NEW", "IRRELEVANT"][i % 3]
        job = add("recruitments", f"job{i}", application_template_id=templates[i % 4], career_type=career, contents="[시연 전용·실제 채용 아님] 가상 기업의 채용 관리 시나리오입니다. 실제 지원을 받지 않습니다.", creator_id=users[0], end_date=datetime.combine(end, time(23, 59)), lead_group_id=groups[group], max_experience_years=8 if career == "EXPERIENCED" else None, min_experience_years=2 if career == "EXPERIENCED" else None, recruitment_status=state, start_date=datetime.combine(start, time(9)), target_count=i % 3 + 1, title="[시연용·실제 채용 아님] " + title)
        jobs.append(job)
        stages.append([add("recruitment_stages", f"stage{i}_{s}", recruitment_id=job, stage_name=name, stage_step=s + 1, stage_type=kind) for s, (name, kind) in enumerate(STAGES)])
        panel = [users[3 + i % 17], users[3 + (i + 5) % 17]]
        interviewers.append(panel)
        for k, user in enumerate(panel):
            add("recruitment_interviewers", f"jobpanel{i}_{k}", recruitment_id=job, user_id=user)
        add("recruitment_reference_teams", f"refteam{i}", recruitment_id=job, group_id=groups[0 if group != 0 else 2])
        h = add("recruitment_histories", f"jobhistory{i}", recruitment_id=job, actor_id=users[0], stage_id=None, change_log={"title": title}, reason="가상 기업 시연 데이터 생성", action_type="RECRUITMENT_CREATED")
        nodes[-1]["values"].update(created_at=datetime.combine(created_day, time(9)), updated_at=datetime.combine(created_day, time(9)))
        if state != "DRAFT":
            add("recruitment_histories", f"jobopened{i}", recruitment_id=job, actor_id=users[0], stage_id=None, change_log={"status": "OPEN"}, reason="시연용 공고 게시", action_type="RECRUITMENT_OPENED")
            nodes[-1]["values"].update(created_at=datetime.combine(start, time(9)), updated_at=datetime.combine(start, time(9)))
        if state == "CLOSED":
            add("recruitment_histories", f"jobclosed{i}", recruitment_id=job, actor_id=users[0], stage_id=None, change_log={"status": "CLOSED"}, reason="시연용 채용 마감", action_type="RECRUITMENT_CLOSED")
            nodes[-1]["values"].update(created_at=datetime.combine(end, time(23, 59)), updated_at=datetime.combine(end, time(23, 59)))
        # 공고의 최초 생성일도 게시보다 앞서도록 구성.
        for node in nodes:
            if node["key"] == f"job{i}":
                node["values"]["created_at"] = datetime.combine(created_day, time(9))
    applicants = []
    for i in range(100):
        applicants.append(add("applicants", f"applicant{i}", email=f"candidate{i + 1:03d}.{tag}@example.invalid", name=SURNAMES[i // 10] + GIVEN[i % 10], password=("password", "random")))
    apps = []
    for i in range(120):
        person = i % 100
        job = (person + 3 * (i // 100)) % 8
        step = (4 + i % 2) if i < 12 else (2 + i % 2) if i < 30 else i % 7
        # 종료 공고에는 미래 면접을 두지 않는다. 앞 30개 면접 공고는 OPEN 6개만 사용.
        if i < 30:
            job = i % 6
        applied_day = day + timedelta(days=PAST_OFFSETS[i] - 7) if i < 12 else day - timedelta(days=40 if i < 30 else (i % 39 + 1))
        if job in {6, 7}:
            applied_day = min(applied_day, day - timedelta(days=5))
        applied = datetime.combine(applied_day, time(8))
        forms = dict(shortBio=f"{person % 9}년 경력의 가상 지원자 {SURNAMES[person // 10] + GIVEN[person % 10]}입니다. 협업 프로젝트 {person + 1}에서 문제를 분석하고 개선했습니다.", motivation=f"{JOBS[job]} 직무에서 사용자 경험과 서비스 안정성을 개선하고 싶습니다. 가상 사례 {i + 1}의 경험을 바탕으로 지원합니다.", experience=f"관련 경력 {person % 9}년, 프로젝트 {person + 1}에서 요구사항 분석과 팀 협업을 담당했습니다.")
        app = add("applications", f"application{i}", applicant_id=applicants[person], recruitment_id=jobs[job], recruitment_process_id=stages[job][step], template_id=templates[job % 4], birth_date=datetime(1990 + person % 12, 1 + person % 12, 1 + person % 27), email=f"candidate{person + 1:03d}.{tag}@example.invalid", name=SURNAMES[person // 10] + GIVEN[person % 10], gender="FEMALE" if person % 2 else "MALE", phone="000-0000-0000", form_fields=forms)
        nodes[-1]["values"].update(created_at=applied, updated_at=applied + timedelta(days=step))
        path = [0] if step == 0 else [0, 1, 6] if step == 6 else list(range(step + 1))
        previous = None
        last_transition = applied
        for k, stage in enumerate(path):
            add("application_process_histories", f"apphistory{i}_{k}", actor_id=users[0], application_id=app, from_recruitment_process_id=previous, to_recruitment_process_id=stages[job][stage])
            last_transition = applied + timedelta(days=k)
            if i < 12 and stage >= 4:
                last_transition = interview_times[i] + timedelta(hours=2 + stage - 4)
            nodes[-1]["values"].update(created_at=last_transition, updated_at=last_transition)
            previous = stages[job][stage]
        for node in nodes:
            if node["key"] == f"application{i}":
                node["values"]["updated_at"] = last_transition
        apps.append((app, person, job, step))
    rooms = []
    for i, (name, capacity) in enumerate([("대회의실", 16), ("중회의실", 10), ("소회의실 A", 4), ("소회의실 B", 4), ("화상회의실", 6)]):
        rooms.append(add("meeting_rooms", f"room{i}", name=name, capacity=capacity, color=COLORS[i], description="시연 전용 면접 및 부서 회의 공간", facilities=["WiFi", "화이트보드", "모니터"] + (["화상회의 장비"] if i == 4 else []), location=3 if i < 2 else 2))
        add("meeting_room_histories", f"roomhistory{i}", meeting_room_id=rooms[-1], meeting_room_resevation_id=None, actor_id=users[0], action_type="CREATED_ROOM", detail_json={"name": name}, occurred_at=stamp, reason="시연 회의실 생성")
    for i, offset in enumerate(offsets):
        first_node = len(nodes)
        _, person, job, _ = apps[i]
        when = interview_times[i]
        end = when + timedelta(minutes=60)
        state = "COMPLETED" if i < 12 else "CANCELLED" if i < 18 else "CONFIRMED"
        stage = 3 if i < 12 else 2 + i % 2
        interview = add("interview_schedules", f"interview{i}", duration_minutes=60, interview_status=state, meeting_room_id=rooms[i % 5], memo="[가상 면접] " + ("실무 역량 검토" if stage == 2 else "조직 협업 및 최종 논의"), recruitment_id=jobs[job], recruitment_stage_id=stages[job][stage], scheduled_at=when)
        reservation = add("meeting_room_reservations", f"reservation{i}", end_datetime=end, interview_schedule_id=interview, meeting_room_id=rooms[i % 5], reservation_status="EXPIRED" if state == "COMPLETED" else "DELETED" if state == "CANCELLED" else "RESERVED", start_datetime=when, user_id=users[0])
        add("interview_schedule_applicants", f"interviewcandidate{i}", applicant_id=applicants[person], interview_schedule_id=interview)
        for k, user in enumerate(interviewers[job]):
            add("interview_schedule_interviewers", f"interviewpanel{i}_{k}", interview_schedule_id=interview, user_id=user)
            add("interview_responses", f"response{i}_{k}", decline_reason="", interview_schedule_id=interview, responded_at=min(datetime.combine(day, time(8)), when - timedelta(days=2)), response_status="ACCEPTED", user_id=user)
            add("schedule", f"interviewcalendar{i}_{k}", description="시연 면접 일정", end_time=end, google_event_id=None, interview_schedule_id=interview, is_all_day=0, is_busy=1, reservation_id=reservation, room_id=rooms[i % 5], start_time=when, title=f"[시연] {JOBS[job]} {STAGES[stage][0]}", schedule_type="INTERVIEW", user_id=user)
            if state == "CANCELLED":
                nodes[-1]["values"]["status"] = "DELETED"
        add("interview_schedule_histories", f"interviewhistory{i}", created_by=users[0], event_data={"memo": "가상 면접 생성"}, event_type="CREATED", interview_schedule_id=interview)
        if state != "CONFIRMED":
            add("interview_schedule_histories", f"interviewstate{i}", created_by=users[0], event_data={"status": state}, event_type="STATUS_CHANGED", interview_schedule_id=interview)
        add("meeting_room_histories", f"reservationhistory{i}", meeting_room_id=rooms[i % 5], meeting_room_resevation_id=reservation, actor_id=users[0], action_type="RESERVED", detail_json={"memo": "가상 면접 예약"}, occurred_at=when - timedelta(days=2), reason="시연 면접 예약")
        created = min(datetime.combine(day - timedelta(days=3), time(8)), when - timedelta(days=3))
        for node in nodes[first_node:]:
            node["values"].update(created_at=created, updated_at=created)
            if node["key"] == f"interviewstate{i}":
                transition = when + timedelta(hours=1) if state == "COMPLETED" else datetime.combine(day, time(8))
                node["values"].update(created_at=transition, updated_at=transition)
            if node["table"] == "meeting_room_histories":
                node["values"]["occurred_at"] = created
    titles = ["서류 검토", "면접관 사전 회의", "주간 채용 회의", "개인 업무 계획", "부서 공유 회의", "채용 교육 자료 검토"]
    # 오전 면접과 충돌하지 않는 18시 이후의 일반 일정. 종일 일정은 is_busy=false.
    date_slots = Counter()
    for i in range(50):
        offset = i // 2 - 5 if i < 28 else -(i - 27) * 3 if i < 44 else (i - 43) * 4
        schedule_day = max(oldest, min(latest, day + timedelta(days=offset)))
        when = datetime.combine(schedule_day, time(18 + date_slots[schedule_day]))
        date_slots[schedule_day] += 1
        all_day = i % 10 == 0
        start = datetime.combine(when.date(), time()) if all_day else when
        end = start + (timedelta(days=1) if all_day else timedelta(minutes=45))
        owner = users[0] if i % 3 != 1 else users[3]
        schedule = add("schedule", f"general{i}", description="가상 기업의 " + titles[i % 6] + "입니다.", end_time=end, google_event_id=None, interview_schedule_id=None, is_all_day=int(all_day), is_busy=int(not all_day), reservation_id=None, room_id=None, start_time=start, title="[시연] " + titles[i % 6], schedule_type=["BUSINESS", "MEETING", "MEETING", "OTHERS", "MEETING", "BUSINESS"][i % 6], user_id=owner)
        if i % 6 != 3:
            for k, attendee in enumerate([users[3] if owner == users[0] else users[0], users[1]]):
                add("schedule_attendees", f"attendee{i}_{k}", attendee_id=attendee, schedule_id=schedule)
    announcements = []
    for i, title in enumerate(["시연 워크스페이스 안내", "이번 달 채용 진행 현황", "면접관 사전 준비 안내", "회의실 이용 수칙", "지원서 검토 기준", "개인정보 없는 가상 데이터 안내", "부서별 채용 협업 절차", "신규 입사자 온보딩 계획", "채용 회고 일정 안내", "자동화 규칙 비활성화 안내"]):
        announcements.append(add("announcement_boards", f"announcement{i}", title=title, content="[시연 전용] " + title + ". 모든 인물과 채용 정보는 가상이며 실제 채용이나 외부 발송은 수행하지 않습니다.", is_pinned=int(i < 2)))
        recent = datetime.combine(day - timedelta(days=i), time(8))
        nodes[-1]["values"].update(created_at=recent, updated_at=recent)
    for i in range(50):
        read = i % 3 == 0
        add("notifications", f"notification{i}", action_url="/announcements", content="가상 기업의 공지사항을 확인해 주세요.", is_read=int(read), read_at=stamp if read else None, recipient_user_id=users[0 if i < 25 else 3 if i < 40 else i % 20], target_id=announcements[i % 10], target_type="ANNOUNCEMENT", title="[시연] 사내 공지 안내", notification_type="ANNOUNCEMENT_CREATED")
        recent = datetime.combine(day - timedelta(days=i % 10), time(9))
        nodes[-1]["values"].update(created_at=recent, updated_at=recent, read_at=recent + timedelta(minutes=10) if read else None)
    for i in range(5):
        add("automation_rules", f"automation{i}", action_type="EMAIL", payload={"templateCode": "INTERVIEW_REQUEST"}, recruitment_id=jobs[i], recruitment_process_id=stages[i][2], trigger_type="ON_ENTER")
        nodes[-1]["values"]["status"] = "DELETED"
    for node in nodes:
        values = node["values"]
        if cutoff is not None:
            for field in HISTORICAL_FIELDS:
                if isinstance(values.get(field), datetime):
                    values[field] = min(values[field], cutoff)
            # 읽음/응답/발생 기록보다 updated_at이 앞서지 않도록 하되 snapshot 상한을 유지한다.
            values["updated_at"] = max(values[field] for field in HISTORICAL_FIELDS if isinstance(values.get(field), datetime))
        values["updated_at"] = max(values["created_at"], values["updated_at"])
    result = dict(version=VERSION, plan_revision=revision, dataset=dataset, tenant=tenant, tag=tag, anchor=anchor, nodes=nodes)
    if cutoff is not None:
        result["as_of"] = parse_as_of(as_of or cutoff.replace(tzinfo=SEOUL)).isoformat()
    return result


def report(plan):
    counts = dict(sorted(Counter(n["table"] for n in plan["nodes"]).items()))
    return dict(dataset=plan["dataset"], tenant=plan["tenant"], anchor=plan["anchor"], plan_revision=plan["plan_revision"], as_of=plan.get("as_of"), counts=counts, schedules={"일반": 50, "면접관별 파생": 60, "합계": 110, "취소 면접 파생 DELETED": 12}, adjustments=["costs: 목표 20 → 0. 테넌트 컬럼 없는 전역 운영 비용이며 일반 HR에게 조회 권한 없음.", "automation_rules: 5개 모두 DELETED. 비활성화 전용 컬럼이 없어 조회 화면에서는 숨겨짐."], accounts={"HR": f"hr.{plan['tag']}@example.invalid", "INTERVIEWER": f"interviewer.{plan['tag']}@example.invalid"})
