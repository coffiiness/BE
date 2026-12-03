# CalFit 운영 시연 데이터 자동 초기화 설치·DB 계정 구성·제거 가이드

이 문서는 운영자가 승인된 별도 점검 창에서 `calfit-demo-reset.service` / `calfit-demo-reset.timer`를 설치·검증·활성화·제거하기 위한 절차다.
**최초 운영 적용 시 바로 Timer를 활성화하지 말고, 수동 점검 창에서 `--check-only` → `--dry-run` → `--apply`를 검증한 뒤 명시적 승인을 거쳐 Timer를 활성화한다.**

---

## 1. 고정 운영 기준 및 전제

| 항목 | 승인된 운영 기준 |
|---|---|
| 서버 / OS | Oracle Ubuntu 24.04 ARM64 (`systemd 255`, `Python 3.12`) |
| 운영 경로 / Compose | `/opt/calfit/BE` / `calfit-oracle` |
| BE / MySQL 컨테이너 | `calfit-oracle-core-api-1` / `calfit-oracle-mysql-1` (`mysql:8.4.13`) |
| DB 이름 / MySQL UUID | `calfit` / `915b7796-e9a3-11f1-aeb2-86694c815c72` |
| Dataset / Workspace | `coffininess-demo-v1` / `16f608ee-c91d-5ff1-a788-da19ef49d81b` |
| 상태 디렉터리 | `/opt/calfit-demo-state` (`APPLIED`, plan revision 2, 1,397행) |
| 자동 초기화 소스 경로 | `/opt/calfit-demo` (단일 확정 경로; `/opt/calfit/BE/deploy/oracle/demo`는 미사용) |
| ARM64 Helper 이미지 ID | `sha256:44d2d1b34db3c0f4a1c752fd4ca928898b46c3da5adfaf25800a4a394aff70be` |
| 배포 / 백업 공용 잠금 | `/opt/calfit/BE/.oracle-deploy/lock` / `/run/lock/calfit-mysql-backup.lock` |
| 백업 경로 / 스크립트 | `/var/backups/calfit/mysql` / `/usr/local/sbin/calfit-mysql-backup` (변경 없음) |
| 공개 경로(Ingress) | `cloudflared.service` (`http://127.0.0.1:8080`) |
| 예약 시각 | 매일 `04:45:00 Asia/Seoul` (`Persistent=false` — 재부팅 후 누락 실행 금지) |

---

## 2. 전용 DB 계정(`calfit_demo_operator`) 구성 절차

기존 `root` 및 애플리케이션 DB 계정(`MYSQL_USER`)의 비밀번호와 권한은 **절대 변경하지 않는다.**
reset 및 읽기 전용 검증에 필요한 최소 권한(DB 범위 `SELECT, INSERT, DELETE, TRIGGER, EVENT` + 직접 부여된 전역 `PROCESS ON *.*`)만 사용하고, 접속 호스트는 컨테이너 내부 루프백 `'127.0.0.1'`으로 제한한다. 활성 역할(Role)은 부여하지 않는다.

### 2-1. 난수 비밀번호 생성, 계정·권한 생성 및 `systemd-creds` 암호화 (실패 즉시 중단)

비밀번호가 셸 히스토리나 명령행 인자(`/proc/*/cmdline`)에 남지 않도록 표준입력 파이프만 사용하며, MySQL `root` 접속은 기존에 검증된 **Unix Socket(`mysql -uroot`)** 방식을 사용한다.
사전 검사나 계정 생성이 실패하면 후속 암호화·권한 명령이 실행되지 않도록 서브셸 `( set -euo pipefail; ... )`로 실행한다.
(Oracle VM에서 `systemd-creds has-tpm2`는 `partial`이므로 `--with-key=host`로 암호화하며, 서비스 실행 시 systemd가 메모리 전용 `$CREDENTIALS_DIRECTORY/demo-db-password`로 자동 복호화하고 종료 시 파기한다.)

```bash
(
  set -euo pipefail
  set +o history
  umask 077

  # 1) 사전 확인: MySQL 컨테이너 실행 중 및 기존 calfit_demo_operator 미존재 확인
  test "$(sudo docker inspect calfit-oracle-mysql-1 --format '{{.State.Running}}')" = "true"
  existing=$(sudo docker exec calfit-oracle-mysql-1 sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -N --execute="SELECT COUNT(*) FROM mysql.user WHERE user='\''calfit_demo_operator'\''"')
  test "$existing" = "0"

  # 2) 난수 비밀번호 생성 (영문자·숫자·-·_만 포함)
  DEMO_OP_PASS=$(python3 -c 'import secrets; print(secrets.token_urlsafe(36))')
  test -n "$DEMO_OP_PASS"

  # 3) Unix Socket으로 root 접속해 최소 권한 계정 생성 (root 및 BE 계정 미변경)
  sudo docker exec -i calfit-oracle-mysql-1 sh -c '
    set -eu
    read -r OP_PASS
    test -n "$OP_PASS"
    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot <<SQL
CREATE USER '\''calfit_demo_operator'\''@'\''127.0.0.1'\'' IDENTIFIED BY '\''${OP_PASS}'\'';
GRANT SELECT, INSERT, DELETE, TRIGGER, EVENT ON calfit.* TO '\''calfit_demo_operator'\''@'\''127.0.0.1'\'';
GRANT PROCESS ON *.* TO '\''calfit_demo_operator'\''@'\''127.0.0.1'\'';
SQL
  ' <<< "$DEMO_OP_PASS"

  # 4) 계정 생성 성공 후에만 systemd-creds 암호화 자격증명 저장
  sudo install -d -o root -g root -m 0700 /etc/calfit /etc/calfit/demo-reset
  sudo test ! -L /etc/calfit/demo-reset/db-password.cred
  printf '%s' "$DEMO_OP_PASS" | \
    sudo systemd-creds encrypt --with-key=host --name=demo-db-password - \
    /etc/calfit/demo-reset/db-password.cred
  sudo chmod 0400 /etc/calfit/demo-reset/db-password.cred
  sudo chown root:root /etc/calfit/demo-reset/db-password.cred
  unset DEMO_OP_PASS
)
```

> [!CAUTION]
> `token_urlsafe(36)`는 영문자·숫자·`-`·`_`만 포함하므로 SQL 작은따옴표 이스케이프 문제가 없다. 직접 비밀번호를 입력할 경우 작은따옴표(`'`)나 줄바꿈을 포함하지 않는다.

### 2-2. 계정 권한 및 역할 없음 검증 (읽기 전용)

```bash
sudo systemd-creds decrypt --name=demo-db-password /etc/calfit/demo-reset/db-password.cred - | \
sudo docker exec -i calfit-oracle-mysql-1 sh -c '
  read -r OP_PASS
  MYSQL_PWD="$OP_PASS" mysql --protocol=TCP -h 127.0.0.1 -u calfit_demo_operator calfit \
    --execute="SELECT CURRENT_USER(), CURRENT_ROLE(), @@server_uuid, DATABASE(); SHOW GRANTS;"
'
```

확인 항목:
- `CURRENT_USER()` = `calfit_demo_operator@127.0.0.1`
- `CURRENT_ROLE()` = `NONE`
- `SHOW GRANTS`에 `GRANT PROCESS ON *.* TO 'calfit_demo_operator'@'127.0.0.1'`와 `GRANT SELECT, INSERT, DELETE, TRIGGER, EVENT ON \`calfit\`.* TO 'calfit_demo_operator'@'127.0.0.1'`만 존재 (`UPDATE`, `ALL PRIVILEGES`, `GRANT OPTION` 없음)

---

## 3. 자동 초기화 파일 및 systemd unit 설치

자동 초기화가 사용하는 소스 경로는 **`/opt/calfit-demo`** 하나로 고정한다(`/opt/calfit/BE/deploy/oracle/demo`는 사용하지 않음).
**모든 스테이징·설치 파일은 반드시 LF(`\n`) 줄바꿈이어야 한다.** (Windows 워킹트리에서 CRLF로 변환된 파일을 그대로 전송하면 Linux에서 `#!/usr/bin/env python3\r` shebang 및 systemd 멀티라인 `ExecStart`가 실패한다.)
검토 완료한 커밋에서 LF 원문 아카이브를 생성해 서버의 임시 디렉터리(`/tmp/calfit-auto-reset-staging`)로 풀고, 아래 모든 변경 블록은 서브셸 `( set -euo pipefail; ... )`로 실행해 **사전 검사·SHA-256 검증 실패 시 후속 변경 명령이 실행되지 않도록 한다.**

```bash
# 로컬(송신 측): Git 커밋에서 LF 기준 아카이브 생성 후 서버로 전송
git archive --format=tar.gz --prefix=calfit-auto-reset-staging/ HEAD \
  deploy/oracle/demo deploy/oracle/systemd -o calfit-auto-reset-staging.tar.gz

# Oracle 서버(수신 측): 스테이징 디렉터리 해제 (LF 보존)
rm -rf /tmp/calfit-auto-reset-staging
mkdir -p /tmp/calfit-auto-reset-staging
tar -xzf calfit-auto-reset-staging.tar.gz --strip-components=3 -C /tmp/calfit-auto-reset-staging
```

### 3-1. 기존 상태 디렉터리 백업 및 소유권 정렬

현재 `/opt/calfit-demo-state`는 최초 수동 적용 시 `ubuntu:ubuntu (700)`으로 생성되어 있다.
`calfit-demo-reset.service`는 기존 `calfit-deploy.service`·`calfit-backup.service`와 동일하게 `root:root`로 실행되므로, 먼저 상태 파일을 보존 백업 및 `cmp` 검증한 뒤에만 소유권을 `root:root` (`700`/`600`)로 맞춘다.

```bash
(
  set -euo pipefail
  umask 077

  # 사전 검사: 원본 디렉터리·manifest 존재 및 미완료 저널/.lock 부재 확인
  sudo test -d /opt/calfit-demo-state && sudo test ! -L /opt/calfit-demo-state
  sudo test -f /opt/calfit-demo-state/coffininess-demo-v1.json && sudo test ! -L /opt/calfit-demo-state/coffininess-demo-v1.json
  sudo test ! -e /opt/calfit-demo-state/coffininess-demo-v1.lock
  if sudo test -e /opt/calfit-demo-state/coffininess-demo-v1.reset.json; then
    sudo jq -e '.phase == "COMPLETED" or .phase == "ROLLED_BACK"' \
      /opt/calfit-demo-state/coffininess-demo-v1.reset.json >/dev/null
  fi

  # 기존 상태 파일 백업 및 동일성 검증 후에만 소유권 변경
  sudo install -d -o root -g root -m 0700 /var/backups/calfit/demo-state
  backup_file="/var/backups/calfit/demo-state/coffininess-demo-v1.json.pre-auto-$(date -u +%Y%m%dT%H%M%SZ)"
  sudo cp -a /opt/calfit-demo-state/coffininess-demo-v1.json "$backup_file"
  sudo chmod 0600 "$backup_file"
  sudo cmp --silent /opt/calfit-demo-state/coffininess-demo-v1.json "$backup_file"

  # root 전용 권한 정렬
  sudo chown -R --no-dereference root:root /opt/calfit-demo-state
  sudo chmod 0700 /opt/calfit-demo-state
  sudo chmod 0600 /opt/calfit-demo-state/coffininess-demo-v1.json
)
```

### 3-2. 스크립트 및 systemd unit 설치

기존 `/opt/calfit-demo`에 설치된 `dataset.py`, `safety.py`, `schema-contract.json`, `requirements.txt`가 과거 Windows 전송으로 CRLF가 포함되어 있더라도 아래 사전 검사가 LF 정규화 기준(`tr -d '\r'`)으로 코드 동일성을 먼저 대조한 뒤 LF 본으로 교체 설치한다. 코드 내용 자체가 다르면 즉시 중단한다.

```bash
(
  set -euo pipefail
  STAGING=/tmp/calfit-auto-reset-staging

  # 1) 사전 검사: staging 전체 12개 파일의 LF SHA-256 및 기존 /opt/calfit-demo 필수 파일 확인
  #    아래 SHA-256 중 하나라도 불일치하거나, LF 정규화 후 기존 파일 내용이 다르면 설치 명령을 실행하지 않는다.
  sudo test -d /opt/calfit-demo && sudo test ! -L /opt/calfit-demo
  cat <<'EOF' | sha256sum --check --strict -
465c79df0f85aa07eb4afed78bc01c6c6ed6df0fe2745e9d10550d2eed630ef3  /tmp/calfit-auto-reset-staging/demo/demo.py
e6708255226db36a180561453a3475fcd33ac291bdcff6ff38a7a07439083243  /tmp/calfit-auto-reset-staging/demo/reset.py
ca327551d15351a4e1bfdec01cd2ef85aca7fa1bdedd9bbfb59a568bfca11434  /tmp/calfit-auto-reset-staging/demo/reset_operator.py
f443d0940eb5ebfb02ccc422449f85b0e7c298cc05ddbc8270f2867609c9b061  /tmp/calfit-auto-reset-staging/demo/reset_preflight.py
9d013e973b09172954cc2f8c59b64f07e519b1912efd737b15d328393a7d864a  /tmp/calfit-auto-reset-staging/demo/reset_auto.py
1e629e4f3b293774737af3b40d92ae016d22961c0dd84c47dc6f5a55b8875caa  /tmp/calfit-auto-reset-staging/demo/dataset.py
3066ea861dcebb985834d79340925f4737fd1e80c8892bc7fdaccaf4fed9d9fe  /tmp/calfit-auto-reset-staging/demo/safety.py
6b0926ffb8139589ff34e9bfa800eb4446cb192d8ccbdf3af63cf73eba15f5b6  /tmp/calfit-auto-reset-staging/demo/schema-contract.json
ac87112ed0711acf04953d9ec6423802ccd469b597e590bcc482fd729c65365f  /tmp/calfit-auto-reset-staging/demo/requirements.txt
7146c53579dfbd67642d614a278dac157f13c91c11b7dddefd217eb91b10ff36  /tmp/calfit-auto-reset-staging/systemd/calfit-demo-reset.service
f51093796505a54c5199240d75322b787908cf9ecff085b64abd68633a8fbdf5  /tmp/calfit-auto-reset-staging/systemd/calfit-demo-reset.timer
58c23eeb97f9c89e1bdf0be72277ec3b04be2ca0917618b18f34ee1535c3939a  /tmp/calfit-auto-reset-staging/systemd/calfit-demo-reset-guard.conf
EOF
  for existing in dataset.py safety.py schema-contract.json requirements.txt; do
    sudo test -f "/opt/calfit-demo/$existing" && sudo test ! -L "/opt/calfit-demo/$existing"
    sudo sh -c 'tr -d "\r" < "$1" | cmp -s - "$2"' _ "/opt/calfit-demo/$existing" "$STAGING/demo/$existing"
  done
  for target in \
    /opt/calfit-demo/demo.py \
    /opt/calfit-demo/reset.py \
    /opt/calfit-demo/reset_operator.py \
    /opt/calfit-demo/reset_preflight.py \
    /opt/calfit-demo/dataset.py \
    /opt/calfit-demo/safety.py \
    /opt/calfit-demo/schema-contract.json \
    /opt/calfit-demo/requirements.txt \
    /usr/local/sbin/calfit-demo-reset \
    /etc/systemd/system/calfit-demo-reset.service \
    /etc/systemd/system/calfit-demo-reset.timer; do
    sudo test ! -L "$target"
  done

  # 2) /opt/calfit-demo에 자동 초기화용 소스 파일 LF 기준 배치
  #    (최종 구성: demo.py, reset.py, reset_operator.py, reset_preflight.py, dataset.py, safety.py, schema-contract.json, requirements.txt)
  for f in demo.py reset.py reset_operator.py reset_preflight.py dataset.py safety.py schema-contract.json requirements.txt; do
    sudo install -o root -g root -m 0644 "$STAGING/demo/$f" "/opt/calfit-demo/$f"
  done
  sudo chmod 0750 /opt/calfit-demo/reset_operator.py /opt/calfit-demo/reset_preflight.py

  # 3) 자동 초기화 오케스트레이터 설치
  sudo install -o root -g root -m 0750 "$STAGING/demo/reset_auto.py" /usr/local/sbin/calfit-demo-reset

  # 4) 영구 중단 가드 디렉터리 및 재부팅 보호 drop-in 설치
  #    기존 unit 파일을 수정하지 않고, 미완료 초기화/중단 상태에서 재부팅 시
  #    cloudflared·calfit-deploy.*·calfit-backup.timer가 데이터 검증 없이 자동 기동되는 것을 차단한다.
  sudo install -d -o root -g root -m 0700 /var/lib/calfit-demo-reset
  for unit in cloudflared.service calfit-deploy.timer calfit-deploy.service calfit-backup.timer; do
    sudo install -d -o root -g root -m 0755 "/etc/systemd/system/${unit}.d"
    sudo test ! -L "/etc/systemd/system/${unit}.d/10-calfit-demo-reset-guard.conf"
    sudo install -o root -g root -m 0644 "$STAGING/systemd/calfit-demo-reset-guard.conf" \
      "/etc/systemd/system/${unit}.d/10-calfit-demo-reset-guard.conf"
  done

  # 5) systemd service / timer 설치 (Timer는 아직 enable/start 하지 않음!)
  sudo install -o root -g root -m 0644 "$STAGING/systemd/calfit-demo-reset.service" /etc/systemd/system/calfit-demo-reset.service
  sudo install -o root -g root -m 0644 "$STAGING/systemd/calfit-demo-reset.timer" /etc/systemd/system/calfit-demo-reset.timer

  # 6) 설치본 최종 파일 집합(LF SHA-256) 및 systemd 검증
  for f in demo.py reset.py reset_operator.py reset_preflight.py dataset.py safety.py schema-contract.json requirements.txt; do
    sudo test -f "/opt/calfit-demo/$f" && sudo test ! -L "/opt/calfit-demo/$f"
  done
  cat <<'EOF' | sudo sha256sum --check --strict -
465c79df0f85aa07eb4afed78bc01c6c6ed6df0fe2745e9d10550d2eed630ef3  /opt/calfit-demo/demo.py
e6708255226db36a180561453a3475fcd33ac291bdcff6ff38a7a07439083243  /opt/calfit-demo/reset.py
ca327551d15351a4e1bfdec01cd2ef85aca7fa1bdedd9bbfb59a568bfca11434  /opt/calfit-demo/reset_operator.py
f443d0940eb5ebfb02ccc422449f85b0e7c298cc05ddbc8270f2867609c9b061  /opt/calfit-demo/reset_preflight.py
1e629e4f3b293774737af3b40d92ae016d22961c0dd84c47dc6f5a55b8875caa  /opt/calfit-demo/dataset.py
3066ea861dcebb985834d79340925f4737fd1e80c8892bc7fdaccaf4fed9d9fe  /opt/calfit-demo/safety.py
6b0926ffb8139589ff34e9bfa800eb4446cb192d8ccbdf3af63cf73eba15f5b6  /opt/calfit-demo/schema-contract.json
ac87112ed0711acf04953d9ec6423802ccd469b597e590bcc482fd729c65365f  /opt/calfit-demo/requirements.txt
9d013e973b09172954cc2f8c59b64f07e519b1912efd737b15d328393a7d864a  /usr/local/sbin/calfit-demo-reset
7146c53579dfbd67642d614a278dac157f13c91c11b7dddefd217eb91b10ff36  /etc/systemd/system/calfit-demo-reset.service
f51093796505a54c5199240d75322b787908cf9ecff085b64abd68633a8fbdf5  /etc/systemd/system/calfit-demo-reset.timer
58c23eeb97f9c89e1bdf0be72277ec3b04be2ca0917618b18f34ee1535c3939a  /etc/systemd/system/cloudflared.service.d/10-calfit-demo-reset-guard.conf
58c23eeb97f9c89e1bdf0be72277ec3b04be2ca0917618b18f34ee1535c3939a  /etc/systemd/system/calfit-deploy.timer.d/10-calfit-demo-reset-guard.conf
58c23eeb97f9c89e1bdf0be72277ec3b04be2ca0917618b18f34ee1535c3939a  /etc/systemd/system/calfit-deploy.service.d/10-calfit-demo-reset-guard.conf
58c23eeb97f9c89e1bdf0be72277ec3b04be2ca0917618b18f34ee1535c3939a  /etc/systemd/system/calfit-backup.timer.d/10-calfit-demo-reset-guard.conf
EOF
  sudo systemd-analyze verify \
    /etc/systemd/system/calfit-demo-reset.service \
    /etc/systemd/system/calfit-demo-reset.timer \
    /etc/systemd/system/calfit-deploy.service \
    /etc/systemd/system/calfit-deploy.timer \
    /etc/systemd/system/calfit-backup.timer \
    /etc/systemd/system/cloudflared.service
  systemd-analyze calendar --iterations=3 "*-*-* 04:45:00 Asia/Seoul"
  sudo systemctl daemon-reload
)
```

> [!IMPORTANT]
> 운영 BE에서 Java 기본 28개 Quota보다 낮은 override를 설정한 경우 `/etc/calfit/demo-reset/quota-overrides.json`을 작성(`chmod 0600`)하고 `calfit-demo-reset.service`의 `ExecStart`에 `--quota-overrides /etc/calfit/demo-reset/quota-overrides.json`을 추가한다.

---

## 4. 단계별 운영 검증 및 Timer 활성화 절차

### 4-1. 무중단 사전 점검 (`--check-only`)

서비스 중단 없이 설정·자격증명·manifest·저널·잠금·helper 이미지·백업 스크립트 대상을 점검한다.

```bash
sudo systemd-run --wait --pipe --collect \
  -p LoadCredentialEncrypted=demo-db-password:/etc/calfit/demo-reset/db-password.cred \
  -p WorkingDirectory=/opt/calfit/BE \
  -p UMask=0077 \
  /usr/local/sbin/calfit-demo-reset \
    --helper-image sha256:44d2d1b34db3c0f4a1c752fd4ca928898b46c3da5adfaf25800a4a394aff70be \
    --db-password-credential demo-db-password \
    --expected-server-uuid 915b7796-e9a3-11f1-aeb2-86694c815c72 \
    --expected-db-name calfit \
    --check-only
```

출력 JSON의 `"status": "SUCCESS"`, `"code": "CHECK_ONLY_OK"`를 확인한다.

### 4-2. 수동 점검 창에서 `--dry-run` 검증

예정된 점검 창에서 아래 명령으로 1~8단계(점검 전환 → Timer 중지 → BE 중지 → 신규 백업·검증 → Guard dry-run → 정책 게이트 검증 → BE/경로/Timer 복원)를 실행한다. 실제 DB 변경은 0건이다.

```bash
sudo systemd-run --wait --pipe --collect \
  -p LoadCredentialEncrypted=demo-db-password:/etc/calfit/demo-reset/db-password.cred \
  -p WorkingDirectory=/opt/calfit/BE \
  -p UMask=0077 \
  /usr/local/sbin/calfit-demo-reset \
    --helper-image sha256:44d2d1b34db3c0f4a1c752fd4ca928898b46c3da5adfaf25800a4a394aff70be \
    --db-password-credential demo-db-password \
    --expected-server-uuid 915b7796-e9a3-11f1-aeb2-86694c815c72 \
    --expected-db-name calfit \
    --dry-run
```

확인 항목:
- `"code": "DRY_RUN_OK"`, `"be_restarted": true`, `"services_restored": true`
- `policy_gate.preserved_demo_rows == 46`, `policy_gate.recreate_total == 1351`
- `backup.backup_base` 및 `/var/backups/calfit/mysql/reset-receipt-*.json` 생성 확인
- `calfit-deploy.timer`, `calfit-backup.timer`, `cloudflared.service`, `calfit-oracle-core-api-1` 정상 복원 확인

### 4-3. 수동 점검 창에서 최초 `--apply` 검증

`--dry-run` 통과 후 동일 점검 창에서 실제 서비스를 1회 수동 실행한다.

```bash
sudo systemctl start calfit-demo-reset.service
sudo systemctl show calfit-demo-reset.service -p Result -p ExecMainStatus -p ActiveState
sudo journalctl -u calfit-demo-reset.service -n 100 --no-pager
```

확인 항목:
- `Result=success`, `ExecMainStatus=0`
- 출력 JSON에 `"status": "SUCCESS"`, `"apply.보존_행": 46`, `"apply.총_행수": 1397`, `"post_verify.normal_digest_matched": true`, `"post_verify.preserved_demo_digest_matched": true`, `"be_restarted": true`, `"services_restored": true`
- 실제 웹/API에서 기존 대표 HR(`hr.16f608eec91d@example.invalid`) 및 면접관(`interviewer.16f608eec91d@example.invalid`) 비밀번호로 재로그인 확인
- 일반 Workspace 데이터 정상 조회 및 공개 지원 차단 유지 확인
- `journalctl` 로그에 DB 비밀번호 문자열이 전혀 출력되지 않았는지 확인

### 4-4. 명시적 승인 이후에만 Timer 활성화

위 4-3 수동 검증과 운영 승인 완료 후에만 Timer를 활성화한다.

```bash
sudo systemctl enable --now calfit-demo-reset.timer
sudo systemctl list-timers --all "calfit-*" --no-pager
sudo systemctl show calfit-demo-reset.timer -p Persistent -p NextElapseUSecRealtime
```

`Persistent=no` 및 다음 실행 시각이 `04:45:00 KST`인지 최종 확인한다.

---

## 5. 제거 및 비활성화 절차

### 5-1. 일시 중단 (Timer만 비활성화)

```bash
sudo systemctl disable --now calfit-demo-reset.timer
# 실행 중인 초기화 작업이 있으면 완료까지 대기 (강제 SIGKILL 금지)
sudo systemctl status calfit-demo-reset.service --no-pager
```

### 5-2. 완전 제거 (사전 검사 통과 시에만 삭제 수행; 기존 백업·상태 파일·일반 데이터 보존)

```bash
(
  set -euo pipefail

  # 1) Timer 중지·비활성화 및 실행 중 서비스/Helper 종료 확인
  sudo systemctl disable --now calfit-demo-reset.timer 2>/dev/null || true
  svc_state=$(systemctl is-active calfit-demo-reset.service || true)
  test "$svc_state" = "inactive"
  test -z "$(sudo docker ps -aq --filter 'name=^/calfit-demo-reset-')"

  # 2) 미완료 reset 저널·.lock·halt.state 부재 확인
  #    하나라도 존재하면 여기서 즉시 중단하고, 먼저 AUTO-RESET-RECOVERY.md 수동 복구를 완료한다.
  sudo test ! -e /opt/calfit-demo-state/coffininess-demo-v1.lock
  sudo test ! -e /var/lib/calfit-demo-reset/halt.state
  if sudo test -e /opt/calfit-demo-state/coffininess-demo-v1.reset.json; then
    sudo jq -e '.phase == "COMPLETED" or .phase == "ROLLED_BACK"' \
      /opt/calfit-demo-state/coffininess-demo-v1.reset.json >/dev/null
  fi

  # 3) 모든 사전 검사 통과 후에만 systemd unit, 재부팅 보호 drop-in, 자동 실행 스크립트·자격증명 제거
  sudo rm -f /etc/systemd/system/calfit-demo-reset.timer \
             /etc/systemd/system/calfit-demo-reset.service \
             /etc/systemd/system/cloudflared.service.d/10-calfit-demo-reset-guard.conf \
             /etc/systemd/system/calfit-deploy.timer.d/10-calfit-demo-reset-guard.conf \
             /etc/systemd/system/calfit-deploy.service.d/10-calfit-demo-reset-guard.conf \
             /etc/systemd/system/calfit-backup.timer.d/10-calfit-demo-reset-guard.conf \
             /usr/local/sbin/calfit-demo-reset \
             /etc/calfit/demo-reset/db-password.cred
  sudo rmdir /etc/calfit/demo-reset /var/lib/calfit-demo-reset 2>/dev/null || true
  sudo systemctl daemon-reload
  sudo systemctl reset-failed calfit-demo-reset.service 2>/dev/null || true

  # 4) (선택) 전용 DB 계정 제거 — 기존 검증된 Unix Socket으로 root 접속; root 및 BE 계정은 변경하지 않음
  sudo docker exec calfit-oracle-mysql-1 sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --execute="DROP USER IF EXISTS '\''calfit_demo_operator'\''@'\''127.0.0.1'\'';"'
)
```

> [!NOTE]
> `/opt/calfit-demo-state/coffininess-demo-v1.json`, 과거 reset 감사 저널(`*.reset-*.json`), `/var/backups/calfit/mysql/`의 DB 백업 및 기존 `calfit-deploy.*` / `calfit-backup.*`는 제거하지 않는다.
