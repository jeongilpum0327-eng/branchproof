# branchproof

**git은 문제없이 머지하는데 합치면 깨지는 브랜치를 찾아준다.** Java/Spring용.

AI 에이전트 10개가 브랜치 10개를 만들었고 전부 초록불이다. git도 다 머지해준다. 그런데 `main`이 컴파일이 안 되거나, 컴파일은 되는데 Spring이 부팅하다 죽는다. branchproof은 머지하기 전에 어떤 브랜치끼리 충돌하는지, 나머지는 어떤 순서로 머지할지, 뭘 고쳐야 하는지 알려준다.

## 머지 큐를 쓰고 있다면

- 머지 큐는 줄 선 순서대로 PR을 빌드하고 테스트한다. 계속 쓰면 된다. 테스트는 큐가 돌리고, branchproof은 돌리지 않는다.
- branchproof은 그보다 먼저, 열린 브랜치 전부를 한꺼번에 보고 어느 둘이 어느 줄에서 왜 충돌하는지 알려준다.
- 머지 큐가 없다면, PR 하나만 보는 CI로는 안 보이는 충돌을 찾아준다.

## 바로 해보기

JDK 17 이상, git 2.38 이상만 있으면 된다.

```
./build.sh
./demo.sh                                  # 브랜치 9개. git은 전부 머지해준다
./branchproof -C demo-shop --html report.html
```

## 사용법

```
branchproof                        # 아직 머지 안 된 로컬 브랜치 전부
branchproof 'agent/*' --base main  # 일부만
branchproof 'origin/*'           # 원격 브랜치. 방금 clone한 저장소에서는 기본으로 이걸 검사
branchproof --worktrees            # 작업 중인 worktree. 커밋 안 한 것도 포함
branchproof --prompts fixes/       # 보류된 브랜치마다 에이전트에게 줄 수정 지시문 생성
branchproof --json -               # 스크립트용. 보류가 있으면 종료 코드 1
```

fork에서 온 PR은 브랜치로 먼저 받으면 된다.

```
git fetch origin pull/12/head:pr-12 pull/15/head:pr-15
branchproof pr-12 pr-15
```

라이브러리 경로를 주면 더 많이 잡는다.

```
mvn dependency:build-classpath -Dmdep.outputFile=cp.txt
branchproof --classpath @cp.txt
```

저장소에는 아무것도 쓰지 않는다. 가상 머지는 임시 저장소에서만 한다.

## PR용 Flyway 검사

PR 두 개가 둘 다 `V7__` 마이그레이션을 추가했다. 둘 다 초록불이고 git도 둘 다 머지해주는데, 그다음에 Flyway가 안 뜬다. 이 GitHub Action은 그 전에 더 늦게 올라온 PR을 실패시키고 비어 있는 다음 번호를 알려준다.

```yaml
# .github/workflows/flyway.yml
name: Flyway versions
on:
  pull_request:
  workflow_dispatch:
permissions:
  contents: read
  pull-requests: read
jobs:
  flyway:
    runs-on: ubuntu-latest
    steps:
      - uses: jeongilpum0327-eng/branchproof@v0.3.1
```

Actions 탭에서 직접 실행하면 지금 겹치는 것을 전부 보여준다. GitHub API로 파일 이름만 읽고, 필요할 때만 Flyway 설정을 읽는다. 체크아웃, 빌드, 댓글, 쓰기 권한이 없다. 실패시키지 않고 알려주기만 하려면 `with:` 아래에 `mode: warn`을 넣는다.

먼저 올라온 PR은 번호를 그대로 쓰고 경고만 받는다. 둘 다 바꾸는 일을 막기 위해서다. 다른 PR이 바뀌었다고 검사가 저절로 다시 돌지는 않으니 새로 push하거나 다시 실행해야 한다.

순서도 본다. V10을 이미 실행한 DB는 나중에 온 V9를 거부하기 때문이다.

- base에 이미 V10이 있는데 이 PR이 V9를 추가함: 경고. 둘이 같은 릴리스로 나갈 수도 있어서 기본으로는 실패시키지 않는다. 막으려면 `order: fail`, 끄려면 `order: off`.
- 다른 열린 PR에 V9가 있는데 이 PR이 V10을 추가함: 어느 쪽이 먼저 나가야 하는지 결과 요약에 적어준다.

application 설정, Flyway 설정, `*Flyway*.java` 파일에서 `outOfOrder`를 켰거나 버전이 날짜면 순서는 말하지 않는다. 다른 곳에서 켰으면 `order: off`를 쓴다.

## 잡는 것

| 깨지는 시점 | 내용 |
|---|---|
| compile | 각 브랜치는 괜찮은데 합치면 `javac`가 거부하는 모든 것 |
| boot | 중복된 라우트, 컴포넌트 이름, `@Bean` 이름, JPA 엔티티 이름, Flyway 버전, 모호해진 의존성 주입 |
| request | `/orders/{id}`와 `/orders/{orderId}`처럼 변수 이름만 다른 라우트 |
| merge | 일반 git 충돌 |

## 원리

합쳤을 때만 생기고 각자에게는 없던 오류가 있으면 충돌이다. 모든 쌍을 메모리에서 머지하고 진짜 Java 컴파일러를 돌린 뒤, 각 브랜치가 원래 갖고 있던 오류를 뺀다. 그래서 라이브러리가 없거나 기존 오류가 있어도 상쇄된다.

두 브랜치의 영향이 모두 닿는 파일만 컴파일하고, 컴파일 충돌은 보고하기 전에 전체 컴파일로 확인한다. 마지막에는 같이 갈 수 있는 가장 큰 브랜치 묶음을 골라 통째로 다시 검사한다. 셋이 모여야 터지는 충돌도 여기서 잡힌다.

## 측정 결과

| 테스트 | 결과 |
|---|---|
| 한쪽은 메서드 이름 변경, 한쪽은 클래스 복사 (commons-lang, 80건). 정답은 따로 돌린 `javac` | 깨지는 32건 전부 발견, 오탐 0 |
| gson, commons-lang, spring-petclinic-rest의 실제 머지 커밋 62개 | 오탐 0, 컴파일 판정이 전체 재빌드와 모두 일치 |
| Conductor의 PR [#2094](https://github.com/conductor-oss/conductor/pull/2094)와 [#2046](https://github.com/conductor-oss/conductor/pull/2046), 2026년 12월 | 발견. 둘 다 Flyway V23을 추가하는데 git은 문제없이 머지함. 이후 #2094 작성자가 V24로 바꿨고, 충돌은 커밋 `1e85a84f2`에 남아 있음 |
| Spring AI와 Apache Fineract의 최근 열린 PR 60개씩, 2026년 12월 (3,201쌍, classpath 없음) | 숨은 충돌 0건, 일반 git 충돌 27건, 오탐 1건. 옮겨진 파일 때문이었고 이후 고침 |
| 데모 앱을 Spring Boot 3.5.7로 15가지 조합에서 빌드하고 실행 (`./verify-boot.sh`) | 15개 모두 예측대로. 충돌 4쌍은 깨졌고, base와 브랜치 9개와 안전 묶음은 정상 |
| 실제 프로젝트 9개의 main에 Spring 규칙 실행 (Conductor, DataHub, DolphinScheduler, Fineract, Halo, OpenMRS, ShenYu, Spring AI, ThingsBoard. Spring 클래스 5,131개), 2026년 12월 | v0.3.1은 오탐 0. v0.3.0은 오탐 3건, ThingsBoard에서는 멈춤 |
| 단위 케이스 (`./test.sh`) | 88/88, Action은 30/30 |

80건은 한 종류의 변경만 쓴 것이라 현실의 모든 충돌에 대한 검출률은 아니다. "오탐 0"도 위에 적은 테스트에서만 그렇다. v0.3.0까지는 커스텀 Qualifier 애노테이션, `@Fallback`, `@Bean(defaultCandidate = false)`, 라우트의 `version`, 상수로 쓴 이름, 끝의 `/`만 다른 라우트에서 오탐이 났다. 전부 고쳤고 테스트를 넣었다.

## 한계

- `NO CONFLICT FOUND`는 충돌을 못 찾았다는 뜻이지 안전하다는 증명이 아니다. UNDECIDED가 붙은 브랜치는 일부만 검사된 것이다.
- boot, request 규칙은 소스를 읽고 판단한다. 주입받는 파라미터에 모르는 애노테이션이 붙은 경우처럼 소스만으로 확실하지 않으면 넘어간다. Flyway 버전 중복, 모호한 주입, 변수 이름만 다른 라우트는 실제로 띄운 Spring Boot 3.5.7 앱에서 한 건씩 확인했다. 완전히 같은 라우트와 컴포넌트, `@Bean`, 엔티티 이름 중복은 아직 확인하지 않았다.
- 컴파일도 되고 부팅도 되는데 동작만 바뀐 경우는 못 잡는다. 테스트는 계속 필요하다.
- 어노테이션 프로세서를 돌리지 않아서 Lombok, MapStruct가 만든 코드가 얽힌 충돌은 놓칠 수 있다. 예를 들어 필드 이름을 바꿨는데 다른 브랜치가 옛 getter를 부르는 경우. 브랜치 하나에서 난 에러가 라이브러리나 생성 코드가 안 보여서 난 것일 수 있으면, 깨졌다고 하지도 숨기지도 않고 판단 보류(UNDECIDED)로 표시한다.
- `db/migration` 아래 폴더들은 한 Flyway 이력으로 본다. 폴더 이름이 DB 종류거나, base에서 이미 같은 버전을 같이 쓰거나, 앱에서 `flyway.locations`를 설정했으면 따로 본다.
- 못 잡는 것: 한쪽이 지운 빈을 다른 쪽이 주입받는 경우, 합쳐서 생기는 빈 순환 참조, `name` 필드 이름을 바꿨는데 다른 쪽이 `findByName` 같은 Spring Data 메서드를 쓰는 경우, `application.yml`에 같은 최상위 키를 각자 추가한 경우, 한쪽이 지운 설정값을 다른 쪽이 `@Value`로 읽는 경우.
- 상수로 만든 라우트와 이름, 모듈끼리 공유하는 빈은 검사하지 않는다.
- 라이브러리가 없으면 `javac` 자체가 특정 파일에서 죽을 때가 있다. 주로 JDK 17과 21에서 그렇다. 그 파일의 메서드 내용만 빼고 계속 검사하고, 어떤 파일인지 결과에 표시한다.
- Kotlin은 지원하지 않는다.
- `gh-pages`처럼 base와 공통 이력이 없는 브랜치는 건너뛰고 이름을 출력한다. 얕은 클론(shallow clone)은 먼저 `git fetch --unshallow`가 필요하다.
- 실행할 때마다 base 전체 컴파일부터 한다. commons-lang, 2코어, 브랜치 1개 기준으로 `--no-tests`는 약 7초, JUnit 없이 테스트까지 포함하면 약 25초 걸린다. 같은 컴퓨터에서 Spring AI(파일 1,665개)는 브랜치 60개에 3분, Fineract(5,945개)는 60개에 7분, DataHub(테스트 포함 6,123개)는 14개에 6분 걸렸다.
- 큰 프로젝트는 메모리가 필요하다. DataHub는 2GB로도 돌았고, 더 주면 빨라진다. `JAVA_TOOL_OPTIONS=-Xmx4g`로 늘린다.

## 라이선스

Apache License 2.0. [LICENSE](LICENSE) 참고.
