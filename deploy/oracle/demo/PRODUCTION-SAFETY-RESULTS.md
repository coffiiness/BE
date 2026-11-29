# 생성기 운영 적용 안전성 보완 및 검증 결과

검증일: **2026-11-29, Asia/Seoul**. 기존 Oracle DB에 시연 워크스페이스를 추가하는 결정을 반영했습니다. 수정 범위는 독립 생성기와 테스트·문서입니다. 기존 BE·FE 기능, 품질 게이트, CI/CD, 운영 환경변수는 변경하지 않았습니다. 운영 접속/배포, Commit/Push/PR은 수행하지 않았습니다.

## 1. 비밀번호 입력·해시와 행 잠금

`demo.py`에서 비밀번호 준비와 INSERT를 분리했습니다. 신규 apply는 advisory/file 잠금 후 대표 비밀번호를 입력받고 모든 **120개 BCrypt(2a/strength 10)**를 미리 계산한 뒤 SERIALIZABLE/FOR UPDATE 구간으로 들어갑니다. INSERT에는 계산된 해시만 전달합니다. 대표 평문은 계산 직후 사전에서 제거하며 디스크/로그에 기록하지 않습니다. 기존 적용 데이터의 재실행에는 입력·해시가 없습니다.

실제 MySQL 통합 테스트에서 입력 완료 → 120회 해시 → 최초 `read_all(lock=True)` 순서를 검사했습니다. 입력 실패와 해시 실패 모두 테이블 잠금/INSERT 없이 끝나고 advisory/file 잠금이 해제되는 것도 확인했습니다. 기존 350번째 INSERT 실패의 전체 롤백 검사는 유지했습니다.

전체 39개 테이블의 행·빈 범위 잠금은 그대로 유지합니다. 실제 스캔·쓰기·참조 검증·저널 fsync/COMMIT 시간은 여전히 운영 작업을 지연시킬 수 있으며 운영 데이터 규모에서의 잠금 시간은 미검증입니다.

## 2. 잠금 이후 상태 파일 재조회

변경 명령은 잠금 전 manifest를 사용하지 않습니다. DB advisory lock과 로컬 파일 잠금을 모두 획득한 뒤 파일을 읽고 dataset/tenant/서버 UUID/DB/스키마/ID 집합/phase/시간 metadata를 검증합니다. PREPARED 롤백 복구도 이 최신 파일을 기준으로 처리합니다.

회귀 검사에서 잠금 경계에 CLEANED → 최신 APPLIED 파일 교체를 주입한 뒤 추가 삽입/비밀번호 요청 없이 종료했습니다. 잠금 후 DB binding 변조 파일은 행 잠금 전에 거부했습니다. 별도 MySQL 연결의 advisory 경합과 실제 `.lock` 경합도 거부했습니다.

## 3. 예상 server_uuid·DB명 강제 확인

`--expected-server-uuid`, `--expected-db-name`을 추가했습니다. apply/cleanup에는 둘 다 필수이며, 실제 `@@server_uuid`와 `DATABASE()`가 다르면 스키마 검사/대표 비밀번호/전체 테이블 잠금 전에 중단합니다. 한 쪽만 입력해도 거부합니다. 읽기 명령은 두 값이 선택 사항이고, precheck/dry-run에서 실제 binding을 출력합니다.

UUID 불일치, DB명 불일치, 일부/전체 핀 누락을 apply/cleanup 양쪽에서 확인했고 기존 데이터 지문은 변하지 않았습니다. 실제 운영 UUID/DB명은 제공되지 않았고 운영 접속도 하지 않았으므로 문서에는 승인 기록에서 채울 항목으로 명시했습니다. 실행 절차는 현재 연결의 값을 예상값에 자동 대입하지 않습니다.

## 4. 서울 현재 시각·결정성·기존 데이터 호환

신규 생성 계획은 timezone이 있는 서울 시각 `as_of`를 최초 입력 완료 후 고정하고 `plan_revision=2`와 함께 상태 파일에 저장합니다. 실제 현재보다 미래인 snapshot, 시간대 없는 snapshot, snapshot 날짜보다 미래인 anchor는 거부합니다.

아직 종료되지 않은 COMPLETED 면접은 종료가 snapshot 이하가 되는 전날 같은 시간으로 옮깁니다. 해당 예약/면접관 파생 일정/지원 단계 이력은 같은 계획에서 연결됩니다. 생성·수정·지원 이력·응답·발생·알림·읽음 시각을 snapshot 이하로 제한하고 생성 ≤ 읽음/응답/발생 ≤ 수정 순서를 맞춥니다. 미래의 CONFIRMED 면접·일반 일정·공고 마감 예정 시각은 유지합니다.

- 합계 **1,397행**과 테이블별 수량 유지
- 공고 10, 직원 20, 지원자 100, 지원서 120, 면접 30(완료 12/취소 6/확정 12), 일정 110 유지
- 기본 workspace UUID `16f608ee-c91d-5ff1-a788-da19ef49d81b`와 HR/면접관 이메일 유지
- 날짜가 지난 재실행도 최초 anchor/as_of 재사용, 기존 DB 행 지문 동일
- revision 정보가 없는 기존 상태 파일도 삽입/재해시/자동 마이그레이션 없이 인식
- 수정 전 소스와 revision 1 계획의 nodes SHA256이 2026-11-28/2026-11-29/2028-02-29 세 기준일에서 동일

시간 경계 검사는 자정, 08:59:59, 09:05, 15:30, 완료 종료 시각 16:00, 하루 끝, 연초/연말/월초/윤일의 **10개 snapshot**에서 전체 수량·논리 참조·회의실/참석자 충돌까지 확인했습니다. UTC로 표현한 동일 순간도 같은 계획 SHA256을 생성했습니다. 미래 이력/읽음/응답/발생/미종료 COMPLETED 주입은 검증기가 거부했습니다.

기존 APPLIED 행의 과거 시간 문제는 소급 수정하지 않습니다. 정상 시연으로 행이 추가/변경되거나 운영 스케줄러가 상태를 바꾸면 기존 fingerprint 기반 cleanup이 중단되는 동작도 유지합니다.

## 5. ARM64 Docker helper 실행 절차와 실측

[PRODUCTION-HELPER.md](PRODUCTION-HELPER.md)에 이미지 준비·신뢰할 예상 UUID/DB명·계정 전용 상태 경로·숨김 비밀번호 입력·다섯 명령·정리/복구 절차를 작성했습니다. `--network container:<MySQL>`을 사용하여 helper의 127.0.0.1:3306으로 접속하고, 운영 MySQL 호스트 포트/컨테이너/볼륨을 재구성하지 않습니다. 코드 read-only mount, 별도 상태 mount, read-only root filesystem과 권한 제한을 포함합니다.

이번에는 **로컬 Docker Desktop의 ARM64 에뮬레이션**에서 실제 helper를 실행했습니다.

| 항목 | 실제 결과 |
|---|---|
| Runtime | Linux/aarch64, Python 3.11.18 |
| helper image | `sha256:f415cb6cad824d78fb8fb8c7b96530c5c259d815b8e69f65d0886737a7da6bd5` |
| DB | 전용 MySQL 8.4.13 / calfit_demo_test |
| 접속 | `--network container:calfit-demo-mysql8413`, loopback 3306 |
| precheck/dry-run | 통과 |
| apply/재실행 | 1,397행 생성, 추가 삽입 0건 |
| verify | 참조·20 멤버십·회의실/참석자 충돌 0·외부 실행 대기행 0 |
| cleanup preview/승인 | 1,397행 삭제, 기존 행 지문 동일 |
| 최초 snapshot | `2026-11-29T01:36:45.861323+09:00` |

Oracle 네이티브 환경, 실제 운영 DB/계정 권한/여유 자원은 **미검증**입니다. 실제 helper 검사는 root 기본 UID를 사용했고, 문서의 운영자 UID/GID 및 Linux 상태 디렉터리 권한은 Oracle에서 실행하지 않았습니다. 로컬 MySQL 테스트용 포트 33384는 기존 전체 테스트의 전용 루프백 포트이며 운영 포트 개방을 뜻하지 않습니다.

## 6. 전체 MySQL 통합·회귀 테스트

**25개 실행, 25개 성공, 실패 0, 오류 0, 건너뜀 0; 30.742초.** 기존 14개를 모두 유지하고 새 회귀 11개를 추가했습니다. 독립 ARM64 왕복 검사는 이 25개와 별도로 통과했습니다. 원본 수량/통계와 ARM64 결과는 [JSON](PRODUCTION-SAFETY-RESULTS.json)에 저장했습니다.

| 범위 | 결과 |
|---|---|
| 기존 생성/멱등성/39개 스키마·참조/수량/SQL 대시보드 | 모두 통과 |
| 실제 Spring BCryptPasswordEncoder(6.5.1) | 두 대표 정답 true/오답 false 통과 |
| FK/UNIQUE 활성 및 실제 ACTIVE 멤버십 UNIQUE | 통과 |
| 부분 실패 롤백/PREPARED 복구 | 통과 |
| 승인 전 삭제 없음/잘못된 토큰 거부 | 통과 |
| 추가·변경 행/다른 테넌트 역참조 시 cleanup 거부 | 통과 |
| 기존 3개 기업·사용자·멤버십·일정·전역 비용 보존 | 생성/승인 정리 후 전체 원래 지문 동일 |
| 추가 보호 조건 | 1~4절에 기재한 잠금·상태·대상·시간·호환 회귀 통과 |
| 외부 연결/실제 결제/파일·연동 행 | Python 외부 socket 시도 0, 금지된 실행 행 0 |

재현 명령(로컬 전용):

```powershell
.\test-local.ps1 -Python '.\.venv\Scripts\python.exe' -CryptoJar '<Spring crypto 6.5.1 jar>' -JclJar '<spring-jcl 6.2.8 jar>'
# 앞 테스트가 3개 보존 fixture로 정상 정리된 상태에서 실행
.\test-arm64-helper.ps1 -Image '<사전 준비된 ARM64 Python helper 이미지>'
```

test-local은 MySQL 초기화용 임시 Unix socket 서버가 아닌 실제 TCP 127.0.0.1 준비 완료를 기다리도록 보완했습니다. 이 보고서는 생성기 검증 범위이며 BE/FE API 보안 검증 자료는 공개 배포에 포함하지 않습니다.

당시 검증 후 이번 전용 테스트 자원만 정리했으며 기존 자원은 보존했습니다. 아래 공개 분리 후 재검증은 별도 기록입니다.

## 7. 공개 배포 범위와 재검증

내부 API·브라우저 보안 검증 자료와 접근제어 설계는 저장소 외부에서 비공개로 보관합니다. 공개 문서는 해당 자료의 경로나 재현 절차를 제공하지 않습니다. 생성기는 공개 채용 접근 정책을 변경하지 않으며, 운영 적용 전 담당자의 별도 정책 점검이 필요합니다.

이 문서의 1~6절과 JSON은 안전성 보완 당시의 실행 기록입니다. 공개 자료 분리 및 AUTO_INCREMENT 카운터 제거 후의 최신 전체 테스트 결과는 [공개 검증 보고서](PUBLICATION-RESULTS.md)를 참고하세요. 스키마 비교 조건과 생성기 안전성 검사는 변경하지 않았습니다.
