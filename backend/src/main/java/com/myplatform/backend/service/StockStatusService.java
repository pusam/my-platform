package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.core.util.DateTimeUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 상장종목 상태 관리 서비스
 * - 부팅 직후 + 매일 08:30 KIS 종목마스터에서 KOSPI+KOSDAQ 상장종목 목록 동기화
 * - 거래정지/상장폐지 종목 자동 감지
 * - SectorStockConfig의 종목 필터링에 사용
 *
 * <p>소스는 2026-08-31 에 KRX → KIS 종목마스터로 교체했다. 사유·실측은 아래 상수 주석.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class StockStatusService {

    // ⚠⚠ KRX data.krx.co.kr 은 이 용도로 死다 — 되돌리지 말 것 (2026-08-31 실측 확정).
    //
    //  ① 단발 getJsonData(Referer 만) → 본문 "LOGOUT"(세션 거부)
    //     — SHORT_SELLING_DEAD_FEED_DIAGNOSIS §2(2026-07-07)에서 이미 확정된 死패턴.
    //  ② 그 문서의 권고대로 2026-08-21 에 "OTP 2단계"로 전환했는데, 주소를
    //     /comm/bldAttendant/getOtp.cmd 로 적었다. **그런 엔드포인트는 없다.**
    //     존재하지 않는 경로와 이 경로의 응답이 200 / 2952 바이트 에러페이지로 **완전히 동일**하다
    //     (대조군 POST /comm/bldAttendant/thisDoesNotExist.cmd 와 바이트 일치).
    //     즉 이 서비스는 전환 이후 단 한 번도 동기화에 성공한 적이 없다.
    //  ③ 진짜 OTP 엔드포인트(/comm/fileDn/GenerateOTP/generate.cmd)도 이제 "LOGOUT" 이다.
    //     홈+로더 페이지로 JSESSIONID·__smVisitorID 를 확보한 세션으로 재요청해도 동일.
    //     → KRX 쪽엔 되살릴 경로가 남아 있지 않다. 여기서 KRX 를 다시 시도하지 말 것.
    //
    // 대체 소스 = KIS 종목마스터 파일(아래). 고른 이유:
    //  - **전 종목이 들어 있다.** KIND corpList(=KrxStockMasterSeeder 소스)는 회사 단위라
    //    우선주가 빠진다(KOSPI 848행). 축소된 집합을 이 게이트에 넣으면 우선주 전체가
    //    무음 fail-CLOSED 로 사라진다 — 아래 시장별 게이트 주석이 경고하는 바로 그 사고.
    //    KIS 마스터는 6자리 코드 3,934개(005935 삼성전자우 포함)로 **상위집합**이라
    //    잘못돼도 fail-open 방향이다.
    //  - 이 플랫폼이 이미 KIS 에 전면 의존한다(시세·주문). 새 벤더가 늘지 않는다.
    //  - 매일 갱신된다(실측: 당일 07:35 타임스탬프).
    // 검증(2026-08-31): SectorStockConfig 139종목 전부 마스터에 존재 — 누락 0건.
    private static final String KIS_MASTER_URL =
            "https://new.real.download.dws.co.kr/common/master/%s_code.mst.zip";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** 마스터 파일 이름 조각 — KRX 의 mktId(STK/KSQ) 자리를 대신한다. */
    private static final String MARKET_KOSPI = "kospi";
    private static final String MARKET_KOSDAQ = "kosdaq";

    private final RestTemplate restTemplate;
    private final TelegramNotificationService telegramService;
    private final com.myplatform.backend.config.SectorStockConfig sectorStockConfig;
    private final com.myplatform.backend.repository.StockPriceHistoryRepository priceHistoryRepository;
    private final com.myplatform.backend.repository.StockPriceRepository stockPriceRepository;
    private final StockMasterService stockMasterService;

    // 정상 거래 가능 종목 코드 셋 (KIS 종목마스터 기준)
    private final Set<String> activeStockCodes = ConcurrentHashMap.newKeySet();

    // 거래정지/상폐 감지된 종목 (코드 → 사유)
    private final ConcurrentHashMap<String, String> suspendedStocks = new ConcurrentHashMap<>();

    /**
     * 마스터의 거래정지·정리매매 칸이 Y 인 종목(2026-11-04). 목록에 있는 것만 봐서는 상폐밖에 못 잡는다 — 거래정지 종목은 상장이 유지돼 목록에
     * 남는다. 칸은 파일 끝 고정폭 구역에 있다({@link #parseMasterHalts}).
     */
    private final Set<String> masterHaltedCodes = ConcurrentHashMap.newKeySet();
    static final String MASTER_HALT_REASON = "KIS 종목마스터 거래정지·정리매매";
    /** 이보다 많으면 칸 위치가 바뀐 것으로 본다 — 11/4 실측 120건/3,963건(3.0%). */
    static final double MAX_MASTER_HALT_SHARE = 0.15;

    // 거래량 기반 거래정지 감지(2026-09-07) — 이오플로우 294090 이 is_active=1 로 마법의공식 #1. 최근 봉 전부 volume=0 이 실측 신호.
    // ⚠ 봉이 있는 종목(후보 풀 약 650)만 볼 수 있다 — 11/4 마스터의 정지 110종목 중 7종목만 최근 봉이 있었다. 주 판정은 위 마스터 칸이고, 이 감지는
    // 동기화(08:30) 뒤에 정지된 종목을 다음 날 봉으로 잡는 보조다.
    private final Set<String> volumeHaltedCodes = ConcurrentHashMap.newKeySet();
    static final int HALT_WINDOW_DAYS = 7;
    static final long HALT_MIN_BARS = 3;

    /**
     * 액면변경 판정의 정지 증거를 세는 창 — 게이트의 7일보다 <b>훨씬 길다</b>. 018470 은 8/21 정지 뒤 봉이
     * 8/28 에서 끊겨 7일 창으로는 증거가 0 인데, 정작 그 종목이 판정 대상이다(2026-09-11).
     */
    static final int HALT_EVIDENCE_WINDOW_DAYS = 90;
    static final String HALT_REASON = "최근 " + HALT_WINDOW_DAYS + "일 봉 " + HALT_MIN_BARS + "개 이상 전부 거래량 0";

    /**
     * 액면변경(병합/분할) 의심 — 코드 → 근거. <b>게이트가 아니다</b>: 종목은 멀쩡하고 저장 이력만 못 쓴다.
     * {@link #isActive} 에 영향을 주지 않으며(제외 대상 아님), 가격도 보정하지 않는다(§3).
     * 용도는 가시성뿐 — 관제실 규칙 ⑭ 가 읽는다.
     */
    private final ConcurrentHashMap<String, String> suspectedCorporateActions = new ConcurrentHashMap<>();

    private volatile LocalDateTime lastSyncTime = null;

    /** 거래량 정지 감지가 이 프로세스에서 한 번 이상 성공했는가 — {@link #isHaltGateLoaded()}. */
    private volatile boolean haltGateLoaded = false;

    /**
     * 우선주가 상장된 회사의 주식 수(보통주 코드 → 보통주·우선주, 2026-11-05) — EPS·BPS 의 분모다({@code StockFinancialDataCollector}).
     * 마스터 동기화가 성공할 때 통째로 바꾼다. 재시작하면 부팅 동기화까지 비어 있다({@link #isPreferredSharesLoaded()}).
     */
    private volatile Map<String, ListedShares> preferredShareCompanies = Map.of();
    private volatile boolean preferredSharesLoaded = false;

    /**
     * 종목이 정상 거래 가능한지 확인
     * - 동기화 전이면 true 반환 (안전 모드)
     * - 동기화 후에는 상장 목록에 있는 종목만 true
     */
    public boolean isActive(String stockCode) {
        // 게이트 극성 불변 — UNVERIFIED(동기화 전 fail-open)는 종전대로 true 다.
        return activeStatus(stockCode) != ActiveStatus.HALTED;
    }

    /**
     * 거래 가능 여부의 <b>세 상태</b> — 읽기 전용(2026-09-17 감사 F5).
     *
     * <p>{@link #isActive} 의 {@code true} 는 "거래 가능을 확인했다"와 "아직 확인 못 했지만 차단할 근거가
     * 없다(동기화 전 fail-open)"를 <b>한 값으로 뭉갠다</b>. 게이트로는 그게 맞지만(막을 근거가 없으면
     * 통과), 체크리스트가 그 true 를 "정상"으로 <b>표시</b>하면 미확인을 확인으로 위장하게 된다(§4c).
     * 그래서 표시층이 구분할 수 있게 상태를 따로 준다 — <b>게이트 동작은 바꾸지 않는다</b>.
     */
    public ActiveStatus activeStatus(String stockCode) {
        if (masterHaltedCodes.contains(stockCode) || volumeHaltedCodes.contains(stockCode)) return ActiveStatus.HALTED;
        if (activeStockCodes.isEmpty()) return ActiveStatus.UNVERIFIED;   // 마스터 동기화 전
        return activeStockCodes.contains(stockCode) ? ActiveStatus.ACTIVE : ActiveStatus.HALTED;
    }

    /** 마스터 동기화 시각 — 표시층의 "언제 기준인가"용. 아직 없으면 null. */
    public LocalDateTime lastSyncAt() {
        return lastSyncTime;
    }

    /**
     * 게이트가 채워졌는가 — 거래량 정지 감지가 한 번 이상 끝났다(운영에선 마스터 동기화가 성공한 뒤에만 돈다).
     * 부팅 직후 소비자가 기다릴 신호다(2026-09-30): 두 목록 다 메모리라 재시작하면 비고, {@link #syncOnStartup} 은
     * 비동기 풀에서 차례를 기다린다. 그 사이 {@link #isActive} 는 모두 통과(fail-open)라, 그때 스크리너를 돌리면
     * 정지 종목이 그냥 들어간다 — 2026-09-29 22:54 AI 스윙 1·3위가 거래정지 종목(이오플로우·삼부토건)이었다.
     * 게이트 동작(극성)은 바꾸지 않는다 — 기다릴지는 소비자가 정한다.
     */
    public boolean isHaltGateLoaded() {
        return haltGateLoaded;
    }

    /** 우선주 주식 수를 한 번이라도 읽었는가 — 아니면 {@link #preferredListedShares} 의 0 은 '없다'가 아니라 '모른다'다. */
    public boolean isPreferredSharesLoaded() {
        return preferredSharesLoaded;
    }

    /** 그 회사의 우선주 상장주식수(주) — 보통주 코드로 묻는다. 우선주가 없거나 모르면 0. */
    public long preferredListedShares(String stockCode) {
        ListedShares shares = stockCode == null ? null : preferredShareCompanies.get(stockCode);
        return shares == null ? 0L : shares.preferred();
    }

    /**
     * (보통주 + 우선주) ÷ 보통주 — 우선주가 없거나 모르면 1. {@code market_cap} 은 그 코드(보통주) 시가총액이라 EPS·BPS 와 분모가 다르다.
     * 시가총액 ÷ PER 로 순이익을 되짚을 때 이 값을 곱한다({@link EarningsQuality#perImpliedNetIncome}).
     */
    public BigDecimal shareCountRatio(String stockCode) {
        ListedShares shares = stockCode == null ? null : preferredShareCompanies.get(stockCode);
        if (shares == null || shares.common() <= 0) return BigDecimal.ONE;
        return BigDecimal.valueOf(shares.common() + shares.preferred())
                .divide(BigDecimal.valueOf(shares.common()), 6, java.math.RoundingMode.HALF_UP);
    }

    /** 무상증자 일정 — 필드 주입(없으면 우선주 비율만). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BonusIssueService bonusIssueService;

    /**
     * 재무 행이 PER 을 만들 때 쓴 주식 수 ÷ 그 행 시가총액의 주식 수(2026-12-24) — 우선주에 더해, 그 행의 날짜에 권리락은 지났는데 아직
     * 상장되지 않은 무상신주까지. 시가총액은 KIS 상장주식수 기준이라 이 비율을 곱해야 PER 이 쓴 순이익이 나온다
     * ({@link EarningsQuality#perImpliedNetIncome}) — 빠뜨리면 순이익이 배정 비율만큼 작게 나와 '이익의 질' 판정이 무뎌진다.
     */
    public BigDecimal shareCountRatioOf(StockFinancialData row) {
        BigDecimal ratio = shareCountRatio(row.getStockCode());
        BigDecimal cap = row.getMarketCap();
        BigDecimal price = row.getCurrentPrice();
        if (bonusIssueService == null || row.getReportDate() == null
                || cap == null || cap.signum() <= 0 || price == null || price.signum() <= 0) return ratio;
        BigDecimal listed = cap.multiply(BigDecimal.valueOf(100_000_000L)).divide(price, 0, java.math.RoundingMode.HALF_UP);
        if (listed.signum() <= 0) return ratio;
        long pending = bonusIssueService.pendingShares(row.getStockCode(), row.getReportDate(), listed.longValue());
        return pending <= 0 ? ratio
                : ratio.add(BigDecimal.valueOf(pending).divide(listed, 6, java.math.RoundingMode.HALF_UP));
    }

    /**
     * 마스터가 '온전하다'고 볼 최소 크기 — 문서 기대값 KOSPI 2,110 + KOSDAQ 1,824 ≈ 3,934 의 약 90%(2026-10-07). 동기화 게이트는
     * '빈 시장'과 '100건 미만'만 막아서 한 시장이 일부만 내려받힌 목록도 통과한다 — 그런 목록에서 '없다'를 상폐로 쓰면 멀쩡한 종목이
     * 빠진다. 상폐로 쓸 때만 이 문턱을 더 건다(게이트 {@link #isActive} 의 극성·동작은 그대로).
     */
    static final int MIN_MASTER_SIZE_FOR_DELISTED = 3_500;

    /**
     * 상장폐지로 확인된 종목인가 — 온전한 KIS 종목마스터에 없을 때만 true(2026-10-07). 동기화 전·잘린 목록이면 false(모른다, §4c).
     * <b>거래정지는 상폐가 아니다</b>(상장 유지 — 재개하면 바로 다시 다뤄야 한다). 재무 수집 유니버스가 오래전 상폐 코드를 빼는 데 쓴다.
     */
    public boolean isKnownDelisted(String stockCode) {
        return knownDelisted(activeStockCodes, stockCode);
    }

    /** 순수 판정 — 마스터가 문턱 이상이고 그 목록에 없으면 상폐. */
    static boolean knownDelisted(Set<String> master, String code) {
        return code != null && master.size() >= MIN_MASTER_SIZE_FOR_DELISTED && !master.contains(code);
    }

    public enum ActiveStatus {
        /** 상장 목록에서 확인됨. */
        ACTIVE,
        /** 거래정지·상폐(마스터 부재·마스터 거래정지/정리매매 칸 또는 거래량 0 감지). */
        HALTED,
        /** 마스터 동기화 전 — 차단할 근거가 없을 뿐 "거래 가능 확인"은 아니다. */
        UNVERIFIED
    }

    /**
     * 종목 목록에서 거래정지/상폐 종목 필터링 — 마스터 fail-open(빈 목록=통과) semantics 는 그대로,
     * 거래량 기반 정지 감지만 그 앞에서 항상 적용된다.
     */
    public List<String> filterActiveStocks(List<String> stockCodes) {
        return stockCodes.stream()
                .filter(this::isActive)
                .toList();
    }

    /**
     * 거래량 기반 거래정지 감지 갱신 — {@link #syncListedStocks()} 끝에서 호출(부팅 1회 + 08:30).
     * 조회 실패는 이전 감지 목록 유지(fail-open, §4c) — 빈 결과로 위장하지 않는다.
     */
    public void refreshVolumeHalts() {
        try {
            List<String> halted = priceHistoryRepository.findCodesWithAllZeroVolumeSince(
                    DateTimeUtil.kstNow().toLocalDate().minusDays(HALT_WINDOW_DAYS), HALT_MIN_BARS);
            Set<String> next = new HashSet<>(halted);
            if (!next.equals(volumeHaltedCodes)) {
                log.info("[종목상태] 거래량 기반 거래정지 {}건 (이전 {}건): {}",
                        next.size(), volumeHaltedCodes.size(), next.stream().sorted().limit(20).toList());
            }
            volumeHaltedCodes.retainAll(next);
            volumeHaltedCodes.addAll(next);
            suspendedStocks.entrySet().removeIf(e -> HALT_REASON.equals(e.getValue()) && !next.contains(e.getKey()));
            next.forEach(c -> suspendedStocks.putIfAbsent(c, HALT_REASON));
            haltGateLoaded = true;   // 게이트 목록이 채워진 뒤 — 아래 액면변경 감지는 게이트가 아니다
            detectCorporateActions();
        } catch (Exception e) {
            log.warn("[종목상태] 거래량 기반 정지 감지 실패 — 이전 감지 목록({}건) 유지: {}",
                    volumeHaltedCodes.size(), e.getMessage());
            ScheduledJobRun.markFailed("거래량 기반 거래정지 감지", e);
        }
    }

    /**
     * 거래정지/상폐 감지된 종목 맵 반환
     */
    public Map<String, String> getSuspendedStocks() {
        return Collections.unmodifiableMap(suspendedStocks);
    }

    /** 액면변경 의심 종목 맵(코드 → 근거) — 관제실 규칙 ⑭ 입력. 게이트 아님. */
    public Map<String, String> getSuspectedCorporateActions() {
        return Collections.unmodifiableMap(suspectedCorporateActions);
    }

    /**
     * 정지 종목 중 <b>현재가가 굳은 저장가의 정수배</b>인 것을 액면변경 의심으로 표시한다.
     *
     * <p>2026-09-11 조일알미늄(018470): 저장가 973·현재가 4,865(정확히 5.00배)를 가격 이상치 그물이
     * "응답 일괄 배수 오염"으로 오진했다 — 실제는 거래정지 중 액면병합 5:1. 오진이 위험한 이유는 사람을
     * KIS 응답 버그 추적으로 보내기 때문이다. 판정은 순수함수 {@code CorporateActionDetector} 단일 출처.
     *
     * <p>조회 실패는 이전 표시 유지(fail-open, §4c) — 빈 결과로 "액면변경 없음"을 위장하지 않는다.
     */
    private void detectCorporateActions() {
        try {
            List<Object[]> candidates = priceHistoryRepository.findCodesWhoseLatestBarIsZeroVolume();
            if (candidates.isEmpty()) {
                suspectedCorporateActions.clear();
                return;
            }

            java.time.LocalDate today = DateTimeUtil.kstNow().toLocalDate();
            List<String> codes = candidates.stream().map(r -> (String) r[0]).toList();
            Map<String, Long> zeroBars = new java.util.HashMap<>();
            for (Object[] row : priceHistoryRepository.countZeroVolumeBars(
                    codes, today.minusDays(HALT_EVIDENCE_WINDOW_DAYS))) {
                zeroBars.put((String) row[0], ((Number) row[1]).longValue());
            }

            Map<String, String> found = new java.util.HashMap<>();
            for (Object[] row : candidates) {
                String code = (String) row[0];
                java.math.BigDecimal lastBarClose = (java.math.BigDecimal) row[2];

                com.myplatform.backend.entity.StockPrice priceRow = stockPriceRepository
                        .findTopByStockCodeOrderByFetchedAtDesc(code)
                        .orElse(null);
                if (priceRow == null || priceRow.getFetchedAt() == null) {
                    continue;   // 현재가를 모른다 = 판정 불가(§4c)
                }
                long priceAgeDays = java.time.temporal.ChronoUnit.DAYS
                        .between(priceRow.getFetchedAt().toLocalDate(), today);

                var verdict = com.myplatform.backend.util.CorporateActionDetector.judge(
                        lastBarClose, priceRow.getCurrentPrice(),
                        priceAgeDays, zeroBars.getOrDefault(code, 0L));
                if (verdict.suspected()) {
                    found.put(code, verdict.detail());
                }
            }

            for (Map.Entry<String, String> e : found.entrySet()) {
                if (!suspectedCorporateActions.containsKey(e.getKey())) {
                    log.warn("[종목상태] 액면변경 의심 {} — {} (이력 비교 불가; 게이트·가격 무보정)",
                            e.getKey(), e.getValue());
                }
            }
            suspectedCorporateActions.keySet().retainAll(found.keySet());
            suspectedCorporateActions.putAll(found);
        } catch (Exception e) {
            log.warn("[종목상태] 액면변경 감지 실패 — 이전 표시({}건) 유지: {}",
                    suspectedCorporateActions.size(), e.getMessage());
            ScheduledJobRun.markFailed("액면변경 감지", e);
        }
    }

    public LocalDateTime getLastSyncTime() {
        return lastSyncTime;
    }

    /**
     * 부팅 직후 1회 동기화(비동기 — 부팅을 막지 않는다).
     *
     * <p><b>왜 필요한가</b>: 목록은 메모리에만 있고 재시작하면 사라진다. 예전엔 여기서 로그만 찍고
     * 실제 동기화는 08:30 크론뿐이었다 — 즉 <b>08:30 이후에 재시작하면 그날 하루 종일</b>
     * {@code activeStockCodes} 가 비어 게이트가 전면 fail-open(거래정지·상폐 종목이 추천·발굴·봇에
     * 그대로 통과) 이었고, 아무 로그도 남지 않았다. 부팅 시 채우면 그 창이 사라진다.
     *
     * <p>실패해도 앱은 정상 기동한다(빈 목록 = 종전과 같은 fail-open, 08:30 크론이 재시도).
     */
    @EventListener(ApplicationReadyEvent.class)
    @Async
    public void syncOnStartup() {
        try {
            syncListedStocks();
        } catch (Exception e) {
            log.warn("[종목상태] 부팅 시 동기화 실패 — 08:30 크론이 재시도한다: {}", e.getMessage());
        }
    }

    /**
     * 매일 08:30 상장종목 동기화 (장 시작 전)
     * + 섹터 종목 중 거래정지/상폐 감지 → 텔레그램 알림
     */
    /** 동기화 노후 경보 임계 — 이보다 오래면 게이트 데이터가 죽은 것으로 보고 경보. */
    private static final java.time.Duration SYNC_STALE_ALERT = java.time.Duration.ofHours(48);

    /** 동기화 크론(평일 08:30) — 관제실 노후 판정(DataAnomalyRules.stockStatusStale)이 '예정된 실행을 놓쳤는가'를 이 값으로 본다. */
    public static final String SYNC_CRON = "0 30 8 * * MON-FRI";

    @Scheduled(scheduler = "batchScheduler", cron = SYNC_CRON, zone = "Asia/Seoul")
    public void scheduledSync() {
        syncListedStocks();
        // 경보 조건은 isEmpty 가 아니라 lastSyncTime 노후(2026-08-21 리뷰 B-6) — syncListedStocks 는 실패 시
        // 기존 목록을 유지하므로, 한 번이라도 성공한 뒤 피드가 죽으면 목록은 영원히 비지 않는다.
        // isEmpty 로만 경보하면 그 가장 흔한 시나리오(운영 중 사망)에서 경보가 영영 안 울리고,
        // 신규 상장은 전부 fail-closed·신규 거래정지는 전부 통과인 채 몇 주가 조용히 지나간다.
        boolean stale = lastSyncTime == null
                || lastSyncTime.isBefore(DateTimeUtil.kstNow().minus(SYNC_STALE_ALERT));
        if (!stale) {
            detectSuspendedInSectors(new ArrayList<>(sectorStockConfig.getAllStockCodes()));
            return;
        }
        String since = lastSyncTime == null ? "부팅 후 성공 0회"
                : "마지막 성공 " + lastSyncTime.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"));
        log.error("[종목상태] 상장종목 동기화 노후({}) — 거래정지/상폐 제외 게이트가 옛 목록/무필터로 동작 중", since);
        try {
            telegramService.sendRisk("<b>⚠️ 종목상태 동기화 노후</b>\n\n"
                    + "상장종목 목록 동기화(KIS 종목마스터): " + since + "\n"
                    + "거래정지/상폐 제외 게이트(추천·발굴·봇)가 옛 목록 또는 무필터(fail-open)로 동작 중.\n\n"
                    + "━━━━━━━━━━━━━━━━\n🤖 MyPlatform 종목 상태 알림");
        } catch (Exception e) {
            ScheduledJobRun.markFailed("종목상태 동기화 노후 알림", e);
        }
    }

    /**
     * KIS 종목마스터에서 상장종목 목록 동기화.
     *
     * <p>이름이 {@code syncFromKrx} 였다가 소스 교체(2026-08-31)와 함께 바뀌었다 —
     * 죽은 소스 이름을 남겨두면 다음 사람이 KRX 를 되살리려 든다.
     */
    public void syncListedStocks() {
        log.info("[종목상태] 상장종목 동기화 시작(KIS 종목마스터)...");
        Set<String> newActiveCodes = ConcurrentHashMap.newKeySet();
        Set<String> newMasterHalts = new HashSet<>();
        Map<String, ListedShares> newPreferredShares = new HashMap<>();
        Map<String, String> newNames = new HashMap<>();

        try {
            // KOSPI 종목 수집
            Set<String> kospiCodes = fetchMarketStockList(MARKET_KOSPI, KOSPI_LAYOUT, newMasterHalts, newPreferredShares, newNames);
            log.info("[종목상태] KOSPI 종목 {}건 수집", kospiCodes.size());

            // 1초 딜레이 (연속 다운로드 부하 완화)
            Thread.sleep(1000);

            // KOSDAQ 종목 수집
            Set<String> kosdaqCodes = fetchMarketStockList(MARKET_KOSDAQ, KOSDAQ_LAYOUT, newMasterHalts, newPreferredShares, newNames);
            log.info("[종목상태] KOSDAQ 종목 {}건 수집", kosdaqCodes.size());

            // ⚠ 시장별 게이트(2026-08-21 리뷰 B-5) — 아래 합산 <100 게이트는 "한 시장만 실패"를 원리적으로
            // 못 잡는다: KOSPI ~950건 성공 + KOSDAQ 0건이어도 950>100 으로 통과 → activeStockCodes 가
            // KOSPI 전용이 되어 KOSDAQ ~1,700종목 전체가 무음 fail-CLOSED(발굴·봇·대조군 유니버스에서 소멸)
            // + detectSuspendedInSectors 가 KOSDAQ 섹터 종목을 전부 "상폐 의심"으로 오탐. 한쪽이라도
            // 비면 전체 취소(기존 목록 유지)가 안전.
            if (kospiCodes.isEmpty() || kosdaqCodes.isEmpty()) {
                log.error("[종목상태] 시장 단위 수집 실패(KOSPI {}건 / KOSDAQ {}건) — 동기화 취소(기존 목록 유지)",
                        kospiCodes.size(), kosdaqCodes.size());
                ScheduledJobRun.markFailed("상장 종목 목록 — 한 시장을 받지 못했다(KOSPI " + kospiCodes.size() + " / KOSDAQ " + kosdaqCodes.size() + ")");
                return;
            }
            newActiveCodes.addAll(kospiCodes);
            newActiveCodes.addAll(kosdaqCodes);

        } catch (Exception e) {
            log.error("[종목상태] 동기화 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("상장 종목 목록", e);
            return; // 실패 시 기존 데이터 유지
        }

        if (newActiveCodes.size() < 100) {
            log.warn("[종목상태] 수집 종목 수 {}건 — 비정상적으로 적어 동기화 취소", newActiveCodes.size());
            ScheduledJobRun.markFailed("상장 종목 목록 — " + newActiveCodes.size() + "건뿐이라 쓰지 않았다");
            return;
        }

        activeStockCodes.clear();
        activeStockCodes.addAll(newActiveCodes);
        lastSyncTime = DateTimeUtil.kstNow();
        log.info("[종목상태] 동기화 완료 — 총 {}건 ({})", activeStockCodes.size(), lastSyncTime);

        applyMasterHalts(newMasterHalts, newActiveCodes.size());
        applyMasterPreferredShares(newPreferredShares);
        refreshVolumeHalts();
        try {
            stockMasterService.applyExchangeNames(newNames);
        } catch (Exception e) {
            log.warn("[종목상태] 거래소 종목명 적용 실패 — 이전 이름을 그대로 쓴다: {}", e.getMessage());
            ScheduledJobRun.markFailed("거래소 종목명", e);
        }
    }

    /** 우선주 주식 수 교체 — 회사 수가 이상하면 칸 위치가 바뀐 것으로 보고 이전 값을 유지한다(틀린 분모로 EPS 를 만드는 게 더 나쁘다). */
    private void applyMasterPreferredShares(Map<String, ListedShares> next) {
        if (!plausiblePreferredCompanies(next.size())) {
            log.warn("[종목상태] 마스터 우선주 칸 {}개 회사 — 비정상이라 쓰지 않는다(레코드 형식 변경 의심, 이전 {}개 유지)",
                    next.size(), preferredShareCompanies.size());
            ScheduledJobRun.markFailed("종목마스터 우선주 칸 — " + next.size() + "개 회사라 쓰지 않았다");
            return;
        }
        if (next.size() != preferredShareCompanies.size()) {
            log.info("[종목상태] 우선주가 상장된 회사 {}개 (이전 {}개)", next.size(), preferredShareCompanies.size());
        }
        preferredShareCompanies = Map.copyOf(next);
        preferredSharesLoaded = true;
    }

    /** 우선주가 상장된 회사 수가 말이 되는가 — 11/5 실측 98. 0 이면 칸을 못 읽은 것이다. 순수 함수. */
    static boolean plausiblePreferredCompanies(int companies) {
        return companies >= 30 && companies <= 500;
    }

    /** 마스터 거래정지 목록 교체 — 비정상적으로 많으면 칸 위치가 바뀐 것으로 보고 이전 목록을 유지한다(멀쩡한 종목을 통째로 막는 게 더 나쁘다). */
    private void applyMasterHalts(Set<String> next, int listed) {
        if (!plausibleHaltShare(next.size(), listed)) {
            log.warn("[종목상태] 마스터 거래정지 칸 {}건/{}건 — 비정상적으로 많아 쓰지 않는다(레코드 형식 변경 의심, 이전 {}건 유지)",
                    next.size(), listed, masterHaltedCodes.size());
            ScheduledJobRun.markFailed("종목마스터 거래정지 칸 — " + next.size() + "건이라 쓰지 않았다");
            return;
        }
        if (!next.equals(masterHaltedCodes)) {
            log.info("[종목상태] 마스터 거래정지·정리매매 {}건 (이전 {}건): {}",
                    next.size(), masterHaltedCodes.size(), next.stream().sorted().limit(20).toList());
        }
        masterHaltedCodes.retainAll(next);
        masterHaltedCodes.addAll(next);
        suspendedStocks.entrySet().removeIf(e -> MASTER_HALT_REASON.equals(e.getValue()) && !next.contains(e.getKey()));
        next.forEach(c -> suspendedStocks.putIfAbsent(c, MASTER_HALT_REASON));
    }

    /** 거래정지 건수가 상식 범위인가. 순수 함수. */
    static boolean plausibleHaltShare(int halted, int listed) {
        return listed > 0 && halted <= listed * MAX_MASTER_HALT_SHARE;
    }

    /**
     * SectorStockConfig의 종목 중 상장 목록에 없는 종목 감지
     * syncListedStocks() 이후 호출
     */
    public List<String> detectSuspendedInSectors(List<String> sectorStockCodes) {
        if (activeStockCodes.isEmpty()) return Collections.emptyList();

        // '목록에 없음' 사유만 지운다 — 거래량·마스터 칸 기반 정지 항목은 각자 갱신 경로가 관리
        suspendedStocks.entrySet().removeIf(e -> !HALT_REASON.equals(e.getValue()) && !MASTER_HALT_REASON.equals(e.getValue()));
        List<String> suspended = new ArrayList<>();

        for (String code : sectorStockCodes) {
            if (!activeStockCodes.contains(code)) {
                suspended.add(code);
                suspendedStocks.put(code, "상장 목록에 없음");
            }
        }

        if (!suspended.isEmpty()) {
            String msg = String.format(
                    "<b>⚠️ 거래정지/상폐 종목 감지</b>\n\n" +
                    "섹터 설정 종목 중 상장 목록에 없는 종목 %d건:\n%s\n\n" +
                    "⏰ %s\n━━━━━━━━━━━━━━━━\n🤖 MyPlatform 종목 상태 알림",
                    suspended.size(),
                    suspended.stream()
                            .map(c -> "  • " + c)
                            .reduce((a, b) -> a + "\n" + b)
                            .orElse(""),
                    DateTimeUtil.kstNow().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
            );
            telegramService.sendRisk(msg);
            log.warn("[종목상태] 거래정지/상폐 감지 {}건: {}", suspended.size(), suspended);
        } else {
            log.info("[종목상태] 모든 섹터 종목이 상장 목록에 존재 — 정상");
        }

        return suspended;
    }

    /**
     * 시장별 상장종목 코드 수집 — KIS 종목마스터 파일(zip) 다운로드 → 파싱.
     *
     * <p>KRX 경로가 왜 사라졌는지는 클래스 상단 상수 주석에 실측과 함께 적혀 있다(되돌리지 말 것).
     *
     * <p>실패는 전부 <b>빈 집합</b>으로 수렴하고, 호출측 시장별 게이트가 그걸 보고 동기화를
     * 취소하고 기존 목록을 유지한다. "수집 0건"을 정상 결과로 흘려보내지 않는다(§4c).
     *
     * @param market   {@link #MARKET_KOSPI} 또는 {@link #MARKET_KOSDAQ}
     * @param layout   그 시장 파일의 끝 구역 형식
     * @param haltsOut 거래정지·정리매매 코드를 더할 곳
     * @param preferredOut 우선주가 상장된 회사의 주식 수를 더할 곳
     * @param namesOut 거래소 종목명을 더할 곳
     */
    private Set<String> fetchMarketStockList(String market, MasterLayout layout, Set<String> haltsOut,
                                             Map<String, ListedShares> preferredOut, Map<String, String> namesOut) {
        String url = String.format(KIS_MASTER_URL, market);
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("User-Agent", USER_AGENT);
            ResponseEntity<byte[]> response = restTemplate.exchange(
                    url, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);

            byte[] zip = response.getBody();
            if (response.getStatusCode() != HttpStatus.OK || zip == null || zip.length == 0) {
                log.warn("[종목상태] KIS 마스터 {} 응답 비정상 — status={}, bytes={}",
                        market, response.getStatusCode(), zip == null ? "null" : zip.length);
                ScheduledJobRun.markFailed("KIS 종목마스터 " + market + " — 응답 " + response.getStatusCode());
                return Collections.emptySet();
            }
            Set<String> codes = readZippedMaster(zip);
            if (codes.isEmpty()) {
                // 내려받긴 했는데 코드가 0건 = 레코드 포맷 변경. 조용히 넘어가면 게이트가 다시 죽는다.
                log.warn("[종목상태] KIS 마스터 {} 파싱 0건 — 레코드 포맷 변경 의심(zip {}바이트)",
                        market, zip.length);
                ScheduledJobRun.markFailed("KIS 종목마스터 " + market + " — 읽은 종목이 없다(형식 변경 의심)");
            }
            haltsOut.addAll(readZippedMasterHalts(zip, layout));
            try {
                preferredOut.putAll(readZippedMasterPreferredShares(zip, layout));
                namesOut.putAll(readZippedMasterNames(zip, layout));
            } catch (Exception e) {
                // 주식 수·이름을 못 읽었다고 상장 목록을 버리지 않는다 — 이 메서드의 실패는 동기화 전체를 취소한다
                log.warn("[종목상태] KIS 마스터 {} 우선주·이름 칸 읽기 실패 — {}", market, e.getMessage());
            }
            return codes;
        } catch (Exception e) {
            log.warn("[종목상태] KIS 마스터 {} 조회 실패 — {}: {}",
                    market, e.getClass().getSimpleName(), e.getMessage());
            ScheduledJobRun.markFailed("KIS 종목마스터 " + market, e);
            return Collections.emptySet();
        }
    }

    /** zip 안 첫 파일 엔트리를 종목코드 집합으로. <b>순수 함수(테스트 대상)</b>. */
    static Set<String> readZippedMaster(byte[] zipBytes) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                return parseMasterCodes(zis);
            }
        }
        return Collections.emptySet();
    }

    /** zip 안 첫 파일 엔트리를 거래정지·정리매매 코드 집합으로. <b>순수 함수(테스트 대상)</b>. */
    static Set<String> readZippedMasterHalts(byte[] zipBytes, MasterLayout layout) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                return parseMasterHalts(zis, layout);
            }
        }
        return Collections.emptySet();
    }

    /** zip 안 첫 파일 엔트리를 종목코드별 거래소 종목명으로. <b>순수 함수(테스트 대상)</b>. */
    static Map<String, String> readZippedMasterNames(byte[] zipBytes, MasterLayout layout) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                return parseMasterNames(zis, layout);
            }
        }
        return Collections.emptyMap();
    }

    /** 단축코드(9바이트)와 표준코드(12바이트) 다음이 한글 종목명이다 — 공식 샘플의 {@code rf1[21:]}. */
    private static final int NAME_OFFSET = 21;

    /**
     * KIS 종목마스터(.mst) → 종목코드별 거래소 종목명. <b>순수 함수(테스트 대상)</b>.
     *
     * <p>이름은 EUC-KR 이라 바이트로 자른 뒤 푼다(2026-12-30 실측: 3,984개가 전부 온전히 풀린다). 괄호가 든 이름은 넣지 않는다 —
     * '인제니아테라퓨틱스(Reg.S)' 하나뿐이고, 그 이름으로는 뉴스를 찾을 수 없다. 스트림을 닫지 않는다.
     */
    static Map<String, String> parseMasterNames(InputStream mstStream, MasterLayout layout) throws IOException {
        Map<String, String> names = new HashMap<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(mstStream, StandardCharsets.ISO_8859_1));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.length() <= layout.tailWidth() + NAME_OFFSET) continue;
            String code = line.substring(0, 9).trim();
            if (!isShortCode(code)) continue;
            String name = new String(line.substring(NAME_OFFSET, line.length() - layout.tailWidth())
                    .getBytes(StandardCharsets.ISO_8859_1), Charset.forName("EUC-KR")).trim();
            if (!name.isEmpty() && name.indexOf('(') < 0 && name.indexOf('\uFFFD') < 0) names.put(code, name);
        }
        return names;
    }

    /** zip 안 첫 파일 엔트리를 우선주가 상장된 회사의 주식 수로. <b>순수 함수(테스트 대상)</b>. */
    static Map<String, ListedShares> readZippedMasterPreferredShares(byte[] zipBytes, MasterLayout layout) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                return parseMasterPreferredShares(zis, layout);
            }
        }
        return Collections.emptyMap();
    }

    /**
     * 마스터 파일 끝 고정폭 구역의 형식 — 공식 샘플 {@code kis_kospi_code_mst.py}·{@code kis_kosdaq_code_mst.py} 의 field_specs 합계와 위치
     * (줄바꿈 제외). 정리매매 칸은 거래정지 바로 뒤다. 실측 대조(2026-11-04): STX·멤레이비티·이오플로우 Y(네이버 거래정지 일치), 삼성전자·알테오젠 N.
     * 주식 수 칸은 천 주 단위다(2026-11-05 실측: 삼성전자 5,846,278 · 삼성전자우 802,371 · 현대차 203,466).
     *
     * @param tailWidth       끝 구역 길이
     * @param haltOffset      끝 구역 안 거래정지 칸 위치
     * @param sharesOffset    끝 구역 안 상장주수 칸(15자) 위치
     * @param preferredOffset 끝 구역 안 우선주 칸 위치 — '0' 이 보통주, 1·2·9 가 우선주
     */
    record MasterLayout(int tailWidth, int haltOffset, int sharesOffset, int preferredOffset) {}

    static final MasterLayout KOSPI_LAYOUT = new MasterLayout(227, 60, 113, 158);
    static final MasterLayout KOSDAQ_LAYOUT = new MasterLayout(221, 55, 108, 153);

    /** 우선주가 상장된 회사의 주식 수(주). */
    record ListedShares(long common, long preferred) {}

    /**
     * KIS 종목마스터(.mst) → 보통주 코드별 주식 수 — 우선주가 상장된 회사만. <b>순수 함수(테스트 대상)</b>.
     *
     * <p>우선주 코드는 앞 5자리가 보통주와 같고 끝이 다르다(005380 현대차 → 005385·005387·005389, 000880 한화 → 00088K). 짝인 보통주가 파일에
     * 없으면 넣지 않는다. 주권(그룹 ST)만 본다 — ETF·ETN·리츠에는 우선주가 없다. 칸을 못 읽으면 그 줄을 건너뛴다. 스트림을 닫지 않는다.
     */
    static Map<String, ListedShares> parseMasterPreferredShares(InputStream mstStream, MasterLayout layout) throws IOException {
        Map<String, Long> commons = new HashMap<>();
        Map<String, Long> preferreds = new HashMap<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(mstStream, StandardCharsets.ISO_8859_1));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.length() < layout.tailWidth() + 9) continue;
            String code = line.substring(0, 9).trim();
            if (!isShortCode(code)) continue;
            String tail = line.substring(line.length() - layout.tailWidth());
            if (!tail.startsWith("ST")) continue;
            long shares;
            try {
                shares = Long.parseLong(tail.substring(layout.sharesOffset(), layout.sharesOffset() + 15).trim()) * 1000L;
            } catch (NumberFormatException e) {
                continue;
            }
            if (shares <= 0) continue;
            char kind = tail.charAt(layout.preferredOffset());
            if (kind == '0') commons.put(code, shares);
            else if (kind != ' ') preferreds.merge(code.substring(0, 5) + "0", shares, Long::sum);
        }
        Map<String, ListedShares> out = new HashMap<>();
        preferreds.forEach((base, preferred) -> {
            Long common = commons.get(base);
            if (common != null) out.put(base, new ListedShares(common, preferred));
        });
        return out;
    }

    /**
     * KIS 종목마스터(.mst) → 거래정지·정리매매 종목코드 집합. <b>순수 함수(테스트 대상)</b>.
     *
     * <p>끝 구역은 전부 ASCII 라 줄 끝에서 재면 앞쪽 한글 이름 길이와 무관하다(ISO-8859-1 로 읽어 글자 = 바이트). 끝 구역이 없는 짧은 줄은 판정하지
     * 않는다(모르는 것을 정지로 보지 않는다). 스트림을 닫지 않는다 — zip 스트림 수명은 호출측이 관리한다.
     */
    static Set<String> parseMasterHalts(InputStream mstStream, MasterLayout layout) throws IOException {
        Set<String> halted = new HashSet<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(mstStream, StandardCharsets.ISO_8859_1));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.length() < layout.tailWidth() + 9) continue;
            String code = line.substring(0, 9).trim();
            if (!isShortCode(code)) continue;
            int at = line.length() - layout.tailWidth() + layout.haltOffset();
            if (line.charAt(at) == 'Y' || line.charAt(at + 1) == 'Y') {
                halted.add(code);
            }
        }
        return halted;
    }

    /**
     * KIS 종목마스터(.mst) → 6자리 종목코드 집합. <b>순수 함수(테스트 대상)</b>.
     *
     * <p>레코드는 고정폭이고 <b>앞 9바이트가 단축코드</b>(좌측정렬·공백패딩)다. 뒤쪽 필드는
     * 한글 종목명이 EUC-KR 가변 바이트라 바이트 오프셋으로 셀 수 없지만, 여기서 쓰는 앞 9바이트는
     * 전부 ASCII 라 <b>인코딩과 무관하게</b> 읽힌다 — 그래서 ISO-8859-1(바이트 1:1 매핑)로 읽는다.
     * 종목명은 {@link #parseMasterNames} 가 EUC-KR 로 푼다.
     *
     * <p><b>6자리 영숫자를 전부 받는다</b>(숫자만이 아니다). 실측(2026-08-31) 4,390개 단축코드 중
     * 순수 숫자 3,553 · <b>영문 섞인 6자리 381</b>(0000D0 같은 종류주식·신주인수권) · ELW 등 456.
     * 옛 KRX 파서는 {@code \d{6}} 만 받았는데, 이 게이트는 "목록에 없으면 제외"라 그 381개가
     * 조용히 fail-CLOSED 된다. 반대로 넉넉히 받으면 틀려도 통과(fail-open) 방향이라
     * <b>상위집합이 안전</b>하다 — ETF/ETN 이 섞여 들어오는 것도 같은 이유로 무해하다.
     * 9자리 ELW(F…)는 길이에서 걸러진다.
     *
     * <p>스트림을 닫지 않는다 — zip 스트림 수명은 호출측 try-with-resources 가 관리한다.
     */
    static Set<String> parseMasterCodes(InputStream mstStream) throws IOException {
        Set<String> codes = new HashSet<>();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(mstStream, StandardCharsets.ISO_8859_1));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.length() < 9) continue;
            String code = line.substring(0, 9).trim();
            if (isShortCode(code)) {
                codes.add(code);
            }
        }
        return codes;
    }

    /** 상장 단축코드 모양 = 6자리 영숫자(대문자). 종류주식(0000D0)까지 포함하려는 의도. */
    private static boolean isShortCode(String code) {
        if (code.length() != 6) return false;
        return code.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z'));
    }
}
