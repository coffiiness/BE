# 운영자 전용 시연 데이터 reset

운영자가 나중에 수행할 절차다. 이 개발 작업에서는 운영 서버/DB, 실제 외부 서비스, 서비스 제어, Timer 등록을 실행하지 않는다. 공개 API/관리자 UI/빠른 로그인을 추가하지 않는다. 기존 생성·검증·cleanup은 그대로 사용하며 **변경된 행의 cleanup 삭제 거부를 우회하지 않는다.**

## 고정 대상과 보존 경계

- Dataset: `coffininess-demo-v1`만 허용
- Workspace: `16f608ee-c91d-5ff1-a788-da19ef49d81b` / 코피니스 (시연용)
- 상태: 기존 `${STATE}/coffininess-demo-v1.json`, `APPLIED` 필수. plan revision 1/2 모두 읽는다.
- 기존 Workspace 1행, users 20행, workspace_members 20행, 기본 user_groups 5행의 PK와 **모든 컬럼**을 보존한다. 비밀번호 입력·변경은 없다. 대표 HR/INTERVIEWER 이메일도 유지한다.
- 위 46개 보존 행이 기존 manifest 지문과 다르면 중단한다. 계정/역할/소속/기본 그룹 변경은 자동 복구 대상이 아니다. 다른 Workspace 소속·역참조나 미확인 시연 계정이 있어도 중단한다.
- 공고·지원자·지원서·이력·면접·예약·일정·공지·알림·비활성 자동화 및 로컬 외부 연동 메타데이터는 소유 검증 후 삭제한다. 평가자가 추가한 행, 변경된 행, Soft Delete 행을 모두 포함한다.
- 임시 이메일 인증 토큰은 기존 시연 사용자 이메일로 소유자를 확인한다. invitations/oauth state는 workspace_id, 나머지 자식은 tenant_id와 부모 참조 양쪽을 확인한다.
- 현재 계약의 39개 테이블에는 물리 FK가 없다. `safety.references`의 논리 참조 및 알림 target 유형도 검사한다. 다른 Workspace가 시연 행/계정/그룹을 참조하거나 시연 행이 외부 부모/사용자를 참조하면 변경 전에 중단한다. 미확인 테이블/뷰/DDL/trigger/event도 중단한다.
- `costs`, `shedlock`, 일반 사용자, 일반 Workspace 데이터는 전체 값 스냅샷으로 보존 검증한다. 실제 결제 `payments/invoices/billing_keys`가 시연 Workspace에 있거나 무료 BUSINESS TRIAL 구독 조건을 벗어나면 중단한다.
- R2 객체·결제·이메일·Google Calendar API는 호출하지 않는다. 로컬 연동 행 삭제는 외부 객체 삭제/결제 취소가 아니다. 실제 파일이 있다면 외부 잔존 객체는 별도 운영 검토 대상이다.

## 결과와 SQL 순서

기존 dataset.build를 재사용한다. `--as-of`의 Asia/Seoul 날짜를 기준으로 새 과거/미래 공고, 지원 이력, 면접·예약·일정 등을 생성한다. 기본 dry-run은 현재 서울 시각을 출력한다. apply에는 그 **동일한 --as-of**를 복사한다. 미래 snapshot은 거절한다.

기대 구성은 1,397행이다. 사용자 20(HR 3/INTERVIEWER 17), 공고 10, 지원자 100, 지원서 120, 양식 4, 일정 110, 면접 30, 회의실 5, 예약 30, 공지 10, 알림 50 등 기존 구성을 유지한다. 46행을 보존하고 1,351행을 재생성한다. 평가자 추가 행이 있으면 삭제 수는 달라진다. `quota_check`는 Java의 28개 기본 한도와 대조 테스트하며 새 계획이 모든 한도 이내인지 검사한다. **운영 override가 기본보다 낮다면 적용 전에 운영 설정과 출력 수량도 별도 대조한다.** 한도/BE 설정을 바꾸지 않는다.

삭제 allowlist와 정확한 순서는 `reset.DELETE_ORDER`다. 알림/자동화 이벤트/파일/처리 이력 → 면접 참가자·응답·이력 → 참석자·일정 → 예약 이력·예약·면접 → 지원서 → 공고 이력·면접관·참조 팀·단계·공고 → 양식·지원자·회의실·공지 → 외부 이벤트·캘린더·OAuth state → 초대·시연 인증 토큰·무료 구독·추가 그룹 순으로 삭제한다. 추가 그룹은 마지막에 삭제하며 기존 5개 그룹은 남긴다. 생성은 기존 dataset의 부모 선행 순서를 재사용하고 보존 노드만 실제 기존 ID로 연결한다.

도메인 PK는 DB AUTO_INCREMENT로 새로 받는다. 명시 PK 삽입, AUTO_INCREMENT 초기화, TRUNCATE, FK 해제, DDL이 reset 경로에 없다. 삭제와 생성 사이에 commit도 없다. 모든 테이블 스캔/범위 잠금은 작은 포트폴리오 DB의 점검 창을 전제로 한다.

## 반드시 먼저 수행할 운영 점검 (이번 개발에서 실행하지 않음)

1. 신뢰할 수 있는 기존 승인 기록에서 MySQL server UUID/DB명, 검토한 source/ARM64 helper 이미지 SHA-256, 상태 디렉터리 및 백업 설정을 확정한다. 현재 접속 값을 예상값에 자동 대입하지 않는다. `.env.prod`를 helper에 마운트하지 않는다.
2. 평가자에게 점검을 알리고 Cloudflare 경로를 점검 상태로 전환한다. 진행 중 변경 요청의 완료/실패를 확인한다.
3. 기존 `calfit-deploy.timer`와 **실제 설치된 백업 timer/service**를 중지하고 진행 중 배포/백업의 종료를 확인한다. 예: `sudo systemctl stop calfit-deploy.timer`; 서비스 이름은 실제 운영 기록으로 확인한다. 개발 도구가 Timer를 생성하거나 중지하지 않는다.
4. 운영자가 `docker compose --env-file .env.prod --env-file .env.image -f docker-compose.prod.yml stop -t 45 core-api`를 수행하고 프로세스 종료, SSE 연결 종료, 진행 중 DB 트랜잭션 정리를 확인한다. BE 안의 Scheduler도 함께 종료된다. DB는 종료하지 않는다. 외부 쓰기 도구도 모두 중지한다.
5. **이 시점 이후 즉시 새 백업**을 기존 검증된 절차로 생성한다. dump/age 성공 exit code, 완료 시각, 대상 UUID/DB, 암호화 파일 SHA-256, 성공 로그를 확인한다. 복호화·격리 DB 복원 검증을 권장한다. 파일 존재만으로 승인하지 않는다. 원격 R2 업로드/복원은 이 도구가 실행하지 않는다.
6. 백업 프로세스가 사용하는 실제 `flock` 파일을 확인한다. guard에 같은 경로를 전달해야 한다. 기존 백업이 공용 flock를 사용하지 않는다면 **reset 운영 적용을 보류**하고 운영 절차를 먼저 확정한다. 임의 빈 lock 파일로 대체하지 않는다. 배포 lock은 기존 `${ROOT}/.oracle-deploy/lock`이다.
7. 백업이 완료하고 **공용 lock을 해제했으며 service가 inactive인 것을 확인한 뒤** `reset_operator.py`를 실행한다. guard 안에서 같은 lock을 필요로 하는 백업을 시작하지 않는다. guard는 종료된 단일 `calfit-oracle/core-api`, 가동 중 동일 프로젝트 MySQL, inactive인 실제 systemd unit을 검사한다. guard가 획득한 배포·백업 flock의 같은 open-file-description을 독립 감독 프로세스가 fork로 상속한다. 인계 중 잠금을 풀거나 다른 inode로 바꾸지 않는다. 직접 운영 서비스 제어는 하지 않는다.

CLI는 신뢰한 운영자의 유지보수 증거를 검사하고, 전역 PROCESS 권한으로 다른 DB 클라이언트가 **한 개라도** 있으면 거절한다. 유효한 shedlock도 거절한다. MySQL healthcheck/수동 관리 세션도 거절될 수 있다. 숨겨진 세션을 놓치지 않도록 PROCESS 권한이 없으면 거절한다. 기존 DML/메타데이터 권한도 필요하다. 최상위 MySQL root 사용을 요구하지 않는다.

지원 권한은 운영자 계정에 **직접 부여된 전역 `PROCESS ON *.*` 또는 전역 `ALL PRIVILEGES ON *.*`**다. DB 단위 ALL은 충분하지 않다. SHOW GRANTS의 권한 절/전역 범위만 해석하고 quoted 계정명은 검색하지 않는다. 활성 역할은 보수적으로 거절하며 역할만 가진 계정은 지원하지 않는다. 비활성 역할이 있더라도 직접 전역 권한이 별도로 필요하다. CURRENT_ROLE/SHOW GRANTS 조회 실패나 판별 불능은 허용으로 바꾸지 않는다. 실제 설치된 계정·역할·메타데이터 권한은 운영 적용 전에 확인한다.

점검 증거 v2의 `started_at`은 **최초 점검 대상 BE 컨테이너의 실제 종료 시각**, `checked_at`은 **이번에 중지 상태를 확인한 시각**이다. 최근 확인은 30분 이내여야 하고 미래 시각은 거절한다. 신규 reset은 기존대로 BE 종료 후 30분 이내 및 종료 이후의 새 백업을 요구한다. recover는 오래된 종료 시각을 허용하지만 최근 재확인·대상·잠금·전체 DB digest 검사는 유지한다. checked_at만 갱신한 새 확인 때문에 dry-run 승인이 무효가 되지는 않지만 BE 실행 이력/종료 시각·DB·백업·manifest 등은 동일해야 한다. 이 증거는 guard가 실제 재확인해 발급하며 수동 시각 수정으로 갱신하지 않는다.

guard와 증거는 운영자 신뢰 경계다. Docker 권한을 가진 사람이 guard 밖에서 BE/배포/쓰기를 재시작하는 것을 방어하는 분산 잠금이 아니다. 점검 동안 임의 변경을 금지한다. 감독자는 helper 생성 직전에 BE 이력을 다시 대조한다. Python은 공통 Dataset advisory lock, 기존 로컬 `.lock`, SERIALIZABLE 및 Workspace 선행 잠금을 사용한다. 다른 쓰기가 없다는 전제에서 F-01의 Workspace → 도메인 순서를 유지하며 Hibernate callback을 호출하지 않는다.

## 백업 성공 기록 계약

기존 백업 파일 형식이 제공되지 않아 기존 백업 스크립트를 수정하거나 존재하지 않는 연동을 가정하지 않는다. 운영자가 기존 백업의 성공 기록으로 아래 작은 JSON을 작성·검토한다. 승인된 백업 디렉터리는 소유자 전용으로 관리하며 helper에 **읽기 전용 `/backup`**으로 마운트한다. 기록의 파일 경로는 그 마운트 기준이다.

```json
{
  "version": 1,
  "binding": {"server_uuid": "<승인 UUID>", "database_name": "<승인 DB>"},
  "status": "SUCCESS", "dump_exit_code": 0, "age_exit_code": 0,
  "created_at": "<실제 백업 완료 ISO 시각, 시간대 포함>",
  "artifact": "/backup/<실제 파일>.sql.age",
  "sha256": "<암호화 파일 SHA-256>",
  "log_file": "/backup/<비밀 없는 성공 로그>",
  "log_sha256": "<성공 로그 SHA-256>"
}
```

성공 로그에는 기존 백업의 성공을 검토한 뒤 `CALFIT_BACKUP_SUCCESS` 표식을 남긴다. 실패 로그에 표식을 추가해 성공으로 바꾸면 안 된다. CLI는 타깃, 성공 코드, BE 종료 이후/현재 30분 이내의 완료 시각, age 헤더, **파일·로그의 실제 SHA-256**을 다시 검사한다. 이는 신뢰한 백업 성공 기록과 무결성 검증이며 복호화 키 없는 도구가 복원 가능성을 증명하는 것은 아니다. 운영 restore drill이 별도로 필요하다. 매일 04:15 KST / 로컬 7일 / age / SHA-256 / 원격 R2 30일 정책은 변경하지 않는다.

## 명령 예시

기존 helper image 및 전달 source에 `reset.py`도 포함한다. `reset_operator.py`는 Oracle 호스트에서 실행한다. 모든 인자는 승인된 실제 값으로 채운다. DB 비밀번호는 helper의 getpass로 입력하며 명령/환경 파일/로그에 저장하지 않는다.

```bash
python3 /opt/calfit-demo/reset_operator.py \
  --root '<기존 BE root>' --source-dir /opt/calfit-demo --state-dir /opt/calfit-demo-state \
  --backup-dir '<기존 승인 백업 디렉터리>' --backup-receipt '<성공 기록 파일명>.json' \
  --backup-lock '<기존 백업 공용 flock 절대 경로>' \
  --backup-timer '<실제 백업>.timer' --backup-service '<실제 백업>.service' \
  --mysql-container '<기존 Oracle mysql 컨테이너>' --helper-image 'sha256:<검증한 ARM64 이미지 ID>' \
  --db-user '<운영자 DB 계정>' --expected-server-uuid '<승인 UUID>' --expected-db-name '<승인 DB>' \
  --dry-run
```

출력에서 Dataset/Workspace/DB, 현재 테이블별 수량, 삭제/재생성/보존 수량, 다른 Workspace 참조, 기대 수량, 차단 사유를 검토한다. 차단되면 CLI 종료 코드는 2이며 승인 지문을 발급하지 않는다. 기존 manifest/DB 행을 바꾸지 않는다. guard의 임시 점검 증거는 별도 임시 디렉터리에만 만들고 제거한다.

같은 공통 인자에 dry-run이 출력한 `--as-of '<as_of>' --approve-reset '<승인_지문>' --confirm-workspace 16f608ee-c91d-5ff1-a788-da19ef49d81b --apply`를 사용한다. 기본 명령은 dry-run이다. apply는 트랜잭션 안에서 schema/소유/현재 값/대상/Quota/증거를 다시 검사한다. DB/manifest/백업/점검/기준 시각이 달라지면 승인 지문은 무효다. 성공 전후 source/manifest/검증 로그를 비공개 변경 기록에 보존한다.

저수준 `demo.py reset`도 같은 인자를 지원하지만, 운영에서는 공용 host lock을 실제로 보유하는 guard를 사용한다. 수동 JSON 점검 증거만으로 운영 guard를 대체하지 않는다.

## 실패·프로세스 종료와 복구

`*.reset.json` 저널은 원본 manifest, DB 전체 digest, 작업 ID, 새 manifest/digest를 보존한다. 비밀번호 원문/Access Token은 기록하지 않는다. 저널·상태 파일은 기존 write_state의 임시 파일+fsync+replace+디렉터리 fsync로 저장한다.

- STARTED: 삭제 전에 원본 전체 digest를 디스크에 저장했다.
- READY: 삭제/생성/검증이 끝나고 새 manifest/digest를 **DB commit 전에** 저장했다.
- DB commit 후에만 기존 manifest를 새 APPLIED로 교체한다. 마지막에 COMPLETED로 저장한다.
- 중간 예외는 전체 물리 트랜잭션 rollback이다. 성공한 commit이 파일 실패 때문에 되돌아간 것으로 간주하지 않는다. 예외는 성공 출력으로 변환하지 않는다.
- 미완료 저널이 있으면 기존 apply/verify/cleanup도 먼저 복구를 요구한다. 완료 저널은 다음 reset 시 작업 ID별 별도 파일로 보존한다.

BE를 재시작하지 말고 같은 guard에 `--recover --dry-run`을 전달한다. 31분·2시간·24시간 장애 조사 후에도 새 guard가 실제 중지 상태를 재확인하면 복구할 수 있다. DB 전체 digest가 원본 또는 새 상태와 정확히 같은지 확인한다. `--recover --apply --confirm-workspace <고정 UUID>`는 파일만 복구해 COMPLETED 또는 ROLLED_BACK으로 표시하며 삭제·재생성을 다시 하지 않는다. 새 백업이 없어도 기존 저널을 재검증하지만 최근 확인/대상/schema/잠금 검사는 유지한다. 신규 저널에 저장한 컨테이너 ID/StartedAt/RestartCount/종료 시각이 달라지면 거절한다. 이 정보가 없는 이전 저널은 원본 저널 파일 시각 이후의 BE 재종료를 거절하고 전체 digest도 비교한다. 과거 저널의 이력 정보가 없으므로 그 이전 재가동까지 증명하지는 못한다. 원본 파일 시각을 바꾸지 않는다.

전체 DB digest에는 **일반 Workspace, costs, shedlock을 비롯한 전역 데이터도 포함**한다. 초기화 실패 후 이 값만 변경되어도 시연 행이 같다는 이유로 복구할 수 없다. 복구 판정 전에 BE 및 외부 쓰기 도구를 재개하지 않는다. 불일치 시 저널 삭제, digest/manifest/파일 시각의 임의 변경, DB 변경을 성공 상태에 맞추는 우회를 금지한다. 백업·저널을 보존해 별도 조사한다.

ROLLED_BACK은 reset 성공이 아니다. DB는 reset 시도 이전의 평가자가 수정한 데이터 그대로다. 저널 복구 후 새 dry-run과 명시적 apply로 초기화를 다시 승인한다.

프로세스를 강제 종료하면 `.lock`이 남을 수 있다. 기록된 PID와 helper 컨테이너가 종료됐고 `IS_FREE_LOCK('calfit-demo:16f608ee-c91d-5ff1-a788-da19ef49d81b')=1`임을 운영자가 확인한 뒤 **해당 상태 파일의 stale .lock 하나만** 수동 제거한다. 살아 있는 프로세스의 lock을 지우지 않는다. DB나 파일이 전후 어느 쪽과도 다르거나 기존 manifest가 손상됐으면 자동 복구하지 않는다. 백업·원본 저널을 보존하고 수동 조사한다. DB 전체 복원은 별도 점검·승인 작업이며 시연만 되돌린다는 목적으로 일반 데이터를 덮어쓰지 않는다.

guard만 종료됐다고 작업이 끝난 것은 아니다. 상태 디렉터리 `.reset-operator-*/supervisor.json`과 시작 시 출력에서 감독 PID/작업 ID/`calfit-demo-reset-<작업 ID>` 컨테이너 이름을 확인한다. 감독자는 별도 세션에서 같은 flock를 유지하며 SIGHUP/SIGINT/SIGTERM으로 잠금을 놓지 않는다. Docker CLI 반환만으로 완료 처리하지 않고 실제 컨테이너 종료를 조회한다. CLI 오류로 Helper가 살아 있으면 해당 작업 컨테이너를 중지하고 종료를 확인한다. daemon 조회 실패 시 잠금을 유지한 채 재확인하므로 운영자가 Docker 상태를 조사해야 한다. 진행 중 start 요청도 고려해, 정지/created 조회만으로 반환하지 않고 작업 label이 일치하는 자신의 컨테이너 제거와 daemon에서의 부재까지 확인한 뒤 임시 증거·잠금을 해제한다. 제거 실패 시에도 잠금을 유지한다. 감독 PID를 임의 SIGKILL하거나 공용 lock 파일을 삭제·교체하지 않는다. 감독자 자체가 비정상 종료됐다면 남은 작업 컨테이너를 먼저 확인·종료하고 DB 연결/트랜잭션 종료를 확인한 뒤 수동 복구한다. 기존 운영 서비스·컨테이너를 종료 대상으로 혼동하지 않는다.

기존 cleanup 후 새 apply로 Dataset을 완전히 다시 만들었다면 과거 완료 reset 저널과 현재 manifest가 달라질 수 있다. 정상 verify 및 변경 기록을 확인한 운영자만 과거 완료 저널을 별도 보관한다. 미완료 저널을 삭제해 우회하면 안 된다.

감독자만 강제 종료되고 guard가 살아 있으면 guard가 같은 잠금을 유지한 채 동일 작업 ID의 Helper 종료·제거·부재 확인을 인계받는다. guard와 감독자를 동시에 강제 종료하는 경우까지 자동 보장한다고 가정하지 않는다. 둘 다 사라졌다면 작업 컨테이너 및 DB 트랜잭션 종료를 먼저 확인하고 복구한다. 강제 종료로 남은 `.reset-operator-*` 정보는 이 확인과 저널 판정 이후 감사 자료로 보관·정리한다.

## JWT 및 재개

BE 재시작은 stateless JWT를 만료시키지 않는다. 사용자 PK/email/role/membership이 같으므로 미만료 HR/면접관 Access Token은 재시작 후에도 같은 사용자로 새 시연 데이터에 접근한다. 삭제한 객체의 PK를 재사용하지 않아 기존 ID 요청이 새 객체를 가리키지 않는다. 만료 토큰은 기존대로 401이다. 일반 계정과 토큰은 변경하지 않는다.

기존 Refresh Token은 서명/만료 상태가 유지되지만 role claim이 없어 protected API 인증에 사용할 수 없다. 현재 사용자 토큰 재발급 endpoint는 없다. 전체 서명키 교체나 인증 체계 개편을 하지 않는다. 향후 빠른 로그인은 현재 계정·역할로 새 토큰을 발급하고, 별도 시연 로그아웃이 꼭 필요해질 때만 per-demo token version/발급 기준 시각을 별도 설계한다.

reset 후 verify와 운영 검토가 끝난 뒤 운영자가 BE를 재시작하고 **기존 HR/면접관 비밀번호로 재로그인**, 기존 토큰/기능, 옛 객체 ID 접근 거절, 일반 데이터·공개 지원 차단을 점검한다. 그 뒤 Cloudflare 경로와 기존 배포/백업 Timer를 복원한다. 실패 상태에서 먼저 재시작하지 않는다.

## 자동 Timer는 향후 별도 작업

이번에는 수동 reset만 지원한다. 자동화를 결정하더라도 신규 Timer를 곧바로 설치하지 말고 점검 전환, 요청 drain, BE/SSE/스케줄러 종료, 배포/백업 공용 lock, 새 백업·restore drill, dry-run 승인, 저널 복구, 검증 실패 알림 및 서비스 재개 조건부터 확정한다. backup 04:15 및 배포 Timer와 겹치지 않는 점검 창이 필요하다. 자동 승인/저널 삭제/재시도로 실패를 숨기지 않는다.

## 개발 회귀 실행

신규 OS flock 검증은 Linux에서 실행한다. 기존 `test-local.ps1`의 Windows 생성기 검증을 바꾸지 않는다. 고정 requirements를 설치한 Linux Python 3.11, Java 17 JDK(또는 동일 소스로 미리 컴파일한 PasswordCompatibility), 애플리케이션과 같은 Spring crypto/JCL jar를 준비한다. **새 가상 인증정보를 쓰는 격리 MySQL 8.4.13 / DB calfit_demo_test / loopback 33384**만 사용한다. 실행 launcher가 해당 컨테이너의 테스트 label과 내부 네트워크를 먼저 확인해야 한다. 실제 운영 DB를 테스트 설정에 전달하지 않는다.

```bash
# 저장소 deploy/oracle/demo 디렉터리, 위 전용 DB 및 jar 환경변수 설정 후
python test_integration.py
python -m unittest -v test_reset.ResetPureSafety test_reset.ResetIntegration
# 기존 27개와 별도 집계하는 R-01/R-03 검사 (같은 격리 DB/환경)
python -m unittest -v test_reset_review_fixes
# 실제 Linux + Docker용 R-02. 새 가상 프로세스/컨테이너만 생성한다.
# CALFIT_RESET_TEST_IMAGE=캐시된 검증 ARM64 Python 이미지 sha256 ID
# CALFIT_RESET_TEST_LABEL=calfit.reset.postfix=<이번 격리 실행 ID>
python test_reset_operator_lifecycle.py
```

기존 suite는 정상 cleanup까지 실행해 일반 가상 fixture만 남긴다. 신규 suite는 일반 Workspace에도 JSON 양식·공고·단계·지원자·지원서·이력·회의실을 구성하고 전후 전체 값과 보존 계정 행을 비교한다. 테스트 fixture 생성 코드만 전용 DB를 DML로 정리·재삽입한다. 실제 reset에는 그 전체 테이블 정리/명시 ID 삽입이 없다. 임시 .age 파일과 성공 기록은 무결성/실행 제어를 검증하는 **가상 fixture**이며 운영 백업 암호화·복원 성공의 증거가 아니다.

프로세스 종료 테스트는 별도 Python 자식에서 os._exit로 commit 전/후 비정상 종료를 재현한다. 결과와 DB advisory lock 해제를 시간 상한 안에서 확인하고, 테스트가 종료시킨 자식의 stale 파일 lock만 제거한 뒤 복구한다. SQL 실패·상태 파일 실패도 예외와 DB 전체 digest로 확인한다. Test Skip이나 성공까지 반복하는 재시도를 사용하지 않는다.
