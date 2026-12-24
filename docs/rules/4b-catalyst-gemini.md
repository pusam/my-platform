# §4b 재료·Gemini

> 2026-11-11 에 옛 `CLAUDE.md` 에서 글자 그대로 옮긴 경위 원문이다. **지킬 규칙은 `CLAUDE.md` §4b 의 규칙 줄에 있다** — 이 문서는 '왜'를 위한 것이다.
> 번호(예: `§4c.13`)는 옛 `CLAUDE.md` 의 절과 그 절 안 항목 순서다(하위 항목은 `§7.8-2`). 문단 안의 '위·아래 항목'은 이 순서를 가리킨다 — 전체 순서표는 `docs/rules/README.md`.
> 번호 제목 바로 아래의 '정정(날짜): …' 줄은 옮긴 뒤 붙인 것이다(문단은 손대지 않았다).
> 사실이 바뀌면 문단을 고치거나 정정 줄을 붙이고, `CLAUDE.md` 의 같은 번호 규칙 줄도 같이 고친다. `AGENTS.md` 는 `CLAUDE.md` 의 사본이고, 이 문서는 두 쪽이 같이 읽는다.

#### §4b.3

- 모닝브리핑(07:30) 후행 워밍: BUY 컷(55) 이상 **상한 5종목** — Gemini quota 가드. 근거 없이 늘리지 말 것. ⚠ **이 크론을 포함한 `StockAlertScheduler` 8개(07:30 브리핑·08:30 장전·16:45 장마감·관심종목 5분·종합 10분·월 어닝서프라이즈·공매도 18:30/19:00)는 `alert.scheduler.enabled`(기본 **false**) 뒤에 있고, 2026-01-29 게이트 도입 후 2026-09-04 까지 prod 에서 한 번도 안 돌았다** — `ALERT_SCHEDULER_ENABLED` 가 compose 에 배선돼 있지 않았고 스킵 로그가 DEBUG 라 무음이었다. 지금은 compose `environment:` 에 `${ALERT_SCHEDULER_ENABLED:-true}` 로 배선 + 부팅 시 꺼져 있으면 WARN 1회. **단 복합 조건 알림(10분)은 자기 플래그 `alert.composite.enabled`(기본 false) 로 따로 꺼 뒀다** — 켠 첫날 10:00 tick 에 36건, 10:10 에 12건이 시그널 채널로 나갔다(임계 기관 +8억·등락 +4% 가 한 번도 실측 보정된 적 없음, 60분 쿨다운은 같은 종목 반복만 막음). **임계를 실측으로 다시 잡기 전에 `ALERT_COMPOSITE_ENABLED=true` 로 켜지 말 것** — 켜면 tick 마다 수십 통이다. **KIS 를 부르는 크론은 초 필드 `:00` 을 피한다** — 잔고 모니터(급락 2분·공시 5분)와 워머가 `:00` 에 몰려 있고 KIS 는 계좌당 초당 건수를 자른다(EGW00215). 관심종목 5분 크론이 처음 돈 날(2026-09-04) 10:30:00 시세 1건이 잔고 조회를 밀어냈다 → `30 */5` 로 옮김(테스트 고정). 잔고 단일 비행은 잔고끼리의 충돌만 막지 시세와의 충돌은 못 막는다. **새 `…enabled:false` 게이트를 만들면 compose 배선과 부팅 WARN 을 같이 둘 것** — 기본 false + DEBUG 스킵은 "조용히 안 도는" 조합이다(§4c). **일괄 워밍(08:00 `CatalystWarmingService`, P2-CAT3) 대상 = 관심 > 보유 > 발굴 5트랙, 전체 40 컷** — 오늘 탭/보드/이력은 일캐시 **read-only**(리스트 화면에서 classify 트리거 금지). ⚠ "오늘 매수후보(getTop5)" 그룹은 2026-08-20 넣었다가 **08-21 원복** — 08:00 엔 재계산이 없어(캐시 무효화뿐, 장전이라 백그라운드 계산도 미트리거) getTop5 가 전일 20:05 스냅샷 = 07:30 브리핑 워밍과 동일 집합이라 실익 0 + 발굴 몫만 잠식. **다시 넣지 말 것** — 오늘 후보 배지 공백의 진짜 해법은 11:30 첫 스냅샷 이후 워밍(AUDIT R11, 신규 크론 판단 필요).

#### §4b.6

정정(2026-11-19): 2026-11-19 에 `CLAUDE.md` 에서 이 문서로 옮겼다(파일 상한) — 규칙은 `CLAUDE.md` §4b 의 '(§4b.6)' 줄이다. ① 키 배선은 NAVER API HUB 키(`NAVER_HUB_CLIENT_ID/SECRET`)도 같다. ③ 은 이제 키가 없을 때뿐 아니라 '호출 실패'도 캐시하지 않는다(§4b.8).

- **⚠ 뉴스 fetch 파이프라인 함정 3종(2026-07-01, 7일 연속 100% NONE 장애 — 세 원인이 겹쳐 있었음)**:
  1. **네이버 키 배선**: backend 는 `NAVER_CLIENT_ID/SECRET` 을 compose `environment:` 에 **명시 이중배선**(env_file 단독 의존 금지 — env_file 주입은 컨테이너 '생성' 시점 고정이라 `.env` 수정 후 `restart` 만 하면 반영 안 됨, **recreate 필요**). GEMINI 도 동일(backend `environment:` 에 명시).
  2. **URL 인코딩**: `NaverSearchService.buildSearchUrl` 은 **`URI` 반환**(String 금지). `RestTemplate.exchange(String)` 은 URL 을 URI 템플릿으로 보고 **재인코딩**(% → %25) → 한글 이중 인코딩 → 네이버가 무관 뉴스 반환 → 종목명 필터 전부 탈락 → NONE. `URI` 인자는 재인코딩 안 함. 회귀 테스트 `NaverSearchServiceTest`(query=%EC…, %25 없음).
  3. **§4c 하드닝**: `naver.isAvailable()==false`(소스 다운)면 `getCatalyst` 는 **null 반환(캐시 안 함)** — "뉴스 0건"을 NONE 으로 캐시하면 일캐시라 하루종일 재분류 못 함. 소스 가용일 때의 진짜 '뉴스 없음'만 NONE.

#### §4b.7

- **Gemini quota — 무료 티어 rate 제한(2026-07-01 해소)**: 모델 **`gemini-2.5-flash-lite`**(2.0-flash 종료, 무료 ≈15 RPM, URL 은 `${GEMINI_API_URL}` 로 오버라이드). `GeminiService.RateLimiter`(synchronized `acquire()` + 슬롯 예약)로 **전역 직렬화**, 간격 **4.5초**(≤~13 RPM, 15 미만). 이전 `enforceRateLimit` 은 volatile check-then-act(비원자적)라 동시 호출자(재료·AI전략·StockDetail 등) 버스트가 통과 → 429 였음 — **이 비원자 방식/2초 간격으로 되돌리지 말 것.** 503(구글 과부하)은 재시도 자동복구, 429는 rate 제한으로 방어 → 재료+AI전략 둘 다 정상. **후속(백로그)**: 배치 프롬프트(N종목 1콜=RPM 실질 감축, 무료 티어 최선책). ⚠ 프롬프트 프리픽스 캐싱은 **토큰 비용만↓**(RPM 무관)이라 429 완화엔 무효 — RPM 은 rate 제한/호출수 감축으로만. **⚠ 지금 묶는 한도는 하루 20회다(2026-10-06 확정, 429 본문 `GenerateRequestsPerDayPerProjectPerModel-FreeTier · 한도 20`)** — 태평양 자정(한국 16시, 서머타임이 끝나면 17시)에 초기화된다. **소비자 우선순위(재료>AI전략)를 2026-10-07 에 넣었다**: 저우선(AI 전략 코멘트·테마 — 10/6 부터 점수와 무관한 표시용, **AI 주식 분석 코멘트도 2026-10-19 부터** — TOP PICK 문구에만 쓰이는데 워머가 저녁에도 매시간 다시 돌려(회차당 최대 6회) 16시에 열린 새 창을 아침 재료 분류 전에 써 버렸다, `GeminiService.lowPriorityCallAllowed`)은 그 창의 호출이 `gemini.quota.daily-requests`(20) − `gemini.quota.high-priority-reserve`(12) = **8회 미만일 때만** 부르고(`GeminiService.lowPriorityAllowed`, 창은 `quotaDay` = 태평양 날짜), 나머지 12회는 재료 분류(07:30·08:00)·종목 상세 AI 분석 몫이다. 예전엔 16~19시 AI 전략 회차가 새 창을 먼저 써서 다음 날 아침 재료 분류가 429 를 맞았다. 창 집계는 실제 HTTP 시도마다(재시도 포함, 보수적) · **프로세스 메모리라 재시작하면 0 부터**(배포 날은 저우선이 예산보다 조금 더 쓸 수 있다) · 소진은 창마다 INFO 한 줄. 한도를 0 이하로 두면 끈다(종전 동작). 기존 `gemini.usage.daily-limit`(500, 한국 자정 리셋, 80·90% 텔레그램)은 진짜 한도와 무관한 옛 값이다 — 알림이 울리지 않는다고 여유가 있는 게 아니다(`GeminiQuotaBudgetTest`).

#### §4b.8

- **네이버 검색 API → NAVER API HUB 이전(2026-11-19)**: 네이버가 2026-06-29 공지(developers.naver.com/notice/article/32530)로 검색·검색어 트렌드·쇼핑인사이트 API 를 네이버 클라우드 플랫폼의 NAVER API HUB 로 옮겼다 — 개발자센터 신규 등록은 2026-07-31 에 막혔고, 그 전에 받은 키도 **2027-06-30** 부터 이 API 들에서 막힌다. HUB 키는 따로 받는다(개발자센터 키로는 HUB 를 못 부른다). 이 저장소에서 개발자센터 키로 부르는 곳은 뉴스 검색 하나뿐이다(`NaverSearchService` — 재료 분류·리스크 뉴스. 저장소 검색 `openapi.naver.com`·`X-Naver-Client-Id`. 네이버 금융 페이지 읽기 등은 키를 쓰지 않아 무관).
  - 주소·헤더·파라미터는 api.ncloud-docs.com '뉴스 검색 결과 조회'로 확인했다: GET `https://naverapihub.apigw.ntruss.com/search/v1/news`, 헤더 `X-NCP-APIGW-API-KEY-ID`·`X-NCP-APIGW-API-KEY`, query·display(1~100)·start(1~1000)·sort(sim|date)·format(json 기본|xml). 응답 본문 모양은 종전과 같다(lastBuildDate·total·start·display·items[title·originallink·link·description·pubDate]). 검색 API 한도는 하루 25,000회(콘솔 표시 월 775,000), 월 한도에 닿으면 과금이 아니라 호출이 막힌다. HUB 공통 응답 상태: 401 은 키 오류만이 아니라 'Application 에 그 API 권한이 없음'(콘솔에서 API 를 추가하지 않음)도 뜻한다, 403 = 허용되지 않은 호출, 429 = 하루 한도 초과.
  - 실패를 '뉴스 0건'으로 바꾸던 구멍: 종전 `callNaverApi` 는 모든 예외를 잡아 빈 목록을 돌려줬고, 재료 분류는 그걸 '뉴스 없음'으로 보고 NONE 을 하루 캐시했다(§4b.6 ③ 의 가드는 키가 없을 때만 막았다). 키가 거절되면(이전 실수나 2027-06-30) 하루 내내 전 종목이 '재료 없음'으로 보였을 것이다. 지금은 호출 실패가 `SearchFailedException` 이라 캐시하지 않고(`getCatalyst` 는 null, 배치는 그 종목을 건너뛴다 — 이미 있던 catch 가 이제 실제로 걸린다), 08:00 워밍 크론은 일을 끝낸 뒤 실패 건수·경로·HTTP 상태를 담아 던져 `batch_job_execution` 에 FAILED 로 남고 23:30 헬스체크가 사유와 함께 보여 준다. 실패 누계는 프로세스 메모리 정적 값이다(`KisCallTally` 와 같은 이유 — 워밍 서비스 생성자를 바꾸지 않으려고). 같은 실패가 이어지면 로그는 처음 한 번만 ERROR(§5.9).
  - 진단 `GET /api/diagnostics/naver-search?query=…`(서버 안은 로그인 없이, 밖에서는 관리자 — nginx 가 밖을 403 으로 막는다)는 검색을 실제로 1회 부르고 경로·HTTP 상태·기사 수(필터 전 원본)·키가 있는지만 돌려준다. 실패 누계·배치 판정에는 넣지 않는다.
  - 사람이 할 일(키 값은 저장소·로그에 적지 않는다): 네이버 클라우드 콘솔 > NAVER API HUB > Application 에 '검색' API(뉴스)를 추가 → 서버 `/home/dev/my-platform/.env` 에 `NAVER_HUB_CLIENT_ID`·`NAVER_HUB_CLIENT_SECRET` → `cd /home/dev/my-platform && docker compose up -d --force-recreate --no-deps backend` → 서버에서 `curl -s localhost:8080/api/diagnostics/naver-search` 가 `route=HUB`·`httpStatus=200`·`itemCount>0` 인지 본다. 부팅 로그 첫 줄도 경로를 말한다(개발자센터 경로면 WARN). 확인되면 `NAVER_CLIENT_ID/SECRET` 은 지워도 된다(남겨 두어도 HUB 키가 있으면 쓰지 않는다).

#### §4b.9

- **종목을 소개하는 텔레그램은 그 종목의 최근 위험 공시도 말한다(2026-12-24)**: 12/24 08:30 '✨ 마법의 공식 유망주!' 1위와 16:00 리포트 'AI 오늘의 추천' 스윙 1위가 피델릭스(032580)였다. 회계처리 위반으로 거래가 정지됐다가 12/9 에야 풀린 종목이고, 석 달 안에 상장적격성 심사·거래정지 공시가 여섯 건이다. 서버는 그날 08:00 에 이미 '[DART] 위험 공시 발견: 피델릭스'를 여섯 줄 적어 뒀는데 알림엔 PER·ROE·영업이익률만 있었다. 종합추천·발굴 5트랙은 위험 공시가 있으면 점수를 깎고 '⚠리스크공시' 꼬리표를 붙이지만, 마법의 공식·턴어라운드·AI 전략 목록은 그 확인을 거치지 않는다.
  - 지금은 이름을 올린 종목마다 `RiskManagementService.recentRiskNote` 한 줄을 가격(또는 점수) 아래에 붙인다 — '⚠️ 최근 3개월 위험 공시 6건 — 12/09 기타시장안내 (상장적격성 실질심사 대상 제외 결정)'. 위험 공시가 없으면 줄이 없고(종전 모양 그대로), DART 를 못 읽었으면 '최근 공시를 확인하지 못했습니다'다(안전과 구분, §4c.10). 판정은 `DartService.matchDangerKeyword` 그대로라 정지 '해제'나 무상증자 정지처럼 끝났거나 절차인 공시도 센다 — 그래서 제목을 같이 적어 사람이 가린다.
  - **목록·순위·점수는 바꾸지 않았다.** 위험 공시가 있는 종목을 마법의 공식·AI 전략에서 빼거나 깎는 것은 추천 입력 변경(AI 1~3위는 종합추천 시드)이라 사용자 결정이 필요하다.
  - 나머지 문구도 같은 날 맞췄다 — 07:30 브리핑의 '마법의 공식 TOP 3', 'AI TOP PICK', 월요일 08:00 '어닝 서프라이즈'에 같은 줄을 붙였다. 09:00 '오늘 상승 가속 종목'은 꼬리표를 앞에서 셋만 실어 맨 뒤의 '⚠리스크공시'가 빠졌다 → `RecommendationService.messageTags`(⚠ 는 앞에, 자르지 않는다 — 화면 `cardTags` 와 같은 규칙).
  - '어닝 서프라이즈'는 석 달에 한 번 바뀌는 값을 매주 다시 보내면서 어느 분기인지 적지 않았다 → '2026.09 분기 · 직전 분기(2026.06) 대비'. 매수 후보 가격 알림의 '수익 도달 (+5%)'은 전일 종가 대비 등락률이라 추천받아 산 값에서 5% 번 것처럼 읽혔다 → '전일 대비 +5% 도달'.
  - 같은 알림의 이름표 둘도 고쳤다. ① 가격은 직전 거래일 15:38 에 저장한 재무 행의 값인데 '현재가'라고 적었다(08:00 부터 넥스트레이드가 열려 있다) → '직전 거래일 시세'. ② AI 전략은 후보가 없는 회차를 저장하지 않아 직전 스냅샷이 남는데(§4c.47) 며칠 전 것도 'AI 오늘의 추천'으로 나갔다 → 오늘 회차가 아니면 'MM/dd 회차'를 붙인다.
