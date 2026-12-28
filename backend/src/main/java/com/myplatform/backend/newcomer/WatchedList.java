package com.myplatform.backend.newcomer;

import java.util.List;

/**
 * 아침 '새로 든 종목' 알림({@link NewcomerAlertService}, 08:30)이 지켜보는 목록 하나(2026-12-28).
 *
 * <p>주도주처럼 바깥에서 참조하면 안 되는 목록은 그 패키지가 이것을 구현해 스스로 내어 준다. 알림에 나오는 순서는 {@code @Order}.
 */
public interface WatchedList {

    /** 기억의 열쇠 — 바꾸면 그 목록은 처음부터 다시 센다. */
    String key();

    /** 알림에 적는 이름. */
    String title();

    /** 지금 목록(순위 순). 읽지 못했으면 예외를 던진다 — 빈 목록과 다르다. */
    List<Stock> stocks();

    /** 하루 거래가 적은지 물을 것인가 — 거래대금으로 뽑은 목록은 물을 까닭이 없다. */
    default boolean checksTrading() {
        return true;
    }

    /** 종목 하나. {@code detail} 은 그 목록에 든 근거 한 줄(순위·지표) — 모르는 값은 적지 않는다. */
    record Stock(String code, String name, String detail) {}
}
