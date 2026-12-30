package com.myplatform.backend.service;

import com.myplatform.backend.dto.RiskAnalysisDto.NewsItem;
import com.myplatform.backend.entity.StockCatalyst;
import com.myplatform.backend.entity.StockCatalyst.CatalystType;
import com.myplatform.backend.entity.StockCatalyst.Direction;
import com.myplatform.backend.repository.StockCatalystRepository;
import com.myplatform.backend.service.StockCatalystService.ParsedCatalyst;
import com.myplatform.backend.service.StockCatalystService.StockNews;
import com.myplatform.backend.service.StockCatalystService.StockRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 재료 분류 (V31) — Gemini 응답 파싱 순수 함수 + 텔레그램 알림 라우팅 테스트.
 *
 * Gemini 는 JSON 펜스/설명 문구를 섞어 답하는 경우가 있어 파서가 관용적이어야 하고,
 * enum 어휘 밖 응답은 null (캐시 안 함 → 다음 기회 재시도) 이어야 한다.
 * 알림: 호재→시그널 채널 / 악재→리스크 채널 / 중립·없음→무알림 / 캐시 히트→무알림.
 */
@ExtendWith(MockitoExtension.class)
class StockCatalystServiceTest {

    /** 재료 분류는 7일 안 기사만 본다(2026-10-03) — 검색 결과 픽스처에 어제 날짜(네이버 RFC-1123 형식)를 붙인다. */
    private static final String RECENT = java.time.format.DateTimeFormatter
            .ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", java.util.Locale.ENGLISH)
            .format(java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Seoul")).minusDays(1));

    @Mock private StockCatalystRepository repository;
    @Mock private ObjectProvider<NaverSearchService> naverProvider;
    @Mock private ObjectProvider<GeminiService> geminiProvider;
    @Mock private ObjectProvider<TelegramNotificationService> telegramProvider;
    @Mock private ObjectProvider<CatalystRiskAlertService> riskAlertProvider;
    @Mock private NaverSearchService naver;
    @Mock private GeminiService gemini;
    @Mock private TelegramNotificationService telegram;
    @Mock private CatalystRiskAlertService riskAlert;

    @Test
    @DisplayName("정상 JSON → 유형/방향/제목/요약 파싱")
    void parse_validJson() {
        ParsedCatalyst p = StockCatalystService.parseCatalystResponse(
                "{\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\"," +
                "\"headline\":\"OO전자 2조원 수주\",\"summary\":\"대형 공급계약 체결\"}");

        assertThat(p).isNotNull();
        assertThat(p.type()).isEqualTo(CatalystType.ORDER_WIN);
        assertThat(p.direction()).isEqualTo(Direction.POSITIVE);
        assertThat(p.headline()).isEqualTo("OO전자 2조원 수주");
        assertThat(p.summary()).isEqualTo("대형 공급계약 체결");
    }

    @Test
    @DisplayName("```json 펜스 + 설명 문구 섞인 응답 → 첫 { } 블록 추출")
    void parse_fencedJson() {
        ParsedCatalyst p = StockCatalystService.parseCatalystResponse(
                "분류 결과입니다:\n```json\n{\"type\":\"EARNINGS\",\"direction\":\"NEGATIVE\"," +
                "\"headline\":\"실적 쇼크\",\"summary\":\"영업이익 컨센 하회\"}\n```");

        assertThat(p).isNotNull();
        assertThat(p.type()).isEqualTo(CatalystType.EARNINGS);
        assertThat(p.direction()).isEqualTo(Direction.NEGATIVE);
    }

    @Test
    @DisplayName("type=NONE 이면 direction 도 NONE 으로 강제 (집계 일관성)")
    void parse_noneForcesDirectionNone() {
        ParsedCatalyst p = StockCatalystService.parseCatalystResponse(
                "{\"type\":\"NONE\",\"direction\":\"NEUTRAL\",\"headline\":\"\",\"summary\":\"\"}");

        assertThat(p).isNotNull();
        assertThat(p.type()).isEqualTo(CatalystType.NONE);
        assertThat(p.direction()).isEqualTo(Direction.NONE);
        assertThat(p.headline()).isNull();   // 빈 문자열 → null 정규화
    }

    @Test
    @DisplayName("enum 어휘 밖 type / JSON 아님 / null → null (캐시 안 함)")
    void parse_invalidInputs() {
        assertThat(StockCatalystService.parseCatalystResponse(
                "{\"type\":\"MOON_SHOT\",\"direction\":\"POSITIVE\"}")).isNull();
        assertThat(StockCatalystService.parseCatalystResponse("재료가 없습니다.")).isNull();
        assertThat(StockCatalystService.parseCatalystResponse(null)).isNull();
        assertThat(StockCatalystService.parseCatalystResponse("")).isNull();
    }

    @Test
    @DisplayName("프롬프트 — 종목명 + 뉴스 제목 최대 5건 + JSON 형식 지시 포함")
    void buildPrompt_containsTitlesAndFormat() {
        List<NewsItem> news = List.of(
                NewsItem.builder().title("뉴스1").build(),
                NewsItem.builder().title("뉴스2").build(),
                NewsItem.builder().title("뉴스3").build(),
                NewsItem.builder().title("뉴스4").build(),
                NewsItem.builder().title("뉴스5").build(),
                NewsItem.builder().title("뉴스6 (제외)").build());

        String prompt = StockCatalystService.buildPrompt("삼성전자", news);

        assertThat(prompt).contains("삼성전자").contains("뉴스1").contains("뉴스5");
        assertThat(prompt).doesNotContain("뉴스6");
        assertThat(prompt).contains("ORDER_WIN").contains("\"direction\"");
    }

    @Test
    @DisplayName("재현(2026-12-30): 제목이 '...'로 잘린 기사는 본문 앞부분을 같이 준다 — 'CXMT 명단 제외… SK하이닉스 주...'가 호재로 붙었다")
    void cutTitlesComeWithTheBody() {
        String cut = "미 국방부, 중국 CXMT '군사기업' 명단서 제외… 마이크론·SK하이닉스 주...";
        List<NewsItem> news = List.of(
                NewsItem.builder().title(cut).description("경쟁 심화 우려에  마이크론과\nSK하이닉스 주가가 내렸다. " + "가".repeat(300)).build(),
                NewsItem.builder().title("SK하이닉스, HBM 공급계약 체결").description("제목이 온전하면 본문은 주지 않는다").build(),
                NewsItem.builder().title("SK하이닉스 새 공장…").build());

        String single = StockCatalystService.buildPrompt("SK하이닉스", news);
        String batch = StockCatalystService.buildBatchPrompt(Map.of("000660", new StockCatalystService.StockNews("SK하이닉스", news)));

        for (String prompt : List.of(single, batch)) {
            assertThat(prompt).contains(cut + "\n").contains("본문: 경쟁 심화 우려에 마이크론과 SK하이닉스 주가가 내렸다. 가")
                    .doesNotContain("제목이 온전하면").contains("경쟁사에 좋은 소식");
            assertThat(prompt.lines().filter(l -> l.strip().startsWith("본문: ")).toList())
                    .as("잘린 제목이고 본문이 있는 것만 · 너무 길지 않게").hasSize(1).allMatch(l -> l.strip().length() <= 130);
        }
    }

    // ================================================================
    // 텔레그램 재료 알림 — 호재→시그널 / 악재→리스크 / 중립→무알림
    // ================================================================

    private StockCatalystService service() {
        return new StockCatalystService(repository, naverProvider, geminiProvider, telegramProvider,
                riskAlertProvider);
    }

    /** 신규 분류 경로 공통 셋업 — 캐시 미스 + 뉴스 1건 + Gemini 응답 주입. */
    private void setupFreshClassification(String geminiJson) {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);   // 소스 가용 — §4c 가드 통과
        when(naver.searchStockNews("삼성전자"))
                .thenReturn(List.of(NewsItem.builder().pubDate(RECENT).title("삼성전자 대형 수주").build()));
        when(gemini.chat(anyString())).thenReturn(geminiJson);
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("재현(2026-10-03): 7일 안 기사가 없어 검색이 오래된 기사를 채워 줘도 오늘 재료로 분류하지 않는다 — NONE, Gemini·알림 없음")
    void oldNewsIsNotTodaysCatalyst() {
        String old = java.time.format.DateTimeFormatter
                .ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", java.util.Locale.ENGLISH)
                .format(java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Seoul")).minusDays(40));
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(naver.searchStockNews("삼성전자")).thenReturn(List.of(
                NewsItem.builder().pubDate(old).title("삼성전자 대형 수주(40일 전)").build(),
                NewsItem.builder().title("날짜 없는 기사").build()));
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        StockCatalyst c = service().getCatalyst("005930", "삼성전자");

        assertThat(c.getCatalystType()).isEqualTo(CatalystType.NONE);
        verify(gemini, never()).chat(anyString());
    }

    @Test
    @DisplayName("withinDays — 기준일 7일 안·날짜 확인된 기사만(미래·파싱 실패 제외)")
    void withinDaysIsStrict() {
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter
                .ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", java.util.Locale.ENGLISH);
        java.time.ZonedDateTime base = java.time.ZonedDateTime.of(2026, 10, 2, 9, 0, 0, 0, java.time.ZoneId.of("Asia/Seoul"));
        List<NewsItem> in = List.of(
                NewsItem.builder().title("어제").pubDate(f.format(base.minusDays(1))).build(),
                NewsItem.builder().title("8일 전").pubDate(f.format(base.minusDays(8))).build(),
                NewsItem.builder().title("내일").pubDate(f.format(base.plusDays(1))).build(),
                NewsItem.builder().title("깨진 날짜").pubDate("어제쯤").build());

        assertThat(NaverSearchService.withinDays(in, LocalDate.of(2026, 10, 2), 7))
                .extracting(NewsItem::getTitle).containsExactly("어제");
    }

    @Test
    @DisplayName("알림: 호재(POSITIVE) 신규 분류 → 시그널 채널 발송")
    void alert_positiveToSignalChannel() {
        setupFreshClassification(
                "{\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\",\"headline\":\"대형 수주\",\"summary\":\"2조원 계약\"}");
        when(telegramProvider.getIfAvailable()).thenReturn(telegram);

        service().getCatalyst("005930", "삼성전자");

        verify(telegram).sendSignal(contains("호재"));
        verify(telegram, never()).sendRisk(anyString());
    }

    @Test
    @DisplayName("알림: 악재(NEGATIVE) → 리스크 채널 발송")
    void alert_negativeToRiskChannel() {
        setupFreshClassification(
                "{\"type\":\"LITIGATION\",\"direction\":\"NEGATIVE\",\"headline\":\"소송 피소\",\"summary\":\"대규모 손배소\"}");
        when(telegramProvider.getIfAvailable()).thenReturn(telegram);

        service().getCatalyst("005930", "삼성전자");

        verify(telegram).sendRisk(contains("악재"));
        verify(telegram, never()).sendSignal(anyString());
    }

    @Test
    @DisplayName("알림: 중립(NEUTRAL) → 무알림")
    void alert_neutralNoAlert() {
        setupFreshClassification(
                "{\"type\":\"OTHER\",\"direction\":\"NEUTRAL\",\"headline\":\"동향\",\"summary\":\"업계 동향\"}");

        service().getCatalyst("005930", "삼성전자");

        verifyNoInteractions(telegram);
    }

    @Test
    @DisplayName("§4c: 뉴스 소스 미가용 → null 반환 + NONE 캐시/뉴스조회 안 함 (7일 NONE 재발 방지)")
    void sourceUnavailable_doesNotCacheNone() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(false);   // 뉴스 소스 다운(키 미주입/장애)

        StockCatalyst result = service().getCatalyst("005930", "삼성전자");

        assertThat(result).isNull();
        verify(repository, never()).save(any(StockCatalyst.class));   // NONE 위장 캐시 금지(§4c)
        verify(naver, never()).searchStockNews(anyString());          // 소스 다운이면 조회 자체 안 함
    }

    /** 키는 있는데 호출이 실패(HUB 키 거절 401 등) — NaverSearchService 가 던진다(2026-11-19, 전엔 빈 목록 → NONE 하루 캐시). */
    private static NaverSearchService.SearchFailedException refused() {
        return new NaverSearchService.SearchFailedException(NaverSearchService.Route.HUB, 401,
                "네이버 뉴스 검색 실패 — 경로 HUB · HTTP 401 · 인증 실패");
    }

    @Test
    @DisplayName("§4c: 뉴스 검색 호출 실패(키 거절 401) → null, NONE 캐시 안 함·Gemini 안 부름(다음 기회 재분류)")
    void searchFailure_doesNotCacheNone() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(naver.searchStockNews("삼성전자")).thenThrow(refused());

        StockCatalyst result = service().getCatalyst("005930", "삼성전자");

        assertThat(result).isNull();
        verify(repository, never()).save(any(StockCatalyst.class));
        verifyNoInteractions(gemini);
    }

    @Test
    @DisplayName("§4c: 배치 — 뉴스 검색이 실패한 종목은 NONE 으로 저장하지 않는다(진짜 0건 종목만 NONE)")
    void classifyBatch_searchFailure_skipsWithoutNone() {
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naver.searchStockNews("삼성전자")).thenThrow(refused());
        when(naver.searchStockNews("뉴스없는종목")).thenReturn(List.of());
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        int classified = service().classifyBatch(List.of(
                new StockRef("005930", "삼성전자"), new StockRef("999999", "뉴스없는종목")));

        assertThat(classified).isZero();
        var captor = org.mockito.ArgumentCaptor.forClass(StockCatalyst.class);
        verify(repository, times(1)).save(captor.capture());
        assertThat(captor.getValue().getStockCode()).isEqualTo("999999");   // 실패한 005930 은 저장 없음
        verifyNoInteractions(gemini);   // 뉴스 있는 종목이 없으니 Gemini 0콜
    }

    @Test
    @DisplayName("알림: 캐시 히트(이미 오늘 분류됨) → Gemini/알림 모두 미호출")
    void alert_cacheHitNoAlert() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class)))
                .thenReturn(Optional.of(StockCatalyst.builder()
                        .stockCode("005930").stockName("삼성전자")
                        .catalystDate(LocalDate.now())
                        .catalystType(CatalystType.ORDER_WIN)
                        .direction(Direction.POSITIVE)
                        .build()));

        StockCatalyst result = service().getCatalyst("005930", "삼성전자");

        assertThat(result).isNotNull();
        verifyNoInteractions(gemini, telegram, naver);
    }

    @Test
    @DisplayName("알림: 텔레그램 미설정(null) → 분류/저장은 정상 동작")
    void alert_telegramUnavailableStillSaves() {
        setupFreshClassification(
                "{\"type\":\"EARNINGS\",\"direction\":\"POSITIVE\",\"headline\":\"호실적\",\"summary\":\"컨센 상회\"}");
        when(telegramProvider.getIfAvailable()).thenReturn(null);

        StockCatalyst result = service().getCatalyst("005930", "삼성전자");

        assertThat(result).isNotNull();
        assertThat(result.getCatalystType()).isEqualTo(CatalystType.EARNINGS);
        verify(repository).save(any(StockCatalyst.class));
    }

    private static String reply(String type, String direction, String headline, String summary) {
        return "{\"type\":\"" + type + "\",\"direction\":\"" + direction + "\",\"headline\":\"" + headline
                + "\",\"summary\":\"" + summary + "\"}";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {   // 운영에서 '기타 호재·악재' 배지로 보이던 것(10/15~12/24, '기타' 170건 중 34건)
            "POSITIVE|한양디지텍 16일 12.28% 오른 2만2400원 마감|주가 상승",
            "POSITIVE|[특징주] 한양디지텍, 반도체 대형주 반등 속 소부장 강세에 14%대 급등|반도체 소부장 강세에 따른 주가 급등",
            "NEGATIVE|엑시콘 8%대 하락…CXL 관련주 혼조, 파두·오킨스전자 상승|CXL 관련주 혼조 속 엑시콘 주가 하락",
            "POSITIVE|하나금융지주 2%대 상승…증권·은행주 대체로 올라|금융주 상승세",
            "NEGATIVE|[속보] 뉴욕증시 나스닥 2.20% 급락…다우·S&P500·러셀2000 동반 하락|뉴욕증시 급락에 러셀2000 동반 하락",
            "NEGATIVE|거래 재개한 피델릭스, 3,800원까지 하락…고점과 650원 차|거래 재개 후 주가 하락세 지속"})
    @DisplayName("재현: 주가가 오르내렸다는 기사는 재료가 아니다 — '올랐으니 호재'라고 보이지 않는다")
    void priceMoveIsNotACatalyst(String direction, String headline, String summary) {
        ParsedCatalyst single = StockCatalystService.parseCatalystResponse(reply("OTHER", direction, headline, summary));
        ParsedCatalyst batch = StockCatalystService.parseBatchResponse(
                "[" + reply("OTHER", direction, headline, summary).replace("{\"type", "{\"code\":\"078350\",\"type") + "]", Set.of("078350")).get("078350");

        for (ParsedCatalyst p : List.of(single, batch)) {
            assertThat(p.type()).isEqualTo(CatalystType.NONE);
            assertThat(p.direction()).isEqualTo(Direction.NONE);
            assertThat(p.headline()).isNull();
            assertThat(p.summary()).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "OTHER|D램 고정거래가격 20% 상승…내년까지 공급 부족|D램 가격 상승 수혜",
            "OTHER|SK하이닉스, AI·반도체 펀드에 13조4천억원 출자…내년 분할 집행|AI·반도체 펀드 출자",
            "EARNINGS|티엘비 4만8000원, 장중 6.67% 상승…3분기 영업이익 166억원|3분기 영업이익 166억원 달성, 주가 상승"})
    @DisplayName("재료가 적힌 기사는 그대로다 — 유형이 있는 것은 주가 이야기가 섞여도 둔다")
    void realCatalystStays(String type, String headline, String summary) {
        ParsedCatalyst p = StockCatalystService.parseCatalystResponse(reply(type, "POSITIVE", headline, summary));

        assertThat(p.type()).isEqualTo(CatalystType.valueOf(type));
        assertThat(p.headline()).isEqualTo(headline);
    }

    @Test
    @DisplayName("모델에게도 말한다 — 주가 등락만 전하는 제목은 NONE, 방향은 주가가 아니라 재료의 내용으로")
    void promptsSayPriceMovesAreNotCatalysts() {
        String single = StockCatalystService.buildPrompt("삼성전자", List.of());
        String batch = StockCatalystService.buildBatchPrompt(Map.of());

        assertThat(single).contains("오르내렸다는 사실만 전하는 제목").contains("주가 등락이 아니라").contains("기부");
        assertThat(batch).contains("오르내렸다는 사실만 전하는 제목").contains("주가 등락이 아니라").contains("기부");
    }

    @Test
    @DisplayName("재현(2026-12-28): 시세 속보·기부 소식뿐이면 모델에게 묻지 않고 재료 없음 — '3분기 실적'을 덧붙인 시세가 호재로, 성금이 지배구조 호재로 붙었다")
    void bulletinsAndCharityAreNotAsked() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(naver.searchStockNews("티엘비")).thenReturn(List.of(
                NewsItem.builder().pubDate(RECENT).title("티엘비 2.74% 내려 4만850원…고부가 PCB 실적은").build(),
                NewsItem.builder().pubDate(RECENT).title("티엘비, 이웃돕기 성금 기탁").build()));
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThat(service().getCatalyst("356860", "티엘비").getCatalystType()).isEqualTo(CatalystType.NONE);
        assertThat(service().classifyBatch(List.of(new StockRef("356860", "티엘비")))).isZero();

        verify(gemini, never()).chat(anyString());
        verify(repository, times(2)).save(org.mockito.ArgumentMatchers.argThat(c -> c.getCatalystType() == CatalystType.NONE));
    }

    @Test
    @DisplayName("섞여 있으면 재료가 될 기사만 모델에게 보인다 — 단건·배치 같다(제목 다섯 자리를 시세 속보가 채우지 않는다)")
    void onlyRealNewsReachesTheModel() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(naver.searchStockNews("티엘비")).thenReturn(List.of(
                NewsItem.builder().pubDate(RECENT).title("티엘비 2.74% 내려 4만850원…고부가 PCB 실적은").build(),
                NewsItem.builder().pubDate(RECENT).title("티엘비, PCB 공급계약 체결").build()));

        service().getCatalyst("356860", "티엘비");
        service().classifyBatch(List.of(new StockRef("356860", "티엘비")));

        org.mockito.ArgumentCaptor<String> prompts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(gemini, times(2)).chat(prompts.capture());
        assertThat(prompts.getAllValues()).allSatisfy(p -> assertThat(p).contains("PCB 공급계약 체결").doesNotContain("4만850원"));
    }

    @Test
    @DisplayName("재현: '직접 확인'하라는 알림에 근거 기사 링크가 있고, 제목의 꺾쇠·& 는 글자로 보낸다 — 악재 경보도 같다")
    void alertMessagesCarryTheArticleAndEscapeIt() {
        StockCatalyst c = StockCatalyst.builder().stockCode("036530").stockName("S&T홀딩스")
                .catalystDate(LocalDate.now()).catalystType(CatalystType.ORDER_WIN).direction(Direction.POSITIVE)
                .headline("<특징주>S&T홀딩스, 대형 수주").summary("R&D 계약 <1조")
                .newsLink("https://n.news.naver.com/mnews/article/293/0000094951?sid=101&x=1").build();

        for (String msg : List.of(StockCatalystService.buildAlertMessage(c),
                CatalystRiskAlertService.buildTargetAlertMessage(c, c.getNewsLink(), true))) {
            assertThat(msg)
                    .contains("🔗 https://n.news.naver.com/mnews/article/293/0000094951?sid=101&amp;x=1")
                    .contains("&lt;특징주&gt;S&amp;T홀딩스, 대형 수주").contains("R&amp;D 계약 &lt;1조")
                    .contains("<b>S&amp;T홀딩스</b> (036530)");
        }
    }

    @Test
    @DisplayName("§4c — 링크를 모르면 링크 줄이 없다")
    void alertWithoutLink() {
        assertThat(StockCatalystService.buildAlertMessage(StockCatalyst.builder().stockCode("005930")
                .catalystDate(LocalDate.now()).catalystType(CatalystType.OTHER).direction(Direction.NEGATIVE)
                .headline("제목").build())).doesNotContain("🔗").doesNotContain("null");
    }

    @Test
    @DisplayName("알림 메시지 — 종목/유형 라벨/요약/면책 문구 포함 (HTML 포맷)")
    void buildAlertMessage_format() {
        String msg = StockCatalystService.buildAlertMessage(StockCatalyst.builder()
                .stockCode("005930").stockName("삼성전자")
                .catalystDate(LocalDate.now())
                .catalystType(CatalystType.ORDER_WIN)
                .direction(Direction.POSITIVE)
                .headline("삼성전자 2조원 수주")
                .summary("대형 공급계약 체결")
                .build());

        assertThat(msg).contains("재료 포착 (호재)");
        assertThat(msg).contains("<b>삼성전자</b> (005930)");
        assertThat(msg).contains("유형: <b>수주</b>");
        assertThat(msg).contains("대형 공급계약 체결");
        assertThat(msg).contains("산식 미반영");
    }

    // ================================================================
    // 관심/보유 악재 조기경보 훅 (2026-07-07) — 대상 악재는 전용 경보, 일반 악재 알림 이중 발송 방지
    // ================================================================

    @Test
    @DisplayName("악재 훅: 대상(관심/보유) 악재 → 전용 경보 처리 + 일반 리스크 알림 억제(이중 발송 방지)")
    void negativeHook_targetSuppressesGenericRiskAlert() {
        setupFreshClassification(
                "{\"type\":\"LITIGATION\",\"direction\":\"NEGATIVE\",\"headline\":\"소송 피소\",\"summary\":\"대규모 손배소\"}");
        when(riskAlertProvider.getIfAvailable()).thenReturn(riskAlert);
        when(riskAlert.onCatalystSaved(any(StockCatalyst.class), any())).thenReturn(true);   // 대상 악재 → 처리됨

        service().getCatalyst("005930", "삼성전자");

        verify(riskAlert).onCatalystSaved(any(StockCatalyst.class), any());
        verifyNoInteractions(telegram);   // 일반 악재 알림(리스크 채널) 생략 — 전용 경보가 담당
    }

    @Test
    @DisplayName("악재 훅: 비대상(false) → 기존 일반 악재 알림(리스크 채널) 그대로")
    void negativeHook_nonTargetKeepsGenericAlert() {
        setupFreshClassification(
                "{\"type\":\"LITIGATION\",\"direction\":\"NEGATIVE\",\"headline\":\"소송 피소\",\"summary\":\"대규모 손배소\"}");
        when(riskAlertProvider.getIfAvailable()).thenReturn(riskAlert);
        when(riskAlert.onCatalystSaved(any(StockCatalyst.class), any())).thenReturn(false);   // 관심/보유 아님
        when(telegramProvider.getIfAvailable()).thenReturn(telegram);

        service().getCatalyst("005930", "삼성전자");

        verify(telegram).sendRisk(contains("악재"));   // 기존 동작 보존
    }

    @Test
    @DisplayName("악재 훅: 워밍 배치(notify=false)에서도 발동 — 08:00 워밍이 밤사이 악재 선제 포착")
    void negativeHook_firesInWarmingBatch() {
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naver.searchStockNews("삼성전자")).thenReturn(List.of(NewsItem.builder().pubDate(RECENT).title("소송 피소").build()));
        when(gemini.chat(anyString())).thenReturn(
                "[{\"code\":\"005930\",\"type\":\"LITIGATION\",\"direction\":\"NEGATIVE\",\"headline\":\"소송 피소\",\"summary\":\"손배소\"}]");
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));
        when(riskAlertProvider.getIfAvailable()).thenReturn(riskAlert);
        when(riskAlert.onCatalystSaved(any(StockCatalyst.class), any())).thenReturn(true);

        service().classifyBatch(List.of(new StockRef("005930", "삼성전자")));   // notify=false(워밍)

        verify(riskAlert).onCatalystSaved(any(StockCatalyst.class), any());   // 훅은 notify 무관 발동
        verifyNoInteractions(telegram);                                        // 일반 알림은 여전히 억제
    }

    @Test
    @DisplayName("언론이 쓰는 이름의 시세 속보도 거른다 — '네이버 21만원, 1.2% 상승'은 NAVER 의 재료가 아니다(2026-12-30)")
    void pressNameBulletinsAreNotAsked() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(naver.searchStockNews("NAVER")).thenReturn(List.of(
                NewsItem.builder().pubDate(RECENT).title("네이버 21만4000원, 1.20% 상승 마감").build(),
                NewsItem.builder().pubDate(RECENT).title("NAVER 21만4000원, 1.20% 상승 마감").build()));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

        assertThat(service().getCatalyst("035420", "NAVER").getCatalystType()).isEqualTo(CatalystType.NONE);
        verifyNoInteractions(gemini);
    }

    @Test
    @DisplayName("resolveNewsLink — headline 일치 뉴스 링크 우선, 없으면 첫 뉴스, 전부 없으면 null(§4c)")
    void resolveNewsLink_matchesHeadlineThenFirst() {
        List<NewsItem> news = List.of(
                NewsItem.builder().title("첫 뉴스").link("http://n/1").build(),
                NewsItem.builder().title("소송 피소").link("http://n/2").build());

        assertThat(StockCatalystService.resolveNewsLink("소송 피소", news)).isEqualTo("http://n/2");
        assertThat(StockCatalystService.resolveNewsLink("매칭 안 됨", news)).isEqualTo("http://n/1");
        // 모델이 옮겨 적으며 번호를 붙이거나 따옴표·말줄임표를 바꿔도 그 기사의 링크다(2026-12-30)
        List<NewsItem> cut = List.of(NewsItem.builder().title("SK하이닉스, 새 공장 착공").link("http://n/1").build(),
                NewsItem.builder().title("미 국방부, 중국 CXMT '군사기업' 명단서 제외… 마이크론·SK하이닉스 주...").link("http://n/2").build());
        assertThat(StockCatalystService.resolveNewsLink("2. 미 국방부, 중국 CXMT ‘군사기업’ 명단서 제외… 마이크론·SK하이닉스 주", cut)).isEqualTo("http://n/2");
        assertThat(StockCatalystService.resolveNewsLink("SK하이닉스", cut)).as("너무 짧으면 짐작하지 않는다").isEqualTo("http://n/1");
        assertThat(StockCatalystService.resolveNewsLink(null, news)).isEqualTo("http://n/1");
        assertThat(StockCatalystService.resolveNewsLink("소송", List.of())).isNull();
        assertThat(StockCatalystService.resolveNewsLink("소송", null)).isNull();
        // link 없으면 originalLink 폴백, 둘 다 없으면 null
        assertThat(StockCatalystService.resolveNewsLink(null,
                List.of(NewsItem.builder().title("t").originalLink("http://orig").build()))).isEqualTo("http://orig");
        assertThat(StockCatalystService.resolveNewsLink(null,
                List.of(NewsItem.builder().title("t").build()))).isNull();
    }

    // ================================================================
    // V53 newsLink 영속화 (2026-08-20) — 근거 기사 링크를 배지/이력에서 확인 가능하게 저장
    // ================================================================

    @Test
    @DisplayName("newsLink 영속화 — 단건: headline 일치 뉴스의 링크가 엔티티에 저장된다")
    void getCatalyst_persistsNewsLink() {
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(naver.searchStockNews("삼성전자")).thenReturn(List.of(
                NewsItem.builder().pubDate(RECENT).title("다른 뉴스").link("http://n/1").build(),
                NewsItem.builder().pubDate(RECENT).title("대형 수주").link("http://n/2").build()));
        when(gemini.chat(anyString())).thenReturn(
                "{\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\",\"headline\":\"대형 수주\",\"summary\":\"2조원 계약\"}");
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        StockCatalyst saved = service().getCatalyst("005930", "삼성전자");

        assertThat(saved.getNewsLink()).isEqualTo("http://n/2");   // headline 일치 뉴스 우선
    }

    @Test
    @DisplayName("newsLink 영속화 — 배치: 종목별 뉴스 링크 저장, 뉴스 0건(NONE)은 null(§4c)")
    void classifyBatch_persistsNewsLink() {
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naver.searchStockNews("삼성전자")).thenReturn(List.of(
                NewsItem.builder().pubDate(RECENT).title("삼성전자 수주").link("http://n/samsung").build()));
        when(naver.searchStockNews("뉴스없는종목")).thenReturn(List.of());
        when(gemini.chat(anyString())).thenReturn(
                "[{\"code\":\"005930\",\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\",\"headline\":\"삼성전자 수주\",\"summary\":\"계약\"}]");
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        service().classifyBatch(List.of(
                new StockRef("005930", "삼성전자"), new StockRef("999999", "뉴스없는종목")));

        var captor = org.mockito.ArgumentCaptor.forClass(StockCatalyst.class);
        verify(repository, times(2)).save(captor.capture());
        var byCode = captor.getAllValues().stream()
                .collect(java.util.stream.Collectors.toMap(StockCatalyst::getStockCode, c -> c));
        assertThat(byCode.get("005930").getNewsLink()).isEqualTo("http://n/samsung");
        assertThat(byCode.get("999999").getNewsLink()).isNull();   // NONE 행은 링크 없음
    }

    // ================================================================
    // P2-CAT1 배치 분류 — N종목 1콜(RPM 실질↓) + 개별 폴백
    // ================================================================

    @Test
    @DisplayName("배치 프롬프트 — code= 키·종목명·뉴스 제목·JSON 배열 지시 포함")
    void buildBatchPrompt_containsCodesAndArrayFormat() {
        var pending = new LinkedHashMap<String, StockNews>();
        pending.put("005930", new StockNews("삼성전자", List.of(NewsItem.builder().title("삼성전자 수주").build())));
        pending.put("000660", new StockNews("SK하이닉스", List.of(NewsItem.builder().title("하이닉스 실적").build())));

        String p = StockCatalystService.buildBatchPrompt(pending);

        assertThat(p).contains("code=005930").contains("code=000660");
        assertThat(p).contains("삼성전자").contains("삼성전자 수주").contains("SK하이닉스");
        assertThat(p).contains("JSON 배열").contains("\"code\"");
    }

    @Test
    @DisplayName("배치 파싱 — 유효 원소만 저장, 실패 원소는 스킵(개별 폴백), NONE→direction NONE")
    void parseBatchResponse_partialFallback() {
        Set<String> req = Set.of("005930", "000660", "035420");
        String resp = "[{\"code\":\"005930\",\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\",\"headline\":\"수주\",\"summary\":\"계약\"},"
                + "{\"code\":\"000660\",\"type\":\"BADTYPE\",\"direction\":\"POSITIVE\"},"   // 파싱 실패 → 스킵
                + "{\"code\":\"035420\",\"type\":\"NONE\",\"direction\":\"NEUTRAL\",\"headline\":\"\",\"summary\":\"\"}]";

        var m = StockCatalystService.parseBatchResponse(resp, req);

        assertThat(m).containsOnlyKeys("005930", "035420");   // 000660 은 실패 → 미저장(재시도)
        assertThat(m.get("005930").type()).isEqualTo(CatalystType.ORDER_WIN);
        assertThat(m.get("035420").type()).isEqualTo(CatalystType.NONE);
        assertThat(m.get("035420").direction()).isEqualTo(Direction.NONE);   // NONE → direction 강제 NONE
    }

    @Test
    @DisplayName("배치 파싱 — 미요청 code 무시 / 중복 code 첫 것만 / 배열 아님·null → 빈 맵(전원 재시도)")
    void parseBatchResponse_defensive() {
        // 미요청 code
        assertThat(StockCatalystService.parseBatchResponse(
                "[{\"code\":\"999999\",\"type\":\"EARNINGS\",\"direction\":\"POSITIVE\"}]", Set.of("005930"))).isEmpty();
        // 중복 code → 첫 것만
        var dup = StockCatalystService.parseBatchResponse(
                "[{\"code\":\"005930\",\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\"},"
                + "{\"code\":\"005930\",\"type\":\"EARNINGS\",\"direction\":\"NEGATIVE\"}]", Set.of("005930"));
        assertThat(dup).hasSize(1);
        assertThat(dup.get("005930").type()).isEqualTo(CatalystType.ORDER_WIN);
        // 배열 아님 / null
        assertThat(StockCatalystService.parseBatchResponse("죄송합니다. JSON 아님.", Set.of("005930"))).isEmpty();
        assertThat(StockCatalystService.parseBatchResponse(null, Set.of("005930"))).isEmpty();
    }

    @Test
    @DisplayName("classifyBatch — 2종목이 Gemini 1콜(RPM 1/N) + 종목별 저장, 뉴스 0건은 개별 NONE")
    void classifyBatch_oneGeminiCallPerBatch() {
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naver.searchStockNews("삼성전자")).thenReturn(List.of(NewsItem.builder().pubDate(RECENT).title("삼성전자 수주").build()));
        when(naver.searchStockNews("SK하이닉스")).thenReturn(List.of(NewsItem.builder().pubDate(RECENT).title("하이닉스 실적").build()));
        when(naver.searchStockNews("뉴스없는종목")).thenReturn(List.of());   // 뉴스 0건 → 개별 NONE
        when(gemini.chat(anyString())).thenReturn(
                "[{\"code\":\"005930\",\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\",\"headline\":\"수주\",\"summary\":\"계약\"},"
                + "{\"code\":\"000660\",\"type\":\"EARNINGS\",\"direction\":\"POSITIVE\",\"headline\":\"실적\",\"summary\":\"호실적\"}]");
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        int saved = service().classifyBatch(List.of(
                new StockRef("005930", "삼성전자"),
                new StockRef("000660", "SK하이닉스"),
                new StockRef("999999", "뉴스없는종목")));

        assertThat(saved).isEqualTo(2);                       // 뉴스 있는 2종목 분류 저장
        verify(gemini, times(1)).chat(anyString());           // ★ 2종목 = Gemini 1콜 (RPM 1/N)
        verify(repository, times(3)).save(any(StockCatalyst.class));   // 분류 2 + NONE 1
    }

    @Test
    @DisplayName("getCatalyst 는 @Transactional 없음 — 느린 외부 I/O(Gemini rate 대기)를 DB 커넥션 쥔 채 실행 방지(풀 소진)")
    void getCatalyst_mustNotBeTransactional() throws Exception {
        var method = StockCatalystService.class.getMethod("getCatalyst", String.class, String.class);
        // 메서드/클래스 어디에도 @Transactional 없어야(있으면 외부 I/O 동안 커넥션 홀드 → 풀 소진 위험)
        assertThat(method.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
        assertThat(StockCatalystService.class.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isFalse();
    }

    @Test
    @DisplayName("classifyBatch(워밍) — 유의미 재료여도 텔레그램 알림 억제 (온디맨드 단건만 알림)")
    void classifyBatch_warmingSuppressesAlerts() {
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(true);
        when(repository.findByStockCodeAndCatalystDate(anyString(), any(LocalDate.class))).thenReturn(Optional.empty());
        when(naver.searchStockNews("삼성전자")).thenReturn(List.of(NewsItem.builder().pubDate(RECENT).title("삼성전자 수주").build()));
        when(gemini.chat(anyString())).thenReturn(
                "[{\"code\":\"005930\",\"type\":\"ORDER_WIN\",\"direction\":\"POSITIVE\",\"headline\":\"수주\",\"summary\":\"계약\"}]");
        when(repository.save(any(StockCatalyst.class))).thenAnswer(inv -> inv.getArgument(0));

        int saved = service().classifyBatch(List.of(new StockRef("005930", "삼성전자")));   // notify 기본 false(워밍)

        assertThat(saved).isEqualTo(1);
        verifyNoInteractions(telegram);              // 워밍은 알림 안 함
        verify(telegramProvider, never()).getIfAvailable();
    }

    @Test
    @DisplayName("classifyBatch — 뉴스 소스 미가용(§4c) → 0건 저장·Gemini 미호출")
    void classifyBatch_sourceUnavailable() {
        when(naverProvider.getIfAvailable()).thenReturn(naver);
        when(geminiProvider.getIfAvailable()).thenReturn(gemini);
        when(naver.isAvailable()).thenReturn(false);

        int saved = service().classifyBatch(List.of(new StockRef("005930", "삼성전자")));

        assertThat(saved).isZero();
        verify(repository, never()).save(any(StockCatalyst.class));
        verify(gemini, never()).chat(anyString());
    }
}
