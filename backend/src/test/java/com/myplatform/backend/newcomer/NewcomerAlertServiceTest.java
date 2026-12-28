package com.myplatform.backend.newcomer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.myplatform.backend.entity.StockFinancialData;
import com.myplatform.backend.newcomer.WatchedList.Stock;
import com.myplatform.backend.repository.StockFinancialDataRepository;
import com.myplatform.backend.scheduler.StockAlertScheduler;
import com.myplatform.backend.service.MarketCalendarService;
import com.myplatform.backend.service.RedisCacheService;
import com.myplatform.backend.service.RiskManagementService;
import com.myplatform.backend.service.SchedulerLockService;
import com.myplatform.backend.service.TelegramNotificationService;
import com.myplatform.backend.service.ValueTradedValueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 아침 08:30 알림은 목록에 <b>새로 든 종목만</b> 보낸다(2026-12-28).
 *
 * <p>재현(12/15~12/28 운영 로그): 마법의 공식 다섯 종목(동방선기·스톤브릿지벤처스·아이스크림미디어·앤씨앤·피델릭스)과 턴어라운드 두
 * 종목(HB솔루션·큐브엔터)이 아침마다 똑같이 나갔다. 저평가·주도주 목록은 텔레그램에 없었다.
 */
class NewcomerAlertServiceTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final TelegramNotificationService telegram = mock(TelegramNotificationService.class);
    private final RiskManagementService risk = mock(RiskManagementService.class);
    private final ValueTradedValueService traded = mock(ValueTradedValueService.class);
    private final StockFinancialDataRepository financials = mock(StockFinancialDataRepository.class);
    private final RedisCacheService redis = mock(RedisCacheService.class);
    private final Map<String, Object> stored = new HashMap<>();

    private Clock clock = at(LocalDate.of(2026, 12, 29));
    private final FakeList magic = new FakeList("magic-formula", "✨ 마법의 공식 상위 5", true,
            stock("099410", "동방선기"), stock("330730", "스톤브릿지벤처스"), stock("461300", "아이스크림미디어"), stock("092600", "앤씨앤"), stock("032580", "피델릭스"));
    private final FakeList leaders = new FakeList("leaders", "👑 주도주 상위 20 (거래대금 순)", false,
            stock("000660", "SK하이닉스"), stock("005930", "삼성전자"));

    @BeforeEach
    void rememberInAMap() {
        when(telegram.deliverSignal(anyString())).thenReturn(true);
        when(redis.get(anyString(), anyString(), any(TypeReference.class))).thenAnswer(i -> stored.get(i.getArgument(0) + ":" + i.getArgument(1)));
        doAnswer(i -> stored.put(i.getArgument(0) + ":" + i.getArgument(1), i.getArgument(2)))
                .when(redis).put(anyString(), anyString(), any(), any(Duration.class));
    }

    @Test
    @DisplayName("재현: 같은 목록이면 다음 날 아침엔 보내지 않는다 — 날마다 같은 일곱 종목이 왔다")
    void sameListIsNotSentAgain() {
        StockAlertScheduler scheduler = scheduler(service(magic, leaders));

        scheduler.morningAlert();
        clock = at(LocalDate.of(2026, 12, 30));
        ReflectionTestUtils.setField(scheduler, "newcomerAlertService", service(magic, leaders));   // 밤사이 배포로 재시작했어도
        scheduler.morningAlert();

        verify(telegram, times(1)).deliverSignal(anyString());
    }

    @Test
    @DisplayName("재현: 텔레그램에 닿지 않았으면 기억하지 않는다 — 새로 든 종목은 한 번만 알리므로 그 아침에 못 보내면 영영 모른다")
    void undeliveredNewcomersAreToldTheNextMorning() {
        service(magic).sendNewcomers();
        clock = at(LocalDate.of(2026, 12, 30));
        magic.stocks = List.of(magic.stocks.get(0), stock("192440", "슈피겐코리아"));
        when(telegram.deliverSignal(anyString())).thenReturn(false);
        service(magic).sendNewcomers();

        clock = at(LocalDate.of(2027, 1, 4));
        when(telegram.deliverSignal(anyString())).thenReturn(true);
        service(magic).sendNewcomers();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(3)).deliverSignal(sent.capture());
        assertThat(sent.getAllValues().get(2)).contains("새로 든 종목").contains("슈피겐코리아").doesNotContain("동방선기");
    }

    @Test
    @DisplayName("처음 세는 목록은 지금 종목을 이름만 한 번 보인다 — 위험 공시·거래 적음은 ⚠ 로, 근거와 가격은 싣지 않는다")
    void firstRunShowsTheNamesOnce() {
        when(risk.recentRiskNote("032580", "피델릭스")).thenReturn("최근 3개월 위험 공시 6건 — 12/09 기타시장안내");
        when(traded.tradingNote("099410")).thenReturn("거래 적음 — 하루 평균 2.03억 원(최근 20거래일)");

        service(magic, leaders).sendNewcomers();

        assertThat(sentOnce())
                .contains("<b>📋 지금 목록에 있는 종목</b>\n앞으로는 새로 든 종목이 있는 날만 알립니다")
                .contains("<b>✨ 마법의 공식 상위 5</b>\n동방선기⚠, 스톤브릿지벤처스, 아이스크림미디어, 앤씨앤, 피델릭스⚠\n")
                .contains("<b>👑 주도주 상위 20 (거래대금 순)</b>\nSK하이닉스, 삼성전자\n")
                .contains("⚠ 최근 3개월 위험 공시가 있거나 하루 거래가 적은 종목")
                .doesNotContain("새로 든 종목</b>").doesNotContain("근거 ");
        verify(traded, never()).tradingNote("000660");   // 거래대금으로 뽑은 목록엔 묻지 않는다
        verify(financials, never()).findDailyRowsOf(anyCollection(), any());
    }

    @Test
    @DisplayName("새 종목이 들면 그 종목만 — 직전 거래일 시세·근거·위험 공시와 거래 적음 줄을 같이 싣는다")
    void tellsOnlyTheNewcomer() {
        service(magic, leaders).sendNewcomers();
        clock = at(LocalDate.of(2026, 12, 30));
        magic.stocks = List.of(magic.stocks.get(0), stock("192440", "슈피겐<코리아>"));
        when(financials.findDailyRowsOf(anyCollection(), any())).thenReturn(List.of(
                row("192440", LocalDate.of(2026, 12, 30), "24000"),    // 오늘 08:30 부터 쌓이는 행 — 넥스트레이드 장전 시세
                row("192440", LocalDate.of(2026, 12, 29), "23450"),
                row("192440", LocalDate.of(2026, 12, 28), "23000")));
        when(risk.recentRiskNote(eq("192440"), anyString())).thenReturn("최근 3개월 위험 공시 1건 — 12/01 유상증자결정");
        when(traded.tradingNote("192440")).thenReturn("거래 적음 — 하루 평균 3.2억 원(최근 20거래일)");

        service(magic, leaders).sendNewcomers();

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(2)).deliverSignal(text.capture());
        assertThat(text.getAllValues().get(1))
                .startsWith("<b>🆕 목록에 새로 든 종목</b>\n가격은 직전 거래일 시세 · 매수 신호가 아닙니다\n")
                .contains("""
                        <b>✨ 마법의 공식 상위 5</b>
                        • <b>슈피겐&lt;코리아&gt;</b> (192440) 23,450원
                           근거 192440
                           ⚠️ 거래 적음 — 하루 평균 3.2억 원(최근 20거래일)
                           ⚠️ 최근 3개월 위험 공시 1건 — 12/01 유상증자결정
                        """)
                .doesNotContain("동방선기").doesNotContain("주도주").doesNotContain("지금 목록");
    }

    @Test
    @DisplayName("순위 끝에서 들락날락하는 종목은 새 종목이 아니다 — 두 주 넘게 빠져 있다가 돌아와야 다시 알린다")
    void returningStockIsNotNewUntilForgotten() {
        List<Stock> full = magic.stocks;
        List<Stock> without = full.subList(0, 4);   // 피델릭스가 빠졌다
        run(LocalDate.of(2026, 12, 29), full);
        run(LocalDate.of(2026, 12, 30), without);
        run(LocalDate.of(2027, 1, 12), full);        // 14일 만에 돌아왔다
        verify(telegram, times(1)).deliverSignal(anyString());

        run(LocalDate.of(2027, 1, 13), without);
        run(LocalDate.of(2027, 1, 27), without);     // 보름 넘게 없었다
        run(LocalDate.of(2027, 1, 28), full);
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(2)).deliverSignal(text.capture());
        assertThat(text.getAllValues().get(1)).contains("<b>피델릭스</b>").doesNotContain("동방선기");
    }

    @Test
    @DisplayName("서버가 한 달 꺼져 있었어도 목록 전체가 새 종목이 되지 않는다")
    void longOutageDoesNotMakeEverythingNew() {
        run(LocalDate.of(2026, 12, 29), magic.stocks);
        run(LocalDate.of(2027, 1, 29), magic.stocks);
        verify(telegram, times(1)).deliverSignal(anyString());
    }

    @Test
    @DisplayName("목록 하나를 못 읽거나 비어 있어도 나머지는 보내고, 그 목록의 기억은 지우지 않는다")
    void oneBrokenListDoesNotSpoilTheRest() {
        service(magic, leaders).sendNewcomers();
        List<Stock> full = magic.stocks;

        clock = at(LocalDate.of(2026, 12, 30));
        magic.stocks = null;   // 읽기 실패
        leaders.stocks = List.of(stock("086790", "하나금융지주"));
        service(magic, leaders).sendNewcomers();
        verify(telegram, times(2)).deliverSignal(anyString());

        clock = at(LocalDate.of(2026, 12, 31));
        magic.stocks = List.of();   // 빈 목록 — 계산은 됐지만 견줄 것이 없다
        service(magic, leaders).sendNewcomers();
        clock = at(LocalDate.of(2027, 1, 4));
        magic.stocks = full;
        service(magic, leaders).sendNewcomers();
        verify(telegram, times(2)).deliverSignal(anyString());   // 돌아온 목록이 '새 종목'으로 나가지 않는다
    }

    @Test
    @DisplayName("Redis 가 없어도 켜져 있는 동안은 기억한다")
    void remembersWithoutRedis() {
        when(redis.get(anyString(), anyString(), any(TypeReference.class))).thenReturn(null);
        NewcomerAlertService service = service(magic);
        service.sendNewcomers();
        service.sendNewcomers();
        verify(telegram, times(1)).deliverSignal(anyString());
    }

    @Test
    @DisplayName("직전 거래일 시세를 못 읽으면 가격 없이 보낸다 — 0원이나 '-' 로 채우지 않는다")
    void missingPriceIsLeftOut() {
        run(LocalDate.of(2026, 12, 29), magic.stocks);
        when(financials.findDailyRowsOf(anyCollection(), any())).thenThrow(new IllegalStateException("DB"));
        List<Stock> more = new ArrayList<>(magic.stocks);
        more.add(stock("192440", "슈피겐코리아"));
        run(LocalDate.of(2026, 12, 30), more);

        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(2)).deliverSignal(text.capture());
        assertThat(text.getAllValues().get(1)).contains("• <b>슈피겐코리아</b> (192440)\n   근거 192440\n");
    }

    @Test
    @DisplayName("한꺼번에 많이 바뀌어도 텔레그램 한 통(4,096자)을 넘지 않는다 — 다섯까지 근거를 적고 나머지는 이름만")
    void staysWithinOneMessage() {
        List<NewcomerAlertService.Section> sections = new ArrayList<>();
        for (int[] list : new int[][]{{10, 1}, {20, 2}, {5, 3}, {2, 4}}) {
            List<NewcomerAlertService.Line> lines = new ArrayList<>();
            for (int i = 0; i < list[0]; i++) {
                lines.add(new NewcomerAlertService.Line("한국항공우주산업" + list[1] + i, "047810", new BigDecimal("1234500"),
                        "12위 · PER 12.3배 · PBR 0.42배 · 시가총액 12.3조",
                        List.of("거래 적음 — 하루 평균 2.03억 원(최근 20거래일)", "최근 3개월 위험 공시 3건 — 12/09 기타시장안내 (상장적격성 실질심사 대상 제외 결정)")));
            }
            sections.add(new NewcomerAlertService.Section("👑 주도주 상위 20 (거래대금 순)", lines));
        }
        String text = NewcomerAlertService.message(sections, List.of());
        assertThat(text.length()).isLessThanOrEqualTo(4096);
        assertThat(text).contains("• 그 밖에 한국항공우주산업25⚠, 한국항공우주산업26⚠").contains("⚠ 최근 3개월 위험 공시가 있거나");
    }

    // ==================== 도우미 ====================

    private void run(LocalDate day, List<Stock> stocks) {
        clock = at(day);
        magic.stocks = stocks;
        service(magic).sendNewcomers();
    }

    /** 새로 만들 때마다 재시작한 것과 같다 — 기억은 {@link #stored}(Redis)로만 이어진다. */
    private NewcomerAlertService service(WatchedList... lists) {
        return new NewcomerAlertService(Arrays.asList(lists), telegram, risk, traded, financials, redis, clock);
    }

    private StockAlertScheduler scheduler(NewcomerAlertService newcomers) {
        SchedulerLockService lock = mock(SchedulerLockService.class);
        when(lock.tryLock(anyString(), any())).thenReturn(true);
        StockAlertScheduler scheduler = new StockAlertScheduler(null, null, null, null, newcomers, null, null, null, lock, mock(MarketCalendarService.class));
        ReflectionTestUtils.setField(scheduler, "schedulerEnabled", true);
        return scheduler;
    }

    private String sentOnce() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(1)).deliverSignal(text.capture());
        return text.getValue();
    }

    private static Clock at(LocalDate day) {
        return Clock.fixed(Instant.parse(day + "T08:30:00Z").minus(Duration.ofHours(9)), KST);
    }

    private static Stock stock(String code, String name) {
        return new Stock(code, name, "근거 " + code);
    }

    private static StockFinancialData row(String code, LocalDate day, String price) {
        return StockFinancialData.builder().stockCode(code).reportDate(day).currentPrice(new BigDecimal(price)).build();
    }

    private static final class FakeList implements WatchedList {
        private final String key;
        private final String title;
        private final boolean trading;
        private List<Stock> stocks;

        private FakeList(String key, String title, boolean trading, Stock... stocks) {
            this.key = key;
            this.title = title;
            this.trading = trading;
            this.stocks = List.of(stocks);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String title() {
            return title;
        }

        @Override
        public boolean checksTrading() {
            return trading;
        }

        @Override
        public List<Stock> stocks() {
            if (stocks == null) throw new IllegalStateException("읽지 못했다");
            return stocks;
        }
    }
}
