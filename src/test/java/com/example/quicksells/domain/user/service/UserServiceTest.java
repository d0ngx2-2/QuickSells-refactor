package com.example.quicksells.domain.user.service;

import com.example.quicksells.common.exception.CustomException;
import com.example.quicksells.common.redis.service.TokenBlackListService;
import com.example.quicksells.common.util.JwtUtil;
import com.example.quicksells.domain.auth.model.dto.AuthUser;
import com.example.quicksells.domain.user.entity.User;
import com.example.quicksells.domain.user.model.request.UserPasswordUpdateRequest;
import com.example.quicksells.domain.user.model.request.UserProfileUpdateRequest;
import com.example.quicksells.domain.user.model.request.UserRoleUpdateRequest;
import com.example.quicksells.domain.user.model.response.UserGetAllResponse;
import com.example.quicksells.domain.user.model.response.UserGetResponse;
import com.example.quicksells.domain.user.model.response.UserProfileUpdateResponse;
import com.example.quicksells.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static com.example.quicksells.common.enums.UserRole.USER;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtUtil jwtUtil;

    @Mock
    private TokenBlackListService tokenBlackListService;

    @InjectMocks
    private UserService userService;

    private AuthUser authUser;

    private User user;

    @BeforeEach
    void setUp() {
        authUser = new AuthUser(1L, "test@test.com", USER, "ȫ�浿");

        user = new User("test@test.com", "encodedPassword", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");
        ReflectionTestUtils.setField(user, "id", 1L);
    }

    @Test
    @DisplayName("���������� ��ȸ ����")
    void getMyPage_success() {

        // given
        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        UserGetResponse response = userService.getMyPage(authUser);

        // then
        assertThat(response.getId()).isEqualTo(1L);
        assertThat(response.getEmail()).isEqualTo("test@test.com");
        assertThat(response.getName()).isEqualTo("ȫ�浿");
        assertThat(response.getPhone()).isEqualTo("010-0000-1111");
        assertThat(response.getAddress()).isEqualTo("����� ���Ǳ�");
        assertThat(response.getBirth()).isEqualTo("20010101");
        assertThat(response.getRole()).isEqualTo("USER");
    }

    @Test
    @DisplayName("���������� ��ȸ ���� - ����� ��ȸ ����")
    void getMyPage_userNotFound() {

        // given
        when(userRepository.findById(authUser.getId())).thenReturn(Optional.empty());

        // when & then
        assertThatThrownBy(() -> userService.getMyPage(authUser))
                .isInstanceOf(CustomException.class)
                .hasMessage("����ڸ� ã�� �� �����ϴ�.");
    }

    @Test
    @DisplayName("�� ���� ���� ���� - ������ ���� ����")
    void updateProfile_noUpdateFiled() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest(null, null);

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when & then
        assertThatThrownBy(() -> userService.updateProfile(authUser, request))
                .isInstanceOf(CustomException.class)
                .hasMessage("������ ������ �����ϴ�.");
    }

    @Test
    @DisplayName("�� ���� ���� ���� - ��ȭ��ȣ�� ����")
    void updateProfile_updateOnlyPhone() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest("010-1111-2222", null);

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        UserProfileUpdateResponse response = userService.updateProfile(authUser, request);

        // then
        assertThat(response.getPhone()).isEqualTo("010-1111-2222");
        assertThat(user.getPhone()).isEqualTo("010-1111-2222");
    }

    @Test
    @DisplayName("��ȭ��ȣ ���� �� �� - ���� ��ȸ��ȣ�� ������ ����")
    void updateProfile_phoneSameValue() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest("010-0000-1111", null);

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        userService.updateProfile(authUser, request);

        // then
        assertThat(user.getPhone()).isEqualTo("010-0000-1111");
    }

    @Test
    @DisplayName("�� ���� ���� ���� - �ּҸ� ����")
    void updateProfile_updateOnlyAddress() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest(null, "����� ������");

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        UserProfileUpdateResponse response = userService.updateProfile(authUser, request);

        // then
        assertThat(response.getAddress()).isEqualTo("����� ������");
        assertThat(user.getAddress()).isEqualTo("����� ������");
    }

    @Test
    @DisplayName("�ּ� ���� �� �� - ���� �ּҰ� ������ ����")
    void updateProfile_addressSameValue() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest(null, "����� ���Ǳ�");

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        userService.updateProfile(authUser, request);

        // then
        assertThat(user.getAddress()).isEqualTo("����� ���Ǳ�");

    }

    @Test
    @DisplayName("�� ���� ���� ���� - ��ȭ��ȣ, �ּ� �� �� ����")
    void updateProfile_updatePhoneAndAddress() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest("010-1111-2222", "����� ������");

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        UserProfileUpdateResponse response = userService.updateProfile(authUser, request);

        // then
        assertThat(response.getPhone()).isEqualTo("010-1111-2222");
        assertThat(response.getAddress()).isEqualTo("����� ������");
        assertThat(user.getPhone()).isEqualTo("010-1111-2222");
        assertThat(user.getAddress()).isEqualTo("����� ������");
    }

    @Test
    @DisplayName("�� ���� ���� ���� - �̹� �����ϴ� ��ȭ��ȣ")
    void updateProfile_phoneAlreadyExists() {

        // given
        UserProfileUpdateRequest request = new UserProfileUpdateRequest("010-1111-2222", null);

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));
        when(userRepository.existsByPhone(request.getPhone())).thenReturn(true);

        // when & then
        assertThatThrownBy(() -> userService.updateProfile(authUser, request))
                .isInstanceOf(CustomException.class)
                .hasMessage("�̹� �����ϴ� �ڵ��� ��ȣ�Դϴ�.");
    }

    @Test
    @DisplayName("��й�ȣ ���� ���� - ���� ��й�ȣ ����ġ")
    void updatePassword_wrongCurrentPassword() {

        // given
        UserPasswordUpdateRequest request = new UserPasswordUpdateRequest("wrongPassword", "newPassword");

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("wrongPassword", "encodedPassword")).thenReturn(false);

        // when & then
        assertThatThrownBy(() -> userService.updatePassword(authUser, request))
                .isInstanceOf(CustomException.class)
                .hasMessage("���� ��й�ȣ�� ��ġ���� �ʽ��ϴ�.");
    }

    @Test
    @DisplayName("��й�ȣ ���� ���� - ���� ��й�ȣ�� ����")
    void updatePassword_sameAsOldPassword() {

        // given
        UserPasswordUpdateRequest request = new UserPasswordUpdateRequest("currentPassword", "currentPassword");

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("currentPassword", "encodedPassword")).thenReturn(true);
        when(passwordEncoder.matches("currentPassword", "encodedPassword")).thenReturn(true);

        // when & then
        assertThatThrownBy(() -> userService.updatePassword(authUser, request))
                .isInstanceOf(CustomException.class)
                .hasMessage("���� ��й�ȣ�� �����մϴ�.");
    }

    @Test
    @DisplayName("��й�ȣ ���� ����")
    void updatePassword_success() {

        // given
        UserPasswordUpdateRequest request = new UserPasswordUpdateRequest("currentPassword", "newPassword");

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("currentPassword", "encodedPassword")).thenReturn(true);
        when(passwordEncoder.matches("newPassword", "encodedPassword")).thenReturn(false);
        when(passwordEncoder.encode("newPassword")).thenReturn("encodedPassword");

        // when
        userService.updatePassword(authUser, request);

        // then
        assertThat(user.getPassword()).isEqualTo("encodedPassword");
        assertThat(user.isPasswordResetRequired()).isFalse();
    }

    @Test
    @DisplayName("ȸ�� Ż�� ����")
    void delete_success() {

        // given
        String token = "mock-token-not-a-signed-jwt";

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));

        // when
        userService.delete(authUser, token);

        // then
        assertThat(user.isDeleted()).isTrue();
    }

    @Test
    @DisplayName("ȸ�� Ż��� ��ū ��������Ʈ�� ��� ����")
    void delete_tokenBlackList_success() {

        // given
        Long remainingTime = 3600L;
        String token = "mock-token-not-a-signed-jwt";

        when(userRepository.findById(authUser.getId())).thenReturn(Optional.of(user));
        when(jwtUtil.getRemainingTime(token)).thenReturn(remainingTime);

        // when
        userService.delete(authUser, token);

        // then
        verify(tokenBlackListService, times(1)).addTokenToBlacklist(token, remainingTime);
    }

    @Test
    @DisplayName("������ ���� ��ü ��ȸ ����")
    void getAllUsers_success() {

        // given
        User user1 = new User("test@test.com", "encodedPassword", "ȫ�浿", "010-0000-1111", "����� ���Ǳ�", "20010101");
        User user2 = new User("test1@test.com", "encodedPassword", "���ߵ���", "010-0000-2222", "����� ���Ǳ�", "20010102");
        List<User> userList = Arrays.asList(user1, user2);

        Pageable pageable = PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<User> userPage = new PageImpl<>(userList, pageable, userList.size());

        when(userRepository.findAllByRole(USER, pageable)).thenReturn(userPage);

        // when
        Page<UserGetAllResponse> responses = userService.getAllUsers(pageable);

        // then
        assertEquals(20, responses.getSize());
        verify(userRepository).findAllByRole(USER, pageable);
    }

    @Test
    @DisplayName("������ ���� ���� ���� ����")
    void updateRole_success() {

        // given
        Long userId = 1L;

        UserRoleUpdateRequest request = new UserRoleUpdateRequest("ADMIN");

        when(userRepository.findById(1L)).thenReturn(Optional.of(user));

        // when
        UserProfileUpdateResponse response = userService.updateRole(userId, request);

        // then
        assertThat(response.getRole()).isEqualTo("ADMIN");
    }
}