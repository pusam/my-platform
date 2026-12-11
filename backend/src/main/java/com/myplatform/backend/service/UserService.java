package com.myplatform.backend.service;

import com.myplatform.backend.dto.ChangePasswordRequest;
import com.myplatform.backend.dto.UpdateProfileRequest;
import com.myplatform.backend.dto.UserDto;
import com.myplatform.backend.entity.User;
import com.myplatform.backend.repository.UserRepository;
import com.myplatform.core.exception.ErrorMessages;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@Transactional
public class UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${file.upload-dir:uploads}")
    private String uploadDir;

    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Transactional(readOnly = true)
    public UserDto getUserByUsername(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException(com.myplatform.core.exception.ErrorMessages.USER_NOT_FOUND));
        return convertToDto(user);
    }

    public UserDto updateProfile(String username, UpdateProfileRequest request) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException(com.myplatform.core.exception.ErrorMessages.USER_NOT_FOUND));

        if (request.getName() != null && !request.getName().isBlank()) {
            user.setName(request.getName());
        }

        if (request.getEmail() != null) {
            // 빈칸은 '이메일 없음'으로 저장한다 — 종전엔 건너뛰고도 '저장되었습니다' 라고 답했다(2026-12-11).
            // 칸이 비어 있을 수 없고 계정끼리 같을 수도 없어(NOT NULL·UNIQUE) 빈 글자로 두고, 한 계정만 비울 수 있다.
            String email = request.getEmail().isBlank() ? "" : request.getEmail();
            // 다른 사용자가 같은 이메일을 사용하는지 확인
            userRepository.findByEmail(email)
                    .filter(u -> !u.getId().equals(user.getId()))
                    .ifPresent(u -> {
                        throw new RuntimeException(email.isEmpty()
                                ? "이메일을 비워 둔 계정이 이미 있어 이 계정은 비울 수 없습니다."
                                : ErrorMessages.EMAIL_ALREADY_USED);
                    });
            user.setEmail(email);
        }

        if (request.getPhone() != null && !request.getPhone().isBlank()) {
            user.setPhone(request.getPhone());
        }

        User savedUser = userRepository.save(user);
        return convertToDto(savedUser);
    }

    public UserDto uploadProfileImage(String username, MultipartFile file) {
        // 보안 검증 — 일반 차단(.exe/.jsp/.svg 등) + 이미지 확장자만 화이트리스트.
        com.myplatform.backend.util.FileUploadValidator.validate(file);
        String origName = file.getOriginalFilename();
        if (origName != null) {
            String ext = origName.contains(".") ? origName.substring(origName.lastIndexOf(".")).toLowerCase() : "";
            if (!java.util.Set.of(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp").contains(ext)) {
                throw new IllegalArgumentException("프로필은 이미지 파일만 업로드 가능합니다 (jpg/png/gif/webp).");
            }
        }

        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException(com.myplatform.core.exception.ErrorMessages.USER_NOT_FOUND));

        try {
            // 업로드 디렉토리 생성
            Path profileDir = Paths.get(uploadDir, "profiles");
            if (!Files.exists(profileDir)) {
                Files.createDirectories(profileDir);
            }

            // 기존 프로필 이미지 삭제
            if (user.getProfileImage() != null) {
                Path oldFile = Paths.get(uploadDir, user.getProfileImage());
                Files.deleteIfExists(oldFile);
            }

            // 새 파일명 생성
            String originalFilename = file.getOriginalFilename();
            String extension = originalFilename != null && originalFilename.contains(".")
                    ? originalFilename.substring(originalFilename.lastIndexOf("."))
                    : ".jpg";
            String newFilename = "profile_" + user.getId() + "_" + UUID.randomUUID().toString().substring(0, 8) + extension;
            String relativePath = "profiles/" + newFilename;

            // 파일 저장 (InputStream try-with-resources로 누수 방지)
            Path targetPath = profileDir.resolve(newFilename);
            try (InputStream in = file.getInputStream()) {
                Files.copy(in, targetPath);
            }

            // DB 업데이트
            user.setProfileImage(relativePath);
            User savedUser = userRepository.save(user);
            return convertToDto(savedUser);

        } catch (IOException e) {
            throw new RuntimeException("프로필 이미지 업로드에 실패했습니다.", e);
        }
    }

    public UserDto deleteProfileImage(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException(com.myplatform.core.exception.ErrorMessages.USER_NOT_FOUND));

        if (user.getProfileImage() != null) {
            try {
                Path filePath = Paths.get(uploadDir, user.getProfileImage());
                Files.deleteIfExists(filePath);
            } catch (IOException e) {
                // 파일 삭제 실패해도 DB 정리는 진행 (고아 파일은 별도 GC로 회수)
                log.warn("프로필 이미지 파일 삭제 실패: user={}, path={}", username, user.getProfileImage(), e);
            }
            user.setProfileImage(null);
            userRepository.save(user);
        }

        return convertToDto(user);
    }

    public void changePassword(String username, ChangePasswordRequest request) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new RuntimeException(com.myplatform.core.exception.ErrorMessages.USER_NOT_FOUND));

        // 현재 비밀번호 확인
        if (!passwordEncoder.matches(request.getCurrentPassword(), user.getPassword())) {
            throw new RuntimeException("현재 비밀번호가 일치하지 않습니다.");
        }

        // 새 비밀번호 유효성 검사 — 가입·재설정과 같은 규칙(2026-12-10). 예전엔 이 경로만 '4자 이상'이라
        // 12자 규칙으로 만든 계정을 4자 비밀번호로 낮출 수 있었다.
        String pwError = com.myplatform.backend.util.PasswordPolicy.validate(
                request.getNewPassword(), user.getUsername(), user.getEmail());
        if (pwError != null) {
            throw new RuntimeException(pwError);
        }

        // 비밀번호 변경
        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        userRepository.save(user);
    }

    @Transactional(readOnly = true)
    public List<UserDto> getPendingUsers() {
        List<User> pendingUsers = userRepository.findByStatus("PENDING");
        return pendingUsers.stream()
                .map(this::convertToDto)
                .toList();
    }

    public void approveUser(Long userId, String status) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(com.myplatform.core.exception.ErrorMessages.USER_NOT_FOUND));

        if ("APPROVED".equals(status) || "REJECTED".equals(status)) {
            user.setStatus(status);
            userRepository.save(user);
        } else {
            throw new RuntimeException(ErrorMessages.INVALID_STATUS);
        }
    }

    private UserDto convertToDto(User user) {
        UserDto dto = new UserDto();
        dto.setId(user.getId());
        dto.setUsername(user.getUsername());
        dto.setName(user.getName());
        dto.setEmail(user.getEmail());
        dto.setPhone(user.getPhone());
        dto.setProfileImage(user.getProfileImage());
        dto.setRole(user.getRole());
        dto.setCreatedAt(user.getCreatedAt());
        dto.setUpdatedAt(user.getUpdatedAt());
        return dto;
    }
}
