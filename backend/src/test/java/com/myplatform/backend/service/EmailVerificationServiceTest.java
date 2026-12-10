package com.myplatform.backend.service;

import com.myplatform.backend.entity.EmailVerificationToken;
import com.myplatform.backend.repository.EmailVerificationTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 가입 이메일 인증번호 — 틀린 횟수와 발송 횟수를 센다 (2026-12-10).
 * 재현: 6자리 번호를 몇 번 틀려도 세지 않았고, 같은 주소로 몇 번이든 메일을 보낼 수 있었다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EmailVerificationServiceTest {

    @Mock private EmailVerificationTokenRepository tokenRepository;
    @Mock private EmailService emailService;

    private EmailVerificationService service;

    @BeforeEach
    void setUp() {
        service = new EmailVerificationService(tokenRepository, emailService);
    }

    private EmailVerificationToken tokenOf(String email, String code) {
        EmailVerificationToken token = new EmailVerificationToken();
        token.setEmail(email);
        token.setToken(code);
        token.setVerified(false);
        token.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        return token;
    }

    private EmailVerificationToken stubCode(String email, String code) {
        EmailVerificationToken token = tokenOf(email, code);
        when(tokenRepository.findByEmailAndTokenAndVerifiedFalseAndExpiresAtAfter(
                eq(email), any(), any(LocalDateTime.class)))
                .thenReturn(Optional.empty());
        when(tokenRepository.findByEmailAndTokenAndVerifiedFalseAndExpiresAtAfter(
                eq(email), eq(code), any(LocalDateTime.class)))
                .thenReturn(Optional.of(token));
        return token;
    }

    @Test
    @DisplayName("맞는 번호 → 인증 완료로 바꾸고 30분 창을 준다")
    void rightCodeVerifies() {
        EmailVerificationToken token = stubCode("a@b.com", "123456");

        assertThat(service.verifyToken("a@b.com", "123456")).isTrue();

        assertThat(token.getVerified()).isTrue();
        assertThat(token.getExpiresAt()).isAfter(LocalDateTime.now().plusMinutes(25));
        verify(tokenRepository).save(token);
    }

    @Test
    @DisplayName("5번 틀리면 그 뒤에는 맞는 번호도 받지 않는다")
    void fiveWrongCodesBlockTheRightOne() {
        EmailVerificationToken token = stubCode("a@b.com", "123456");

        for (int i = 0; i < 5; i++) {
            assertThat(service.verifyToken("a@b.com", String.format("%06d", i))).isFalse();
        }

        assertThat(service.verifyToken("a@b.com", "123456")).isFalse();
        assertThat(token.getVerified()).isFalse();
        verify(tokenRepository, never()).save(any());
    }

    @Test
    @DisplayName("4번 틀린 뒤 맞는 번호는 받는다")
    void fourWrongThenRight() {
        stubCode("a@b.com", "123456");

        for (int i = 0; i < 4; i++) service.verifyToken("a@b.com", String.format("%06d", i));

        assertThat(service.verifyToken("a@b.com", "123456")).isTrue();
    }

    @Test
    @DisplayName("새 번호를 받으면 틀린 횟수를 처음부터 다시 센다")
    void newCodeStartsTheCountAgain() {
        stubCode("a@b.com", "123456");
        for (int i = 0; i < 5; i++) service.verifyToken("a@b.com", String.format("%06d", i));
        assertThat(service.verifyToken("a@b.com", "123456")).isFalse();

        service.sendVerificationToken("a@b.com");

        assertThat(service.verifyToken("a@b.com", "123456")).isTrue();
    }

    @Test
    @DisplayName("주소의 대소문자·악센트만 바꿔서는 새로 셀 수 없다 — 저장된 주소와 글자가 같아야 맞는 번호다")
    void addressVariantsNeverMatch() {
        // DB 비교는 대소문자·악센트를 가리지 않아 변형 주소로도 같은 행이 나온다
        EmailVerificationToken token = tokenOf("a@b.com", "123456");
        when(tokenRepository.findByEmailAndTokenAndVerifiedFalseAndExpiresAtAfter(
                any(), eq("123456"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(token));

        assertThat(service.verifyToken("A@b.com", "123456")).isFalse();
        assertThat(service.verifyToken("á@b.com", "123456")).isFalse();
        assertThat(token.getVerified()).isFalse();
    }

    @Test
    @DisplayName("같은 주소로 인증번호는 한 시간에 5번까지만 보낸다 — 대소문자·앞뒤 공백이 달라도 같은 주소")
    void sendIsCappedPerAddress() {
        service.sendVerificationToken("a@b.com");
        service.sendVerificationToken("A@B.com");
        service.sendVerificationToken(" a@b.com ");
        service.sendVerificationToken("a@b.com");
        service.sendVerificationToken("a@b.com");

        assertThatThrownBy(() -> service.sendVerificationToken("a@b.com"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("너무 많");
        verify(emailService, times(5)).sendVerificationEmail(any(), any());
    }

    @Test
    @DisplayName("다른 주소는 따로 센다")
    void otherAddressHasItsOwnCap() {
        for (int i = 0; i < 5; i++) service.sendVerificationToken("a@b.com");

        service.sendVerificationToken("c@d.com");

        verify(emailService, times(1)).sendVerificationEmail(eq("c@d.com"), any());
    }
}
