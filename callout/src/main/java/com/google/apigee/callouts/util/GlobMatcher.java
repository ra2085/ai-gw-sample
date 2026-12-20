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

package com.google.apigee.callouts.util;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared thread-safe, pre-compiled pattern matchers, glob specificity scorers, and security
 * validators for the Apigee AI Gateway Java Callouts.
 *
 * <p>All regular expressions are pre-compiled once as {@code private static final Pattern} constants
 * at class initialization time ({@code apigee-performance-engineering} Section 5.1) and use bounded
 * non-backtracking character classes ({@code apigee-security-engineering} Section 8.1).
 */
public final class GlobMatcher {

  private static final Pattern SAFE_TOKEN_REF_PATTERN =
      Pattern.compile("^(propertyset\\.[a-zA-Z0-9_.-]+|private\\.[a-zA-Z0-9_.-]+|(?:verifyapikey\\.VA-ApiKey\\.)?apiproduct\\.[a-zA-Z0-9_.-]+)$");

  private static final Pattern SAFE_CLIENT_APP_TOKEN_REF_PATTERN =
      Pattern.compile(
          "^verifyapikey\\.VA-ApiKey\\.(?!(?i)(?:apiproduct|developer)\\.|(?i)client_secret$)[a-zA-Z0-9_.-]+$");

  private static final Pattern FULL_ARMOR_TEMPLATE_PATTERN =
      Pattern.compile("^projects/([^/]+)/locations/([^/]+)/templates/([^/]+)$", Pattern.CASE_INSENSITIVE);

  private static final Pattern LOC_ARMOR_TEMPLATE_PATTERN =
      Pattern.compile("^([^/]+)/([^/]+)$");

  private static final Pattern VERTEX_INFERENCE_PATH_PATTERN =
      Pattern.compile(
          "^/v1(?:beta1)?/projects/([a-zA-Z0-9._@-]{1,128})/locations/([a-zA-Z0-9-]{1,64})/"
              + "(?:publishers/([a-zA-Z0-9._-]{1,64})/models/([a-zA-Z0-9._@-]{1,128})"
              + ":(?:generateContent|streamGenerateContent|rawPredict|streamRawPredict|predict|embedContent|batchEmbedContents|countTokens)"
              + "|endpoints/openapi/(?:chat/completions|embeddings)"
              + "|endpoints/([a-zA-Z0-9._-]{1,128}):(?:predict|rawPredict|streamRawPredict|generateContent|streamGenerateContent))$");

  private GlobMatcher() {}

  /**
   * Iterative, linear-time glob matcher supporting multiple {@code *} wildcards with zero regex
   * compilation or backtracking risk.
   */
  public static boolean matchesGlob(String str, String pattern) {
    if (str == null || pattern == null) {
      return false;
    }
    int pLen = pattern.length();
    if (pLen == 1 && pattern.charAt(0) == '*') {
      return true;
    }
    int sLen = str.length();
    int sIdx = 0;
    int pIdx = 0;
    int starIdx = -1;
    int matchIdx = 0;
    while (sIdx < sLen) {
      if (pIdx < pLen && pattern.charAt(pIdx) == '*') {
        while (pIdx < pLen && pattern.charAt(pIdx) == '*') {
          pIdx++;
        }
        if (pIdx == pLen) {
          return true;
        }
        starIdx = pIdx - 1;
        matchIdx = sIdx;
      } else if (pIdx < pLen && pattern.charAt(pIdx) == str.charAt(sIdx)) {
        pIdx++;
        sIdx++;
      } else if (starIdx != -1) {
        pIdx = starIdx + 1;
        matchIdx++;
        sIdx = matchIdx;
      } else {
        return false;
      }
    }
    while (pIdx < pLen && pattern.charAt(pIdx) == '*') {
      pIdx++;
    }
    return pIdx == pLen;
  }

  /**
   * Specificity scorer for Persona claim matching in {@code resolve_auth_persona}:
   * <ol>
   *   <li>SPIFFE Agent Hierarchy: Level 1 Single Agent ({@code reasoningengines/}) &gt; Level 2 Project ({@code /projects/}) &gt; Level 3 Org ({@code .system.id.goog})</li>
   *   <li>GCP IAM Service Account Hierarchy: Exact SA &gt; Prefix+Project &gt; Prefix-only &gt; Project-only &gt; Org-wide</li>
   *   <li>Enterprise IdP Role/Group Claims: Exact &gt; Glob, tie-broken by literal length</li>
   * </ol>
   */
  public static int computeSpecificityScore(String candidate, String pattern) {
    boolean isExact = true;
    int literalLen = 0;
    for (int i = 0, n = pattern.length(); i < n; i++) {
      if (pattern.charAt(i) == '*') {
        isExact = false;
      } else {
        literalLen++;
      }
    }

    if (literalLen == 0) {
      return 1000;
    }

    if (candidate.startsWith("principal://")
        || candidate.startsWith("spiffe://")
        || candidate.startsWith("principalset://")) {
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

    if (candidate.contains(".iam.gserviceaccount.com")) {
      if (isExact) {
        return 40500 + literalLen;
      }
      int atIdx = pattern.indexOf('@');
      if (atIdx == -1) {
        return 10000 + literalLen;
      }
      String localLit = pattern.substring(0, atIdx).replace("*", "");
      String domainPart = pattern.substring(atIdx + 1);
      if (domainPart.toLowerCase().endsWith(".iam.gserviceaccount.com")) {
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

    if (candidate.startsWith("persona:")) {
      return 15000 + (isExact ? 500 : 0) + literalLen;
    }

    return (isExact ? 40500 : 30000) + literalLen;
  }

  /**
   * Specificity scorer for Unified Identity &amp; Exception Rules in {@code resolve_model_location}
   * and {@code models_endpoint}.
   */
  public static int computeArmorRuleScore(String candidate, String pattern) {
    boolean isExact = true;
    int literalLen = 0;
    for (int i = 0, n = pattern.length(); i < n; i++) {
      if (pattern.charAt(i) == '*') {
        isExact = false;
      } else {
        literalLen++;
      }
    }
    if (literalLen == 0) {
      return 1000;
    }
    if (candidate.startsWith("principal://")
        || candidate.startsWith("spiffe://")
        || candidate.startsWith("principalset://")) {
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
    if (candidate.contains(".iam.gserviceaccount.com")) {
      if (isExact) {
        return 40500 + literalLen;
      }
      int atIdx = pattern.indexOf('@');
      if (atIdx == -1) {
        return 10000 + literalLen;
      }
      boolean hasLocalLit = hasNonStarChar(pattern, 0, atIdx);
      int domainStart = atIdx + 1;
      int domainEnd = pattern.length();
      final String saSuffix = ".iam.gserviceaccount.com";
      if (domainEnd - domainStart >= saSuffix.length()
          && pattern.regionMatches(true, domainEnd - saSuffix.length(), saSuffix, 0, saSuffix.length())) {
        domainEnd -= saSuffix.length();
      }
      boolean hasDomainLit = hasNonStarChar(pattern, domainStart, domainEnd);
      if (hasLocalLit && hasDomainLit) {
        return 35000 + literalLen;
      }
      if (hasLocalLit) {
        return 30000 + literalLen;
      }
      if (hasDomainLit) {
        return 20000 + literalLen;
      }
      return 10000 + literalLen;
    }
    if (candidate.startsWith("team:") || candidate.startsWith("project:")) {
      return 20000 + (isExact ? 500 : 0) + literalLen;
    }
    if (candidate.startsWith("persona:")) {
      return 15000 + (isExact ? 500 : 0) + literalLen;
    }
    return (isExact ? 40500 : 30000) + literalLen;
  }

  private static boolean hasNonStarChar(String s, int start, int end) {
    for (int i = start; i < end; i++) {
      if (s.charAt(i) != '*') {
        return true;
      }
    }
    return false;
  }

  public static boolean isOpenAiModelName(String m) {
    if (m == null || m.isEmpty()) {
      return false;
    }
    return m.startsWith("gpt-")
        || m.startsWith("codex-")
        || m.startsWith("o1")
        || m.startsWith("o3")
        || m.startsWith("o4")
        || m.startsWith("text-embedding-3-")
        || m.startsWith("text-embedding-ada-");
  }

  public static String resolveAiPlatformHost(String location) {
    if (location == null
        || location.isEmpty()
        || "global".equalsIgnoreCase(location)
        || !isSafeLocation(location)) {
      return "aiplatform.googleapis.com";
    }
    if ("us".equalsIgnoreCase(location)) {
      return "aiplatform.us.rep.googleapis.com";
    }
    if ("eu".equalsIgnoreCase(location)) {
      return "aiplatform.eu.rep.googleapis.com";
    }
    return location + "-aiplatform.googleapis.com";
  }

  public static boolean isGoogleCloudUrl(String url) {
    if (url == null || url.isEmpty()) {
      return false;
    }
    String u = url.trim();
    if (!matchesGoogleAiPlatformAuthority(u)) {
      return false;
    }
    return isSafeUpstreamHttpsUrl(u, null);
  }

  private static boolean matchesGoogleAiPlatformAuthority(String u) {
    if (u.length() < 24 || !u.regionMatches(true, 0, "https://", 0, 8)) {
      return false;
    }
    int authEnd = 8;
    int len = u.length();
    while (authEnd < len) {
      char c = u.charAt(authEnd);
      if (c == '/' || c == '?') {
        break;
      }
      authEnd++;
    }
    int hostEnd = authEnd;
    int colonIdx = u.indexOf(':', 8);
    if (colonIdx != -1 && colonIdx < authEnd) {
      int portLen = authEnd - (colonIdx + 1);
      if (portLen < 1 || portLen > 5) {
        return false;
      }
      int portVal = 0;
      for (int i = colonIdx + 1; i < authEnd; i++) {
        char d = u.charAt(i);
        if (d < '0' || d > '9') {
          return false;
        }
        portVal = portVal * 10 + (d - '0');
      }
      if (portVal < 1 || portVal > 65535) {
        return false;
      }
      hostEnd = colonIdx;
    }
    final String suffix = ".googleapis.com";
    int subEnd = hostEnd - suffix.length();
    if (subEnd <= 8 || !u.regionMatches(true, subEnd, suffix, 0, suffix.length())) {
      return false;
    }
    int subLen = subEnd - 8;
    if (subLen == 17
        && (u.regionMatches(true, 8, "aiplatform.us.rep", 0, 17)
            || u.regionMatches(true, 8, "aiplatform.eu.rep", 0, 17))) {
      return true;
    }
    for (int i = 8; i < subEnd; i++) {
      char c = u.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '-';
      if (!ok) {
        return false;
      }
    }
    if (subLen == 10 && u.regionMatches(true, 8, "aiplatform", 0, 10)) {
      return true;
    }
    return subLen > 11 && u.regionMatches(true, subEnd - 11, "-aiplatform", 0, 11);
  }

  /**
   * Returns {@code true} if a Vertex AI URL path (optional {@code ?query}) contains percent-encoding,
   * path traversal, matrix parameters, backslashes, duplicate slashes, fragments, or control characters.
   */
  public static boolean containsUnsafeVertexPathChars(String pathAndQuery) {
    if (pathAndQuery == null || pathAndQuery.isEmpty()) {
      return false;
    }
    int qIdx = pathAndQuery.indexOf('?');
    String pathPart = (qIdx == -1) ? pathAndQuery : pathAndQuery.substring(0, qIdx);
    if (containsUnsafeVertexResourceChars(pathPart)) {
      return true;
    }
    if (qIdx != -1) {
      String queryPart = pathAndQuery.substring(qIdx + 1);
      for (int i = 0, n = queryPart.length(); i < n; i++) {
        char c = queryPart.charAt(i);
        if (c <= 0x20 || c == 0x7f || c == '\\' || c == '#') {
          return true;
        }
      }
      String lq = queryPart.toLowerCase();
      if (lq.contains("..") || lq.contains("%2e") || lq.contains("%2f") || lq.contains("%5c")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns {@code true} if a Vertex AI resource identifier (such as {@code cachedContent} or batch
   * {@code requests[].model}) contains percent-encoding, traversal, slashes duplication, query/fragment
   * delimiters, matrix parameters, backslashes, or control characters.
   */
  public static boolean containsUnsafeVertexResourceChars(String resource) {
    if (resource == null || resource.isEmpty()) {
      return false;
    }
    char prev = '\0';
    for (int i = 0, n = resource.length(); i < n; i++) {
      char c = resource.charAt(i);
      if (c <= 0x20
          || c == 0x7f
          || c == '%'
          || c == '\\'
          || c == ';'
          || c == '?'
          || c == '#') {
        return true;
      }
      if ((c == '.' && prev == '.') || (c == '/' && prev == '/')) {
        return true;
      }
      prev = c;
    }
    return false;
  }

  public static boolean isGoogleCloudVertexUrl(
      String url, String expectedProjectId, String allowedProjectsCsv) {
    if (url == null || url.isEmpty()) {
      return false;
    }
    String u = url.trim();
    if (!isGoogleCloudUrl(u)) {
      return false;
    }
    int pathStart = u.indexOf('/', 8);
    int queryStart = u.indexOf('?', 8);
    if (pathStart == -1 || (queryStart != -1 && queryStart < pathStart)) {
      return false;
    }
    java.net.URI parsed;
    try {
      parsed = new java.net.URI(u);
    } catch (Exception e) {
      return false;
    }
    String rawPath = parsed.getRawPath();
    String rawQuery = parsed.getRawQuery();
    if (rawPath == null || rawPath.isEmpty()) {
      return false;
    }
    String pathAndQuery = (rawQuery != null) ? (rawPath + "?" + rawQuery) : rawPath;
    if (containsUnsafeVertexPathChars(pathAndQuery)) {
      return false;
    }
    if (rawQuery != null && !rawQuery.isEmpty() && !"alt=sse".equals(rawQuery)) {
      return false;
    }
    Matcher m = VERTEX_INFERENCE_PATH_PATTERN.matcher(rawPath);
    if (!m.matches()) {
      return false;
    }
    String urlProj = m.group(1);
    String urlLoc = m.group(2);
    if (!isSafeSegment(urlProj) || !isSafeLocation(urlLoc) || hasMultipleProjectSegments(rawPath)) {
      return false;
    }
    return isAllowedGcpProject(urlProj, expectedProjectId, allowedProjectsCsv);
  }

  public static String[] parseVertexInferencePathSegments(String rawPath) {
    if (rawPath == null || rawPath.isEmpty() || containsUnsafeVertexPathChars(rawPath)) {
      return null;
    }
    int qIdx = rawPath.indexOf('?');
    String pathOnly = (qIdx == -1) ? rawPath : rawPath.substring(0, qIdx);
    Matcher m = VERTEX_INFERENCE_PATH_PATTERN.matcher(pathOnly);
    if (!m.matches() || hasMultipleProjectSegments(pathOnly)) {
      return null;
    }
    String ver = pathOnly.startsWith("/v1beta1/") ? "v1beta1" : "v1";
    String proj = m.group(1);
    String loc = m.group(2);
    String prefix = "/" + ver + "/projects/" + proj + "/locations/" + loc + "/";
    if (!pathOnly.startsWith(prefix)) {
      return null;
    }
    String resPath = pathOnly.substring(prefix.length());
    return new String[] {ver, proj, loc, resPath};
  }

  public static boolean hasMultipleProjectSegments(String pathOrUrl) {
    if (pathOrUrl == null || pathOrUrl.isEmpty()) {
      return false;
    }
    int count = 0;
    int searchFrom = 0;
    if (pathOrUrl.startsWith("projects/")) {
      count++;
      searchFrom = "projects/".length();
    }
    while (true) {
      int idx = pathOrUrl.indexOf("/projects/", searchFrom);
      if (idx == -1) {
        break;
      }
      count++;
      if (count > 1) {
        return true;
      }
      searchFrom = idx + "/projects/".length();
    }
    return false;
  }

  /**
   * Zero-DNS, sub-microsecond SSRF &amp; authority validator for outbound HTTPS URLs.
   * Rejects non-HTTPS schemes, userinfo ({@code user@host}), fragments, IPv6 literals,
   * IPv4/integer/hex/octal literals, localhost, GCP metadata hosts, wildcard DNS rebinding
   * domains, and (when configured) hosts outside {@code allowedHostsCsv}.
   */
  public static boolean isSafeUpstreamHttpsUrl(String rawUrl, String allowedHostsCsv) {
    if (rawUrl == null || rawUrl.isEmpty()) {
      return false;
    }
    String u = rawUrl.trim();
    int len = u.length();
    if (len < 10 || len > 2048 || !u.regionMatches(true, 0, "https://", 0, 8)) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      char c = u.charAt(i);
      if (c <= 0x20 || c == 0x7f || c == '\\' || c == '#') {
        return false;
      }
    }
    java.net.URI parsed;
    try {
      parsed = new java.net.URI(u);
    } catch (Exception e) {
      return false;
    }
    if (!"https".equalsIgnoreCase(parsed.getScheme())
        || parsed.getRawUserInfo() != null
        || parsed.getUserInfo() != null
        || parsed.getFragment() != null) {
      return false;
    }
    String authority = parsed.getRawAuthority();
    if (authority == null || authority.isEmpty() || authority.indexOf('@') != -1) {
      return false;
    }
    String host = parsed.getHost();
    if (host == null || host.isEmpty()) {
      return false;
    }
    // Reject IPv6 literals ([::1], [::ffff:169.254.169.254], etc.)
    if (host.indexOf(':') != -1 || host.indexOf('[') != -1 || host.indexOf(']') != -1) {
      return false;
    }
    String lh = host.toLowerCase();
    if (lh.startsWith(".") || lh.endsWith(".")) {
      lh = lh.endsWith(".") && !lh.startsWith(".") ? lh.substring(0, lh.length() - 1) : lh;
    }
    int dotIdx = lh.lastIndexOf('.');
    if (dotIdx <= 0 || dotIdx == lh.length() - 1 || lh.contains("..")) {
      return false;
    }
    // Reject all IPv4 dotted-quad, octal, hex (0x...), and integer IP literals by verifying
    // that the TLD contains at least one non-hex ASCII letter or non-digit label
    String tld = lh.substring(dotIdx + 1);
    boolean hasAlphaNonHexPrefix = false;
    boolean allDigits = true;
    for (int i = 0; i < tld.length(); i++) {
      char ch = tld.charAt(i);
      if (ch < '0' || ch > '9') {
        allDigits = false;
      }
      if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) {
        hasAlphaNonHexPrefix = true;
      }
    }
    if (allDigits || !hasAlphaNonHexPrefix || tld.startsWith("0x")) {
      return false;
    }
    int port = parsed.getPort();
    if (port != -1 && port != 443) {
      return false;
    }
    if ("localhost".equals(lh)
        || lh.endsWith(".localhost")
        || "metadata.goog".equals(lh)
        || lh.endsWith(".metadata.goog")
        || lh.endsWith(".google.internal")
        || lh.endsWith(".nip.io")
        || lh.endsWith(".sslip.io")
        || lh.endsWith(".xip.io")) {
      return false;
    }
    boolean isInternalDnsSuffix =
        lh.endsWith(".internal")
            || lh.endsWith(".local")
            || lh.endsWith(".svc")
            || lh.endsWith(".cluster.local")
            || lh.endsWith(".home.arpa")
            || lh.endsWith(".arpa");
    String rawPath = parsed.getRawPath();
    if (rawPath != null) {
      String lp = rawPath.toLowerCase();
      if (lp.contains("..")
          || lp.contains("%2e")
          || lp.contains("%2f")
          || lp.contains("%5c")
          || lp.contains("%252e")
          || lp.contains("%252f")
          || lp.contains("%255c")) {
        return false;
      }
    }
    if (allowedHostsCsv != null && !allowedHostsCsv.trim().isEmpty()) {
      for (String rawPat : allowedHostsCsv.split(",")) {
        String pat = cleanPatternToken(rawPat);
        if (pat.isEmpty()) {
          continue;
        }
        if (isInternalDnsSuffix && pat.indexOf('*') != -1) {
          continue;
        }
        if (matchesGlob(lh, pat)) {
          return true;
        }
      }
      return false;
    }
    if (isInternalDnsSuffix) {
      return false;
    }
    return true;
  }

  public static String extractPathProject(String pathOrUrl) {
    if (pathOrUrl == null || pathOrUrl.isEmpty()) {
      return null;
    }
    int start;
    if (pathOrUrl.startsWith("projects/")) {
      start = "projects/".length();
    } else {
      final String marker = "/projects/";
      int idx = pathOrUrl.indexOf(marker);
      if (idx == -1) {
        return null;
      }
      start = idx + marker.length();
    }
    if (start >= pathOrUrl.length()) {
      return null;
    }
    int end = pathOrUrl.indexOf('/', start);
    int query = pathOrUrl.indexOf('?', start);
    if (query != -1 && (end == -1 || query < end)) {
      end = query;
    }
    return end == -1 ? pathOrUrl.substring(start) : pathOrUrl.substring(start, end);
  }

  public static boolean isAllowedGcpProject(
      String candidateProj, String expectedProjectId, String allowedProjectsCsv) {
    if (!isSafeSegment(candidateProj)) {
      return false;
    }
    if (expectedProjectId != null
        && !expectedProjectId.isEmpty()
        && candidateProj.equals(expectedProjectId)) {
      return true;
    }
    if (allowedProjectsCsv != null && !allowedProjectsCsv.trim().isEmpty()) {
      String lc = candidateProj.toLowerCase();
      for (String rawPat : allowedProjectsCsv.split(",")) {
        String pat = cleanPatternToken(rawPat);
        if (!pat.isEmpty() && matchesGlob(lc, pat)) {
          return true;
        }
      }
    }
    return false;
  }

  public static boolean isAllowedGcsUri(String uri, String allowedBucketsCsv) {
    if (uri == null || !uri.regionMatches(true, 0, "gs://", 0, 5)) {
      return false;
    }
    if (allowedBucketsCsv == null || allowedBucketsCsv.trim().isEmpty()) {
      return false;
    }
    String rest = uri.substring(5);
    int slashIdx = rest.indexOf('/');
    if (slashIdx <= 0 || slashIdx == rest.length() - 1) {
      return false;
    }
    String bucket = rest.substring(0, slashIdx);
    String objectPath = rest.substring(slashIdx + 1);
    String lowerObj = objectPath.toLowerCase();
    if (!isValidGcsBucketName(bucket)
        || objectPath.contains("..")
        || lowerObj.contains("%2e")
        || objectPath.indexOf('\\') != -1
        || objectPath.indexOf('?') != -1
        || objectPath.indexOf('#') != -1
        || hasControlChar(objectPath)) {
      return false;
    }
    String lowerBucket = bucket.toLowerCase();
    for (String rawPat : allowedBucketsCsv.split(",")) {
      String pat = cleanPatternToken(rawPat);
      if (!pat.isEmpty() && matchesGlob(lowerBucket, pat)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Strict Cloud Storage bucket name validator ({@code ^[a-z0-9][a-z0-9._-]{1,61}[a-z0-9]$},
   * rejecting {@code @}, {@code :}, uppercase letters, and consecutive dots {@code ..}).
   */
  public static boolean isValidGcsBucketName(String bucket) {
    if (bucket == null) {
      return false;
    }
    int n = bucket.length();
    if (n < 3 || n > 63) {
      return false;
    }
    char first = bucket.charAt(0);
    char last = bucket.charAt(n - 1);
    if (!((first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))
        || !((last >= 'a' && last <= 'z') || (last >= '0' && last <= '9'))) {
      return false;
    }
    boolean prevDot = false;
    for (int i = 0; i < n; i++) {
      char c = bucket.charAt(i);
      if (c == '.') {
        if (prevDot) {
          return false;
        }
        prevDot = true;
      } else {
        prevDot = false;
        if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean hasControlChar(String s) {
    for (int i = 0, n = s.length(); i < n; i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        return true;
      }
    }
    return false;
  }

  /**
   * Strict URL/resource path segment validator ({@code ^[a-zA-Z0-9._@-]{1,128}$}, rejecting
   * {@code "."} and any {@code ".."} sequence). Blocks {@code :}, {@code $}, {@code ;}, whitespace,
   * slashes, percent-encoding, and control characters to prevent Vertex RPC {@code :method}
   * smuggling and URI structure injection.
   */
  public static boolean isSafeSegment(String seg) {
    return isSafeIdentifierChars(seg, 128, false);
  }

  /**
   * Strict quota, team, and non-path model identifier validator ({@code ^[a-zA-Z0-9._@:-]{1,256}$},
   * rejecting {@code "."} and {@code ".."}). Permits {@code :} for {@code project:<id>} team
   * budgets, Ollama/vLLM model tags ({@code llama3:70b}), and OpenAI fine-tuned IDs
   * ({@code ft:gpt-4o-mini:...}) while rejecting {@code $}, {@code ;}, whitespace, slashes, and
   * traversal tokens.
   */
  public static boolean isSafeQuotaId(String id) {
    return isSafeIdentifierChars(id, 256, true);
  }

  private static boolean isSafeIdentifierChars(String s, int maxLen, boolean allowColon) {
    if (s == null) {
      return false;
    }
    int n = s.length();
    if (n == 0 || n > maxLen || (n == 1 && s.charAt(0) == '.')) {
      return false;
    }
    char prev = '\0';
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '_'
              || c == '-'
              || c == '@'
              || (allowColon && c == ':');
      if (!ok || (c == '.' && prev == '.')) {
        return false;
      }
      prev = c;
    }
    return true;
  }

  public static boolean isSafeLocation(String loc) {
    if (loc == null || loc.isEmpty() || loc.length() > 64) {
      return false;
    }
    for (int i = 0, n = loc.length(); i < n; i++) {
      char c = loc.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '-';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  public static boolean isSafeTokenRef(String ref) {
    if (ref == null || ref.isEmpty()) {
      return false;
    }
    String r = ref.trim();
    if (r.contains("..") || r.indexOf('\r') != -1 || r.indexOf('\n') != -1 || r.indexOf('\0') != -1 || r.indexOf(' ') != -1) {
      return false;
    }
    return SAFE_TOKEN_REF_PATTERN.matcher(r).matches();
  }

  /**
   * Strict token reference validator for tenant-controlled Developer App attributes
   * ({@code verifyapikey.VA-ApiKey.*_api_key_ref}). Restricts dereferencing strictly to attributes
   * on the caller's own Developer App, blocking cross-tenant/platform {@code propertyset.*},
   * {@code private.*}, and {@code apiproduct.*} secret exfiltration.
   */
  public static boolean isSafeClientAppTokenRef(String ref) {
    if (ref == null || ref.isEmpty()) {
      return false;
    }
    String r = ref.trim();
    if (r.contains("..") || r.indexOf('\r') != -1 || r.indexOf('\n') != -1 || r.indexOf('\0') != -1 || r.indexOf(' ') != -1) {
      return false;
    }
    return SAFE_CLIENT_APP_TOKEN_REF_PATTERN.matcher(r).matches();
  }

  /**
   * Builds a safe {@code verifyapikey.VA-ApiKey.<suffix>} flow variable key, returning {@code null}
   * if {@code suffix} would traverse into API Product ({@code apiproduct.*}), Developer
   * ({@code developer.*}), or reserved credentials (e.g., dot-prefixed model/publisher injection).
   */
  public static String safeClientAppVarKey(String suffix) {
    if (suffix == null || suffix.isEmpty()) {
      return null;
    }
    String trimmed = suffix.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    String candidate = "verifyapikey.VA-ApiKey." + trimmed;
    return isSafeClientAppTokenRef(candidate) ? candidate : null;
  }

  /**
   * Returns {@code true} only when {@code url} is a safe HTTPS URL targeting an official OpenAI
   * endpoint ({@code api.openai.com} or {@code *.openai.com}).
   */
  public static boolean isOfficialOpenAiUrl(String url) {
    if (url == null || url.isEmpty() || !isSafeUpstreamHttpsUrl(url, null)) {
      return false;
    }
    try {
      java.net.URI parsed = new java.net.URI(url.trim());
      String host = parsed.getHost();
      if (host == null || host.isEmpty()) {
        return false;
      }
      String lh = host.toLowerCase(java.util.Locale.ROOT);
      return "api.openai.com".equals(lh) || lh.endsWith(".openai.com");
    } catch (Exception e) {
      return false;
    }
  }

  public static boolean isSafeHeaderName(String hdr) {
    if (hdr == null || hdr.isEmpty()) {
      return false;
    }
    String h = hdr.trim();
    int len = h.length();
    if (len == 0 || len > 64) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      char c = h.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '_'
              || c == '-';
      if (!ok) {
        return false;
      }
    }
    return !"host".equalsIgnoreCase(h)
        && !"content-length".equalsIgnoreCase(h)
        && !"transfer-encoding".equalsIgnoreCase(h)
        && !"connection".equalsIgnoreCase(h);
  }

  public static String cleanTokenAttr(String val) {
    if (val == null || val.isEmpty()) {
      return null;
    }
    String s = val.trim();
    if (s.isEmpty() || "unset".equals(s) || "null".equals(s) || "undefined".equals(s)) {
      return null;
    }
    return s;
  }

  public static String stripControlChars(String val) {
    if (val == null || val.isEmpty()) {
      return "";
    }
    if (!hasControlChar(val)) {
      return val.trim();
    }
    StringBuilder sb = new StringBuilder(val.length());
    for (int i = 0, n = val.length(); i < n; i++) {
      char c = val.charAt(i);
      if (c >= 0x20 && c != 0x7F) {
        sb.append(c);
      }
    }
    return sb.toString().trim();
  }

  public static String cleanPatternToken(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    int start = 0;
    int end = raw.length();
    while (start < end && isTrimBracketQuoteWs(raw.charAt(start))) {
      start++;
    }
    while (end > start && isTrimBracketQuoteWs(raw.charAt(end - 1))) {
      end--;
    }
    return start >= end ? "" : raw.substring(start, end).toLowerCase();
  }

  private static boolean isTrimBracketQuoteWs(char c) {
    return c <= ' ' || c == '[' || c == ']' || c == '"';
  }

  private static boolean isAllAsciiDigits(String s) {
    if (s == null || s.isEmpty()) {
      return false;
    }
    for (int i = 0, n = s.length(); i < n; i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  public static boolean isTimestampExpired(String expVal) {
    if (expVal == null || expVal.isEmpty()) {
      return false;
    }
    String expStr = expVal.trim();
    if (expStr.isEmpty()
        || "unset".equalsIgnoreCase(expStr)
        || "null".equalsIgnoreCase(expStr)
        || "never".equalsIgnoreCase(expStr)) {
      return false;
    }
    long expMs;
    try {
      if (isAllAsciiDigits(expStr)) {
        expMs = Long.parseLong(expStr);
      } else if (expStr.length() == 10 && expStr.charAt(4) == '-' && expStr.charAt(7) == '-') {
        expMs =
            LocalDate.parse(expStr)
                .plusDays(1L)
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli();
      } else {
        char lastChar = expStr.charAt(expStr.length() - 1);
        if (lastChar == 'Z' || lastChar == 'z') {
          expMs = Instant.parse(expStr).toEpochMilli();
        } else {
          expMs = OffsetDateTime.parse(expStr).toInstant().toEpochMilli();
        }
      }
    } catch (Exception e) {
      // Fail closed: treat malformed non-empty expiration timestamps as expired
      return true;
    }
    if (expMs < 100000000000L) {
      expMs = expMs * 1000L;
    }
    return System.currentTimeMillis() >= expMs;
  }

  public static String usdToMicroStr(String val) {
    if (val == null || val.isEmpty()) {
      return "";
    }
    String s = val.trim();
    if (s.startsWith("$")) {
      s = s.substring(1).trim();
    }
    try {
      double num = Double.parseDouble(s);
      if (!Double.isFinite(num) || num < 0.0 || num > (Long.MAX_VALUE / 1_000_000.0)) {
        return "";
      }
      return String.valueOf(Math.round(num * 1_000_000.0));
    } catch (NumberFormatException e) {
      return "";
    }
  }

  public static String extractPathLocation(String pathSuffix, String fallbackLocation) {
    if (pathSuffix != null && !pathSuffix.isEmpty()) {
      final String marker = "/locations/";
      int idx = indexOfIgnoreCaseAscii(pathSuffix, marker);
      if (idx != -1) {
        int start = idx + marker.length();
        int slash = pathSuffix.indexOf('/', start);
        if (slash > start) {
          String loc = pathSuffix.substring(start, slash);
          if (isSafeLocation(loc)) {
            return loc;
          }
        }
      }
    }
    return fallbackLocation;
  }

  private static int indexOfIgnoreCaseAscii(String str, String needleLower) {
    int max = str.length() - needleLower.length();
    for (int i = 0; i <= max; i++) {
      if (str.regionMatches(true, i, needleLower, 0, needleLower.length())) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Replaces {@code /models/<oldModel>} with {@code /models/<primaryModel>} using zero-allocation
   * index slicing (immune to {@link Matcher#replaceFirst} {@code $1} / {@code \} back-reference
   * crashes).
   */
  public static String replaceModelInPathSuffix(String pathSuffix, String primaryModel) {
    if (pathSuffix == null || pathSuffix.isEmpty()) {
      return "";
    }
    if (primaryModel == null || !isSafeSegment(primaryModel)) {
      return pathSuffix;
    }
    final String marker = "/models/";
    int idx = pathSuffix.indexOf(marker);
    if (idx == -1) {
      return pathSuffix;
    }
    int modelStart = idx + marker.length();
    if (modelStart >= pathSuffix.length()) {
      return pathSuffix;
    }
    int modelEnd = modelStart;
    while (modelEnd < pathSuffix.length()) {
      char c = pathSuffix.charAt(modelEnd);
      if (c == '/' || c == ':' || c == '?') {
        break;
      }
      modelEnd++;
    }
    if (modelEnd == modelStart) {
      return pathSuffix;
    }
    StringBuilder sb =
        new StringBuilder(pathSuffix.length() - (modelEnd - modelStart) + primaryModel.length());
    sb.append(pathSuffix, 0, modelStart);
    sb.append(primaryModel);
    sb.append(pathSuffix, modelEnd, pathSuffix.length());
    return sb.toString();
  }

  /**
   * Replaces {@code /projects/<oldProject>} with {@code /projects/<newProjectId>} using
   * zero-allocation index slicing.
   */
  public static String replaceProjectInPathSuffix(String pathSuffix, String newProjectId) {
    if (pathSuffix == null || pathSuffix.isEmpty()) {
      return "";
    }
    if (newProjectId == null || !isSafeSegment(newProjectId)) {
      return pathSuffix;
    }
    final String marker = "/projects/";
    int idx = pathSuffix.indexOf(marker);
    if (idx == -1) {
      return pathSuffix;
    }
    int projStart = idx + marker.length();
    if (projStart >= pathSuffix.length()) {
      return pathSuffix;
    }
    int projEnd = projStart;
    while (projEnd < pathSuffix.length()) {
      char c = pathSuffix.charAt(projEnd);
      if (c == '/' || c == '?') {
        break;
      }
      projEnd++;
    }
    if (projEnd == projStart) {
      return pathSuffix;
    }
    if ((projEnd - projStart) == newProjectId.length()
        && pathSuffix.regionMatches(projStart, newProjectId, 0, newProjectId.length())) {
      return pathSuffix;
    }
    StringBuilder sb =
        new StringBuilder(pathSuffix.length() - (projEnd - projStart) + newProjectId.length());
    sb.append(pathSuffix, 0, projStart);
    sb.append(newProjectId);
    sb.append(pathSuffix, projEnd, pathSuffix.length());
    return sb.toString();
  }

  public static final class ArmorTemplateSpec {
    public final boolean enabled;
    public final String projectId;
    public final String location;
    public final String template;
    public final boolean valid;

    public ArmorTemplateSpec(boolean enabled, String projectId, String location, String template) {
      this(enabled, projectId, location, template, true);
    }

    public ArmorTemplateSpec(
        boolean enabled, String projectId, String location, String template, boolean valid) {
      this.enabled = enabled;
      this.projectId = projectId;
      this.location = location;
      this.template = template;
      this.valid = valid;
    }
  }

  public static ArmorTemplateSpec parseArmorTemplateSpec(
      String rawSpec, String defaultProj, String defaultLoc) {
    String safeDefProj = (defaultProj != null && isSafeSegment(defaultProj.trim())) ? defaultProj.trim() : "";
    String safeDefLoc = (defaultLoc != null && isSafeLocation(defaultLoc.trim())) ? defaultLoc.trim() : "";
    String clean = rawSpec != null ? rawSpec.trim() : "";
    String lower = clean.toLowerCase();
    if (clean.isEmpty()
        || "none".equals(lower)
        || "disabled".equals(lower)
        || "off".equals(lower)
        || "false".equals(lower)
        || "skip".equals(lower)) {
      return new ArmorTemplateSpec(false, safeDefProj, safeDefLoc, "none", true);
    }
    if (hasControlChar(clean)
        || clean.indexOf('%') != -1
        || clean.indexOf('?') != -1
        || clean.indexOf('#') != -1
        || clean.indexOf('\\') != -1
        || clean.contains("..")) {
      return new ArmorTemplateSpec(false, safeDefProj, safeDefLoc, "none", false);
    }
    Matcher fullMatch = FULL_ARMOR_TEMPLATE_PATTERN.matcher(clean);
    if (fullMatch.matches()) {
      String proj = fullMatch.group(1);
      String loc = fullMatch.group(2);
      String tmpl = fullMatch.group(3);
      if ("global".equalsIgnoreCase(loc)) {
        loc = safeDefLoc;
      }
      boolean ok = isSafeSegment(proj) && isSafeLocation(loc) && isSafeSegment(tmpl);
      return ok
          ? new ArmorTemplateSpec(true, proj, loc, tmpl, true)
          : new ArmorTemplateSpec(false, safeDefProj, safeDefLoc, "none", false);
    }
    Matcher locMatch = LOC_ARMOR_TEMPLATE_PATTERN.matcher(clean);
    if (locMatch.matches()) {
      String loc = locMatch.group(1);
      String tmpl = locMatch.group(2);
      if ("global".equalsIgnoreCase(loc)) {
        loc = safeDefLoc;
      }
      boolean ok = isSafeLocation(loc) && isSafeSegment(tmpl);
      return ok
          ? new ArmorTemplateSpec(true, safeDefProj, loc, tmpl, true)
          : new ArmorTemplateSpec(false, safeDefProj, safeDefLoc, "none", false);
    }
    if (isSafeSegment(clean)) {
      return new ArmorTemplateSpec(true, safeDefProj, safeDefLoc, clean, true);
    }
    return new ArmorTemplateSpec(false, safeDefProj, safeDefLoc, "none", false);
  }

  public static String asString(Object obj) {
    return obj != null ? String.valueOf(obj) : null;
  }

  private static final java.math.BigDecimal MIN_LONG_BD =
      java.math.BigDecimal.valueOf(Long.MIN_VALUE);
  private static final java.math.BigDecimal MAX_LONG_BD =
      java.math.BigDecimal.valueOf(Long.MAX_VALUE);

  public static long asLong(Object obj, long defVal) {
    if (obj == null) {
      return defVal;
    }
    if (obj instanceof Number) {
      if (obj instanceof Long
          || obj instanceof Integer
          || obj instanceof Short
          || obj instanceof Byte) {
        return ((Number) obj).longValue();
      }
      if (obj instanceof java.math.BigDecimal) {
        java.math.BigDecimal bd = (java.math.BigDecimal) obj;
        if (bd.signum() == 0) {
          return 0L;
        }
        if (bd.scale() > 0 && bd.precision() <= bd.scale()) {
          return 0L;
        }
        if (Math.abs((long) bd.scale()) > StrictJson.MAX_DECIMAL_SCALE) {
          return defVal;
        }
        if (bd.compareTo(MIN_LONG_BD) < 0 || bd.compareTo(MAX_LONG_BD) > 0) {
          return defVal;
        }
        return bd.longValue();
      }
      if (obj instanceof java.math.BigInteger) {
        java.math.BigInteger bi = (java.math.BigInteger) obj;
        if (bi.bitLength() > 63) {
          return defVal;
        }
        return bi.longValue();
      }
      if (obj instanceof Double || obj instanceof Float) {
        double d = ((Number) obj).doubleValue();
        if (!Double.isFinite(d) || d < Long.MIN_VALUE || d > Long.MAX_VALUE) {
          return defVal;
        }
      }
      return ((Number) obj).longValue();
    }
    try {
      String s = String.valueOf(obj).trim();
      if (s.isEmpty()) {
        return defVal;
      }
      if (s.indexOf('.') != -1) {
        double d = Double.parseDouble(s);
        if (!Double.isFinite(d) || d < Long.MIN_VALUE || d > Long.MAX_VALUE) {
          return defVal;
        }
        return (long) d;
      }
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return defVal;
    }
  }

  public static long asNonNegativeLong(Object obj, long defVal) {
    long parsed = asLong(obj, defVal);
    return parsed < 0L ? 0L : parsed;
  }

  public static long saturatingAdd(long a, long b) {
    long na = Math.max(0L, a);
    long nb = Math.max(0L, b);
    if (na > Long.MAX_VALUE - nb) {
      return Long.MAX_VALUE;
    }
    return na + nb;
  }

  public static double asDouble(Object obj, double defVal) {
    if (obj == null) {
      return defVal;
    }
    if (obj instanceof Number) {
      double d = ((Number) obj).doubleValue();
      return Double.isFinite(d) ? d : defVal;
    }
    try {
      String s = String.valueOf(obj).trim();
      if (s.isEmpty()) {
        return defVal;
      }
      double d = Double.parseDouble(s);
      return Double.isFinite(d) ? d : defVal;
    } catch (NumberFormatException e) {
      return defVal;
    }
  }

  public static double parseCleanRate(Object obj, double fallbackVal, boolean strictlyPositive) {
    if (obj == null) {
      return fallbackVal;
    }
    double d;
    if (obj instanceof Number) {
      d = ((Number) obj).doubleValue();
    } else {
      String s = String.valueOf(obj).trim();
      if (s.startsWith("$")) {
        s = s.substring(1).trim();
      }
      if (s.isEmpty()) {
        return fallbackVal;
      }
      try {
        d = Double.parseDouble(s);
      } catch (NumberFormatException e) {
        return fallbackVal;
      }
    }
    if (!Double.isFinite(d)) {
      return fallbackVal;
    }
    if (strictlyPositive ? (d <= 0.0) : (d < 0.0)) {
      return fallbackVal;
    }
    return d;
  }

  public static boolean isStrictZeroLimit(String raw) {
    if (raw == null || raw.isEmpty()) {
      return false;
    }
    String s = raw.trim();
    if (s.startsWith("$")) {
      s = s.substring(1).trim();
    }
    if (s.isEmpty()) {
      return false;
    }
    try {
      double d = Double.parseDouble(s);
      return Double.isFinite(d) && d == 0.0;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> asMap(Object obj) {
    return (obj instanceof Map) ? (Map<String, Object>) obj : null;
  }

  @SuppressWarnings("unchecked")
  public static List<Object> asList(Object obj) {
    return (obj instanceof List) ? (List<Object>) obj : null;
  }
}
