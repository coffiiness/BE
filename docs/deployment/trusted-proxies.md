# Cloudflare Tunnel 신뢰 프록시(Trusted Proxies) 설정

운영 구조: 방문자 → Cloudflare → Cloudflare Tunnel → Oracle 호스트 cloudflared → `127.0.0.1:8080` → Docker `core-api`.
Spring Boot가 관측하는 직접 연결 peer는 방문자가 아닌 cloudflared 경로의 주소. 설정이 없으면
모든 방문자가 같은 peer로 집계되어 로그인 IP 예산(10회/분)과 SSE 연결 시도 예산(60회/분)을 공유.
잘못된 로그인 10회만으로 전체 로그인이 1분간 차단될 수 있는 상태.

## 동작 요약

| 항목 | 내용 |
| --- | --- |
| 운영자 변수 | `.env.prod`의 `APP_ABUSE_TRUSTED_PROXIES` |
| 컨테이너 변수 | Compose가 `APP_ABUSE_TRUSTEDPROXIES`로 전달(Spring `app.abuse.trusted-proxies` 바인딩 이름) |
| 미설정·빈 값 | 신뢰 프록시 없음. 실제 TCP peer 주소로 Rate Limit. 정상 기동 |
| 형식 | 쉼표 구분 CIDR 또는 단일 주소. 앞뒤 공백·빈 항목 무시 |
| 잘못된 값 | 시작 실패(fail-fast). 형식 오류, 접두 길이 오류, IPv4 `/24`·IPv6 `/64`보다 넓은 범위(`/0`, `0.0.0.0/1`+`128.0.0.0/1` 분할, `/8` 등) |
| IPv6 방문자 | `/64` 단위로 Rate Limit 집계(같은 `/64` 내 주소 교체로 예산 우회·키 고갈 방지) |
| 신뢰 peer 요청 | 단일 리터럴 `CF-Connecting-IP`만 방문자 주소로 사용 |
| 헤더 누락·이상 | 신뢰 peer 자신의 주소 사용(임의 주소 생성 없음) |
| 비신뢰 peer 요청 | `CF-Connecting-IP`, `X-Forwarded-*`, `Forwarded` 무시 및 Forwarded 계열 제거 |
| 사용하지 않는 헤더 | `CF-Connecting-IPv6`, `X-Real-IP`, `X-Forwarded-For`(Rate Limit 식별 용도로 미사용) |

`SERVER_FORWARDHEADERSSTRATEGY=framework`라도 Rate Limit 주소는 Forwarded 처리 **이전의 소켓 peer**로
판정. 신뢰 peer에서만 Spring `ForwardedHeaderFilter`가 X-Forwarded-* 값을 요청 정보(scheme, remoteAddr)에 반영하고,
비신뢰 peer는 해당 헤더 제거만 수행. `native` 전략은 시작 단계에서 거절.

주의: Cloudflare는 방문자가 보낸 `X-Forwarded-For` 뒤에 주소를 덧붙이므로, 신뢰 peer 요청에서 Forwarded 처리 후의
`request.getRemoteAddr()`·Host·scheme 값은 방문자가 영향을 줄 수 있는 값. 보안 판단(Rate Limit, 접근 제어)에는
사용 금지이며 현재 BE는 소켓 peer 기반 `ClientAddress` 속성만 사용(2026-12-02 코드 전수 확인).

컨테이너 변수는 Spring 문서상 표준 형식(`APP_ABUSE_TRUSTEDPROXIES`)으로 전달. 밑줄 표기
`APP_ABUSE_TRUSTED_PROXIES`도 Spring 레거시 환경변수 매핑으로 같은 값이 바인딩됨을 테스트로 확인했으나,
두 이름을 동시에 다른 값으로 주는 혼선 방지를 위해 Compose 매핑 한 곳만 사용.

## 1. 읽기 전용 사전 점검 (운영 서버)

```bash
# cloudflared 실행 방식 확인(systemd 서비스 또는 컨테이너)
systemctl status cloudflared --no-pager
ps -o pid,user,args -C cloudflared
docker ps --format '{{.Names}} {{.Image}}' | grep -i cloudflared || true

# Tunnel origin 확인(호스트 systemd 방식이면 http://127.0.0.1:8080 기대)
sudo grep -nE 'service:|hostname:' /etc/cloudflared/config.yml 2>/dev/null || true

# 8080이 loopback에만 바인딩되었는지, docker-proxy 사용 여부
sudo ss -ltnp '( sport = :8080 )'
ps -o pid,args -C docker-proxy | grep -- '-host-port 8080' || echo 'docker-proxy 미사용(iptables 경로)'

# core-api가 연결된 네트워크의 subnet/gateway
project=calfit-oracle
docker network inspect "${project}_application" -f '{{range .IPAM.Config}}subnet={{.Subnet}} gateway={{.Gateway}}{{end}}'
```

## 2. Spring Boot가 관측하는 실제 TCP peer 측정

추측값 금지. 공개 API 주소로 요청을 보내는 동안 core-api 네트워크 네임스페이스에서 연결 상대를 확인.

```bash
cid=$(docker ps -q --filter label=com.docker.compose.project=calfit-oracle --filter label=com.docker.compose.service=core-api)
pid=$(docker inspect -f '{{.State.Pid}}' "$cid")
# 다른 터미널(또는 외부 PC)에서: curl -sS -o /dev/null https://API주소/api/v1/careers
sudo nsenter -t "$pid" -n ss -Htn state established '( sport = :8080 )'
```

출력의 Peer Address(예: `172.19.0.1:41234`)가 cloudflared 경로의 실제 peer. 여러 번 측정해 항상 같은 주소인지 확인.
`nsenter`는 호스트의 `ss`를 사용하므로 런타임 이미지에 `ss`가 없어도 동작. 대안으로 컨테이너의
`/proc/net/tcp6` 확인 가능(Java dual-stack 소켓이라 IPv4 peer가 `::ffff:a.b.c.d` 형태로 기록되며,
로컬 포트 8080은 `:1F90`, 상태 `01`이 ESTABLISHED).
일반적인 호스트 systemd cloudflared + docker-proxy 구성에서는 application 네트워크 gateway가 관측되지만,
Docker 설정(userland-proxy, IPv6, cloudflared 컨테이너 방식)에 따라 달라질 수 있으므로 **실측값만 사용**.
cloudflared를 컨테이너로 실행해 `http://core-api:8080`으로 연결한다면 peer는 cloudflared 컨테이너 주소이며,
이 경우 해당 컨테이너에 고정 IP를 부여하고 그 주소의 `/32`만 사용.

## 3. CIDR 선택

- IPv4는 측정 주소의 `/32`, IPv6는 `/128` 우선.
- 금지: `0.0.0.0/0`, `::/0`(시작 실패로 차단), Cloudflare 전체 공개 대역, 전체 사설 대역(10/8, 172.16/12, 192.168/16),
  Docker 전체 네트워크 대역.
- 신뢰 peer는 `CF-Connecting-IP`를 임의로 정할 수 있는 주체. 같은 호스트의 다른 컨테이너가 그 주소를 쓰지 않는지 확인.

## 4. 설정 적용 (운영 승인 후)

```bash
cd /opt/calfit/BE   # 실제 운영 경로
# .env.prod 편집: APP_ABUSE_TRUSTED_PROXIES=<실측 peer>/32
# 전체 config는 출력·저장 금지. 해당 줄만 확인.
docker compose --env-file .env.prod --env-file .env.image -f docker-compose.prod.yml config \
  | grep -n 'APP_ABUSE_TRUSTEDPROXIES'
# 기존 배포 절차(15-9/15-11)에 따라 core-api만 재생성
docker compose --env-file .env.prod --env-file .env.image -f docker-compose.prod.yml \
  up -d --no-deps --no-build --pull never core-api
docker exec "$(docker ps -q --filter label=com.docker.compose.service=core-api)" printenv APP_ABUSE_TRUSTEDPROXIES
```

값이 잘못되면 core-api가 시작 단계에서 종료(`Invalid trusted proxy CIDR`). health check 실패 시 기존 15-11 롤백 절차 적용.

## 5. Origin 직접 접근 차단 확인

```bash
sudo ss -ltn '( sport = :8080 )'          # 127.0.0.1:8080만 존재해야 함
# 외부 PC에서(실패해야 정상)
curl -sS --max-time 5 http://<서버 공인 IP>:8080/api/v1/careers || echo blocked
```

OCI NSG 인바운드는 SSH 22만 허용. 3306 미공개 확인. 직접 접근 경로가 있으면 신뢰 peer 판정과 무관하게 차단 우선.

## 6. 방문자 IP 분리와 위조 방지 검증 (배포 후, 유한 요청)

존재하지 않는 테스트 이메일만 사용(실제·시연 계정 잠금 방지).

```bash
api=https://API주소/api/v1
for i in $(seq 1 11); do
  curl -s -o /dev/null -w '%{http_code}\n' -H 'Content-Type: application/json' \
    -d "{\"email\":\"ratelimit$i@example.invalid\",\"password\":\"x-invalid-password\"}" "$api/users/login"
done                    # 네트워크 A: 400 ×10 후 429(Retry-After 포함)
# 같은 시점 다른 네트워크 B(예: 모바일 테더링)에서 1회: 400이면 방문자별 분리 성공(설정 전에는 429)
# 네트워크 A에서 위조 헤더 추가: Cloudflare가 CF-Connecting-IP를 덮어쓰므로 계속 429여야 정상
curl -s -o /dev/null -w '%{http_code}\n' -H 'CF-Connecting-IP: 198.51.100.200' -H 'X-Forwarded-For: 198.51.100.201' \
  -H 'Content-Type: application/json' -d '{"email":"ratelimit99@example.invalid","password":"x"}' "$api/users/login"
```

## 7. IPv6 및 Pseudo IPv4

- Cloudflare Network 설정의 Pseudo IPv4가 Off이면 IPv6 방문자의 `CF-Connecting-IP`는 IPv6 주소(표기 정규화 후 `/64` 단위 집계).
  같은 `/64`를 쓰는 여러 방문자는 예산을 공유하며, 대규모 분산 공격은 BE 단독으로 막지 않으므로 필요 시 Cloudflare Rate Limiting 규칙 병행.
- `Overwrite Headers`이면 `CF-Connecting-IP`가 Class E 가상 IPv4로 교체되고 원 주소는 `CF-Connecting-IPv6`로 전달.
  BE는 `CF-Connecting-IPv6`를 사용하지 않으므로 가상 IPv4 단위 집계. 설정값을 운영 기록에 남길 것.
- IPv4-mapped IPv6(`::ffff:a.b.c.d`)는 IPv4와 같은 방문자로 집계.

## 8. 롤백

`.env.prod`의 `APP_ABUSE_TRUSTED_PROXIES=` 빈 값으로 복원 후 core-api만 재생성. 이 상태는 기존 동작(peer 기준 집계)과 동일.

이전 이미지로 core-api를 되돌리는 경우(15-11): 새 Compose는 미설정 시 `APP_ABUSE_TRUSTEDPROXIES=""`를 항상 전달.
이전 코드도 빈 문자열은 정상 기동(바인딩 테스트로 확인). 단, 공백·쉼표만 있는 값이나 공백이 섞인 목록은 이전 코드에서
시작 실패하므로 이전 이미지로 롤백할 때는 `.env.prod`의 해당 값을 완전히 비우거나 공백 없이 기재.

## 격리 환경 검증 범위

격리 Docker 환경에서 실제 Compose 렌더링·컨테이너 환경 전달·Spring 바인딩·peer 판정·헤더 위조 차단·
로그인/SSE IP 예산 분리를 검증. 운영 Oracle의 실제 peer, Cloudflare 헤더 신뢰성, Tunnel 경유 동작은 운영 실측 필요.
