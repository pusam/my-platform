package com.myplatform.backend.preliminaryresult;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.dartfinancial.DartCompany;
import com.myplatform.backend.dartfinancial.DartCompanyRepository;
import com.myplatform.backend.dartfinancial.DartControllingFinancial;
import com.myplatform.backend.dartfinancial.DartControllingFinancialRepository;
import com.myplatform.backend.dartfinancial.DartQuarterly;
import com.myplatform.backend.dartfinancial.DartQuarterly.AnnualResult;
import com.myplatform.backend.dartfinancial.DartQuarterly.FourthQuarter;
import com.myplatform.backend.entity.EarningsDisclosure;
import com.myplatform.backend.preliminaryresult.PreliminaryResultDocument.Annual;
import com.myplatform.backend.preliminaryresult.PreliminaryResultDocument.Parsed;
import com.myplatform.backend.repository.EarningsDisclosureRepository;
import com.myplatform.backend.repository.StockQuarterlyFinancialRepository;
import com.myplatform.backend.service.QuarterlyFinancials;
import com.myplatform.backend.service.QuarterlyFinancials.Figures;
import com.myplatform.backend.util.SecretRedaction;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 정기보고서보다 먼저 나온 거래소 실적 공시에서 분기 실적을 읽어 둔다(V84, 2026-12-29) — <b>표시 전용</b>, §ia.9.
 *
 * <p>카드의 분기 이익은 정기보고서에서 온다. 4분기는 사업보고서 기한이 3월 말이라 1~3월 내내 카드가 7~9월 실적을 말하는데, 회사들은 그
 * 전에 두 가지로 먼저 알린다. 공시 목록은 이미 하루 두 번 받으므로({@code EarningsDisclosureScheduler}) 그 뒤에 새로 접수된 것의 원문만 읽는다.
 *
 * <ul>
 *   <li>'영업(잠정)실적(공정공시)' — 석 달 값을 바로 적는다. 1월 초부터, 큰 회사 위주(2026년 1~3월 약 540곳).</li>
 *   <li>'매출액또는손익구조 30% 이상 변동' — 한 해 값이라 3분기 누적을 빼 4분기를 만든다({@link DartQuarterly#fourthQuarterOf}). 2월 중순에
 *       몰리고 작은 회사 대부분이 이것만 낸다(같은 석 달 약 2,190곳).</li>
 *   <li>'결산실적공시예고' — 숫자가 아니라 <b>언제 내겠다</b>는 날짜(V85). 한 분기에 약 170곳, 며칠~몇 주 앞서 낸다.</li>
 *   <li>1년 전 같은 철의 위 두 공시 — <b>언제 나왔나</b>만 본다({@link PreliminaryResult#PAST}). 삼성전자·SK하이닉스·현대차처럼 예고를 내지 않는
 *       회사의 다음 실적이 언제쯤인지 말하려는 것이다. 한 해 실적은 어느 해 것인지 접수일로 알아 원문을 받지 않는다.</li>
 *   <li>원문은 DART 공식 API({@code document.xml})로만 받는다 — 공시 뷰어 화면은 robots.txt 가 막는다.</li>
 *   <li>한 건을 한 번만 읽는다. 못 받은 것은 적지 않고 다음 회차가 다시 묻는다. 회차당 {@link #MAX_PER_RUN}건 — 밀린 것은 다음 회차가 잇는다.</li>
 *   <li>공시가 적은 지난 값(직전 분기·작년 같은 분기, 한 해 실적은 작년 매출)이 <b>우리가 가진 보고서 값과 맞을 때만</b> 쓴다({@link #agrees}) — 단위·연결 여부·칸을
 *       제대로 읽었다는 증거다. 맞는 것이 없으면 값은 남기되 화면에 보이지 않는다.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PreliminaryResultService {

    private static final String DOCUMENT_URL = "https://opendart.fss.or.kr/api/document.xml";
    /** 한 분기치 — 처음 도는 날 지난 분기 공시까지 읽어 보고서 값과 견줄 수 있다. */
    static final int LOOKBACK_DAYS = 100;
    /** 1년 전 공시는 이만큼 앞서부터 본다 — 올해는 며칠 이르거나 늦게 낼 수 있다. 뒤로는 {@link #LOOKBACK_DAYS}(한 분기치). */
    static final int YEAR_AGO_LEAD_DAYS = 14;
    static final int MAX_PER_RUN = 400;
    /** 갓 접수된 공시는 원본 파일이 늦게 올라올 수 있다 — 이만큼 지난 뒤의 '파일 없음'만 믿는다. */
    static final int NO_FILE_GRACE_DAYS = 3;
    /** 연달아 이만큼 못 받으면 그 회차를 그만둔다. */
    static final int FAILURE_TRIP = 10;
    /** 읽지 못한 서식을 회차당 몇 건까지 로그로 남기나 — 원문을 보고 고치기 위한 것(공개된 공시다). */
    private static final int UNREADABLE_SAMPLES = 3;
    /** 이익이 알려진 공시 — '언제'만 볼 땐 우리가 그 숫자를 쓸 수 있었는지 따지지 않는다. */
    private static final Set<String> RESULT_DAY = Set.of(PreliminaryResult.PAST, PreliminaryResult.OK, PreliminaryResult.MISMATCH, PreliminaryResult.OTHER_BASIS);
    private static final Pattern STATUS = Pattern.compile("<status>\\s*(\\d{3})\\s*</status>");

    private final PreliminaryResultRepository repository;
    private final EarningsDisclosureRepository disclosures;
    private final DartCompanyRepository companies;
    private final DartControllingFinancialRepository reports;
    private final StockQuarterlyFinancialRepository quarters;
    private final RestTemplate restTemplate;
    private final Clock clock;

    @Value("${dart.api.key:}")
    private String dartApiKey;

    /** 호출 사이 간격 — 테스트는 0. */
    long callIntervalMillis = 100;

    private final AtomicBoolean reading = new AtomicBoolean(false);

    /**
     * 아직 읽지 않은 잠정실적 공시의 원문을 읽는다 — 공시 목록을 받은 뒤와 부팅 뒤에 부른다.
     *
     * @return 회차당 상한에 걸려 더 읽을 것이 남았으면 true — DART 가 그만하라고 했거나 이미 읽는 중이면 false
     */
    public boolean readNew() {
        if (dartApiKey == null || dartApiKey.isBlank()) return false;   // 목록 수집이 이미 '키가 없다'고 알린다
        if (!reading.compareAndSet(false, true)) return false;   // 부팅 뒤 읽기와 정기 회차가 겹쳤다 — 같은 원문을 두 번 받지 않는다
        try {
            return readPending();
        } finally {
            reading.set(false);
        }
    }

    private boolean readPending() {
        LocalDate since = LocalDate.now(clock).minusDays(LOOKBACK_DAYS);
        LocalDate yearAgo = LocalDate.now(clock).minusYears(1);
        LocalDate yearAgoFrom = yearAgo.minusDays(YEAR_AGO_LEAD_DAYS);
        Set<String> done = repository.findRceptNosSince(yearAgoFrom);
        // 새 공시가 먼저다 — 1년 전 것은 남는 몫으로
        List<EarningsDisclosure> pending = Stream.concat(
                        disclosures.findPreliminaryResultsSince(since.format(DateTimeFormatter.BASIC_ISO_DATE)).stream(),
                        disclosures.findFirstResultsBetween(yearAgoFrom.format(DateTimeFormatter.BASIC_ISO_DATE),
                                yearAgo.plusDays(LOOKBACK_DAYS).format(DateTimeFormatter.BASIC_ISO_DATE)).stream())
                .filter(d -> !done.contains(d.getRceptNo())).toList();
        if (pending.isEmpty()) return false;

        List<DartCompany> known = companies.findAll();
        Map<String, String> stockByCorp = known.stream().collect(Collectors.toMap(DartCompany::getCorpCode, DartCompany::getStockCode, (a, b) -> a));
        Map<String, DartCompany> byStock = known.stream().collect(Collectors.toMap(DartCompany::getStockCode, c -> c, (a, b) -> a));
        Map<String, Integer> tally = new TreeMap<>();
        int asked = 0, unknownStock = 0, notYet = 0, failed = 0, failedInARow = 0, dated = 0;
        String stopped = null;
        for (EarningsDisclosure d : pending) {
            // 공시에 적힌 종목코드는 뒷전 — 2026-11-05 까지 손으로 적은 표에서 온 값이라 25건이 다른 회사 것이었다(LG전자 → SK)
            String written = d.getStockCode() == null || d.getStockCode().isBlank() ? null : d.getStockCode();
            String code = stockByCorp.getOrDefault(d.getCorpCode(), written);
            if (code == null) {
                unknownStock++;
                continue;
            }
            if (isPast(d) && isAnnual(d)) {
                savePastAnnual(d, code, byStock.get(code));
                dated++;
                continue;
            }
            if (asked >= MAX_PER_RUN) continue;   // 원문이 필요 없는 1년 전 한 해 실적은 뒤에 더 있을 수 있다
            asked++;
            try {
                Fetched f = fetch(d.getRceptNo());
                if (f.stop() != null) {
                    stopped = f.stop();
                    break;
                }
                if (f.received()) {
                    if (f.html() == null && isFresh(d)) notYet++;   // 적지 않는다 — 다음 회차에 다시
                    else save(f.html(), d, code, byStock.get(code), tally);
                    failedInARow = 0;
                    continue;
                }
            } catch (RuntimeException e) {
                log.warn("[잠정실적] {} {} 를 읽다가 실패해 건너뛴다: {}", d.getRceptNo(), code, e.toString());
            }
            failed++;
            if (++failedInARow >= FAILURE_TRIP) {
                stopped = "연속 " + FAILURE_TRIP + "건을 받지 못했다";
                break;
            }
        }
        int left = pending.size() - unknownStock - dated - asked;
        log.info("[잠정실적] 새 공시 {}건 가운데 {}건을 읽었다 — {} · 못 받음 {} · 파일이 아직 없음 {}(둘 다 다음 회차에 다시) · 종목을 모름 {}{}{}", pending.size(),
                asked, tally, failed, notYet, unknownStock, dated > 0 ? " · 1년 전 한 해 실적은 나온 날만 " + dated : "",
                left > 0 ? " · 남은 " + left + "건은 다음 회차" : "");
        if (stopped != null) {
            log.warn("[잠정실적] 원문 받기를 그만뒀다 — {}. 읽지 못한 공시는 다음 회차가 다시 묻는다", stopped);
            ScheduledJobRun.markFailed("잠정실적 원문 — " + stopped);
        }
        return left > 0 && stopped == null;
    }

    /**
     * 방금 접수된 공시 하나를 읽는다 — 보유·관심 종목의 실적 알림(5분 공시 감시)이 숫자를 같이 적게. 읽은 것은 남겨 카드도 바로 쓰고, 다음 회차는
     * 건너뛴다. 이 두 공시가 아니거나, 원본 파일이 아직 없거나, 쓸 수 없는 값({@link PreliminaryResult#OK} 밖)이면 null.
     */
    public PreliminaryResult readOne(EarningsDisclosure d) {
        boolean ours = isAnnual(d) || d.getReportNm().contains("영업(잠정)실적");
        if (dartApiKey == null || dartApiKey.isBlank() || !ours || d.getReportNm().contains("자회사")) return null;
        PreliminaryResult row = repository.findById(d.getRceptNo()).orElse(null);
        if (row == null) {
            Fetched f = fetch(d.getRceptNo());
            if (f.html() == null) return null;   // 파일이 늦게 올라오면 다음 회차가 읽는다
            row = save(f.html(), d, d.getStockCode(), companies.findById(d.getStockCode()).orElse(null));
        }
        return PreliminaryResult.OK.equals(row.getStatus()) ? row : null;
    }

    private PreliminaryResult save(String html, EarningsDisclosure d, String code, DartCompany company) {
        PreliminaryResult row = isNotice(d) ? readNotice(d, code, html)
                : html == null ? row(d, code, PreliminaryResult.NO_FILE).build()
                : isPast(d) ? readPast(d, code, html)
                : isAnnual(d) ? readAnnual(d, code, company, html) : read(d, code, html);
        repository.save(row);
        return row;
    }

    private void save(String html, EarningsDisclosure d, String code, DartCompany company, Map<String, Integer> tally) {
        PreliminaryResult row = save(html, d, code, company);
        boolean noDate = PreliminaryResult.NOTICE.equals(row.getStatus()) && row.getExpectedOn() == null;
        int same = tally.merge(noDate ? "NOTICE(날짜 없음)" : row.getStatus(), 1, Integer::sum);
        if (html != null && (noDate || PreliminaryResult.UNREADABLE.equals(row.getStatus())) && same <= UNREADABLE_SAMPLES) {
            String head = html.replaceAll("\\s+", " ");
            log.info("[잠정실적] 서식을 읽지 못했다 {} {}: {}", d.getRceptNo(), code, head.substring(0, Math.min(400, head.length())));
        }
    }

    /** 분기 잠정실적 — 읽은 표가 무엇인지 정한다. 쓰지 않을 때도 읽은 값은 남긴다(왜 빠졌는지 나중에 볼 수 있게). */
    private PreliminaryResult read(EarningsDisclosure d, String code, String html) {
        Parsed p = PreliminaryResultDocument.parse(html);
        if (p == null) return row(d, code, PreliminaryResult.UNREADABLE).build();
        boolean consolidated = d.getReportNm().contains("연결재무제표기준");
        PreliminaryResult.PreliminaryResultBuilder row = row(d, code, null).consolidated(consolidated).periodEnd(p.periodEnd())
                .revenue(p.revenue().current()).revenueYearAgo(p.revenue().yearAgo())
                .operatingProfit(p.operatingProfit().current()).operatingProfitYearAgo(p.operatingProfit().yearAgo())
                .netIncome(p.netIncome().current()).netIncomeYearAgo(p.netIncome().yearAgo());
        if (!p.isQuarter()) return row.status(PreliminaryResult.NOT_QUARTER).build();
        if (!p.hasProfit()) return row.status(PreliminaryResult.NO_PROFIT).build();
        String filedAs = latestFsDiv(reports.findByStockCodeAndStatus(code, DartControllingFinancial.STATUS_OK));
        if (filedAs != null && consolidated != "CFS".equals(filedAs)) return row.status(PreliminaryResult.OTHER_BASIS).build();
        YearMonth end = YearMonth.from(p.periodEnd());
        List<Figures> stored = QuarterlyFinancials.usableFromStored(
                quarters.findByStockCodeInAndPeriodEndGreaterThanEqual(List.of(code), end.minusMonths(15).atEndOfMonth()));
        boolean agrees = agrees(p, at(stored, end.minusMonths(3)), at(stored, end.minusYears(1)));
        return row.status(agrees ? PreliminaryResult.OK : PreliminaryResult.MISMATCH).build();
    }

    /** 한 해 실적 — 3분기 누적을 빼 4분기로 만든다. 회계연도를 모르는 회사(리츠·결산월을 바꾼 회사)는 만들지 않는다. */
    private PreliminaryResult readAnnual(EarningsDisclosure d, String code, DartCompany company, String html) {
        Annual a = PreliminaryResultDocument.parseAnnual(html);
        if (a == null) return row(d, code, PreliminaryResult.UNREADABLE).build();
        PreliminaryResult.PreliminaryResultBuilder row = row(d, code, null).consolidated(a.consolidated());
        if (!a.hasProfit()) return row.status(PreliminaryResult.NO_PROFIT).build();
        List<DartControllingFinancial> filed = reports.findByStockCodeAndStatus(code, DartControllingFinancial.STATUS_OK);
        Integer fiscalMonth = DartCompany.annualCycleMonth(company, d.getCorpName(), filed);
        if (fiscalMonth == null) return row.status(PreliminaryResult.NOT_QUARTER).build();
        FourthQuarter q = a.consolidated() == null ? null : DartQuarterly.fourthQuarterOf(filed, fiscalMonth, receivedOn(d),
                new AnnualResult(a.consolidated() ? "CFS" : "OFS", a.revenue().current(), a.operatingProfit().current(), a.netIncome().current(),
                        a.revenue().yearAgo(), a.operatingProfit().yearAgo(), a.netIncome().yearAgo()));
        if (q == null || (q.operatingProfit() == null && q.netIncome() == null)) {
            return row.status(PreliminaryResult.MISMATCH).periodEnd(DartQuarterly.fiscalYearEndBefore(receivedOn(d), fiscalMonth)).build();
        }
        return row.status(PreliminaryResult.OK).periodEnd(q.periodEnd()).revenue(q.revenue())
                .operatingProfit(q.operatingProfit()).operatingProfitYearAgo(q.yearAgo() == null ? null : q.yearAgo().operatingProfit())
                .netIncome(q.netIncome()).netIncomeYearAgo(q.yearAgo() == null ? null : q.yearAgo().netIncome()).build();
    }

    /**
     * 공시가 적은 직전 분기·작년 같은 분기의 매출·영업이익·순이익 가운데 하나라도 우리가 가진 보고서 값과 같은가. 사업을 떼어 내 지난 매출을 다시 적은
     * 회사도 순이익은 그대로라 통과하고, 단위를 잘못 적었거나 다른 범위(별도)의 실적이면 아무것도 맞지 않는다.
     */
    static boolean agrees(Parsed p, Figures previous, Figures yearAgo) {
        return previous != null && (DartQuarterly.sameFigure(p.revenue().previous(), previous.revenue())
                        || DartQuarterly.sameFigure(p.operatingProfit().previous(), previous.operatingProfit())
                        || DartQuarterly.sameFigure(p.netIncome().previous(), previous.netIncome()))
                || yearAgo != null && (DartQuarterly.sameFigure(p.revenue().yearAgo(), yearAgo.revenue())
                        || DartQuarterly.sameFigure(p.operatingProfit().yearAgo(), yearAgo.operatingProfit())
                        || DartQuarterly.sameFigure(p.netIncome().yearAgo(), yearAgo.netIncome()));
    }

    private static Figures at(List<Figures> stored, YearMonth end) {
        return stored.stream().filter(f -> f.periodEnd() != null && YearMonth.from(f.periodEnd()).equals(end)).findFirst().orElse(null);
    }

    /** 가장 나중에 낸 정기보고서가 연결(CFS)인가 별도(OFS)인가 — 모르면 null. */
    private static String latestFsDiv(Collection<DartControllingFinancial> filed) {
        return filed.stream().filter(r -> r.getFiledOn() != null).max(Comparator.comparing(DartControllingFinancial::getFiledOn))
                .map(DartControllingFinancial::getFsDiv).orElse(null);
    }

    /**
     * 실적이 아니라 '언제 내겠다'는 예고 — 접수일보다 앞서거나 한 분기보다 먼 날짜는 잘못 읽은 것이다. 날짜를 모를 때도(미정으로 고쳤다·원본이 없다)
     * 예고로 남긴다: 앞서 낸 날짜를 거둔 것일 수 있어, 버리면 옛 날짜가 계속 '발표 예정'으로 뜬다.
     */
    private PreliminaryResult readNotice(EarningsDisclosure d, String code, String html) {
        PreliminaryResultDocument.Notice n = html == null ? null : PreliminaryResultDocument.parseNotice(html);
        LocalDate received = receivedOn(d);
        PreliminaryResult.PreliminaryResultBuilder row = row(d, code, PreliminaryResult.NOTICE);
        if (n == null || n.expectedOn().isBefore(received) || n.expectedOn().isAfter(received.plusDays(LOOKBACK_DAYS))) return row.build();
        return row.periodEnd(n.periodEnd()).expectedOn(n.expectedOn()).build();
    }

    /** 1년 전 분기 잠정실적 — 어느 분기 것인지만(달마다 매출을 내는 회사의 공시를 가려낸다). */
    private PreliminaryResult readPast(EarningsDisclosure d, String code, String html) {
        Parsed p = PreliminaryResultDocument.parse(html);
        if (p == null) return row(d, code, PreliminaryResult.UNREADABLE).build();
        return row(d, code, !p.isQuarter() ? PreliminaryResult.NOT_QUARTER : p.hasProfit() ? PreliminaryResult.PAST : PreliminaryResult.NO_PROFIT)
                .periodEnd(p.periodEnd()).build();
    }

    /** 1년 전 한 해 실적 — 접수일 바로 앞에 끝난 회계연도의 것이다. 결산월을 모르면 어느 분기인지 모른다. */
    private void savePastAnnual(EarningsDisclosure d, String code, DartCompany company) {
        Integer fiscalMonth = company == null || company.getFiscalMonth() == null ? null : Integer.valueOf(company.getFiscalMonth());
        repository.save(row(d, code, fiscalMonth == null ? PreliminaryResult.NOT_QUARTER : PreliminaryResult.PAST)
                .periodEnd(fiscalMonth == null ? null : DartQuarterly.fiscalYearEndBefore(receivedOn(d), fiscalMonth)).build());
    }

    private boolean isPast(EarningsDisclosure d) {
        return receivedOn(d).isBefore(LocalDate.now(clock).minusDays(LOOKBACK_DAYS));
    }

    private static boolean isAnnual(EarningsDisclosure d) {
        return d.getReportNm().contains("손익구조");
    }

    private static boolean isNotice(EarningsDisclosure d) {
        return d.getReportNm().contains("실적공시예고");
    }

    private boolean isFresh(EarningsDisclosure d) {
        return receivedOn(d).plusDays(NO_FILE_GRACE_DAYS).isAfter(LocalDate.now(clock));
    }

    private static LocalDate receivedOn(EarningsDisclosure d) {
        return LocalDate.parse(d.getRceptDt(), DateTimeFormatter.BASIC_ISO_DATE);
    }

    private PreliminaryResult.PreliminaryResultBuilder row(EarningsDisclosure d, String code, String status) {
        return PreliminaryResult.builder().rceptNo(d.getRceptNo()).stockCode(code).announcedOn(receivedOn(d)).status(status)
                .collectedAt(LocalDateTime.now(clock));
    }

    /**
     * @param received 답을 받았는가 — false 면 네트워크 실패나 이 공시의 오류(다음 회차에 다시)
     * @param html     원문 — 받았는데 null 이면 DART 가 파일이 없다고 했다
     * @param stop     이 회차를 그만둘 이유(한도 초과·키 오류·점검) — 없으면 null
     */
    private record Fetched(boolean received, String html, String stop) {}

    private Fetched fetch(String rceptNo) {
        try {
            if (callIntervalMillis > 0) Thread.sleep(callIntervalMillis);
            URI uri = UriComponentsBuilder.fromUriString(DOCUMENT_URL).queryParam("crtfc_key", dartApiKey)
                    .queryParam("rcept_no", rceptNo).build().toUri();
            byte[] body = SecretRedaction.redactingErrors(() -> restTemplate.getForObject(uri, byte[].class));   // 키가 URL 에 있다
            String html = PreliminaryResultDocument.unzip(body);
            if (html != null) return new Fetched(true, html, null);
            Matcher status = STATUS.matcher(body == null ? "" : new String(body, StandardCharsets.UTF_8));
            if (!status.find()) return new Fetched(false, null, null);
            return switch (status.group(1)) {
                case "013", "014" -> new Fetched(true, null, null);
                case "100", "900" -> new Fetched(false, null, null);   // 이 공시 하나의 오류일 수 있다 — 뒤의 공시를 읽는다(연달아면 멈춘다)
                default -> new Fetched(true, null, "DART 응답 " + status.group(1));
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Fetched(false, null, "중단됨");
        } catch (IOException | RuntimeException e) {
            log.debug("[잠정실적] {} 원문을 받지 못했다: {}", rceptNo, e.getMessage());
            return new Fetched(false, null, null);
        }
    }

    /** 종목별 다음 실적의 예고 — 오늘까지 지나지 않은 것만. 날짜를 고쳐 냈으면 나중 것만 본다(당겨져 지났거나 날짜를 거뒀으면 옛 날짜로 돌아가지 않는다). */
    public Map<String, PreliminaryResult> upcomingOf(Collection<String> codes) {
        LocalDate today = LocalDate.now(clock);
        Map<String, PreliminaryResult> out = new HashMap<>();
        for (PreliminaryResult p : repository.findByStockCodeInAndStatusAndAnnouncedOnGreaterThanEqual(codes, PreliminaryResult.NOTICE,
                today.minusDays(LOOKBACK_DAYS))) {
            out.merge(p.getStockCode(), p, (a, b) -> a.getRceptNo().compareTo(b.getRceptNo()) >= 0 ? a : b);
        }
        out.values().removeIf(p -> p.getExpectedOn() == null || p.getExpectedOn().isBefore(today));
        return out;
    }

    /** 종목별로 {@code from}~{@code to} 에 끝난 각 분기의 실적이 처음 나온 날 — 다음 실적이 언제쯤인지 1년 전으로 말할 때 쓴다. */
    public Map<String, Map<YearMonth, LocalDate>> firstAnnouncedOf(Collection<String> codes, LocalDate from, LocalDate to) {
        Map<String, Map<YearMonth, LocalDate>> out = new HashMap<>();
        for (PreliminaryResult p : repository.findByStockCodeInAndStatusInAndPeriodEndBetween(codes, RESULT_DAY, from, to)) {
            out.computeIfAbsent(p.getStockCode(), c -> new HashMap<>())
                    .merge(YearMonth.from(p.getPeriodEnd()), p.getAnnouncedOn(), (a, b) -> a.isBefore(b) ? a : b);
        }
        return out;
    }

    /** 종목별로 가장 최근 분기의 잠정실적 — 같은 분기를 다시 냈으면(정정·순이익 추가) 나중 것. */
    public Map<String, PreliminaryResult> latestOf(Collection<String> codes, LocalDate since) {
        Map<String, PreliminaryResult> out = new HashMap<>();
        Comparator<PreliminaryResult> newest = Comparator.comparing(PreliminaryResult::getPeriodEnd).thenComparing(PreliminaryResult::getRceptNo);
        for (PreliminaryResult p : repository.findByStockCodeInAndStatusAndPeriodEndGreaterThanEqual(codes, PreliminaryResult.OK, since)) {
            out.merge(p.getStockCode(), p, (a, b) -> newest.compare(a, b) >= 0 ? a : b);
        }
        return out;
    }
}
