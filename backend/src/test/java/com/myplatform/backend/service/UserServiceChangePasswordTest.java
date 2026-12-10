package com.myplatform.backend.service;

import com.myplatform.backend.dto.ChangePasswordRequest;
import com.myplatform.backend.entity.User;
import com.myplatform.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 설정 화면의 비밀번호 변경도 가입·재설정과 같은 규칙({@code PasswordPolicy})을 쓴다 (2026-12-10).
 * 재현: 변경 경로만 '4자 이상'이라, 12자 규칙으로 가입한 계정을 4자 비밀번호로 낮출 수 있었다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class UserServiceChangePasswordTest {

    @Mock private UserRepository userRepository;

    private PasswordEncoder passwordEncoder;
    private UserService service;
    private User user;

    @BeforeEach
    void setUp() {
        passwordEncoder = new BCryptPasswordEncoder();
        service = new UserService(userRepository, passwordEncoder);
        user = new User();
        user.setId(1L);
        user.setUsername("bob");
        user.setEmail("bob@example.com");
        user.setPassword(passwordEncoder.encode("OldStrong!234"));
        user.setStatus("APPROVED");
        when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
    }

    private static ChangePasswordRequest request(String current, String next) {
        ChangePasswordRequest r = new ChangePasswordRequest();
        r.setCurrentPassword(current);
        r.setNewPassword(next);
        return r;
    }

    @Test
    @DisplayName("재현: 4자 비밀번호로는 바꿀 수 없다")
    void shortPasswordIsRejected() {
        assertThatThrownBy(() -> service.changePassword("bob", request("OldStrong!234", "abcd")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("12자");

        verify(userRepository, never()).save(any());
        assertThat(passwordEncoder.matches("OldStrong!234", user.getPassword())).isTrue();
    }

    @Test
    @DisplayName("길어도 규칙(대소문자·숫자·특수문자)을 못 채우면 바꿀 수 없다")
    void weakLongPasswordIsRejected() {
        assertThatThrownBy(() -> service.changePassword("bob", request("OldStrong!234", "alllowercaseletters")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("대문자");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("아이디가 든 비밀번호는 바꿀 수 없다 — 가입 때와 같은 규칙")
    void passwordContainingUsernameIsRejected() {
        assertThatThrownBy(() -> service.changePassword("bob", request("OldStrong!234", "Bob-Strong!2345")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("아이디");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("규칙에 맞는 새 비밀번호는 저장된다")
    void strongPasswordIsSaved() {
        service.changePassword("bob", request("OldStrong!234", "NewStrong!5678"));

        verify(userRepository).save(user);
        assertThat(passwordEncoder.matches("NewStrong!5678", user.getPassword())).isTrue();
    }

    @Test
    @DisplayName("현재 비밀번호가 틀리면 종전대로 거절한다")
    void wrongCurrentPasswordIsRejected() {
        assertThatThrownBy(() -> service.changePassword("bob", request("wrong", "NewStrong!5678")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("현재 비밀번호");
        verify(userRepository, never()).save(any());
    }
}
