# CalFit 시연 데이터 자동 초기화 실패 대응 및 수동 복구 매뉴얼

이 문서는 `calfit-demo-reset.service` 실행 중 실패 또는 중단이 발생했을 때 원인을 판별하고 안전하게 복구하는 절차다.

> [!CAUTION]
> **절대 금지 사항**
> - 미완료 저널(`coffininess-demo-v1.reset.json`의 `phase`가 `STARTED` 또는 `READY`)이 있거나 DB 상태가 불명확한 상태에서 **BE(`core-api`)를 먼저 재시작하지 않는다.**
> - 미완료 저널 파일, `coffininess-demo-v1.json`의 지문/시각, 또는 `.lock`을 원인 확인 전에 임의 삭제·수정하지 않는다.
> - 실패한 백업 로그에 `CALFIT_BACKUP_SUCCESS`를 수동 추가하거나, 강제 `DELETE`/`TRUNCATE`로 초기화하지 않는다.

---

## 1. 1차 진단: 상태 및 systemd journal 확인

```bash
# 1) 서비스 종료 상태 및 실패 코드 확인
sudo systemctl status calfit-demo-reset.service --no-pager
sudo systemctl show calfit-demo-reset.service -p ActiveState -p Result -p ExecMainStatus

# 2) 최근 실행 로그 전체 확인 (구조화 JSON 요약 포함)
sudo journalctl -u calfit-demo-reset.service --since "24 hours ago" --no-pager

# 3) 영구 점검·중단 상태 파일 확인 (재부팅 후에도 유지되며, drop-in 가드가 서비스 자동 기동을 차단)
sudo cat /var/lib/calfit-demo-reset/halt.state 2>/dev/null || echo "(없음)"

# 4) 시연 상태 디렉터리 및 저널 단계 확인
sudo ls -la /opt/calfit-demo-state
if sudo test -f /opt/calfit-demo-state/coffininess-demo-v1.reset.json; then
  sudo jq '{phase, operation_id, dataset, tenant, backend_stopped_at}' \
    /opt/calfit-demo-state/coffininess-demo-v1.reset.json
fi

# 5) 잔존 Helper 컨테이너 및 기존 운영 컨테이너/서비스 상태 확인
sudo docker ps -a --filter "name=^/calfit-demo-reset-" --filter "label=com.docker.compose.project=calfit-oracle"
sudo systemctl is-active cloudflared.service calfit-deploy.timer calfit-backup.timer calfit-deploy.service calfit-backup.service
```

---

## 2. 실패 분류표 (사전 거절 vs 복구 필요 실패)

| 실패 코드 (`code`) | 발생 단계 | DB 변경 여부 | BE 자동 재시작 | 대응 방향 |
|---|---|---|---|---|
| `LOCK_CONTENTION` | 1단계 | 없음 | 미중지 | 다른 reset 종료 대기 후 원인 확인 |
| `HALT_STATE_PREEXISTING` | 1단계 | 이전 중단/재부팅 잔존 | 미중지 | `/var/lib/calfit-demo-reset/halt.state` 및 저널 확인 후 수동 복구 |
| `INCOMPLETE_JOURNAL_PREEXISTING` | 1단계 | 이전 실패 잔존 | 미중지 | 이전 미완료 저널 수동 복구(아래 3절) |
| `STALE_LOCK_OR_PENDING_DEPLOY` | 1·4단계 | 없음 | 미중지 | `.lock`/잔존 helper/`.oracle-deploy/pending.json` 조사 |
| `CONCURRENT_JOB_TIMEOUT` | 4단계 | 없음 | 미중지 (Timer/Ingress 복원됨) | 배포·백업 소요 시간 확인 |
| `BACKUP_FAILED` | 6단계 | 없음 | 자동 복원됨 | `journalctl -u calfit-backup.service` 및 R2 상태 조사 |
| `PRECHECK_REJECTED` | 5·7단계 | 없음 | 자동 복원됨 | 차단 사유 조사 (보존 행 변경, 역참조, 결제 행, 상시 DB 연결 등) |
| `POLICY_REJECTED` | 8단계 | 없음 | 자동 복원됨 | 고정 대상/삭제 상한/Quota override 차이 조사 |
| `APPLY_FAILED_UNTOUCHED` | 9단계(저널 전) | 없음 (검증됨) | 자동 복원됨 | 승인 지문 만료·사전 거절 원인 조사 |
| `APPLY_FAILED_BEFORE_COMMIT` | 9단계(`STARTED`) | 롤백 추정 (저널 미완료) | **중단 유지** | **반드시 3절 수동 `--recover` 수행** |
| `APPLY_FAILED_AFTER_COMMIT` | 9단계(`READY`) | **Commit 완료 가능** | **중단 유지** | **반드시 3절 수동 `--recover` 수행** |
| `APPLY_FAILED_AMBIGUOUS` | 9단계(불명확) | **불명확** | **중단 유지** | **4절 수동 조사 후 복구 판정** |
| `POST_VERIFY_FAILED` | 10단계 | 변경 후 검증 실패 | **중단 유지** | BE 재시작 금지, 백업·저널 보존 후 조사 |
| `BACKEND_HEALTH_FAILED` | 11단계 | 초기화 완료 후 BE 기동 실패 | 실패 | `docker logs calfit-oracle-core-api-1` 확인, `cloudflared` 유지 중지 |
| `RESTORE_FAILED` | 12단계 | 초기화·BE 정상, 복원 일부 실패 | 정상 | `cloudflared`/Timer 수동 시작(5절) |

---

## 3. 미완료 저널(`STARTED` / `READY`) 수동 복구 절차

`APPLY_FAILED_BEFORE_COMMIT`(`STARTED`) 또는 `APPLY_FAILED_AFTER_COMMIT`(`READY`) 발생 시 BE는 중지 상태, `cloudflared`와 배포·백업 Timer는 중지 상태로 유지된다.
**BE를 재시작하지 않은 상태에서** 기존 `reset_operator.py --recover`로 DB 전체 digest를 대조한다. (종료 후 31분·2시간·24시간 경과 뒤에도 복구 가능하다.)

### 3-1. 감독 프로세스·Helper 컨테이너·잠금 종료 확인

```bash
# 1) 잔존 helper 컨테이너 확인 (살아 있으면 감독자 종료 대기, 임의 SIGKILL 금지)
sudo docker ps -a --filter "name=^/calfit-demo-reset-"
sudo ls -la /opt/calfit-demo-state/.reset-operator-* 2>/dev/null || echo "(감독 임시 디렉터리 없음)"

# 2) BE가 완전히 exited 상태인지 확인
sudo docker inspect calfit-oracle-core-api-1 --format '{{.State.Status}} running={{.State.Running}} restart={{.RestartCount}}'

# 3) 배포·백업 Timer/Service가 모두 inactive인지 확인
sudo systemctl is-active calfit-deploy.timer calfit-deploy.service calfit-backup.timer calfit-backup.service
```

### 3-2. stale `.lock` 확인 (프로세스 강제 종료 시에만 해당)

`/opt/calfit-demo-state/coffininess-demo-v1.lock`이 남아 있다면 **반드시 아래 3가지를 모두 확인한 뒤에만** 해당 `.lock` 파일 하나만 삭제한다.

1. `calfit-demo-reset-*` 컨테이너가 0개이고 감독 프로세스 PID도 종료됨
2. `calfit-demo-reset.service`가 `inactive` 또는 `failed`
3. MySQL에서 `IS_FREE_LOCK('calfit-demo:16f608ee-c91d-5ff1-a788-da19ef49d81b')`가 `1`:
   ```bash
   sudo docker exec calfit-oracle-mysql-1 sh -c \
     'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N --execute="SELECT IS_FREE_LOCK('\''calfit-demo:16f608ee-c91d-5ff1-a788-da19ef49d81b'\'');"'
   ```
   결과가 `1`이고 위 1·2가 모두 충족될 때만:
   ```bash
   sudo rm -f /opt/calfit-demo-state/coffininess-demo-v1.lock
   ```

### 3-3. `--recover --dry-run`으로 DB 판정 확인 (읽기 전용)

직전 실행에서 생성된 백업 receipt 파일명(예: `reset-receipt-YYYYMMDDTHHMMSS-xxxxxxxx.json`)을 확인해 전달한다. (`--recover`는 기존 백업 영수증을 재사용하거나, 파일명 형식만 통과하면 저널을 우선 재검증한다.)

```bash
RECEIPT=$(sudo ls -1t /var/backups/calfit/mysql/reset-receipt-*.json | head -n 1 | xargs basename)

sudo systemd-run --wait --pipe --collect \
  -p LoadCredentialEncrypted=demo-db-password:/etc/calfit/demo-reset/db-password.cred \
  -p WorkingDirectory=/opt/calfit/BE \
  -p UMask=0077 \
  python3 /opt/calfit-demo/reset_operator.py \
    --root /opt/calfit/BE \
    --source-dir /opt/calfit-demo \
    --state-dir /opt/calfit-demo-state \
    --backup-dir /var/backups/calfit/mysql \
    --backup-receipt "$RECEIPT" \
    --backup-lock /run/lock/calfit-mysql-backup.lock \
    --backup-timer calfit-backup.timer \
    --backup-service calfit-backup.service \
    --mysql-container calfit-oracle-mysql-1 \
    --helper-image sha256:44d2d1b34db3c0f4a1c752fd4ca928898b46c3da5adfaf25800a4a394aff70be \
    --db-user calfit_demo_operator \
    --expected-server-uuid 915b7796-e9a3-11f1-aeb2-86694c815c72 \
    --expected-db-name calfit \
    --non-interactive \
    --db-password-credential demo-db-password \
    --recover --dry-run
```

출력 확인:
- `"DB_판정": "COMPLETED"` → DB commit은 성공했고 상태 파일만 미갱신 상태였다.
- `"DB_판정": "ROLLED_BACK"` → DB는 reset 이전 상태로 완전히 롤백됐다. (**초기화 성공이 아니다.**)
- 거절/오류 발생 → **4절 수동 조사**로 이동한다.

### 3-4. `--recover --apply`로 상태 파일만 안전 복구

`--recover --dry-run` 판정을 확인한 뒤, 상태 파일만 복구한다(DB 삭제·재생성은 수행하지 않음).

```bash
sudo systemd-run --wait --pipe --collect \
  -p LoadCredentialEncrypted=demo-db-password:/etc/calfit/demo-reset/db-password.cred \
  -p WorkingDirectory=/opt/calfit/BE \
  -p UMask=0077 \
  python3 /opt/calfit-demo/reset_operator.py \
    --root /opt/calfit/BE \
    --source-dir /opt/calfit-demo \
    --state-dir /opt/calfit-demo-state \
    --backup-dir /var/backups/calfit/mysql \
    --backup-receipt "$RECEIPT" \
    --backup-lock /run/lock/calfit-mysql-backup.lock \
    --backup-timer calfit-backup.timer \
    --backup-service calfit-backup.service \
    --mysql-container calfit-oracle-mysql-1 \
    --helper-image sha256:44d2d1b34db3c0f4a1c752fd4ca928898b46c3da5adfaf25800a4a394aff70be \
    --db-user calfit_demo_operator \
    --expected-server-uuid 915b7796-e9a3-11f1-aeb2-86694c815c72 \
    --expected-db-name calfit \
    --non-interactive \
    --db-password-credential demo-db-password \
    --recover --apply \
    --confirm-workspace 16f608ee-c91d-5ff1-a788-da19ef49d81b
```

- `COMPLETED` 복구 후: `reset_preflight.py post-verify` 또는 `demo.py verify` 통과를 확인한 뒤 5절 서비스 복원을 진행한다.
- `ROLLED_BACK` 복구 후: DB는 초기화 전 상태 그대로다. 원인(예: MySQL 10초 Health Check 일시 충돌 여부)을 확인한 뒤, 원하면 5절로 서비스를 먼저 복원하거나 새 점검 창에서 `calfit-demo-reset --dry-run` → `--apply`를 다시 승인 실행한다.

---

## 4. 불일치 / `APPLY_FAILED_AMBIGUOUS` / `POST_VERIFY_FAILED` 대응

`--recover --dry-run`이 DB 전체 digest 불일치 또는 BE 실행 이력 변경을 보고하거나 `POST_VERIFY_FAILED`가 발생하면:

1. **자동 복구·BE 재시작 금지.** `calfit-demo-reset.timer`를 비활성화한다:
   ```bash
   sudo systemctl disable --now calfit-demo-reset.timer
   ```
2. 증거 보존:
   - `/opt/calfit-demo-state/coffininess-demo-v1.json`
   - `/opt/calfit-demo-state/coffininess-demo-v1.reset.json`
   - `/var/backups/calfit/mysql/calfit_*.sql.gz*` 및 `reset-receipt-*.json`
   - `sudo journalctl -u calfit-demo-reset.service --since "24 hours ago" --no-pager`
3. MySQL `PROCESSLIST`, `INNODB_TRX`, 최근 `calfit-deploy.service`/`calfit-backup.service` journal을 확인해 외부 쓰기나 예기치 않은 변경 원인을 규명한다.
4. 전체 DB 복원은 별도 운영 승인 절차로 수행하며, 시연만 되돌린다는 목적으로 일반 Workspace 데이터를 덮어쓰지 않는다.

---

## 5. 복구 완료 후 서비스 정상 복원 절차

저널 복구(`COMPLETED` 또는 `ROLLED_BACK`) 및 `verify` 확인이 끝난 뒤 아래 순서로 복원한다.

```bash
# 1) BE 시작 (기존 컨테이너 그대로 시작; MySQL/볼륨/env 변경 없음)
cd /opt/calfit/BE
sudo env -u DOCKER_HOST -u DOCKER_CONTEXT -u DOCKER_TLS_VERIFY -u DOCKER_CERT_PATH \
  -u BACKEND_IMAGE -u COMPOSE_FILE -u COMPOSE_PROJECT_NAME -u COMPOSE_ENV_FILES -u COMPOSE_PROFILES \
  JPA_DDL_AUTO=validate docker --host unix:///var/run/docker.sock compose \
  --project-name calfit-oracle --project-directory /opt/calfit/BE \
  --env-file /opt/calfit/BE/.env.prod --env-file /opt/calfit/BE/.env.image \
  -f /opt/calfit/BE/docker-compose.prod.yml start core-api

# 2) 내부 / 호스트 Health Check 확인
sudo docker inspect calfit-oracle-core-api-1 --format '{{.State.Status}} health={{.State.Health.Status}}'
sudo docker exec calfit-oracle-core-api-1 curl -fsS http://127.0.0.1:8081/actuator/health
curl -fsS http://127.0.0.1:8080/health

# 3) 영구 중단 가드 해제 후 공개 경로 및 기존 Timer 복원 (halt.state에 기록된 원래 활성 unit 기준)
#    반드시 위 1·2단계(저널 복구·verify·BE healthy)가 모두 끝난 뒤에만 halt.state를 제거한다.
sudo rm -f /var/lib/calfit-demo-reset/halt.state
sudo systemctl start cloudflared.service
sudo systemctl start calfit-deploy.timer calfit-backup.timer

# 4) 최종 상태 확인
sudo systemctl is-active cloudflared.service calfit-deploy.timer calfit-backup.timer
curl -fsS https://api.calfit.co.kr/health
sudo systemctl reset-failed calfit-demo-reset.service 2>/dev/null || true
```

복원 후 대표 HR/면접관 계정 재로그인, 일반 Workspace 정상 조회, 공개 지원 차단 유지를 확인한다.

---

## 6. MySQL 10초 Health Check 충돌 참고

- `calfit-oracle-mysql-1`의 Docker Health Check는 10초마다 `MYSQL_USER`로 `SELECT 1`을 실행한다.
- 기존 `reset.py`의 `information_schema.PROCESSLIST` 검사(다른 DB 클라이언트 1개라도 존재 시 거절)는 **완화하거나 제거하지 않는다.**
- 오케스트레이터는 실행 전 MySQL Health Check의 직전 완료 시각(`.State.Health.Log[].End`만 조회, 출력/환경변수 미조회)에 맞춰 유휴 창에서 실행하며, 읽기 전용 `dry-run`이 오직 단일 피어 연결 메시지로만 거절될 때 최대 2회 재조회한다.
- 만약 드물게 `apply` 단계의 커밋 직전 재검사에서 Health Check와 겹쳐 실패하면 트랜잭션은 롤백되고 `phase=STARTED` 저널이 남는다. 이 경우 오케스트레이터는 안전하게 중단하며, 위 3절의 `--recover` 절차로 `ROLLED_BACK`을 확정하면 된다.
