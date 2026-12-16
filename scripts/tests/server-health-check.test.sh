#!/usr/bin/env bash
# =============================================================================
# server-health-check.sh(매일 09:00 텔레그램) 테스트 — 가짜 docker·openssl·journalctl·systemctl·curl 을 PATH 앞에 두고 돌린다.
# 실제 도커·네트워크·텔레그램에 닿지 않는다. 가짜 sudo 는 운영 크론처럼 늘 거절한다(비밀번호를 물을 곳이 없다).
#
# 재현하는 사고(2026-12-16): 크론에는 비밀번호를 물을 곳이 없어 `sudo …` 세 곳이 매일 거절돼 빈 값이었다 — 인증서는 `date -d ""` 가
# '오늘 0시'라 'D-0' 거짓 경고, fail2ban·SSH 는 못 읽었는데 0. 5xx 는 응답 크기 칸까지 세어 오류가 없는 날에도 '252회' 경고.
#
# 실행:  bash scripts/tests/server-health-check.test.sh      (저장소 루트에서, 리눅스·Git Bash 둘 다)
# 이 파일은 scripts/tests/ 아래라 배포 때 서버로 복사되지 않는다(deploy 는 scripts/*.sh 만 복사).
# =============================================================================
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SUT="${SUT:-$ROOT/scripts/server-health-check.sh}"
DOMAIN="example.test"
PASS=0; FAIL=0

setup() {
  T="$(mktemp -d)"
  mkdir -p "$T/bin" "$T/home" "$T/backups" "$T/watch" "$T/work/nginx/ssl/live/$DOMAIN"
  echo "인증서 파일(내용은 안 읽힌다)" > "$T/work/nginx/ssl/live/$DOMAIN/cert.pem"
  echo dump > "$T/backups/db-20260101-0300.sql.gz"
  : > "$T/watch/watch-backend.state"
  : > "$T/sent.log"; : > "$T/sudo.log"

  cat > "$T/bin/sudo" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$FAKE_DIR/sudo.log"
echo "sudo: a terminal is required to read the password; either use the -S option to read from standard input or configure an askpass helper" >&2
echo "sudo: a password is required" >&2
exit 1
EOF
  cat > "$T/bin/df" <<'EOF'
#!/usr/bin/env bash
printf 'Filesystem      Size  Used Avail Use%% Mounted on\n/dev/sda1       100G   36G   64G  36%% /\n'
EOF
  cat > "$T/bin/free" <<'EOF'
#!/usr/bin/env bash
printf '               total        used        free\nMem:           10000        3000        7000\n'
EOF
  cat > "$T/bin/docker" <<'EOF'
#!/usr/bin/env bash
case "${1:-}" in
  inspect) echo "2026-12-14T08:07:00.123456789Z" ;;
  compose) if [ -f "$FAKE_DIR/nginx_log" ]; then cat "$FAKE_DIR/nginx_log"; else echo "no such service: nginx" >&2; exit 1; fi ;;
esac
exit 0
EOF
  # 서비스 중인 인증서(s_client) → 만료일(x509). x509 는 진짜처럼 받은 것이 없으면 실패한다.
  cat > "$T/bin/openssl" <<'EOF'
#!/usr/bin/env bash
case "${1:-}" in
  s_client) [ -f "$FAKE_DIR/served_cert_end" ] || { echo "connect: Connection refused" >&2; exit 1; }; cat "$FAKE_DIR/served_cert_end" ;;
  x509) end=$(cat); [ -n "$end" ] || { echo "unable to load certificate" >&2; exit 1; }; echo "notAfter=$end" ;;
esac
EOF
  cat > "$T/bin/journalctl" <<'EOF'
#!/usr/bin/env bash
if [ -f "$FAKE_DIR/journal_denied" ]; then
  echo "Hint: You are currently not seeing messages from other users and the system." >&2
  echo "-- No entries --"; exit "$(cat "$FAKE_DIR/journal_denied")"
fi
cat "$FAKE_DIR/ssh_journal"
EOF
  cat > "$T/bin/systemctl" <<'EOF'
#!/usr/bin/env bash
[ -f "$FAKE_DIR/f2b_dead" ] && exit 3
exit 0
EOF
  printf '#!/usr/bin/env bash\necho "Permission denied to socket (you must be root)" >&2; exit 255\n' > "$T/bin/fail2ban-client"
  cat > "$T/bin/curl" <<'EOF'
#!/usr/bin/env bash
for a in "$@"; do case "$a" in text=*) printf '%s\n' "${a#text=}" > "$FAKE_DIR/sent.log" ;; esac; done
echo '{"ok":true,"result":{}}'
EOF
  chmod +x "$T/bin/"*

  # 아무 문제 없는 날
  cert_days 45
  { access_lines 60 '200 560'; access_lines 3 '304 0'; access_lines 2 '404 512'; } > "$T/nginx_log"
  printf '%s\n' "Dec 16 03:11:02 host sshd[11]: Invalid user admin from 203.0.113.7 port 4001" \
                "Dec 16 03:11:04 host sshd[11]: Failed password for invalid user admin from 203.0.113.7 port 4001 ssh2" \
                "Dec 16 04:00:00 host sshd[12]: Accepted publickey for someone from 203.0.113.9 port 4100 ssh2" > "$T/ssh_journal"
  { ban_line '30 hours ago' 203.0.113.1; ban_line '5 hours ago' 203.0.113.2; } > "$T/fail2ban.log"
}
teardown() { rm -rf "$T"; }

# 만료가 N일 12시간 남은 인증서(반나절을 더해 실행 중 초가 넘어가도 D-N 이 흔들리지 않게)
cert_days() { LC_ALL=C TZ=UTC date -d "+$1 days +12 hours" '+%b %e %H:%M:%S %Y GMT' > "$T/served_cert_end"; }
# nginx main 로그 형식(nginx/nginx.conf log_format) 그대로 — "요청" 상태 크기 "리퍼러" "에이전트" "X-F-F"
access_lines() { local i; for ((i = 0; i < $1; i++)); do
  printf 'myplatform-nginx  | 203.0.113.5 - - [16/Dec/2026:08:00:00 +0900] "GET /api/x HTTP/2.0" %s "-" "Mozilla/5.0" "-"\n' "$2"; done; }
ban_line() { printf '%s,123 fail2ban.actions        [77]: NOTICE  [sshd] Ban %s\n' "$(date -d "$1" '+%F %T')" "$2"; }

run() {
  ( cd "$T/work" && env -u TELEGRAM_BOT_TOKEN -u TELEGRAM_CHAT_ID \
      PATH="$T/bin:$PATH" HOME="$T/home" FAKE_DIR="$T" WEBAUTHN_RP_ID="$DOMAIN" \
      TELEGRAM_BOT_TOKEN_RISK=fake-token TELEGRAM_CHAT_ID_RISK=1 \
      BACKUP_DIR="$T/backups" WATCH_STATE_DIR="$T/watch" WATCH_FALLBACK_DIR="$T/none" F2B_LOG="$T/fail2ban.log" \
      bash "$SUT" ) > "$T/out.log" 2>&1
  RC=$?
  MSG="$(cat "$T/sent.log")"
}

check() { # check <설명> <조건 명령...>
  local desc="$1"; shift
  if "$@"; then PASS=$((PASS+1)); echo "  ok   $desc"
  else FAIL=$((FAIL+1)); echo "  FAIL $desc"; echo "       --- 보낸 메시지 ---"; printf '%s\n' "$MSG" | sed 's/^/       /'; sed 's/^/       /' "$T/out.log" | tail -n 5; fi
}
has() { case "$MSG" in *"$1"*) return 0 ;; *) return 1 ;; esac; }
lacks() { ! has "$1"; }

echo "■ 아무 문제 없는 날 — 크론에서 sudo 가 거절돼도 '정상'이고 숫자가 실제 값이다"
setup; run
check "종료코드 0" test "$RC" -eq 0
check "제목이 '정상'" has "✅ 서버 일일 점검 — 정상"
check "경고가 하나도 없다" lacks "⚠️"
check "인증서는 지금 서비스 중인 것의 만료일(D-45)" has "인증서 만료까지 D-45"
check "오류 응답 0 — 응답 크기 560 을 오류로 세지 않는다" has "오류 응답(5xx, 24h): 0"
check "SSH 실패 2건(sudo 없이 읽는다)" has "SSH 실패 시도(24h): 2"
check "fail2ban 은 24시간 안 차단만 센다(1건)" has "fail2ban: SSH 차단 1건(24h)"
check "sudo 를 부르지 않는다" test ! -s "$T/sudo.log"
teardown

echo "■ 인증서"
setup; cert_days 10; run
check "14일 안이면 경고" has "⚠️ 인증서 만료 D-10"
check "제목이 '경고'" has "🚨 서버 일일 점검 — 경고"
teardown
setup; rm "$T/served_cert_end"; run
check "못 읽으면 'D-0' 이 아니라 '못 읽음'" has "인증서 만료일을 못 읽음"
check "지어낸 D-숫자가 없다" lacks "D-"
teardown

echo "■ 오류 응답(5xx)"
setup; access_lines 60 '502 157' >> "$T/nginx_log"; run
check "진짜 5xx 가 50건을 넘으면 경고" has "⚠️ nginx 5xx 응답 24h 동안 60회"
teardown
setup; access_lines 10 '502 157' >> "$T/nginx_log"; run
check "50건 이하면 숫자만 보인다" has "오류 응답(5xx, 24h): 10"
check "50건 이하는 경고가 아니다" lacks "⚠️"
teardown
setup; rm "$T/nginx_log"; run
check "nginx 기록을 못 읽으면 0 이 아니라 '못 읽음'" has "nginx 접속 기록을 못 읽음"
check "0 이라고 쓰지 않는다" lacks "오류 응답(5xx, 24h)"
teardown

echo "■ SSH 기록을 못 읽으면 0 이 아니라 '못 읽음'"
for rc in 0 1; do
  setup; echo "$rc" > "$T/journal_denied"; run
  check "권한 없음(종료코드 $rc) → 못 읽음" has "SSH 접속 기록을 못 읽음"
  check "권한 없음(종료코드 $rc) → 0 이라고 쓰지 않는다" lacks "SSH 실패 시도"
  teardown
done

echo "■ fail2ban"
setup; ban_line '2 hours ago' 203.0.113.3 >> "$T/fail2ban.log"; mv "$T/fail2ban.log" "$T/fail2ban.log.1"; : > "$T/fail2ban.log"; run
check "기록이 막 갈린 날(logrotate)엔 직전 파일의 24시간 안 차단도 센다" has "fail2ban: SSH 차단 2건(24h)"
teardown
setup; rm "$T/fail2ban.log"; run
check "기록을 못 읽으면 0 이 아니라 '못 읽음'" has "fail2ban 차단 기록을 못 읽음"
check "0건이라고 쓰지 않는다" lacks "SSH 차단"
teardown
setup; : > "$T/f2b_dead"; run
check "서비스가 멈췄으면 '차단 0건'이 아니라 경고" has "⚠️ fail2ban 이 돌고 있지 않다"
check "멈췄는데 건수를 말하지 않는다" lacks "SSH 차단"
teardown

echo; echo "결과: 통과 $PASS · 실패 $FAIL"
[ "$FAIL" -eq 0 ]
