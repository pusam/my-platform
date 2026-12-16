#!/usr/bin/env bash
# =============================================================================
# 서버 일일 헬스체크 + 텔레그램 알림
# - 디스크/메모리 사용률
# - fail2ban 차단 현황
# - 인증서 만료일
# - DB 백업 신선도
# - SSH 실패 시도 · 사이트 오류 응답(5xx) 수
#
# ⚠ `sudo` 를 쓰지 말 것 (2026-12-16). 크론에는 비밀번호를 물을 곳이 없어 매번 거절되고, 오류를 버리면 빈 값이 된다 —
#   멀쩡한 인증서에 '만료 D-0' 경고가 매일 나갔고(`date -d ""` 는 오늘 0시다), 차단·SSH 실패는 못 읽었는데 0 으로 나갔다.
#   아래 값은 전부 sudo 없이 읽힌다. 못 읽은 값은 0 이 아니라 '못 읽음' 경고로 낸다.
#   회귀: scripts/tests/server-health-check.test.sh
#
# 권장: cron 매일 09:00
#   0 9 * * * cd /home/dev/my-platform && set -a && . ./.env && set +a && bash scripts/server-health-check.sh >> /var/log/myplatform-health-check.log 2>&1
#   (리다이렉트 필수 — 텔레그램 전송이 실패하면 그 사실이 이 로그에만 남는다)
#
# ⚠⚠ `.env` 소싱은 반드시 POSIX 형(`. ./.env`)으로 — `source` 를 쓰지 말 것 (2026-08-31 사고).
#   크론은 명령 라인을 /bin/sh(=우분투에선 dash)로 실행하는데 `source` 는 bash 전용이라
#   `source: not found` 로 체인이 첫 단계에서 죽는다. 리다이렉트는 마지막 명령에만 걸려 있어
#   로그조차 안 남는다. 실제로 이 헤더의 옛 주석(`source .env`)이 크론탭에 복사돼
#   **이 헬스체크와 03:00 DB 백업이 4개월간(4/23~8/31) 무음으로 한 번도 안 돌았다** —
#   이 스크립트 안의 "백업 신선도 감시"가 감시 대상과 같은 버그로 같이 죽어 있었다.
# =============================================================================

set -u

# .env 에서 토큰 로드 (cron 에서 실행 시 호출자가 미리 source 해줘야 함)
TOKEN="${TELEGRAM_BOT_TOKEN_RISK:-${TELEGRAM_BOT_TOKEN:-}}"
CHAT="${TELEGRAM_CHAT_ID_RISK:-${TELEGRAM_CHAT_ID:-}}"
DOMAIN="${WEBAUTHN_RP_ID:-dhkim-lab.duckdns.org}"
BACKUP_DIR="${BACKUP_DIR:-$HOME/backups}"
F2B_LOG="${F2B_LOG:-/var/log/fail2ban.log}"

ALERTS=()
INFO=()

# ---- 디스크 사용률 ----
DISK_USE=$(df -h / | awk 'NR==2 {gsub(/%/,"",$5); print $5}')
INFO+=("💾 디스크: ${DISK_USE}% 사용")
if [ "$DISK_USE" -ge 80 ]; then
  ALERTS+=("⚠️ 디스크 사용률 ${DISK_USE}% — 80% 초과")
fi

# ---- 메모리 ----
MEM_USE=$(free | awk '/Mem:/ {printf "%.0f", $3/$2*100}')
INFO+=("🧠 메모리: ${MEM_USE}%")
if [ "$MEM_USE" -ge 90 ]; then
  ALERTS+=("⚠️ 메모리 사용률 ${MEM_USE}% — 90% 초과")
fi

# ---- 도커 컨테이너 ----
UNHEALTHY=$(docker ps --filter health=unhealthy --format '{{.Names}}' 2>/dev/null)
RESTARTING=$(docker ps --filter status=restarting --format '{{.Names}}' 2>/dev/null)
EXITED=$(docker ps -a --filter status=exited --format '{{.Names}}' 2>/dev/null | tr '\n' ' ')
[ -n "$UNHEALTHY" ]   && ALERTS+=("⚠️ unhealthy 컨테이너: $UNHEALTHY")
[ -n "$RESTARTING" ]  && ALERTS+=("⚠️ restarting 컨테이너: $RESTARTING")

# ---- nginx 재생성 누락 (2026-09-02 사고) ----
# 배포는 backend 를 항상 recreate 하고, 같은 스크립트가 nginx 도 recreate 한다. nginx 의 Created 가 backend 보다
# 하루 넘게 오래됐다면 배포의 nginx 재생성 줄이 안 도는 것이다 — 8/20~9/2 에 ssh heredoc 안 `docker compose run` 이
# 남은 스크립트를 stdin 으로 삼켜 그랬고(nginx 는 7/8 생성 그대로), 설정 재로드는 `docker restart` 가 대신해
# 어느 화면에도 안 보였다. 백엔드는 도커를 못 보므로 이 크론이 잡는다.
NGINX_CREATED=$(docker inspect -f '{{.Created}}' myplatform-nginx 2>/dev/null)
BACKEND_CREATED=$(docker inspect -f '{{.Created}}' myplatform-backend 2>/dev/null)
if [ -n "$NGINX_CREATED" ] && [ -n "$BACKEND_CREATED" ]; then
  # 소수점 이하 나노초를 떼고 파싱 (2026-09-02T06:13:55.462284065Z → 2026-09-02T06:13:55Z)
  NGINX_TS=$(date -d "${NGINX_CREATED%%.*}Z" +%s 2>/dev/null || echo 0)
  BACKEND_TS=$(date -d "${BACKEND_CREATED%%.*}Z" +%s 2>/dev/null || echo 0)
  LAG_H=$(( (BACKEND_TS - NGINX_TS) / 3600 ))
  INFO+=("🔁 nginx 생성: backend 보다 ${LAG_H}시간 이전 (같은 배포면 0)")
  if [ "$LAG_H" -gt 24 ]; then
    ALERTS+=("⚠️ nginx 가 backend 보다 ${LAG_H}시간 전에 생성됨 — 배포의 nginx 재생성이 건너뛰어지고 있다 (deploy.yml NGINX_SKIP 사유 / heredoc stdin 삼킴 확인)")
  fi
else
  ALERTS+=("⚠️ nginx/backend 컨테이너 생성 시각을 못 읽음 (docker inspect 실패) — '정상'이 아니라 '모름'")
fi

# ---- fail2ban ----
# 차단 수는 기록 파일에서 센다 — fail2ban-client 는 root 만 쓸 수 있다. 기록은 주 1회 갈리므로 직전 파일(.1)까지 본다.
# 멈춘 fail2ban 은 기록도 안 남겨 '0건'처럼 보인다 — 그래서 도는지부터 본다.
if command -v fail2ban-client >/dev/null 2>&1; then
  if ! systemctl is-active --quiet fail2ban; then
    ALERTS+=("⚠️ fail2ban 이 돌고 있지 않다 — systemctl status fail2ban 확인")
  elif [ ! -r "$F2B_LOG" ]; then
    ALERTS+=("⚠️ fail2ban 차단 기록을 못 읽음($F2B_LOG) — '0건'이 아니라 '모름'")
  else
    F2B_BANS=$(cat "$F2B_LOG.1" "$F2B_LOG" 2>/dev/null \
                | awk -v since="$(date -d '24 hours ago' '+%F %T')" '($1 " " $2) >= since && /\[sshd\] Ban / {n++} END {print n+0}')
    INFO+=("🛡 fail2ban: SSH 차단 ${F2B_BANS}건(24h)")
  fi
fi

# ---- 인증서 만료일 ----
# 파일이 아니라 nginx 가 지금 내주는 인증서를 본다 — 갱신됐는데 nginx 가 옛 것을 들고 있으면 파일만 봐서는 모른다.
CERT_END=$(timeout 15 openssl s_client -connect 127.0.0.1:443 -servername "$DOMAIN" </dev/null 2>/dev/null \
            | openssl x509 -noout -enddate 2>/dev/null | cut -d= -f2)
CERT_END_TS=""
[ -n "$CERT_END" ] && CERT_END_TS=$(date -d "$CERT_END" +%s 2>/dev/null)
if [ -z "$CERT_END_TS" ]; then
  ALERTS+=("⚠️ 인증서 만료일을 못 읽음(${DOMAIN} 443 응답 확인) — '정상'이 아니라 '모름'")
else
  DAYS=$(( (CERT_END_TS - $(date +%s)) / 86400 ))
  INFO+=("🔒 인증서 만료까지 D-${DAYS}")
  if [ "$DAYS" -lt 14 ]; then
    ALERTS+=("⚠️ 인증서 만료 D-${DAYS} — certbot 갱신 확인 필요")
  fi
fi

# ---- DB 백업 신선도 ----
if [ -d "$BACKUP_DIR" ]; then
  LAST_BACKUP=$(ls -1t "$BACKUP_DIR"/db-*.sql.gz 2>/dev/null | head -1)
  if [ -z "$LAST_BACKUP" ]; then
    ALERTS+=("⚠️ DB 백업 파일이 없습니다: $BACKUP_DIR")
  else
    AGE_HOURS=$(( ( $(date +%s) - $(stat -c %Y "$LAST_BACKUP") ) / 3600 ))
    SIZE=$(du -h "$LAST_BACKUP" | cut -f1)
    INFO+=("💿 마지막 백업: ${AGE_HOURS}시간 전 (${SIZE})")
    if [ "$AGE_HOURS" -gt 30 ]; then
      ALERTS+=("⚠️ DB 백업이 ${AGE_HOURS}시간 전 (정상은 24시간 이내)")
    fi
  fi
fi

# ---- 5분 감시(watch-backend.sh)가 돌고 있나 (2026-11-10) ----
# 감시는 정상 회차에 로그를 남기지 않아 크론 줄이 죽어도 티가 안 난다. 대신 매 회차 상태 파일을 다시 쓰므로,
# 그 수정 시각이 15분 넘게 멈췄으면 감시가 안 도는 것이다. 상태 파일이 아예 없으면(설치 전) 조용히 넘어간다.
# 대체 위치(/dev/shm)에만 쓰고 있으면 홈 쪽 디스크에 쓰지 못하는 것이다.
WATCH_STATE="${WATCH_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/myplatform}/watch-backend.state"
WATCH_FALLBACK="${WATCH_FALLBACK_DIR:-/dev/shm/myplatform-watch-$(id -u)}/watch-backend.state"
WATCH_NEWEST=""
for f in "$WATCH_STATE" "$WATCH_FALLBACK"; do
  if [ -f "$f" ] && { [ -z "$WATCH_NEWEST" ] || [ "$f" -nt "$WATCH_NEWEST" ]; }; then WATCH_NEWEST="$f"; fi
done
if [ -n "$WATCH_NEWEST" ]; then
  WATCH_AGE_MIN=$(( ( $(date +%s) - $(stat -c %Y "$WATCH_NEWEST") ) / 60 ))
  INFO+=("👁 5분 감시: 마지막 회차 ${WATCH_AGE_MIN}분 전")
  if [ "$WATCH_AGE_MIN" -gt 15 ]; then
    ALERTS+=("⚠️ 5분 감시(watch-backend.sh)가 ${WATCH_AGE_MIN}분째 돌지 않는다 — crontab 줄과 ~/logs/watch-backend.log 확인")
  fi
  if [ "$WATCH_NEWEST" = "$WATCH_FALLBACK" ]; then
    ALERTS+=("⚠️ 5분 감시가 상태를 대체 위치($WATCH_FALLBACK)에만 쓰고 있다 — 홈 쪽 디스크·권한 확인")
  fi
fi

# ---- SSH 의심 시도 (지난 24h) ----
# 권한이 없으면 journalctl 은 종료코드 0 으로 '-- No entries --' 만 주고 이유를 표준오류로 말한다 — 그때 0 이라고 쓰지 않는다.
if SSH_ERR=$(journalctl -u ssh --since "24 hours ago" --no-pager 2>&1 >/dev/null) && [ -z "$SSH_ERR" ]; then
  SSH_FAIL=$(journalctl -u ssh --since "24 hours ago" --no-pager 2>/dev/null \
              | grep -ciE "failed|invalid" || true)
  INFO+=("👀 SSH 실패 시도(24h): ${SSH_FAIL}")
else
  ALERTS+=("⚠️ SSH 접속 기록을 못 읽음(journalctl) — '0건'이 아니라 '모름'")
fi

# ---- HTTP 5xx 폭증 (지난 24h) ----
# 상태 코드는 요청을 닫는 따옴표 바로 뒤 칸이다(`"GET / HTTP/2.0" 502 157`). 따옴표 없이 ` 5[0-9]{2} ` 로 세면 그다음 칸인
# 응답 크기(`200 560`)까지 걸린다 — 실제 오류 0건인 날에 '5xx 252회' 경고가 나갔다(2026-12-16).
if HTTP_5XX=$(docker compose logs --since 24h nginx 2>/dev/null | grep -cE '" 5[0-9]{2} '; exit "${PIPESTATUS[0]}"); then
  INFO+=("🌐 사이트 오류 응답(5xx, 24h): ${HTTP_5XX}")
  [ "$HTTP_5XX" -gt 50 ] && ALERTS+=("⚠️ nginx 5xx 응답 24h 동안 ${HTTP_5XX}회")
else
  ALERTS+=("⚠️ nginx 접속 기록을 못 읽음(docker compose logs) — 오류 응답 '0건'이 아니라 '모름'")
fi

# ---- 텔레그램 전송 ----
if [ -z "$TOKEN" ] || [ -z "$CHAT" ]; then
  echo "TELEGRAM_BOT_TOKEN / CHAT_ID 환경변수 없음 — 콘솔 출력만"
  echo "===== 일일 헬스체크 ====="
  printf '%s\n' "${INFO[@]}"
  if [ ${#ALERTS[@]} -gt 0 ]; then
    echo
    echo "===== 경고 ====="
    printf '%s\n' "${ALERTS[@]}"
  fi
  # 전달 경로가 없는데 경고가 있으면 그건 정상이 아니다 — 실패로 끝내 cron 로그에 남긴다.
  [ ${#ALERTS[@]} -gt 0 ] && { echo "텔레그램 미설정 — 위 경고가 전달되지 않았다"; exit 1; }
  exit 0
fi

build_message() {
  local title="$1"
  local extra="$2"
  printf '%s — %s\n\n' "$title" "$(hostname)"
  printf '%s\n' "${INFO[@]}"
  if [ -n "$extra" ]; then
    printf '\n%s\n' "$extra"
  fi
}

if [ ${#ALERTS[@]} -gt 0 ]; then
  ALERT_TEXT=$(printf '%s\n' "${ALERTS[@]}")
  MSG=$(build_message "🚨 서버 일일 점검 — 경고" "$ALERT_TEXT")
else
  MSG=$(build_message "✅ 서버 일일 점검 — 정상" "")
fi

send_telegram() {
  # curl 종료코드와 텔레그램 API 응답을 모두 확인한다.
  # 이전엔 `curl -sS ... >/dev/null` 이라 토큰·chat_id 가 틀려도, 네트워크가 죽어도
  # 조용히 성공처럼 끝났다 — "경고 없음" 과 "경고를 못 보냄" 이 구분되지 않았다.
  # (2026-08-24: 백업이 3일 끊겼는데 알림이 없던 사고에서 드러난 경로)
  local msg="$1" resp rc
  resp=$(curl -sS --max-time 20 -X POST "https://api.telegram.org/bot${TOKEN}/sendMessage" \
    --data-urlencode "chat_id=${CHAT}" \
    --data-urlencode "text=${msg}" 2>&1)
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "⚠️ 텔레그램 전송 실패 (curl exit ${rc}): ${resp}" >&2
    return 1
  fi
  case "$resp" in
    *'"ok":true'*) return 0 ;;
    *) echo "⚠️ 텔레그램 API 거부: ${resp}" >&2; return 1 ;;
  esac
}

if ! send_telegram "$MSG"; then
  # 전송이 죽으면 점검 결과가 통째로 사라진다 — stdout 에 남기고 실패로 끝낸다
  # (헤더의 권장 cron 처럼 로그로 리다이렉트해 두면 거기 남는다).
  printf '%s\n' "$MSG"
  exit 1
fi
