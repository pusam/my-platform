package com.myplatform.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.InvestorSurgeDto;
import com.myplatform.backend.dto.StockPriceDto;
import com.myplatform.backend.entity.AlertHistory;
import com.myplatform.backend.entity.InvestorIntradaySnapshot;
import com.myplatform.backend.repository.AlertHistoryRepository;
import com.myplatform.backend.repository.InvestorIntradaySnapshotRepository;
import com.myplatform.core.util.DateTimeUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 외국인/기관 수급 급증 감지 서비스
 * - 장중 10분 단위로 순매수 데이터 수집
 * - 이전 스냅샷 대비 변화량 계산
 * - 급증 종목 감지
 */
@Service
@Transactional
@RequiredArgsConstructor
@Slf4j
public class InvestorSurgeService {

    private final InvestorIntradaySnapshotRepository snapshotRepository;
    private final AlertHistoryRepository alertHistoryRepository;
    private final KoreaInvestmentService koreaInvestmentService;
    private final TelegramNotificationService telegramService;
    private final StockPriceService stockPriceService;
    private final RedisCacheService redisCacheService;
    private final SchedulerLockService schedulerLockService;
    // 시그널 적중률 — phase 16 통합. ObjectProvider 로 안전 주입.
    private final org.springframework.beans.factory.ObjectProvider<SignalOutcomeService> signalOutcomeProvider;
    // 수집 경로 시간 결정성 — ClockConfig#kstClock 주입 (봇과 동일 컨벤션)
    private final Clock clock;
    // 휴장일 가드 — MON-FRI cron 만으론 평일 공휴일(추석·대체공휴일)에도 돈다(2026-09-28)
    private final MarketCalendarService marketCalendar;

    // 급증 기준값 (억원)
    private static final BigDecimal SURGE_THRESHOLD_HOT = new BigDecimal("100");   // 100억 이상
    private static final BigDecimal SURGE_THRESHOLD_WARM = new BigDecimal("50");   // 50억 이상
    private static final BigDecimal COMMON_SURGE_THRESHOLD = new BigDecimal("30"); // 쌍끌이 합산 30억 이상

    // 알림 발송용 변화량 기준값 (억원) - 스팸 방지
    private static final BigDecimal COMMON_CHANGE_THRESHOLD = new BigDecimal("5"); // 쌍끌이 변화량 5억 이상
    private static final BigDecimal HOT_CHANGE_THRESHOLD = new BigDecimal("10");   // 단독 HOT 변화량 10억 이상

    // 알림 재발송 금지 (30분 내 동일 종목)
    private static final long ALERT_COOLDOWN_MINUTES = 30;

    /** 투자자 유형별로 마지막에 '오래됨'을 알린 스냅샷(날짜 시각) — 같은 스냅샷이면 조회마다 되풀이하지 않는다(2026-10-07, §5). */
    private final java.util.concurrent.ConcurrentMap<String, String> lastStaleWarned = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 장중 10분마다 외국인/기관 순매수 데이터 수집
     * 평일 08:00 ~ 20:00 (프리마켓/정규장/애프터마켓 전체)
     */
    @Scheduled(cron = "0 2/10 8-19 * * MON-FRI", zone = "Asia/Seoul")  // 트레이딩 입력 — 기본 taskScheduler 풀
    public void collectIntradaySnapshot() {
        // 휴장일(평일 공휴일) 가드 — MON-FRI cron 만으론 추석·대체공휴일에도 돈다. KIS 는 휴장일에도 직전
        // 거래일 값을 200 으로 주므로, 막지 않으면 그 값이 '오늘' 스냅샷·SURGE 시그널·급증 알림으로 나간다
        // (2026-09-24·25 실측: 스냅샷 3,960행/일 + SURGE 시그널 43건/일, 이틀 모두 같은 종목·같은 가격).
        // 10분 주기라 스킵 로그는 DEBUG(§5 — 정상 경로 로그를 반복하지 않는다).
        if (marketCalendar.isMarketClosed(LocalDate.now(clock))) {
            log.debug("휴장일 — 장중 스냅샷 수집 스킵");
            return;
        }

        LocalTime now = LocalTime.now(clock);

        // 08:00 이전, 20:00 이후는 수집하지 않음
        if (now.isBefore(LocalTime.of(8, 0)) || now.isAfter(LocalTime.of(20, 0))) {
            return;
        }

        // 멀티 인스턴스 중복 수집 방지 — 10분 cron 이라 TTL 5분이면 다음 cron 까진 락 풀림
        if (!schedulerLockService.tryLock("investor-surge.snapshot", java.time.Duration.ofMinutes(5))) {
            log.debug("장중 스냅샷 수집 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }

        log.info("장중 스냅샷 수집 시작: {}", now);

        try {
            // 외국인 수집 (09:30부터 데이터 제공)
            List<InvestorIntradaySnapshot> foreignSnapshots = collectAndSaveSnapshot("FOREIGN");
            Thread.sleep(1000); // API 호출 간격

            // 기관 수집 (10:00부터 데이터 제공 — 그 전에는 빈 배열 반환)
            List<InvestorIntradaySnapshot> institutionSnapshots;
            if (now.isBefore(LocalTime.of(10, 0))) {
                log.info("기관 데이터 미제공 시간 (10:00 이전) — 기관 수집 스킵");
                institutionSnapshots = Collections.emptyList();
            } else {
                institutionSnapshots = collectAndSaveSnapshot("INSTITUTION");
            }

            log.info("장중 스냅샷 수집 완료");

            // 수집 직후 Redis L2(all_0) 즉시 갱신 — 워머 warmInvestorSurge(fixedDelay 10분)는
            // 서버 시작 시각에 따라 위상이 표류해 수집 cron(:x2) 직전에 돌면 봇/프론트가
            // 한 사이클 전 스냅샷을 최대 ~10분 더 보게 됨(2026-07-03 봇 16분 stale 매수 보류 원인).
            // 워머는 백업으로 유지, 여기서는 best-effort(실패해도 알림/수집엔 영향 없음).
            if (!foreignSnapshots.isEmpty() || !institutionSnapshots.isEmpty()) {
                try {
                    refreshAllSurgeStocksCache();
                } catch (Exception e) {
                    log.warn("수집 직후 surge 캐시 갱신 실패 — 워머 다음 주기가 백업: {}", e.getMessage());
                }
            }

            // HOT 등급 또는 쌍끌이 종목 알림 발송
            sendSurgeAlerts(foreignSnapshots, institutionSnapshots);

            // 시그널 적중률 추적 — HOT/WARM 등급 종목 발생 기록 (phase 16).
            // 같은 (type/stock/date) 중복은 SignalOutcomeService 가 차단.
            recordSurgeOutcomes(foreignSnapshots);
            recordSurgeOutcomes(institutionSnapshots);
        } catch (Exception e) {
            log.error("장중 스냅샷 수집 실패", e);
            ScheduledJobRun.markFailed("장중 수급 스냅샷", e);
        }
    }

    /** HOT/WARM surge 종목을 signal_outcome 테이블에 기록 — 3일 후 batch 가 평가. */
    private void recordSurgeOutcomes(List<InvestorIntradaySnapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) return;
        SignalOutcomeService outcomeService = signalOutcomeProvider.getIfAvailable();
        if (outcomeService == null) return;
        for (InvestorIntradaySnapshot snap : snapshots) {
            try {
                BigDecimal price = snap.getCurrentPrice();
                if (price == null || price.signum() <= 0) continue;
                BigDecimal netBuy = snap.getNetBuyAmount() != null ? snap.getNetBuyAmount() : BigDecimal.ZERO;
                BigDecimal change = snap.getAmountChange() != null ? snap.getAmountChange() : BigDecimal.ZERO;
                BigDecimal check = change.compareTo(BigDecimal.ZERO) > 0 ? change : netBuy;
                String signalType;
                if (check.compareTo(SURGE_THRESHOLD_HOT) >= 0) {
                    signalType = "SURGE_HOT";
                } else if (check.compareTo(SURGE_THRESHOLD_WARM) >= 0) {
                    signalType = "SURGE_WARM";
                } else {
                    continue; // NORMAL 은 시그널 아님
                }
                outcomeService.record(signalType, snap.getStockCode(), snap.getStockName(),
                        netBuy.intValue(), price);
            } catch (Exception e) {
                ScheduledJobRun.markFailed("수급 급증 시그널 기록", e);   // 알림·수집은 그대로(best-effort)
            }
        }
    }

    /**
     * 특정 투자자 유형의 스냅샷 수집 및 저장
     * @return 저장된 스냅샷 리스트 (알림 발송용)
     */
    private List<InvestorIntradaySnapshot> collectAndSaveSnapshot(String investorType) {
        List<InvestorIntradaySnapshot> snapshots = new ArrayList<>();
        try {
            LocalDate today = LocalDate.now(clock);
            // 10분 단위로 정규화
            LocalTime snapshotTime = LocalTime.now(clock)
                    .withSecond(0).withNano(0)
                    .withMinute((LocalTime.now(clock).getMinute() / 10) * 10);

            // 직전 스냅샷 시간 조회 — 단, 시간 갭이 너무 크면(15분 초과) prev 무시.
            // 시나리오: 스냅샷 수집 실패로 09:02 누락 시 09:12 호출에서 08:52 데이터를 prev 로 가져와
            // "10분 변화" 라벨인데 실제로는 20분 변화 → 임계값 의미 깨짐.
            Optional<LocalTime> prevTimeOpt = snapshotRepository.findPreviousSnapshotTime(
                    today, investorType, snapshotTime);

            Map<String, InvestorIntradaySnapshot> prevSnapshots = new HashMap<>();
            if (prevTimeOpt.isPresent()) {
                long gapMinutes = Math.abs(java.time.Duration.between(prevTimeOpt.get(), snapshotTime).toMinutes());
                if (gapMinutes > 15) {
                    log.warn("[수급급증] 직전 스냅샷 시간 갭 {}분 초과 — 변화량 비교 스킵 (이전: {}, 현재: {})",
                            gapMinutes, prevTimeOpt.get(), snapshotTime);
                } else {
                    List<InvestorIntradaySnapshot> prevList = snapshotRepository
                            .findBySnapshotDateAndSnapshotTimeAndInvestorTypeOrderByRankNumAsc(
                                    today, prevTimeOpt.get(), investorType);
                    prevSnapshots = prevList.stream()
                            .collect(Collectors.toMap(InvestorIntradaySnapshot::getStockCode, s -> s, (a, b) -> a));
                }
            }

            // API 호출하여 현재 데이터 수집
            snapshots = fetchCurrentRanking(investorType, today, snapshotTime);

            // 변화량 계산
            for (InvestorIntradaySnapshot snapshot : snapshots) {
                InvestorIntradaySnapshot prev = prevSnapshots.get(snapshot.getStockCode());
                if (prev != null) {
                    snapshot.setAmountChange(newBuying(snapshot, prev));

                    Integer rankChange = prev.getRankNum() - snapshot.getRankNum(); // 양수면 순위 상승
                    snapshot.setRankChange(rankChange);
                } else {
                    // 첫 번째 스냅샷은 비교 대상이 없으므로 변화량 0
                    snapshot.setAmountChange(BigDecimal.ZERO);
                    snapshot.setRankChange(0);
                }
            }

            // 수집 결과가 0건이면 기존 데이터 보존 (장 초반 기관 데이터 미제공 대응)
            if (snapshots.isEmpty()) {
                // 배치 기록의 실패가 아니다 — KIS 는 09:30 무렵까지 빈 목록을 준다(받지 못한 회차는 fetchCurrentRanking 이 실패로 남긴다)
                log.warn("스냅샷 수집 결과 0건 — 기존 데이터 보존: {}", investorType);
            } else {
                // 중복 방지: 동일 시간대 기존 데이터 삭제 후 저장
                snapshotRepository.deleteBySnapshotDateAndSnapshotTimeAndInvestorType(today, snapshotTime, investorType);
                snapshotRepository.saveAll(snapshots);
                log.info("스냅샷 저장 완료: {} - {}건", investorType, snapshots.size());
            }

        } catch (Exception e) {
            log.error("스냅샷 수집 실패: {}", investorType, e);
            ScheduledJobRun.markFailed("장중 수급 스냅샷 " + investorType, e);
        }
        return snapshots;
    }

    /** 이 안의 차이는 반올림이다(억) — 집계가 멈춘 시각의 38,516행 중 99.98% 가 0.02억 안이었다(운영 11/24~12/24). */
    private static final BigDecimal CHANGE_ROUNDING_EOK = new BigDecimal("0.05");

    /**
     * 직전 스냅샷 뒤로 <b>새로 산 만큼</b>(억, 판 것이면 음수) — 금액의 차이에서 주가가 움직인 몫을 뺀다(2026-12-24). 순수.
     *
     * <p>KIS 가집계의 순매수 금액은 '집계된 주수 × 지금 주가'다. 집계는 하루 네 번쯤(10·11·13·14시대)만 들어오는데 금액은 주가를 따라
     * 계속 변한다. 금액의 차이를 그대로 쓰면 집계가 멈춘 뒤에도 주가가 오를 때마다 '최근 +N억'이 생긴다 — 12/23 삼성전자는 주수가
     * 14:20 부터 그대로인데 쌍끌이 알림이 14:52·15:32·16:12 에 나갔다. 운영 23거래일 알림 985건 중 128건(15시 이후는 거의 전부)이
     * 이런 것이었고, 30분 재발송 금지에 걸려 진짜 유입 13건(12/23 09:50 외국인 삼성전자 +683억 등)이 빠졌다.
     *
     * <p>가격을 모르면 주가 몫을 떼어 낼 수 없으니 종전처럼 금액의 차이다.
     */
    static BigDecimal newBuying(InvestorIntradaySnapshot now, InvestorIntradaySnapshot prev) {
        BigDecimal price = now.getCurrentPrice(), prevPrice = prev.getCurrentPrice();
        if (price == null || prevPrice == null || price.signum() <= 0 || prevPrice.signum() <= 0) {
            return now.getNetBuyAmount().subtract(prev.getNetBuyAmount());
        }
        BigDecimal revalued = prev.getNetBuyAmount().multiply(price).divide(prevPrice, 2, RoundingMode.HALF_UP);
        BigDecimal change = now.getNetBuyAmount().subtract(revalued);
        return change.abs().compareTo(CHANGE_ROUNDING_EOK) <= 0 ? BigDecimal.ZERO : change;
    }

    /**
     * 현재 순매수 순위 조회 (KoreaInvestmentService 사용)
     */
    private List<InvestorIntradaySnapshot> fetchCurrentRanking(
            String investorType, LocalDate date, LocalTime time) {

        List<InvestorIntradaySnapshot> snapshots = new ArrayList<>();

        try {
            String investorCode = "FOREIGN".equals(investorType) ? "1" : "2";

            log.debug("스냅샷 수집 API 호출: investorType={}, investorCode={}", investorType, investorCode);

            // KoreaInvestmentService를 통해 API 호출
            JsonNode response = koreaInvestmentService.getForeignInstitutionTotal(investorCode, true, true);

            if (response == null) {
                log.error("스냅샷 수집 API 응답이 null입니다: {}", investorType);
                ScheduledJobRun.markFailed("장중 수급 스냅샷 " + investorType + " — KIS 응답 없음");
                return snapshots;
            }

            String rtCd = response.has("rt_cd") ? response.get("rt_cd").asText() : "";
            if (!"0".equals(rtCd)) {
                log.warn("API 오류: {} - {}", rtCd, response.has("msg1") ? response.get("msg1").asText() : "");
                ScheduledJobRun.markFailed("장중 수급 스냅샷 " + investorType + " — KIS 오류 응답 " + rtCd);
                return snapshots;
            }

            JsonNode output = response.get("output");
            if (output != null && output.isArray()) {
                log.debug("스냅샷 파싱할 데이터 개수: {}", output.size());
                int rank = 1;

                for (JsonNode item : output) {
                    if (rank > 50) break;

                    String stockCode = item.has("mksc_shrn_iscd") ? item.get("mksc_shrn_iscd").asText() : null;
                    String stockName = item.has("hts_kor_isnm") ? item.get("hts_kor_isnm").asText() : null;

                    if (stockCode == null || stockName == null) continue;

                    // 순매수 금액 - 투자자 유형에 따라 다른 필드 사용 (백만원 단위)
                    String netBuyField = "FOREIGN".equals(investorType) ? "frgn_ntby_tr_pbmn" : "orgn_ntby_tr_pbmn";
                    BigDecimal netBuyAmount = BigDecimal.ZERO;
                    if (item.has(netBuyField)) {
                        try {
                            netBuyAmount = new BigDecimal(item.get(netBuyField).asText().replace(",", ""))
                                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP); // 백만원 -> 억원
                        } catch (Exception e) {
                            log.debug("순매수 금액 파싱 실패: {}", item.get(netBuyField));
                        }
                    }

                    BigDecimal currentPrice = BigDecimal.ZERO;
                    if (item.has("stck_prpr")) {
                        try {
                            currentPrice = new BigDecimal(item.get("stck_prpr").asText().replace(",", ""));
                        } catch (Exception e) {
                            log.warn("현재가 파싱 실패: {}", e.getMessage());
                        }
                    }

                    BigDecimal changeRate = BigDecimal.ZERO;
                    if (item.has("prdy_ctrt")) {
                        try {
                            changeRate = new BigDecimal(item.get("prdy_ctrt").asText().replace(",", ""));
                        } catch (Exception e) {
                            log.warn("등락률 파싱 실패: {}", e.getMessage());
                        }
                    }

                    InvestorIntradaySnapshot snapshot = InvestorIntradaySnapshot.builder()
                            .snapshotDate(date)
                            .snapshotTime(time)
                            .stockCode(stockCode)
                            .stockName(stockName)
                            .investorType(investorType)
                            .netBuyAmount(netBuyAmount)
                            .currentPrice(currentPrice)
                            .changeRate(changeRate)
                            .rankNum(rank)
                            .build();

                    snapshots.add(snapshot);
                    rank++;
                }

                log.info("스냅샷 수집 완료: {} - {}건", investorType, snapshots.size());
            }
        } catch (Exception e) {
            log.error("스냅샷 순위 조회 실패: {}", investorType, e);
            ScheduledJobRun.markFailed("장중 수급 스냅샷 " + investorType, e);
        }

        return snapshots;
    }

    /**
     * 수급 급증 종목 조회
     */
    @Transactional(readOnly = true)
    public List<InvestorSurgeDto> getSurgeStocks(String investorType, BigDecimal minChange) {
        LocalDate today = LocalDate.now(clock);

        // 주말이면 금요일 데이터 조회
        if (today.getDayOfWeek() == DayOfWeek.SATURDAY) {
            today = today.minusDays(1);
        } else if (today.getDayOfWeek() == DayOfWeek.SUNDAY) {
            today = today.minusDays(2);
        }

        Optional<LocalTime> latestTimeOpt = snapshotRepository.findLatestSnapshotTime(today, investorType);

        // 오늘 데이터가 없으면 최근 영업일 데이터 조회
        if (latestTimeOpt.isEmpty()) {
            // 최대 7일 전까지 데이터 찾기
            for (int i = 1; i <= 7; i++) {
                LocalDate prevDate = today.minusDays(i);
                // 주말 스킵
                if (prevDate.getDayOfWeek() == DayOfWeek.SATURDAY ||
                    prevDate.getDayOfWeek() == DayOfWeek.SUNDAY) {
                    continue;
                }
                latestTimeOpt = snapshotRepository.findLatestSnapshotTime(prevDate, investorType);
                if (latestTimeOpt.isPresent()) {
                    today = prevDate;
                    break;
                }
            }
        }

        if (latestTimeOpt.isEmpty()) {
            log.info("스냅샷 데이터 없음: investorType={}", investorType);
            return Collections.emptyList();
        }

        LocalTime latestTime = latestTimeOpt.get();

        // ★ Freshness check: 거래시간(평일 08:00~20:00, NXT 포함)에 30분 이상 오래된 스냅샷이면 경고
        LocalDateTime snapshotDateTime = LocalDateTime.of(today, latestTime);
        LocalDateTime now = LocalDateTime.now(clock);   // 주입 시계(수집 경로와 같은 출처) — 벽시계면 이 판정을 시험할 수 없다
        long staleMinutes = java.time.Duration.between(snapshotDateTime, now).toMinutes();
        // 휴장일엔 수집이 멈추므로(collectIntradaySnapshot 가드) '오래됨'이 정상이다 — 같은 달력으로 판정해야
        // 평일 공휴일에 조회마다 WARN 이 쌓이지 않는다(달력은 주말을 포함한다).
        boolean isTradingHours = !marketCalendar.isMarketClosed(now.toLocalDate())
                && now.toLocalTime().isAfter(LocalTime.of(8, 0))
                && now.toLocalTime().isBefore(LocalTime.of(20, 0));
        if (isTradingHours && staleMinutes > 30) {
            // 같은 스냅샷이 오래된 동안은 조회마다 되풀이하지 않는다(2026-10-07) — 10시 전 기관 수급은 KIS 가 아직 안 줘서
            // 직전 거래일 스냅샷이 최신인 게 정상인데, 화면·워머가 부를 때마다 같은 WARN 이 쌓였다(하루 ~30줄). 새 스냅샷이 와도
            // 계속 오래되면 그 스냅샷으로 한 번 더 알린다 — 경보를 끄는 게 아니라 반복만 없앤다(§5).
            String key = today + " " + latestTime;
            if (!key.equals(lastStaleWarned.put(investorType, key))) {
                log.warn("[InvestorSurge] ⚠ 스냅샷 데이터 오래됨! 최신: {} {} ({}분 전) - investorType={}",
                        today, latestTime, staleMinutes, investorType);
            }
        }

        // 화면이 부를 때마다 도는 조회 경로다 — 요청당 로그는 DEBUG (2026-08-31).
        // 수집(장중 스냅샷 시작/완료, 저장 N건)은 INFO 그대로 둔다.
        log.debug("최신 스냅샷 조회: date={}, time={}, investorType={}", today, latestTime, investorType);

        // 전체 스냅샷을 가져와서 금액 기준 정렬
        List<InvestorIntradaySnapshot> surgeSnapshots = snapshotRepository.findLatestSnapshots(
                today, latestTime, investorType);

        log.debug("스냅샷 조회 결과: {} 건, date={}, time={}, investorType={}",
                surgeSnapshots.size(), today, latestTime, investorType);

        // minChange 필터 적용 — netBuyAmount(누적 순매수금액) 기준으로 필터링
        if (minChange != null && minChange.compareTo(BigDecimal.ZERO) > 0) {
            final BigDecimal filterAmount = minChange;
            surgeSnapshots = surgeSnapshots.stream()
                    .filter(s -> s.getNetBuyAmount() != null && s.getNetBuyAmount().compareTo(filterAmount) >= 0)
                    .collect(Collectors.toList());
        }

        // 종목코드 기준 중복 제거 (가장 최신 데이터만 유지)
        Map<String, InvestorIntradaySnapshot> uniqueSnapshots = new LinkedHashMap<>();
        for (InvestorIntradaySnapshot snapshot : surgeSnapshots) {
            String key = snapshot.getStockCode();
            if (!uniqueSnapshots.containsKey(key)) {
                uniqueSnapshots.put(key, snapshot);
            }
        }

        return uniqueSnapshots.values().stream()
                .map(this::toSurgeDto)
                .collect(Collectors.toList());
    }

    /**
     * 전체 투자자 수급 급증 종목 조회
     */
    @Transactional(readOnly = true)
    public Map<String, List<InvestorSurgeDto>> getAllSurgeStocks(BigDecimal minChange) {
        // Redis L2 우선 — 워머가 10분마다 all_0 키로 모든 데이터 저장.
        // minChange 필터는 in-memory 로 적용 → 모든 minChange 값에 대해 캐시 hit.
        Map<String, List<InvestorSurgeDto>> l2 = redisCacheService.get(
                MarketCacheWarmerService.getCacheInvestorSurge(), "all_0",
                new TypeReference<Map<String, List<InvestorSurgeDto>>>() {});
        if (l2 != null && !l2.isEmpty()) {
            Map<String, List<InvestorSurgeDto>> result = (minChange != null && minChange.compareTo(BigDecimal.ZERO) > 0)
                    ? filterByMinChange(l2, minChange) : l2;
            // 캐시는 워머 시점 가격으로 굳어 있어 stale — stockPriceService L1 캐시에서 가격만 최신화
            enrichWithRealTimePrices(result);
            return result;
        }

        // Cache miss — DB 직접 조회 (워머 첫 사이클 또는 TTL 만료 직후의 짧은 윈도우)
        Map<String, List<InvestorSurgeDto>> fresh = computeAllSurgeStocksFromDb(minChange);
        enrichWithRealTimePrices(fresh);
        return fresh;
    }

    /**
     * DB 에서 직접 compute — 캐시 우회. 워머/리프레시 전용.
     */
    private Map<String, List<InvestorSurgeDto>> computeAllSurgeStocksFromDb(BigDecimal minChange) {
        Map<String, List<InvestorSurgeDto>> result = new HashMap<>();
        List<InvestorSurgeDto> foreignStocks = getSurgeStocks("FOREIGN", minChange);
        List<InvestorSurgeDto> institutionStocks = getSurgeStocks("INSTITUTION", minChange);
        result.put("FOREIGN", foreignStocks);
        result.put("INSTITUTION", institutionStocks);
        result.put("COMMON", getCommonStocks(foreignStocks, institutionStocks));
        return result;
    }

    /**
     * 워머 전용 — 캐시 우회하고 DB 에서 새로 compute 한 결과를 Redis 에 직접 저장.
     * <p>
     * Phase 3 이전에는 워머가 {@link #getAllSurgeStocks}(0)을 호출했는데 그 메서드가 Redis 우선
     * 조회라 캐시 hit 시 stale 데이터를 그대로 받아 다시 put → 영원히 stale 한 데이터로 굳던 버그.
     * Phase 3 에서 캐시 사용 범위가 minChange 전체로 넓어지면서 프론트에도 stale 가시화됨.
     */
    @Transactional(readOnly = true)
    public void refreshAllSurgeStocksCache() {
        Map<String, List<InvestorSurgeDto>> fresh = computeAllSurgeStocksFromDb(BigDecimal.ZERO);
        if (fresh != null && !fresh.isEmpty()) {
            redisCacheService.put(
                    MarketCacheWarmerService.getCacheInvestorSurge(), "all_0",
                    fresh, java.time.Duration.ofMinutes(15));
        }
    }

    /**
     * 캐시된 전체 데이터에서 minChange(누적 순매수) 이상만 추출.
     * - 캐시 hit 시 in-memory filter 로 모든 minChange 값 처리
     */
    private Map<String, List<InvestorSurgeDto>> filterByMinChange(
            Map<String, List<InvestorSurgeDto>> source, BigDecimal minChange) {
        Map<String, List<InvestorSurgeDto>> filtered = new HashMap<>();
        for (Map.Entry<String, List<InvestorSurgeDto>> e : source.entrySet()) {
            List<InvestorSurgeDto> list = e.getValue() == null ? Collections.emptyList()
                    : e.getValue().stream()
                            .filter(s -> s.getNetBuyAmount() != null
                                    && s.getNetBuyAmount().compareTo(minChange) >= 0)
                            .collect(Collectors.toList());
            filtered.put(e.getKey(), list);
        }
        return filtered;
    }

    /**
     * 스냅샷의 stale 가격을 실시간 가격으로 보정
     * - 종목명-현재가 매핑 불일치 방지
     * - 캐시 전용 조회 (API 호출 없음) → 봇 매수 사이클 지연 방지
     * - 캐시 미스 시 스냅샷 가격 유지
     */
    private void enrichWithRealTimePrices(Map<String, List<InvestorSurgeDto>> allStocks) {
        Set<String> allCodes = new HashSet<>();
        for (List<InvestorSurgeDto> stocks : allStocks.values()) {
            for (InvestorSurgeDto stock : stocks) {
                if (stock.getStockCode() != null) {
                    allCodes.add(stock.getStockCode());
                }
            }
        }

        if (allCodes.isEmpty()) return;

        try {
            Map<String, StockPriceDto> prices = stockPriceService.getStockPricesFromCacheOnly(new ArrayList<>(allCodes));

            int enriched = 0;
            for (List<InvestorSurgeDto> stocks : allStocks.values()) {
                for (InvestorSurgeDto stock : stocks) {
                    StockPriceDto price = prices.get(stock.getStockCode());
                    if (price != null && price.getCurrentPrice() != null) {
                        stock.setCurrentPrice(price.getCurrentPrice());
                        stock.setChangeRate(price.getChangeRate());
                        stock.setPriceRealtime(true);
                        enriched++;
                    }
                }
            }

            log.debug("실시간 가격 보정 완료: {}/{}종목 (캐시 히트)", enriched, allCodes.size());
        } catch (Exception e) {
            log.warn("실시간 가격 보정 실패 (스냅샷 가격 유지): {}", e.getMessage());
        }
    }

    /**
     * 외국인과 기관 공통 순매수 종목 조회
     */
    @Transactional(readOnly = true)
    public List<InvestorSurgeDto> getCommonSurgeStocks(BigDecimal minChange) {
        List<InvestorSurgeDto> foreignStocks = getSurgeStocks("FOREIGN", minChange);
        List<InvestorSurgeDto> institutionStocks = getSurgeStocks("INSTITUTION", minChange);
        return getCommonStocks(foreignStocks, institutionStocks);
    }

    /**
     * 두 리스트에서 공통 종목 추출
     * - Null Safety: BigDecimal 연산 시 null을 ZERO로 처리
     * - Map 중복 키: 최신 값으로 덮어쓰기
     * - 순위 재산정: 합산 금액 기준 내림차순 정렬 후 1위부터 순위 부여
     */
    private List<InvestorSurgeDto> getCommonStocks(List<InvestorSurgeDto> foreignStocks,
                                                    List<InvestorSurgeDto> institutionStocks) {
        // Null Safety: 입력 리스트가 null이면 빈 리스트로 처리
        if (foreignStocks == null || institutionStocks == null) {
            return Collections.emptyList();
        }

        // 기관 종목 코드 Set 생성
        Set<String> institutionCodes = institutionStocks.stream()
                .map(InvestorSurgeDto::getStockCode)
                .filter(code -> code != null)
                .collect(Collectors.toSet());

        // 기관 데이터 Map으로 변환 (중복 키 발생 시 최신 값으로 덮어쓰기)
        Map<String, InvestorSurgeDto> institutionMap = institutionStocks.stream()
                .filter(s -> s.getStockCode() != null)
                .collect(Collectors.toMap(
                        InvestorSurgeDto::getStockCode,
                        s -> s,
                        (existing, replacement) -> replacement
                ));

        // 외국인 종목 중 기관에도 있는 종목만 필터링하고, 합산 정보로 DTO 생성
        List<InvestorSurgeDto> commonStocks = foreignStocks.stream()
                .filter(foreign -> foreign.getStockCode() != null)
                .filter(foreign -> institutionCodes.contains(foreign.getStockCode()))
                .map(foreign -> {
                    InvestorSurgeDto institution = institutionMap.get(foreign.getStockCode());

                    // Null Safety: BigDecimal 연산 시 null을 ZERO로 처리
                    BigDecimal foreignNetBuy = foreign.getNetBuyAmount() != null
                            ? foreign.getNetBuyAmount() : BigDecimal.ZERO;
                    BigDecimal instNetBuy = institution.getNetBuyAmount() != null
                            ? institution.getNetBuyAmount() : BigDecimal.ZERO;
                    BigDecimal foreignChange = foreign.getAmountChange() != null
                            ? foreign.getAmountChange() : BigDecimal.ZERO;
                    BigDecimal instChange = institution.getAmountChange() != null
                            ? institution.getAmountChange() : BigDecimal.ZERO;

                    // 외국인 + 기관 합산
                    BigDecimal totalNetBuy = foreignNetBuy.add(instNetBuy);
                    BigDecimal totalChange = foreignChange.add(instChange);

                    // surgeLevel 결정
                    String surgeLevel = "NORMAL";
                    if (totalNetBuy.compareTo(SURGE_THRESHOLD_HOT) >= 0) {
                        surgeLevel = "HOT";
                    } else if (totalNetBuy.compareTo(SURGE_THRESHOLD_WARM) >= 0) {
                        surgeLevel = "WARM";
                    }

                    // trendStatus 계산
                    String trendStatus = calculateTrendStatus(totalNetBuy, totalChange);
                    String trendStatusName = getTrendStatusName(trendStatus);

                    // 공통 종목용 DTO 생성 (currentRank는 나중에 재산정)
                    return InvestorSurgeDto.builder()
                            .stockCode(foreign.getStockCode())
                            .stockName(foreign.getStockName())
                            .investorType("COMMON")
                            .investorTypeName("외국인+기관")
                            .snapshotTime(foreign.getSnapshotTime())
                            .snapshotDate(foreign.getSnapshotDate())
                            .netBuyAmount(totalNetBuy)
                            .amountChange(totalChange)
                            .currentPrice(foreign.getCurrentPrice())
                            .changeRate(foreign.getChangeRate())
                            .priceRealtime(foreign.isPriceRealtime())   // 가격의 시점도 같이 옮긴다
                            .currentRank(0) // 임시값, 아래에서 재산정
                            .rankChange(0)
                            .foreignNetBuy(foreignNetBuy)
                            .institutionNetBuy(instNetBuy)
                            .surgeLevel(surgeLevel)
                            .trendStatus(trendStatus)
                            .trendStatusName(trendStatusName)
                            .build();
                })
                .sorted((a, b) -> b.getNetBuyAmount().compareTo(a.getNetBuyAmount())) // 합산 금액 내림차순 정렬
                .collect(Collectors.toList());

        // 순위 재산정: 정렬된 리스트 기준으로 1위부터 순위 부여
        for (int i = 0; i < commonStocks.size(); i++) {
            commonStocks.get(i).setCurrentRank(i + 1);
        }

        return commonStocks;
    }

    /**
     * 특정 종목의 당일 장중 가집계 — <b>집계가 들어온 시각만</b>(2026-12-28).
     *
     * <p>스냅샷은 10분마다 쌓이지만 KIS 가집계는 하루 네댓 번만 바뀐다. 나머지는 같은 주수에 그때 주가를 다시 곱한 값이라
     * (12/24 삼성전자 기관 60행 중 새 집계는 10:00·11:00·13:10·14:20 넷) 그대로 늘어놓으면 '변화량 −12.3억' 같은 없던 매매가 생긴다.
     * 변화는 저장된 값이 아니라 앞 집계 뒤로 새로 산 만큼({@link #newBuying})이고, 첫 집계는 견줄 앞이 없어 null 이다.
     */
    @Transactional(readOnly = true)
    public List<InvestorSurgeDto> getStockIntradayTrend(String stockCode, String investorType) {
        LocalDate today = LocalDate.now();

        // 주말 처리
        if (today.getDayOfWeek() == DayOfWeek.SATURDAY) {
            today = today.minusDays(1);
        } else if (today.getDayOfWeek() == DayOfWeek.SUNDAY) {
            today = today.minusDays(2);
        }

        // 오늘 해당 종목 데이터가 있는지 확인
        List<InvestorIntradaySnapshot> snapshots = snapshotRepository
                .findByStockCodeAndSnapshotDateAndInvestorTypeOrderBySnapshotTimeAsc(
                        stockCode, today, investorType);

        // 오늘 데이터가 없으면 최근 7일간 데이터 찾기
        if (snapshots.isEmpty()) {
            for (int i = 1; i <= 7; i++) {
                LocalDate prevDate = today.minusDays(i);
                // 주말 스킵
                if (prevDate.getDayOfWeek() == DayOfWeek.SATURDAY ||
                    prevDate.getDayOfWeek() == DayOfWeek.SUNDAY) {
                    continue;
                }
                snapshots = snapshotRepository
                        .findByStockCodeAndSnapshotDateAndInvestorTypeOrderBySnapshotTimeAsc(
                                stockCode, prevDate, investorType);
                if (!snapshots.isEmpty()) {
                    log.debug("종목 수급 추이 조회: stockCode={}, investorType={}, date={} ({}건)",
                            stockCode, investorType, prevDate, snapshots.size());
                    break;
                }
            }
        } else {
            log.debug("종목 수급 추이 조회: stockCode={}, investorType={}, date={} ({}건)",
                    stockCode, investorType, today, snapshots.size());
        }

        List<InvestorSurgeDto> tallies = new ArrayList<>();
        InvestorIntradaySnapshot last = null;
        for (InvestorIntradaySnapshot now : snapshots) {
            if (now.getNetBuyAmount() == null) continue;
            BigDecimal bought = last == null ? null : newBuying(now, last);
            if (bought != null && bought.signum() == 0) continue;
            InvestorSurgeDto dto = toSurgeDto(now);
            dto.setAmountChange(bought);
            tallies.add(dto);
            last = now;
        }
        return tallies;
    }

    /**
     * 수동으로 스냅샷 수집 트리거
     */
    public Map<String, Integer> collectSnapshotManually() {
        Map<String, Integer> result = new HashMap<>();

        try {
            collectAndSaveSnapshot("FOREIGN");
            result.put("FOREIGN", 1);

            Thread.sleep(1000);

            // 기관 데이터는 10:00 이후부터 KIS에서 제공
            if (LocalTime.now().isBefore(LocalTime.of(10, 0))) {
                log.info("기관 데이터 미제공 시간 (10:00 이전) — 기관 수집 스킵");
                result.put("INSTITUTION", 0);
            } else {
                collectAndSaveSnapshot("INSTITUTION");
                result.put("INSTITUTION", 1);
            }
        } catch (Exception e) {
            log.error("수동 스냅샷 수집 실패", e);
        }

        return result;
    }

    /**
     * 오래된 알림 기록(24시간 이상) 정리.
     * 스냅샷 정리는 BatchJobCleanupService.cleanOldSnapshots(30일)가 master — 여기서는 alert 만 담당.
     *
     * 부하 분산(2026-08-24): 06:00 -> 06:40. DART/KRX 갱신과 같은 초에 뜨던 것을 뒤로 뺐다.
     * 요일 제한은 두지 않는다 — 24시간 경과분 정리는 매일 돌아야 주말치가 쌓이지 않고, 작업 자체가 가볍다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 40 6 * * *", zone = "Asia/Seoul")
    public void cleanupExpiredSurgeAlerts() {
        if (!schedulerLockService.tryLock("investor-surge.alert-cleanup", java.time.Duration.ofMinutes(30))) {
            log.debug("알림 기록 정리 다른 인스턴스에서 진행 중 — 스킵");
            return;
        }
        cleanupExpiredAlerts();
    }

    private InvestorSurgeDto toSurgeDto(InvestorIntradaySnapshot snapshot) {
        // null 체크 및 기본값 설정
        BigDecimal netBuyAmount = snapshot.getNetBuyAmount() != null ? snapshot.getNetBuyAmount() : BigDecimal.ZERO;
        BigDecimal amountChange = snapshot.getAmountChange() != null ? snapshot.getAmountChange() : BigDecimal.ZERO;

        // surgeLevel 계산 - netBuyAmount 또는 amountChange 기준
        String surgeLevel = "NORMAL";
        BigDecimal checkAmount = amountChange.compareTo(BigDecimal.ZERO) > 0 ? amountChange : netBuyAmount;
        if (checkAmount.compareTo(SURGE_THRESHOLD_HOT) >= 0) {
            surgeLevel = "HOT";
        } else if (checkAmount.compareTo(SURGE_THRESHOLD_WARM) >= 0) {
            surgeLevel = "WARM";
        }

        Double changePercent = null;
        if (amountChange.compareTo(BigDecimal.ZERO) != 0 && netBuyAmount.compareTo(BigDecimal.ZERO) != 0) {
            BigDecimal prevAmount = netBuyAmount.subtract(amountChange);
            if (prevAmount.compareTo(BigDecimal.ZERO) != 0) {
                changePercent = amountChange
                        .divide(prevAmount.abs(), 4, RoundingMode.HALF_UP)
                        .multiply(new BigDecimal("100"))
                        .doubleValue();
            }
        }

        // trendStatus 계산 (누적금액 + 변화량 조합)
        String trendStatus = calculateTrendStatus(netBuyAmount, amountChange);
        String trendStatusName = getTrendStatusName(trendStatus);

        return InvestorSurgeDto.builder()
                .stockCode(snapshot.getStockCode())
                .stockName(snapshot.getStockName())
                .investorType(snapshot.getInvestorType())
                .investorTypeName(getInvestorTypeName(snapshot.getInvestorType()))
                .snapshotTime(snapshot.getSnapshotTime())
                .snapshotDate(snapshot.getSnapshotDate())
                .netBuyAmount(netBuyAmount)
                .amountChange(amountChange)
                .changePercent(changePercent)
                .currentRank(snapshot.getRankNum() != null ? snapshot.getRankNum() : 0)
                .rankChange(snapshot.getRankChange() != null ? snapshot.getRankChange() : 0)
                .currentPrice(snapshot.getCurrentPrice())
                .changeRate(snapshot.getChangeRate())
                .surgeLevel(surgeLevel)
                .trendStatus(trendStatus)
                .trendStatusName(trendStatusName)
                .build();
    }

    /**
     * 추세 상태 계산
     * - 누적 순매수 금액(currentTotal) 부호 기준으로 결정
     * - ACCUMULATING: 순매수 양수 → 초록색 '매수 집중'
     * - PROFIT_TAKING: 순매수 음수 → 주황색 '차익 실현'
     * - NORMAL: 0 또는 판단 불가
     */
    private String calculateTrendStatus(BigDecimal currentTotal, BigDecimal changeAmount) {
        if (currentTotal.compareTo(BigDecimal.ZERO) > 0) {
            return "ACCUMULATING";  // 순매수 양수 → 매수 집중
        } else if (currentTotal.compareTo(BigDecimal.ZERO) < 0) {
            return "PROFIT_TAKING"; // 순매수 음수 → 차익 실현
        } else {
            return "NORMAL";
        }
    }

    /**
     * 추세 상태 한글명
     */
    private String getTrendStatusName(String trendStatus) {
        switch (trendStatus) {
            case "ACCUMULATING": return "매수 집중";
            case "PROFIT_TAKING": return "차익 실현";
            case "NORMAL": return "";
            default: return "";
        }
    }

    private String getInvestorTypeName(String investorType) {
        switch (investorType) {
            case "FOREIGN": return "외국인";
            case "INSTITUTION": return "기관";
            default: return investorType;
        }
    }

    // ============================================================
    // 텔레그램 급등 알림 관련
    // ============================================================

    /** 회차 알림에서 자세히 적는 종목 수(갈래별) — 넘치는 종목도 이름과 금액은 적는다. */
    private static final int ALERT_DETAIL_LIMIT = 8;

    /** 회차 알림의 한 종목 — 순매수(쌍끌이는 합산)·새로 산 금액(억)과 그 아래 적을 말. */
    private record SurgeLine(String stockName, BigDecimal netBuy, BigDecimal change, String detail) {}

    /**
     * 수급 급증 알림 — 한 회차에 걸린 종목을 한 통으로 보낸다.
     *
     * <p>고르는 조건은 그대로다: 쌍끌이(외국인·기관 둘 다 순매수, 합산 30억·새 매수 5억 이상) / 단독(100억·새 매수 10억 이상, 쌍끌이
     * 종목 제외), 같은 종목은 30분 안에 다시 알리지 않는다.
     *
     * <p>2026-12-28: 예전엔 종목마다 한 통씩이었다. 가집계는 하루 네댓 번 한꺼번에 갱신돼 12/24 14:22 엔 16통이 같은 초에,
     * 하루 50통 안팎이 갔다 — 시그널 채널의 다른 알림(매수 후보 가격·재료)이 그 사이에 묻혔다.
     */
    private void sendSurgeAlerts(List<InvestorIntradaySnapshot> foreignSnapshots,
                                  List<InvestorIntradaySnapshot> institutionSnapshots) {
        if (!telegramService.isEnabled()) {
            return;
        }

        // 만료된 알림 기록 정리
        cleanupExpiredAlerts();

        // 스냅샷을 Map으로 변환
        Map<String, InvestorIntradaySnapshot> foreignMap = foreignSnapshots.stream()
                .filter(s -> s.getNetBuyAmount() != null)
                .collect(Collectors.toMap(InvestorIntradaySnapshot::getStockCode, s -> s, (a, b) -> a));
        Map<String, InvestorIntradaySnapshot> institutionMap = institutionSnapshots.stream()
                .filter(s -> s.getNetBuyAmount() != null)
                .collect(Collectors.toMap(InvestorIntradaySnapshot::getStockCode, s -> s, (a, b) -> a));

        Set<String> commonCodes = extractCommonBuyingStocks(foreignMap, institutionMap);

        List<SurgeLine> common = new ArrayList<>();
        for (String stockCode : commonCodes) {
            if (canSendAlert(stockCode, "COMMON")) {
                InvestorIntradaySnapshot foreign = foreignMap.get(stockCode);
                common.add(commonLine(foreign, institutionMap.get(stockCode)));
                markAlertSent(stockCode, foreign.getStockName(), "COMMON", "COMMON_BUY");
                // 쌍끌이로 알렸으면 개별 알림도 쿨다운 적용 (중복 알림 방지)
                markAlertSent(stockCode, foreign.getStockName(), "FOREIGN", "COMMON_BUY");
                markAlertSent(stockCode, foreign.getStockName(), "INSTITUTION", "COMMON_BUY");
            }
        }
        List<SurgeLine> foreignOnly = singleLines(foreignMap, commonCodes, "FOREIGN");
        List<SurgeLine> institutionOnly = singleLines(institutionMap, commonCodes, "INSTITUTION");
        if (common.isEmpty() && foreignOnly.isEmpty() && institutionOnly.isEmpty()) return;

        LocalTime at = LocalTime.now(clock);
        telegramService.sendSignal(surgeMessage(at, common, foreignOnly, institutionOnly));
        log.info("[수급 급증] {} 알림 1통 — 쌍끌이 {} · 외국인 단독 {} · 기관 단독 {}종목",
                at.format(DateTimeFormatter.ofPattern("HH:mm")), common.size(), foreignOnly.size(), institutionOnly.size());
    }

    /** 한쪽만 산 종목 — 100억 이상(HOT) AND 새 매수 10억 이상, 쌍끌이로 알린 종목 제외. */
    private List<SurgeLine> singleLines(Map<String, InvestorIntradaySnapshot> byCode, Set<String> commonCodes, String investorType) {
        List<SurgeLine> lines = new ArrayList<>();
        for (Map.Entry<String, InvestorIntradaySnapshot> entry : byCode.entrySet()) {
            String stockCode = entry.getKey();
            InvestorIntradaySnapshot snapshot = entry.getValue();
            if (commonCodes.contains(stockCode)) {
                continue;
            }
            BigDecimal change = zeroIfNull(snapshot.getAmountChange());
            if (snapshot.getNetBuyAmount().compareTo(SURGE_THRESHOLD_HOT) >= 0
                    && change.compareTo(HOT_CHANGE_THRESHOLD) >= 0
                    && canSendAlert(stockCode, investorType)) {
                lines.add(new SurgeLine(snapshot.getStockName(), snapshot.getNetBuyAmount(), change, priceText(snapshot)));
                markAlertSent(stockCode, snapshot.getStockName(), investorType, "HOT");
                log.info("🌊 {} 단독 HOT 알림: {} ({}) - {}억 / 최근 {}", getInvestorTypeName(investorType),
                        snapshot.getStockName(), stockCode, formatAmount(snapshot.getNetBuyAmount()), signedAmount(change));
            }
        }
        return lines;
    }

    /**
     * 쌍끌이 종목 추출
     * 조건: 외국인 순매수 > 0 AND 기관 순매수 > 0 AND 합산 >= 30억 AND 변화량 합산 >= 5억
     */
    private Set<String> extractCommonBuyingStocks(
            Map<String, InvestorIntradaySnapshot> foreignMap,
            Map<String, InvestorIntradaySnapshot> institutionMap) {

        Set<String> commonCodes = new HashSet<>();

        for (String stockCode : foreignMap.keySet()) {
            // 기관에도 있는지 확인
            if (!institutionMap.containsKey(stockCode)) {
                continue;
            }

            InvestorIntradaySnapshot foreign = foreignMap.get(stockCode);
            InvestorIntradaySnapshot institution = institutionMap.get(stockCode);

            BigDecimal foreignNetBuy = foreign.getNetBuyAmount();
            BigDecimal instNetBuy = institution.getNetBuyAmount();

            // 둘 다 순매수 > 0 확인
            if (foreignNetBuy.compareTo(BigDecimal.ZERO) <= 0
                    || instNetBuy.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }

            // 합산 30억 이상 확인
            BigDecimal totalNetBuy = foreignNetBuy.add(instNetBuy);
            if (totalNetBuy.compareTo(COMMON_SURGE_THRESHOLD) < 0) {
                continue;
            }

            // 변화량 합산 5억 이상 확인 (스팸 방지: 이미 매수해놓고 가만히 있는 종목 제외)
            BigDecimal foreignChange = foreign.getAmountChange() != null ? foreign.getAmountChange() : BigDecimal.ZERO;
            BigDecimal instChange = institution.getAmountChange() != null ? institution.getAmountChange() : BigDecimal.ZERO;
            BigDecimal totalChange = foreignChange.add(instChange);

            if (totalChange.compareTo(COMMON_CHANGE_THRESHOLD) >= 0) {
                commonCodes.add(stockCode);
                log.debug("쌍끌이 후보: {} - 합산 {}억 / 최근 +{}억",
                        foreign.getStockName(), formatAmount(totalNetBuy), formatAmount(totalChange));
            }
        }

        return commonCodes;
    }

    /** 장중 수급은 가집계다(§4c.7) — 알림도 그렇게 말한다(2026-12-24). */
    private static final String TALLY_NOTE = "ℹ️ 장중 가집계 — 확정치는 장 마감 뒤에 나옵니다";

    /**
     * 쌍끌이 한 줄 — '강력 매수'라 부르지 않는다(2026-12-24): 이 플랫폼에서 그 말은 종합추천 75점 이상의 등급이고,
     * 이 알림은 가집계 금액 조건일 뿐이다.
     */
    private SurgeLine commonLine(InvestorIntradaySnapshot foreign, InvestorIntradaySnapshot institution) {
        BigDecimal foreignChange = zeroIfNull(foreign.getAmountChange());
        BigDecimal instChange = zeroIfNull(institution.getAmountChange());
        BigDecimal total = foreign.getNetBuyAmount().add(institution.getNetBuyAmount());
        BigDecimal change = foreignChange.add(instChange);
        log.info("🚨 쌍끌이 알림: {} ({}) - 합산 {}억 / 최근 {} (외국인 {}억 + 기관 {}억)",
                foreign.getStockName(), foreign.getStockCode(), formatAmount(total), signedAmount(change),
                formatAmount(foreign.getNetBuyAmount()), formatAmount(institution.getNetBuyAmount()));
        return new SurgeLine(foreign.getStockName(), total, change, priceText(foreign)
                + "\n   외국인 " + formatAmount(foreign.getNetBuyAmount()) + "억 (" + signedAmount(foreignChange) + ")"
                + " · 기관 " + formatAmount(institution.getNetBuyAmount()) + "억 (" + signedAmount(instChange) + ")");
    }

    /** 한 회차의 알림 한 통 — 갈래마다 새로 산 금액이 큰 순. */
    private String surgeMessage(LocalTime at, List<SurgeLine> common, List<SurgeLine> foreignOnly, List<SurgeLine> institutionOnly) {
        StringBuilder sb = new StringBuilder("<b>🚨 장중 수급 급증 — ")
                .append(at.format(DateTimeFormatter.ofPattern("HH:mm"))).append(" 가집계</b>\n");
        appendSection(sb, "🤝 <b>[쌍끌이]</b> 외국인·기관 동시 순매수", common);
        appendSection(sb, "🌊 <b>[수급 쏠림]</b> 외국인 순매수 100억 이상", foreignOnly);
        appendSection(sb, "🌊 <b>[수급 쏠림]</b> 기관 순매수 100억 이상", institutionOnly);
        return sb.append("\n괄호의 +는 직전 집계 뒤 새로 산 금액\n").append(TALLY_NOTE)
                .append("\n━━━━━━━━━━━━━━━━\n🤖 MyPlatform 수급 알림").toString();
    }

    private void appendSection(StringBuilder sb, String title, List<SurgeLine> lines) {
        if (lines.isEmpty()) return;
        List<SurgeLine> sorted = lines.stream()
                .sorted(Comparator.comparing(SurgeLine::change).thenComparing(SurgeLine::netBuy).reversed())
                .toList();
        sb.append('\n').append(title).append(' ').append(sorted.size()).append("종목\n");
        for (SurgeLine l : sorted.subList(0, Math.min(ALERT_DETAIL_LIMIT, sorted.size()))) {
            sb.append("• <b>").append(TelegramNotificationService.escapeHtml(l.stockName())).append("</b> ")
                    .append(formatAmount(l.netBuy())).append("억 (").append(signedAmount(l.change())).append(") · ")
                    .append(l.detail()).append('\n');
        }
        if (sorted.size() > ALERT_DETAIL_LIMIT) {
            List<SurgeLine> rest = sorted.subList(ALERT_DETAIL_LIMIT, sorted.size());
            sb.append("외 ").append(rest.size()).append("종목: ").append(rest.stream()
                    .map(l -> TelegramNotificationService.escapeHtml(l.stockName()) + " " + formatAmount(l.netBuy()) + "억")
                    .collect(Collectors.joining(", "))).append('\n');
        }
    }

    private static BigDecimal zeroIfNull(BigDecimal v) {
        return v != null ? v : BigDecimal.ZERO;
    }

    /** '215,000원 (+2.30%)' — 모르는 값은 지어내지 않고 뺀다(§4c). */
    private static String priceText(InvestorIntradaySnapshot s) {
        if (s.getCurrentPrice() == null) return "현재가 모름";
        String price = String.format("%,.0f원", s.getCurrentPrice());
        return s.getChangeRate() == null ? price : price + String.format(" (%+.2f%%)", s.getChangeRate());
    }

    /**
     * 알림 발송 가능 여부 확인 (30분 내 재발송 금지) - DB 기반
     */
    private boolean canSendAlert(String stockCode, String investorType) {
        String key = stockCode + "_" + investorType;
        LocalDateTime cutoffTime = DateTimeUtil.kstNow().minusMinutes(ALERT_COOLDOWN_MINUTES);
        return !alertHistoryRepository.existsRecentAlert(key, cutoffTime);
    }

    /**
     * 알림 발송 기록 - DB에 저장
     */
    private void markAlertSent(String stockCode, String stockName, String investorType, String alertType) {
        AlertHistory alert = new AlertHistory();
        alert.setAlertKey(stockCode + "_" + investorType);
        alert.setStockCode(stockCode);
        alert.setStockName(stockName);
        alert.setInvestorType(investorType);
        alert.setAlertType(alertType);
        alert.setSentAt(DateTimeUtil.kstNow());
        alertHistoryRepository.save(alert);
    }

    /**
     * 만료된 알림 기록 정리 (24시간 이상 지난 기록 삭제) - DB 기반
     */
    @Transactional
    public void cleanupExpiredAlerts() {
        LocalDateTime cutoff = DateTimeUtil.kstNow().minusHours(24);
        alertHistoryRepository.deleteOldAlerts(cutoff);
        log.debug("오래된 알림 기록 정리 완료: {} 이전", cutoff);
    }

    /**
     * 금액 포맷팅 (억원 단위)
     */
    private String formatAmount(BigDecimal amount) {
        if (amount == null) return "0";
        return String.format("%,.0f", amount);
    }

    /** 부호를 붙인 금액 — 판 쪽은 '-14억'(예전엔 늘 '+'를 앞에 붙여 '+-14억'이 나갔다, 2026-12-24). */
    private static String signedAmount(BigDecimal amount) {
        long eok = amount == null ? 0 : amount.setScale(0, RoundingMode.HALF_UP).longValue();
        return eok == 0 ? "0억" : String.format("%+,d억", eok);
    }
}
