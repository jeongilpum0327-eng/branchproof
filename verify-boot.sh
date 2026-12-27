#!/bin/bash
# branchproof의 예측이 맞는지 진짜 Spring Boot를 띄워서 확인한다.
# 사용법: branchproof 폴더에서  bash verify-boot.sh
# 임시 폴더에서만 작업하고, 기존 demo-shop은 건드리지 않는다.
set -u
RETRY_WAIT=${RETRY_WAIT:-20}
here=$(cd "$(dirname "$0")" && pwd)
home=""
for d in "$PWD" "$here"; do [ -f "$d/demo.sh" ] && home="$d" && break; done
[ -n "$home" ] || { echo "demo.sh가 안 보여. branchproof 폴더로 cd 한 다음 실행해."; exit 2; }

work=$(mktemp -d "${TMPDIR:-/tmp}/branchproof-boot.XXXXXX")
result="$home/verify-result.txt"
pid=""
stop() { [ -n "$pid" ] && kill "$pid" 2>/dev/null && wait "$pid" 2>/dev/null; pid=""; }
trap 'stop' EXIT
trap 'exit 130' INT TERM
say() { echo "$@" | tee -a "$result"; }
: > "$result"

if command -v mvn >/dev/null 2>&1; then MVN=mvn
else
  v=3.9.9; MVN="$home/.maven/apache-maven-$v/bin/mvn"
  if [ ! -x "$MVN" ]; then
    echo "Maven이 없어서 이 폴더의 .maven 안에 받는 중..."
    mkdir -p "$home/.maven"
    curl -fsSL "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$v/apache-maven-$v-bin.tar.gz" -o "$work/maven.tgz" \
      && tar -xzf "$work/maven.tgz" -C "$home/.maven" || { echo "Maven 다운로드 실패. 인터넷 연결 확인해."; exit 2; }
  fi
fi

bash "$home/demo.sh" "$work/shop" >/dev/null || { echo "데모 저장소 생성 실패"; exit 2; }
cd "$work/shop" || exit 2

pom() {
cat > pom.xml <<'X'
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>3.5.7</version>
    <relativePath/>
  </parent>
  <groupId>shop</groupId>
  <artifactId>shop</artifactId>
  <version>1</version>
  <properties><java.version>17</java.version></properties>
  <dependencies>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-jdbc</artifactId></dependency>
    <dependency><groupId>org.flywaydb</groupId><artifactId>flyway-core</artifactId></dependency>
    <dependency><groupId>com.h2database</groupId><artifactId>h2</artifactId><scope>runtime</scope></dependency>
  </dependencies>
  <build>
    <finalName>shop</finalName>
    <plugins><plugin><groupId>org.springframework.boot</groupId><artifactId>spring-boot-maven-plugin</artifactId></plugin></plugins>
  </build>
</project>
X
}

# attempt <로그 이름> <요청 경로> <브랜치...>
# state에 MERGE_FAIL, BUILD_FAIL, BOOT_FAIL, TIMEOUT 또는 HTTP 상태 코드를 남긴다.
attempt() {
  log="$work/$1.log"; route="$2"; shift 2
  : > "$log"
  git checkout -q --detach main && git clean -fdq || { state=MERGE_FAIL; return; }
  for b in "$@"; do
    git -c user.name=v -c user.email=v@localhost -c commit.gpgsign=false merge -q --no-edit "$b" >>"$log" 2>&1 || { git merge --abort 2>/dev/null; state=MERGE_FAIL; return; }
  done
  pom
  try=1
  until "$MVN" -B -q -U -DskipTests clean package >"$log.build" 2>&1 </dev/null; do
    # 다운로드가 끊긴 것만 다시 시도한다. 진짜 컴파일 오류는 바로 결과로 남긴다.
    if [ $try -ge 4 ] || ! grep -q "Could not transfer" "$log.build"; then cat "$log.build" >>"$log"; state=BUILD_FAIL; return; fi
    echo "Maven 다운로드가 끊김. $((try*RETRY_WAIT))초 뒤 다시 시도 ($try/3)"
    sleep $((try*RETRY_WAIT)); try=$((try+1))
  done
  cat "$log.build" >>"$log"
  java -Xmx256m -jar target/shop.jar --server.port=0 >>"$log" 2>&1 </dev/null &
  pid=$!
  n=0
  until grep -q "Started ShopApplication" "$log"; do
    if ! kill -0 "$pid" 2>/dev/null; then wait "$pid" 2>/dev/null; pid=""; state=BOOT_FAIL; return; fi
    n=$((n+1)); [ $n -gt 120 ] && { stop; state=TIMEOUT; return; }
    sleep 1
  done
  port=$(sed -n 's/.*Tomcat started on port[^0-9]*\([0-9][0-9]*\).*/\1/p' "$log" | head -1)
  state=$(curl -s -m 20 -o /dev/null -w '%{http_code}' "http://127.0.0.1:$port$route")
  sleep 1
  stop
}

ok=0; bad=0
# judge <설명> <기대 상태> <로그에 있어야 할 문구, 없으면 -> 
judge() {
  if [ "$state" = "$2" ] && { [ "$3" = "-" ] || grep -q "$3" "$log"; }; then
    ok=$((ok+1)); say "  맞음  $1  ($state)"
  else
    bad=$((bad+1)); say "  틀림  $1  (예측 $2, 실제 $state)"
    grep -E 'ERROR|WARN|Exception|Description|Caused by' "$log" | tail -6 | cut -c1-900 | sed 's/^/          /' | tee -a "$result"
  fi
}

echo "처음엔 Spring을 받느라 몇 분 걸릴 수 있어."
attempt base /health
if [ "$state" != 200 ]; then
  say "main부터 안 떠서 검증을 멈춤 ($state). 예측이 아니라 환경 문제일 가능성이 커."
  tail -15 "$log" | cut -c1-1500 | tee -a "$result"
  echo "전체 로그: $log"; exit 2
fi
say "[기준]"; judge "main 정상 부팅" 200 -

say "[각자 따로: 전부 정상이어야 함]"
for b in coupons refunds typed-order-id invoices toss-pay subscriptions order-status tracking docs; do
  attempt "alone-$b" /health "agent/$b"; judge "$b" 200 -
done

say "[합쳤을 때: 예측한 대로 깨져야 함]"
attempt flyway /health agent/coupons agent/refunds
judge "coupons + refunds: Flyway 버전 중복으로 부팅 실패" BOOT_FAIL "Found more than one migration with version"
attempt inject /health agent/subscriptions agent/toss-pay
judge "subscriptions + toss-pay: 빈 2개라 부팅 실패" BOOT_FAIL "expected single matching bean but found 2"
attempt route /orders/1/status agent/order-status agent/tracking
judge "order-status + tracking: 부팅은 되고 요청이 500" 500 "Ambiguous handler methods mapped"
attempt compile /health agent/invoices agent/typed-order-id
judge "invoices + typed-order-id: 컴파일 실패" BUILD_FAIL "cannot find symbol"

say "[안전하다고 한 5개를 전부 합침: 정상이어야 함]"
attempt safe /orders/1/status agent/docs agent/invoices agent/order-status agent/subscriptions agent/coupons
judge "docs + invoices + order-status + subscriptions + coupons" 200 -

say ""
say "결과: $((ok+bad))개 중 ${ok}개 맞음, ${bad}개 틀림"
echo "결과 파일: $result"
echo "로그 폴더: $work"
[ $bad -eq 0 ]
