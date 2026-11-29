# 시연 워크스페이스 공개 채용·지원 차단 정책

## 적용 대상과 기본 동작

`16f608ee-c91d-5ff1-a788-da19ef49d81b`는 공통 `PublicApplicationAccessPolicy`의 제거할 수 없는 기본 차단 UUID입니다. 기업명·공고 제목·이메일 문자열로 판정하지 않습니다. 설정 누락/빈 값/다른 UUID만 설정한 경우에도 이 대상은 차단됩니다. 현재 데이터셋의 상태, OPEN 공고 수, 구독 상태를 바꾸지 않습니다. DB 스키마/기존 데이터/더미 생성기는 변경하지 않습니다.

| 경로 | 차단 대상 동작 |
|---|---|
| `GET /api/v1/careers` 및 search | 시연 workspace를 응답에서 제외 |
| `GET /api/v1/careers/{workspaceId}` | 404 |
| `GET /api/v1/careers/{workspaceId}/recruitments/{recruitmentId}/apply-form` | 404; 실제 공고 tenant와 DB workspace/path 일치도 확인 |
| `POST /api/v1/workspaces/{workspaceId}/applicants/signup` | 403 / PUBLIC_APPLICATION_DISABLED |
| `POST /api/v1/workspaces/{workspaceId}/applicants/login` | 403 / PUBLIC_APPLICATION_DISABLED; JWT 발급 없음 |
| `POST /api/v1/applications` | 403 / PUBLIC_APPLICATION_DISABLED; 기존 APPLICANT JWT도 차단 |
| `POST /api/v1/application-files/presign-upload` | 403 / PUBLIC_APPLICATION_DISABLED; 기존 파일 변경/새 파일 행/URL 발급 이전 차단 |
| `POST /api/v1/application-files/complete` | 403 / PUBLIC_APPLICATION_DISABLED; S3 HEAD/업로드 완료 변경 이전 차단 |
| `GET /api/v1/application-files/{fileId}/presign-download` | 시연 공고 파일의 새 URL 발급 차단. APPLICANT는 내부 다운로드 API 자체 401, HR도 시연 파일은 403 |

정책은 컨트롤러 화면 숨김에 의존하지 않습니다. 지원자 가입/로그인, 지원서 생성, 파일 서비스의 실행 경계에서 검사합니다. 지원서는 native ownership 조회로 실제 recruitments.tenant_id를 확인하며, 파일은 file → application → recruitment 조인의 native 조회로 실제 공고 소유자를 확인합니다. 임의 `X-Tenant-ID`로 조회 대상이 바뀌기 전 이 검사를 수행합니다. 직원 내부 채용·대시보드 등에 사용하는 공통 공고 집계 쿼리는 변경하지 않습니다.

오류 응답 형식은 기존 규약을 유지합니다. 정책 403의 `error.code`는 `E403`이고 `error.customCode`가 `PUBLIC_APPLICATION_DISABLED`입니다. APPLICANT 내부 API 진입 거부는 기존 지원자 Excel/파일 권한 검사와 같은 401이며, 기존 테넌트 불일치는 기존 `TENANT_MISMATCH` customCode를 유지합니다.

## 설정과 기동 검증

추가 차단이 필요할 때만 선택 환경변수 `APP_PUBLIC_APPLICATION_ADDITIONAL_BLOCKED_WORKSPACE_IDS`에 쉼표로 구분한 정규 UUID를 지정합니다. `application.yml`, 운영 Compose, 두 환경변수 예시 파일에 이 선택 항목만 추가했습니다. 실제 운영 환경파일은 읽거나 변경하지 않았습니다.

```properties
# 기본 시연 UUID 차단에는 설정을 추가할 필요가 없음
APP_PUBLIC_APPLICATION_ADDITIONAL_BLOCKED_WORKSPACE_IDS=
# 추가 워크스페이스까지 차단할 때의 형식 예시
# APP_PUBLIC_APPLICATION_ADDITIONAL_BLOCKED_WORKSPACE_IDS=892ba039-b286-4466-9dc2-e26b7b4ed7f1
```

대소문자는 정규화하고 앞뒤 공백은 제거합니다. 잘못된 UUID, UUID 축약형, 중간/끝의 빈 항목은 기동 실패로 처리합니다. 누락/전체 빈 문자열은 추가 차단 없음이며 기본 시연 UUID 차단은 유지합니다. 이 옵션은 기본 차단 UUID를 교체하거나 비활성화하는 기능이 아닙니다.

## JWT·다른 API·캐시 검토

기존 JWT는 매 제출/파일 요청에서 현재 정책을 검사하므로 재발급이나 일괄 토큰 삭제 없이 차단됩니다. APPLICANT와 직원의 ID는 다른 테이블에서 생성되어 숫자가 겹칠 수 있습니다. `TenantInterceptor`는 APPLICANT의 진입 범위를 기존 공개 흐름과 POST 지원서/파일 업로드 준비/완료로 제한하여, 직원 ID와 같은 숫자의 APPLICANT JWT가 헤더를 위조해 내부 공고·양식 API로 우회하지 못하게 합니다. 직원의 단일 멤버십/헤더·경로 테넌트 검사는 유지합니다. 면접관의 별도 지원서 조회 권한 문제는 수정하지 않았습니다.

검토한 careers/지원/파일 경로에 애플리케이션 응답 캐시는 없으며, 공개 응답은 기존 Spring Security의 no-store 헤더를 유지합니다. 회귀 검사에서 성공 목록과 차단 상세 응답의 Cache-Control도 확인합니다. 새로운 응답에는 정책이 적용되지만 외부 CDN/프록시에 남아 있는 과거 응답은 BE가 회수할 수 없습니다. 운영 적용 때 아래 캐시 확인을 별도로 수행해야 합니다.

이미 발급된 S3/R2 Presigned URL은 저장소가 서명을 검증하는 독립 URL입니다. 새 BE는 새 발급/완료 등록을 차단하지만 과거 URL을 소급 무효화하지 않습니다. 이번 변경은 실제 버킷/객체/인증키를 변경하지 않습니다. 해당 URL이 있었다면 기존 만료까지 기다리거나 별도 저장소 운영 절차로 처리해야 합니다. 운영 버킷/URL 존재 여부는 접속하지 않아 미검증입니다.

## 운영자가 나중에 적용할 절차

이번 작업에서는 운영 접속/배포·Commit/Push/PR을 수행하지 않습니다. 아래는 검토 후 미래 적용 절차입니다.

1. 검증 보고서와 변경 파일을 검토합니다. 기존 CI/CD의 고정 Temurin/Gradle·전체 테스트·포맷·커버리지·SpotBugs 게이트를 그대로 통과한 후 기존 이미지 발행/승인 배포 절차를 사용합니다. 구 운영 이미지에는 이 정책이 없으므로 소스/설정 파일만 배치하는 것으로 차단되지 않습니다.
2. 기본 시연 UUID만 차단할 때 새 필수 비밀/환경변수/DB 작업은 없습니다. 추가 UUID 차단이 필요할 때만 운영자가 선택 값을 실제 환경파일에 추가하고 변경된 Compose를 기존 절차로 적용합니다. 잘못된 값으로 새 컨테이너가 기동하지 않으면 값을 수정하며 검증을 끄지 않습니다.
3. 배포 승인 이후 운영자가 공개 목록/search에서 시연 UUID가 없는지, 직접 상세·양식이 404인지, 기존 APPLICANT 토큰의 제출/업로드/완료가 403인지 확인합니다. 일반 기업에서 쓰기 검증은 실제 지원서를 만들지 않는 별도 승인된 검증 범위에서 수행합니다.
4. careers 목록·시연 직접 URL/양식 경로의 기존 CDN/프록시 캐시가 있다면 해당 캐시를 제거하고 `Cache-Control: no-store` 및 edge 우회 응답도 확인합니다. 실제 캐시 설정·무효화는 이번에 수행하지 않았습니다.
5. 시연 HR·면접관의 직원 로그인·내부 공고/대시보드/일정·회의실, 일반 기업 공개 채용이 유지되는지 확인합니다. 기존 데이터/OPEN 통계를 변경하거나 초기화할 필요가 없습니다. 이전 이미지로 롤백하면 공개 차단도 사라지므로 이 점을 롤백 판단에 포함합니다.

기존 배포 디렉터리에서 승인된 새 GHCR digest가 별도 `.env.image`에 준비된 뒤 사용할 명령 형식은 다음과 같습니다. **아래 명령은 이번에 실행하지 않았습니다.** `.env.prod` 원문이나 `docker compose config` 출력을 로그에 공개하지 않습니다.

```bash
docker compose --env-file .env.prod --env-file .env.image \
  -f docker-compose.prod.yml pull core-api
docker compose --env-file .env.prod --env-file .env.image \
  -f docker-compose.prod.yml up -d --no-deps --no-build --pull never core-api
```

기본 시연 UUID 차단은 새 이미지의 코드로 적용됩니다. 추가 UUID 설정을 사용할 때는 변경된 Compose의 선택 환경변수 전달도 함께 필요합니다. 현재 운영 커밋 `615c4bfc9f4da5747dc09006ccd8cece2e5d403d`의 이미지는 새 정책을 포함하지 않습니다. 가능하면 새 정책의 배포·차단 확인을 시연 데이터 운영 추가보다 먼저 완료합니다. MySQL 재생성/호스트 포트 개방/스키마 변경은 필요하지 않습니다.

현재 로컬 테스트/게이트 실행 결과와 미검증 범위는 [검증 보고서](demo-public-application-policy-validation.md)에 기록합니다.
