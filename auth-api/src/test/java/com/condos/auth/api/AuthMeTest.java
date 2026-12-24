package com.condos.auth.api;

import com.condos.auth.accounts.AuthAccountRepository;
import com.condos.auth.service.AccountManagementService;
import com.condos.shared.security.JwtService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** SEC-25: GET /auth/me sin token, con token inválido o con claims nulos → 401 (antes 500). */
class AuthMeTest {

    static final String SECRET = "s".repeat(40); // relleno de baja entropía (DoD gitleaks)
    JwtService jwt = new JwtService();
    UserApiClient userApi = mock(UserApiClient.class);
    AuthController ctl;
    AuthAccountRepository accounts = mock(AuthAccountRepository.class);
    com.condos.auth.service.PrivacyAcceptanceService privacy = mock(com.condos.auth.service.PrivacyAcceptanceService.class);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(jwt, "secret", SECRET);
        ReflectionTestUtils.setField(jwt, "issuer", "test");
        ReflectionTestUtils.setField(jwt, "expMin", 10L);
        when(userApi.getAssignmentsByEmail(anyString())).thenReturn(Mono.just(List.of()));
        ctl = new AuthController(accounts, mock(PasswordEncoder.class), jwt, userApi,
                mock(AccountManagementService.class), privacy);
    }

    static void unauthorized(Runnable r) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    private String token(String sub, boolean withClaims) {
        var b = Jwts.builder().issuer("test").issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)));
        if (sub != null) b.subject(sub);
        if (withClaims) b.claim("email", "a@example.com").claim("orgs", List.of(java.util.Map.of("orgId", "o1", "role", "CONDOMINO"))).claim("ver", 3);
        return b.compact();
    }

    @Test
    void missingOrMalformedTokenIs401() {
        unauthorized(() -> ctl.me(null));
        unauthorized(() -> ctl.me(""));
        unauthorized(() -> ctl.me("Basic abc"));
        unauthorized(() -> ctl.me("Bearer no-es-un-jwt"));
    }

    @Test
    void tokenWithoutSubjectIs401AndNullClaimsDoNotFail() {
        unauthorized(() -> ctl.me("Bearer " + token(null, false)));
        // S11-02 (ARQ-35): sin `ver` (formato legado) ya no pasa: 401
        unauthorized(() -> ctl.me("Bearer " + token("u1", false)));
        var onlyVer = Jwts.builder().issuer("test").subject("u1").claim("ver", 1)
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        var out = ctl.me("Bearer " + onlyVer);
        assertThat(out.get("id")).isEqualTo("u1");
        assertThat(out.get("orgs")).isEqualTo(List.of());
        assertThat(out.get("ver")).isEqualTo(1L);
        assertThat(out.get("email")).isNull();
    }

    @Test
    void validTokenReturnsMe() {
        var out = ctl.me("Bearer " + token("u1", true));
        assertThat(out.get("email")).isEqualTo("a@example.com");
        assertThat(out.get("ver")).isEqualTo(3L);
        assertThat((List<?>) out.get("orgs")).hasSize(1);
    }

    /** S4-02: en auth-api el ver se compara con auth_accounts (LocalAccountVersionChecker): ver viejo → 401. */
    @Test
    void staleVersionIs401() {
        var repo = mock(AuthAccountRepository.class);
        var acc = new com.condos.auth.accounts.AuthAccount();
        acc.id = "u1";
        acc.accountVersion = 4L;                       // p. ej. suspendido o cambió su contraseña
        when(repo.findById("u1")).thenReturn(java.util.Optional.of(acc));
        jwt.setAccountVersionChecker(new com.condos.auth.service.LocalAccountVersionChecker(repo));
        unauthorized(() -> ctl.me("Bearer " + token("u1", true)));   // token con ver 3
        acc.accountVersion = 3L;
        assertThat(ctl.me("Bearer " + token("u1", true)).get("id")).isEqualTo("u1");
        unauthorized(() -> ctl.me("Bearer " + token("ghost", true))); // cuenta inexistente
    }

    /** S12-04: /me trae la aceptación del aviso de privacidad; aceptar valida la versión y usa el sub del token. */
    @Test
    void privacyInMeAndAcceptance() {
        var acc = new com.condos.auth.accounts.AuthAccount();
        acc.id = "u1";
        acc.privacyAcceptedVersion = "2027-01-borrador";
        when(accounts.findById("u1")).thenReturn(java.util.Optional.of(acc));
        @SuppressWarnings("unchecked")
        var p = (java.util.Map<String, Object>) ctl.me("Bearer " + token("u1", true)).get("privacy");
        assertThat(p).containsEntry("acceptedVersion", "2027-01-borrador");
        when(accounts.findById("u2")).thenReturn(java.util.Optional.empty());
        @SuppressWarnings("unchecked")
        var none = (java.util.Map<String, Object>) ctl.me("Bearer " + token("u2", true)).get("privacy");
        assertThat(none.get("acceptedVersion")).isNull();

        ctl.acceptPrivacy("Bearer " + token("u1", true), new AuthController.PrivacyAcceptanceReq(com.condos.shared.security.PrivacyNotice.CURRENT_VERSION));
        org.mockito.Mockito.verify(privacy).accept("u1", "2027-01-borrador");
        unauthorized(() -> ctl.acceptPrivacy(null, new AuthController.PrivacyAcceptanceReq("v1")));
        for (String bad : new String[]{null, "", "<script>", "x".repeat(65)}) {
            assertThatThrownBy(() -> ctl.acceptPrivacy("Bearer " + token("u1", true), new AuthController.PrivacyAcceptanceReq(bad)))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
    }

    /**
     * S12-06 (S12-REV-02/06): /me expone la versión vigente y si debe aceptar; aceptar solo la vigente (otra → 409),
     * devuelve un token con pv y el MISMO vencimiento; con un token revocado (ver viejo) → 401 sin guardar nada.
     */
    @Test
    void serverOwnsCurrentVersionAndAcceptanceRenewsTheToken() {
        var acc = new com.condos.auth.accounts.AuthAccount();
        acc.id = "u1";
        acc.accountVersion = 3L;
        when(accounts.findById("u1")).thenReturn(java.util.Optional.of(acc));
        @SuppressWarnings("unchecked")
        var p = (java.util.Map<String, Object>) ctl.me("Bearer " + token("u1", true)).get("privacy");
        assertThat(p).containsEntry("currentVersion", com.condos.shared.security.PrivacyNotice.CURRENT_VERSION)
                .containsEntry("required", true);
        acc.privacyAcceptedVersion = com.condos.shared.security.PrivacyNotice.CURRENT_VERSION;
        @SuppressWarnings("unchecked")
        var p2 = (java.util.Map<String, Object>) ctl.me("Bearer " + token("u1", true)).get("privacy");
        assertThat(p2).containsEntry("required", false);

        assertThatThrownBy(() -> ctl.acceptPrivacy("Bearer " + token("u1", true), new AuthController.PrivacyAcceptanceReq("2026-01-anterior")))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(privacy, never()).accept(anyString(), anyString());

        String old = token("u1", true);
        var out = ctl.acceptPrivacy("Bearer " + old, new AuthController.PrivacyAcceptanceReq(com.condos.shared.security.PrivacyNotice.CURRENT_VERSION));
        var renewed = jwt.parse((String) out.get("token")).getPayload();
        var before = jwt.parse(old).getPayload();
        assertThat(renewed.get("pv")).isEqualTo(com.condos.shared.security.PrivacyNotice.CURRENT_VERSION);
        assertThat(renewed.getSubject()).isEqualTo("u1");
        assertThat(renewed.getExpiration()).isEqualTo(before.getExpiration());
        assertThat(com.condos.shared.security.PrivacyNotice.isSatisfied(renewed)).isTrue();

        // S12-REV-06: token revocado (accountVersion subió) → 401 y no se registra la aceptación
        jwt.setAccountVersionChecker(new com.condos.auth.service.LocalAccountVersionChecker(accounts));
        acc.accountVersion = 4L;
        org.mockito.Mockito.clearInvocations(privacy);
        unauthorized(() -> ctl.acceptPrivacy("Bearer " + old, new AuthController.PrivacyAcceptanceReq(com.condos.shared.security.PrivacyNotice.CURRENT_VERSION)));
        verify(privacy, never()).accept(anyString(), anyString());
    }
}
