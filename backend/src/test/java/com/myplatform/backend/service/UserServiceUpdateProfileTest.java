package com.myplatform.backend.service;

import com.myplatform.backend.dto.UpdateProfileRequest;
import com.myplatform.backend.dto.UserDto;
import com.myplatform.backend.entity.User;
import com.myplatform.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 설정 화면의 프로필 저장 — 이메일을 비우면 실제로 비워진다 (2026-12-11).
 * 재현: 빈 이메일을 조용히 건너뛰고도 '저장되었습니다' 라고 답해, 지운 줄 안 주소가 그대로 남아 있었다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class UserServiceUpdateProfileTest {

    @Mock private UserRepository userRepository;
    @Mock private PasswordEncoder passwordEncoder;

    private UserService service;
    private User user;

    @BeforeEach
    void setUp() {
        service = new UserService(userRepository, passwordEncoder);
        user = account(1L, "bob", "bob@example.com");
        when(userRepository.findByUsername("bob")).thenReturn(Optional.of(user));
        when(userRepository.findByEmail(any())).thenReturn(Optional.empty());
        when(userRepository.save(any(User.class))).thenAnswer(call -> call.getArgument(0));
    }

    private static User account(Long id, String username, String email) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setName("이름");
        u.setEmail(email);
        u.setPhone("010-0000-0000");
        u.setStatus("APPROVED");
        return u;
    }

    private static UpdateProfileRequest request(String email) {
        UpdateProfileRequest r = new UpdateProfileRequest();
        r.setName("이름");
        r.setEmail(email);
        return r;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("빈 이메일로 저장하면 이메일이 비워진다 — 응답도 빈 값")
    void blankEmailIsCleared(String blank) {
        UserDto saved = service.updateProfile("bob", request(blank));

        assertThat(user.getEmail()).isEmpty();
        assertThat(saved.getEmail()).isEmpty();
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("이메일 칸을 아예 보내지 않은 요청은 이메일을 건드리지 않는다")
    void absentEmailIsKept() {
        service.updateProfile("bob", request(null));

        assertThat(user.getEmail()).isEqualTo("bob@example.com");
    }

    @Test
    @DisplayName("이미 비운 계정은 빈칸인 채로 다시 저장할 수 있다")
    void blankAccountCanSaveAgain() {
        user.setEmail("");
        when(userRepository.findByEmail("")).thenReturn(Optional.of(user));

        service.updateProfile("bob", request(""));

        assertThat(user.getEmail()).isEmpty();
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("다른 계정이 이미 비어 있으면 까닭을 말하고 거절한다 — 이메일 칸은 계정끼리 같을 수 없다")
    void secondBlankAccountIsRefused() {
        when(userRepository.findByEmail("")).thenReturn(Optional.of(account(2L, "alice", "")));

        assertThatThrownBy(() -> service.updateProfile("bob", request("")))
                .hasMessageContaining("비워 둔 계정이 이미 있");

        assertThat(user.getEmail()).isEqualTo("bob@example.com");
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("다른 계정이 쓰는 주소는 종전대로 거절한다")
    void emailOfAnotherAccountIsRefused() {
        when(userRepository.findByEmail("alice@example.com"))
                .thenReturn(Optional.of(account(2L, "alice", "alice@example.com")));

        assertThatThrownBy(() -> service.updateProfile("bob", request("alice@example.com")))
                .hasMessageContaining("이미 사용 중");

        assertThat(user.getEmail()).isEqualTo("bob@example.com");
        verify(userRepository, never()).save(any());
    }
}
