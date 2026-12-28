package com.myplatform.backend.service;

import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;

/** 보내면 닿는 텔레그램 목 — {@code deliver…} 가 true 다(닿지 않는 경우는 시험이 따로 false 로 바꾼다). */
final class TelegramMocks {

    private TelegramMocks() {}

    static TelegramNotificationService delivering() {
        return mock(TelegramNotificationService.class,
                call -> call.getMethod().getReturnType() == boolean.class ? Boolean.TRUE : RETURNS_DEFAULTS.answer(call));
    }
}
