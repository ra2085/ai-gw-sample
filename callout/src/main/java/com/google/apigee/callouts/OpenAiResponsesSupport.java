/*
 * Copyright 2027 Google LLC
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

import com.google.apigee.callouts.util.GlobMatcher;
import com.google.apigee.callouts.util.StrictJson;
import com.google.apigee.callouts.util.VarCache;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Stateless, package-private utility class isolating Phase 1 OpenAI Responses API
 * ({@code POST /v1/responses}) native pass-through validation, routing, Model Armor extraction,
 * and unary billing helpers.
 *
 * <p>Holds zero mutable state, reads Apigee flow variables exclusively via {@link VarCache},
 * uses {@link StrictJson} for RFC-8259 parsing, and never touches {@code TransportMessage} or
 * blocking I/O.
 */
final class OpenAiResponsesSupport {

  private static final int MAX_ARMOR_SCAN_CHARS = 32768;
  private static final int INSTRUCTIONS_MIN_FLOOR = 4096;
  private static final String DEFAULT_RESPONSES_BASE_PATH = "/v1/responses";
  private static final String CHAT_COMPLETIONS_SUFFIX = "/chat/completions";
  private static final String RESPONSES_SUFFIX = "/responses";
  private static final String CANONICAL_OPENAI_CHAT_URL =
      "https://api.openai.com/v1/chat/completions";
  private static final String CANONICAL_FOUNDRY_CHAT_SUFFIX = "/openai/v1/chat/completions";

  private static final Set<String> HOSTED_TOOL_EXACT_TYPES =
      Set.of(
          "web_search",
          "web_search_preview",
          "code_interpreter",
          "file_search",
          "image_generation",
          "mcp",
          "computer_use_preview");

  private static final String[] JUDGE_TIER_AND_TASK_KEYS =
      new String[] {
        "propertyset.model_locations.tier.low",
        "propertyset.model_locations.tier.medium",
        "propertyset.model_locations.tier.high",
        "propertyset.model_locations.tier.max",
        "propertyset.model_locations.task.coding",
        "propertyset.model_locations.task.reasoning",
        "propertyset.model_locations.task.creative_writing",
        "propertyset.model_locations.task.summarization",
        "propertyset.model_locations.task.extraction",
        "propertyset.model_locations.task.simple_chat"
      };

  private OpenAiResponsesSupport() {}

  static final class ResolvedResponsesUrl {
    final String url;
    final boolean fromClientApp;

    ResolvedResponsesUrl(String url, boolean fromClientApp) {
      this.url = url;
      this.fromClientApp = fromClientApp;
    }
  }

  static boolean isResponsesEndpoint(VarCache vars) {
    if (vars == null) {
      return false;
    }
    String proxyName = vars.getOrDefault("proxy.name", "");
    if ("openai-responses".equals(proxyName)) {
      return true;
    }
    String basePath = trimTrailingSlashes(vars.getOrDefault("proxy.basepath", ""));
    if (basePath.isEmpty()) {
      return false;
    }
    String configuredPath =
        trimTrailingSlashes(
            vars.getOrDefault("propertyset.config.responses_base_path", DEFAULT_RESPONSES_BASE_PATH));
    return !configuredPath.isEmpty() && configuredPath.equals(basePath);
  }

  static boolean isResponsesFormat(VarCache vars) {
    if (vars == null) {
      return false;
    }
    return "openai_responses".equals(vars.getNonEmpty("request_format"))
        || isResponsesEndpoint(vars);
  }

  static String extractResponsesRequestVars(
      Map<String, Object> body, VarCache vars, String model, boolean materializePrompt) {
    if (body == null) {
      vars.set("prompt_char_len", "0");
      return materializePrompt ? "" : null;
    }

    if (Boolean.TRUE.equals(body.get("background"))) {
      throw new RequestRouterAndTranscoderCallout.InvalidRequestViolationException(
          "Background execution mode (background=true) is not supported on /v1/responses.",
          "background_mode_not_supported",
          "background");
    }

    boolean allowUpstreamStore =
        "true".equalsIgnoreCase(vars.getString("propertyset.config.responses_allow_upstream_store"));
    if (!allowUpstreamStore && Boolean.TRUE.equals(body.get("store"))) {
      throw new RequestRouterAndTranscoderCallout.InvalidRequestViolationException(
          "Upstream response storage (store=true) is disabled by gateway policy. Omit 'store' or set 'store: false'.",
          "upstream_store_not_allowed",
          "store");
    }

    boolean allowHostedTools =
        "true".equalsIgnoreCase(vars.getString("propertyset.config.responses_allow_hosted_tools"));
    List<Object> tools = GlobMatcher.asList(body.get("tools"));
    if (!allowHostedTools && tools != null) {
      for (Object tObj : tools) {
        Map<String, Object> tool = GlobMatcher.asMap(tObj);
        if (tool == null) {
          continue;
        }
        String tType = GlobMatcher.asString(tool.get("type"));
        if (isHostedToolType(tType)) {
          throw new RequestRouterAndTranscoderCallout.InvalidRequestViolationException(
              "OpenAI hosted tool '"
                  + tType
                  + "' is disabled by gateway policy (features.responses.allow_hosted_tools=false).",
              "hosted_tool_not_allowed",
              "tools");
        }
      }
    }

    String instructions = body.get("instructions") instanceof String ? (String) body.get("instructions") : "";
    List<String> inputSegments = materializePrompt ? new ArrayList<>() : null;
    long[] totalLen = new long[] {0L};
    boolean[] hasGcsUri = new boolean[] {false};

    if (!instructions.isEmpty()) {
      totalLen[0] += instructions.length();
    }

    Object inputObj = body.get("input");
    collectInputTextAndValidateMedia(inputObj, inputSegments, totalLen, hasGcsUri, vars);

    if (hasGcsUri[0]) {
      vars.set("responses_has_gcs_uri", "true");
    } else {
      vars.set("responses_has_gcs_uri", "false");
    }
    vars.set("prompt_char_len", String.valueOf(Math.max(0L, totalLen[0])));

    if (!materializePrompt) {
      return null;
    }

    int instrFloor = instructions.isEmpty() ? 0 : Math.min(INSTRUCTIONS_MIN_FLOOR, instructions.length());
    int inputBudget = MAX_ARMOR_SCAN_CHARS - instrFloor;
    String inputSlice = buildTailFirstSlice(inputSegments, inputBudget);
    int inputUsed = inputSlice.length();
    vars.set("responses_input_text_len", String.valueOf(inputUsed));

    if (instructions.isEmpty()) {
      return inputSlice;
    }

    int sepLen = inputUsed > 0 ? 1 : 0;
    int remainingForInstr = Math.max(0, MAX_ARMOR_SCAN_CHARS - inputUsed - sepLen);
    if (remainingForInstr == 0) {
      return inputSlice;
    }

    String instrSlice;
    if (instructions.length() <= remainingForInstr) {
      instrSlice = instructions;
    } else {
      int head = remainingForInstr / 2;
      int tail = remainingForInstr - head;
      StringBuilder isb = new StringBuilder(remainingForInstr);
      if (head > 0) {
        isb.append(instructions, 0, head);
      }
      if (tail > 0) {
        isb.append(instructions, instructions.length() - tail, instructions.length());
      }
      instrSlice = isb.toString();
    }

    if (inputUsed == 0) {
      return instrSlice;
    }
    StringBuilder combined = new StringBuilder(inputUsed + 1 + instrSlice.length());
    combined.append(inputSlice).append('\n').append(instrSlice);
    return combined.toString();
  }

  static String extractJudgeInputFallbackText(Map<String, Object> body) {
    if (body == null) {
      return "";
    }
    List<String> inputSegments = new ArrayList<>();
    long[] totalLen = new long[] {0L};
    collectInputTextOnly(body.get("input"), inputSegments, totalLen);
    if (inputSegments.isEmpty()) {
      Object instr = body.get("instructions");
      return instr instanceof String ? (String) instr : "";
    }
    return buildTailFirstSlice(inputSegments, 1500);
  }

  static ResolvedResponsesUrl resolveResponsesUrlOrThrow(
      VarCache vars,
      String requestedModel,
      String primaryModel,
      String publisher,
      String configuredTarget,
      String rawCustomUrl,
      String responsesUrlProp,
      String supportsResponsesProp,
      boolean isEmbeddings,
      boolean urlFromClientApp) {
    // Row 1: Embedding model rejection
    if (isEmbeddings) {
      throw new RequestRouterAndTranscoderCallout.InvalidRequestViolationException(
          "Embedding model '"
              + primaryModel
              + "' is not supported on /v1/responses. Use /v1/embeddings instead.",
          "embedding_model_not_supported",
          "model");
    }

    String normSupports =
        supportsResponsesProp != null ? supportsResponsesProp.trim().toLowerCase(Locale.ROOT) : "";

    // Row 2: Explicit opt-out
    if ("false".equals(normSupports)) {
      throw unsupportedModelException(requestedModel, primaryModel, configuredTarget);
    }

    boolean explicitSupportsTrue = "true".equals(normSupports);

    // Client-app URL override takes precedence over catalog responses_url (preserving urlFromClientApp)
    if (urlFromClientApp && rawCustomUrl != null && !rawCustomUrl.isEmpty()) {
      String resolvedClientUrl = resolveClientOverrideResponsesUrl(rawCustomUrl, explicitSupportsTrue);
      if (resolvedClientUrl != null) {
        vars.set("upstream_protocol", "responses_native");
        return new ResolvedResponsesUrl(resolvedClientUrl, true);
      }
      throw unsupportedModelException(requestedModel, primaryModel, configuredTarget);
    }

    // Row 3: Explicit catalog responses_url
    if (responsesUrlProp != null && !responsesUrlProp.trim().isEmpty()) {
      vars.set("upstream_protocol", "responses_native");
      return new ResolvedResponsesUrl(responsesUrlProp.trim(), false);
    }

    // Row 4: Vertex AI OpenMaaS (/endpoints/openapi/responses)
    if (explicitSupportsTrue
        && "gemini-openai-compat".equals(configuredTarget)
        && (rawCustomUrl == null || rawCustomUrl.isEmpty())) {
      vars.set("upstream_protocol", "responses_native");
      return new ResolvedResponsesUrl(null, false);
    }

    // Row 5 & Row 6: Derive /responses from custom_url ending with /chat/completions
    if (rawCustomUrl != null && !rawCustomUrl.isEmpty()) {
      String derived = deriveResponsesUrlFromCustomUrl(rawCustomUrl, explicitSupportsTrue);
      if (derived != null) {
        vars.set("upstream_protocol", "responses_native");
        return new ResolvedResponsesUrl(derived, false);
      }
      throw unsupportedModelException(requestedModel, primaryModel, configuredTarget);
    }

    // Row 7: Direct OpenAI model (publisher = "openai", no custom_url)
    if ("openai".equals(publisher)) {
      String clientOaiBaseUrl = vars.getNonEmpty("verifyapikey.VA-ApiKey.openai_base_url");
      boolean fromClient = clientOaiBaseUrl != null;
      String openAiBaseUrl =
          fromClient
              ? clientOaiBaseUrl
              : vars.getOrDefault("propertyset.config.openai_base_url", "https://api.openai.com/v1");
      openAiBaseUrl = trimTrailingSlashes(openAiBaseUrl);
      vars.set("upstream_protocol", "responses_native");
      return new ResolvedResponsesUrl(openAiBaseUrl + RESPONSES_SUFFIX, fromClient);
    }

    // Row 8: All other backends (non-native in Phase 1)
    throw unsupportedModelException(requestedModel, primaryModel, configuredTarget);
  }

  static boolean hasAnyNativeResponsesCandidate(
      VarCache vars,
      Set<String> catalogModels,
      String defaultModel,
      String defaultFallback,
      String defaultPublisher,
      String defaultTarget,
      String defaultFormat,
      boolean checkRbac,
      boolean hasWildcardAll,
      List<String> normAllowPatterns) {
    for (String k : JUDGE_TIER_AND_TASK_KEYS) {
      String m = vars.getNonEmpty(k);
      if (m != null
          && (catalogModels.isEmpty() || catalogModels.contains(m))
          && (!checkRbac || isModelAllowedByPatterns(m, hasWildcardAll, normAllowPatterns))
          && isCatalogModelNativeResponses(vars, m, defaultPublisher, defaultTarget, defaultFormat)) {
        return true;
      }
    }
    if (defaultModel != null
        && (!checkRbac || isModelAllowedByPatterns(defaultModel, hasWildcardAll, normAllowPatterns))
        && isCatalogModelNativeResponses(vars, defaultModel, defaultPublisher, defaultTarget, defaultFormat)) {
      return true;
    }
    if (defaultFallback != null
        && (!checkRbac || isModelAllowedByPatterns(defaultFallback, hasWildcardAll, normAllowPatterns))
        && isCatalogModelNativeResponses(vars, defaultFallback, defaultPublisher, defaultTarget, defaultFormat)) {
      return true;
    }
    for (String cm : catalogModels) {
      if ((!checkRbac || isModelAllowedByPatterns(cm, hasWildcardAll, normAllowPatterns))
          && isCatalogModelNativeResponses(vars, cm, defaultPublisher, defaultTarget, defaultFormat)) {
        return true;
      }
    }
    return false;
  }

  static void prepareNativeResponsesRequest(
      Map<String, Object> body, VarCache vars, boolean isVertexIamTarget) {
    if (isVertexIamTarget && "true".equals(vars.getString("responses_has_gcs_uri")) && body != null) {
      String[] lazyGcsBuckets = new String[] {null};
      validateGcsMediaUrisInInput(body.get("input"), vars, lazyGcsBuckets);
    }

    boolean allowUpstreamStore =
        "true".equalsIgnoreCase(vars.getString("propertyset.config.responses_allow_upstream_store"));
    if (body != null && !allowUpstreamStore && !body.containsKey("store")) {
      body.put("store", Boolean.FALSE);
    }

    vars.set("target.copy.queryparams", "false");
  }

  static void extractNativeResponsesUsageAndArmorText(String rawBody, VarCache vars) {
    if (rawBody == null || rawBody.trim().isEmpty()) {
      return;
    }
    Map<String, Object> parsed = StrictJson.parseObject(rawBody, false);
    vars.set("response_tokens_extracted", "true");
    vars.set("response_partial_extracted", "true");

    Map<String, Object> usage = GlobMatcher.asMap(parsed.get("usage"));
    if (usage != null) {
      long inputTokens = GlobMatcher.asNonNegativeLong(usage.get("input_tokens"), 0L);
      long outputTokens = GlobMatcher.asNonNegativeLong(usage.get("output_tokens"), 0L);
      long totalTokens = GlobMatcher.asNonNegativeLong(usage.get("total_tokens"), 0L);

      long cachedTokens = 0L;
      Map<String, Object> inDetails = GlobMatcher.asMap(usage.get("input_tokens_details"));
      if (inDetails != null) {
        cachedTokens = GlobMatcher.asNonNegativeLong(inDetails.get("cached_tokens"), 0L);
      }

      long reasoningTokens = 0L;
      Map<String, Object> outDetails = GlobMatcher.asMap(usage.get("output_tokens_details"));
      if (outDetails != null) {
        reasoningTokens = GlobMatcher.asNonNegativeLong(outDetails.get("reasoning_tokens"), 0L);
      }

      vars.set("prompt_tokens", String.valueOf(Math.max(0L, inputTokens)));
      vars.set("cached_prompt_tokens", String.valueOf(Math.max(0L, cachedTokens)));
      vars.set("reasoning_tokens", String.valueOf(Math.max(0L, reasoningTokens)));
      vars.set("completion_tokens", String.valueOf(Math.max(0L, outputTokens)));
      if (totalTokens > 0L) {
        vars.set("upstream_total_tokens", String.valueOf(totalTokens));
      }
    }

    if (!"false".equals(vars.getString("model_armor_response_enabled"))) {
      StringBuilder sb = new StringBuilder();
      List<Object> output = GlobMatcher.asList(parsed.get("output"));
      if (output != null) {
        for (Object itemObj : output) {
          if (sb.length() >= MAX_ARMOR_SCAN_CHARS) {
            break;
          }
          Map<String, Object> item = GlobMatcher.asMap(itemObj);
          if (item == null) {
            continue;
          }
          String itemType = GlobMatcher.asString(item.get("type"));
          if ("message".equals(itemType)) {
            List<Object> contentList = GlobMatcher.asList(item.get("content"));
            if (contentList != null) {
              for (Object partObj : contentList) {
                if (sb.length() >= MAX_ARMOR_SCAN_CHARS) {
                  break;
                }
                Map<String, Object> part = GlobMatcher.asMap(partObj);
                if (part == null) {
                  continue;
                }
                String pType = GlobMatcher.asString(part.get("type"));
                if ("output_text".equals(pType) && part.get("text") instanceof String) {
                  appendCappedArmorChunk(sb, (String) part.get("text"));
                } else if ("refusal".equals(pType) && part.get("refusal") instanceof String) {
                  appendCappedArmorChunk(sb, (String) part.get("refusal"));
                }
              }
            }
          } else if ("function_call".equals(itemType) && item.get("arguments") instanceof String) {
            appendCappedArmorChunk(sb, (String) item.get("arguments"));
          } else if ("custom_tool_call".equals(itemType) && item.get("input") instanceof String) {
            appendCappedArmorChunk(sb, (String) item.get("input"));
          } else if ("local_shell_call".equals(itemType)) {
            Object actionObj = item.get("action");
            if (actionObj != null) {
              appendCappedArmorChunk(sb, StrictJson.stringify(actionObj));
            }
          } else if ("mcp_call".equals(itemType)) {
            if (item.get("arguments") instanceof String) {
              appendCappedArmorChunk(sb, (String) item.get("arguments"));
            }
            if (item.get("output") instanceof String) {
              appendCappedArmorChunk(sb, (String) item.get("output"));
            }
          }
        }
      }
      if (sb.length() > 0) {
        vars.set("response_partial", sb.toString());
      }
    }
  }

  static boolean isCatalogModelNativeResponses(
      VarCache vars,
      String candidateModel,
      String defaultPublisher,
      String defaultTarget,
      String defaultFormat) {
    if (candidateModel == null || candidateModel.isEmpty()) {
      return false;
    }
    String upstreamForEmb =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".upstream_model");
    if (candidateModel.contains("embedding")
        || (upstreamForEmb != null && upstreamForEmb.contains("embedding"))) {
      return false;
    }
    String supportsProp =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".supports_responses");
    String normSupports =
        supportsProp != null ? supportsProp.trim().toLowerCase(Locale.ROOT) : "";
    if ("false".equals(normSupports)) {
      return false;
    }
    String responsesUrlProp =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".responses_url");
    if (responsesUrlProp != null && !responsesUrlProp.trim().isEmpty()) {
      return true;
    }
    String configuredPublisher =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".publisher");
    String publisher =
        configuredPublisher != null
            ? configuredPublisher
            : (GlobMatcher.isOpenAiModelName(candidateModel) ? "openai" : defaultPublisher);
    String rawCustomUrl =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".url");
    String configuredTarget =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".target");
    String configuredFormat =
        vars.getNonEmpty("propertyset.model_locations." + candidateModel + ".format");
    String effTarget =
        resolvePreliminaryTarget(
            publisher, rawCustomUrl, configuredTarget, configuredFormat, defaultTarget, defaultFormat);
    boolean explicitTrue = "true".equals(normSupports);
    if (explicitTrue && "gemini-openai-compat".equals(effTarget) && rawCustomUrl == null) {
      return true;
    }
    if (rawCustomUrl != null) {
      return deriveResponsesUrlFromCustomUrl(rawCustomUrl, explicitTrue) != null;
    }
    return "openai".equals(publisher);
  }

  static String resolvePreliminaryTarget(
      String publisher,
      String rawCustomUrl,
      String configuredTarget,
      String configuredFormat,
      String defaultTarget,
      String defaultFormat) {
    if (configuredTarget != null && !configuredTarget.isEmpty()) {
      return configuredTarget;
    }
    String modelFormat =
        configuredFormat != null
            ? configuredFormat
            : ("anthropic".equals(publisher)
                ? "anthropic"
                : ((!"google".equals(publisher) || rawCustomUrl != null) ? "openai" : defaultFormat));
    if ("openai".equals(publisher) && "openai".equals(modelFormat)) {
      return "openai-custom";
    }
    if ("anthropic".equals(publisher) || "anthropic".equals(modelFormat)) {
      return "claude";
    }
    if ("openai".equals(modelFormat)) {
      return "gemini-openai-compat";
    }
    return defaultTarget;
  }

  private static boolean isHostedToolType(String toolType) {
    if (toolType == null || toolType.isEmpty()) {
      return false;
    }
    String lower = toolType.trim().toLowerCase(Locale.ROOT);
    return lower.startsWith("web_search_preview_") || HOSTED_TOOL_EXACT_TYPES.contains(lower);
  }

  private static boolean isModelAllowedByPatterns(
      String modelName, boolean hasWildcardAll, List<String> normAllowPatterns) {
    if (hasWildcardAll) {
      return true;
    }
    if (modelName == null || modelName.isEmpty() || normAllowPatterns == null) {
      return false;
    }
    String lowerModel = modelName.toLowerCase(Locale.ROOT);
    for (String pat : normAllowPatterns) {
      if (GlobMatcher.matchesGlob(lowerModel, pat)) {
        return true;
      }
    }
    return false;
  }

  private static RequestRouterAndTranscoderCallout.InvalidRequestViolationException
      unsupportedModelException(String requestedModel, String primaryModel, String targetName) {
    String label =
        (requestedModel != null && !requestedModel.isEmpty() && !requestedModel.equals(primaryModel))
            ? (requestedModel + " -> " + primaryModel)
            : primaryModel;
    String backend = (targetName != null && !targetName.isEmpty()) ? targetName : "unknown";
    return new RequestRouterAndTranscoderCallout.InvalidRequestViolationException(
        "Model '"
            + label
            + "' on backend '"
            + backend
            + "' does not support native /v1/responses. Configure a Responses-capable model or responses_url.",
        "unsupported_model_for_responses",
        "model");
  }

  private static String resolveClientOverrideResponsesUrl(
      String rawClientUrl, boolean explicitSupportsTrue) {
    String trimmed = rawClientUrl.trim();
    int qIdx = trimmed.indexOf('?');
    String pathPart = trimTrailingSlashes(qIdx >= 0 ? trimmed.substring(0, qIdx) : trimmed);
    String lowerPath = pathPart.toLowerCase(Locale.ROOT);
    if (lowerPath.endsWith(RESPONSES_SUFFIX)) {
      return trimmed;
    }
    return deriveResponsesUrlFromCustomUrl(trimmed, explicitSupportsTrue);
  }

  private static String deriveResponsesUrlFromCustomUrl(
      String rawCustomUrl, boolean explicitSupportsTrue) {
    String trimmed = rawCustomUrl.trim();
    int qIdx = trimmed.indexOf('?');
    String pathPart = trimTrailingSlashes(qIdx >= 0 ? trimmed.substring(0, qIdx) : trimmed);
    String queryPart = qIdx >= 0 ? trimmed.substring(qIdx) : "";
    String lowerPath = pathPart.toLowerCase(Locale.ROOT);

    if (lowerPath.contains("/deployments/")) {
      return null;
    }
    if (!lowerPath.endsWith(CHAT_COMPLETIONS_SUFFIX)) {
      return null;
    }
    if (explicitSupportsTrue) {
      return pathPart.substring(0, pathPart.length() - CHAT_COMPLETIONS_SUFFIX.length())
          + RESPONSES_SUFFIX
          + queryPart;
    }
    if (CANONICAL_OPENAI_CHAT_URL.equals(lowerPath)
        || lowerPath.endsWith(CANONICAL_FOUNDRY_CHAT_SUFFIX)) {
      return pathPart.substring(0, pathPart.length() - CHAT_COMPLETIONS_SUFFIX.length())
          + RESPONSES_SUFFIX
          + queryPart;
    }
    return null;
  }

  private static void collectInputTextAndValidateMedia(
      Object inputObj,
      List<String> segments,
      long[] totalLen,
      boolean[] hasGcsUri,
      VarCache vars) {
    collectInputInternal(inputObj, segments, totalLen, hasGcsUri, true, vars, new String[] {null});
  }

  private static void collectInputTextOnly(
      Object inputObj, List<String> segments, long[] totalLen) {
    collectInputInternal(inputObj, segments, totalLen, new boolean[] {false}, false, null, null);
  }

  private static void collectInputInternal(
      Object inputObj,
      List<String> segments,
      long[] totalLen,
      boolean[] hasGcsUri,
      boolean validateMedia,
      VarCache vars,
      String[] lazyMediaHosts) {
    if (inputObj == null) {
      return;
    }
    if (inputObj instanceof String) {
      addSegment(segments, totalLen, (String) inputObj);
      return;
    }
    List<Object> items = GlobMatcher.asList(inputObj);
    if (items == null) {
      return;
    }
    for (Object itemObj : items) {
      if (itemObj instanceof String) {
        addSegment(segments, totalLen, (String) itemObj);
        continue;
      }
      Map<String, Object> item = GlobMatcher.asMap(itemObj);
      if (item == null) {
        continue;
      }
      String itemType = GlobMatcher.asString(item.get("type"));
      if ("input_image".equals(itemType) || "input_file".equals(itemType)) {
        if (validateMedia) {
          validateMediaPartStep5(item, hasGcsUri, vars, lazyMediaHosts);
        }
        continue;
      }

      Object content = item.get("content");
      if (content instanceof String) {
        addSegment(segments, totalLen, (String) content);
      } else if (content instanceof List) {
        for (Object partObj : (List<?>) content) {
          Map<String, Object> part = GlobMatcher.asMap(partObj);
          if (part == null) {
            continue;
          }
          String pType = GlobMatcher.asString(part.get("type"));
          if ("input_image".equals(pType) || "input_file".equals(pType)) {
            if (validateMedia) {
              validateMediaPartStep5(part, hasGcsUri, vars, lazyMediaHosts);
            }
          } else if (part.get("text") instanceof String) {
            addSegment(segments, totalLen, (String) part.get("text"));
          } else if (part.get("refusal") instanceof String) {
            addSegment(segments, totalLen, (String) part.get("refusal"));
          }
        }
      }

      if ("function_call".equals(itemType) && item.get("arguments") instanceof String) {
        addSegment(segments, totalLen, (String) item.get("arguments"));
      } else if ("function_call_output".equals(itemType)
          || "custom_tool_call_output".equals(itemType)
          || "local_shell_call_output".equals(itemType)) {
        Object outObj = item.get("output");
        if (outObj instanceof String) {
          addSegment(segments, totalLen, (String) outObj);
        } else if (outObj != null) {
          addSegment(segments, totalLen, StrictJson.stringify(outObj));
        }
      } else if ("custom_tool_call".equals(itemType) && item.get("input") instanceof String) {
        addSegment(segments, totalLen, (String) item.get("input"));
      } else if ("local_shell_call".equals(itemType) && item.get("action") != null) {
        addSegment(segments, totalLen, StrictJson.stringify(item.get("action")));
      } else if (item.get("text") instanceof String) {
        addSegment(segments, totalLen, (String) item.get("text"));
      }
    }
  }

  private static void validateMediaPartStep5(
      Map<String, Object> part, boolean[] hasGcsUri, VarCache vars, String[] lazyMediaHosts) {
    String imageUrl = extractUrlField(part.get("image_url"));
    if (imageUrl != null) {
      checkStep5MediaUri(imageUrl, hasGcsUri, vars, lazyMediaHosts);
    }
    String fileUrl = extractUrlField(part.get("file_url"));
    if (fileUrl != null) {
      checkStep5MediaUri(fileUrl, hasGcsUri, vars, lazyMediaHosts);
    }
    Object fileDataObj = part.get("file_data");
    if (fileDataObj instanceof String) {
      String fd = ((String) fileDataObj).trim();
      if (fd.regionMatches(true, 0, "gs://", 0, 5)) {
        hasGcsUri[0] = true;
      } else if (fd.contains("://") && !fd.regionMatches(true, 0, "data:", 0, 5)) {
        checkStep5MediaUri(fd, hasGcsUri, vars, lazyMediaHosts);
      }
    }
  }

  private static void checkStep5MediaUri(
      String rawUri, boolean[] hasGcsUri, VarCache vars, String[] lazyMediaHosts) {
    String u = rawUri.trim();
    if (u.isEmpty() || u.regionMatches(true, 0, "data:", 0, 5)) {
      return;
    }
    if (u.regionMatches(true, 0, "gs://", 0, 5)) {
      hasGcsUri[0] = true;
      return;
    }
    String allowedMediaHosts =
        lazyMediaHosts != null
            ? RequestRouterAndTranscoderCallout.resolveAllowedMediaHosts(vars, lazyMediaHosts)
            : null;
    if (!GlobMatcher.isSafeUpstreamHttpsUrl(u, allowedMediaHosts)) {
      throw new RequestRouterAndTranscoderCallout.InvalidRequestViolationException(
          "Invalid or disallowed external media URI in Responses input.",
          "invalid_media_url",
          "input");
    }
  }

  private static void validateGcsMediaUrisInInput(
      Object inputObj, VarCache vars, String[] lazyGcsBuckets) {
    List<Object> items = GlobMatcher.asList(inputObj);
    if (items == null) {
      return;
    }
    for (Object itemObj : items) {
      Map<String, Object> item = GlobMatcher.asMap(itemObj);
      if (item == null) {
        continue;
      }
      String itemType = GlobMatcher.asString(item.get("type"));
      if ("input_image".equals(itemType) || "input_file".equals(itemType)) {
        validateGcsMediaPart(item, vars, lazyGcsBuckets);
        continue;
      }
      List<Object> content = GlobMatcher.asList(item.get("content"));
      if (content != null) {
        for (Object partObj : content) {
          Map<String, Object> part = GlobMatcher.asMap(partObj);
          if (part == null) {
            continue;
          }
          String pType = GlobMatcher.asString(part.get("type"));
          if ("input_image".equals(pType) || "input_file".equals(pType)) {
            validateGcsMediaPart(part, vars, lazyGcsBuckets);
          }
        }
      }
    }
  }

  private static void validateGcsMediaPart(
      Map<String, Object> part, VarCache vars, String[] lazyGcsBuckets) {
    String imageUrl = extractUrlField(part.get("image_url"));
    if (imageUrl != null && imageUrl.trim().regionMatches(true, 0, "gs://", 0, 5)) {
      RequestRouterAndTranscoderCallout.validateMediaUriForGemini(
          imageUrl, RequestRouterAndTranscoderCallout.resolveAllowedGcsBuckets(vars, lazyGcsBuckets));
    }
    String fileUrl = extractUrlField(part.get("file_url"));
    if (fileUrl != null && fileUrl.trim().regionMatches(true, 0, "gs://", 0, 5)) {
      RequestRouterAndTranscoderCallout.validateMediaUriForGemini(
          fileUrl, RequestRouterAndTranscoderCallout.resolveAllowedGcsBuckets(vars, lazyGcsBuckets));
    }
    Object fileDataObj = part.get("file_data");
    if (fileDataObj instanceof String) {
      String fd = ((String) fileDataObj).trim();
      if (fd.regionMatches(true, 0, "gs://", 0, 5)) {
        RequestRouterAndTranscoderCallout.validateMediaUriForGemini(
            fd, RequestRouterAndTranscoderCallout.resolveAllowedGcsBuckets(vars, lazyGcsBuckets));
      }
    }
  }

  private static String extractUrlField(Object fieldObj) {
    if (fieldObj instanceof String) {
      return (String) fieldObj;
    }
    Map<String, Object> map = GlobMatcher.asMap(fieldObj);
    if (map != null && map.get("url") instanceof String) {
      return (String) map.get("url");
    }
    return null;
  }

  private static void addSegment(List<String> segments, long[] totalLen, String text) {
    if (text == null || text.isEmpty()) {
      return;
    }
    totalLen[0] += text.length();
    if (segments != null) {
      segments.add(text);
    }
  }

  private static String buildTailFirstSlice(List<String> segments, int budget) {
    if (segments.isEmpty() || budget <= 0) {
      return "";
    }
    List<String> chosenReversed = new ArrayList<>();
    int remaining = budget;
    for (int i = segments.size() - 1; i >= 0 && remaining > 0; i--) {
      String seg = segments.get(i);
      if (seg.isEmpty()) {
        continue;
      }
      int sep = chosenReversed.isEmpty() ? 0 : 1;
      if (remaining <= sep) {
        break;
      }
      int avail = remaining - sep;
      if (seg.length() <= avail) {
        chosenReversed.add(seg);
        remaining -= (seg.length() + sep);
      } else {
        chosenReversed.add(seg.substring(seg.length() - avail));
        remaining = 0;
      }
    }
    Collections.reverse(chosenReversed);
    return String.join("\n", chosenReversed);
  }

  private static void appendCappedArmorChunk(StringBuilder sb, String text) {
    if (text == null || text.isEmpty() || sb.length() >= MAX_ARMOR_SCAN_CHARS) {
      return;
    }
    if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ' && sb.charAt(sb.length() - 1) != '\n') {
      sb.append(' ');
    }
    int remaining = MAX_ARMOR_SCAN_CHARS - sb.length();
    if (remaining <= 0) {
      return;
    }
    if (text.length() <= remaining) {
      sb.append(text);
    } else {
      sb.append(text, 0, remaining);
    }
  }

  private static String trimTrailingSlashes(String s) {
    if (s == null || s.isEmpty()) {
      return "";
    }
    int end = s.length();
    while (end > 0 && s.charAt(end - 1) == '/') {
      end--;
    }
    return end == s.length() ? s : s.substring(0, end);
  }
}
