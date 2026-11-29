# 사전 분석 및 발견 사항

## 분석 기준

원본 BE·FE의 HEAD가 각각 요청한 운영 커밋과 일치하고 작업 중인 추적 파일이 없는 것을 확인했습니다. 원본을 수정하지 않고 `calfit-demo-worktree`와 `calfit-demo-fe-reference`의 detached worktree를 만들었습니다. 첨부 스키마 SHA256이 요청값과 일치함을 확인하고 39개 CREATE TABLE 전체의 컬럼·nullable·Enum·생성식·인덱스를 계약으로 추출했습니다.

기존 로컬 초기화기는 참고만 했으며 실행하지 않았습니다. 도메인의 실제 Entity/Repository/Service/Facade와 FE 조회 조건을 따라 직접 SQL로 같은 연관 관계를 구성했습니다. 임의의 application_status, enabled, tenant 비용 컬럼 등을 추가하지 않았습니다.

## 검토 대상과 구현 반영

| 영역 | 확인한 코드 | 반영 내용 |
|---|---|---|
| 초기화·fixture | DataInitializer, LocalInterviewDemoInitializer, ApplicationTemplateFixture, ApplicationFixture 및 도메인별 fixture 구조 | local 전용 초기화기는 사용하지 않음. 기존 사용자·ID 재사용 없음 |
| 인증 | SecurityConfig, UserService, UserEntity, JwtAuthenticationFilter | BCryptPasswordEncoder와 같은 2a/strength 10, 전원 MEMBER, 대표 계정 2개만 비밀번호 주입. login은 이메일 인증 토큰을 요구하지 않으므로 가짜 인증 성공 이력 없음 |
| 테넌트 | TenantContext, TenantIdentifierResolver, TenantInterceptor, MemberRepository, workspace_members DDL | UUID 기반 tenant_id, 계정당 ACTIVE 멤버십 한 개, 생성 active_user_id 직접 입력 없음 |
| 조직 | Workspace/Group/Member Entity·Repository·Service | 부서 5개와 3/7/4/3/3 인원, HR 3·면접관 17 |
| 채용 | RecruitmentService, RecruitmentFacade, RecruitmentReaderImpl, Recruitment/Stage/History/Interviewer Entity·Repository | DRAFT 2·OPEN 6·CLOSED 2. 서류/면접 진행은 공고 상태가 아니라 실제 stage_type과 지원서 단계로 표현 |
| 양식·지원 | ApplicationTemplateEntity, ApplicationService의 label/shortBio 파서, ApplicationRepository, 지원서 fixture | form_fields는 템플릿 배열(id/label/type/required)과 답변 객체(shortBio/motivation/experience)로 분리, 공고 양식 ID 일치 |
| 지원 이력 | ApplicationProcessHistory, stage 관계 및 상태 전환 경로 | 최초 NULL→DOCUMENT부터 현재 단계까지 연결, FAIL은 합격 단계 뒤에 억지로 통과시키지 않고 별도 분기 |
| 면접 | InterviewService/Validator/RepositoryImpl, InterviewSchedule·mapping·response·history Entity/Repository | 실제 CONFIRMED 생성 시 예약 1개 및 면접관별 일정 1개 생성 구조 반영. 취소 시 파생 일정 DELETED |
| 일정 | ScheduleService, ScheduleRepository, 일정/참석자 Entity | 소유자와 참석자 분리, 같은 사람 중복 참석 배제, busy 구간 충돌 검증, 종일은 익일 00시 종료·busy false |
| 회의실 | MeetingRoomReservationFacade/Service/Repository, 회의실/예약/이력 Entity | 5개 회의실, 수용 인원·시설 JSON·색상, 면접과 같은 시간의 예약 30개, 충돌 없음 |
| 공지·알림 | 공지 Entity/Service와 도메인별 NotificationEventHandler, NotificationSseService | 신규 사용자에게만 공지 알림 행 저장, Spring 이벤트와 SSE 발송 없음 |
| 자동화 | AutomationRuleService/Repository, AutomationEventExecutor, AutomationTemplateCode | 전용 enabled 컬럼 없음. DELETED 5개 + 실행 이벤트 0개. 비활성 규칙은 UI에 표시되지 않음 |
| 결제·구독 | SubscriptionEntity/ReaderImpl/Repository, PaymentScheduler/Service | 신규 기업과 동일한 무료 BUSINESS/TRIAL. 월 과금의 ACTIVE ENTERPRISE 및 실패 결제 재시도 조회에서 제외 |
| 일정 작업 | GoogleCalendarSyncScheduler, RecruitmentStatusScheduler, MeetingRoomReservationStatusScheduler, PaymentScheduler | Google 계정/토큰·결제·자동화 실행 행 없음. 공고·예약 스케줄러의 정상 상태 변화는 지문 차이로 정리 중단 가능 |
| 통계 | ReportFacade, Admin DashboardService, 단계별/공고별/월별/면접 상태 집계 Repository | OPEN/ACTIVE, 최근 created_at, PASS/FAIL/INTERVIEW 단계, 실제 interview_status로 집계 가능하게 구성 |
| 공개 채용 | 기존 공개 채용 정책 | 생성기는 접근 정책을 변경하지 않음. 운영 적용 전 별도 정책 점검 필요 |

## FE 조회 조건

`DashboardView.vue`는 공고 목록을 `page=0,size=100`으로 받고 `status === OPEN`을 집계합니다. 주간 면접 API는 오늘을 전달하고 BE는 일요일~토요일로 자릅니다. 일정은 로그인 사용자가 소유하거나 참석한 기간별 일정이므로 대표 HR 소유·참석 일정과 대표 면접관의 개인 일정을 구성했습니다. 공지는 ACTIVE이며 고정 여부로 정렬됩니다.

`recruitment.js`, `applicationBoard.js`, `applicants.js`, `applicationTemplate.js`, `interview.js`, `schedule.js`, `meetingRoom.js`, `notification.js`, `report.js`, `payment.js`, `admin.js`의 요청 경로와 해당 화면의 상태 해석을 확인했습니다. 지원자 상세는 `shortBio`와 질문별 label/value를 읽으며 CareersApply는 답변 객체를 전송합니다. 템플릿의 질문 배열과 지원서 답변 키를 일치시켰습니다. 예약 달력은 취소 예약과 취소 면접 파생 일정의 상태를 구분합니다.

일반 HR 대시보드와 관리자 손익 대시보드는 다릅니다. `costs`는 테넌트 기반 채용 지출이 아니라 전역 운영 비용이고 `/admin/costs`는 ADMIN 전용입니다. 이 때문에 비용 20개 삽입과 일반 계정 비용 화면 시연은 제외했습니다. 자동화 보고서도 안전 정책 때문에 활성 규칙·실행 이력이 0입니다.

## 발견한 제약 및 별도 개선 후보

1. **공개 채용 정책 별도 점검:** 생성기는 데이터 구성만 담당합니다. 운영 적용 전 공개 노출·지원 허용 정책을 별도로 점검해야 하며, 내부 API 보안 검증 자료는 공개 배포에서 제외합니다.
2. **prod DDL 기본값 차이:** 요청에는 운영 validate가 명시되어 있으나 기준 소스 `storage/db-core/src/main/resources/db-core.yml`의 prod 섹션은 update입니다. 운영 환경의 override가 무엇인지는 접속하지 않아 확인하지 않았습니다. 격리 API 실행에는 validate 명시가 필요합니다. 이번 작업에서 설정을 고치지 않았습니다.
3. **비활성 자동화 UI 부재:** disabled 플래그가 없고 소프트 삭제만 있습니다. 5개 보관과 동시에 UI에서 비활성 규칙 표시를 만족할 수 없습니다.
4. **채용 비용 도메인 부재:** tenant 비용 관계를 안전하게 만들 수 없습니다. 전역 비용 20개를 가상 채용 비용으로 위장하지 않았습니다.
5. **실제 파일 없음:** R2 파일 없는 상태에서 첨부파일 UI까지 채울 수 없습니다. application_files는 0개입니다.
6. **정상 시연 후 정리 제한:** 스케줄러/사용자가 행을 수정하면 보수적인 정리는 거부됩니다. 자동으로 변화를 흡수하는 manifest 갱신 기능을 의도적으로 두지 않았습니다.
7. **실제 API 미검증:** 기준 저장소의 품질 게이트가 Eclipse Adoptium 17.0.21.1+2를 강제하지만 로컬 기본 Java는 ojdkbuild 17.0.3+6입니다. 정상 bootJar 빌드가 verifyQualityRuntime에서 실패했습니다. 품질 게이트를 고치거나 우회하지 않았고 prod API 실행 성공을 주장하지 않습니다.

## 생성기 안전 경계

apply는 기존 행을 UPDATE/DELETE하지 않습니다. 생성 ID는 DB lastrowid로 수집하며 MAX(id) 추정·명시 ID 삽입·AUTO_INCREMENT 변경을 하지 않습니다. cleanup만 사전 조회·명시적 승인 뒤 생성 행을 삭제합니다. 실제 FK가 선언되지 않은 관계도 모두 동일한 시연 데이터셋 안에서 연결되는지 검사합니다. 정리 시 39개 테이블을 스캔하여 외부 테넌트의 역참조와 신규 인증·초대를 탐지합니다.

생성 SQL은 외부 이벤트를 발행하지 않습니다. 이후 현재 코드의 과금/Google/자동화 작업이 이 시연 데이터를 외부 실행 대상으로 선택하지 않도록 입력 행 자체를 만들지 않았습니다. BE 스케줄러를 실제로 장시간 실행하며 외부 송신 0건을 관측한 것은 아니며, 이 부분은 정적 분석으로 확인한 경계입니다.
