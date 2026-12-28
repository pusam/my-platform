package com.myplatform.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.myplatform.backend.service.DividendSchedule.Event;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 배당 일정 읽기와 '언제까지 사야 하나'(2026-12-29) — 표시 전용. 칸 이름은 KIS 공식 샘플 그대로, 값은 지어낸 것이다. */
class DividendScheduleTest {

    private static final MarketCalendarService CALENDAR = new MarketCalendarService();

    private static JsonNode rows(String json) throws Exception {
        return new ObjectMapper().readTree(json);
    }

    private static Event event(String recordDate, String cash) {
        return new Event(LocalDate.parse(recordDate), new BigDecimal(cash), null);
    }

    @Test
    @DisplayName("금액이 있는 그 종목의 줄만 기준일 순으로 읽는다 — 0원·빈칸은 '미정'인지 '없음'인지 몰라 담지 않는다")
    void readsOnlyRowsWithAnAmount() throws Exception {
        List<Event> events = DividendSchedule.parse("003800", rows("""
                [{"record_date":"20270226","sht_cd":"003800","divi_kind":"결산","per_sto_divi_amt":"        1200","divi_pay_dt":"2027/04/16"},
                 {"record_date":"20260630","sht_cd":"003800","divi_kind":"중간","per_sto_divi_amt":"500.00","divi_pay_dt":""},
                 {"record_date":"20261231","sht_cd":"003800","divi_kind":"결산","per_sto_divi_amt":"0","divi_pay_dt":""},
                 {"record_date":"20261231","sht_cd":"003800","divi_kind":"결산","per_sto_divi_amt":"","divi_pay_dt":""},
                 {"record_date":"","sht_cd":"003800","per_sto_divi_amt":"900"},
                 {"record_date":"20270226","sht_cd":"003805","divi_kind":"결산","per_sto_divi_amt":"1250","divi_pay_dt":""}]"""));

        assertThat(events).extracting(Event::recordDate).containsExactly(LocalDate.of(2026, 6, 30), LocalDate.of(2027, 2, 26));
        assertThat(events.get(1).cashPerShare()).isEqualByComparingTo("1200");
        assertThat(events.get(1).payDate()).isEqualTo(LocalDate.of(2027, 4, 16));
        assertThat(events.get(0).payDate()).isNull();
    }

    @Test
    @DisplayName("기준일 이틀 전 거래일까지 사야 한다 — 토요일·연휴가 낀 기준일은 그 앞 거래일부터 센다")
    void lastDayToBuyCountsSettlement() {
        assertThat(CALENDAR.lastDayToBuyFor(LocalDate.of(2027, 2, 26))).as("금요일").isEqualTo(LocalDate.of(2027, 2, 24));
        assertThat(CALENDAR.lastDayToBuyFor(LocalDate.of(2027, 2, 27))).as("토요일이면 금요일 기준").isEqualTo(LocalDate.of(2027, 2, 24));
        assertThat(CALENDAR.lastDayToBuyFor(LocalDate.of(2026, 12, 31))).as("연말 배당락일(12/29)의 전날").isEqualTo(LocalDate.of(2026, 12, 28));
        assertThat(CALENDAR.lastDayToBuyFor(LocalDate.of(2027, 3, 2))).as("삼일절 연휴를 건넌다").isEqualTo(LocalDate.of(2027, 2, 25));
    }

    @Test
    @DisplayName("오늘 사도 받을 수 있는 가장 가까운 배당 — 사야 할 날이 지났으면 다음 것, 없으면 null")
    void picksTheNearestStillReachable() {
        List<Event> events = List.of(event("2026-06-30", "500"), event("2027-02-26", "1200"), event("2027-04-30", "300"));

        DividendSchedule.Upcoming u = DividendSchedule.next(events, LocalDate.of(2027, 2, 24), CALENDAR);
        assertThat(u.recordDate()).isEqualTo(LocalDate.of(2027, 2, 26));
        assertThat(u.buyBy()).isEqualTo(LocalDate.of(2027, 2, 24));
        assertThat(u.cashPerShare()).isEqualByComparingTo("1200");

        assertThat(DividendSchedule.next(events, LocalDate.of(2027, 2, 25), CALENDAR).recordDate()).isEqualTo(LocalDate.of(2027, 4, 30));
        assertThat(DividendSchedule.next(events, LocalDate.of(2027, 5, 1), CALENDAR)).isNull();
        assertThat(DividendSchedule.next(null, LocalDate.of(2027, 5, 1), CALENDAR)).as("아직 받지 못했다").isNull();
    }
}
