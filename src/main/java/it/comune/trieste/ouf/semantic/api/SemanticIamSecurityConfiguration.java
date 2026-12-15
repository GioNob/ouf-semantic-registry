package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TrustedPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="ouf.iam.enabled",havingValue="true")
public class SemanticIamSecurityConfiguration {
  @Bean
  JwtDecoder jwtDecoder(
      @Value("${ouf.iam.issuer}") String issuer,
      @Value("${ouf.iam.audience}") String audience) {
    if(issuer==null||issuer.isBlank()||audience==null||audience.isBlank())
      throw new IllegalStateException("OUF IAM issuer and audience are required");
    var decoder=NimbusJwtDecoder.withIssuerLocation(issuer).build();
    OAuth2TokenValidator<Jwt> issuerValidator=JwtValidators.createDefaultWithIssuer(issuer);
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(issuerValidator,requiredAudienceValidator(audience)));
    return decoder;
  }

  static OAuth2TokenValidator<Jwt> requiredAudienceValidator(String audience){
    if(audience==null||audience.isBlank())throw new IllegalArgumentException("required audience is blank");
    return jwt->jwt.getAudience().contains(audience)
        ? OAuth2TokenValidatorResult.success()
        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token","required OUF audience missing",null));
  }

  @Bean
  Converter<Jwt,? extends AbstractAuthenticationToken> trustedJwtAuthenticationConverter(
      @Value("${ouf.iam.audience}") String audience,
      @Value("${ouf.iam.actor-type-claim:ouf_actor_type}") String actorTypeClaim){
    return jwt->{
      String subject=text(jwt.getClaim("ouf_subject"));
      if(subject==null)subject=jwt.getSubject();
      String tenant=text(jwt.getClaim("tenant_id"));
      String actorText=text(jwt.getClaim(actorTypeClaim));
      String acr=text(jwt.getClaim("acr"));
      if(subject==null||tenant==null||actorText==null||acr==null)
        throw new IllegalArgumentException("required OUF identity claims are missing");
      PrincipalContext.ActorType actorType;
      try{actorType=PrincipalContext.ActorType.valueOf(actorText);}
      catch(IllegalArgumentException e){throw new IllegalArgumentException("invalid OUF actor type",e);}
      String servicePrincipal=null;
      if(actorType==PrincipalContext.ActorType.SERVICE||actorType==PrincipalContext.ActorType.AI_AGENT){
        servicePrincipal=text(jwt.getClaim("client_id"));
        if(servicePrincipal==null)servicePrincipal=text(jwt.getClaim("azp"));
      }
      if(actorType==PrincipalContext.ActorType.SERVICE&&servicePrincipal==null)
        throw new IllegalArgumentException("service principal claim is required");
      Set<String> scopes=stringSet(jwt.getClaim("scope"));
      Set<String> amr=stringSet(jwt.getClaim("amr"));
      Instant authenticatedAt=instant(jwt.getClaim("auth_time"));
      var claims=new PrincipalContext.IdentityClaims(externalRoles(jwt),acr,amr,authenticatedAt);
      var context=new PrincipalContext(subject,tenant,actorType,servicePrincipal,acr,
          jwt.getIssuer().toString(),audience,scopes,claims);
      Set<GrantedAuthority> authorities=new LinkedHashSet<>();
      for(String scope:scopes)authorities.add(new SimpleGrantedAuthority("SCOPE_"+scope));
      return new TrustedJwtAuthenticationToken(jwt,new TrustedPrincipal(context),authorities);
    };
  }

  static org.springframework.security.web.csrf.CookieCsrfTokenRepository recoveryCsrfTokens() {
    var tokens = org.springframework.security.web.csrf.CookieCsrfTokenRepository.withHttpOnlyFalse();
    tokens.setCookieName("__Host-OUF-SEM-XSRF");
    tokens.setCookieCustomizer(cookie -> cookie.path("/").secure(true).sameSite("Strict"));
    return tokens;
  }

  static boolean requiresRecoveryCsrf(HttpServletRequest request) {
    return "POST".equals(request.getMethod())
        && request.getRequestURI().equals(request.getContextPath() + RowModelRecoveryApi.PATH);
  }

  @Bean
  SecurityFilterChain semanticIamSecurityFilterChain(
      HttpSecurity http,
      @Value("${ouf.semantic.row-model.v2-enabled:false}") boolean recovery,
      Converter<Jwt,? extends AbstractAuthenticationToken> converter) throws Exception {
    http.csrf(csrf -> csrf.csrfTokenRepository(recoveryCsrfTokens())
        .csrfTokenRequestHandler(new org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler())
        .requireCsrfProtectionMatcher(SemanticIamSecurityConfiguration::requiresRecoveryCsrf));
    http.sessionManagement(session->session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
    http.authorizeHttpRequests(auth->auth.anyRequest().permitAll());
    http.oauth2ResourceServer(oauth->oauth.jwt(jwt->jwt.jwtAuthenticationConverter(converter)));
    http.addFilterAfter(new TrustedBearerPrincipalBridgeFilter(recovery),BearerTokenAuthenticationFilter.class);
    return http.build();
  }

  private static String text(Object value){
    if(value==null)return null;
    String text=String.valueOf(value).trim();
    return text.isEmpty()?null:text;
  }

  private static Set<String> stringSet(Object value){
    if(value==null)return Set.of();
    if(value instanceof String s){
      if(s.isBlank())return Set.of();
      var out=new LinkedHashSet<String>();
      for(String item:s.trim().split("\\s+"))if(!item.isBlank())out.add(item);
      return Set.copyOf(out);
    }
    if(value instanceof Collection<?> values){
      var out=new LinkedHashSet<String>();
      for(Object item:values){String t=text(item);if(t!=null)out.add(t);}
      return Set.copyOf(out);
    }
    return Set.of();
  }

  // Same canonical/legacy claim contract as Onboarding; roles never come from headers.
  private static Set<String> externalRoles(Jwt jwt) {
    Object canonical=jwt.getClaim("externalRoleRefs"),legacy=jwt.getClaim("external_role_refs");
    var roles=roleArray(canonical!=null?canonical:legacy);
    if(canonical!=null&&legacy!=null&&!roles.equals(roleArray(legacy)))throw invalidRoles();
    return roles;
  }
  private static org.springframework.security.oauth2.core.OAuth2AuthenticationException invalidRoles() {
    return new org.springframework.security.oauth2.core.OAuth2AuthenticationException(new OAuth2Error("invalid_token","invalid external role claims",null));
  }
  private static Set<String> roleArray(Object raw) {
    if(raw==null)return Set.of();
    if(!(raw instanceof Collection<?> values)||values.size()>32)throw invalidRoles();
    var roles=new LinkedHashSet<String>();
    for(Object value:values) {
      if(!(value instanceof String role)||!role.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}")||!roles.add(role))throw invalidRoles();
    }
    return Set.copyOf(roles);
  }

  private static Instant instant(Object value){
    if(value instanceof Instant i)return i;
    if(value instanceof Number n)return Instant.ofEpochSecond(n.longValue());
    return null;
  }

  static final class TrustedJwtAuthenticationToken extends AbstractAuthenticationToken {
    private final Jwt jwt;private final TrustedPrincipal principal;
    TrustedJwtAuthenticationToken(Jwt jwt,TrustedPrincipal principal,Collection<? extends GrantedAuthority> authorities){
      super(authorities);this.jwt=jwt;this.principal=principal;setAuthenticated(true);
    }
    Jwt jwt(){return jwt;}
    @Override public Object getCredentials(){return "";}
    @Override public TrustedPrincipal getPrincipal(){return principal;}
    @Override public String getName(){return principal.getName();}
  }

  static final class TrustedBearerPrincipalBridgeFilter extends OncePerRequestFilter {
    private final boolean recovery;
    TrustedBearerPrincipalBridgeFilter(boolean recovery) { this.recovery = recovery; }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
        throws ServletException,IOException {
      var authentication=SecurityContextHolder.getContext().getAuthentication();
      if(authentication!=null&&authentication.isAuthenticated()
          &&authentication.getPrincipal() instanceof TrustedPrincipal principal) {
        request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,principal);
        if (recovery && authentication instanceof TrustedJwtAuthenticationToken trusted
            && trusted.jwt().getClaims().containsKey("source_id")) {
          // A malformed claim is never an absent claim.
          Object source = trusted.jwt().getClaims().get("source_id");
          request.setAttribute(RowModelApi.SOURCE, source instanceof String id ? id : Boolean.FALSE);
        }
        if (recovery && "GET".equals(request.getMethod())
            && request.getRequestURI().startsWith(request.getContextPath() + "/api/trusted-human/v1/")
            && principal.context().actorType() == PrincipalContext.ActorType.HUMAN
            && principal.context().scopes().contains(RowModelRecoveryApi.RETRY)
            && request.getAttribute(org.springframework.security.web.csrf.CsrfToken.class.getName())
                instanceof org.springframework.security.web.csrf.CsrfToken csrf) {
          csrf.getToken(); // Materialize the deferred cookie on the trusted same-origin surface.
          response.setHeader("Cache-Control", "no-store");
        }
      }
      chain.doFilter(request,response);
    }
  }
}

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="ouf.iam.enabled",havingValue="false",matchIfMissing=true)
class SemanticIamDisabledSecurityConfiguration {
  @Bean
  SecurityFilterChain semanticIamDisabledSentinelSecurityFilterChain(HttpSecurity http) throws Exception {
    http.securityMatcher("/__ouf/iam-disabled/**");
    http.csrf(csrf->csrf.disable());
    http.authorizeHttpRequests(auth->auth.anyRequest().denyAll());
    return http.build();
  }
}
