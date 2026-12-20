/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.apigee.callouts;

import com.apigee.flow.execution.ExecutionContext;
import com.apigee.flow.execution.ExecutionResult;
import com.apigee.flow.message.MessageContext;
import com.google.apigee.callouts.util.GlobMatcher;
import com.google.apigee.callouts.util.StrictJson;
import com.google.apigee.callouts.util.VarCache;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless, thread-safe Java Callout consolidating the 3 authentication and persona resolution
 * scripts:
 * <ul>
 *   <li>{@code extract_auth_credentials} (replaces {@code extract_auth_credentials.js})</li>
 *   <li>{@code resolve_auth_persona} (replaces {@code resolve_auth_persona.js})</li>
 *   <li>{@code restore_request_payload} (replaces {@code restore_request_payload.js})</li>
 * </ul>
 */
public final class AuthAndPersonaCallout extends BaseCallout {

  private static final long NO_UPSTREAM_EXPIRY = Long.MIN_VALUE;

  private static final Pattern SPIFFE_FULL_PATTERN =
      Pattern.compile(
          "^principal://([^/]+)/resources/([^/]+)/projects/([^/]+)/locations/([^/]+)/(.+)$",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern SA_PROJECT_PATTERN =
      Pattern.compile("@([^.]+)\\.iam\\.gserviceaccount\\.com$", Pattern.CASE_INSENSITIVE);

  private static final Pattern SAFE_PERSONA_NAME_PATTERN =
      Pattern.compile("^[A-Za-z0-9._-]+$");

  public AuthAndPersonaCallout(Map properties) {
    super(properties);
  }

  @Override
  public String getVarprefix() {
    return "auth_callout_";
  }

  @Override
  public ExecutionResult execute(MessageContext msgCtxt, ExecutionContext exeCtxt) {
    VarCache vars = new VarCache(msgCtxt).withFallbackProperties(this.staticPropertySets);
    String action = resolveAction(msgCtxt, "extract_auth_credentials");
    try {
      switch (action) {
        case "extract_auth_credentials":
        case "extract_credentials":
          executeExtractAuthCredentials(vars);
          break;
        case "resolve_auth_persona":
        case "resolve_persona":
          executeResolveAuthPersona(vars);
          break;
        case "restore_request_payload":
        case "restore_payload":
          executeRestoreRequestPayload(vars);
          break;
        default:
          throw new IllegalStateException("Unsupported AuthAndPersonaCallout action: " + action);
      }
      return ExecutionResult.SUCCESS;
    } catch (Exception e) {
      setExceptionVariables(e, msgCtxt);
      vars.set("callout_aborted", "true");
      if (vars.getNonEmpty("auth_error_status") == null) {
        vars.set("auth_error_status", "401");
      }
      if (vars.getNonEmpty("auth_error_payload") == null) {
        Map<String, Object> errOuter = new LinkedHashMap<>();
        Map<String, Object> errInner = new LinkedHashMap<>();
        errInner.put("type", "authentication_error");
        errInner.put(
            "message",
            "Missing or invalid authentication credentials. Provide a valid Apigee API Key or Bearer token.");
        errInner.put("code", 401L);
        errOuter.put("error", errInner);
        vars.set("auth_error_payload", StrictJson.stringify(errOuter));
      }
      if ("extract_auth_credentials".equals(action) || "extract_credentials".equals(action)) {
        vars.set("auth_has_apikey", "false");
        vars.set("auth_has_bearer_token", "false");
        vars.set("auth_token_type", "none");
      } else if ("resolve_auth_persona".equals(action) || "resolve_persona".equals(action)) {
        vars.set("auth_ready_to_import", "false");
      }
      return ExecutionResult.ABORT;
    }
  }

  private void executeExtractAuthCredentials(VarCache vars) {
    vars.set("auth_error_status", "401");
    Map<String, Object> errOuter = new LinkedHashMap<>();
    Map<String, Object> errInner = new LinkedHashMap<>();
    errInner.put("type", "authentication_error");
    errInner.put(
        "message",
        "Missing or invalid authentication credentials. Provide a valid Apigee API Key or Bearer token.");
    errInner.put("code", 401L);
    errOuter.put("error", errInner);
    vars.set("auth_error_payload", StrictJson.stringify(errOuter));

    String qpApiKey = vars.firstNonEmptyKey("request.queryparam.apikey", "request.queryparam.key");
    String hXApiKeyBare = vars.getNonEmpty("request.header.x-apikey");
    String hXApiKey = vars.getNonEmpty("request.header.x-api-key");
    String hAnthKey = vars.getNonEmpty("request.header.anthropic-api-key");
    String hGoogKey = vars.getNonEmpty("request.header.x-goog-api-key");
    String hApiKey = vars.getNonEmpty("request.header.api-key");
    String explicitApiKey = firstNonEmpty(
        hXApiKeyBare,
        hXApiKey,
        hAnthKey,
        hGoogKey,
        hApiKey,
        qpApiKey);

    if (qpApiKey != null) {
      vars.remove("request.queryparam.apikey");
      vars.remove("request.queryparam.key");
    }
    if (hXApiKeyBare != null) {
      vars.remove("request.header.x-apikey");
    }
    if (hXApiKey != null) {
      vars.remove("request.header.x-api-key");
    }
    if (hAnthKey != null) {
      vars.remove("request.header.anthropic-api-key");
    }
    if (hGoogKey != null) {
      vars.remove("request.header.x-goog-api-key");
    }
    if (hApiKey != null) {
      vars.remove("request.header.api-key");
    }
    vars.remove("request.header.Cookie");
    vars.remove("request.header.cookie");
    vars.remove("request.header.X-Upstream-Provider");
    vars.remove("request.header.X-Goog-FieldMask");
    vars.remove("request.header.x-goog-fieldmask");
    vars.remove("request.header.X-Goog-User-Project");
    vars.remove("request.header.x-goog-user-project");
    vars.remove("request.header.X-Vertex-AI-LLM-Request-Type");
    vars.remove("request.header.x-vertex-ai-llm-request-type");
    vars.remove("request.header.X-Vertex-AI-LLM-Shared-Request-Type");
    vars.remove("request.header.x-vertex-ai-llm-shared-request-type");
    vars.remove("request.header.X-Original-URL");
    vars.remove("request.header.X-Rewrite-URL");
    vars.remove("request.header.X-Forwarded-Prefix");
    vars.remove("request.header.OpenAI-Organization");
    vars.remove("request.header.openai-organization");
    vars.remove("request.header.OpenAI-Project");
    vars.remove("request.header.openai-project");

    boolean hasApiKey = false;
    if (explicitApiKey != null && !explicitApiKey.trim().isEmpty()) {
      String cleanKey = explicitApiKey.trim();
      vars.set("private.auth_candidate_apikey", cleanKey);
      vars.set("auth_has_apikey", "true");
      hasApiKey = true;
    } else {
      vars.set("auth_has_apikey", "false");
    }

    vars.set("auth_has_bearer_token", "false");
    String authHeader =
        vars.firstNonEmptyKey("request.header.Authorization", "request.header.authorization");
    if (authHeader != null) {
      String trimmedAuth = authHeader.trim();
      if (trimmedAuth.length() > 7 && trimmedAuth.regionMatches(true, 0, "Bearer", 0, 6)
          && Character.isWhitespace(trimmedAuth.charAt(6))) {
        String bearerToken = trimmedAuth.substring(6).trim();
        if (!bearerToken.isEmpty()) {
          vars.set("private.auth_bearer_token", bearerToken);
          vars.set("auth_has_bearer_token", "true");

          String[] parts = bearerToken.split("\\.", -1);
          String tokenType = "idp_opaque";
          if (bearerToken.startsWith("ya29.") || bearerToken.startsWith("ya29_")) {
            tokenType = "agent_identity";
          } else if (parts.length == 3 && bearerToken.startsWith("eyJ")) {
            tokenType = "idp_jwt";
          }
          vars.set("auth_token_type", tokenType);

          if (!hasApiKey && "idp_opaque".equals(tokenType)) {
            String allowBearerApiKey = vars.getString("propertyset.config.auth_allow_bearer_api_key");
            if (!"false".equals(allowBearerApiKey)) {
              vars.set("private.auth_candidate_apikey", bearerToken);
              vars.set("auth_try_bearer_as_apikey", "true");
            } else {
              vars.set("auth_try_bearer_as_apikey", "false");
            }
          } else {
            vars.set("auth_try_bearer_as_apikey", "false");
          }
        } else {
          vars.remove("request.header.Authorization");
          vars.remove("request.header.authorization");
        }
      } else {
        vars.remove("request.header.Authorization");
        vars.remove("request.header.authorization");
      }
    }
  }

  private void executeResolveAuthPersona(VarCache vars) {
    vars.set("auth_ready_to_import", "false");

    String tokenType = vars.getOrDefault("auth_token_type", "");
    boolean isVerified = false;
    String userId = "";
    String userEmail = "";
    Object rawPersonaClaim = "";
    String defaultAgentPersona = "";
    String team = "";
    String quotaOverride = "";
    String quotaOverrideExpiresAt = "";
    String modelArmorRequestTemplate = "";
    String modelArmorResponseTemplate = "";
    String tokenTtlMs = "3600000";
    long upstreamRemainingMs = NO_UPSTREAM_EXPIRY;
    String spiffeTrustDomainLower = "";

    if ("agent_identity".equals(tokenType)) {
      long agentStatus =
          GlobMatcher.asLong(
              vars.firstNonEmptyKey("sc_agent_token_status", "agentTokenVerifyResponse.status.code"),
              0L);
      String agentContent =
          vars.firstNonEmptyKey("private.sc_agent_token_content", "agentTokenVerifyResponse.content");
      vars.remove("private.sc_agent_token_content");
      vars.remove("sc_agent_token_status");
      if (agentStatus == 200L && agentContent != null) {
        Map<String, Object> agentData = StrictJson.parseObject(agentContent, true);
        String expectedAgentAud = vars.getNonEmpty("propertyset.config.auth_agent_expected_audience");
        String requiredAgentScopes = vars.getNonEmpty("propertyset.config.auth_agent_required_scopes");
        Object rawScopeObj = agentData.get("scope") != null ? agentData.get("scope") : agentData.get("scp");
        boolean audAndScopeOk =
            matchesExpectedAgentAudience(agentData.get("aud"), expectedAgentAud)
                && matchesRequiredAgentScopes(rawScopeObj, requiredAgentScopes);

        if (audAndScopeOk) {
          String email = firstNonEmpty(GlobMatcher.asString(agentData.get("email")), "");
          String sub = firstNonEmpty(
              GlobMatcher.asString(agentData.get("sub")),
              GlobMatcher.asString(agentData.get("azp")),
              "");
          String rawPrincipal = firstNonEmpty(
              GlobMatcher.asString(agentData.get("principal")),
              GlobMatcher.asString(agentData.get("spiffe_id")),
              (sub.regionMatches(true, 0, "spiffe://", 0, 9)
                      || sub.regionMatches(true, 0, "principal://", 0, 12))
                  ? sub
                  : "",
              "");

          String allowedSuffix = vars.getNonEmpty("propertyset.config.auth_agent_allowed_email_suffix");
          if (allowedSuffix == null) {
            String gwProj = resolveGatewayProjectId(vars);
            allowedSuffix = gwProj != null ? ("@" + gwProj + ".iam.gserviceaccount.com") : "";
          }
          String allowedTrustDomain = vars.getOrDefault("propertyset.config.auth_agent_allowed_trust_domain", "");
          defaultAgentPersona = vars.getOrDefault("propertyset.config.auth_agent_persona", "").trim();
          tokenTtlMs = vars.getOrDefault("propertyset.config.auth_agent_token_ttl_ms", "3600000");
          upstreamRemainingMs = computeMapRemainingMs(agentData);

          if (!rawPrincipal.isEmpty()) {
            String normalizedPrincipal = rawPrincipal.trim();
            if (normalizedPrincipal.regionMatches(true, 0, "spiffe://", 0, 9)) {
              normalizedPrincipal = "principal://" + normalizedPrincipal.substring(9);
            } else if (normalizedPrincipal.regionMatches(true, 0, "principal://", 0, 12)) {
              normalizedPrincipal = "principal://" + normalizedPrincipal.substring(12);
            } else {
              normalizedPrincipal = "";
            }

            boolean principalWellFormed =
                !normalizedPrincipal.isEmpty()
                    && !GlobMatcher.containsUnsafeVertexResourceChars(
                        normalizedPrincipal.substring("principal://".length()));
            Matcher spiffeMatch =
                principalWellFormed
                    ? SPIFFE_FULL_PATTERN.matcher(normalizedPrincipal)
                    : null;
            boolean hasSpiffeMatch = spiffeMatch != null && spiffeMatch.matches();
            String trustDomain = "";
            if (principalWellFormed) {
              if (hasSpiffeMatch) {
                trustDomain = spiffeMatch.group(1);
              } else {
                String afterScheme = normalizedPrincipal.substring("principal://".length());
                int firstSlash = afterScheme.indexOf('/');
                trustDomain = firstSlash != -1 ? afterScheme.substring(0, firstSlash) : afterScheme;
              }
            }
            boolean trustValid =
                principalWellFormed
                    && matchesAllowedTrustDomain(
                        normalizedPrincipal, trustDomain, hasSpiffeMatch, allowedTrustDomain);

            if (trustValid) {
              isVerified = true;
              userId = normalizedPrincipal;
              userEmail = normalizedPrincipal;
              if (trustDomain != null && !trustDomain.isEmpty()) {
                spiffeTrustDomainLower = trustDomain.toLowerCase(Locale.ROOT);
              }
              List<String> claimsList = new ArrayList<>();
              claimsList.add(normalizedPrincipal);
              claimsList.add("spiffe://" + normalizedPrincipal.substring("principal://".length()));
              if (hasSpiffeMatch) {
                String svcName = spiffeMatch.group(2);
                String projNum = spiffeMatch.group(3);
                String projectPrincipalSet =
                    "principalSet://" + trustDomain + "/attribute.platformContainer/" + svcName + "/projects/" + projNum;
                String orgPrincipalSet = "principalSet://" + trustDomain + "/*";
                claimsList.add(projectPrincipalSet);
                claimsList.add("project:" + projNum);
                claimsList.add(orgPrincipalSet);
                claimsList.add(trustDomain);
                team = "project:" + projNum;
              } else {
                team = firstNonEmpty(GlobMatcher.asString(agentData.get("azp")), "agents");
              }
              if (!defaultAgentPersona.isEmpty()) {
                claimsList.add(defaultAgentPersona);
              }
              rawPersonaClaim = claimsList;
            }
          } else {
            String emailVerifiedStr = GlobMatcher.asString(agentData.get("email_verified"));
            boolean emailVerifiedOk = "true".equalsIgnoreCase(emailVerifiedStr);
            boolean suffixValid = emailVerifiedOk && matchesAllowedEmailSuffix(email, sub, allowedSuffix);

            if (suffixValid) {
              isVerified = true;
              userId = !email.isEmpty() ? email : sub;
              userEmail = userId;
              Matcher saProjMatcher = SA_PROJECT_PATTERN.matcher(email);
              String saProject = saProjMatcher.find() ? saProjMatcher.group(1) : "";
              List<String> claimsList = new ArrayList<>();
              if (!email.isEmpty()) {
                claimsList.add(email);
              }
              if (!saProject.isEmpty()) {
                claimsList.add("project:" + saProject);
              }
              if (!sub.isEmpty() && !sub.equals(email)) {
                claimsList.add("sub:" + sub);
              }
              if (!defaultAgentPersona.isEmpty()) {
                claimsList.add(defaultAgentPersona);
              }
              rawPersonaClaim = claimsList;
              team = !saProject.isEmpty()
                  ? ("project:" + saProject)
                  : firstNonEmpty(GlobMatcher.asString(agentData.get("azp")), "agents");
            }
          }
        }
      }
    } else if ("idp_opaque".equals(tokenType)) {
      long idpStatus =
          GlobMatcher.asLong(
              vars.firstNonEmptyKey("sc_idp_opaque_status", "idpOpaqueVerifyResponse.status.code"),
              0L);
      String idpContent =
          vars.firstNonEmptyKey("private.sc_idp_opaque_content", "idpOpaqueVerifyResponse.content");
      vars.remove("private.sc_idp_opaque_content");
      vars.remove("sc_idp_opaque_status");
      if (idpStatus == 200L && idpContent != null) {
        Map<String, Object> idpData = StrictJson.parseObject(idpContent, true);
        boolean activeOk = true;
        if (idpData.containsKey("active")) {
          Object actVal = idpData.get("active");
          activeOk =
              Boolean.TRUE.equals(actVal)
                  || (actVal instanceof String && "true".equalsIgnoreCase(((String) actVal).trim()));
        }
        String expectedOpaqueAud = vars.getNonEmpty("propertyset.config.auth_idp_opaque_audience");
        String requiredOpaqueScopes =
            vars.getNonEmpty("propertyset.config.auth_idp_opaque_required_scopes");
        Object opaqueAudObj =
            idpData.get("aud") != null
                ? idpData.get("aud")
                : (idpData.get("client_id") != null ? idpData.get("client_id") : idpData.get("azp"));
        Object opaqueScopeObj =
            idpData.get("scope") != null ? idpData.get("scope") : idpData.get("scp");
        boolean opaqueClaimsOk =
            activeOk
                && (expectedOpaqueAud == null
                    || matchesExpectedAgentAudience(opaqueAudObj, expectedOpaqueAud))
                && (requiredOpaqueScopes == null
                    || matchesRequiredAgentScopes(opaqueScopeObj, requiredOpaqueScopes));

        String uClaim = vars.getOrDefault("propertyset.config.auth_idp_opaque_user_claim", "email");
        String pClaim = vars.getOrDefault("propertyset.config.auth_idp_opaque_persona_claim", "role");
        String tClaim = vars.getOrDefault("propertyset.config.auth_idp_opaque_team_claim", "department");
        String qClaim = vars.getOrDefault("propertyset.config.auth_idp_opaque_quota_override_claim", "ai_quota_override");
        String qExpClaim = vars.getOrDefault(
            "propertyset.config.auth_idp_opaque_quota_override_expires_at_claim", "ai_quota_override_expires_at");
        boolean requireEmailVerified =
            !"false".equalsIgnoreCase(vars.getString("propertyset.config.auth_idp_require_email_verified"));
        String opaqueEmailVerifiedRaw = GlobMatcher.asString(idpData.get("email_verified"));
        boolean opaqueEmailTrusted = isTrustedOidcEmail(opaqueEmailVerifiedRaw, requireEmailVerified);
        String trustedOpaqueEmail = opaqueEmailTrusted ? GlobMatcher.asString(idpData.get("email")) : null;
        String opaqueSub = GlobMatcher.asString(idpData.get("sub"));

        userId = "email".equals(uClaim)
            ? firstNonEmpty(trustedOpaqueEmail, opaqueSub, "")
            : firstNonEmpty(
                GlobMatcher.asString(idpData.get(uClaim)),
                trustedOpaqueEmail,
                opaqueSub,
                "");
        if (opaqueClaimsOk && !userId.isEmpty()) {
          isVerified = true;
          userEmail = firstNonEmpty(trustedOpaqueEmail, userId);
          Object pVal = idpData.get(pClaim);
          rawPersonaClaim = pVal != null ? pVal : "";
          team = firstNonEmpty(
              GlobMatcher.asString(idpData.get(tClaim)),
              GlobMatcher.asString(idpData.get("department")),
              GlobMatcher.asString(idpData.get("cost_center")),
              "");
          quotaOverride = firstNonEmpty(GlobMatcher.asString(idpData.get(qClaim)), "");
          quotaOverrideExpiresAt = firstNonEmpty(GlobMatcher.asString(idpData.get(qExpClaim)), "");
          modelArmorRequestTemplate = firstNonEmpty(
              GlobMatcher.asString(idpData.get("model_armor_request_template")),
              GlobMatcher.asString(idpData.get("model_armor_template")),
              "");
          modelArmorResponseTemplate = firstNonEmpty(
              GlobMatcher.asString(idpData.get("model_armor_response_template")),
              GlobMatcher.asString(idpData.get("model_armor_template")),
              "");
          tokenTtlMs = vars.getOrDefault("propertyset.config.auth_idp_opaque_token_ttl_ms", "3600000");
          upstreamRemainingMs = computeMapRemainingMs(idpData);
          if (upstreamRemainingMs == NO_UPSTREAM_EXPIRY) {
            long maxNoExpTtl =
                GlobMatcher.asLong(
                    vars.getNonEmpty("propertyset.config.auth_idp_opaque_no_exp_max_ttl_ms"),
                    60000L);
            long configuredTtl = GlobMatcher.asLong(tokenTtlMs, 60000L);
            if (configuredTtl <= 0L || configuredTtl > maxNoExpTtl) {
              tokenTtlMs = String.valueOf(Math.max(1000L, maxNoExpTtl));
            }
          }
        }
      }
    } else if ("idp_jwt".equals(tokenType)) {
      String jwtFailed = vars.getString("jwt.VJ-VerifyIdpJwt.failed");
      String jwtValid = vars.getString("jwt.VJ-VerifyIdpJwt.valid");
      if (!"true".equals(jwtFailed)
          && ("true".equals(jwtValid) || "false".equals(jwtFailed))) {
        String configuredAudience = vars.getNonEmpty("propertyset.config.auth_idp_jwt_audience");
        boolean audienceOk =
            configuredAudience != null && matchesAllowedJwtAudience(vars, configuredAudience);
        if (audienceOk) {
          String juClaim = vars.getOrDefault("propertyset.config.auth_idp_jwt_user_claim", "email");
          String jpClaim = vars.getOrDefault("propertyset.config.auth_idp_jwt_persona_claim", "role");
          String jtClaim = vars.getOrDefault("propertyset.config.auth_idp_jwt_team_claim", "department");
          String jqClaim = vars.getOrDefault("propertyset.config.auth_idp_jwt_quota_override_claim", "ai_quota_override");
          String jqExpClaim = vars.getOrDefault(
              "propertyset.config.auth_idp_jwt_quota_override_expires_at_claim", "ai_quota_override_expires_at");

          boolean requireEmailVerified =
              !"false".equalsIgnoreCase(vars.getString("propertyset.config.auth_idp_require_email_verified"));
          String jwtEmailVerifiedRaw = vars.getString("jwt.VJ-VerifyIdpJwt.claim.email_verified");
          boolean jwtEmailTrusted = isTrustedOidcEmail(jwtEmailVerifiedRaw, requireEmailVerified);
          String jwtEmailClaim =
              jwtEmailTrusted ? vars.getNonEmpty("jwt.VJ-VerifyIdpJwt.claim.email") : null;
          String jwtSubClaim = vars.getOrDefault("jwt.VJ-VerifyIdpJwt.claim.sub", "");
          userId = "email".equals(juClaim)
              ? firstNonEmpty(jwtEmailClaim, jwtSubClaim)
              : firstNonEmpty(
                  vars.getNonEmpty("jwt.VJ-VerifyIdpJwt.claim." + juClaim),
                  jwtEmailClaim,
                  jwtSubClaim);
          if (!userId.isEmpty()) {
            isVerified = true;
            userEmail = firstNonEmpty(jwtEmailClaim, userId);
            rawPersonaClaim = vars.getOrDefault("jwt.VJ-VerifyIdpJwt.claim." + jpClaim, "");
            team = vars.getOrDefault("jwt.VJ-VerifyIdpJwt.claim." + jtClaim, "");
            quotaOverride = vars.getOrDefault("jwt.VJ-VerifyIdpJwt.claim." + jqClaim, "");
            quotaOverrideExpiresAt =
                vars.getOrDefault("jwt.VJ-VerifyIdpJwt.claim." + jqExpClaim, "");
            String jwtSharedArmor =
                vars.getOrDefault("jwt.VJ-VerifyIdpJwt.claim.model_armor_template", "");
            modelArmorRequestTemplate =
                vars.getOrDefault(
                    "jwt.VJ-VerifyIdpJwt.claim.model_armor_request_template", jwtSharedArmor);
            modelArmorResponseTemplate =
                vars.getOrDefault(
                    "jwt.VJ-VerifyIdpJwt.claim.model_armor_response_template", jwtSharedArmor);
            tokenTtlMs = vars.getOrDefault("propertyset.config.auth_idp_jwt_token_ttl_ms", "3600000");
            upstreamRemainingMs = computeJwtRemainingMs(vars);
          }
        }
      }
    }

    if (isVerified && upstreamRemainingMs != NO_UPSTREAM_EXPIRY) {
      if (upstreamRemainingMs <= 0L) {
        isVerified = false;
      } else {
        long configuredTtlMs = GlobMatcher.asLong(tokenTtlMs, 3600000L);
        if (configuredTtlMs <= 0L) {
          configuredTtlMs = 3600000L;
        }
        long clampedMs = Math.min(configuredTtlMs, upstreamRemainingMs);
        tokenTtlMs = String.valueOf(Math.max(1000L, clampedMs));
      }
    }

    if (!isVerified) {
      return;
    }

    List<String> claimValues = normalizeClaimValues(rawPersonaClaim);
    String personasCsv = vars.getOrDefault(
        "propertyset.config.auth_personas_list", "knowledge-worker,developer,it,agent");
    String defaultClientIdFallback = vars.getOrDefault("propertyset.config.auth_default_client_id", "");
    String[] personas = personasCsv.split(",");
    String matchedPersona = "";
    String personaClientId = "";
    int bestScore = -1;
    Map<String, String> personaClientIdsMap = new LinkedHashMap<>();

    for (String rawP : personas) {
      String pName = rawP.trim();
      if (pName.isEmpty() || !SAFE_PERSONA_NAME_PATTERN.matcher(pName).matches()) {
        continue;
      }

      String candidateClientId =
          vars.firstNonEmptyKeyOrDefault(
              defaultClientIdFallback,
              "propertyset.config.persona." + pName + ".client_id",
              "propertyset.config.persona_" + pName + "_client_id");
      personaClientIdsMap.put(pName, candidateClientId);
      if (candidateClientId == null || candidateClientId.trim().isEmpty()) {
        continue;
      }

      String matchClaimsCsv = vars.getNonEmpty("propertyset.config.persona." + pName + ".match_claims");
      List<String> matchCandidates =
          normalizeClaimValues(matchClaimsCsv != null ? matchClaimsCsv : pName);

      for (String claimVal : claimValues) {
        for (String pattern : matchCandidates) {
          if (isNamespaceCompatible(claimVal, pattern, defaultAgentPersona, spiffeTrustDomainLower)
              && GlobMatcher.matchesGlob(claimVal, pattern)) {
            int score =
                computeMatchScore(claimVal, pattern, defaultAgentPersona, spiffeTrustDomainLower);
            if (score > bestScore) {
              bestScore = score;
              matchedPersona = pName;
              personaClientId = candidateClientId.trim();
            }
          }
        }
      }
    }

    if (personaClientId.isEmpty()) {
      String defaultPersona = vars.getNonEmpty("propertyset.config.auth_persona_default");
      if (defaultPersona != null && !defaultPersona.trim().isEmpty()) {
        String defName = defaultPersona.trim();
        if (SAFE_PERSONA_NAME_PATTERN.matcher(defName).matches()) {
          String defClientId = personaClientIdsMap.containsKey(defName)
              ? personaClientIdsMap.get(defName)
              : vars.firstNonEmptyKeyOrDefault(
                  defaultClientIdFallback,
                  "propertyset.config.persona." + defName + ".client_id",
                  "propertyset.config.persona_" + defName + "_client_id");
          if (defClientId != null && !defClientId.trim().isEmpty()) {
            matchedPersona = defName;
            personaClientId = defClientId.trim();
          }
        }
      }
    }

    if (!personaClientId.isEmpty()) {
      String origContent = vars.getString("request.content");
      String origContentType = vars.getString("request.header.Content-Type");
      if (origContent != null) {
        vars.set("orig_request_content", origContent);
      }
      if (origContentType != null) {
        vars.set("orig_request_content_type", origContentType);
      }

      vars.set("request.formparam.client_id", personaClientId);
      vars.set("request.formparam.grant_type", "client_credentials");
      vars.set("oauth_external_authorization_status", "true");

      String cleanTeam = GlobMatcher.stripControlChars(team).trim();
      String resolvedTeam = (!cleanTeam.isEmpty() && !"default".equals(cleanTeam))
          ? cleanTeam
          : (!matchedPersona.isEmpty() ? matchedPersona : "default");
      vars.set("auth_user_id", userId);
      vars.set("auth_user_email", !userEmail.isEmpty() ? userEmail : userId);
      vars.set("auth_persona", matchedPersona);
      vars.set("auth_team", resolvedTeam);
      vars.set("auth_quota_override", !quotaOverride.isEmpty() ? quotaOverride : "unset");
      vars.set("auth_quota_override_expires_at", !quotaOverrideExpiresAt.isEmpty() ? quotaOverrideExpiresAt : "unset");
      vars.set(
          "auth_model_armor_request_template",
          !modelArmorRequestTemplate.isEmpty() ? modelArmorRequestTemplate : "unset");
      vars.set(
          "auth_model_armor_response_template",
          !modelArmorResponseTemplate.isEmpty() ? modelArmorResponseTemplate : "unset");
      vars.set("private.auth_persona_client_id", personaClientId);
      vars.set("auth_token_ttl_ms", tokenTtlMs);
      vars.set("auth_ready_to_import", "true");
    } else {
      vars.set("auth_error_status", "403");
      Map<String, Object> errOuter = new LinkedHashMap<>();
      Map<String, Object> errInner = new LinkedHashMap<>();
      errInner.put("type", "permission_error");
      errInner.put(
          "message",
          "Authenticated identity ('" + userId + "') is not mapped to an authorized AI Gateway Persona or API Product.");
      errInner.put("code", 403L);
      errOuter.put("error", errInner);
      vars.set("auth_error_payload", StrictJson.stringify(errOuter));
    }
  }

  private static List<String> normalizeClaimValues(Object rawClaim) {
    List<String> out = new ArrayList<>();
    if (rawClaim == null) {
      return out;
    }
    if (rawClaim instanceof List) {
      for (Object item : (List<?>) rawClaim) {
        if (item != null) {
          out.add(String.valueOf(item).trim().toLowerCase(Locale.ROOT));
        }
      }
      return out;
    }
    String str = String.valueOf(rawClaim).trim();
    if (str.isEmpty()) {
      return out;
    }
    if (str.startsWith("[") && str.endsWith("]")) {
      try {
        Object parsed = StrictJson.parse(str, false);
        if (parsed instanceof List) {
          return normalizeClaimValues(parsed);
        }
      } catch (Exception ignored) {
        // fallback to comma split
      }
    }
    String[] parts = str.split(",");
    for (String part : parts) {
      String clean = GlobMatcher.cleanPatternToken(part);
      if (!clean.isEmpty()) {
        out.add(clean);
      }
    }
    return out;
  }

  private static boolean isTrustedOidcEmail(
      String emailVerifiedRaw, boolean requireEmailVerified) {
    if (emailVerifiedRaw != null && !emailVerifiedRaw.trim().isEmpty()) {
      return "true".equalsIgnoreCase(emailVerifiedRaw.trim());
    }
    return !requireEmailVerified;
  }

  private static boolean isNamespaceCompatible(
      String claim, String pattern, String defaultAgentPersona, String spiffeTrustDomainLower) {
    if (claim == null || pattern == null || claim.isEmpty() || pattern.isEmpty()) {
      return false;
    }
    boolean claimIsUri =
        claim.startsWith("principal://")
            || claim.startsWith("spiffe://")
            || claim.startsWith("principalset://");
    boolean patIsUri =
        pattern.startsWith("principal://")
            || pattern.startsWith("spiffe://")
            || pattern.startsWith("principalset://");
    if (claimIsUri || patIsUri) {
      if (!claimIsUri || !patIsUri) {
        return false;
      }
      String claimScheme = claim.substring(0, claim.indexOf("://") + 3);
      String patScheme = pattern.substring(0, pattern.indexOf("://") + 3);
      return claimScheme.equals(patScheme);
    }

    if (claim.startsWith("project:") || pattern.startsWith("project:")) {
      return claim.startsWith("project:") && pattern.startsWith("project:");
    }
    if (claim.startsWith("sub:") || pattern.startsWith("sub:")) {
      return claim.startsWith("sub:") && pattern.startsWith("sub:");
    }
    if (claim.startsWith("persona:") || pattern.startsWith("persona:")) {
      return claim.startsWith("persona:") && pattern.startsWith("persona:");
    }

    boolean claimIsSa = claim.contains(".iam.gserviceaccount.com");
    boolean patIsSa = pattern.contains(".iam.gserviceaccount.com");
    if (claimIsSa || patIsSa) {
      int cAt = claim.indexOf('@');
      int pAt = pattern.indexOf('@');
      if (cAt <= 0 || pAt <= 0 || claim.indexOf('@', cAt + 1) != -1 || pattern.indexOf('@', pAt + 1) != -1) {
        return false;
      }
      return GlobMatcher.matchesGlob(claim.substring(0, cAt), pattern.substring(0, pAt))
          && GlobMatcher.matchesGlob(claim.substring(cAt + 1), pattern.substring(pAt + 1));
    }

    boolean claimIsTrustDomain =
        (spiffeTrustDomainLower != null
                && !spiffeTrustDomainLower.isEmpty()
                && claim.equals(spiffeTrustDomainLower))
            || claim.endsWith(".system.id.goog")
            || claim.endsWith(".id.goog");
    if (claimIsTrustDomain) {
      return pattern.contains(".id.goog")
          || (spiffeTrustDomainLower != null
              && !spiffeTrustDomainLower.isEmpty()
              && pattern.equals(spiffeTrustDomainLower));
    }

    if (defaultAgentPersona != null
        && !defaultAgentPersona.isEmpty()
        && claim.equals(defaultAgentPersona.toLowerCase(Locale.ROOT))) {
      return pattern.equals(claim);
    }
    return true;
  }

  private static int computeMatchScore(
      String claim, String pattern, String defaultAgentPersona, String spiffeTrustDomainLower) {
    boolean isExact = (pattern.indexOf('*') == -1);
    int literalLen = pattern.replace("*", "").length();

    if (literalLen == 0) {
      return 1000;
    }

    if (defaultAgentPersona != null
        && !defaultAgentPersona.isEmpty()
        && pattern.equals(defaultAgentPersona.toLowerCase(Locale.ROOT))) {
      return 1000 + literalLen;
    }

    if (claim.startsWith("principal://")
        || claim.startsWith("spiffe://")
        || claim.startsWith("principalset://")) {
      if (pattern.contains("reasoningengines/") || pattern.contains("/agents/")) {
        return 40000 + (isExact ? 500 : 0) + literalLen;
      }
      if (pattern.contains("/locations/")) {
        return 30000 + (isExact ? 500 : 0) + literalLen;
      }
      if (pattern.contains("/projects/")) {
        return 20000 + (isExact ? 500 : 0) + literalLen;
      }
      return 10000 + (isExact ? 500 : 0) + literalLen;
    }

    if ((spiffeTrustDomainLower != null
            && !spiffeTrustDomainLower.isEmpty()
            && claim.equals(spiffeTrustDomainLower))
        || claim.endsWith(".system.id.goog")
        || claim.endsWith(".id.goog")) {
      return 10000 + (isExact ? 500 : 0) + literalLen;
    }

    if (claim.contains(".iam.gserviceaccount.com")) {
      if (isExact) {
        return 40500 + literalLen;
      }
      int atIdx = pattern.indexOf('@');
      if (atIdx == -1) {
        return 10000 + literalLen;
      }
      String localLit = pattern.substring(0, atIdx).replace("*", "");
      String domainPart = pattern.substring(atIdx + 1);
      if (domainPart.toLowerCase(Locale.ROOT).endsWith(".iam.gserviceaccount.com")) {
        domainPart = domainPart.substring(0, domainPart.length() - ".iam.gserviceaccount.com".length());
      }
      String domainLit = domainPart.replace("*", "");
      if (!localLit.isEmpty() && !domainLit.isEmpty()) {
        return 35000 + literalLen;
      }
      if (!localLit.isEmpty()) {
        return 30000 + literalLen;
      }
      if (!domainLit.isEmpty()) {
        return 20000 + literalLen;
      }
      return 10000 + literalLen;
    }

    if (claim.startsWith("project:") || pattern.startsWith("project:")) {
      return 20000 + (isExact ? 500 : 0) + literalLen;
    }

    if (claim.startsWith("persona:") || pattern.startsWith("persona:")) {
      return 15000 + (isExact ? 500 : 0) + literalLen;
    }

    return (isExact ? 40500 : 30000) + literalLen;
  }

  private void executeRestoreRequestPayload(VarCache vars) {
    vars.remove("request.formparam.client_id");
    vars.remove("request.formparam.grant_type");

    String origContent = vars.getString("orig_request_content");
    String savedContent = origContent != null ? null : vars.getString("saved_request_content");
    String restoredContent = origContent != null ? origContent : savedContent;
    if (restoredContent != null) {
      vars.set("request.content", restoredContent);
      vars.remove("orig_request_content");
      if (savedContent != null) {
        vars.remove("saved_request_content");
      }
    }

    String origContentType = vars.getString("orig_request_content_type");
    String savedContentType = origContentType != null ? null : vars.getString("saved_request_content_type");
    String restoredContentType = origContentType != null ? origContentType : savedContentType;
    if (restoredContentType != null && !restoredContentType.trim().isEmpty()) {
      vars.set("request.header.Content-Type", restoredContentType);
    }
    if (origContentType != null) {
      vars.remove("orig_request_content_type");
    }
    if (savedContentType != null) {
      vars.remove("saved_request_content_type");
    }

    boolean apiKeyAlreadyVerified =
        "false".equalsIgnoreCase(vars.getString("verifyapikey.VA-ApiKey.failed"));
    boolean oauthVerified =
        "false".equalsIgnoreCase(vars.getString("oauthV2.OA-ImportExternalToken.failed"))
            || "false".equalsIgnoreCase(vars.getString("oauthV2.OA-VerifyAccessToken.failed"));
    if (!apiKeyAlreadyVerified) {
      if (oauthVerified) {
        String resolvedClientId =
            vars.firstNonEmptyKey(
                "private.auth_persona_client_id",
                "auth_persona_client_id",
                "auth_resolved_client_id",
                "client_id");
        if (resolvedClientId != null && !resolvedClientId.trim().isEmpty()) {
          String cleanId = resolvedClientId.trim();
          vars.set("private.auth_candidate_apikey", cleanId);
          vars.remove("request.header.x-apikey");
        }
      } else {
        vars.remove("private.auth_candidate_apikey");
      }
    }
    vars.remove("request.header.Authorization");
    vars.remove("request.header.authorization");
  }

  private static String resolveGatewayProjectId(VarCache vars) {
    String[] keys = new String[] {"propertyset.config.project_id", "organization.name"};
    for (String k : keys) {
      String c = vars.getNonEmpty(k);
      if (c != null) {
        String trimmed = c.trim();
        if (!trimmed.isEmpty()
            && !"{organization.name}".equals(trimmed)
            && !"your-gcp-project-id".equals(trimmed)) {
          return trimmed;
        }
      }
    }
    return null;
  }

  private static boolean matchesAllowedTrustDomain(
      String normalizedPrincipal,
      String trustDomain,
      boolean hasSpiffeMatch,
      String allowedTrustDomainsCsv) {
    if (allowedTrustDomainsCsv == null || allowedTrustDomainsCsv.trim().isEmpty()) {
      return false;
    }
    String lowerDomain = trustDomain != null ? trustDomain.trim().toLowerCase(Locale.ROOT) : "";
    if (lowerDomain.isEmpty()
        || lowerDomain.indexOf('/') != -1
        || lowerDomain.indexOf('@') != -1
        || lowerDomain.indexOf(':') != -1
        || lowerDomain.indexOf('?') != -1
        || lowerDomain.indexOf('#') != -1
        || lowerDomain.contains("..")) {
      return false;
    }
    for (String rawPat : allowedTrustDomainsCsv.split(",")) {
      String pat = rawPat.trim().toLowerCase(Locale.ROOT);
      if (pat.isEmpty()) {
        continue;
      }
      if (pat.startsWith("principal://")) {
        pat = pat.substring("principal://".length());
      } else if (pat.startsWith("spiffe://")) {
        pat = pat.substring("spiffe://".length());
      }
      if (pat.isEmpty() || pat.indexOf('/') != -1) {
        continue;
      }
      if ("*".equals(pat)) {
        return true;
      }
      if (pat.indexOf('*') != -1) {
        if (GlobMatcher.matchesGlob(lowerDomain, pat)) {
          return true;
        }
      } else if (pat.startsWith(".")) {
        if (lowerDomain.endsWith(pat) && lowerDomain.length() > pat.length()) {
          return true;
        }
      } else if (lowerDomain.equals(pat)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesAllowedEmailSuffix(String email, String sub, String allowedSuffixCsv) {
    if (allowedSuffixCsv == null || allowedSuffixCsv.trim().isEmpty()) {
      return false;
    }
    String lowerEmail = email != null ? email.trim().toLowerCase(Locale.ROOT) : "";
    int atIdx = lowerEmail.indexOf('@');
    boolean hasValidEmailAt =
        atIdx > 0 && atIdx < lowerEmail.length() - 1 && lowerEmail.indexOf('@', atIdx + 1) == -1;

    for (String rawPat : allowedSuffixCsv.split(",")) {
      String pat = rawPat.trim().toLowerCase(Locale.ROOT);
      if (pat.isEmpty()) {
        continue;
      }
      if ("*".equals(pat)) {
        if (hasValidEmailAt || (sub != null && !sub.isEmpty())) {
          return true;
        }
      } else if (pat.indexOf('*') != -1) {
        if (hasValidEmailAt && GlobMatcher.matchesGlob(lowerEmail, pat)) {
          return true;
        }
      } else if (pat.startsWith("@")) {
        if (hasValidEmailAt && lowerEmail.endsWith(pat)
            && (lowerEmail.length() - pat.length() == atIdx)) {
          return true;
        }
      } else if (pat.indexOf('@') > 0) {
        if (hasValidEmailAt && lowerEmail.equals(pat)) {
          return true;
        }
      } else if (pat.startsWith(".")) {
        // Explicit subdomain suffix (e.g. ".iam.gserviceaccount.com"): require '@' + non-empty label before '.'
        if (hasValidEmailAt && lowerEmail.endsWith(pat)
            && (lowerEmail.length() - pat.length() > atIdx + 1)) {
          return true;
        }
      } else {
        // Bare domain suffix (e.g. "my-proj.iam.gserviceaccount.com"): anchor strictly at '@'
        if (hasValidEmailAt && lowerEmail.endsWith(pat)
            && (lowerEmail.length() - pat.length() == atIdx + 1)) {
          return true;
        }
      }
    }
    return false;
  }

  private static List<String> extractStrictAudienceValues(
      Object rawAudObj, boolean allowJsonArrayString) {
    List<String> out = new ArrayList<>();
    if (rawAudObj == null) {
      return out;
    }
    if (rawAudObj instanceof List) {
      for (Object item : (List<?>) rawAudObj) {
        if (item instanceof String) {
          String s = ((String) item).trim().toLowerCase(Locale.ROOT);
          if (!s.isEmpty()) {
            out.add(s);
          }
        }
      }
      return out;
    }
    if (!(rawAudObj instanceof String)) {
      return out;
    }
    String str = ((String) rawAudObj).trim();
    if (str.isEmpty()) {
      return out;
    }
    if (allowJsonArrayString && str.startsWith("[") && str.endsWith("]")) {
      try {
        Object parsed = StrictJson.parse(str, false);
        if (parsed instanceof List) {
          List<?> parsedList = (List<?>) parsed;
          boolean allStrings = true;
          List<String> arrOut = new ArrayList<>(parsedList.size());
          for (Object item : parsedList) {
            if (!(item instanceof String)) {
              allStrings = false;
              break;
            }
            String s = ((String) item).trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) {
              arrOut.add(s);
            }
          }
          if (allStrings) {
            return arrOut;
          }
        }
      } catch (Exception ignored) {
        // Malformed array-like string remains a single literal scalar audience (no comma split)
      }
    }
    out.add(str.toLowerCase(Locale.ROOT));
    return out;
  }

  private static boolean matchesExpectedAgentAudience(Object rawAudObj, String expectedAudienceCsv) {
    if (expectedAudienceCsv == null || expectedAudienceCsv.trim().isEmpty()) {
      return true;
    }
    List<String> tokenAudiences = extractStrictAudienceValues(rawAudObj, false);
    if (tokenAudiences.isEmpty()) {
      return false;
    }
    for (String rawAllowed : expectedAudienceCsv.split(",")) {
      String pat = rawAllowed.trim().toLowerCase(Locale.ROOT);
      if (pat.isEmpty()) {
        continue;
      }
      if ("*".equals(pat)) {
        return true;
      }
      for (String aud : tokenAudiences) {
        if (GlobMatcher.matchesGlob(aud, pat)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean matchesRequiredAgentScopes(Object rawScopeObj, String requiredScopesSpec) {
    if (requiredScopesSpec == null || requiredScopesSpec.trim().isEmpty()) {
      return true;
    }
    List<String> requiredList = splitScopesOrCsv(requiredScopesSpec);
    if (requiredList.isEmpty()) {
      return true;
    }
    List<String> tokenScopes = extractScopeList(rawScopeObj);
    if (tokenScopes.isEmpty()) {
      return false;
    }
    for (String reqPat : requiredList) {
      if ("*".equals(reqPat)) {
        continue;
      }
      boolean matched = false;
      for (String tokScope : tokenScopes) {
        if (GlobMatcher.matchesGlob(tokScope, reqPat)) {
          matched = true;
          break;
        }
      }
      if (!matched) {
        return false;
      }
    }
    return true;
  }

  private static List<String> extractScopeList(Object rawScopeObj) {
    if (rawScopeObj == null) {
      return new ArrayList<>();
    }
    if (rawScopeObj instanceof List) {
      List<String> out = new ArrayList<>();
      for (Object item : (List<?>) rawScopeObj) {
        if (item != null) {
          out.addAll(splitScopesOrCsv(String.valueOf(item)));
        }
      }
      return out;
    }
    String raw = String.valueOf(rawScopeObj).trim();
    if (raw.startsWith("[") && raw.endsWith("]")) {
      try {
        Object parsed = StrictJson.parse(raw, false);
        if (parsed instanceof List) {
          return extractScopeList(parsed);
        }
      } catch (Exception ignored) {
        // fallback to delimiter scan
      }
    }
    return splitScopesOrCsv(raw);
  }

  private static List<String> splitScopesOrCsv(String input) {
    List<String> out = new ArrayList<>();
    if (input == null || input.isEmpty()) {
      return out;
    }
    int len = input.length();
    int start = -1;
    for (int i = 0; i < len; i++) {
      char ch = input.charAt(i);
      if (ch == ',' || Character.isWhitespace(ch)) {
        if (start != -1) {
          out.add(input.substring(start, i).toLowerCase(Locale.ROOT));
          start = -1;
        }
      } else if (start == -1) {
        start = i;
      }
    }
    if (start != -1) {
      out.add(input.substring(start, len).toLowerCase(Locale.ROOT));
    }
    return out;
  }

  private static boolean matchesAllowedJwtAudience(VarCache vars, String allowedAudienceCsv) {
    String rawAud =
        vars.firstNonEmptyKey("jwt.VJ-VerifyIdpJwt.claim.audience", "jwt.VJ-VerifyIdpJwt.claim.aud");
    if (rawAud == null || rawAud.trim().isEmpty()) {
      return false;
    }
    List<String> tokenAudiences = extractStrictAudienceValues(rawAud, true);
    if (tokenAudiences.isEmpty()) {
      return false;
    }
    for (String rawAllowed : allowedAudienceCsv.split(",")) {
      String pat = rawAllowed.trim().toLowerCase(Locale.ROOT);
      if (pat.isEmpty() || "*".equals(pat)) {
        continue;
      }
      for (String aud : tokenAudiences) {
        if (GlobMatcher.matchesGlob(aud, pat)) {
          return true;
        }
      }
    }
    return false;
  }

  private static long computeMapRemainingMs(Map<String, Object> data) {
    if (data == null || data.isEmpty()) {
      return NO_UPSTREAM_EXPIRY;
    }
    Object rawExpiresIn = data.get("expires_in");
    if (rawExpiresIn != null) {
      long secs = parseStrictSignedLong(rawExpiresIn);
      if (secs != NO_UPSTREAM_EXPIRY) {
        return secs <= 0L ? 0L : (secs > Long.MAX_VALUE / 1000L ? Long.MAX_VALUE : secs * 1000L);
      }
    }
    Object rawExp = data.get("exp");
    if (rawExp != null) {
      long expMs = parseEpochMillis(rawExp);
      if (expMs != NO_UPSTREAM_EXPIRY) {
        long rem = expMs - System.currentTimeMillis();
        return rem <= 0L ? 0L : rem;
      }
    }
    return NO_UPSTREAM_EXPIRY;
  }

  private static long computeJwtRemainingMs(VarCache vars) {
    String secsRem = vars.getNonEmpty("jwt.VJ-VerifyIdpJwt.seconds_remaining");
    if (secsRem != null) {
      long secs = parseStrictSignedLong(secsRem);
      if (secs != NO_UPSTREAM_EXPIRY) {
        return secs <= 0L ? 0L : (secs > Long.MAX_VALUE / 1000L ? Long.MAX_VALUE : secs * 1000L);
      }
    }
    String msLeft = vars.getNonEmpty("jwt.VJ-VerifyIdpJwt.millis_left");
    if (msLeft != null) {
      long ms = parseStrictSignedLong(msLeft);
      if (ms != NO_UPSTREAM_EXPIRY) {
        return ms <= 0L ? 0L : ms;
      }
    }
    String expClaim = vars.getNonEmpty("jwt.VJ-VerifyIdpJwt.claim.exp");
    if (expClaim != null) {
      long expMs = parseEpochMillis(expClaim);
      if (expMs != NO_UPSTREAM_EXPIRY) {
        long rem = expMs - System.currentTimeMillis();
        return rem <= 0L ? 0L : rem;
      }
    }
    return NO_UPSTREAM_EXPIRY;
  }

  private static final java.math.BigDecimal MIN_SIGNED_LONG_BD =
      java.math.BigDecimal.valueOf(Long.MIN_VALUE + 1L);
  private static final java.math.BigDecimal MAX_SIGNED_LONG_BD =
      java.math.BigDecimal.valueOf(Long.MAX_VALUE);
  private static final java.math.BigInteger MIN_SIGNED_LONG_BI =
      java.math.BigInteger.valueOf(Long.MIN_VALUE + 1L);
  private static final java.math.BigInteger MAX_SIGNED_LONG_BI =
      java.math.BigInteger.valueOf(Long.MAX_VALUE);

  private static long parseStrictSignedLong(Object val) {
    if (val instanceof Number) {
      if (val instanceof Long
          || val instanceof Integer
          || val instanceof Short
          || val instanceof Byte) {
        long lv = ((Number) val).longValue();
        return lv == Long.MIN_VALUE ? NO_UPSTREAM_EXPIRY : lv;
      }
      if (val instanceof java.math.BigDecimal) {
        java.math.BigDecimal bd = (java.math.BigDecimal) val;
        if (bd.signum() == 0) {
          return 0L;
        }
        if (bd.scale() > 0 && bd.precision() <= bd.scale()) {
          return bd.signum() < 0 ? -1L : 0L;
        }
        if (Math.abs((long) bd.scale()) > StrictJson.MAX_DECIMAL_SCALE) {
          return NO_UPSTREAM_EXPIRY;
        }
        if (bd.compareTo(MIN_SIGNED_LONG_BD) < 0 || bd.compareTo(MAX_SIGNED_LONG_BD) > 0) {
          return NO_UPSTREAM_EXPIRY;
        }
        return bd.setScale(0, java.math.RoundingMode.FLOOR).longValue();
      }
      if (val instanceof java.math.BigInteger) {
        java.math.BigInteger bi = (java.math.BigInteger) val;
        if (bi.compareTo(MIN_SIGNED_LONG_BI) < 0 || bi.compareTo(MAX_SIGNED_LONG_BI) > 0) {
          return NO_UPSTREAM_EXPIRY;
        }
        return bi.longValue();
      }
      if (val instanceof Double || val instanceof Float) {
        double d = ((Number) val).doubleValue();
        if (!Double.isFinite(d) || d < Long.MIN_VALUE + 1 || d > Long.MAX_VALUE) {
          return NO_UPSTREAM_EXPIRY;
        }
        return (long) Math.floor(d);
      }
      return ((Number) val).longValue();
    }
    String s = String.valueOf(val).trim();
    if (s.isEmpty()) {
      return NO_UPSTREAM_EXPIRY;
    }
    try {
      if (s.indexOf('.') != -1) {
        double d = Double.parseDouble(s);
        if (!Double.isFinite(d) || d < Long.MIN_VALUE + 1 || d > Long.MAX_VALUE) {
          return NO_UPSTREAM_EXPIRY;
        }
        return (long) Math.floor(d);
      }
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return NO_UPSTREAM_EXPIRY;
    }
  }

  private static long parseEpochMillis(Object val) {
    long rawNum = parseStrictSignedLong(val);
    if (rawNum != NO_UPSTREAM_EXPIRY) {
      if (rawNum <= 0L) {
        return 0L;
      }
      return rawNum < 100_000_000_000L ? rawNum * 1000L : rawNum;
    }
    String s = String.valueOf(val).trim();
    if (s.isEmpty()) {
      return NO_UPSTREAM_EXPIRY;
    }
    try {
      return Instant.parse(s).toEpochMilli();
    } catch (Exception e) {
      return NO_UPSTREAM_EXPIRY;
    }
  }
}
