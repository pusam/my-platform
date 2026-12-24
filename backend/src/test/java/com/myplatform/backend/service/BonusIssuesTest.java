package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 무상증자 일정 규칙(2026-12-24) — 응답 모양은 KIS 문서의 예시 그대로(수량 앞 공백·상장일 빈칸·{@code 2024/04/02} 꼴 날짜).
 */
class BonusIssuesTest {

    private static final LocalDate RIGHT = LocalDate.of(2026, 12, 14);
    private static final LocalDate LIST = LocalDate.of(2027, 1, 6);

    private static BonusIssues.Parsed parse(String... rows) throws Exception {
        return BonusIssues.parse(new ObjectMapper().readTree("[" + String.join(",", rows) + "]"));
    }

    private static String row(String code, String recordDate, String rightDate, String listDate, String rate, String total, String added) {
        return "{\"record_date\":\"" + recordDate + "\",\"sht_cd\":\"" + code + "\",\"isin_name\":\"회사\",\"fix_rate\":\"" + rate
                + "\",\"odd_rec_price\":\"000029850\",\"right_dt\":\"" + rightDate + "\",\"odd_pay_dt\":\"2024/03/29 ~ 2024/03/29\","
                + "\"list_date\":\"" + listDate + "\",\"tot_issue_stk_qty\":\"" + total + "\",\"issue_stk_qty\":\"" + added
                + "\",\"stk_kind\":\"01\"}";
    }

    private static BonusIssues.Event spigen() {
        return new BonusIssues.Event("192440", LocalDate.of(2026, 12, 15), RIGHT, LIST, 6_216_238L, 12_027_000L);
    }

    @Test
    @DisplayName("문서 예시(풍산홀딩스 0.5주 배정)를 그대로 읽는다 — 앞 공백 수량, 자기주식 몫이 빠진 신주 수")
    void parsesTheDocumentedRow() throws Exception {
        BonusIssues.Parsed parsed = parse(row("005810", "20240305", "20240304", "20240322", " 50.00", "     9748528", "     4668764"));

        assertThat(parsed.events()).containsExactly(new BonusIssues.Event("005810", LocalDate.of(2024, 3, 5),
                LocalDate.of(2024, 3, 4), LocalDate.of(2024, 3, 22), 9_748_528L, 4_668_764L));
        assertThat(parsed.incomplete()).isZero();
        assertThat(parsed.implausible()).isZero();
    }

    @Test
    @DisplayName("상장일이 빈칸이면 null(미정), 2024/04/02 꼴도 읽는다")
    void listingDateMayBeBlankOrSlashed() throws Exception {
        assertThat(parse(row("005810", "20240305", "20240304", "", "50.00", "9748528", "4668764")).events().get(0).listDate()).isNull();
        assertThat(parse(row("005810", "20240305", "20240304", "2024/04/02", "50.00", "9748528", "4668764")).events().get(0).listDate())
                .isEqualTo(LocalDate.of(2024, 4, 2));
    }

    @Test
    @DisplayName("종목코드·권리락일·주식 수가 없는 줄은 버리고 센다 — 비상장 회사는 권리락일이 없다")
    void incompleteRowsAreCounted() throws Exception {
        BonusIssues.Parsed parsed = parse(
                row("", "20240305", "20240304", "20240322", "50.00", "9748528", "4668764"),
                row("005810", "20240305", "", "20240322", "50.00", "9748528", "4668764"),
                row("005810", "20240305", "20240304", "20240322", "50.00", "", "4668764"),
                row("005810", "20240305", "20240304", "20240322", "50.00", "9748528", "0"));

        assertThat(parsed.events()).isEmpty();
        assertThat(parsed.incomplete()).isEqualTo(4);
    }

    @Test
    @DisplayName("신주 수가 배정율과 맞지 않으면 버리고 따로 센다 — 칸의 뜻(비율 단위·수량)이 바뀐 것이라 분모에 넣으면 안 된다")
    void rowsThatContradictTheRateAreDropped() throws Exception {
        BonusIssues.Parsed parsed = parse(
                row("005810", "20240305", "20240304", "20240322", "0.50", "9748528", "4668764"),     // 비율이 % 가 아니게 되면
                row("005820", "20240305", "20240304", "20240322", "50.00", "9748528", "14417292"));  // 신주가 아니라 발행 후 총수면

        assertThat(parsed.events()).isEmpty();
        assertThat(parsed.implausible()).isEqualTo(2);
    }

    @Test
    @DisplayName("같은 종목·기준일이 두 번 오면 한 번만 센다 — 조회 구간이 겹쳐도 신주를 두 배로 더하지 않는다")
    void duplicatesAreMerged() throws Exception {
        String once = row("005810", "20240305", "20240304", "20240322", "50.00", "9748528", "4668764");

        assertThat(parse(once, once).events()).hasSize(1);
    }

    @Test
    @DisplayName("권리락일부터 상장 전날까지만 더한다")
    void pendingFromExDateUntilTheDayBeforeListing() {
        List<BonusIssues.Event> events = List.of(spigen());

        assertThat(BonusIssues.pendingShares(events, "192440", RIGHT.minusDays(1), 5_964_230L)).isZero();
        assertThat(BonusIssues.pendingShares(events, "192440", RIGHT, 5_964_230L)).isEqualTo(12_027_000L);
        assertThat(BonusIssues.pendingShares(events, "192440", LIST.minusDays(1), 5_964_230L)).isEqualTo(12_027_000L);
        assertThat(BonusIssues.pendingShares(events, "192440", LIST, 5_964_230L)).isZero();
        assertThat(BonusIssues.pendingShares(events, "005930", RIGHT, 5_969_782_550L)).as("다른 회사").isZero();
    }

    @Test
    @DisplayName("상장일이 미정이면 권리락 뒤 60일까지만 — 끝없이 더하지 않는다")
    void withoutListingDateItExpires() {
        List<BonusIssues.Event> events = List.of(new BonusIssues.Event("192440", RIGHT.plusDays(1), RIGHT, null, 6_216_238L, 12_027_000L));

        assertThat(BonusIssues.pendingShares(events, "192440", RIGHT.plusDays(60), 5_964_230L)).isEqualTo(12_027_000L);
        assertThat(BonusIssues.pendingShares(events, "192440", RIGHT.plusDays(61), 5_964_230L)).isZero();
    }

    @Test
    @DisplayName("상장주식수에 신주가 이미 들어 있으면 더하지 않는다 — 상장이 일정보다 빨랐거나 KIS 가 먼저 반영한 경우")
    void alreadyListedSharesAreNotAddedTwice() {
        List<BonusIssues.Event> events = List.of(spigen());

        assertThat(BonusIssues.pendingShares(events, "192440", RIGHT, 18_243_238L)).isZero();
        assertThat(BonusIssues.pendingShares(events, "192440", RIGHT, 0L)).as("상장주식수를 모르면 날짜로만").isEqualTo(12_027_000L);
    }

    @Test
    @DisplayName("보통주로 물으면 같은 회사 우선주의 신주까지, 우선주로 물으면 그 코드의 신주만")
    void preferredSharesOfTheSameCompanyCountForTheCommonShare() {
        List<BonusIssues.Event> events = List.of(
                new BonusIssues.Event("005380", RIGHT, RIGHT, LIST, 1_000L, 500L),
                new BonusIssues.Event("005385", RIGHT, RIGHT, LIST, 100L, 50L));

        assertThat(BonusIssues.pendingShares(events, "005380", RIGHT, 1_000L)).isEqualTo(550L);
        assertThat(BonusIssues.pendingShares(events, "005385", RIGHT, 100L)).isEqualTo(50L);
        assertThat(BonusIssues.codesAwaitingListing(events, RIGHT)).containsExactly("005380", "005385");
        assertThat(BonusIssues.codesAwaitingListing(events, LIST)).isEmpty();
    }

    @Test
    @DisplayName("일정이 없거나 종목코드가 이상해도 0")
    void nothingToAdd() {
        assertThat(BonusIssues.pendingShares(null, "192440", RIGHT, 1L)).isZero();
        assertThat(BonusIssues.pendingShares(List.of(spigen()), null, RIGHT, 1L)).isZero();
        assertThat(BonusIssues.pendingShares(List.of(spigen()), "19244", RIGHT, 1L)).isZero();
        assertThat(BonusIssues.parse(List.<JsonNode>of()).events()).isEmpty();
    }
}
