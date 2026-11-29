# CalFit 운영 시연용 데이터 생성기

2026-11-29 안전성 보완: 기존 운영 DB에 시연 워크스페이스를 추가하는 결정에 맞춰 잠금·대상 확인·서울 시각 처리를 개선했습니다. [최신 테스트 결과](PRODUCTION-SAFETY-RESULTS.md)와 [ARM64 운영 helper 절차](PRODUCTION-HELPER.md)를 참고하세요. 최초 MySQL 테스트 14개는 최신 25개 실행 결과로 보완됩니다. 공개 산출물의 구성과 재현 범위는 [공개 검증 보고서](PUBLICATION-RESULTS.md)에 정리했습니다. 내부 API·브라우저 보안 검증 자료는 공개 배포에 포함하지 않습니다.

독립 Python CLI로 가상 기업 **코피니스 (시연용)** 데이터를 생성합니다. Spring 초기화 코드, BE·FE 기능, CI/CD는 변경하지 않습니다. 이번 작업에서는 로컬 Docker에만 접속했으며 운영 접속·배포·커밋·푸시·PR 생성을 하지 않았습니다.

## 기준과 산출물

- BE: `615c4bfc9f4da5747dc09006ccd8cece2e5d403d`
- FE: `b4d33291f7796b78f386046e4321db4d172d662b`
- 제공 스키마: MySQL 8.4.13, 39개 테이블
- 원본 SHA256: `28456A45674D8AE0485D1606D507669C9B2C2423FB78E25903C85082280BC9B4`
- `schema-contract.json`: 원본에서 CREATE TABLE 39문만 추출한 계약. 원본 덤프의 제약 비활성화 SET문은 사용하지 않습니다.
- [분석 및 제약](ANALYSIS.md), [테이블별 수량](COUNTS.md), [테스트 결과](TEST-RESULTS.md)를 함께 확인하세요.

## 실행 준비

Python 3.11 이상과 MySQL 8.4.13이 필요합니다. Linux ARM64 Python helper에서 전체 생성/검증/정리를 로컬 에뮬레이션으로 확인했습니다. 실제 Oracle 호스트에서 실행은 미검증입니다.

아래 명령은 `deploy/oracle/demo` 디렉터리에서 실행합니다.

```bash
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
export DEMO_DB_HOST=127.0.0.1
export DEMO_DB_PORT=3306
export DEMO_DB_NAME=calfit_demo
export DEMO_DB_USER=calfit_demo_operator
```

Windows는 `py -3 -m venv .venv`와 `.venv\Scripts\python.exe`를 사용합니다. 환경변수는 PowerShell의 `$env:DEMO_DB_NAME='calfit_demo'` 형식으로 지정합니다.

DB 비밀번호와 두 대표 계정의 비밀번호는 실행 중 숨김 프롬프트로 입력합니다. 비밀번호를 명령행, 소스, SQL, 문서에 적지 마세요. 비대화형 실행은 비밀 관리 도구가 `DEMO_DB_PASSWORD`, `DEMO_HR_PASSWORD`, `DEMO_INTERVIEWER_PASSWORD`를 프로세스에 주입하도록 합니다. 대표 계정 비밀번호는 서로 달라야 하며 12자 이상, UTF-8 72바이트 이하여야 합니다. 입력 환경변수는 읽은 뒤 해당 Python 프로세스에서 제거합니다.

DB에는 해당 DB 범위의 SELECT, INSERT, DELETE가 필요합니다. 트리거·이벤트가 권한 때문에 숨겨지는 일을 막기 위해 같은 DB의 TRIGGER, EVENT 권한도 사전 검사합니다(직접 부여된 권한 기준). 생성기는 이 권한으로 트리거·이벤트를 생성하거나 변경하지 않습니다. 생성기는 UPDATE, DDL, 제약 해제, AUTO_INCREMENT 변경을 수행하지 않습니다. 테스트 런처만 새 빈 DB에 제공 스키마를 생성합니다. 루프백 이외 DB 호스트는 거부합니다. SSH 터널을 사용한다면 운영자는 터널의 실제 대상을 별도로 확인해야 합니다.

## 다섯 가지 명령

```bash
target=(--expected-server-uuid '<독립적으로 확인한 예상 server_uuid>' --expected-db-name 'calfit_demo')
.venv/bin/python demo.py precheck "${target[@]}"
.venv/bin/python demo.py dry-run "${target[@]}"
.venv/bin/python demo.py apply "${target[@]}"
.venv/bin/python demo.py verify "${target[@]}"
.venv/bin/python demo.py cleanup "${target[@]}"
```

기본 데이터셋은 `coffininess-demo-v1`입니다. `--dataset`으로 영문 소문자·숫자·하이픈 3~48자의 별도 식별자를 지정할 수 있습니다. 같은 데이터셋은 UUID와 이메일이 같으며 상태 파일이 있으면 재삽입하지 않습니다. 다른 식별자는 별도 기업을 생성하므로 중복 실행 방지 목적으로 식별자를 바꾸면 안 됩니다.

`apply`와 `cleanup`은 `--expected-server-uuid`와 `--expected-db-name`이 모두 필수입니다. 실제 대상과 일치하지 않으면 스키마 검사/대표 비밀번호 입력/전체 테이블 잠금 전에 중단합니다. 읽기 명령에서는 두 값을 함께 생략할 수 있으며 precheck/dry-run의 `접속_대상`을 확인할 수 있습니다. 운영 예상값은 신뢰할 수 있는 별도 기록과 대조해야 합니다.

`--anchor YYYY-MM-DD`는 생성 기준일입니다. 기본값은 서울 기준 실행일이며, 기존 데이터셋을 재실행하면 최초 기준일을 유지합니다. 면접·일정은 과거 3개월~미래 1개월에 배치합니다. 현재 주와 월의 일반 일정, 오늘의 일정, 최근 공지와 지원서가 표시됩니다. 주간 면접은 BE와 같은 일요일~토요일 기준입니다. 과거 날짜로 고정한 데이터셋은 실제 현재 화면에서 오래된 데이터로 보일 수 있습니다.

신규 생성은 대표 비밀번호 입력 후 실제 서울 시각을 `as_of`로 고정합니다. 선택적으로 `--as-of '2026-11-29T00:00:00+09:00'` 같은 시간대 포함 값을 지정할 수 있으나 실제 현재보다 미래이면 거부합니다. anchor도 snapshot보다 미래일 수 없습니다. 완료 면접의 종료와 생성/수정/지원 이력/응답/발생/알림/읽음 시각은 snapshot을 넘지 않습니다. 미래 확정 면접·일정 자체는 유지합니다. 최초 적용 후에는 상태 파일의 snapshot과 anchor를 재사용합니다. 기존 버전 상태 파일/행은 자동 수정하지 않습니다.

`precheck`와 `dry-run`은 데이터 변경 없이 스키마 전체, InnoDB, UNIQUE·FK 활성 상태, 엄격한 SQL 모드, 미검토 트리거·이벤트 부재, 워크스페이스 수, 이메일·테넌트 충돌을 확인합니다. AUTO_INCREMENT의 현재 카운터 차이는 허용하지만 생성 컬럼·인덱스·Enum·길이 등 DDL 차이는 거부합니다.

기본적으로 **기존 워크스페이스가 정확히 3개**여야 합니다. 새 격리 시연 DB처럼 의도적으로 다르다면 먼저 실제 수를 확인하고 `--expected-workspaces 0`처럼 명시합니다. 이것은 기존 워크스페이스를 생성·수정하는 옵션이 아닙니다.

`apply`와 정리 작업은 SERIALIZABLE 트랜잭션, 데이터셋 DB advisory lock, 로컬 상태 파일 잠금을 사용합니다. 검사와 실행 사이의 신규 논리 역참조를 막기 위해 39개 테이블의 행과 빈 범위를 잠급니다. **다른 테넌트 작업도 대기할 수 있으므로 짧은 점검 창에서 실행하세요.** 교착·잠금 시간 초과는 롤백 후 재실행합니다. 외래키가 없는 논리 관계도 검증합니다.

상태 파일은 두 잠금 획득 후 다시 읽고 검증한 값만 사용합니다. 신규 생성에 필요한 대표 비밀번호 입력과 120개 BCrypt 해시 계산은 FOR UPDATE 잠금 전에 끝냅니다. 기존 적용 상태의 재실행은 비밀번호를 요구하거나 재해시하지 않습니다. 테이블 스캔/쓰기/검증 구간의 잠금은 유지합니다.

## 정리와 명시적 승인

첫 `cleanup`은 삭제 예정 수량과 승인 토큰만 출력합니다. 삭제는 없습니다. 출력된 실제 수량을 검토한 운영자가 15분 안에 다음 명령을 직접 실행해야 합니다.

```bash
.venv/bin/python demo.py cleanup "${target[@]}" --approve '<사전 조회가 출력한 토큰>'
```

토큰은 데이터셋·서버 UUID·DB명·행 지문에 묶입니다. 실행 직전에 다시 검사하고, 생성 ID와 테넌트/이메일 조건을 모두 지정하여 삽입 역순으로 삭제합니다. 토큰을 모른 채 정리하거나 사전 조회 없이 정리할 수 없습니다.

다음 경우 삭제를 중단합니다.

- 시연 이후 사용자가 공지·지원서·일정 등 어떤 행이라도 추가한 경우
- 생성한 행이 수정 또는 누락된 경우(정상 스케줄러의 상태 변경도 포함)
- 다른 테넌트나 전역 테이블이 생성한 사용자·행을 새로 참조한 경우
- 신규 인증 토큰·초대·파일·결제·외부 연동 정보 등이 생긴 경우
- DB·스키마·상태 파일의 ID 집합이 달라진 경우

중단되면 행 지문을 임의로 갱신하거나 테넌트 조건 일괄 DELETE로 우회하지 마세요. 추가 데이터를 보존한 채 담당자가 차이를 조사해야 합니다. 자동 정리가 불가능한 상태도 기존 데이터 보호를 위한 정상적인 결과입니다.

## 상태 파일과 실패 복구

`.state/<dataset>.json`은 서버 UUID, DB명, 생성일, 새 계획 버전(`plan_revision=2`)과 서울 시각 `as_of`, 생성 순서, 실제 INSERT ID, 행별 SHA256을 기록합니다. 비밀번호·토큰·행 원문은 저장하지 않습니다. `.state`는 Git에서 제외하며 POSIX에서는 디렉터리 700/파일 600으로 생성합니다. Windows에서는 운영자가 해당 디렉터리 ACL을 계정 전용으로 설정하세요. 상태 파일은 임의 수정하지 말고 별도로 안전하게 보관해야 합니다. 새 버전 정보가 없는 기존 상태는 revision 1로 읽으며 자동 마이그레이션하지 않습니다.

1. INSERT 도중 오류: 전체 트랜잭션이 롤백됩니다. 같은 명령으로 다시 사전 점검합니다. 롤백으로 소비된 AUTO_INCREMENT 번호의 빈 구간은 복구하거나 재설정하지 않습니다.
2. `PREPARED`: COMMIT 직전에 fsync한 상태입니다. 모든 행이 남아 있으면 `verify` 후 `apply`가 삽입 없이 완료 상태를 복구합니다. 모든 행이 없으면 `precheck`가 롤백을 확인하고 `apply`가 `ABORTED`로 기록한 후 다시 생성합니다. 일부만 남아 있으면 중단합니다.
3. `DELETING`: 정리 COMMIT 직전 상태입니다. 행이 그대로면 `cleanup`으로 다시 사전 조회·승인합니다. 행이 모두 없으면 `cleanup`이 삭제 없이 `CLEANED` 상태를 복구합니다. 일부만 남아 있으면 중단합니다.
4. `.lock`이 남은 경우: 해당 프로세스가 종료됐는지와 DB advisory lock 해제를 운영자가 확인한 뒤 **그 데이터셋의 잠금 파일만** 제거하고 사전 점검합니다. 자동 강제 잠금 해제는 하지 않습니다.
5. 상태 파일 분실: 테넌트·이메일 충돌로 재생성을 거부합니다. 보관한 상태 파일을 복구하세요. 기존 테넌트를 소유권 추정으로 흡수하거나 삭제하지 않습니다.

## 시연 계정과 시나리오

`dry-run`, `apply`, `verify`의 `accounts`에 대표 HR·면접관 이메일이 출력됩니다. 기본 데이터셋의 정확한 주소는 [수량 보고서](COUNTS.md)에 있습니다. 두 계정 모두 `users.role=MEMBER`이며, 멤버십 역할만 각각 HR·INTERVIEWER입니다. 시스템 ADMIN은 없습니다.

- HR: 대시보드 → 채용 공고 10개 → 지원서 칸반 → 지원자 상세의 동기·경력 → 주간 면접 → 내 일정 → 회의실 → 공지 → 알림 순서로 시연합니다.
- 면접관: 자신 또는 소속 그룹/참조 그룹에 접근 가능한 채용 공고와 본인 캘린더를 확인합니다. 전 공고 열람은 HR 계정으로 시연합니다.
- 부서: 인사 3, 개발 7, 서비스기획 4, 디자인 3, 마케팅 3명입니다.
- 지원자 100명, 지원서 120개이며 같은 지원자/공고 조합은 중복되지 않습니다. 서류 검토·서류 합격·실무/최종 면접·처우 협의·최종 합격·불합격 단계와 연결 이력이 있습니다.
- 면접 30개는 완료 12, 취소 6, 확정 12개입니다. 면접관 두 명씩 총 60개의 파생 일정이 있으며 취소 면접 파생 12행은 DELETED입니다. 일반 일정 50개와 합쳐 `schedule`은 110행입니다. 예약 30행을 별도로 추가 생성한 예약처럼 중복 집계하지 않습니다.
- 나머지 직원과 지원자의 비밀번호는 별도 난수로 해시한 뒤 폐기합니다. 로그인 정보는 제공하지 않습니다. 첨부파일과 R2 메타데이터는 생성하지 않습니다.

## 외부 서비스와 수량 조정

생성기는 Spring 이벤트를 발행하지 않는 직접 SQL 트랜잭션을 사용합니다. HTTP·Google·Toss·R2·메일 SDK를 가져오거나 호출하지 않습니다. 알림 50개는 신규 테넌트의 신규 사용자만 수신 대상으로 저장합니다. 기존 사용자에게 SSE 이벤트도 발행하지 않습니다.

자동화 규칙은 실제 도메인의 삭제/비활성 상태인 `DELETED`로 5개 보관합니다. `enabled` 컬럼은 없습니다. ACTIVE 규칙만 조회·실행하므로 화면과 자동화 통계에는 0개로 표시됩니다. 자동화 이벤트는 만들지 않습니다.

구독은 기존 신규 Workspace 생성 방식과 동일한 `BUSINESS / TRIAL / monthly_amount=0` 한 행입니다. 월 결제 스케줄러는 ACTIVE ENTERPRISE만 조회하고 재시도는 실제 결제 행이 있어야 하므로 이 데이터셋은 결제 대상이 아닙니다. 빌링키·청구서·결제 승인·성공 이력은 모두 0행입니다. 시연 중 요금제를 유료 전환하거나 빌링키를 등록하지 않습니다.

`costs`는 tenant_id가 없는 **전역 서비스 운영 비용**이며 일반 HR의 채용 비용 테이블이 아닙니다. 기존 서비스 손익을 바꾸지 않기 위해 목표 20개를 **0개**로 조정합니다. 이 화면은 ADMIN 전용이므로 일반 시연 계정으로 비용 화면을 비어 있지 않게 만드는 것은 현재 도메인과 권한 정책에서 충족할 수 없습니다.

## 로컬 Docker 통합 테스트

PowerShell 7, Docker Desktop, Java 17, 위 Python 패키지 및 실제 BE와 같은 Spring security crypto 6.5.1/spring-jcl 6.2.8 jar를 준비합니다. jar는 BE의 Gradle dependency cache를 사용했습니다. 테스트가 비밀번호를 난수로 만들며 파일이나 로그에 남기지 않습니다.

```powershell
.\test-local.ps1 -Python '.\.venv\Scripts\python.exe' -CryptoJar '<spring-security-crypto-6.5.1.jar 절대 경로>' -JclJar '<spring-jcl-6.2.8.jar 절대 경로>'
```

전용 컨테이너 `calfit-demo-mysql8413`, DB `calfit_demo_test`, 루프백 포트 `33384`만 사용합니다. NAT 비활성 전용 네트워크를 만들고, Python 네트워크 감시로 외부 연결 시도도 실패시킵니다. Docker Desktop internal 네트워크는 게시 포트를 제거하므로 여기서는 NAT 비활성 bridge를 사용합니다. 이것만으로 호스트 전체의 네트워크를 격리한다고 가정하지 않습니다.

테스트 런처는 기존 컨테이너를 덮어쓰지 않습니다. 동일 테스트의 label이 있는 컨테이너만 `-UseExistingContainer`로 재사용할 수 있으며, 빈 스키마 또는 정확한 테스트 보존 fixture만 허용합니다. 운영 DB명/포트로는 실행되지 않습니다. 테스트의 schema CREATE와 시연 행 수정·오염 주입은 이 전용 DB에서만 실행합니다. FK/UNIQUE 검증을 끄지 않습니다.

테스트는 보존 대상 가상 워크스페이스 3개와 사용자·일정·전역 비용을 먼저 만들고, 생성/검증/승인 정리 후 모든 원래 행 지문이 동일한지 비교합니다. 결과는 Git에서 제외된 `test-results.local.json`에 저장합니다. 실패 시 `.state/integration-<server_uuid>/`를 보존하여 조사할 수 있습니다. 재현이 끝난 뒤 전용 컨테이너 label을 확인하고 그 컨테이너만 제거하세요. 전체 Docker prune 명령은 사용하지 않습니다.

ARM64 helper는 공개 파일만으로 준비할 수 있습니다. 이 디렉터리를 build context로 사용하며 이미지 준비 단계에는 고정 버전 Python 패키지를 다운로드할 수 있어야 합니다. Dockerfile별 ignore 규칙은 `requirements.txt`만 컨텍스트에 포함합니다. 내부 API 실행기나 Node 패키지는 필요하지 않습니다.

```powershell
docker build --platform linux/arm64 -f helper/Dockerfile -t calfit-demo-python:arm64 .
# 앞선 통합 테스트가 전용 MySQL에 보존 fixture만 남기고 종료된 상태에서 실행
.\test-arm64-helper.ps1 -Image 'calfit-demo-python:arm64'
```

ARM64 테스트도 난수 인증정보를 사용하며 apply/멱등 재실행/verify/승인 cleanup과 기존 행 지문 보존을 확인합니다. Oracle 네이티브 성능과 운영 계정 권한 검증을 대신하지 않습니다.

## Oracle 적용 절차 — 운영자가 나중에 수행할 작업

최신 [기존 DB용 ARM64 helper 절차](PRODUCTION-HELPER.md)를 사용합니다. 예상 서버 UUID/DB명을 명시하고 MySQL 컨테이너 네트워크 네임스페이스를 공유하므로 MySQL 호스트 포트를 열지 않습니다. 이번에는 실제 운영 명령을 실행하지 않았습니다. Oracle 실호스트/운영 규모 잠금 시간은 미검증입니다.

생성기는 공개 채용의 접근 정책을 변경하지 않습니다. 실제 데이터 삽입 전에 운영 담당자가 공개 노출과 신규 지원 허용 여부를 별도로 점검해야 합니다. 내부 보안 검증 자료와 접근제어 설계는 공개 배포 범위에서 제외하며, 이 문서는 운영 BE의 접근제어 적용 여부를 보증하지 않습니다.
