# 공개 시연 채용 접근 차단 구현·검증 보고서

검증일: 2026-11-29, Asia/Seoul. 작업 브랜치는 `feat/demo-workspace-access-policy`, 별도 worktree는 `calfit-demo-policy-worktree`입니다. 기존 BE/FE와 더미 생성기 worktree를 유지했습니다. 운영 접속/배포·Commit/Push/PR은 수행하지 않았습니다.

## 원격 기준과 변경 범위

작업 시작 시 origin/dev·origin/main을 fetch했습니다. origin/dev는 `7c55f73ad55324b2424895f37ae166c144774114`, origin/main은 현재 운영과 같은 `615c4bfc9f4da5747dc09006ccd8cece2e5d403d`입니다. 두 ref의 파일 내용 차이는 없었습니다. 저장소의 개발 브랜치 기준에 맞춰 origin/dev에서 요청한 이름의 브랜치를 만들었고 새 커밋은 만들지 않았습니다.

정책은 정확한 UUID `16f608ee-c91d-5ff1-a788-da19ef49d81b`를 기본 차단 집합에 고정합니다. 선택 설정은 추가만 가능하며 누락/빈 값/다른 UUID 설정으로 기본 차단을 제거할 수 없습니다. 잘못된 추가 UUID는 기동 실패입니다. DB 스키마, Entity 매핑, 기존 데이터, 더미 생성기, FE, 기존 CI/CD·품질 게이트·SpotBugs 기준 파일은 변경하지 않았습니다.

## 최종 변경 파일

경로는 이 worktree의 루트를 기준으로 합니다.

| 파일 | 변경 |
|---|---|
| `support/security/src/main/java/com/coffiness/calfit/support/security/PublicApplicationAccessPolicy.java` | 공통 UUID 정책, 고정 시연 UUID와 추가 설정 검증 |
| `support/security/build.gradle` | 기존 support:error 모듈 의존성 연결 |
| `core/core-api/src/main/java/com/coffiness/calfit/core/api/facade/recruitment/CareerFacade.java` | 공개 목록 제외, DB workspace/공고 소유자 검증, 상세/양식 404 |
| `core/core-api/src/main/java/com/coffiness/calfit/core/api/controller/v1/ApplicantPortalController.java` | DB에서 확인한 canonical workspace ID 사용 |
| `core/domain-applicant/src/main/java/com/coffiness/calfit/domain/applicant/ApplicantPortalService.java` | 가입·로그인의 조회/비밀번호 계산/JWT 발급 전 정책 검사 |
| `core/domain-application/src/main/java/com/coffiness/calfit/domain/application/ApplicationService.java` | 실제 공고 tenant를 매번 확인하고 생성 전 차단 |
| `core/domain-application/src/main/java/com/coffiness/calfit/domain/applicationFile/ApplicationFileService.java` | 업로드 준비·완료·다운로드 URL 발급 전 정책 검사 |
| `storage/db-core/src/main/java/com/coffiness/calfit/storage/db/core/application/ApplicationRepository.java` | application → recruitment 실제 tenant native 조회 |
| `storage/db-core/src/main/java/com/coffiness/calfit/storage/db/core/application/ApplicationFileRepository.java` | file → application → recruitment 실제 tenant native 조회 |
| `core/core-api/src/main/java/com/coffiness/calfit/core/api/config/TenantInterceptor.java` | APPLICANT의 직원 API 우회 차단, 기존 401 규약 유지 |
| `core/core-api/src/main/resources/application.yml` | 선택 추가 UUID 설정 |
| `docker-compose.prod.yml` | 선택 환경변수 전달 |
| `.env.example`, `.env.prod.example` | 선택 환경변수와 기본 차단 유지 설명 |
| `support/security/src/test/java/com/coffiness/calfit/support/security/PublicApplicationAccessPolicyTest.java` | 설정 누락/공백/교체 시도/추가 UUID/형식 오류 회귀 |
| `core/core-api/src/test/java/com/coffiness/calfit/api/regression/PublicApplicationAccessRegressionTest.java` | 실제 필터·서비스·H2로 공개 차단/기존 JWT/파일/정상 기능·부수 효과 회귀 |
| `docs/security/demo-public-application-policy.md` | 정책·캐시·운영 적용 절차 |
| `docs/security/demo-public-application-policy-validation.md` | 본 보고서 |
| `docs/security/demo-public-application-policy-results.json` | 최종 테스트 수와 품질 수치 |

같이 수정한 두 Java 파일에서 위치가 바뀌는 기존 SpotBugs 경고는 기준 파일을 갱신하지 않고 원인을 해소했습니다. CareerFacade 검색은 `Locale.ROOT`를 명시하고 ApplicationService의 JSON 파싱은 실제 checked 예외인 `JsonProcessingException`만 처리합니다. 잘못된 JSON을 null로 처리하는 동작은 유지합니다.

## 공개 채용 조회 차단

공개 목록과 search에서 시연 UUID를 제외합니다. 동일한 기업명·공고 제목을 가진 일반 UUID fixture는 그대로 노출되도록 검증합니다. 시연 직접 상세와 양식은 404이며, 다른 workspace 경로에 시연 공고 ID를 넣어도 404입니다. 일반 기업의 공개 상세/양식은 유지합니다. 공통 내부 OPEN 공고 집계 SQL이나 데이터 상태를 바꾸지 않았습니다.

## 가입·로그인·지원·파일 및 부수 효과

가입/로그인은 DB에서 확인한 workspace를 기준으로 검사하고, 제출은 실제 recruitments.tenant_id를 조회합니다. 파일은 요청 헤더 대신 파일/지원서에서 실제 공고까지 native 조인으로 확인합니다. 유효한 기존 형식의 APPLICANT JWT와 다른 테넌트 헤더로도 시연 제출/파일 요청을 허용하지 않습니다.

차단 요청 전후 H2 업무 테이블 전체 행을 비교합니다(ShedLock의 독립적인 스케줄러 lease 메타데이터 제외). S3Client, S3Presigner, EmailService, DomainEventPublisher는 외부 경계만 mock하여 호출 0을 검사합니다. 기존 파일 상태 변경, 신규 파일 행/지원서/지원자, 이벤트·메일·S3 HEAD/URL 발급의 부수 효과가 없음을 확인하는 검사입니다. 컨트롤러를 통하지 않는 서비스 호출도 검증합니다.

APPLICANT와 직원의 숫자 ID가 겹칠 수 있으므로 APPLICANT는 공개 흐름과 지원서/파일 준비·완료 POST에만 진입합니다. 직원 API를 통해 공개 제한을 우회할 수 없으며 기존 지원자 Excel/파일 권한 검사와 같은 401을 사용합니다. 공개 시연 가입/로그인/제출/업로드 정책은 403과 `error.customCode=PUBLIC_APPLICATION_DISABLED`를 사용합니다.

## 정상 기능·테넌트 권한 회귀

일반 UUID의 가입 → 로그인 → 지원서 생성, 파일 업로드 준비 → 완료 → HR 다운로드 흐름을 검증합니다. 시연 HR·면접관의 직원 로그인, 내부 공고 목록/상세, 내 워크스페이스/멤버십, 일정, 회의실/예약, KPI, 알림 API를 확인하고 OPEN 수가 바뀌지 않는지 비교합니다. 다른 기업 직원의 시연 tenant 헤더 위조는 기존 `TENANT_MISMATCH`로 거부됩니다.

Google Calendar·이메일·SSE·Toss 등의 기존 테스트와 설정은 전체 기존 게이트에 포함하며 실제 외부 서비스로 연결하지 않습니다. FE 지원자 클라이언트의 API 경로/인증 분리를 소스로 검토했고 FE를 수정하지 않았습니다.

## 설정·Compose 검증

설정 누락/빈 값/공백/다른 추가 UUID만 지정해도 기본 차단은 유지됩니다. 올바른 추가 UUID, 대소문자 정규화, 잘못된 UUID·축약형·쉼표의 빈 항목을 검증합니다. Compose는 실제 운영 파일 대신 예시 파일과 가상 값만 사용하여 빈 설정/추가 UUID 설정 두 경우 `config --quiet`를 통과했습니다. 이 검사는 컨테이너 기동이나 배포를 하지 않습니다.

## 전체 테스트·품질 게이트 결과

<!-- FINAL_RESULTS_START -->
**전체 `check qualityCheck` 통과**, 최종 실행 6분 9초입니다. JUnit 등록 **658개 중 성공 646개, 실패 0, 오류 0, 기존 비활성 12개**입니다. 새 HTTP 회귀 9개와 정책/설정 회귀 11개, 총 **20개 모두 성공**했습니다. 원본 수치와 suite 구분은 [결과 JSON](demo-public-application-policy-results.json)에 있습니다.

| 검사 | 최종 결과 |
|---|---:|
| 전체 LINE 커버리지 | 77.3510% (기준 75%) |
| 전체 BRANCH 커버리지 | 51.0944% (기준 47%) |
| SpotBugs 신규 / High / 상향 경고 | 0 / 0 / 0 |
| 기존 허용 경고 | 253건; 기준 파일 유지, 기존 2건 해소 |
| 분석 완전성·포맷·모듈 검사 | 통과 |
| 품질 게이트 자체 회귀 | 14개 통과 |
| 운영 Compose 선택 설정 문법 | 빈 값 / 추가 UUID 두 경우 통과 |

12개 건너뜀은 기존 `@Disabled` 테스트입니다. 미구현 관리자 구독 CSV 내보내기 6개, 최근 변경 조회 6개이며 이번에 새로 비활성화한 테스트는 없습니다. 이 12개 기능 검증은 **미실행**입니다. 별도 품질 게이트의 경고 허용·테스트 제외·커버리지 완화는 추가하지 않았습니다.
<!-- FINAL_RESULTS_END -->

고정 **Eclipse Adoptium 17.0.21.1+2 / Gradle 8.14.3**의 로컬 Linux/amd64 Docker 검증 환경을 사용했습니다. 의존성 다운로드 준비 단계 후 실제 전체 게이트는 `--offline`, `--network none`으로 실행합니다. 실제 환경변수/인증키는 사용하지 않습니다.

Windows bind mount의 클래스 읽기 병목을 확인한 뒤 동일 앱/테스트/설정 파일을 로컬 Linux 전용 볼륨으로 전달해 검증합니다. 문서 GIF/이미지만 snapshot에서 제외했으며 모든 Java 소스·테스트·classpath 리소스·Gradle 설정은 포함합니다. 테스트 태스크나 분석 대상 클래스를 제외하는 방식은 사용하지 않습니다. 최종 결과와 보고서는 원래 worktree로 내보냅니다.

검증 복사본과 worktree의 앱/테스트/설정 등 761개 파일이 동일함을 확인했습니다. 기능과 무관한 포맷터의 개행 변경은 최종 diff에서 제외했습니다.

결과를 보관한 뒤 검증 컨테이너와 이번 전용 소스/Gradle 캐시 볼륨을 정리했습니다. 기존 QA 컨테이너, 원본 BE의 미추적 `q`, FE와 더미 생성기 worktree는 유지했습니다.

네트워크 없는 컨테이너의 자기 hostname은 `--hostname calfit-demo-policy-test --add-host calfit-demo-policy-test:127.0.0.1`로 루프백에 매핑합니다. H2 콘솔의 호스트 확인이 가능하게 하는 실행 환경 설정이며 외부 네트워크를 열거나 H2 설정/원본 테스트를 바꾸지 않습니다.

실행한 전체 게이트의 핵심 명령은 다음과 같습니다. Windows 체크아웃의 gradlew 셸 줄바꿈 문제를 피하기 위해 동일 wrapper의 Java main을 호출했으며, 테스트/분석 작업을 제외하지 않았습니다.

```bash
java -classpath gradle/wrapper/gradle-wrapper.jar \
  org.gradle.wrapper.GradleWrapperMain --offline --no-daemon --max-workers=2 \
  '-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=2' \
  -PspotbugsMaxHeapSize=1g \
  -Porg.gradle.java.installations.auto-detect=false \
  -Porg.gradle.java.installations.auto-download=false \
  -Porg.gradle.java.installations.paths="$JAVA_HOME" check qualityCheck
```

기존 품질 기준은 LINE ≥75%, BRANCH ≥47%, High/new/escalated SpotBugs 0이며 분석 완전성과 품질 게이트 자체 회귀도 포함합니다. `build.gradle`, `quality.gradle`, `lint.gradle`, `gradle/quality/**`, CI workflow의 tracked diff는 없습니다. SpotBugs 기준 파일 SHA256은 `58B418B99F60EA73B2703721850AC7AA78902D7F204ADD8D90CC92762974CF46`입니다.

## 운영 적용 절차와 미검증 사항

구체적인 설정·배포 이후 확인 절차는 [정책/운영 절차](demo-public-application-policy.md)에 있습니다. 기본 차단에 새 필수 환경변수나 DB 작업은 필요하지 않으며, 기존 CI/CD에서 승인된 새 이미지로 반영해야 합니다. 현재 운영 커밋의 이미지에는 새 정책이 없습니다. 이번에는 Commit/Push/PR·운영 접속/배포를 수행하지 않았습니다.

다음은 **미검증/미실행**입니다.

- Oracle 실호스트·실제 운영 DB·새 버전의 ARM64 실행/이미지 발행·운영 배포
- 새 버전을 MySQL 운영 프로필 및 기존 1,397행 데이터셋과 연결한 전체 BE/FE 재시연
- 실제 Google/SMTP/Toss/R2, 운영 사용자 SSE 연결 및 실제 운영 CDN/프록시 캐시 상태/무효화
- 기존에 발급된 Presigned URL의 존재/만료·소급 무효화와 실제 저장소 객체 상태

현재 검증은 실제 Spring MVC/인증/서비스/Repository와 로컬 H2를 사용한 것이며, 외부 서비스는 mock입니다. 이미 발급된 URL은 저장소에서 만료될 때까지 별도 접근이 가능할 수 있습니다. 새 발급과 BE 완료 등록은 이 정책으로 차단하지만 기존 URL을 소급 회수하지 않습니다.

면접관의 비인가 지원서 조회 문제는 **별도 보안 개선 항목으로 유지**합니다. 이 변경은 APPLICANT 공개 흐름의 우회 경계를 보완하며, INTERVIEWER의 기존 지원서 목록/상세/칸반 권한 필터는 수정하지 않았습니다.
