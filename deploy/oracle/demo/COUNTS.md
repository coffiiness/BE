# 테이블별 생성 수량 보고서

기준 데이터셋: `coffininess-demo-v1`, 생성 기준일: 2026-11-28. 실제 통합 테스트의 삽입 수량과 같은 생성 계획입니다. 원래 데이터의 수량을 포함하지 않습니다.

2026-11-29 시간 안전성 보완 후에도 아래 수량, 기본 워크스페이스 UUID와 대표 이메일은 동일합니다. 새 데이터는 서울 시각 snapshot을 상태에 고정하며, 아직 종료되지 않은 완료 면접은 과거로 이동합니다. 기존 적용 행은 수정하지 않습니다. [최신 결과](PRODUCTION-SAFETY-RESULTS.md)를 참고하세요.

| 테이블 | 신규 행 수 |
|---|---:|
| `announcement_boards` | 10 |
| `applicants` | 100 |
| `application_files` | 0 |
| `application_process_histories` | 439 |
| `application_templates` | 4 |
| `applications` | 120 |
| `automation_events` | 0 |
| `automation_rules` | 5 |
| `billing_keys` | 0 |
| `costs` | 0 |
| `email_verification_tokens` | 0 |
| `external_calendars` | 0 |
| `external_event` | 0 |
| `google_calendar_oauth_states` | 0 |
| `interview_responses` | 60 |
| `interview_schedule_applicants` | 30 |
| `interview_schedule_histories` | 48 |
| `interview_schedule_interviewers` | 60 |
| `interview_schedules` | 30 |
| `invoices` | 0 |
| `meeting_room_histories` | 35 |
| `meeting_room_reservations` | 30 |
| `meeting_rooms` | 5 |
| `notifications` | 50 |
| `payments` | 0 |
| `recruitment_histories` | 20 |
| `recruitment_interviewers` | 20 |
| `recruitment_reference_teams` | 10 |
| `recruitment_stages` | 70 |
| `recruitments` | 10 |
| `schedule` | 110 |
| `schedule_attendees` | 84 |
| `shedlock` | 0 |
| `subscriptions` | 1 |
| `user_groups` | 5 |
| `users` | 20 |
| `workspace_invitations` | 0 |
| `workspace_members` | 20 |
| `workspaces` | 1 |
| **합계** | **1397** |

## 수량 기준

- 신규 워크스페이스 1개, 사용자·멤버십 각각 20개, 그룹 5개입니다.
- 일반 일정 50개 + 면접 30개 × 면접관 2명 = `schedule` 110행입니다. 이 중 취소 면접 파생 12행은 DELETED여서 ACTIVE 일정은 98행입니다.
- 회의실 예약 30행은 면접당 1개씩이며, 완료 12개 EXPIRED·취소 6개 DELETED·확정 12개 RESERVED입니다. 별도 일반 회의실 예약을 중복 생성하지 않습니다.
- 면접은 완료 12개·취소 6개·확정 12개이고 응답은 면접관 60명분 ACCEPTED입니다.
- 공고는 OPEN 6개·CLOSED 2개·DRAFT 2개입니다. 모든 공고에 실제 단계 7개를 연결합니다.
- 자동화 규칙 5개는 모두 DELETED이며 활성 규칙·실행 이벤트 통계는 0입니다.
- costs는 목표 20개에서 0개로 조정했습니다. 전역 운영 비용이며 테넌트 연결과 일반 HR 권한이 없습니다.
- 무료 BUSINESS/TRIAL 구독 1행을 추가하고 청구서·결제·빌링키는 만들지 않습니다.
- 파일 메타데이터·Google 연동·OAuth·초대·이메일 인증 토큰은 생성하지 않습니다.

## 대표 시연 계정

- HR: `hr.16f608eec91d@example.invalid`
- 면접관: `interviewer.16f608eec91d@example.invalid`
- 워크스페이스 ID: `16f608ee-c91d-5ff1-a788-da19ef49d81b`
- 두 계정의 비밀번호는 apply 때 각각 안전하게 입력합니다. 보고서·로그·소스에는 저장하지 않습니다.
- 나머지 18개 직원 계정과 지원자는 서로 다른 난수 비밀번호를 해시한 후 폐기합니다.
- 모든 직원은 시스템 MEMBER이며 HR 3명·INTERVIEWER 17명의 워크스페이스 역할만 가집니다.
