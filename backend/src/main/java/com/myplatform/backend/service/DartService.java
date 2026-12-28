package com.myplatform.backend.service;

import com.myplatform.backend.aspect.ScheduledJobRun;
import com.myplatform.backend.util.SecretRedaction;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.dto.RiskAnalysisDto.DartDisclosure;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * DART(전자공시시스템) API 연동 서비스
 *
 * [기능]
 * - 특정 기업의 최근 공시 조회
 * - 위험 키워드 필터링
 * - DANGER 신호 반환
 *
 * [위험 키워드]
 * 유상증자, 무상감자, 배임, 횡령, 거래정지, 불성실공시, 최대주주변경
 */
@Service
@Slf4j
public class DartService {

    @Value("${dart.api.key:}")
    private String dartApiKey;

    private static final String DART_BASE_URL = "https://opendart.fss.or.kr/api";

    // 위험 키워드 목록
    // 2026-07-28 보강: 관리종목·상장적격성(실질심사)·감사의견 비적정 계열(의견거절/의견한정/부적정)이
    // 빠져 있어 해당 공시가 무페널티 통과하던 구멍을 막음. "의견거절"은 기존 "감사의견거절"의 상위집합.
    private static final List<String> DANGER_KEYWORDS = Arrays.asList(
            "유상증자", "유무상증자", "무상감자", "감자결정", "배임", "횡령", "거래정지",
            "불성실공시", "최대주주변경", "상장폐지", "의견거절",
            "의견한정", "부적정", "관리종목", "상장적격성",
            "자본잠식", "부도", "파산", "회생절차", "워크아웃"
    );

    private final RestTemplate restTemplate;
    private final RestTemplate corpCodeRestTemplate;  // zip 다운로드용 — 더 긴 timeout
    private final ObjectMapper objectMapper;

    // ========== corpCode 캐시 ==========
    // DART 의 모든 기업 매핑 (corpCode.xml). 시작 시 다운로드 + 매일 06:00 갱신.
    // 기존엔 19개 종목만 하드코딩 매핑이라 매핑 실패 폭발 → 캐시로 정상화.
    // 읽는 쪽은 항상 완성된 스냅샷 하나만 본다 — 교체는 applyCorpCodeCaches 의 참조 갈아끼우기.
    private volatile Map<String, String> corpCodeByStockCode = Map.of();
    private volatile Map<String, String> corpCodeByName = Map.of();
    private volatile LocalDate corpCodeLoadedDate = null;

    public DartService() {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        this.restTemplate = new RestTemplate(factory);

        org.springframework.http.client.SimpleClientHttpRequestFactory corpFactory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        corpFactory.setConnectTimeout(10000);
        corpFactory.setReadTimeout(60000);  // zip 다운로드 — 큰 파일이라 1분
        this.corpCodeRestTemplate = new RestTemplate(corpFactory);

        this.objectMapper = new ObjectMapper();
    }

    // ========== corpCode 캐시 로드/갱신 ==========

    /**
     * 컨테이너 시작 시 corpCode 캐시 로드 — 다른 초기화와 경합 방지 위해 20초 지연.
     * 비동기 — 시작 차단 없음.
     */
    @EventListener(ApplicationReadyEvent.class)
    @Async
    public void loadCorpCodesOnStartup() {
        try {
            Thread.sleep(20000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        loadCorpCodes();
    }

    /**
     * 월~토 06:00 — 신규 상장/상호 변경 반영.
     *
     * 부하 분산(2026-08-24): 이전엔 06:00 정각에 이 잡 + KRX 마스터 갱신 + 정리 잡 2개가
     * 한꺼번에 발화했다. batchScheduler 풀이 16이라 큐잉으로 자연 직렬화되는 일 없이 전부
     * 병렬로 떠서, corpCode DOM 파싱(10만 노드 CPU/GC 스파이크)과 KRX 전 종목 upsert 의
     * 피크가 그대로 합산됐다(호스트 팬 소음으로 발현). 가장 무거운 이 잡이 06:00 을 지키고
     * 나머지를 06:20/06:40/06:50 으로 밀어 겹침을 없앤다. 시각 자체에 도메인 근거는 없고
     * 간격 확보가 목적이다(CLAUDE.md 5. 인프라 - "cron 시각들은 튜닝된 값").
     *
     * 일요일 제외: 주말엔 신규 상장/상호 변경 공시가 없어 일요일 실행분은 토요일분과 동일하다.
     * 월요일 최신성은 월요일 06:00 자체 실행분과 부팅 시 loadCorpCodesOnStartup 이 담당.
     */
    @Scheduled(scheduler = "batchScheduler", cron = "0 0 6 * * MON-SAT", zone = "Asia/Seoul")
    public void refreshCorpCodesScheduled() {
        loadCorpCodes();
    }

    /**
     * DART corpCode.xml 다운로드 → ZIP 압축 해제 → 파싱.
     * stock_code 가 있는 상장 종목만 인덱싱 (비상장 수만 개는 노이즈).
     */
    public synchronized void loadCorpCodes() {
        if (dartApiKey == null || dartApiKey.isEmpty()) {
            log.warn("[DART] API Key 없음 — corpCode 캐시 로드 스킵");
            ScheduledJobRun.markFailed("DART 회사코드 — DART 키가 없다");
            return;
        }
        long startMs = System.currentTimeMillis();
        try {
            String url = DART_BASE_URL + "/corpCode.xml?crtfc_key=" + dartApiKey;
            // URL 에 crtfc_key 가 있다 — I/O 오류 메시지에 실리지 않게(SecretRedaction, 2026-10-06)
            byte[] zipBytes = SecretRedaction.redactingErrors(() -> corpCodeRestTemplate.getForObject(url, byte[].class));
            if (zipBytes == null || zipBytes.length == 0) {
                log.error("[DART] corpCode.xml 다운로드 응답 없음");
                ScheduledJobRun.markFailed("DART 회사코드 — 내려받은 파일이 비었다");
                return;
            }
            log.info("[DART] corpCode.xml 다운로드 완료 — {}KB, 파싱 시작", zipBytes.length / 1024);

            Map<String, String> nameMap = new HashMap<>();
            Map<String, String> stockMap = new HashMap<>();

            try (ByteArrayInputStream bis = new ByteArrayInputStream(zipBytes);
                 ZipInputStream zis = new ZipInputStream(bis)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (!entry.getName().toUpperCase().endsWith(".XML")) continue;
                    DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
                    // XXE 방어
                    dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                    dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
                    dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                    Document doc = dbf.newDocumentBuilder().parse(zis);
                    NodeList list = doc.getElementsByTagName("list");
                    for (int i = 0; i < list.getLength(); i++) {
                        Element el = (Element) list.item(i);
                        String corpCode = textOf(el, "corp_code");
                        String corpName = textOf(el, "corp_name");
                        String stockCode = textOf(el, "stock_code");
                        if (corpCode == null || corpCode.isBlank()) continue;
                        // stock_code 가 있는 상장 종목만 인덱싱
                        if (stockCode != null && !stockCode.isBlank() && !stockCode.equals(" ")) {
                            String normCode = stockCode.trim();
                            if (normCode.length() == 6) {
                                stockMap.put(normCode, corpCode.trim());
                                if (corpName != null && !corpName.isBlank()) {
                                    nameMap.put(corpName.trim(), corpCode.trim());
                                }
                            }
                        }
                    }
                    break;  // 첫 XML 만 처리
                }
            }

            applyCorpCodeCaches(stockMap, nameMap);
            corpCodeLoadedDate = LocalDate.now();
            log.info("[DART] corpCode 캐시 로드 완료 — 상장코드 {}개, 회사명 {}개 ({}ms)",
                    stockMap.size(), nameMap.size(), System.currentTimeMillis() - startMs);
        } catch (Exception e) {
            log.error("[DART] corpCode 캐시 로드 실패: {}", e.getMessage(), e);
            ScheduledJobRun.markFailed("DART 회사코드", e);
        }
    }

    /**
     * corpCode 캐시 원자 교체 — 불변 스냅샷을 만들어 참조만 갈아끼운다.
     *
     * <p>이전 구현은 살아있는 맵에 clear() 후 putAll() 이었다. 그 사이에 읽는 스레드는 빈 맵을
     * 보고 corpCode 미해결(null) 로 떨어졌고, {@link #getCorpCodeByName} 의 2차 폴백은 하드코딩
     * 20종목뿐이라 그 외 종목은 searchAllDisclosures(corp_cls=Y, KOSPI 한정) 로 흘러 KOSDAQ
     * 공시가 "공시 없음"으로 조용히 위장됐다(CLAUDE.md 4c — 데이터 없음을 그럴듯한 값으로 위장 금지).
     *
     * <p>겹침은 우연이 아니다: 갱신은 06:00(batchScheduler), 읽는 쪽
     * DartDisclosureMonitorService.checkAfterHoursDawn 은 cron "0 0 0-7 * * TUE-SAT"(cacheScheduler)
     * 라 매 평일 새벽 같은 초에 병렬로 뜬다.
     *
     * <p>회귀: DartCorpCodeCacheSwapTest (수정 전 300회 교체 중 null 관측 1,153,932회).
     */
    void applyCorpCodeCaches(Map<String, String> stockMap, Map<String, String> nameMap) {
        corpCodeByStockCode = Map.copyOf(stockMap);
        corpCodeByName = Map.copyOf(nameMap);
    }

    private static String textOf(Element parent, String tag) {
        NodeList nl = parent.getElementsByTagName(tag);
        if (nl.getLength() == 0) return null;
        return nl.item(0).getTextContent();
    }

    /**
     * 종목코드(6자리) → DART corpCode. 매핑 실패 시 null.
     * stockCode 매칭이 stockName 매칭보다 정확 (회사명 표기 차이 영향 없음).
     */
    public String getCorpCodeByStockCode(String stockCode) {
        if (stockCode == null || stockCode.isBlank()) return null;
        return corpCodeByStockCode.get(stockCode.trim());
    }

    /** corpCode 목록이 메모리에 올라왔는가 — 부팅 직후(20초 지연 로드 전) 소비자가 기다릴 신호. */
    public boolean isCorpCodeLoaded() {
        return !corpCodeByStockCode.isEmpty();
    }

    /**
     * 기업코드로 최근 3개월 공시 조회
     *
     * @param corpCode DART 기업코드 (8자리)
     * @return 공시 목록
     */
    @CircuitBreaker(name = "dartApi", fallbackMethod = "disclosuresFallback")
    public List<DartDisclosure> getRecentDisclosures(String corpCode) {
        DisclosurePage page = fetchRecentDisclosurePage(corpCode);
        return page == null ? Collections.emptyList() : new ArrayList<>(page.items());
    }

    /** 공시 목록 한 페이지 — 받은 행과 DART 가 알려준 기간 전체 건수(total_count, 2026-10-07). */
    public record DisclosurePage(List<DartDisclosure> items, int totalCount) {}

    /** 공시 목록 응답 오류 상태 — 같은 오류가 이어지면 WARN 을 되풀이하지 않는다(§5, 배치 위험 체크가 종목마다 부른다). */
    private static final java.util.concurrent.atomic.AtomicReference<String> LAST_LIST_ERROR =
            new java.util.concurrent.atomic.AtomicReference<>("");

    /**
     * list.json 응답 해석 — 순수 함수(2026-10-07). status 000 = 행 + total_count(없으면 받은 행 수), 013(조회된 데이타가 없습니다)
     * = 진짜 '공시 없음'(빈 페이지), 그 밖(020 요청 제한 초과·010/011 키 오류·800 점검 …)·파싱 실패 = 모름(null).
     * 예전엔 오류 상태도 빈 목록이라 '조회 성공, 공시 없음'으로 읽혀 위험 체크가 '안전'으로 1시간 캐시될 수 있었고(§4c 실패≠안전),
     * 화면 건수는 첫 페이지(최대 100행) 개수였다('3개월 100건').
     */
    static DisclosurePage parseDisclosurePage(ObjectMapper om, String json) {
        try {
            JsonNode root = om.readTree(json);
            String status = root.path("status").asText("");
            if ("013".equals(status)) {
                LAST_LIST_ERROR.set("");
                return new DisclosurePage(List.of(), 0);
            }
            if (!"000".equals(status)) {
                String message = root.path("message").asText("");
                if (!status.equals(LAST_LIST_ERROR.getAndSet(status))) {
                    log.warn("[DART] 공시 목록 응답 오류 — 확인 불가로 처리(공시 없음 아님): {} - {}", status, message);
                } else {
                    log.debug("[DART] 공시 목록 응답 오류 반복: {} - {}", status, message);
                }
                return null;
            }
            LAST_LIST_ERROR.set("");
            List<DartDisclosure> items = new ArrayList<>();
            JsonNode list = root.get("list");
            if (list != null && list.isArray()) {
                for (JsonNode item : list) {
                    items.add(DartDisclosure.builder()
                            .corpName(text(item, "corp_name"))
                            .reportNm(text(item, "report_nm"))
                            .rceptNo(text(item, "rcept_no"))
                            .rceptDt(text(item, "rcept_dt"))
                            .flrNm(text(item, "flr_nm"))
                            .rmk(text(item, "rm"))
                            .isDangerous(false)
                            .build());
                }
            }
            int total = root.path("total_count").asInt(items.size());
            return new DisclosurePage(items, Math.max(total, items.size()));
        } catch (Exception e) {
            log.warn("[DART] 공시 목록 응답 파싱 실패 — 확인 불가로 처리: {}", e.getMessage());
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        return node.has(field) ? node.get(field).asText() : null;
    }

    /**
     * 공시 조회 원형 — <b>실패(키 미설정·HTTP 실패·예외)는 null</b>, 성공인데 공시가 없으면 빈 리스트.
     * 기존 공개 API 는 실패도 빈 리스트로 뭉개 "조회 실패"가 "공시 없음(안전)"으로 위장됐다.
     * quickDangerCheck 가 실패를 1시간 '안전' 캐시하지 않도록 구분이 필요(§4c).
     */
    private DisclosurePage fetchRecentDisclosurePage(String corpCode) {
        if (dartApiKey == null || dartApiKey.isEmpty()) {
            log.warn("[DART] API Key가 설정되지 않았습니다.");
            return null;
        }

        try {
            // 최근 3개월 기간 설정
            LocalDate endDate = LocalDate.now();
            LocalDate startDate = endDate.minusMonths(3);
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd");

            String url = UriComponentsBuilder.fromUriString(DART_BASE_URL + "/list.json")
                    .queryParam("crtfc_key", dartApiKey)
                    .queryParam("corp_code", corpCode)
                    .queryParam("bgn_de", startDate.format(formatter))
                    .queryParam("end_de", endDate.format(formatter))
                    .queryParam("page_count", 100)
                    .build()
                    .toUriString();

            // 종목 단위 호출이다 — 발굴 5트랙의 위험 체크가 상위 30종목씩 돌리면
            // 이 두 줄만으로 배치 한 번에 100줄이 넘는다. 건별은 DEBUG (2026-08-31).
            log.debug("[DART] 공시 조회: corpCode={}, period={} ~ {}", corpCode, startDate, endDate);

            ResponseEntity<String> response = SecretRedaction.redactingErrors(
                    () -> restTemplate.getForEntity(url, String.class));   // crtfc_key 가 URL 에 있다

            if (response.getStatusCode() == HttpStatus.OK && response.getBody() != null) {
                return parseDisclosurePage(objectMapper, response.getBody());
            }

        } catch (Exception e) {
            log.error("[DART] 공시 조회 실패: {}", e.getMessage(), e);
        }

        return null;
    }

    /**
     * 위험 체크 전용 공시 조회 — <b>확인 불가는 null</b> 로 구분한다(빈 리스트 = "조회 성공, 공시 없음").
     *
     * <p>null 이 되는 경우: DART 미가용, corpCode 미해결(캐시 미로드·신규 상장), 조회 실패.
     * corpCode 미해결 시 이름 폴백 전체검색은 KOSPI(corp_cls=Y) 한정이라 KOSDAQ 종목의
     * "못 찾음"이 "공시 없음(안전)"으로 위장되던 구멍 — 여기서는 정직하게 '미확인'으로 돌려준다.
     */
    public List<DartDisclosure> searchDisclosuresOrNull(String stockCode, String stockName) {
        DisclosurePage page = searchRecentDisclosurePageOrNull(stockCode, stockName);
        return page == null ? null : new ArrayList<>(page.items());
    }

    /**
     * {@link #searchDisclosuresOrNull} 과 같은 조회(코드 우선·실패=null·위험 키워드 판정) — 받은 행과 함께 DART 의 전체 건수를 준다
     * (최근 공시 화면, 2026-10-07). 한 페이지(최대 100행)만 받으므로 위험 키워드는 받은 행만큼만 확인된다.
     */
    public DisclosurePage searchRecentDisclosurePageOrNull(String stockCode, String stockName) {
        if (!isAvailable()) return null;
        String corpCode = getCorpCodeByStockCode(stockCode);
        if (corpCode == null && stockName != null) {
            corpCode = getCorpCodeByName(stockName);
        }
        if (corpCode == null) return null;
        DisclosurePage page = fetchRecentDisclosurePage(corpCode);
        if (page == null) return null;
        for (DartDisclosure d : page.items()) checkDangerKeywords(d);
        return page;
    }

    /**
     * 종목명으로 기업코드 조회 후 공시 검색
     *
     * @param stockName 종목명 (예: 삼성전자)
     * @return 공시 목록 (위험 키워드 체크 완료)
     */
    public List<DartDisclosure> searchDisclosuresByName(String stockName) {
        // 기업코드 조회 — 캐시(이름) → 하드코딩 fallback
        String corpCode = getCorpCodeByName(stockName);
        if (corpCode == null) {
            log.warn("[DART] 기업코드를 찾을 수 없음: {}", stockName);
            // 기업코드 없이 전체 공시에서 검색 시도
            return searchAllDisclosures(stockName);
        }

        List<DartDisclosure> disclosures = getRecentDisclosures(corpCode);

        // 위험 키워드 체크
        for (DartDisclosure disclosure : disclosures) {
            checkDangerKeywords(disclosure);
        }

        return disclosures;
    }

    /**
     * 종목코드(6자리) 기반 공시 검색 — 가장 정확한 매핑.
     * DART corpCode.xml 의 stock_code 인덱스로 매번 정확히 매칭.
     * stockName 은 매핑 실패 시 fallback (캐시 미로드 등).
     */
    public List<DartDisclosure> searchDisclosuresByStockCode(String stockCode, String stockName) {
        String corpCode = getCorpCodeByStockCode(stockCode);
        if (corpCode == null) {
            // 캐시 미로드 또는 신규 상장 → 이름 fallback
            return searchDisclosuresByName(stockName);
        }
        List<DartDisclosure> disclosures = getRecentDisclosures(corpCode);
        for (DartDisclosure d : disclosures) checkDangerKeywords(d);
        return disclosures;
    }

    /**
     * 종목명으로 전체 공시 검색 (기업코드 없이)
     */
    private List<DartDisclosure> searchAllDisclosures(String stockName) {
        if (dartApiKey == null || dartApiKey.isEmpty()) {
            return Collections.emptyList();
        }

        try {
            LocalDate endDate = LocalDate.now();
            LocalDate startDate = endDate.minusMonths(3);
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd");

            String url = UriComponentsBuilder.fromUriString(DART_BASE_URL + "/list.json")
                    .queryParam("crtfc_key", dartApiKey)
                    .queryParam("bgn_de", startDate.format(formatter))
                    .queryParam("end_de", endDate.format(formatter))
                    .queryParam("corp_cls", "Y")  // 유가증권시장
                    .queryParam("page_count", 100)
                    .build()
                    .toUriString();

            ResponseEntity<String> response = SecretRedaction.redactingErrors(
                    () -> restTemplate.getForEntity(url, String.class));   // crtfc_key 가 URL 에 있다

            if (response.getStatusCode() == HttpStatus.OK && response.getBody() != null) {
                List<DartDisclosure> allDisclosures = parseDisclosures(response.getBody());

                // 종목명으로 필터링
                List<DartDisclosure> filtered = new ArrayList<>();
                for (DartDisclosure d : allDisclosures) {
                    if (d.getCorpName() != null && d.getCorpName().contains(stockName)) {
                        checkDangerKeywords(d);
                        filtered.add(d);
                    }
                }
                return filtered;
            }

        } catch (Exception e) {
            log.error("[DART] 전체 공시 검색 실패: {}", e.getMessage());
        }

        return Collections.emptyList();
    }

    /**
     * 종목명으로 DART 기업코드 조회 — 메모리 캐시 우선 + 하드코딩 fallback.
     * 캐시는 corpCode.xml 다운로드(시작 시 + 매일 06:00) 로 채워짐.
     * 정확한 매핑은 종목코드(stockCode) 가 더 안정적이므로 가능하면 getCorpCodeByStockCode 사용 권장.
     */
    public String getCorpCodeByName(String stockName) {
        if (stockName == null || stockName.isBlank()) return null;
        String trimmed = stockName.trim();
        // 1차: corpCode 캐시
        String cached = corpCodeByName.get(trimmed);
        if (cached != null) return cached;
        // 2차: 하드코딩 매핑 (캐시 미로드 시 안전망)
        return getCorpCodeFromMapping(trimmed);
    }

    /**
     * 주요 기업 코드 매핑 (실제 운영 시 DB나 캐시로 관리)
     */
    private String getCorpCodeFromMapping(String stockName) {
        Map<String, String> corpCodeMap = new HashMap<>();
        // 주요 대형주 매핑
        corpCodeMap.put("삼성전자", "00126380");
        corpCodeMap.put("SK하이닉스", "00164779");
        corpCodeMap.put("LG에너지솔루션", "01711413");
        corpCodeMap.put("삼성바이오로직스", "00917503");
        corpCodeMap.put("현대차", "00164742");
        corpCodeMap.put("현대자동차", "00164742");
        corpCodeMap.put("기아", "00164529");
        corpCodeMap.put("셀트리온", "00421045");
        corpCodeMap.put("POSCO홀딩스", "00117631");
        corpCodeMap.put("포스코홀딩스", "00117631");
        corpCodeMap.put("NAVER", "00266961");
        corpCodeMap.put("네이버", "00266961");
        corpCodeMap.put("카카오", "01011885");
        corpCodeMap.put("삼성SDI", "00126186");
        corpCodeMap.put("LG화학", "00356361");
        corpCodeMap.put("현대모비스", "00164788");
        corpCodeMap.put("삼성물산", "00126263");
        corpCodeMap.put("KB금융", "00688996");
        corpCodeMap.put("신한지주", "00382199");
        corpCodeMap.put("하나금융지주", "00547583");

        return corpCodeMap.get(stockName);
    }

    /**
     * DART API 응답 파싱
     */
    private List<DartDisclosure> parseDisclosures(String jsonResponse) {
        List<DartDisclosure> disclosures = new ArrayList<>();

        try {
            JsonNode root = objectMapper.readTree(jsonResponse);

            String status = root.has("status") ? root.get("status").asText() : "";
            if (!"000".equals(status)) {
                String message = root.has("message") ? root.get("message").asText() : "Unknown error";
                log.warn("[DART] API 응답 오류: {} - {}", status, message);
                return disclosures;
            }

            JsonNode list = root.get("list");
            if (list != null && list.isArray()) {
                for (JsonNode item : list) {
                    DartDisclosure disclosure = DartDisclosure.builder()
                            .corpName(getTextValue(item, "corp_name"))
                            .reportNm(getTextValue(item, "report_nm"))
                            .rceptNo(getTextValue(item, "rcept_no"))
                            .rceptDt(getTextValue(item, "rcept_dt"))
                            .flrNm(getTextValue(item, "flr_nm"))
                            .rmk(getTextValue(item, "rm"))
                            .isDangerous(false)
                            .build();

                    disclosures.add(disclosure);
                }
            }

            log.debug("[DART] 공시 {}건 조회됨", disclosures.size());

        } catch (Exception e) {
            log.error("[DART] 응답 파싱 실패: {}", e.getMessage());
        }

        return disclosures;
    }

    /**
     * 위험 키워드 체크
     */
    // 종속회사/자회사 경유 공시 + 담보 제공 등 일반 상행위는 본체 위험에서 제외.
    // 운영 로그에서 "최대주주변경을수반하는주식담보제공계약체결" 11건 false positive 발견 — 일반 담보계약은
    // 실제 최대주주 변경 위험이 아니라 자금 조달 행위이므로 제외.
    private static final List<String> EXCLUDE_PATTERNS = Arrays.asList(
            "종속회사", "자회사", "타법인", "주식담보제공"
    );

    /** 무상증자로 멈춘 것은 위험이 아니다(2026-12-28) — 거래소가 발표 날 잠깐 멈추는 절차다. 돈을 더 걷는 '유무상증자'는 해당하지 않는다. */
    private static final java.util.regex.Pattern HALTED_FOR_BONUS_ISSUE = java.util.regex.Pattern.compile("거래정지.*(?<!유)(?<!유[ㆍ·,])무상증자");

    /**
     * 같은 위험 공시의 반복 WARN 억제 — (회사|제목) 키로 <b>하루 첫 발견만</b> WARN.
     *
     * <p>이 메서드는 공시 조회 응답을 파싱할 때마다 불리므로, 보드·발굴·상세가 같은 종목을
     * 반복 조회하면 같은 공시가 하루 수백 번 경고됐다(2026-08-31 실측: SK하이닉스 유상증자
     * 392회). 같은 경고의 반복은 신호가 아니라 잡음이고 다른 로그를 밀어낸다(§5 로그 규칙).
     * dangerous 플래그·키워드 세팅(판정)은 매번 그대로다 — 로그만 억제.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, java.time.LocalDate> dangerWarnedOn =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void checkDangerKeywords(DartDisclosure disclosure) {
        String matched = matchDangerKeyword(disclosure.getReportNm());
        if (matched != null) {
            disclosure.setDangerous(true);
            disclosure.setMatchedKeyword(matched);
            String key = disclosure.getCorpName() + "|" + disclosure.getReportNm();
            java.time.LocalDate today = java.time.LocalDate.now();
            if (today.equals(dangerWarnedOn.put(key, today))) {
                log.debug("[DART] 위험 공시(기발견): {} - {} (키워드: {})",
                        disclosure.getCorpName(), disclosure.getReportNm(), matched);
            } else {
                log.warn("[DART] 위험 공시 발견: {} - {} (키워드: {})",
                        disclosure.getCorpName(), disclosure.getReportNm(), matched);
            }
        }
    }

    /** 공시 제목 → 매칭된 위험 키워드(없으면 null) — 순수 함수(테스트: DartDangerKeywordTest). */
    static String matchDangerKeyword(String reportNm) {
        if (reportNm == null) return null;

        // 종속회사/자회사 공시는 위험 제외
        for (String exclude : EXCLUDE_PATTERNS) {
            if (reportNm.contains(exclude)) return null;
        }

        for (String keyword : DANGER_KEYWORDS) {
            if (reportNm.contains(keyword) && !("거래정지".equals(keyword) && HALTED_FOR_BONUS_ISSUE.matcher(reportNm).find())) {
                return keyword;
            }
        }
        return null;
    }

    /**
     * 위험 공시 존재 여부 확인
     */
    public boolean hasDangerousDisclosure(List<DartDisclosure> disclosures) {
        return disclosures.stream().anyMatch(DartDisclosure::isDangerous);
    }

    /**
     * 위험 공시만 필터링
     */
    public List<DartDisclosure> filterDangerousDisclosures(List<DartDisclosure> disclosures) {
        return disclosures.stream()
                .filter(DartDisclosure::isDangerous)
                .toList();
    }

    /** CircuitBreaker OPEN / 모든 retry 실패 시 fallback — 빈 리스트로 호출자가 안전하게 진행 */
    @SuppressWarnings("unused")
    private List<DartDisclosure> disclosuresFallback(String corpCode, Throwable t) {
        log.warn("[DART CircuitBreaker] 공시 조회 fallback — corpCode: {}, cause: {}",
                corpCode, t.getClass().getSimpleName() + ": " + t.getMessage());
        return Collections.emptyList();
    }

    private String getTextValue(JsonNode node, String field) {
        return node.has(field) ? node.get(field).asText() : null;
    }

    /**
     * DART API 사용 가능 여부
     */
    public boolean isAvailable() {
        return dartApiKey != null && !dartApiKey.isEmpty();
    }
}
