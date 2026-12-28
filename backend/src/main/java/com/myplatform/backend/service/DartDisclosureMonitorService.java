package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.PaperTradingDto.PortfolioItemDto;
import com.myplatform.backend.dto.RiskAnalysisDto.DartDisclosure;
import com.myplatform.backend.entity.BotTradingPosition;
import com.myplatform.backend.entity.EarningsDisclosure;
import com.myplatform.backend.entity.StockWatchlist;
import com.myplatform.backend.preliminaryresult.PreliminaryResult;
import com.myplatform.backend.preliminaryresult.PreliminaryResultService;
import com.myplatform.backend.repository.BotTradingPositionRepository;
import com.myplatform.backend.repository.StockWatchlistRepository;
import com.myplatform.backend.util.EokText;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 보유/관심 종목의 중대 DART 공시를 즉시 감지해 텔레그램 리스크 채널로 발송. 실적 공시는 브리핑 채널로.
 *
 * 흐름:
 *   1) 평일 장중 5분마다 + 장외 시간대 1시간마다 실행 (공시는 장외 시간에도 발표됨)
 *   2) <b>실잔고 &gt; 봇 포지션 &gt; 관심종목(전체 활성)</b> 우선순위로 종목명 집합 생성
 *      (2026-07-07 관심/포지션 확장 — 상한 {@value #TARGET_MAX_NAMES}, 초과분 로그)
 *   3) 각 종목에 대해 DartService.searchDisclosuresByName → 위험(기존 DANGER 키워드) +
 *      주요(NOTABLE 키워드 — 소송·계약해지 등, <b>중립 톤</b> §4c) + 실적({@link EarningsDisclosureService#isEarningsRelated}) 분류
 *   4) 최근 {@value #RECENT_WINDOW_DAYS}일 안에 접수된 공시만 본다(2026-10-19). 이미 보낸 공시(rceptNo 기준)는 Redis 에 10일 —
 *      창보다 길게 — 저장해 한 번만 나간다. 예전엔 조회 창(3개월)보다 기억(3일)이 짧아 같은 공시가 3일마다 다시 나갔고,
 *      서버가 3일 넘게 꺼졌다 켜지면 3개월치가 한꺼번에 나갔다.
 *   5) 신규 공시만 텔레그램 전송 — 위험·주요는 리스크 채널, 실적은 브리핑 채널(2026-12-24: 예전 16:30 실적 알림은 목표가를 적은
 *      관심종목만·그날 접수분만 봐서 만든 뒤 한 번도 나가지 않았다)
 *
 * <p><b>DART rate 계산(상한 근거)</b>: 실행 횟수/일 ≈ 장중 144(5분×12h) + 야간 4 + 새벽 8 = 156.
 * 종목당 1콜이므로 {@value #TARGET_MAX_NAMES}종목 × 156 ≈ 4,700콜/일 &lt; DART 한도 10,000(헤드룸 2배).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DartDisclosureMonitorService {

    static final String CACHE_SEEN = "dartSeen";   // 관심종목 리스크 감시도 같은 기억을 쓴다(2026-10-19)
    // 보낸 공시 기억 — 알림 창(RECENT_WINDOW_DAYS)보다 길어야 한 공시가 한 번만 나간다(2026-10-19, 예전 3일)
    static final Duration SEEN_TTL = Duration.ofDays(10);
    /** 알림 창 — 최근 이만큼 안에 접수된 공시만 알린다. 꺼져 있던 동안의 공시도 이 안이면 켜진 뒤 한 번 나간다. */
    static final int RECENT_WINDOW_DAYS = 7;
    private static final java.time.ZoneId KST = java.time.ZoneId.of("Asia/Seoul");
    /** 감시 대상 상한 — DART 일 10,000콜 한도 기준(클래스 javadoc rate 계산). 초과분은 로그로 가시화. */
    static final int TARGET_MAX_NAMES = 30;

    /**
     * 주요(부정 가능) 공시 키워드 — 기존 DANGER_KEYWORDS(유상증자·거래정지 등 명백 위험) 밖의
     * 관심/보유 종목용 최소 셋. <b>§4c: 키워드 매칭만으로 악재 단정 불가 → '주요 공시' 중립 톤</b>
     * (예: '소송' 은 승소 공시일 수도, '해지' 는 자사주 신탁 해지일 수도 있음).
     * ⚠ '정정' 은 제외 — 공시 대부분이 [기재정정] 류라 스팸. 위험한 정정(감사의견 등)은 DANGER 가 잡음.
     */
    static final List<String> NOTABLE_KEYWORDS = List.of(
            "소송", "계약해지", "계약 해지", "판매중단", "영업정지", "손해배상");

    private final DartService dartService;
    private final RealTradeService realTradeService;
    private final KoreaInvestmentService kisService;
    private final TelegramNotificationService telegramService;
    private final RedisCacheService redisCacheService;
    private final SchedulerLockService schedulerLockService;
    private final StockWatchlistRepository watchlistRepository;
    private final BotTradingPositionRepository botPositionRepository;
    private final PreliminaryResultService preliminaryResults;

    /**
     * 거래시간(NXT 8-20 + KRX) 5분마다.
     */
    @Scheduled(scheduler = "cacheScheduler", cron = "0 */5 8-19 * * MON-FRI", zone = "Asia/Seoul")
    public void checkIntraday() {
        runCheck("장중");
    }

    /**
     * 장외 야간 (20시~23시). 평일 야간 공시 대응.
     */
    @Scheduled(scheduler = "cacheScheduler", cron = "0 0 20-23 * * MON-FRI", zone = "Asia/Seoul")
    public void checkAfterHoursEvening() {
        runCheck("장외-야간");
    }

    /**
     * 장외 새벽 (00시~07시) — 다음날 새벽이므로 화/수/목/금/토 실행.
     * 기존 0-8 with MON-FRI 패턴은 토요일 새벽도 잘못 포함되는 cross-day 버그가 있어 분리.
     */
    @Scheduled(scheduler = "cacheScheduler", cron = "0 0 0-7 * * TUE-SAT", zone = "Asia/Seoul")
    public void checkAfterHoursDawn() {
        runCheck("장외-새벽");
    }

    private void runCheck(String mode) {
        if (!dartService.isAvailable()) return;
        // 가장 짧은 cron(5분)에 맞춰 TTL 4분. dartSeen 캐시가 텔레그램 중복은 이미 막지만,
        // DART API 호출/loop 자체가 두 번 도는 부담을 줄임.
        if (!schedulerLockService.tryLock("dart-disclosure.check", Duration.ofMinutes(4))) {
            log.debug("[DartMonitor] {} 다른 인스턴스에서 진행 중 — 스킵", mode);
            return;
        }

        try {
            java.util.Map<String, String> codeByName = new java.util.HashMap<>();
            Set<String> stockNames = collectTargetStockNames(codeByName);
            if (stockNames.isEmpty()) return;

            int newCount = 0;
            List<String> unchecked = new ArrayList<>();
            for (String name : stockNames) {
                int sent = processStock(name, codeByName.get(name));
                if (sent < 0) unchecked.add(name); else newCount += sent;
            }
            // ETF 처럼 DART 에 회사코드가 없는 종목은 매 회차 '미확인'이다 — 작업 실패로 세지 않는다(회사코드표를 못 받았으면 다 센다)
            boolean codesLoaded = dartService.isCorpCodeLoaded();
            java.util.function.Predicate<String> onDart = name ->
                    !codesLoaded || dartService.getCorpCodeByStockCode(codeByName.get(name)) != null;
            ScheduledJobRun.markFailedIfMost("공시 조회", (int) unchecked.stream().filter(onDart).count(),
                    (int) stockNames.stream().filter(onDart).count());
            if (newCount > 0) {
                log.info("[DART monitor:{}] 대상 {}개 중 신규 공시 {}건 알림",
                        mode, stockNames.size(), newCount);
            }
            // 공시를 확인하지 못한 종목은 알림이 빠진 것이다 — 조용히 넘기지 않는다(목록이 바뀔 때만 WARN, 5분마다 반복 금지)
            String key = String.join(",", unchecked);
            if (!key.equals(lastUncheckedKey.getAndSet(key)) && !unchecked.isEmpty()) {
                log.warn("[DART monitor:{}] 공시 미확인 {}종목(코드 매핑 실패·조회 실패) — 이 종목들의 공시 알림은 빠졌다: {}",
                        mode, unchecked.size(), unchecked);
            }
        } catch (Exception e) {
            log.warn("[DART monitor:{}] 실패: {}", mode, e.getMessage());
            ScheduledJobRun.markFailed("공시 감시", e);
        }
    }

    /**
     * 감시 대상 종목명 집합 — <b>실잔고 &gt; 봇 포지션 &gt; 관심종목(전체 활성)</b> 우선순위 병합
     * (2026-07-07 확장: 기존 실잔고 단독 → 봇 포지션·관심 추가), 상한 {@value #TARGET_MAX_NAMES}
     * (초과 시 뒤 그룹부터 잘림 + 로그 — DART rate 근거는 클래스 javadoc). 각 소스 best-effort.
     */
    /** 직전 회차의 '공시 미확인' 종목 목록 — WARN 반복 억제용(판정 아님). */
    private final java.util.concurrent.atomic.AtomicReference<String> lastUncheckedKey =
            new java.util.concurrent.atomic.AtomicReference<>("");

    /**
     * @param codeByName 채워 돌려준다 — 이름 → 종목코드(공시 조회를 코드로 하기 위해, 2026-10-03). 코드를 모르면 넣지 않는다.
     */
    private Set<String> collectTargetStockNames(java.util.Map<String, String> codeByName) {
        return collectTargetStockNames(codeByName, new java.util.concurrent.atomic.AtomicBoolean());
    }

    /**
     * @param unread 채워 돌려준다 — 세 출처(실잔고·봇 포지션·관심종목) 중 못 읽은 것이 있으면 true(그 종목들은 빠져 있다).
     */
    private Set<String> collectTargetStockNames(java.util.Map<String, String> codeByName,
                                                java.util.concurrent.atomic.AtomicBoolean unread) {
        List<String> kisNames = new ArrayList<>();
        try {
            if (kisService.isRealTradingConfigured()) {
                // tryGetPortfolio: 조회 실패(empty)와 "보유 없음"(빈 목록)을 구분(2026-09-02, §4c)
                List<PortfolioItemDto> portfolio = realTradeService.tryGetPortfolio().orElse(null);
                if (portfolio == null) {
                    log.warn("[DART monitor] KIS 실잔고 조회 실패 — 이번 회차는 실계좌 보유 종목 없이 진행(보유 0 아님)");
                    ScheduledJobRun.markFailed("공시 감시 — KIS 실잔고를 못 읽어 보유 종목이 빠졌다");
                    unread.set(true);
                } else {
                    for (PortfolioItemDto p : portfolio) {
                        if (p.getStockName() != null && !p.getStockName().isBlank()) {
                            kisNames.add(p.getStockName());
                            if (p.getStockCode() != null) codeByName.putIfAbsent(p.getStockName(), p.getStockCode());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[DART monitor] 실전 포트폴리오 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("공시 감시 — 보유 종목 조회", e);
            unread.set(true);
        }

        List<String> positionNames = new ArrayList<>();
        try {
            for (BotTradingPosition p : botPositionRepository.findAll()) {
                if (p != null && p.getStockName() != null && !p.getStockName().isBlank()) {
                    positionNames.add(p.getStockName());
                    if (p.getStockCode() != null) codeByName.putIfAbsent(p.getStockName(), p.getStockCode());
                }
            }
        } catch (Exception e) {
            log.debug("[DART monitor] 봇 포지션 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("공시 감시 — 봇 포지션 조회", e);
            unread.set(true);
        }

        List<String> watchNames = new ArrayList<>();
        try {
            for (StockWatchlist w : watchlistRepository.findByIsActiveTrue()) {
                if (w != null && w.getStockName() != null && !w.getStockName().isBlank()) {
                    watchNames.add(w.getStockName());
                    if (w.getStockCode() != null) codeByName.putIfAbsent(w.getStockName(), w.getStockCode());
                }
            }
        } catch (Exception e) {
            log.debug("[DART monitor] 관심종목 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("공시 감시 — 관심종목 조회", e);
            unread.set(true);
        }

        Set<String> merged = mergeTargetNames(kisNames, positionNames, watchNames, TARGET_MAX_NAMES);
        int candidates = new LinkedHashSet<>(concat(kisNames, positionNames, watchNames)).size();
        if (candidates > merged.size()) {   // 상한 컷 가시화(§ no silent caps)
            log.info("[DART monitor] 대상 상한 컷 — 후보 {}종목 중 {}종목만 감시 (상한 {}, 우선순위 실잔고>포지션>관심)",
                    candidates, merged.size(), TARGET_MAX_NAMES);
        }
        return merged;
    }

    /**
     * 감시 대상(종목코드 → 종목명)과 세 출처를 다 읽었는지. {@code complete=false} 면 못 읽은 출처의 종목이 빠져 있다 —
     * '그 종목은 대상이 아니다'가 아니다(§4c).
     */
    record Targets(java.util.Map<String, String> byCode, boolean complete) {}

    /**
     * 감시 대상을 종목코드로 — 16:35 대량보유 공시 알림({@link PreemptiveRadarService})이 같은 대상을 쓴다(2026-12-19).
     * 대상의 정의는 {@link #collectTargetStockNames} 하나다(우선순위·상한·'잔고 조회 실패는 보유 0 이 아니다'까지) —
     * 두 번째 정의를 만들지 않는다. 코드를 모르는 종목은 빠진다(공시를 이름만으로 맞추지 않는다).
     */
    Targets targetStocksByCode() {
        java.util.Map<String, String> codeByName = new java.util.HashMap<>();
        java.util.concurrent.atomic.AtomicBoolean unread = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.Map<String, String> byCode = new java.util.LinkedHashMap<>();
        for (String name : collectTargetStockNames(codeByName, unread)) {
            String code = codeByName.get(name);
            if (code != null && !code.isBlank()) byCode.putIfAbsent(code.trim(), name);
        }
        return new Targets(byCode, !unread.get());
    }

    private static List<String> concat(List<String> a, List<String> b, List<String> c) {
        List<String> all = new ArrayList<>(a);
        all.addAll(b);
        all.addAll(c);
        return all;
    }

    /** 우선순위 병합 — <b>순수 함수(테스트 대상)</b>. 실잔고 > 봇 포지션 > 관심, dedup, max 컷. */
    static Set<String> mergeTargetNames(List<String> kisHoldings, List<String> botPositions,
                                        List<String> watchlist, int max) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (List<String> group : List.of(
                kisHoldings == null ? List.<String>of() : kisHoldings,
                botPositions == null ? List.<String>of() : botPositions,
                watchlist == null ? List.<String>of() : watchlist)) {
            for (String name : group) {
                if (out.size() >= max) return out;
                if (name == null || name.isBlank()) continue;
                out.add(name);
            }
        }
        return out;
    }

    /**
     * 특정 종목의 신규 공시를 알림 — 위험(기존 DANGER, 경고 톤) 우선, 그 외 주요(NOTABLE) 공시는
     * <b>중립 톤</b>(§4c: 키워드만으로 악재 단정 금지), 둘 다 아니고 실적 공시면 브리핑 채널로 사실만.
     * 반환: 새로 알린 건수, <b>공시를 확인하지 못했으면 -1</b>.
     *
     * <p>조회는 종목코드 우선(searchDisclosuresOrNull) — 예전엔 이름만으로 찾아, 이름이 매핑되지 않으면(우선주·표기 차이)
     * KOSPI 한정 최근 100건 전체검색으로 흘러 KOSDAQ 보유 종목의 중대 공시가 조용히 빠졌다(2026-10-03, §4c).
     */
    int processStock(String stockName, String stockCode) {
        try {
            List<DartDisclosure> all = dartService.searchDisclosuresOrNull(stockCode, stockName);
            if (all == null) return -1;
            if (all.isEmpty()) return 0;

            java.time.LocalDate today = java.time.LocalDate.now(KST);
            int sent = 0;
            for (DartDisclosure d : all) {
                if (d == null) continue;
                String rceptNo = d.getRceptNo();
                if (rceptNo == null || rceptNo.isBlank()) continue;
                if (!isRecentReceipt(d.getRceptDt(), rceptNo, today)) continue;   // 창 밖 = 이미 알렸거나 너무 오래됨

                String notableKeyword = d.isDangerous() ? null : matchNotableKeyword(d.getReportNm());
                boolean risk = d.isDangerous() || notableKeyword != null;
                if (!risk && !EarningsDisclosureService.isEarningsRelated(d.getReportNm())) continue;   // 위험도 주요도 실적도 아님

                // 이미 알린 공시면 스킵 (위험/주요/실적 공용 — 공시당 1회)
                String seen = redisCacheService.get(CACHE_SEEN, rceptNo, String.class);
                if (seen != null) continue;

                boolean delivered = risk
                        ? telegramService.deliverRisk(d.isDangerous()
                                ? buildMessage(stockName, d)
                                : buildNotableMessage(stockName, d, notableKeyword))
                        : telegramService.deliverBriefing(buildEarningsMessage(stockName, d, resultOf(stockCode, d)));
                if (!delivered) continue;   // 닿지 않은 것은 기억하지 않는다 — 다음 회차가 다시 보낸다(2026-12-29)
                redisCacheService.put(CACHE_SEEN, rceptNo, "1", SEEN_TTL);
                sent++;
            }
            return sent;
        } catch (Exception e) {
            log.debug("[DART monitor] {} 처리 실패: {}", stockName, e.getMessage());
            return -1;
        }
    }

    /**
     * 주요 공시 키워드 매칭 — <b>순수 함수(테스트 대상)</b>. 매칭 키워드 또는 null.
     * 기존 DANGER 와 별개(위험은 dartService 가 이미 플래깅) — 여긴 관심/보유 종목용 보조 필터.
     */
    /**
     * 최근 {@value #RECENT_WINDOW_DAYS}일 안에 접수됐는가 — 순수 함수. 접수일 칸이 비면 접수번호 앞 8자리(접수일)로 읽는다.
     * 날짜를 끝내 모르면 알린다(조용히 빼지 않는다, §4c) — 반복은 '보냄' 기억(10일)이 막는다.
     */
    static boolean isRecentReceipt(String rceptDt, String rceptNo, java.time.LocalDate today) {
        java.time.LocalDate received = parseYmd(rceptDt);
        if (received == null && rceptNo != null && rceptNo.length() >= 8) received = parseYmd(rceptNo.substring(0, 8));
        if (received == null) return true;
        return !received.isBefore(today.minusDays(RECENT_WINDOW_DAYS));
    }

    private static java.time.LocalDate parseYmd(String s) {
        if (s == null || s.length() != 8) return null;
        try {
            return java.time.LocalDate.parse(s, java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        } catch (Exception e) {
            return null;
        }
    }

    static String matchNotableKeyword(String reportNm) {
        if (reportNm == null || reportNm.isBlank()) return null;
        for (String keyword : NOTABLE_KEYWORDS) {
            if (reportNm.contains(keyword)) return keyword;
        }
        return null;
    }

    /**
     * 주요 공시 메시지 — <b>중립 톤 순수 함수(테스트 대상)</b>. §4c: 키워드 매칭은 분류 불확실
     * → '중대/악재' 단정 없이 "주요 공시" + 직접 확인 유도만.
     */
    static String buildNotableMessage(String stockName, DartDisclosure d, String keyword) {
        StringBuilder sb = new StringBuilder();
        sb.append("📌 <b>주요 공시 (관심/보유 종목)</b>\n\n");
        sb.append(String.format("<b>%s</b>", stockName));
        if (d.getCorpName() != null && !d.getCorpName().equals(stockName)) {
            sb.append(String.format(" (%s)", d.getCorpName()));
        }
        sb.append("\n");
        sb.append(String.format("📄 %s\n", d.getReportNm()));
        if (keyword != null) {
            sb.append(String.format("🔑 키워드: %s\n", keyword));
        }
        if (d.getRceptDt() != null) {
            sb.append(String.format("🕐 접수일: %s\n", d.getRceptDt()));
        }
        if (d.getRceptNo() != null) {
            sb.append(String.format("🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=%s\n", d.getRceptNo()));
        }
        sb.append("\nℹ️ 키워드 자동 감지 — 호재/악재 판단 아님, 공시 원문을 직접 확인하세요.");
        return sb.toString();
    }

    /** 방금 접수된 실적 공시의 숫자(2026-12-29) — 읽지 못했거나 쓸 수 없으면 null. 숫자를 못 읽어도 알림은 나간다. */
    private PreliminaryResult resultOf(String stockCode, DartDisclosure d) {
        if (stockCode == null) return null;
        try {
            return preliminaryResults.readOne(EarningsDisclosure.builder().stockCode(stockCode).corpName(d.getCorpName())
                    .reportNm(d.getReportNm()).rceptNo(d.getRceptNo()).rceptDt(d.getRceptDt()).build());
        } catch (RuntimeException e) {
            log.warn("[DART monitor] {} 실적 숫자를 읽지 못해 링크만 보낸다: {}", d.getRceptNo(), e.toString());
            return null;
        }
    }

    /** 실적 공시 메시지 — 순수 함수(테스트 대상). 좋고 나쁨을 말하지 않는다: 숫자는 1년 전 값과 나란히만 적고, 못 읽었으면 원문 링크로. */
    static String buildEarningsMessage(String stockName, DartDisclosure d, PreliminaryResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("📋 <b>실적 공시 (보유·관심 종목)</b>\n\n");
        sb.append(String.format("<b>%s</b>\n", stockName));
        if (result != null) sb.append(resultLines(result, d.getReportNm().contains("손익구조")));
        sb.append(String.format("📄 %s\n", d.getReportNm().trim().replaceAll("\\s+", " ")));   // DART 제목은 뒤에 빈칸이 붙어 온다
        sb.append(String.format("🏷️ %s\n", EarningsDisclosureService.typeLabel(d.getReportNm())));
        if (d.getRceptDt() != null) {
            sb.append(String.format("🕐 접수일: %s\n", d.getRceptDt()));
        }
        sb.append(String.format("🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=%s\n", d.getRceptNo()));
        sb.append(result == null ? "\nℹ️ 숫자는 공시 원문에서 확인하세요." : "\nℹ️ 회사가 먼저 낸 값이라 보고서에서 바뀔 수 있습니다.");
        return sb.toString();
    }

    private static String resultLines(PreliminaryResult r, boolean fromAnnual) {
        int last = r.getPeriodEnd().getMonthValue();
        int first = r.getPeriodEnd().minusMonths(2).getMonthValue();
        int start = r.getPeriodEnd().minusMonths(11).getMonthValue();   // 회계연도의 첫 달
        int before = r.getPeriodEnd().minusMonths(3).getMonthValue();
        return String.format("📊 <b>%d~%d월 실적(%s)</b>\n", first, last,
                fromAnnual ? "한 해 실적에서 " + start + "~" + before + "월을 뺀 값" : "잠정")
                + (r.getRevenue() == null ? "" : "매출 " + EokText.of(r.getRevenue())
                        + (r.getRevenueYearAgo() == null ? "" : " · 1년 전 " + EokText.of(r.getRevenueYearAgo())) + "\n")
                + profitLine("영업", r.getOperatingProfit(), r.getOperatingProfitYearAgo())
                + profitLine("순", r.getNetIncome(), r.getNetIncomeYearAgo());
    }

    /** '영업이익 107조 · 1년 전 12.2조' — 부호가 바뀌었으면 '1년 전엔 손실 3억'처럼 말로 적는다. */
    private static String profitLine(String kind, BigDecimal now, BigDecimal yearAgo) {
        if (now == null) return "";
        String text = kind + (now.signum() < 0 ? "손실 " : "이익 ") + EokText.of(now.abs());
        if (yearAgo != null) {
            boolean flipped = now.signum() < 0 != yearAgo.signum() < 0;
            text += " · 1년 전" + (flipped ? yearAgo.signum() < 0 ? "엔 손실 " : "엔 이익 " : " ") + EokText.of(yearAgo.abs());
        }
        return text + "\n";
    }

    private String buildMessage(String stockName, DartDisclosure d) {
        StringBuilder sb = new StringBuilder();
        sb.append("⚠️ <b>중대 공시 감지</b>\n\n");
        sb.append(String.format("<b>%s</b>", stockName));
        if (d.getCorpName() != null && !d.getCorpName().equals(stockName)) {
            sb.append(String.format(" (%s)", d.getCorpName()));
        }
        sb.append("\n");
        sb.append(String.format("📄 %s\n", d.getReportNm()));
        if (d.getMatchedKeyword() != null) {
            sb.append(String.format("🔑 키워드: %s\n", d.getMatchedKeyword()));
        }
        if (d.getRceptDt() != null) {
            sb.append(String.format("🕐 접수일: %s\n", d.getRceptDt()));
        }
        if (d.getFlrNm() != null) {
            sb.append(String.format("📋 제출인: %s\n", d.getFlrNm()));
        }
        if (d.getRceptNo() != null) {
            sb.append(String.format("\n🔗 https://dart.fss.or.kr/dsaf001/main.do?rcpNo=%s",
                    d.getRceptNo()));
        }
        return sb.toString();
    }
}
