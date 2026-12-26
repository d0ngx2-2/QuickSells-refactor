package com.example.quicksells.domain.auth.service;

import com.example.quicksells.common.exception.CustomException;
import com.example.quicksells.common.redis.service.TokenBlackListService;
import com.example.quicksells.common.util.JwtUtil;
import com.example.quicksells.domain.auth.model.request.AuthLoginRequest;
import com.example.quicksells.domain.auth.model.request.AuthSignupRequest;
import com.example.quicksells.domain.auth.model.response.AuthLoginResponse;
import com.example.quicksells.domain.auth.model.response.AuthSignupResponse;
import com.example.quicksells.domain.payment.entity.PointWallet;
import com.example.quicksells.domain.payment.repository.PointWalletRepository;
import com.example.quicksells.domain.user.entity.User;
import com.example.quicksells.domain.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PointWalletRepository pointWalletRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtUtil jwtUtil;

    @Mock
    private TokenBlackListService tokenBlackListService;

    @InjectMocks
    private AuthService authService;

    @Test
    @DisplayName("���� ȸ������ ����")
    void createUser_success() {

        // given
        AuthSignupRequest request = new AuthSignupRequest("test@test.com", "password", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");

        when(userRepository.existsByEmail(request.getEmail())).thenReturn(false);
        when(userRepository.existsByPhone(request.getPhone())).thenReturn(false);
        when(passwordEncoder.encode(request.getPassword())).thenReturn("encodedPassword");

        User savedUser = new User(request.getEmail(), "encodedPassword", request.getName(), request.getPhone(), request.getAddress(), request.getBirth());
        ReflectionTestUtils.setField(savedUser, "id", 1L);

        when(userRepository.save(any(User.class))).thenReturn(savedUser);

        // when
        AuthSignupResponse response = authService.createUser(request);

        // then
        assertThat(response.getId()).isEqualTo(1L);
        assertThat(response.getEmail()).isEqualTo(request.getEmail());

        verify(userRepository).save(any(User.class));
        verify(pointWalletRepository).save(any(PointWallet.class));
    }

    @Test
    @DisplayName("���� ȸ������ ���� - �̹� �����ϴ� �̸���")
    void createUser_exists_email() {

        // given
        AuthSignupRequest request = new AuthSignupRequest("test@test.com", "password", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");

        when(userRepository.existsByEmail(request.getEmail())).thenReturn(true);

        // when & then
        assertThatThrownBy(() -> authService.createUser(request))
                .isInstanceOf(CustomException.class)
                .hasMessage("�̹� ��� ���� �̸����Դϴ�.");
    }

    @Test
    @DisplayName("���� ȸ������ ���� - �̹� �����ϴ� ��ȭ��ȣ")
    void createUser_exists_phone() {

        // given
        AuthSignupRequest request = new AuthSignupRequest("test@test.com", "password", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");

        when(userRepository.existsByEmail(request.getEmail())).thenReturn(false);
        when(userRepository.existsByPhone(request.getPhone())).thenReturn(true);

        // when & then
        assertThatThrownBy(() -> authService.createUser(request))
                .isInstanceOf(CustomException.class)
                .hasMessage("�̹� �����ϴ� �ڵ��� ��ȣ�Դϴ�.");
    }

    @Test
    @DisplayName("�α��� ����")
    void login_success() {

        // given
        AuthLoginRequest request = new AuthLoginRequest("test@test.com", "encodedPassword");

        User user = new User("test@test.com", "encodedPassword", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");

        when(userRepository.findByEmail(request.getEmail())).thenReturn(Optional.of(user));
        when(passwordEncoder.matches(request.getPassword(), user.getPassword())).thenReturn(true);

        String token = jwtUtil.generateToken(user.getId(), user.getEmail(), user.getName(), user.getRole());

        // when
        AuthLoginResponse response = authService.login(request);

        // then
        assertThat(response.getToken()).isEqualTo(token);
        assertThat(user.isPasswordResetRequired()).isFalse();
    }

    @Test
    @DisplayName("�α��� ���� - ��й�ȣ ����ġ")
    void login_mismatchPassword() {

        // given
        AuthLoginRequest request = new AuthLoginRequest("test@test.com", "wrongPassword");
        User user = new User("test@test.com", "encodedPassword", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");

        when(userRepository.findByEmail(request.getEmail())).thenReturn(Optional.of(user));
        when(passwordEncoder.matches(request.getPassword(), user.getPassword())).thenReturn(false);

        // when & then
        assertThatThrownBy(() -> authService.login(request))
                .isInstanceOf(CustomException.class)
                .hasMessage("��й�ȣ�� ��ġ���� �ʽ��ϴ�.");
    }

    @Test
    @DisplayName("�α׾ƿ� ���� - ��ū ���� �ð���ŭ ��������Ʈ ���")
    void logout() {

        // given
        Long remainingTime = 3600L;
        String token = "mock-token-not-a-signed-jwt";

        when(jwtUtil.getRemainingTime(token)).thenReturn(remainingTime);

        // when
        authService.logout(token);

        // then
        verify(tokenBlackListService, times(1)).addTokenToBlacklist(token, remainingTime);
    }

    @Test
    @DisplayName("�α׾ƿ� - ����� ��ū�̸� ��������Ʈ�� ��� ����")
    void logout_expiredToken_doNothing() {

        // given
        String token = "mock-token-not-a-signed-jwt";
        long remainingTime = 0L;

        when(jwtUtil.getRemainingTime(token)).thenReturn(remainingTime);

        // when
        authService.logout(token);

        // then
        verify(tokenBlackListService, never()).addTokenToBlacklist(token, remainingTime);
    }
}