package com.myplatform.backend.service;

import com.myplatform.backend.entity.PasswordResetToken;
import com.myplatform.backend.entity.User;
import com.myplatform.backend.repository.PasswordResetTokenRepository;
import com.myplatform.backend.repository.UserRepository;
import com.myplatform.jwtredis.service.RedisTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * PasswordResetService 단위 테스트
 *
 * 검증 포인트:
 * 1. 토큰 발송 — 사용자 존재 + 이메일 일치 시 6자리 토큰 생성 + 이메일 발송
 * 2. 토큰 발송 거부 — 존재하지 않는 아이디 / 이메일 불일치
 * 3. 토큰 검증 — 유효 토큰 통과, 만료/사용된 토큰 거부
 * 4. 토큰 검증 — 5회 연속 실패 시 토큰 강제 invalidate (브루트포스 차단)
 * 5. 비밀번호 변경 — 유효 토큰으로 새 비밀번호 저장 + 토큰 used=true
 * 6. 비밀번호 변경 거부 — 만료 토큰 / 잘못된 토큰 / 이전과 동일 비밀번호
 */
@ExtendWith(MockitoExtension.class)
@org.mockito.junit.jupiter.MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
class PasswordResetServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private PasswordResetTokenRepository tokenRepository;
    @Mock private EmailService emailService;
    @Mock private RedisTokenService redisTokenService;

    private PasswordEncoder passwordEncoder;
    private PasswordResetService service;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder();
        service = new PasswordResetService(userRepository, tokenRepository, emailService, passwordEncoder,
                redisTokenService);
    }

    /** 저장된 인증번호 행 — 실제 행은 언제나 주소·번호를 갖는다(서비스는 글자가 정확히 같은 행만 맞는 번호로 친다). */
    private PasswordResetToken tokenOf(String email, String code) {
        PasswordResetToken token = new PasswordResetToken();
        token.setEmail(email);
        token.setToken(code);
        token.setUsed(false);
        return token;
    }

    private User makeUser(String username, String email, String rawPassword) {
        User u = new User();
        u.setId(1L);
        u.setUsername(username);
        u.setEmail(email);
        u.setPassword(passwordEncoder.encode(rawPassword));
        u.setStatus("APPROVED");
        u.setFailedLoginAttempts(0);
        return u;
    }

    // ---------------------------------------------------------------
    @Nested
    @DisplayName("sendResetToken - 인증번호 발송")
    class SendResetToken {
        @Test
        @DisplayName("사용자 + 이메일 일치 → 토큰 생성 + 이메일 발송")
        void success() {
            User user = makeUser("alice", "alice@example.com", "oldpw1234");
            when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));

            service.sendResetToken("alice", "alice@example.com");

            verify(tokenRepository).deleteByEmail("alice@example.com");
            verify(tokenRepository).save(any(PasswordResetToken.class));
            verify(emailService).sendPasswordResetEmail(eq("alice@example.com"), any(String.class));
        }

        @Test
        @DisplayName("존재하지 않는 아이디 → RuntimeException")
        void unknownUser() {
            when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.sendResetToken("ghost", "x@y.com"))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("존재하지 않는 아이디");

            verify(emailService, never()).sendPasswordResetEmail(any(), any());
        }

        @Test
        @DisplayName("이메일 불일치 → RuntimeException")
        void emailMismatch() {
            User user = makeUser("alice", "alice@example.com", "oldpw1234");
            when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> service.sendResetToken("alice", "other@example.com"))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("일치하지 않");

            verify(emailService, never()).sendPasswordResetEmail(any(), any());
        }
    }

    // ---------------------------------------------------------------
    @Nested
    @DisplayName("이메일을 비운 계정 — 빈 주소끼리 '일치'로 통과하지 않는다 (2026-12-11)")
    class BlankEmailAccount {
        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {"", "   "})
        @DisplayName("빈 주소로는 인증번호를 만들지도 보내지도 않는다")
        void sendIsRefused(String blank) {
            User user = makeUser("alice", blank, "oldpw1234");
            when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> service.sendResetToken("alice", blank))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("일치하지 않");

            verify(tokenRepository, never()).save(any());
            verify(emailService, never()).sendPasswordResetEmail(any(), any());
        }

        @Test
        @DisplayName("빈 주소로 남은 인증번호가 있어도 비밀번호를 바꾸지 않는다")
        void confirmIsRefused() {
            User user = makeUser("alice", "", "oldpw1234");
            String before = user.getPassword();
            when(userRepository.findByUsername("alice")).thenReturn(Optional.of(user));
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq(""), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(tokenOf("", "123456")));

            assertThatThrownBy(() -> service.resetPassword("alice", "", "123456", "NewStrong!2345"))
                    .isInstanceOf(RuntimeException.class);

            assertThat(user.getPassword()).isEqualTo(before);
            verify(userRepository, never()).save(any());
        }
    }

    // ---------------------------------------------------------------
    @Nested
    @DisplayName("verifyToken - 인증번호 확인")
    class VerifyToken {
        @Test
        @DisplayName("유효 토큰 → true")
        void valid() {
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("a@b.com"), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(tokenOf("a@b.com", "123456")));

            assertThat(service.verifyToken("a@b.com", "123456")).isTrue();
        }

        @Test
        @DisplayName("만료/없는 토큰 → false")
        void invalid() {
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("a@b.com"), eq("999999"), any(LocalDateTime.class)))
                    .thenReturn(Optional.empty());

            assertThat(service.verifyToken("a@b.com", "999999")).isFalse();
        }

        @Test
        @DisplayName("5회 연속 실패 → 모든 토큰 강제 invalidate (브루트포스 차단)")
        void bruteForceLockout() {
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("a@b.com"), any(), any(LocalDateTime.class)))
                    .thenReturn(Optional.empty());

            for (int i = 0; i < 5; i++) {
                service.verifyToken("a@b.com", String.format("%06d", i));
            }

            // 5회째 호출에서 deleteByEmail 실행
            verify(tokenRepository, times(1)).deleteByEmail("a@b.com");
        }

        @Test
        @DisplayName("성공 시 시도 카운터 리셋")
        void successResetsCounter() {
            // 실패 3회
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("a@b.com"), eq("BAD"), any(LocalDateTime.class)))
                    .thenReturn(Optional.empty());
            for (int i = 0; i < 3; i++) service.verifyToken("a@b.com", "BAD");

            // 성공 1회 → 카운터 리셋
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("a@b.com"), eq("GOOD12"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(tokenOf("a@b.com", "GOOD12")));
            service.verifyToken("a@b.com", "GOOD12");

            // 이어서 또 실패 4번 — 누적 7회지만 리셋 됐으니 invalidate 발동 안 함
            for (int i = 0; i < 4; i++) service.verifyToken("a@b.com", "BAD");

            verify(tokenRepository, never()).deleteByEmail("a@b.com");
        }
    }

    // ---------------------------------------------------------------
    @Nested
    @DisplayName("resetPassword - 비밀번호 변경")
    class ResetPassword {
        @Test
        @DisplayName("유효 토큰 + 새 비밀번호 → 저장 + 토큰 used=true")
        void success() {
            // PasswordPolicy: 최소 12자 + 대소문자 + 숫자 + 특수문자, username/email-local 미포함
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            PasswordResetToken token = new PasswordResetToken();
            token.setEmail("bob@example.com");
            token.setToken("123456");
            token.setUsed(false);

            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(token));
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));

            service.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234");

            assertThat(token.getUsed()).isTrue();
            verify(userRepository).save(user);
            assertThat(passwordEncoder.matches("NewStrong!234", user.getPassword())).isTrue();
        }

        @Test
        @DisplayName("만료/잘못된 토큰 → 거부")
        void invalidToken() {
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    any(), any(), any(LocalDateTime.class)))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resetPassword("alice", "a@b.com", "WRONG", "newpw"))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("유효하지 않");
        }

        @Test
        @DisplayName("이전과 동일한 비밀번호 → 거부")
        void samePasswordRejected() {
            // 정책 통과하는 동일 비밀번호 (12자+대소문자+숫자+특수문자, username/email 미포함)
            String samePw = "SameStrong!234";
            User user = makeUser("bob", "bob@example.com", samePw);
            PasswordResetToken token = tokenOf("bob@example.com", "123456");

            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    any(), any(), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(token));
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));

            assertThatThrownBy(() ->
                    service.resetPassword("bob", "bob@example.com", "123456", samePw))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("이전 비밀번호");
        }
    }

    // ---------------------------------------------------------------
    /**
     * 틀린 횟수는 확인 단계와 확정 단계가 같이 센다 (2026-12-10).
     * 재현: 5번 제한이 확인 단계(verifyToken)에만 있어, 확인 단계를 건너뛰고 확정 단계(resetPassword)로 바로
     * 번호를 넣으면 몇 번을 틀려도 세지 않았다.
     */
    @Nested
    @DisplayName("틀린 횟수 제한 — 확인·확정 공통")
    class AttemptLimit {

        private void stubBob(PasswordResetToken token) {
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), any(), any(LocalDateTime.class)))
                    .thenReturn(Optional.empty());
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(token));
        }

        @Test
        @DisplayName("확정 단계에서 5번 틀리면 그 뒤에는 맞는 번호도 받지 않는다")
        void confirmCountsWrongCodes() {
            stubBob(tokenOf("bob@example.com", "123456"));

            for (int i = 0; i < 5; i++) {
                String guess = String.format("%06d", i);
                assertThatThrownBy(() -> service.resetPassword("bob", "bob@example.com", guess, "NewStrong!234"))
                        .hasMessageContaining("유효하지 않");
            }

            assertThatThrownBy(() -> service.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234"))
                    .hasMessageContaining("유효하지 않");
            assertThat(service.verifyToken("bob@example.com", "123456")).isFalse();
            verify(userRepository, never()).save(any());
        }

        @Test
        @DisplayName("확인 단계 3번 + 확정 단계 2번 = 5번 — 두 단계가 같은 횟수를 센다")
        void bothStepsShareTheCount() {
            stubBob(tokenOf("bob@example.com", "123456"));

            for (int i = 0; i < 3; i++) service.verifyToken("bob@example.com", "00000" + i);
            for (int i = 3; i < 5; i++) {
                String guess = "00000" + i;
                assertThatThrownBy(() -> service.resetPassword("bob", "bob@example.com", guess, "NewStrong!234"))
                        .hasMessageContaining("유효하지 않");
            }

            assertThatThrownBy(() -> service.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234"))
                    .hasMessageContaining("유효하지 않");
            verify(userRepository, never()).save(any());
        }

        @Test
        @DisplayName("4번까지 틀린 뒤 맞는 번호는 받는다")
        void fourWrongThenRightIsAccepted() {
            PasswordResetToken token = tokenOf("bob@example.com", "123456");
            stubBob(token);

            for (int i = 0; i < 4; i++) {
                String guess = String.format("%06d", i);
                assertThatThrownBy(() -> service.resetPassword("bob", "bob@example.com", guess, "NewStrong!234"))
                        .hasMessageContaining("유효하지 않");
            }
            service.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234");

            assertThat(token.getUsed()).isTrue();
        }

        @Test
        @DisplayName("새 번호를 받으면 틀린 횟수를 처음부터 다시 센다")
        void newCodeStartsTheCountAgain() {
            PasswordResetToken token = tokenOf("bob@example.com", "123456");
            stubBob(token);
            for (int i = 0; i < 5; i++) service.verifyToken("bob@example.com", "00000" + i);
            assertThat(service.verifyToken("bob@example.com", "123456")).isFalse();

            service.sendResetToken("bob", "bob@example.com");

            assertThat(service.verifyToken("bob@example.com", "123456")).isTrue();
        }

        @Test
        @DisplayName("주소의 대소문자만 바꿔서는 새로 셀 수 없다 — 저장된 주소와 글자가 같아야 맞는 번호다")
        void addressVariantsNeverMatch() {
            // DB 비교는 대소문자·악센트를 가리지 않아 'BOB@example.com' 으로도 같은 행이 나온다
            PasswordResetToken token = tokenOf("bob@example.com", "123456");
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    any(), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(token));

            assertThat(service.verifyToken("BOB@example.com", "123456")).isFalse();
            assertThat(service.verifyToken("bób@example.com", "123456")).isFalse();
            assertThat(service.verifyToken("bob@example.com", "123456")).isTrue();
        }

        @Test
        @DisplayName("같은 계정으로 인증번호는 한 시간에 5번까지만 보낸다")
        void sendIsCappedPerHour() {
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));

            for (int i = 0; i < 5; i++) service.sendResetToken("bob", "bob@example.com");

            assertThatThrownBy(() -> service.sendResetToken("bob", "bob@example.com"))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("너무 많");
            verify(emailService, times(5)).sendPasswordResetEmail(eq("bob@example.com"), any());
        }
    }

    // ---------------------------------------------------------------
    /**
     * 비밀번호를 재설정하면 그 계정으로 로그인해 있던 기기를 모두 끊는다 (2026-12-10).
     * 재현: 재설정 뒤에도 예전에 발급된 로그인(리프레시 토큰, 7일)이 그대로 살아 있었다 — 계정을 되찾으려고
     * 비밀번호를 바꿔도 이미 들어와 있는 쪽은 쫓겨나지 않았다.
     */
    @Nested
    @DisplayName("재설정 뒤 기존 로그인 무효화")
    class RevokeSessions {

        @Test
        @DisplayName("재설정에 성공하면 그 계정의 토큰을 전 기기에서 지운다")
        void successRevokesEverySession() {
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(tokenOf("bob@example.com", "123456")));

            service.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234");

            verify(redisTokenService).deleteToken("bob");
            verify(redisTokenService).deleteAllRefreshTokens("bob");
        }

        @Test
        @DisplayName("틀린 번호로는 아무 로그인도 끊지 않는다 — 남의 계정을 로그아웃시키는 수단이 되면 안 된다")
        void failureRevokesNothing() {
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), any(), any(LocalDateTime.class)))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resetPassword("bob", "bob@example.com", "000000", "NewStrong!234"))
                    .isInstanceOf(RuntimeException.class);

            verifyNoInteractions(redisTokenService);
        }

        @Test
        @DisplayName("토큰 저장소가 없는 구성(Redis 없음)에서도 재설정은 된다")
        void worksWithoutTokenStore() {
            PasswordResetService noRedis =
                    new PasswordResetService(userRepository, tokenRepository, emailService, passwordEncoder, null);
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            PasswordResetToken token = tokenOf("bob@example.com", "123456");
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(token));

            noRedis.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234");

            assertThat(token.getUsed()).isTrue();
        }

        @Test
        @DisplayName("토큰 저장소가 실패해도 재설정은 끝난다 — 비밀번호는 이미 바뀌었다")
        void tokenStoreFailureDoesNotUndoTheReset() {
            User user = makeUser("bob", "bob@example.com", "OldStrong!234");
            PasswordResetToken token = tokenOf("bob@example.com", "123456");
            when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
            when(tokenRepository.findByEmailAndTokenAndUsedFalseAndExpiresAtAfter(
                    eq("bob@example.com"), eq("123456"), any(LocalDateTime.class)))
                    .thenReturn(Optional.of(token));
            doThrow(new RuntimeException("redis down")).when(redisTokenService).deleteAllRefreshTokens("bob");

            service.resetPassword("bob", "bob@example.com", "123456", "NewStrong!234");

            assertThat(token.getUsed()).isTrue();
            assertThat(passwordEncoder.matches("NewStrong!234", user.getPassword())).isTrue();
        }
    }
}
