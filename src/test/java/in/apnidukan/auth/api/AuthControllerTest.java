package in.apnidukan.auth.api;

import in.apnidukan.auth.domain.User;
import in.apnidukan.auth.service.AuthService;
import in.apnidukan.auth.service.AuthTokens;
import in.apnidukan.auth.service.PolicyConsents;
import in.apnidukan.common.context.CurrentUser;
import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.context.SignInNumberSeen;
import in.apnidukan.common.web.ClientAddress;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthControllerTest {

    /** Nikhil's C2: the number has changed and the codes are used up; a read that fails now would tell him it didn't work. */
    @Test
    void whatCustomersSeeComesFromTheSaveAndIsNotReadAgainAfterIt() {
        AuthService auth = mock(AuthService.class);
        CurrentUserProvider me = mock(CurrentUserProvider.class);
        SignInNumberSeen numberSeen = mock(SignInNumberSeen.class);
        AuthController controller = new AuthController(auth, null, me, mock(ClientAddress.class), mock(PolicyConsents.class), null, numberSeen);
        Instant now = Instant.parse("2026-12-27T06:30:00Z");
        AuthTokens moved = new AuthTokens("a", now, "r", now, new User(UUID.randomUUID(), "9700000051", now), false, false, true);
        when(me.get()).thenReturn(new CurrentUser(UUID.randomUUID(), null, null));
        when(auth.changePhone(any(), any(), any(), any(), any(), any(), any())).thenReturn(moved);
        when(auth.completeRecovery(any(), any(), any(), any(), any(), any())).thenReturn(moved);

        assertThat(controller.changePhone(new AuthRequests.ChangePhone("9700000051", "123456", "123456", null), new MockHttpServletRequest())
                .user().customersSeePhone()).isTrue();
        assertThat(controller.completeRecovery(new AuthRequests.CompleteRecovery("a@test.in", "123456", "9700000051",
                "123456", null), new MockHttpServletRequest()).user()
                .customersSeePhone()).isTrue();
        verifyNoInteractions(numberSeen);
    }
}
