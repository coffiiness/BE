# 기존 Oracle DB 적용용 ARM64 Python helper 절차

2026-11-29 보완. 별도 시연 서버를 만들지 않고 기존 DB에 시연 워크스페이스를 추가하는 결정을 기준으로 작성했습니다. **이 문서는 운영자가 나중에 수행할 절차이며, 이번 작업에서는 운영 서버/DB에 접속하거나 아래 운영 명령을 실행하지 않았습니다.** 기존 MySQL 컨테이너, 볼륨, 호스트 포트, BE·FE, 환경파일, CI/CD를 변경하지 않습니다.

## 1. 대상과 산출물 확정

다음 비밀이 아닌 값을 변경 기록에 명시합니다. 실제 운영 UUID와 DB명은 제공되지 않았으므로 여기서 임의 값을 만들지 않았습니다. 운영자의 신뢰할 수 있는 기존 구성 기록/승인 기록에서 확인해 빈칸을 채워야 합니다. 현재 접속 결과를 그대로 예상값에 자동 대입하면 잘못된 서버를 걸러내는 보호가 사라집니다.

| 값 | 운영 적용 전에 명시할 값 |
|---|---|
| 예상 `@@server_uuid` | `<승인된 실제 MySQL server_uuid>` |
| 예상 `DATABASE()` | `<승인된 실제 DB명; 대소문자까지 정확히>` |
| MySQL 컨테이너 이름 | `<기존 운영 MySQL 컨테이너>` |
| 기존 워크스페이스 수 | `3`을 기본으로 사용, 실제 승인된 수가 다르면 명시 |
| 데이터셋 | `coffininess-demo-v1` |
| 워크스페이스 UUID | `16f608ee-c91d-5ff1-a788-da19ef49d81b` |
| 대표 HR | `hr.16f608eec91d@example.invalid` |
| 대표 면접관 | `interviewer.16f608eec91d@example.invalid` |
| 합계 | 1,397행; 공고 10, 직원 20, 지원자 100, 지원서 120, 면접 30 |

기존 백업 절차에 따라 복구 가능한 백업을 준비하고 점검 시간을 정합니다. 생성기는 백업, 계정 생성, 권한 부여, 스키마 DDL을 수행하지 않습니다. DB 범위 SELECT/INSERT/DELETE와 검사에 필요한 TRIGGER/EVENT 메타데이터 가시성을 갖춘 기존 운영자 계정을 사용합니다. 불필요하게 MySQL root 계정을 사용하지 않습니다. 현재 계약에서 드리프트/미검토 트리거·이벤트가 발견되면 검사를 우회하지 않고 중단합니다.

생성기는 공개 채용 접근 정책을 변경하지 않습니다. 적용 전에 운영 담당자가 공개 노출과 신규 지원 허용 여부를 별도로 점검해야 합니다. 관련 내부 보안 검증 자료는 공개 배포에 포함하지 않으며, 운영 BE의 정책 적용 여부는 이 문서의 검증 범위가 아닙니다.

## 2. ARM64 의존성 이미지 사전 준비

검토한 생성기 디렉터리에서, 의존성을 설치할 수 있는 별도의 준비 환경에서 이미지를 빌드합니다. 아래 Dockerfile은 기존에 검증한 Python multiarch digest와 고정 버전 requirements를 사용합니다. Java/bootJar 빌드나 기존 품질 게이트 변경은 없습니다.

```bash
docker build --platform linux/arm64 \
  -f helper/Dockerfile -t calfit-demo-python:arm64 .
docker image inspect calfit-demo-python:arm64 \
  --format '{{.Os}}/{{.Architecture}} {{.Id}}'
# linux/arm64인지 확인하고 이 이미지 ID를 변경 기록에 저장
docker save -o calfit-demo-python-arm64.tar calfit-demo-python:arm64
sha256sum calfit-demo-python-arm64.tar
```

Oracle에 검토된 tar와 `demo.py`, `dataset.py`, `safety.py`, `schema-contract.json`, `requirements.txt`를 전달합니다. tar의 SHA256을 비교한 뒤 `docker load -i calfit-demo-python-arm64.tar`로 로드하고 기록한 이미지 ID/아키텍처를 비교합니다. 런타임에는 pip 설치나 이미지 pull을 하지 않습니다. 소스는 `/opt/calfit-demo`, 상태는 별도 계정 전용 디렉터리 `/opt/calfit-demo-state`에 배치하는 예시입니다. 상태 경로를 일회성 컨테이너 내부에 두면 안 됩니다.

```bash
# 생성기를 실행할 동일 운영자 계정 소유의 경로로 준비
install -d -m 700 /opt/calfit-demo-state
```

코드와 계약의 체크섬도 전달 전후 비교합니다. 운영 `.env` 파일을 helper에 마운트하지 않습니다. MySQL 데이터 볼륨과 Docker socket도 마운트하지 않습니다.

## 3. 호스트 포트 없이 접속하는 공통 명령

아래 값은 운영자가 위 승인 기록으로 채웁니다. DB명은 접속 설정과 예상값에 각각 사용하며, UUID와 함께 **모든 명령**에 전달합니다. 생성기는 `apply`, `cleanup`에서 두 값이 없거나 실제 대상과 다르면 비밀번호 해시/전체 테이블 잠금 전에 중단합니다. 읽기 명령도 이 예시처럼 핀을 지정하면 대상이 다를 때 중단합니다. 핀을 생략한 읽기 사전 조회는 `접속_대상`을 표시합니다.

```bash
MYSQL_CONTAINER='<기존 운영 MySQL 컨테이너>'
EXPECTED_MYSQL_UUID='<승인된 실제 MySQL server_uuid>'
EXPECTED_DB_NAME='<승인된 실제 DB명>'
DEMO_OPERATOR='<DB 범위 운영자 계정>'
EXPECTED_WORKSPACES=3
HELPER_IMAGE='sha256:<2단계에서 확인한 ARM64 helper 이미지 ID>'

demo_helper() {
  docker run --rm -it --pull never --platform linux/arm64 \
    --network "container:${MYSQL_CONTAINER}" \
    --user "$(id -u):$(id -g)" \
    --read-only --tmpfs /tmp:rw,nosuid,nodev,size=64m \
    --cap-drop ALL --security-opt no-new-privileges --pids-limit 128 \
    --mount type=bind,source=/opt/calfit-demo,target=/demo,readonly \
    --mount type=bind,source=/opt/calfit-demo-state,target=/state \
    -e PYTHONDONTWRITEBYTECODE=1 -e PYTHONUTF8=1 -e TZ=Asia/Seoul \
    -e DEMO_DB_HOST=127.0.0.1 -e DEMO_DB_PORT=3306 \
    -e "DEMO_DB_NAME=${EXPECTED_DB_NAME}" -e "DEMO_DB_USER=${DEMO_OPERATOR}" \
    "$HELPER_IMAGE" python /demo/demo.py "$@" \
      --dataset coffininess-demo-v1 --state-dir /state \
      --expected-workspaces "$EXPECTED_WORKSPACES" \
      --expected-server-uuid "$EXPECTED_MYSQL_UUID" \
      --expected-db-name "$EXPECTED_DB_NAME"
}
```

`--network container:...`에 의해 helper의 `127.0.0.1:3306`은 MySQL 컨테이너의 루프백입니다. `-p`, `--publish`, MySQL 재생성, 포트 개방, 서비스명/IP를 허용하는 생성기 변경이 필요하지 않습니다. 네트워크 네임스페이스 공유는 외부 송신 차단 자체를 의미하지 않습니다. 이 Python 생성기는 외부 서비스 SDK/HTTP를 호출하지 않고 루프백 DB만 사용합니다. 운영 BE의 기존 스케줄러와 외부 연동은 그대로 실행됩니다.

DB 비밀번호는 매 실행의 숨김 프롬프트에서 입력합니다. 최초 `apply`만 대표 계정 비밀번호 두 개도 확인 입력합니다. 비밀번호를 명령행, 터미널 기록, SQL 파일, 상태 파일에 넣지 않습니다. helper의 메모리에서만 해시하고 상태에는 해시/평문을 저장하지 않습니다.

## 4. 사전 조회 → 생성 → 검증

```bash
demo_helper precheck
demo_helper dry-run
# 출력된 UUID·DB명·수량·이메일 및 스키마 일치를 검토한 다음 점검 시간에 실행
demo_helper apply
demo_helper verify
```

기본 anchor는 실제 서울 기준 실행일입니다. dry-run과 apply 사이에 자정을 넘기면 anchor도 달라질 수 있으므로 동일 날짜 계획을 원하면 두 명령에 `--anchor YYYY-MM-DD`를 지정합니다. 시간까지 동일하게 검토하려면 dry-run의 `as_of`를 복사하여 양쪽에 `--as-of 'YYYY-MM-DDTHH:MM:SS.ffffff+09:00'`을 명시합니다. 시간대 없는 값, 실제 현재보다 미래인 값, snapshot보다 미래인 anchor는 거부합니다.

기본 최초 apply는 대표 비밀번호 입력을 끝낸 시점에 서울 시각 `as_of`를 고정합니다. 완료 면접은 종료 시각이 그 시각 이하인 날짜로 이동하고, 생성/수정/지원 이력/응답/알림/읽음/발생 기록은 상한 이내로 맞춥니다. 예약·확정 면접과 미래 일반 일정 자체는 미래에 남습니다. 면접 12 COMPLETED/6 CANCELLED/12 CONFIRMED와 총 수량/참조를 유지합니다. `plan_revision=2`, `as_of`를 상태에 저장하고 재실행 때 재사용하므로 날이 바뀌어도 기존 행을 다시 계산해 수정하거나 삽입하지 않습니다.

처리 순서는 대상 확인 → 스키마 검사 → DB advisory lock → 로컬 파일 잠금 → **상태 파일 재조회·검증** → 필요한 비밀번호 입력/120개 BCrypt 계산 → SERIALIZABLE/39개 테이블 FOR UPDATE → 충돌 재검사/INSERT/검증/저널 fsync/COMMIT입니다. 입력/해시 중에는 테이블 행 잠금을 잡지 않습니다. 다만 전체 데이터 스캔·트랜잭션 구간의 잠금은 유지하므로 운영 DB 크기에 따라 다른 테넌트의 쓰기가 대기할 수 있습니다. 처리 시간의 상한은 운영 규모에서 미검증입니다.

`verify` 후 상태 디렉터리를 안전하게 백업합니다. 기존 plan revision 1 상태도 자동 업그레이드 없이 인식하며, 과거 생성 행을 새 시간 규칙으로 수정하지 않습니다. 그 행의 이미 만들어진 시간 문제는 소급 보정되지 않습니다. 비밀번호 입력/해시는 신규 삽입이 필요할 때만 수행합니다.

## 5. 안전한 정리와 재생성

```bash
demo_helper cleanup
# 삭제 예정 수량을 검토한 운영자가 15분 이내에 직접 실행
demo_helper cleanup --approve '<사전 조회가 출력한 실제 토큰>'
```

변경/추가 행, 누락, 외부 역참조, 대상·스키마 불일치는 기존과 같이 정리를 막습니다. 시연 사용이나 운영 스케줄러가 예약 상태 등을 바꾸면 이 조건에 걸릴 수 있습니다. 지문을 임의 갱신하거나 테넌트 단위 DELETE로 우회하지 않습니다. 운영 볼륨 초기화/복원으로 시연만 초기화하는 절차도 사용하지 않습니다. 정상 정리 후 동일 dataset으로 다시 dry-run/apply하면 UUID·이메일·수량은 같고 실제 DB ID·새 시각·비밀번호 해시는 다시 생성됩니다. 이것과 기존 APPLIED 상태에서 추가 삽입 없는 재실행을 구분합니다.

실패 시 README의 PREPARED/DELETING 복구 절차를 따릅니다. 상태 파일을 매번 같은 `/state`에 보관하고 프로세스 종료와 DB 잠금 해제를 확인하기 전에 `.lock`을 강제 삭제하지 않습니다.

## 6. 이번 실행으로 확인한 범위

전체 MySQL 통합·회귀 검사와 ARM64 helper 로컬 왕복 결과는 [안전성 결과](PRODUCTION-SAFETY-RESULTS.md)에 기록했습니다. Oracle 실호스트, 운영 계정 권한/UUID/DB명/실데이터 규모/잠금 시간은 **미검증**입니다. 실제 운영에 apply/cleanup, BE 변경, 배포를 수행하지 않았습니다.
