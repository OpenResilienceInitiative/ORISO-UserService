package de.caritas.cob.userservice.api.config.auth;

import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.*;

import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.HttpTenantFilter;
import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.IpPrivacyHeaderFilter;
import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.StatelessCsrfFilter;
import de.caritas.cob.userservice.api.config.CsrfSecurityProperties;
import de.caritas.cob.userservice.api.model.PublicSlugFormat;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.lang.Nullable;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.servletapi.SecurityContextHolderAwareRequestFilter;
import org.springframework.security.web.util.matcher.RegexRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/** Provides the Keycloak/Spring Security configuration. */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

  private static final String UUID_PATTERN =
      "\\b[0-9a-f]{8}\\b-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-\\b[0-9a-f]{12}\\b";

  /**
   * A public consultant id is either a UUID or a public slug ({@link PublicSlugFormat}: lowercase
   * letters and digits joined by single hyphens). The negative lookahead keeps the sibling literal
   * routes under {@code /users/consultants/*} (search, absences, import, sessions, languages,
   * appointment-delegation) out of the permitAll match — they carry their own role rules below and
   * are also seeded as reserved slugs. Only non-capturing groups: Spring's PathPattern rejects
   * capture groups in {var:regex} constraints.
   */
  private static final String PUBLIC_CONSULTANT_ID_PATTERN =
      "(?:"
          + UUID_PATTERN
          + ")|(?:(?!(?:search|absences|import|sessions|languages|appointment-delegation)$)"
          + PublicSlugFormat.REGEX
          + ")";

  private final JwtGrantedAuthoritiesConverter jwtGrantedAuthoritiesConverter =
      new JwtGrantedAuthoritiesConverter();

  private final CsrfSecurityProperties csrfSecurityProperties;

  @Value("${multitenancy.enabled}")
  private boolean multitenancy;

  @Value("${keycloak.principal-attribute:preferred_username}")
  private String principalAttribute;

  @Value("${keycloak.config.app-client-id:}")
  private String appClientId;

  private final @Nullable HttpTenantFilter tenantFilter;
  private final @Nullable IpPrivacyHeaderFilter ipPrivacyHeaderFilter;

  /**
   * Processes HTTP requests and checks for a valid spring security authentication for the
   * (Keycloak) principal (authorization header).
   */
  public SecurityConfig(
      CsrfSecurityProperties csrfSecurityProperties,
      @Nullable HttpTenantFilter tenantFilter,
      @Nullable IpPrivacyHeaderFilter ipPrivacyHeaderFilter) {
    this.csrfSecurityProperties = csrfSecurityProperties;
    this.tenantFilter = tenantFilter;
    this.ipPrivacyHeaderFilter = ipPrivacyHeaderFilter;
  }

  /**
   * Configure spring security filter chain: disable default Spring Boot CSRF token behavior and add
   * custom {@link StatelessCsrfFilter}, set all sessions to be fully stateless, define necessary
   * Keycloak roles for specific REST API paths.
   */
  @Bean
  @SuppressWarnings("java:S4502") // Disabling CSRF protections is security-sensitive
  public SecurityFilterChain filterChain(
      HttpSecurity http,
      Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter,
      de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService inactivity,
      de.caritas.cob.userservice.api.admin.service.admin.ManagedAccountStatusService accounts,
      org.springframework.beans.factory.ObjectProvider<
              de.caritas.cob.userservice.api.port.out.UserRepository>
          users)
      throws Exception {
    http.csrf(AbstractHttpConfigurer::disable);
    // Stateless API. Sign-out is owned by the identity provider.
    http.logout(AbstractHttpConfigurer::disable);
    http.addFilterBefore(new StatelessCsrfFilter(csrfSecurityProperties), CsrfFilter.class);
    if (ipPrivacyHeaderFilter != null) {
      http.addFilterBefore(ipPrivacyHeaderFilter, StatelessCsrfFilter.class);
    }
    enableTenantFilterIfMultitenancyEnabled(http);
    // account.inactivity.enabled controls scheduled execution only. Admission stays fail-closed
    // during rollout so a human identity without its immutable lifecycle snapshot cannot enter.
    http.addFilterAfter(
        new de.caritas.cob.userservice.api.adapters.web.controller.interceptor
            .AccountInactivityAccessFilter(inactivity),
        SecurityContextHolderAwareRequestFilter.class);

    http.addFilterAfter(
        new de.caritas.cob.userservice.api.adapters.web.controller.interceptor
            .ManagedAccountPauseAccessFilter(accounts),
        SecurityContextHolderAwareRequestFilter.class);

    // A deleted direct-link guest's token stays signed until it expires (FE#2550). Web-slice
    // tests load this chain without JPA repositories, so the repository is optional here.
    http.addFilterAfter(
        new de.caritas.cob.userservice.api.adapters.web.controller.interceptor
            .TemporaryAccountDeletedAccessFilter(deletionStarted(users)),
        SecurityContextHolderAwareRequestFilter.class);

    http.addFilterAfter(
        new de.caritas.cob.userservice.api.picture.PictureRequestFilter(),
        org.springframework.security.web.access.intercept.AuthorizationFilter.class);

    http.sessionManagement(
        session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

    http.authorizeHttpRequests(
        authorize ->
            authorize
                .requestMatchers(
                    "/users/account-inactivity/access", "/service/users/account-inactivity/access")
                .permitAll()
                .requestMatchers(
                    "/users/account-inactivity",
                    "/service/users/account-inactivity",
                    "/users/account-inactivity/activity",
                    "/service/users/account-inactivity/activity",
                    "/useradmin/account-inactivity/**",
                    "/service/useradmin/account-inactivity/**")
                .authenticated()
                // Private consultant-owned pictures: keep child routes above all useradmin
                // catch-alls.
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/consultants/{consultantId}/picture",
                    "/service/useradmin/consultants/{consultantId}/picture")
                .hasAnyAuthority(
                    CONSULTANT_DEFAULT,
                    USER_ADMIN,
                    CONSULTANT_UPDATE,
                    TENANT_ADMIN,
                    SINGLE_TENANT_ADMIN,
                    RESTRICTED_AGENCY_ADMIN,
                    TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.PUT,
                    "/useradmin/consultants/{consultantId}/picture",
                    "/service/useradmin/consultants/{consultantId}/picture")
                .hasAnyAuthority(CONSULTANT_UPDATE, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.DELETE,
                    "/useradmin/consultants/{consultantId}/picture",
                    "/service/useradmin/consultants/{consultantId}/picture")
                .hasAnyAuthority(CONSULTANT_UPDATE, TECHNICAL_DEFAULT)
                // Picture publish switch: reading the flag follows the internal read roles,
                // changing it follows the write roles. Both stay above every useradmin catch-all.
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/consultants/{consultantId}/picture/visibility",
                    "/service/useradmin/consultants/{consultantId}/picture/visibility")
                .hasAnyAuthority(
                    CONSULTANT_DEFAULT,
                    USER_ADMIN,
                    CONSULTANT_UPDATE,
                    TENANT_ADMIN,
                    SINGLE_TENANT_ADMIN,
                    RESTRICTED_AGENCY_ADMIN,
                    TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.PUT,
                    "/useradmin/consultants/{consultantId}/picture/visibility",
                    "/service/useradmin/consultants/{consultantId}/picture/visibility")
                .hasAnyAuthority(CONSULTANT_UPDATE, TECHNICAL_DEFAULT)
                // Advice-seeker read of a published picture. Authentication is still required;
                // the store refuses every internal-only picture with 404.
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/consultants/{consultantId}/picture",
                    "/service/users/consultants/{consultantId}/picture")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT)
                // Onboarding picture step: the invitee has no session yet, so the raw
                // invite token is the credential — the same arrangement the register and
                // two-factor steps of this flow already use. The controller resolves the token to
                // the consultant it created before any bytes are read.
                .requestMatchers(
                    HttpMethod.PUT,
                    "/users/account-invites/{token}/onboarding/picture",
                    "/service/users/account-invites/{token}/onboarding/picture",
                    "/users/account-invites/{token}/onboarding/picture/visibility",
                    "/service/users/account-invites/{token}/onboarding/picture/visibility")
                .permitAll()
                .requestMatchers(
                    "/users/docs",
                    "/users/docs/**",
                    "/v2/api-docs",
                    "/configuration/ui",
                    "/swagger-resources/**",
                    "/configuration/security",
                    "/swagger-ui.html",
                    "/webjars/**")
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/users/invitelinks/*/context")
                .permitAll()
                // Journeys an advice seeker runs (ADR-036 part E, ORISO-Frontend#2333): read before
                // registering, so without a login; the answer leaves out what only editors see.
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/journeys/registration",
                    "/service/users/journeys/registration",
                    "/users/journeys/links/*",
                    "/service/users/journeys/links/*")
                .permitAll()
                // #1662: a Gesprächskreis entry page reads the circle's guest account mode; the
                // invite secret is the credential and GroupInviteRegistration checks it.
                .requestMatchers(HttpMethod.GET, "/users/chat/*/invite-context")
                .permitAll()
                // Calendar subscription feed (ADR-032): a calendar app sends no token; the signed
                // address is the credential and CalendarFeedService checks it in constant time.
                .requestMatchers(
                    HttpMethod.GET, "/users/calendar/feed/*/*", "/service/users/calendar/feed/*/*")
                .permitAll()
                .requestMatchers(HttpMethod.POST, "/users/identity-suggestions")
                .permitAll()
                // ORISO-Helm#99: a live-chat visitor has no account yet when they solve it.
                .requestMatchers(
                    HttpMethod.GET, "/users/altcha/challenge", "/service/users/altcha/challenge")
                .permitAll()
                // This cluster-internal endpoint authenticates with its own dedicated shared
                // secret because the MatrixRTC gateway is not a Keycloak user. The controller
                // rejects a missing or invalid secret in constant time.
                .requestMatchers(HttpMethod.POST, "/internal/matrix/group-join-policy")
                .permitAll()
                .requestMatchers(
                    HttpMethod.POST,
                    "/internal/matrixrtc/call-policy",
                    "/internal/matrixrtc/media-access")
                .permitAll()
                .requestMatchers(
                    "/users/askers/new",
                    "/conversations/anonymous/availability",
                    "/service/conversations/anonymous/availability",
                    "/users/consultants/{consultantId:" + PUBLIC_CONSULTANT_ID_PATTERN + "}",
                    "/users/consultants/languages",
                    "/service/users/consultants/languages",
                    "/error-reports",
                    "/service/error-reports",
                    "/users/magic-link/request",
                    "/users/magic-link/consume",
                    "/users/password-reset/request",
                    "/users/password-reset/confirm",
                    "/users/account-invites/*",
                    "/service/users/account-invites/*",
                    "/users/invitelinks/*/redeem")
                .permitAll()
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/magic-link/request",
                    "/service/users/magic-link/request",
                    "/users/magic-link/consume",
                    "/service/users/magic-link/consume",
                    "/users/password-reset/request",
                    "/service/users/password-reset/request",
                    "/users/password-reset/confirm",
                    "/service/users/password-reset/confirm")
                .permitAll()
                // ORISO-Frontend#3064: a deleted account cannot log in; user name and password are
                // the credential and AccountRestoreService checks them.
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/account/deletion/restore",
                    "/service/users/account/deletion/restore")
                .permitAll()
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/account-invites/*/accept",
                    "/service/users/account-invites/*/accept",
                    "/users/account-invites/*/setup",
                    "/service/users/account-invites/*/setup")
                .permitAll()
                .requestMatchers(HttpMethod.OPTIONS, "/**")
                .permitAll()
                .requestMatchers(
                    RegexRequestMatcher.regexMatcher(
                        HttpMethod.POST, ".*/users/magic-link/(request|consume)$"))
                .permitAll()
                // PUBLIC account-invite endpoints: the invitee has no account
                // yet, the raw invite token in the path is the only credential. Both prefix
                // variants because the API gateway forwards /service unchanged.
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/account-invites/{token}/onboarding",
                    "/service/users/account-invites/{token}/onboarding",
                    "/users/account-invites/{token}/onboarding/dpa-mail-preview",
                    "/service/users/account-invites/{token}/onboarding/dpa-mail-preview")
                .permitAll()
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/account-invites/{token}/accept",
                    "/service/users/account-invites/{token}/accept",
                    "/users/account-invites/{token}/setup",
                    "/service/users/account-invites/{token}/setup",
                    "/users/account-invites/{token}/onboarding/register",
                    "/service/users/account-invites/{token}/onboarding/register",
                    "/users/account-invites/{token}/onboarding/two-factor",
                    "/service/users/account-invites/{token}/onboarding/two-factor",
                    "/users/account-invites/{token}/onboarding/two-factor/email",
                    "/service/users/account-invites/{token}/onboarding/two-factor/email",
                    "/users/account-invites/{token}/onboarding/dpa-forward",
                    "/service/users/account-invites/{token}/onboarding/dpa-forward")
                .permitAll()
                // PUBLIC signed-notice hint from TenantService: carries
                // no data and reveals nothing; all facts are re-read through the authenticated
                // technical-user client and an exactly-once ledger absorbs spoofed hints.
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/tenants/{tenantId}/dpa-signed-notices",
                    "/service/users/tenants/{tenantId}/dpa-signed-notices")
                .permitAll()
                // Password-reset request/confirm are already permitted by the exact requestMatchers
                // above (with and without the /service prefix); no broad regex needed.
                .requestMatchers(HttpMethod.GET, "/conversations/anonymous/{sessionId:[0-9]+}")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET, "/service/conversations/anonymous/{sessionId:[0-9]+}")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT)
                // ADR-049 D1: the read windows the delete dialog names. Live chat guests keep the
                // ADR-044 clean-up and never reach this deletion.
                .requestMatchers(
                    HttpMethod.GET, "/users/deletion-windows", "/service/users/deletion-windows")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers("/users/data")
                .access(
                    statisticsReaderOr(
                        StatisticsReaderAccess.PROFILE,
                        ANONYMOUS_DEFAULT,
                        USER_DEFAULT,
                        CONSULTANT_DEFAULT,
                        SINGLE_TENANT_ADMIN,
                        TENANT_ADMIN,
                        RESTRICTED_AGENCY_ADMIN))
                // Call share links (#1487), ahead of /matrix/**: guests join, counsellors manage;
                // membership of the call is checked in the service.
                .requestMatchers(
                    HttpMethod.POST,
                    "/matrix/calls/share-links/*/join",
                    "/service/matrix/calls/share-links/*/join")
                .hasAuthority(USER_DEFAULT)
                .requestMatchers(
                    "/matrix/calls/share-links",
                    "/service/matrix/calls/share-links",
                    "/matrix/calls/share-links/{linkId:[0-9]+}",
                    "/service/matrix/calls/share-links/{linkId:[0-9]+}",
                    "/matrix/calls/share-links/{linkId:[0-9]+}/guests/remove",
                    "/service/matrix/calls/share-links/{linkId:[0-9]+}/guests/remove")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(HttpMethod.POST, "/users/event-notifications/addon")
                .hasAuthority(TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET, "/users/addon-context", "/users/addon-context/client-profile")
                .hasAuthority(TECHNICAL_DEFAULT)
                // ORISO-Frontend#2730: ahead of the shared chat matcher below; ownership is checked
                // in
                // the service.
                .requestMatchers(HttpMethod.DELETE, "/users/chat/{chatId:[0-9]+}")
                .hasAuthority(UPDATE_CHAT)
                .requestMatchers(
                    "/users/email",
                    "/users/drafts",
                    "/users/drafts/**",
                    "/users/event-notifications",
                    "/users/event-notifications/**",
                    "/users/notifications/do-not-disturb",
                    "/users/chat/{chatId:[0-9]+}",
                    "/users/chat/{chatId:[0-9]+}/join",
                    "/users/chat/{chatId:[0-9]+}/members",
                    "/users/chat/{chatId:[0-9]+}/leave",
                    "/users/chat/{matrixRoomId}/assign",
                    "/matrix/**",
                    "/service/matrix/**")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                // Live-Handshake (ADR-018): any authenticated professional may hit the endpoints;
                // per-purpose role pairs + fresh-credential checks are enforced in the service.
                .requestMatchers("/users/handshakes", "/users/handshakes/**")
                .access(this::authenticatedButNotStatisticsReaderOnly)
                .requestMatchers("/users/support-rooms", "/users/support-rooms/**")
                .access(this::authenticatedButNotStatisticsReaderOnly)
                .requestMatchers("/users/tutorials/progress", "/users/tutorials/progress/**")
                .hasAnyAuthority(
                    USER_DEFAULT,
                    CONSULTANT_DEFAULT,
                    SINGLE_TENANT_ADMIN,
                    TENANT_ADMIN,
                    RESTRICTED_AGENCY_ADMIN,
                    // Agency admins carry user-admin only; they see the admin tours too.
                    USER_ADMIN)
                // Uses the platform SMTP credentials: platform admin only.
                .requestMatchers("/users/system-notification-emails/platform-settings")
                .access(this::isPlatformAdmin)
                .requestMatchers("/users/system-notification-emails/test")
                .access(this::isPlatformAdmin)
                // Temporary-account lifetimes and message retention (ADR-029, #1476).
                .requestMatchers(
                    "/users/admin/temporary-account-settings",
                    "/service/users/admin/temporary-account-settings")
                .access(this::isPlatformAdmin)
                .requestMatchers(
                    "/users/admin/service-notices/drafts",
                    "/users/admin/service-notices/drafts/**",
                    "/service/users/admin/service-notices/drafts",
                    "/service/users/admin/service-notices/drafts/**")
                .access(this::isPlatformAdmin)
                .requestMatchers("/users/chat/{chatId:[0-9]+}/verify")
                .hasAnyAuthority(CONSULTANT_DEFAULT)
                .requestMatchers("/users/password/change")
                .access(
                    statisticsReaderOr(
                        StatisticsReaderAccess.PASSWORD,
                        USER_DEFAULT,
                        CONSULTANT_DEFAULT,
                        SINGLE_TENANT_ADMIN,
                        TENANT_ADMIN,
                        RESTRICTED_AGENCY_ADMIN))
                .requestMatchers("/users/twoFactorAuth", "/users/2fa/**")
                .access(
                    statisticsReaderOr(
                        StatisticsReaderAccess.APP_SECOND_FACTOR,
                        SINGLE_TENANT_ADMIN,
                        TENANT_ADMIN,
                        USER_DEFAULT,
                        CONSULTANT_DEFAULT,
                        RESTRICTED_AGENCY_ADMIN))
                .requestMatchers("/users/mobile/app/token")
                .hasAnyAuthority(
                    SINGLE_TENANT_ADMIN,
                    TENANT_ADMIN,
                    USER_DEFAULT,
                    CONSULTANT_DEFAULT,
                    RESTRICTED_AGENCY_ADMIN)
                // Only the authenticated advice seeker may promote their own Live Chat account.
                .requestMatchers(
                    "/users/live-chat-account/conversion",
                    "/service/users/live-chat-account/conversion")
                .access(this::isUnprivilegedLiveChatUser)
                // #1662 "keep account": only the advice seeker, for their own temporary account.
                .requestMatchers(
                    "/users/temporary-account/keep", "/service/users/temporary-account/keep")
                .access(this::isUnprivilegedLiveChatUser)
                // ORISO-Frontend #2976: the caller's own consent to the AI image check per room.
                // Anyone who can post a picture in a room: live-chat guests, advice seekers and
                // counsellors. The service only ever reads or writes the caller's own row; the
                // active
                // consents of a room are answered to its members only.
                .requestMatchers(
                    "/users/media-ai-consent",
                    "/users/media-ai-consent/room",
                    "/users/media-ai-consent/picture",
                    "/service/users/media-ai-consent",
                    "/service/users/media-ai-consent/room",
                    "/service/users/media-ai-consent/picture")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT)
                // The caller's own direct-link temporary account (#1476).
                .requestMatchers(
                    "/users/temporary-account",
                    "/users/temporary-account/message-retention",
                    "/service/users/temporary-account",
                    "/service/users/temporary-account/message-retention")
                .hasAuthority(USER_DEFAULT)
                // Counsellor direct links (#1475): ownership is checked in the service.
                .requestMatchers(
                    "/users/call-knocks/mine",
                    "/service/users/call-knocks/mine",
                    // ORISO-Frontend#2237: waiting in a group's waiting room; the service checks
                    // the chat permission.
                    "/users/chat/{chatId:[0-9]+}/waiting",
                    "/service/users/chat/{chatId:[0-9]+}/waiting",
                    "/users/call-knocks/mine/{knockId:[0-9]+}",
                    "/service/users/call-knocks/mine/{knockId:[0-9]+}")
                .hasAuthority(USER_DEFAULT)
                .requestMatchers(
                    "/users/call-knocks",
                    "/service/users/call-knocks",
                    "/users/call-knocks/admit-all",
                    "/service/users/call-knocks/admit-all",
                    "/users/call-knocks/{knockId:[0-9]+}/admit",
                    "/service/users/call-knocks/{knockId:[0-9]+}/admit",
                    "/users/call-knocks/{knockId:[0-9]+}/decline",
                    "/service/users/call-knocks/{knockId:[0-9]+}/decline")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/directlinks",
                    "/service/users/directlinks",
                    "/users/directlinks/{linkId:[0-9]+}",
                    "/service/users/directlinks/{linkId:[0-9]+}")
                .hasAuthority(CONSULTANT_DEFAULT)
                // ORISO-Frontend#2252: "Neuen Link senden" and invitations from a 1:1; ownership
                // of the link and of the conversation is checked in the service (404 otherwise).
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/directlinks/{linkId:[0-9]+}/renewal",
                    "/service/users/directlinks/{linkId:[0-9]+}/renewal",
                    "/users/sessions/{sessionId:[0-9]+}/direct-invitations",
                    "/service/users/sessions/{sessionId:[0-9]+}/direct-invitations")
                .hasAuthority(CONSULTANT_DEFAULT)
                // ORISO-Frontend#2356: a counsellor who holds the link joins its call only. The
                // service decides what they get; /conversations below stays for advice seekers.
                .requestMatchers(
                    "/users/invitelinks/*/staff-join", "/service/users/invitelinks/*/staff-join")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/invitelinks/*/conversations",
                    "/service/users/invitelinks/*/conversations",
                    "/users/invitelinks/*/renewal-requests",
                    "/service/users/invitelinks/*/renewal-requests")
                .hasAuthority(USER_DEFAULT)
                .requestMatchers("/users/statistics/registration")
                .hasAnyAuthority(SINGLE_TENANT_ADMIN, TENANT_ADMIN)
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/statistics/consultant",
                    "/service/users/statistics/consultant")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/sessions/{sessionId:[0-9]+}/contact-sheet-email",
                    "/service/users/sessions/{sessionId:[0-9]+}/contact-sheet-email")
                .hasAnyAuthority(USER_DEFAULT, ANONYMOUS_DEFAULT)
                // Anonymous live-chat owners set the same session-scoped alias as registered
                // askers. SessionDataService checks owner/session access before any mutation.
                .requestMatchers(HttpMethod.PUT, "/users/sessions/{sessionId:[0-9]+}/data")
                .hasAnyAuthority(USER_DEFAULT, ANONYMOUS_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET, "/users/sessions/{sessionId:[0-9]+}/enquiry/permission")
                .hasAuthority(USER_DEFAULT)
                .requestMatchers(
                    "/users/sessions/{sessionId:[0-9]+}/enquiry/new",
                    "/users/askers/consultingType/new",
                    "/users/askers/session/new",
                    "/users/account",
                    "/users/mobiletoken",
                    "/users/sessions/{sessionId:[0-9]+}/data",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/consent-preference",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/consent-preference",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/consent-rule",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/consent-rule",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}/client-consent",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}/client-consent",
                    "/users/sessions/{sessionId:[0-9]+}/supervision/opt-out",
                    "/service/users/sessions/{sessionId:[0-9]+}/supervision/opt-out")
                .hasAuthority(USER_DEFAULT)
                // FE#1876 S6: ownership and duplicate state are checked in SessionArchiveService.
                .requestMatchers(
                    HttpMethod.PUT,
                    "/users/askers/sessions/{sessionId:[0-9]+}/end-duplicate",
                    "/service/users/askers/sessions/{sessionId:[0-9]+}/end-duplicate")
                .hasAuthority(USER_DEFAULT)
                // FE#1876 S2: assignment and state are checked in the recommendation service.
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/sessions/{sessionId:[0-9]+}/further-counselling-recommendation",
                    "/service/users/sessions/{sessionId:[0-9]+}/further-counselling-recommendation")
                .hasAuthority(CONSULTANT_DEFAULT)
                /* Gate 2 consent pointer (ADR-022 decision 2). Anonymous help-seekers are the
                main case — they hold ANONYMOUS_DEFAULT, not USER_DEFAULT — but a registered
                help-seeker passes the same gate in the room. Ownership of the session is
                verified in SessionConsentService, not here. */
                .requestMatchers(
                    HttpMethod.PUT,
                    "/users/sessions/{sessionId:[0-9]+}/consent",
                    "/service/users/sessions/{sessionId:[0-9]+}/consent")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET, "/users/sessions/room", "/service/users/sessions/room")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(HttpMethod.GET, "/users/sessions/askers")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/sessions/room/{sessionId:[0-9]+}",
                    "/service/users/sessions/room/{sessionId:[0-9]+}")
                .hasAnyAuthority(ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(HttpMethod.GET, "/users/chat/room/{chatId:[0-9]+}")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET,
                    "/users/chat-series/{seriesId:[0-9]+}/occurrences",
                    "/service/users/chat-series/{seriesId:[0-9]+}/occurrences")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/sessions/open",
                    "/users/sessions/consultants/new",
                    "/users/sessions/new/{sessionId:[0-9]+}",
                    "/users/consultants/absences",
                    "/users/consultants/appointment-delegation",
                    "/service/users/consultants/appointment-delegation",
                    "/users/sessions/consultants",
                    "/users/sessions/consultants/deleted-askers",
                    "/service/users/sessions/consultants/deleted-askers",
                    "/users/sessions/consultants/deleted-askers/{formerSessionId:[0-9]+}/archive",
                    "/service/users/sessions/consultants/deleted-askers/{formerSessionId:[0-9]+}/archive",
                    "/users/sessions/teams",
                    "/conversations/askers/anonymous/{sessionId:[0-9]+}/accept",
                    "/service/conversations/askers/anonymous/{sessionId:[0-9]+}/accept",
                    "/conversations/consultants/**",
                    "/service/conversations/consultants/**",
                    "/users/case-handover/reasons",
                    "/service/users/case-handover/reasons",
                    "/users/case-handover/candidates",
                    "/service/users/case-handover/candidates",
                    "/users/case-handover/batch",
                    "/service/users/case-handover/batch",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/offers",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/offers",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/recipients",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/recipients",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}/recipient-decision",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}/recipient-decision",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}/withdraw",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/{requestId:[0-9]+}/withdraw",
                    "/users/chat-series/**",
                    "/service/users/chat-series/**",
                    "/users/agencies/{agencyId:[0-9]+}/admin-contacts",
                    "/service/users/agencies/{agencyId:[0-9]+}/admin-contacts",
                    "/users/agencies/{agencyId:[0-9]+}/contact-person",
                    "/service/users/agencies/{agencyId:[0-9]+}/contact-person",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/extend",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/extend",
                    "/users/sessions/{sessionId:[0-9]+}/case-handover/reclaim",
                    "/service/users/sessions/{sessionId:[0-9]+}/case-handover/reclaim",
                    "/users/sessions/supervision/returns",
                    "/service/users/sessions/supervision/returns",
                    "/users/sessions/{sessionId:[0-9]+}/supervisors/{supervisorId:[0-9]+}/return",
                    "/service/users/sessions/{sessionId:[0-9]+}/supervisors/{supervisorId:[0-9]+}/return",
                    "/users/sessions/{sessionId:[0-9]+}/supervisors",
                    "/users/sessions/{sessionId:[0-9]+}/supervisors/history",
                    "/service/users/sessions/{sessionId:[0-9]+}/supervisors/history",
                    "/users/sessions/{sessionId:[0-9]+}/supervisors/{supervisorId:[0-9]+}",
                    "/service/users/sessions/{sessionId:[0-9]+}/supervisors",
                    "/service/users/sessions/{sessionId:[0-9]+}/supervisors/{supervisorId:[0-9]+}",
                    "/users/sessions/{sessionId:[0-9]+}/rejection",
                    "/service/users/sessions/{sessionId:[0-9]+}/rejection",
                    "/users/sessions/{sessionId:[0-9]+}/team-discussion",
                    "/service/users/sessions/{sessionId:[0-9]+}/team-discussion",
                    "/users/sessions/{sessionId:[0-9]+}/team-discussion/join",
                    "/service/users/sessions/{sessionId:[0-9]+}/team-discussion/join")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/conversations/anonymous/{sessionId:[0-9]+}/finish",
                    "/service/conversations/anonymous/{sessionId:[0-9]+}/finish")
                .hasAnyAuthority(CONSULTANT_DEFAULT, ANONYMOUS_DEFAULT, USER_DEFAULT)
                .requestMatchers(
                    "/users/sessions/{sessionId:[0-9]+}/consultant/{consultantId:[0-9A-Za-z-]+}")
                .hasAnyAuthority(ASSIGN_CONSULTANT_TO_ENQUIRY, ASSIGN_CONSULTANT_TO_SESSION)
                .requestMatchers("/users/consultants")
                .hasAuthority(VIEW_AGENCY_CONSULTANTS)
                .requestMatchers("/users/consultants/import")
                .hasAuthority(TECHNICAL_DEFAULT)
                .requestMatchers("/users/messages/key")
                .hasAuthority(TECHNICAL_DEFAULT)
                .requestMatchers(
                    "/users/chat/new",
                    "/users/chat/v2/new",
                    "/users/chat/internal-subset",
                    "/users/chat/internal-subset/recipients",
                    "/users/chat/internal-subset/{chatId:[0-9]+}/recipients",
                    "/users/chat/internal-subset/{chatId:[0-9]+}/participants")
                .hasAuthority(CREATE_NEW_CHAT)
                .requestMatchers("/users/chat/{chatId:[0-9]+}/start")
                .hasAuthority(START_CHAT)
                .requestMatchers("/users/chat/{chatId:[0-9]+}/stop")
                .hasAuthority(STOP_CHAT)
                .requestMatchers(
                    "/users/chat/{chatId:[0-9]+}/update",
                    "/users/{matrixUserId}/chat/{chatId:[0-9]+}/ban")
                .hasAuthority(UPDATE_CHAT)
                .requestMatchers(
                    "/useradmin/identity-observations", "/service/useradmin/identity-observations")
                .access(this::canObserveIdentityOccupancy)
                .requestMatchers(
                    "/useradmin/accounts/*/status", "/service/useradmin/accounts/*/status")
                .hasAnyAuthority(
                    USER_ADMIN,
                    TENANT_ADMIN,
                    SINGLE_TENANT_ADMIN,
                    RESTRICTED_AGENCY_ADMIN,
                    CONSULTANT_UPDATE)
                .requestMatchers(HttpMethod.GET, "/useradmin/supportadmins/search")
                .hasAnyAuthority(USER_ADMIN, GLOBAL_SUPPORT_ADMIN)
                // Asked by TenantService, with the deleting admin's token, before a Träger is
                // deleted (#1466). The Träger scope is enforced in TenantDeletionBlockerService.
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/tenants/{tenantId:[0-9]+}/deletion-blockers",
                    "/service/useradmin/tenants/{tenantId:[0-9]+}/deletion-blockers")
                .hasAnyAuthority(USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                // Called by TenantService when the platform administrator deletes a Träger
                // (ORISO-Admin#1525). Only that person may empty a Träger, never a Träger admin.
                // No shape constraint on the id: Spring also reads "+5" or "0x5" as 5, and such a
                // spelling must not fall through to the /useradmin/** catch-all below.
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/tenants/{tenantId}/deletion",
                    "/service/useradmin/tenants/{tenantId}/deletion")
                .access(this::isHumanPlatformAdmin)
                .requestMatchers(HttpMethod.GET, "/useradmin/tenantadmins/search")
                .hasAnyAuthority(TENANT_ADMIN, USER_ADMIN)
                .requestMatchers(
                    "/useradmin/tenantadmins/login-emails",
                    "/service/useradmin/tenantadmins/login-emails")
                .access(this::isHumanPlatformAdmin)
                .requestMatchers(
                    "/useradmin/tenantadmins",
                    "/useradmin/tenantadmins/**",
                    "/service/useradmin/tenantadmins",
                    "/service/useradmin/tenantadmins/**")
                .hasAuthority(TENANT_ADMIN)
                .requestMatchers("/useradmin/data", "/service/useradmin/data")
                .hasAnyAuthority(SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                .requestMatchers(
                    HttpMethod.POST, "/useradmin/consultants", "/service/useradmin/consultants")
                .hasAnyAuthority(CONSULTANT_CREATE, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.PUT,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}",
                    "/service/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}")
                .hasAnyAuthority(CONSULTANT_UPDATE, TECHNICAL_DEFAULT)
                // Consultant deletion: restricted agency admins (Beratungsstellen-Admins) may
                // delete consultants of their own agencies; the agency scoping is enforced in
                // ConsultantAdminFacade#markConsultantForDeletion. Must stay above the
                // /useradmin/** catch-all to take effect (first match wins).
                .requestMatchers(
                    HttpMethod.DELETE,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}",
                    "/service/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}")
                .hasAnyAuthority(USER_ADMIN, RESTRICTED_AGENCY_ADMIN, TECHNICAL_DEFAULT)
                // The delete dialog (ORISO-Frontend#2974): the same callers, the same scoping, in
                // ConsultantDeletionFacade.
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/deletion",
                    "/service/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/deletion")
                .hasAnyAuthority(USER_ADMIN, RESTRICTED_AGENCY_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/deletion",
                    "/service/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/deletion")
                .hasAnyAuthority(USER_ADMIN, RESTRICTED_AGENCY_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.PUT,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/agencies")
                .hasAnyAuthority(CONSULTANT_UPDATE, TECHNICAL_DEFAULT)
                // Moving a counsellor to another Träger crosses the boundary between two Träger:
                // platform admin only (tenant 0 and both admin roles), not even a Träger admin.
                // No shape constraint on the id, so no spelling of it reaches the catch-all below.
                .requestMatchers(
                    HttpMethod.PUT,
                    "/useradmin/consultants/{consultantId}/tenant",
                    "/service/useradmin/consultants/{consultantId}/tenant")
                .access(this::isPlatformAdmin)
                // Repairing a missing chat identity changes the consultant, so it follows the
                // consultant-update authority rather than the /useradmin/** catch-all, which only
                // a user admin passes.
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/chat-identity",
                    "/service/useradmin/consultants/{consultantId:"
                        + UUID_PATTERN
                        + "}/chat-identity")
                .hasAnyAuthority(CONSULTANT_UPDATE, USER_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/askers/{askerId:" + UUID_PATTERN + "}/deletion/pause",
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/deletion/pause",
                    "/service/useradmin/askers/{askerId:" + UUID_PATTERN + "}/deletion/pause",
                    "/service/useradmin/consultants/{consultantId:"
                        + UUID_PATTERN
                        + "}/deletion/pause")
                .hasAnyAuthority(
                    USER_ADMIN, RESTRICTED_AGENCY_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                // Cancelling a consultant deletion: the same callers who may delete or pause it,
                // scoped to their own agencies/tenant in ConsultantAdminFacade (AdminScope).
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/consultants/{consultantId:" + UUID_PATTERN + "}/deletion/cancel",
                    "/service/useradmin/consultants/{consultantId:"
                        + UUID_PATTERN
                        + "}/deletion/cancel")
                .hasAnyAuthority(
                    USER_ADMIN, RESTRICTED_AGENCY_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/askers/deletion/reactivate",
                    "/service/useradmin/askers/deletion/reactivate")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/admins/{adminId:" + UUID_PATTERN + "}/grant-consultant-identity",
                    "/service/useradmin/admins/{adminId:"
                        + UUID_PATTERN
                        + "}/grant-consultant-identity")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/users/{userId:" + UUID_PATTERN + "}/identities",
                    "/service/useradmin/users/{userId:" + UUID_PATTERN + "}/identities")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT)
                // Contract confirmation mails across all Träger, with addresses: platform admin
                // only.
                .requestMatchers(
                    "/useradmin/dpa-confirmations",
                    "/useradmin/dpa-confirmations/**",
                    "/service/useradmin/dpa-confirmations",
                    "/service/useradmin/dpa-confirmations/**")
                .access(this::isPlatformAdmin)
                // Read-only statistics accounts (ORISO-UserService#1666): managed by platform
                // admins
                // only. Must precede the generic /useradmin/** rule, which Träger admins also pass.
                .requestMatchers(
                    "/useradmin/statisticsreaders",
                    "/useradmin/statisticsreaders/**",
                    "/service/useradmin/statisticsreaders",
                    "/service/useradmin/statisticsreaders/**")
                .access(this::isPlatformAdmin)
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/statistics/dashboard",
                    "/service/useradmin/statistics/dashboard")
                .access(
                    (authentication, context) ->
                        new AuthorizationDecision(
                            hasAnyAuthority(
                                    authentication,
                                    USER_ADMIN,
                                    TENANT_ADMIN,
                                    SINGLE_TENANT_ADMIN,
                                    RESTRICTED_AGENCY_ADMIN)
                                || isPlatformStatisticsReader(authentication)))
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/statistics/tutorials",
                    "/service/useradmin/statistics/tutorials")
                .access(
                    (authentication, context) ->
                        new AuthorizationDecision(
                            hasAnyAuthority(authentication, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                                || isPlatformStatisticsReader(authentication)))
                // Global statistics settings and their protocol (OBP #93): platform admins only.
                // Must precede the generic /useradmin/** rule, which a Träger admin also passes.
                .requestMatchers(
                    "/useradmin/statistics/settings",
                    "/useradmin/statistics/settings/**",
                    "/service/useradmin/statistics/settings",
                    "/service/useradmin/statistics/settings/**")
                .access(this::isPlatformAdmin)
                // An admin's own list sorts (#1263): every admin role that sees a user list keeps
                // its own; the data is always the caller's, so no other access widens.
                // The platform admin's own Erstantwort texts (Settings → Begrüßung), above the
                // built-in default. Must precede the generic /useradmin/** rule.
                .requestMatchers(
                    "/useradmin/erstantwort/platform", "/service/useradmin/erstantwort/platform")
                .access(this::isPlatformAdmin)
                // Platform default Erstantwort texts for the Träger editor (Admin#601); read-only.
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/erstantwort/defaults",
                    "/service/useradmin/erstantwort/defaults")
                .hasAnyAuthority(
                    USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                .requestMatchers("/useradmin/list-preferences", "/useradmin/list-preferences/**")
                .hasAnyAuthority(
                    USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                // A Beratungsstelle's own Erstantwort texts (ADR-018 §6). Every admin role reaches
                // it; the controller narrows to the caller's AdminScope.
                .requestMatchers(
                    "/useradmin/erstantwort/agencies/{agencyId:[0-9]+}",
                    "/service/useradmin/erstantwort/agencies/{agencyId:[0-9]+}")
                .hasAnyAuthority(
                    USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                // Deleting a Beratungsstelle (ORISO-Admin#1524): the preview and the cascade
                // AgencyService calls with the deleting admin's token. Träger and platform admins
                // only, as for deleting the Beratungsstelle itself; AgencyDeletionCascadeService
                // narrows to the caller's AdminScope.
                .requestMatchers(
                    "/useradmin/agencies/{agencyId:[0-9]+}/deletion",
                    "/service/useradmin/agencies/{agencyId:[0-9]+}/deletion")
                .hasAnyAuthority(USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                // Stamp before a case sharing setting change (#1797). Every admin who may change
                // the setting in AgencyService reaches it; the facade narrows to the AdminScope.
                .requestMatchers(
                    HttpMethod.POST,
                    "/useradmin/agencies/{agencyId:[0-9]+}/casesharingstamp",
                    "/service/useradmin/agencies/{agencyId:[0-9]+}/casesharingstamp")
                .hasAnyAuthority(
                    USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                // Contact person per counselling centre and Träger (ORISO-Admin#1534). Every admin
                // role reaches it; ContactPersonAdminService narrows to the caller's AdminScope
                // (agency admins: own centres only, never the Träger default).
                .requestMatchers(
                    "/useradmin/agencies/{agencyId:[0-9]+}/contactperson",
                    "/useradmin/agencies/{agencyId:[0-9]+}/contactperson/candidates",
                    "/useradmin/agencycontacts/coverage",
                    "/service/useradmin/agencies/{agencyId:[0-9]+}/contactperson",
                    "/service/useradmin/agencies/{agencyId:[0-9]+}/contactperson/candidates",
                    "/service/useradmin/agencycontacts/coverage")
                .hasAnyAuthority(
                    USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                // Journeys (ADR-036 part E, #1689): every admin reads the platform journeys and
                // the layers within its reach (the controller narrows by AdminScope); only the
                // platform admin writes platform journeys. Must precede the /useradmin/** rule.
                .requestMatchers(
                    HttpMethod.PUT,
                    "/useradmin/journeys/platform/*",
                    "/service/useradmin/journeys/platform/*")
                .access(this::isPlatformAdmin)
                .requestMatchers(
                    HttpMethod.DELETE,
                    "/useradmin/journeys/platform/*",
                    "/service/useradmin/journeys/platform/*")
                .access(this::isPlatformAdmin)
                .requestMatchers(
                    "/useradmin/journeys/platform",
                    "/service/useradmin/journeys/platform",
                    "/useradmin/journeys/tenants/{tenantId:[0-9]+}/layers",
                    "/useradmin/journeys/tenants/{tenantId:[0-9]+}/layers/*",
                    "/service/useradmin/journeys/tenants/{tenantId:[0-9]+}/layers",
                    "/service/useradmin/journeys/tenants/{tenantId:[0-9]+}/layers/*",
                    "/useradmin/journeys/agencies/{agencyId:[0-9]+}/layers",
                    "/useradmin/journeys/agencies/{agencyId:[0-9]+}/layers/*",
                    "/service/useradmin/journeys/agencies/{agencyId:[0-9]+}/layers",
                    "/service/useradmin/journeys/agencies/{agencyId:[0-9]+}/layers/*")
                .hasAnyAuthority(
                    USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN)
                .requestMatchers(
                    "/useradmin/tenants/{tenantId:[0-9]+}/contactperson",
                    "/useradmin/tenants/{tenantId:[0-9]+}/contactperson/candidates",
                    "/service/useradmin/tenants/{tenantId:[0-9]+}/contactperson",
                    "/service/useradmin/tenants/{tenantId:[0-9]+}/contactperson/candidates")
                .hasAnyAuthority(USER_ADMIN, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                // ADR-049: the "Löschen" values and the configuration log. Every admin role reads
                // them (D4); only the platform admin changes a value.
                .requestMatchers(
                    HttpMethod.GET,
                    "/useradmin/deletion-settings",
                    "/service/useradmin/deletion-settings",
                    "/useradmin/configuration-changes",
                    "/service/useradmin/configuration-changes")
                .hasAnyAuthority(
                    USER_ADMIN,
                    TENANT_ADMIN,
                    SINGLE_TENANT_ADMIN,
                    RESTRICTED_AGENCY_ADMIN,
                    CONSULTANT_CREATE,
                    GLOBAL_SUPPORT_ADMIN)
                .requestMatchers(
                    "/useradmin/deletion-settings",
                    "/service/useradmin/deletion-settings",
                    "/useradmin/configuration-changes",
                    "/service/useradmin/configuration-changes")
                .access(this::isPlatformAdmin)
                .requestMatchers(
                    "/useradmin", "/useradmin/**", "/service/useradmin", "/service/useradmin/**")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers("/users/consultants/search")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT)
                .requestMatchers("/users/supervisors/logs", "/service/users/supervisors/logs")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                .requestMatchers(
                    "/users/case-handover/reason-policies",
                    "/service/users/case-handover/reason-policies")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                .requestMatchers("/users/case-handover/logs", "/service/users/case-handover/logs")
                .hasAnyAuthority(USER_ADMIN, TECHNICAL_DEFAULT, TENANT_ADMIN, SINGLE_TENANT_ADMIN)
                // ORISO-Admin#1368: the platform and Träger admins; the service keeps a Träger
                // admin to the accounts of their own Träger. Agency admins stay out.
                .requestMatchers(
                    "/users/inactive-accounts/audit-logs",
                    "/service/users/inactive-accounts/audit-logs")
                .access(this::canAccessInactiveAccountAuditLogs)
                .requestMatchers(
                    HttpMethod.POST,
                    "/users/deletion-audit-logs",
                    "/service/users/deletion-audit-logs")
                .access(this::canReportDeletion)
                .requestMatchers("/users/deletion-audit-logs", "/service/users/deletion-audit-logs")
                .access(this::canAccessPlatformAuditLogs)
                .requestMatchers(
                    "/users/calendar/group-appointments",
                    "/service/users/calendar/group-appointments")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/calendar/group-appointments/{appointmentId}",
                    "/service/users/calendar/group-appointments/{appointmentId}")
                .hasAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/calendar/group-appointments/{appointmentId}/accept",
                    "/service/users/calendar/group-appointments/{appointmentId}/accept")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/calendar/group-appointments/{appointmentId}/decline",
                    "/service/users/calendar/group-appointments/{appointmentId}/decline")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/calendar/group-appointments/{appointmentId}/join",
                    "/service/users/calendar/group-appointments/{appointmentId}/join")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                // Calendar (ADR-032): an asker reads only their own; everything else is a
                // counsellor's, and CalendarService decides whose calendar may be looked at.
                .requestMatchers(
                    HttpMethod.GET, "/users/calendar/entries", "/service/users/calendar/entries")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/calendar/colleagues",
                    "/service/users/calendar/colleagues",
                    "/users/calendar/colleagues/{consultantId}/entries",
                    "/service/users/calendar/colleagues/{consultantId}/entries",
                    "/users/calendar/blockers",
                    "/service/users/calendar/blockers",
                    "/users/calendar/blockers/{blockerId}",
                    "/service/users/calendar/blockers/{blockerId}",
                    "/users/calendar/sync",
                    "/service/users/calendar/sync",
                    "/users/calendar/sync/feed/reset",
                    "/service/users/calendar/sync/feed/reset",
                    "/users/calendar/sync/import",
                    "/service/users/calendar/sync/import",
                    "/users/calendar/working-hours",
                    "/service/users/calendar/working-hours",
                    "/users/calendar/consultation-hours",
                    "/service/users/calendar/consultation-hours",
                    "/users/calendar/consultation-hours/once",
                    "/service/users/calendar/consultation-hours/once",
                    "/users/calendar/consultation-hours/once/{onceId}",
                    "/service/users/calendar/consultation-hours/once/{onceId}",
                    "/users/calendar/working-hours/exceptions/{date}",
                    "/service/users/calendar/working-hours/exceptions/{date}",
                    "/users/calendar/proposals",
                    "/service/users/calendar/proposals",
                    "/users/calendar/proposals/{proposalId}",
                    "/service/users/calendar/proposals/{proposalId}",
                    "/users/calendar/proposals/{proposalId}/accept",
                    "/service/users/calendar/proposals/{proposalId}/accept",
                    "/users/calendar/proposals/{proposalId}/decline",
                    "/service/users/calendar/proposals/{proposalId}/decline",
                    "/users/calendar/invitation-appointments/{appointmentId}",
                    "/service/users/calendar/invitation-appointments/{appointmentId}",
                    "/users/calendar/colleague-appointments",
                    "/service/users/calendar/colleague-appointments",
                    "/users/calendar/colleague-appointments/{appointmentId}",
                    "/service/users/calendar/colleague-appointments/{appointmentId}",
                    "/users/calendar/colleague-appointments/{appointmentId}/accept",
                    "/service/users/calendar/colleague-appointments/{appointmentId}/accept",
                    "/users/calendar/colleague-appointments/{appointmentId}/decline",
                    "/service/users/calendar/colleague-appointments/{appointmentId}/decline",
                    "/users/calendar/auto-accept",
                    "/service/users/calendar/auto-accept")
                .hasAuthority(CONSULTANT_DEFAULT)
                // 1:1 appointments (ORISO-Frontend#1960): who may do what is decided per session in
                // SessionAppointmentService.
                .requestMatchers(
                    "/users/sessions/{sessionId:[0-9]+}/appointments",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/summary",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/summary",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/reminder",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/reminder",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/cancel",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/cancel",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/confirm",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/confirm",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/decline",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/decline",
                    "/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/expiry-notice",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointments/{appointmentId}/expiry-notice",
                    "/users/sessions/{sessionId:[0-9]+}/appointment-slots",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointment-slots",
                    "/users/sessions/{sessionId:[0-9]+}/appointment-slots/booking",
                    "/service/users/sessions/{sessionId:[0-9]+}/appointment-slots/booking",
                    "/users/appointments/upcoming",
                    "/service/users/appointments/upcoming")
                .hasAnyAuthority(USER_DEFAULT, ANONYMOUS_DEFAULT, CONSULTANT_DEFAULT)
                // ORISO-Frontend#2974, ADR-049: an advice seeker deletes their own chat; it goes
                // into the archive first. SessionDeleteService checks whose chat it is. Only
                // DELETE opens: archiving stays the counsellor's.
                .requestMatchers(HttpMethod.DELETE, "/users/sessions/{sessionId:[0-9]+}")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/consultants/sessions/{sessionId:[0-9]+}",
                    "/users/consultants/sessions/{sessionId:[0-9]+}/enquiry/opened",
                    "/users/sessions/{sessionId:[0-9]+}/archive",
                    "/users/sessions/{sessionId:[0-9]+}")
                .hasAnyAuthority(CONSULTANT_DEFAULT)
                .requestMatchers(
                    "/users/sessions/{sessionId:[0-9]+}/dearchive", "/users/mails/reassignment")
                .hasAnyAuthority(USER_DEFAULT, CONSULTANT_DEFAULT)
                .requestMatchers("/userstatistics", "/userstatistics/**")
                .hasAuthority(TECHNICAL_DEFAULT)
                .requestMatchers(HttpMethod.GET, "/actuator/health")
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/health/*")
                .permitAll()
                .requestMatchers(HttpMethod.POST, "/actuator/loggers")
                .permitAll()
                .requestMatchers(HttpMethod.POST, "/actuator/loggers/*")
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/users/availability/{username}")
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/users/{username}")
                .hasAuthority(TECHNICAL_DEFAULT)
                .anyRequest()
                .denyAll());

    http.oauth2ResourceServer(
        oauth2 -> oauth2.jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)));
    return http.build();
  }

  @Bean
  public WebSecurityCustomizer webSecurityCustomizer() {
    return web -> web.ignoring().requestMatchers("/actuator/**", "/users/availability/**");
  }

  @Bean
  public JwtDecoder jwtDecoder(IdentityConfig identityConfig) {
    return NimbusJwtDecoder.withJwkSetUri(identityConfig.getOpenIdConnectUrl("certs")).build();
  }

  @Bean
  public Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter(
      RoleAuthorizationAuthorityMapper authorityMapper) {
    return jwt -> {
      Collection<GrantedAuthority> authorities = grantedAuthorities(jwt, authorityMapper);
      return new JwtAuthenticationToken(jwt, authorities, principalName(jwt));
    };
  }

  /**
   * Adds additional filter for tenant feature if enabled that sets tenant_id into current thread.
   *
   * @param http - http security
   */
  private void enableTenantFilterIfMultitenancyEnabled(HttpSecurity http) {
    if (multitenancy && tenantFilter != null) {
      http.addFilterAfter(tenantFilter, SecurityContextHolderAwareRequestFilter.class);
    }
  }

  private Collection<GrantedAuthority> grantedAuthorities(
      Jwt jwt, RoleAuthorizationAuthorityMapper authorityMapper) {
    var authorities = new HashSet<GrantedAuthority>();
    Collection<GrantedAuthority> jwtAuthorities = jwtGrantedAuthoritiesConverter.convert(jwt);
    if (jwtAuthorities != null) {
      authorities.addAll(jwtAuthorities);
    }

    Set<GrantedAuthority> roleAuthorities =
        KeycloakRoles.of(jwt.getClaims()).stream()
            .map(SimpleGrantedAuthority::new)
            .collect(Collectors.toSet());
    authorities.addAll(authorityMapper.mapAuthorities(roleAuthorities));
    return authorities;
  }

  private AuthorizationDecision canObserveIdentityOccupancy(
      Supplier<? extends Authentication> authenticationSupplier,
      RequestAuthorizationContext requestContext) {
    Authentication authentication = authenticationSupplier.get();
    if (!(authentication instanceof JwtAuthenticationToken jwtAuthentication)
        || !authentication.isAuthenticated()) {
      return new AuthorizationDecision(false);
    }
    Set<String> roles = KeycloakRoles.of(jwtAuthentication.getToken().getClaims());
    boolean technical =
        roles.contains(UserRole.TECHNICAL.getValue())
            || roles.contains(UserRole.NOTIFICATIONS_TECHNICAL.getValue())
            || authentication.getAuthorities().stream()
                .anyMatch(
                    authority ->
                        TECHNICAL_DEFAULT.equals(authority.getAuthority())
                            || de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue
                                .NOTIFICATIONS_TECHNICAL
                                .equals(authority.getAuthority()));
    boolean userAdmin =
        authentication.getAuthorities().stream()
            .anyMatch(authority -> USER_ADMIN.equals(authority.getAuthority()));
    return new AuthorizationDecision(
        !technical
            && userAdmin
            && roles.contains(UserRole.USER_ADMIN.getValue())
            && isPlatformAdmin(authenticationSupplier, requestContext).isGranted());
  }

  private AuthorizationDecision canAccessPlatformAuditLogs(
      Supplier<? extends Authentication> authenticationSupplier,
      RequestAuthorizationContext requestContext) {
    Authentication authentication = authenticationSupplier.get();
    boolean isTechnicalAccount =
        authentication.getAuthorities().stream()
            .anyMatch(authority -> TECHNICAL_DEFAULT.equals(authority.getAuthority()));

    if (isTechnicalAccount) {
      return new AuthorizationDecision(true);
    }

    return isPlatformAdmin(authenticationSupplier, requestContext);
  }

  /**
   * The inactivity log (ORISO-Admin#1368): what {@link #canAccessPlatformAuditLogs} admits, plus a
   * Träger admin of a concrete Träger. A Beratungsstellen-Admin (restricted-agency-admin without
   * agency-admin) never qualifies, whatever else it holds; tenant 0 or no tenant is not a Träger.
   */
  private AuthorizationDecision canAccessInactiveAccountAuditLogs(
      Supplier<? extends Authentication> authenticationSupplier,
      RequestAuthorizationContext requestContext) {
    if (canAccessPlatformAuditLogs(authenticationSupplier, requestContext).isGranted()) {
      return new AuthorizationDecision(true);
    }
    if (!(authenticationSupplier.get() instanceof JwtAuthenticationToken jwtAuthentication)
        || !jwtAuthentication.isAuthenticated()) {
      return new AuthorizationDecision(false);
    }
    Jwt jwt = jwtAuthentication.getToken();
    Set<String> roles = KeycloakRoles.of(jwt.getClaims());
    boolean tenantAdmin =
        roles.contains(UserRole.TENANT_ADMIN.getValue())
            || roles.contains(UserRole.SINGLE_TENANT_ADMIN.getValue());
    boolean restrictedAgencyAdmin =
        roles.contains(UserRole.RESTRICTED_AGENCY_ADMIN.getValue())
            && !roles.contains(UserRole.AGENCY_ADMIN.getValue());
    return new AuthorizationDecision(
        tenantAdmin && !restrictedAgencyAdmin && isConcreteTenant(jwt));
  }

  /**
   * A Träger, not the platform (0) and not missing: an integral {@code Integer}/{@code Long} claim
   * or a string {@link Long#parseLong} reads, above 0. "4.0", "4E0", fractions and overflow fail.
   */
  private static boolean isConcreteTenant(Jwt jwt) {
    Object tenantId = jwt.getClaims().get("tenantId");
    if (tenantId instanceof Integer || tenantId instanceof Long) {
      return ((Number) tenantId).longValue() > 0;
    }
    if (tenantId instanceof String text) {
      try {
        return Long.parseLong(text) > 0;
      } catch (NumberFormatException notALong) {
        return false;
      }
    }
    return false;
  }

  /**
   * Who may report an agency or tenant deletion: everyone AgencyService and TenantService let
   * delete one. The plain agency-admin role maps to no authority here but may delete a
   * Beratungsstelle in AgencyService, so it is checked as a realm role.
   */
  private AuthorizationDecision canReportDeletion(
      Supplier<? extends Authentication> authenticationSupplier,
      RequestAuthorizationContext requestContext) {
    Authentication authentication = authenticationSupplier.get();
    Set<String> allowed =
        Set.of(TECHNICAL_DEFAULT, TENANT_ADMIN, SINGLE_TENANT_ADMIN, RESTRICTED_AGENCY_ADMIN);
    if (authentication.getAuthorities().stream()
        .anyMatch(authority -> allowed.contains(authority.getAuthority()))) {
      return new AuthorizationDecision(true);
    }
    if (!(authentication instanceof JwtAuthenticationToken jwtAuthentication)) {
      return new AuthorizationDecision(false);
    }
    return new AuthorizationDecision(
        KeycloakRoles.of(jwtAuthentication.getToken().getClaims())
            .contains(UserRole.AGENCY_ADMIN.getValue()));
  }

  private AuthorizationDecision isUnprivilegedLiveChatUser(
      Supplier<? extends Authentication> supplier, RequestAuthorizationContext context) {
    var auth = supplier.get();
    if (auth == null || !auth.isAuthenticated()) return new AuthorizationDecision(false);
    var authorities =
        auth.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .collect(Collectors.toSet());
    return new AuthorizationDecision(
        authorities.contains(USER_DEFAULT)
            && java.util.Collections.disjoint(
                authorities,
                Set.of(
                    CONSULTANT_DEFAULT,
                    USER_ADMIN,
                    SINGLE_TENANT_ADMIN,
                    TENANT_ADMIN,
                    RESTRICTED_AGENCY_ADMIN,
                    GLOBAL_SUPPORT_ADMIN,
                    TECHNICAL_DEFAULT,
                    NOTIFICATIONS_TECHNICAL)));
  }

  /**
   * Authenticated-only routes stay closed to a pure statistics reader (#1666): its tenant-0 token
   * switches the tenant filter off, so an "any authenticated user" route would read across Träger.
   */
  private AuthorizationDecision authenticatedButNotStatisticsReaderOnly(
      Supplier<? extends Authentication> authenticationSupplier,
      RequestAuthorizationContext requestContext) {
    var authentication = authenticationSupplier.get();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      return new AuthorizationDecision(false);
    }
    var authorities =
        authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .filter(authority -> authority.startsWith(Authority.AuthorityValue.PREFIX))
            .toList();
    boolean onlyStatisticsReader =
        authorities.contains(STATISTICS_READER)
            && authorities.stream().allMatch(STATISTICS_READER::equals);
    return new AuthorizationDecision(!onlyStatisticsReader);
  }

  private static boolean hasAnyAuthority(
      Supplier<? extends Authentication> authenticationSupplier, String... authorities) {
    Set<String> wanted = Set.of(authorities);
    return authenticationSupplier.get().getAuthorities().stream()
        .anyMatch(authority -> wanted.contains(authority.getAuthority()));
  }

  private AuthorizationManager<RequestAuthorizationContext> statisticsReaderOr(
      RequestMatcher readerRoute, String... otherAuthorities) {
    return (authentication, context) ->
        new AuthorizationDecision(
            hasAnyAuthority(authentication, otherAuthorities)
                || (readerRoute.matches(context.getRequest())
                    && isPlatformStatisticsReader(authentication)));
  }

  /**
   * ORISO-UserService#1666: the read-only statistics account. Needs the authority, the realm role
   * and the platform tenant 0 together; any one alone is not enough.
   */
  private boolean isPlatformStatisticsReader(
      Supplier<? extends Authentication> authenticationSupplier) {
    if (!(authenticationSupplier.get() instanceof JwtAuthenticationToken jwtAuthentication)) {
      return false;
    }
    Jwt jwt = jwtAuthentication.getToken();
    return hasAnyAuthority(authenticationSupplier, STATISTICS_READER)
        && StatisticsReaderAccess.hasRealmRole(jwt.getClaims())
        && isPlatformTenant(jwt);
  }

  private AuthorizationDecision isPlatformAdmin(
      Supplier<? extends Authentication> authenticationSupplier,
      RequestAuthorizationContext requestContext) {
    if (!(authenticationSupplier.get() instanceof JwtAuthenticationToken jwtAuthentication)) {
      return new AuthorizationDecision(false);
    }

    Jwt jwt = jwtAuthentication.getToken();
    Set<String> roles = KeycloakRoles.of(jwt.getClaims());
    boolean hasPlatformAdminRoles =
        roles.contains(UserRole.AGENCY_ADMIN.getValue())
            && roles.contains(UserRole.TENANT_ADMIN.getValue());

    return new AuthorizationDecision(hasPlatformAdminRoles && isPlatformTenant(jwt));
  }

  private AuthorizationDecision isHumanPlatformAdmin(
      Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
    return new AuthorizationDecision(
        authentication.get() instanceof JwtAuthenticationToken caller
            && caller.isAuthenticated()
            && caller.getToken().getClaims().get("azp") instanceof String authorizedParty
            && !authorizedParty.isBlank()
            && authorizedParty.equals(appClientId)
            && hasAnyAuthority(authentication, TENANT_ADMIN)
            && isPlatformAdmin(authentication, context).isGranted());
  }

  private boolean isPlatformTenant(Jwt jwt) {
    Object tenantId = jwt.getClaims().get("tenantId");
    if (tenantId instanceof Number number) {
      try {
        return new BigDecimal(number.toString()).compareTo(BigDecimal.ZERO) == 0;
      } catch (NumberFormatException ignored) {
        return false;
      }
    }
    return tenantId != null && "0".equals(tenantId.toString());
  }

  private String principalName(Jwt jwt) {
    String principal = jwt.getClaimAsString(principalAttribute);
    return principal == null ? jwt.getSubject() : principal;
  }

  /** Absent repository (web-slice tests) means "not deleted"; FE#2550. */
  private static java.util.function.Predicate<String> deletionStarted(
      org.springframework.beans.factory.ObjectProvider<
              de.caritas.cob.userservice.api.port.out.UserRepository>
          users) {
    return userId -> {
      var repository = users.getIfAvailable();
      return repository != null && repository.isTemporaryAccountDeletionStarted(userId);
    };
  }
}
