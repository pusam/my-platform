package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dto.EarningSurpriseDto;
import com.myplatform.backend.dto.NewsSummaryDto;
import com.myplatform.backend.entity.NewsSummary;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.repository.NewsSummaryRepository;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.config.SectorStockConfig;
import com.myplatform.core.util.DateTimeUtil;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 선점 레이더 — 4대 선행지표 통합 서비스
 * ① 정책/테마 뉴스 포착
 * ② 신고가 돌파 직전 (눌림목 대기)
 * ③ 대량보유(5%+) 공시 (DART 지분공시 D001 — 16:35 알림은 보유·관심종목의 새 공시만)
 * ④ 어닝 서프라이즈 예측 (D-7 이내)
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class PreemptiveRadarService {

    private final NewsSummaryRepository newsRepository;
    private final StockFinancialDataRepository financialDataRepository;
    private final EarningSurpriseService earningSurpriseService;
    private final StockPriceService stockPriceService;
    private final SectorStockConfig sectorConfig;
    private final TelegramNotificationService telegramService;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final DartDisclosureMonitorService disclosureMonitor;
    private final RedisCacheService redisCacheService;
    private final MarketCalendarService marketCalendar;
    private final Clock clock;

    @Value("${dart.api.key:}")
    private String dartApiKey;

    // 정책/테마 키워드 → 관련 섹터 매핑
    private static final Map<String, List<String>> POLICY_KEYWORDS = Map.ofEntries(
            Map.entry("반도체", List.of("반도체", "파운드리", "HBM", "메모리", "AI칩", "GPU")),
            Map.entry("2차전지", List.of("2차전지", "전고체", "배터리", "리튬", "양극재", "음극재", "전기차")),
            Map.entry("원전", List.of("원전", "SMR", "소형모듈원자로", "원자력", "핵융합")),
            Map.entry("방산", List.of("방산", "방위", "군수", "K-방산", "무기", "미사일")),
            Map.entry("로봇", List.of("로봇", "자율주행", "드론", "AI", "인공지능", "LLM", "생성형")),
            Map.entry("바이오", List.of("바이오", "신약", "FDA", "임상", "항암", "GLP-1")),
            Map.entry("조선", List.of("조선", "LNG선", "수주", "해운")),
            Map.entry("정책", List.of("국회", "법안", "정부", "지원", "예산", "산업부", "과기부", "국토부", "보조금", "세제혜택", "규제완화"))
    );

    // ==================== ① 정책/테마 뉴스 포착 ====================

    /**
     * 최근 24시간 뉴스에서 정책/테마 키워드 감지
     */
    public List<PolicyNewsDto> detectPolicyNews() {
        LocalDateTime since = DateTimeUtil.kstNow().minusHours(24);
        List<NewsSummary> recentNews = newsRepository.findBySummarizedAtBetweenOrderBySummarizedAtDesc(
                since, DateTimeUtil.kstNow());

        List<PolicyNewsDto> results = new ArrayList<>();
        for (NewsSummary news : recentNews) {
            String text = (news.getTitle() + " " + (news.getSummary() != null ? news.getSummary() : "")).toLowerCase();

            List<String> matchedSectors = new ArrayList<>();
            List<String> matchedKeywords = new ArrayList<>();

            for (Map.Entry<String, List<String>> entry : POLICY_KEYWORDS.entrySet()) {
                for (String keyword : entry.getValue()) {
                    if (text.contains(keyword.toLowerCase())) {
                        if (!matchedSectors.contains(entry.getKey())) {
                            matchedSectors.add(entry.getKey());
                        }
                        if (!matchedKeywords.contains(keyword)) {
                            matchedKeywords.add(keyword);
                        }
                    }
                }
            }

            if (!matchedKeywords.isEmpty()) {
                results.add(PolicyNewsDto.builder()
                        .title(news.getTitle())
                        .summary(news.getSummary())
                        .sentiment(news.getSentiment())
                        .sourceUrl(news.getSourceUrl())
                        .publishedAt(news.getSummarizedAt())
                        .matchedSectors(matchedSectors)
                        .matchedKeywords(matchedKeywords)
                        .build());
            }
        }

        return results;
    }

    // ==================== ② 눌림목 대기 (고점 근접 + 양호한 펀더멘탈) ====================

    /**
     * 섹터 종목 중 당일 고가 근접 + 양봉 + 거래량 양호한 종목
     * (52주 고가 데이터 없으므로 당일 가격 구조 기반으로 판단)
     */
    public List<NearHighDto> detectNearHighStocks() {
        List<NearHighDto> results = new ArrayList<>();
        Set<String> allCodes = sectorConfig.getAllStockCodes();

        // 배치로 시세 조회
        Map<String, com.myplatform.backend.dto.StockPriceDto> priceMap;
        try {
            priceMap = stockPriceService.getStockPrices(new ArrayList<>(allCodes));
        } catch (Exception e) {
            log.warn("[선점레이더] 배치 시세 조회 실패: {}", e.getMessage());
            return results;
        }

        for (var entry : priceMap.entrySet()) {
            try {
                var p = entry.getValue();
                if (p.getCurrentPrice() == null || p.getHighPrice() == null) continue;
                if (p.getHighPrice().compareTo(BigDecimal.ZERO) <= 0) continue;

                BigDecimal current = p.getCurrentPrice();
                BigDecimal high = p.getHighPrice();
                BigDecimal changeRate = p.getChangeRate() != null ? p.getChangeRate() : BigDecimal.ZERO;

                // 당일 고가 대비 -1% 이내 + 양봉(등락률 > 0)
                BigDecimal gapPercent = high.subtract(current)
                        .divide(high, 4, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100));

                if (gapPercent.compareTo(BigDecimal.valueOf(1)) <= 0
                        && changeRate.compareTo(BigDecimal.ZERO) > 0) {

                    results.add(NearHighDto.builder()
                            .stockCode(entry.getKey())
                            .stockName(sectorConfig.getStockName(entry.getKey()))
                            .currentPrice(current)
                            .highPrice(high)
                            .gapPercent(gapPercent.setScale(2, RoundingMode.HALF_UP))
                            .changeRate(changeRate)
                            .build());
                }
            } catch (Exception e) {
                // 개별 종목 실패 무시
            }
        }

        // 등락률 높은 순
        results.sort(Comparator.comparing(NearHighDto::getChangeRate).reversed());
        return results.size() > 20 ? results.subList(0, 20) : results;
    }

    // ==================== ③ 대량보유(5%+) 공시 (DART 지분공시 D001) ====================

    /** 공시 목록 쪽 수 상한 — 하루 약 50건(한 쪽 100건)이라 7일치도 서너 쪽이다. 넘으면 읽은 데까지만 쓰고 실패로 남긴다. */
    static final int LARGE_HOLDING_MAX_PAGES = 20;
    /** 거슬러 볼 최대 일수 — '보낸 공시' 기억({@link DartDisclosureMonitorService#SEEN_TTL})보다 짧아야 한 공시가 한 번만 나간다. */
    static final int LARGE_HOLDING_LOOKBACK_MAX_DAYS = DartDisclosureMonitorService.RECENT_WINDOW_DAYS;
    /** '끝까지 본 마지막 회차'(yyyyMMdd) 기억 — 서버가 꺼졌던 날·DART 가 답하지 않은 날 뒤에 이어서 보기 위해. */
    static final String CACHE_LARGE_HOLDING_RUN = "largeHoldingAlert";
    static final String KEY_LAST_RUN = "lastRun";
    private static final Duration LAST_RUN_TTL = Duration.ofDays(30);
    /** 텔레그램 한 통은 4,096자 — 넘으면 통째로 거절된다. 여유를 두고 자른다. */
    static final int LARGE_HOLDING_MESSAGE_MAX_CHARS = 3_500;
    /** 원문 주소 한 줄의 상한 — 진짜 주소는 59자(접수번호 14자리)다. */
    private static final int LARGE_HOLDING_LINK_MAX_CHARS = 100;
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * DART 에서 읽은 대량보유 보고서(전 종목). {@code complete=false} 면 끝까지 못 읽었다 — '공시 없음'이 아니다(§4c).
     * {@code otherReports} = 같은 응답에 섞여 온 다른 지분공시(싣지 않은 행) 수.
     */
    record LargeHoldingFetch(List<LargeHoldingDto> rows, boolean complete, int otherReports) {}

    /** 한 통에 실은 글과 실은 건수 — 못 실은 건은 '보냄'으로 기억하지 않는다. */
    record LargeHoldingMessage(String text, int shown) {}

    /**
     * 최근 {@value #LARGE_HOLDING_LOOKBACK_MAX_DAYS}일의 대량보유상황보고서 — 전 종목(레이더 통합 조회용). 끝까지 못 읽었으면 읽은 데까지다.
     */
    public List<LargeHoldingDto> detectLargeHoldings() {
        LocalDate today = LocalDate.now(clock);
        return fetchLargeHoldings(YMD.format(today.minusDays(LARGE_HOLDING_LOOKBACK_MAX_DAYS)), YMD.format(today)).rows();
    }

    /**
     * 기간 안에 접수된 대량보유상황보고서(전 종목)를 DART 공시 목록에서 읽는다 — 지분공시({@code pblntf_ty=D})의
     * 상세유형 {@code D001}(주식등의대량보유상황보고서)로 묻는다.
     *
     * <p>그렇게 물어도 DART 는 지분공시 전체(임원ㆍ주요주주 소유상황보고서·거래계획보고서 등)를 준다 — 2026-12-21 운영 첫 회차에
     * 대량보유 84건 + 그 밖 103건이 왔고 DART 공개 화면의 건수와 맞았다. <b>보고서 이름으로 거르는 것이 실제 필터다(빼지 말 것).</b>
     * 평일마다 그렇게 오므로 섞여 온 것은 경고가 아니다 — 건수만 돌려주고 16:35 회차의 요약 줄이 적는다(2026-12-22).
     *
     * <p>2026-03-16 부터는 기타공시({@code E} — 자기주식취득/처분 등)로 물어 결과가 늘 0건이었다(2026-12-19 수정).
     * 못 읽은 것은 '공시 없음'이 아니다 — 배치 기록에 실패로 남기고 {@code complete=false} 로 돌려준다.
     */
    LargeHoldingFetch fetchLargeHoldings(String fromYmd, String toYmd) {
        List<LargeHoldingDto> rows = new ArrayList<>();
        if (dartApiKey == null || dartApiKey.isEmpty()) {
            log.warn("[선점레이더] DART API 키 미설정 — 대량보유 공시 조회 불가");
            ScheduledJobRun.markFailed("대량보유 공시 — DART 키가 없다");
            return new LargeHoldingFetch(rows, false, 0);
        }

        boolean complete = false;
        int otherReports = 0;
        try {
            for (int pageNo = 1; pageNo <= LARGE_HOLDING_MAX_PAGES; pageNo++) {
                String url = String.format(
                        "https://opendart.fss.or.kr/api/list.json?crtfc_key=%s&bgn_de=%s&end_de=%s"
                                + "&pblntf_ty=D&pblntf_detail_ty=D001&page_no=%d&page_count=100",
                        dartApiKey, fromYmd, toYmd, pageNo);

                ResponseEntity<String> response = restTemplate.getForEntity(url, String.class);
                if (response.getBody() == null) {
                    ScheduledJobRun.markFailed("대량보유 공시 — DART 응답이 비었다");
                    break;
                }

                JsonNode root = objectMapper.readTree(response.getBody());
                String status = root.path("status").asText();
                if ("013".equals(status)) {   // 조회된 자료 없음 — 정상 응답
                    complete = true;
                    break;
                }
                if (!"000".equals(status)) {
                    log.warn("[선점레이더] 대량보유 공시 — DART 응답 {} ({})", status, root.path("message").asText(""));
                    ScheduledJobRun.markFailed("대량보유 공시 — DART 응답 " + status);
                    break;
                }

                for (JsonNode item : root.path("list")) {
                    String reportName = item.path("report_nm").asText("").trim();
                    // 이름으로 거른다 — 상세유형으로 물어도 다른 지분공시가 같이 온다(위 설명)
                    if (!reportName.replaceAll("\\s", "").contains("대량보유")) {
                        otherReports++;
                        continue;
                    }
                    rows.add(LargeHoldingDto.builder()
                            .corpName(item.path("corp_name").asText("").trim())
                            .corpCode(item.path("corp_code").asText("").trim())
                            .stockCode(item.path("stock_code").asText("").trim())
                            .reportName(reportName)
                            .reportNo(item.path("rcept_no").asText("").trim())
                            .reportDate(item.path("rcept_dt").asText("").trim())
                            .submitter(item.path("flr_nm").asText("").trim())
                            .build());
                }

                int totalPage = root.path("total_page").asInt(1);
                if (pageNo >= totalPage) {
                    complete = true;
                    break;
                }
                if (pageNo == LARGE_HOLDING_MAX_PAGES) {
                    log.warn("[선점레이더] 대량보유 공시 — 목록 {}쪽 중 {}쪽까지만 읽었다({}~{})",
                            totalPage, LARGE_HOLDING_MAX_PAGES, fromYmd, toYmd);
                    ScheduledJobRun.markFailed("대량보유 공시 — 목록 " + totalPage + "쪽 중 "
                            + LARGE_HOLDING_MAX_PAGES + "쪽까지만 읽었다");
                }
            }
        } catch (Exception e) {
            log.error("[선점레이더] DART 대량보유 조회 실패: {}", e.getMessage());
            ScheduledJobRun.markFailed("대량보유 공시", e);
            complete = false;
        }
        return new LargeHoldingFetch(rows, complete, otherReports);
    }

    /**
     * 16:35 대량보유(5%+) 공시 알림 — <b>보유·관심종목</b>에 <b>새로 접수된</b> 대량보유상황보고서만, 공시마다 한 번(2026-12-19).
     *
     * <ul>
     *   <li>대상 = 공시 감시와 같은 정의({@link DartDisclosureMonitorService#targetStocksByCode}), 종목코드로 맞춘다.</li>
     *   <li>기간 = 직전 거래일 ~ 오늘(어제 이 시각 뒤에 접수된 것까지) — {@link #windowStart}.</li>
     *   <li>한 번만 = 접수번호를 공시 감시와 같은 기억({@code dartSeen})에 남긴다.</li>
     *   <li>못 읽은 것(DART·잔고)은 '공시 없음'이 아니다 — 배치 기록에 실패로 남고, 그 회차는 '끝까지 봤다'고 기억하지 않아
     *       다음 회차가 같은 기간을 다시 본다.</li>
     * </ul>
     * 휴장일 게이트는 두지 않는다(종전 그대로) — DART 는 증시만 쉬는 날(연말 폐장일 등)에도 공시를 받는다.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 35 16 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledLargeHoldingAlert() {
        DartDisclosureMonitorService.Targets targets = disclosureMonitor.targetStocksByCode();
        LocalDate today = LocalDate.now(clock);
        String toYmd = YMD.format(today);
        if (targets.byCode().isEmpty()) {
            // 볼 종목이 없다 — DART 를 부르지 않는다. 대상을 다 읽고도 없었던 날만 '끝까지 본 회차'다
            if (targets.complete()) rememberRun(toYmd);
            log.info("[선점레이더] 대량보유 공시 — 보유·관심종목이 없어 조회하지 않음{}",
                    targets.complete() ? "" : "(대상을 다 읽지 못했다)");
            return;
        }

        String fromYmd = windowStart(today);
        LargeHoldingFetch fetch = fetchLargeHoldings(fromYmd, toYmd);

        List<LargeHoldingDto> fresh = new ArrayList<>();
        Set<String> inThisRun = new HashSet<>();
        for (LargeHoldingDto h : fetch.rows()) {
            if (!targets.byCode().containsKey(h.getStockCode())) continue;   // 종목코드로만 — 이름이 같아도 아니다
            String rceptNo = h.getReportNo();
            if (rceptNo.isEmpty() || !inThisRun.add(rceptNo)) continue;
            if (receivedBefore(h, fromYmd)) continue;                        // DART 가 기간 밖 행을 줘도 옛 공시는 보내지 않는다
            if (redisCacheService.get(DartDisclosureMonitorService.CACHE_SEEN, rceptNo, String.class) != null) continue;
            fresh.add(h);
        }

        int shown = 0;
        if (!fresh.isEmpty()) {
            LargeHoldingMessage message = largeHoldingMessage(fresh);
            // 닿지 않았으면 아무것도 기억하지 않는다 — shown 0 이라 아래 '끝까지 본 회차'도 아니어서 다음 회차가 같은 기간을 다시 본다(2026-12-29)
            shown = telegramService.deliverSignal(message.text()) ? message.shown() : 0;
            for (LargeHoldingDto h : fresh.subList(0, shown)) {
                redisCacheService.put(DartDisclosureMonitorService.CACHE_SEEN, h.getReportNo(), "1",
                        DartDisclosureMonitorService.SEEN_TTL);
            }
        }

        // 대상·목록을 끝까지 읽고 새 공시를 다 실은 회차만 기억한다 — 아니면 다음 회차가 같은 기간을 다시 본다
        boolean finished = targets.complete() && fetch.complete() && shown == fresh.size();
        if (finished) rememberRun(toYmd);
        log.info("[선점레이더] 대량보유 공시 {}~{} — 전 종목 {}건{}, 대상 {}종목의 새 공시 {}건 중 {}건 알림{}",
                fromYmd, toYmd, fetch.rows().size(),
                fetch.otherReports() > 0 ? "(그 밖의 지분공시 " + fetch.otherReports() + "건은 싣지 않음)" : "",
                targets.byCode().size(), fresh.size(), shown,
                finished ? "" : " (끝까지 못 봄 — 다음 회차가 같은 기간을 다시 본다)");
    }

    /**
     * 이번 회차가 볼 첫 접수일(yyyyMMdd) — 직전 거래일. 어제 이 시각(16:35) 뒤에 접수된 공시가 거기 있다.
     * 끝까지 본 마지막 회차가 그보다 앞이면(서버가 꺼졌던 날·DART 가 답하지 않은 날) 거기서부터 보되
     * {@value #LARGE_HOLDING_LOOKBACK_MAX_DAYS}일을 넘겨 거슬러 가지 않는다. 기억이 없으면(첫 회차) 직전 거래일부터만 —
     * 옛 공시를 몰아 보내지 않는다.
     */
    String windowStart(LocalDate today) {
        String from = YMD.format(marketCalendar.minusTradingDays(today, 1));
        String lastRun = redisCacheService.get(CACHE_LARGE_HOLDING_RUN, KEY_LAST_RUN, String.class);
        if (lastRun != null && lastRun.matches("\\d{8}") && lastRun.compareTo(from) < 0) from = lastRun;
        String oldest = YMD.format(today.minusDays(LARGE_HOLDING_LOOKBACK_MAX_DAYS));
        return from.compareTo(oldest) < 0 ? oldest : from;
    }

    private void rememberRun(String ymd) {
        redisCacheService.put(CACHE_LARGE_HOLDING_RUN, KEY_LAST_RUN, ymd, LAST_RUN_TTL);
    }

    /**
     * 접수일이 기간 시작보다 앞인가 — 순수 함수. 접수일 칸이 비면 접수번호 앞 8자리(접수일)로 읽는다.
     * 끝내 모르면 '아니다'(조용히 빼지 않는다 — 반복은 '보낸 공시' 기억이 막는다).
     */
    static boolean receivedBefore(LargeHoldingDto h, String fromYmd) {
        String received = h.getReportDate();
        if (received == null || !received.matches("\\d{8}")) {
            String rceptNo = h.getReportNo();
            received = rceptNo != null && rceptNo.length() >= 8 ? rceptNo.substring(0, 8) : "";
        }
        return received.matches("\\d{8}") && received.compareTo(fromYmd) < 0;
    }

    /**
     * 알림 글 — 순수 함수. 한 통({@value #LARGE_HOLDING_MESSAGE_MAX_CHARS}자) 안에 들어가는 만큼만 싣고 나머지는 '외 M건'.
     * 첫 건은 늘 싣는다(칸마다 길이를 잘라 한 건이 한 통을 넘지 않는다).
     */
    static LargeHoldingMessage largeHoldingMessage(List<LargeHoldingDto> fresh) {
        String head = "<b>📢 대량보유(5%+) 공시 감지</b>\n\n";
        String foot = "━━━━━━━━━━━━━━━━\n🤖 MyPlatform 선점 레이더";
        int room = LARGE_HOLDING_MESSAGE_MAX_CHARS - head.length() - foot.length() - 60;   // 60 = '외 M건' 줄 자리
        StringBuilder body = new StringBuilder();
        int shown = 0;
        for (LargeHoldingDto h : fresh) {
            String item = largeHoldingItem(h);
            if (shown > 0 && body.length() + item.length() > room) break;
            body.append(item);
            shown++;
        }
        int left = fresh.size() - shown;
        if (left > 0) body.append("… 외 ").append(left).append("건 — 다음 회차에 이어서 알립니다\n\n");
        return new LargeHoldingMessage(head + body + foot, shown);
    }

    private static String largeHoldingItem(LargeHoldingDto h) {
        StringBuilder sb = new StringBuilder();
        sb.append("• <b>").append(htmlCell(h.getCorpName(), 40)).append("</b> (").append(htmlCell(h.getStockCode(), 12)).append(")\n");
        sb.append("  ").append(htmlCell(h.getReportName(), 80)).append('\n');
        sb.append("  ");
        String submitter = htmlCell(h.getSubmitter(), 60);
        if (!submitter.isEmpty()) sb.append("제출인: ").append(submitter).append(" · ");
        sb.append("접수: ").append(htmlCell(h.getReportDate(), 10)).append('\n');
        // 원문 링크(2026-12-21) — 주소를 그대로 적는다(공시 감시 알림과 같은 모양): HTML 이 거절돼 평문으로 다시 보낼 때도 남는다.
        // 주소는 종목 상세 공시 목록과 같은 규칙으로 만든다 — 접수번호가 숫자가 아니면(또는 터무니없이 길면 — 한 건이 한 통을 넘지 않게)
        // 링크 없이 보낸다.
        String link = RecentDisclosureService.viewerUrl(h.getReportNo());
        if (link != null && link.length() <= LARGE_HOLDING_LINK_MAX_CHARS) sb.append("  🔗 ").append(link).append('\n');
        return sb.append('\n').toString();
    }

    /** 길면 자르고(바꾸기 전에 — '&amp;' 같은 표기의 중간을 자르지 않게) 텔레그램 HTML 에 넣을 수 있게 바꾼다. */
    private static String htmlCell(String value, int max) {
        String text = value == null ? "" : value.trim();
        if (text.length() > max) {
            int cut = max - 1;
            if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
            text = text.substring(0, cut) + "…";
        }
        return TelegramNotificationService.escapeHtml(text);
    }

    // ==================== ④ 어닝 서프라이즈 예측 ====================

    /**
     * 최근 2개 분기 연속 영업이익 개선 + 실적 발표 예정 종목
     */
    public List<EarningsPredictionDto> detectEarningsPredictions() {
        List<EarningSurpriseDto> surprises = earningSurpriseService.detectEarningSurprises();

        List<EarningsPredictionDto> predictions = new ArrayList<>();
        for (EarningSurpriseDto s : surprises) {
            if (s.getSurpriseType() == null) continue;
            String typeStr = s.getSurpriseType().toString();
            if (!"POSITIVE".equals(typeStr) && !"TURNAROUND".equals(typeStr)) continue;
            if (s.getOperatingProfitChangeRate() == null ||
                    s.getOperatingProfitChangeRate().compareTo(BigDecimal.ZERO) <= 0) continue;

            predictions.add(EarningsPredictionDto.builder()
                    .stockCode(s.getStockCode())
                    .stockName(s.getStockName())
                    .surpriseType(typeStr)
                    .operatingProfitChangeRate(s.getOperatingProfitChangeRate())
                    .netIncomeChangeRate(s.getNetIncomeChangeRate())
                    .latestReportDate(s.getLatestReportDate() != null ? s.getLatestReportDate().toString() : null)
                    .summary(s.getSummary())
                    .build());
        }
        predictions.sort(Comparator.comparing(EarningsPredictionDto::getOperatingProfitChangeRate).reversed());
        return predictions.size() > 20 ? predictions.subList(0, 20) : predictions;
    }

    // ==================== 통합 레이더 ====================

    /**
     * 4대 지표 통합 조회
     */
    public RadarResponse getFullRadar() {
        return RadarResponse.builder()
                .policyNews(detectPolicyNews())
                .nearHighStocks(detectNearHighStocks())
                .largeHoldings(detectLargeHoldings())
                .earningsPredictions(detectEarningsPredictions())
                .updatedAt(DateTimeUtil.kstNow())
                .build();
    }

    // ==================== DTO ====================

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class RadarResponse {
        private List<PolicyNewsDto> policyNews;
        private List<NearHighDto> nearHighStocks;
        private List<LargeHoldingDto> largeHoldings;
        private List<EarningsPredictionDto> earningsPredictions;
        private LocalDateTime updatedAt;
    }

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class PolicyNewsDto {
        private String title;
        private String summary;
        private String sentiment;
        private String sourceUrl;
        private LocalDateTime publishedAt;
        private List<String> matchedSectors;
        private List<String> matchedKeywords;
    }

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class NearHighDto {
        private String stockCode;
        private String stockName;
        private BigDecimal currentPrice;
        private BigDecimal highPrice;   // 당일 고가
        private BigDecimal gapPercent;  // 고가 대비 %
        private BigDecimal changeRate;
    }

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class LargeHoldingDto {
        private String corpName;
        private String corpCode;
        private String stockCode;
        private String reportName;
        private String reportNo;
        private String reportDate;
        private String submitter;
    }

    @Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
    public static class EarningsPredictionDto {
        private String stockCode;
        private String stockName;
        private String surpriseType;
        private BigDecimal operatingProfitChangeRate;
        private BigDecimal netIncomeChangeRate;
        private String latestReportDate;
        private String summary;
    }
}
