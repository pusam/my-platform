package com.myplatform.backend.service;

import com.myplatform.backend.config.SectorStockConfig;
import com.myplatform.backend.entity.StockPriceHistory;
import com.myplatform.backend.repository.NewsSummaryRepository;
import com.myplatform.backend.repository.StockPriceHistoryRepository;
import com.myplatform.backend.repository.StockPriceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * '함께 움직이는 종목'은 두 종목끼리의 날짜로 잰다(2026-12-28).
 *
 * <p>재현: 섹터의 <b>모든</b> 종목에 있는 날만 썼다 — 일봉이 적은 종목 하나 때문에 화면의 '최근 60일'이 실제로는 중앙값 34일이었고
 * (섹터 종목 156개 중 117개가 40일 미만), 28개는 카드가 아예 비었다.
 */
class QuantTaRelatedStocksTest {

    private static final LocalDate TODAY = LocalDate.now();

    /** 하루 등락률 목록 → 일봉. 마지막 값이 어제다. */
    private static List<StockPriceHistory> bars(String code, double[] returns) {
        List<StockPriceHistory> out = new ArrayList<>();
        double price = 10_000;
        for (int i = 0; i < returns.length; i++) {
            price *= 1 + returns[i];
            StockPriceHistory h = new StockPriceHistory();
            h.setStockCode(code);
            h.setStockName("종목" + code);
            h.setTradeDate(TODAY.minusDays(returns.length - i));
            h.setClosePrice(BigDecimal.valueOf(price));
            out.add(h);
        }
        return out;
    }

    private static double[] random(long seed, int n) {
        Random r = new Random(seed);
        return r.doubles(n, -0.03, 0.03).toArray();
    }

    private static List<QuantTaService.RelatedStockDto> related(List<List<StockPriceHistory>> histories) {
        SectorStockConfig sectors = mock(SectorStockConfig.class);
        when(sectors.getAllSectors()).thenReturn(List.of(new SectorStockConfig.SectorInfo("S", "섹터", "#000",
                histories.stream().map(h -> h.get(0).getStockCode()).toList())));
        StockPriceHistoryRepository repo = mock(StockPriceHistoryRepository.class);
        when(repo.findByStockCodesSince(anyList(), any())).thenReturn(histories.stream().flatMap(List::stream).toList());
        StockMasterService master = mock(StockMasterService.class);
        when(master.getNameOrDefault(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));
        return new QuantTaService(repo, mock(StockPriceRepository.class), mock(TechnicalIndicatorService.class),
                mock(StockAnalysisService.class), sectors, master, mock(StockPriceService.class), mock(NewsSummaryRepository.class))
                .getRelatedStocks("000001", 5);
    }

    @Test
    @DisplayName("재현: 일봉이 12개뿐인 종목이 섹터에 있어도 나머지는 두 종목이 함께 있는 60일로 잰다")
    void oneSparseStockDoesNotShrinkEveryone() {
        double[] a = random(1, 61);
        double[] b = a.clone();
        for (int i = 50; i < 61; i++) b[i] = -a[i];   // 최근 11일만 반대로 — 12일로 재면 상관 −1

        List<QuantTaService.RelatedStockDto> found = related(List.of(bars("000001", a), bars("000002", b), bars("000003", random(3, 12))));

        assertThat(found).extracting(QuantTaService.RelatedStockDto::stockCode).containsExactly("000002");
        assertThat(found.get(0).days()).isEqualTo(60);
        assertThat(found.get(0).correlation().doubleValue()).isBetween(0.5, 0.9);
    }

    @Test
    @DisplayName("함께 있는 날이 40일이 안 되는 쌍은 보이지 않는다")
    void tooFewSharedDaysAreNotShown() {
        double[] a = random(1, 61);
        double[] tail = java.util.Arrays.copyOfRange(a, 31, 61);   // 완전히 같이 움직였지만 30일뿐

        assertThat(related(List.of(bars("000001", a), bars("000002", tail)))).isEmpty();
    }
}
