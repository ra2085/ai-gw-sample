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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * Stateless, thread-safe Java Callout consolidating the 4 response transcoding, token extraction,
 * and invoice-accurate monetization calculation scripts:
 * <ul>
 *   <li>{@code gemini_to_anthropic_resp} (replaces {@code gemini_to_anthropic_resp.js})</li>
 *   <li>{@code anthropic_to_openai_resp} (replaces {@code anthropic_to_openai_resp.js})</li>
 *   <li>{@code calculate_tokens_non_streaming} (replaces {@code calculate_tokens_non_streaming.js})</li>
 *   <li>{@code calculate_monetization_cost} (replaces {@code calculate_monetization_cost.js})</li>
 * </ul>
 */
public final class ResponseTranscoderAndCostCallout extends BaseCallout {

  public ResponseTranscoderAndCostCallout(Map properties) {
    super(properties);
  }

  @Override
  public String getVarprefix() {
    return "resp_callout_";
  }

  @Override
  public ExecutionResult execute(MessageContext msgCtxt, ExecutionContext exeCtxt) {
    VarCache vars = new VarCache(msgCtxt).withFallbackProperties(this.staticPropertySets);
    String action = resolveAction(msgCtxt, "calculate_tokens_non_streaming");
    try {
      switch (action) {
        case "gemini_to_anthropic_resp":
          executeGeminiToAnthropicResp(vars);
          break;
        case "anthropic_to_openai_resp":
          executeAnthropicToOpenAiResp(vars);
          break;
        case "gemini_to_openai_resp":
          executeGeminiToOpenAiResp(vars);
          break;
        case "calculate_tokens_non_streaming":
          executeCalculateTokensNonStreaming(vars);
          break;
        case "calculate_monetization_cost":
          executeCalculateMonetizationCost(vars);
          break;
        default:
          throw new IllegalStateException("Unsupported ResponseTranscoderAndCostCallout action: " + action);
      }
      return ExecutionResult.SUCCESS;
    } catch (Exception e) {
      setExceptionVariables(e, msgCtxt);
      if ("calculate_monetization_cost".equals(action)) {
        vars.set("tx_cost_usd", "0.000000");
        vars.set("tx_cost_micro_usd", "0");
        vars.set("tx_prompt_cost_usd", "0.000000");
        vars.set("tx_uncached_prompt_cost_usd", "0.000000");
        vars.set("tx_cache_read_cost_usd", "0.000000");
        vars.set("tx_cache_write_cost_usd", "0.000000");
        vars.set("tx_completion_cost_usd", "0.000000");
        vars.set("primary_quota_usage", "0");
        vars.set("secondary_quota_usage", "0");
        vars.set("perUnitPriceMultiplier", "0.000000");
        vars.set("transactionSuccess", "false");
      }
      vars.set("callout_aborted", "true");
      vars.set("auth_error_status", "502");
      Map<String, Object> errOuter = new LinkedHashMap<>();
      Map<String, Object> errInner = new LinkedHashMap<>();
      errInner.put("type", "api_error");
      errInner.put("message", "Invalid or malformed upstream model response.");
      if (OpenAiResponsesSupport.isResponsesFormat(vars)) {
        errInner.put("param", null);
        errInner.put("code", "upstream_invalid_response");
      } else {
        errInner.put("code", 502L);
      }
      errOuter.put("error", errInner);
      vars.set("auth_error_payload", StrictJson.stringify(errOuter));
      return ExecutionResult.ABORT;
    }
  }

  private static final int MAX_ARMOR_SCAN_CHARS = 32768;

  private static void enforceUncompressedResponse(VarCache vars) {
    String[] countKeys = {
      "response.header.Content-Encoding.values.count",
      "response.header.content-encoding.values.count"
    };
    for (String ck : countKeys) {
      long cnt = GlobMatcher.asNonNegativeLong(vars.get(ck), 0L);
      if (cnt > 1L) {
        throw new IllegalStateException(
            "Multiple Content-Encoding response headers cannot be inspected safely.");
      }
    }
    String[] valKeys = {
      "response.header.Content-Encoding.values.string",
      "response.header.content-encoding.values.string",
      "response.header.Content-Encoding",
      "response.header.content-encoding"
    };
    for (String vk : valKeys) {
      String raw = vars.getNonEmpty(vk);
      if (raw == null) {
        continue;
      }
      String trimmed = raw.trim();
      if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() >= 2) {
        trimmed = trimmed.substring(1, trimmed.length() - 1);
      }
      for (String token : trimmed.split(",")) {
        String clean = token.trim().toLowerCase(Locale.ROOT);
        if (!clean.isEmpty() && !"identity".equals(clean)) {
          throw new IllegalStateException(
              "Compressed upstream response ('" + clean + "') cannot be inspected safely.");
        }
      }
    }
  }

  private static String collapseWhitespaceForScan(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    int len = text.length();
    StringBuilder out = null;
    boolean inWs = true;
    int firstNonWs = -1;
    int lastNonWs = -1;
    boolean hasRunOrControlWs = false;
    for (int i = 0; i < len; i++) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)) {
        if (!inWs && (c != ' ' || (i + 1 < len && Character.isWhitespace(text.charAt(i + 1))))) {
          hasRunOrControlWs = true;
        }
        inWs = true;
      } else {
        if (firstNonWs == -1) {
          firstNonWs = i;
        }
        lastNonWs = i;
        inWs = false;
      }
    }
    if (firstNonWs == -1) {
      return "";
    }
    if (!hasRunOrControlWs) {
      return text.substring(firstNonWs, lastNonWs + 1);
    }
    out = new StringBuilder(lastNonWs - firstNonWs + 1);
    boolean prevWs = false;
    for (int i = firstNonWs; i <= lastNonWs; i++) {
      char c = text.charAt(i);
      if (Character.isWhitespace(c)) {
        if (!prevWs) {
          out.append(' ');
          prevWs = true;
        }
      } else {
        out.append(c);
        prevWs = false;
      }
    }
    return out.toString();
  }

  static void appendScanChunkTracked(StringBuilder sb, String text, boolean[] truncated) {
    if (sb == null || text == null || text.isEmpty()) {
      return;
    }
    String normalized = collapseWhitespaceForScan(text);
    if (normalized.isEmpty()) {
      return;
    }
    if (sb.length() >= MAX_ARMOR_SCAN_CHARS) {
      if (truncated != null) {
        truncated[0] = true;
      }
      return;
    }
    if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ' && sb.charAt(sb.length() - 1) != '\n') {
      sb.append(' ');
    }
    int remaining = MAX_ARMOR_SCAN_CHARS - sb.length();
    if (remaining <= 0) {
      if (truncated != null) {
        truncated[0] = true;
      }
      return;
    }
    if (normalized.length() <= remaining) {
      sb.append(normalized);
    } else {
      sb.append(normalized, 0, remaining);
      if (truncated != null) {
        truncated[0] = true;
      }
    }
  }

  private static void appendContiguousBoundedText(
      StringBuilder buf, String text, boolean[] truncated) {
    if (buf == null || text == null || text.isEmpty()) {
      return;
    }
    if (buf.length() + text.length() > MAX_ARMOR_SCAN_CHARS) {
      if (truncated != null) {
        truncated[0] = true;
      }
      int rem = MAX_ARMOR_SCAN_CHARS - buf.length();
      if (rem > 0) {
        buf.append(text, 0, rem);
      }
    } else {
      buf.append(text);
    }
  }

  private static void flushContiguousScanText(
      StringBuilder extractedText, StringBuilder contiguousBuf, boolean[] truncated) {
    if (contiguousBuf == null || contiguousBuf.length() == 0) {
      return;
    }
    appendScanChunkTracked(extractedText, contiguousBuf.toString(), truncated);
    contiguousBuf.setLength(0);
  }

  private static void extractAnthropicBlocksForScan(
      List<Object> contentBlocks, StringBuilder extractedText, boolean[] truncated, int depth) {
    if (contentBlocks == null || contentBlocks.isEmpty()) {
      return;
    }
    if (depth > 8) {
      appendScanChunkTracked(extractedText, StrictJson.stringify(contentBlocks), truncated);
      return;
    }
    StringBuilder contiguousAnthText = new StringBuilder();
    for (Object cbObj : contentBlocks) {
      Map<String, Object> cb = GlobMatcher.asMap(cbObj);
      if (cb == null) {
        if (cbObj != null) {
          flushContiguousScanText(extractedText, contiguousAnthText, truncated);
          appendScanChunkTracked(extractedText, String.valueOf(cbObj), truncated);
        }
        continue;
      }
      String cbType = GlobMatcher.asString(cb.get("type"));
      boolean knownAnthropicBlock =
          "text".equals(cbType)
              || "thinking".equals(cbType)
              || "redacted_thinking".equals(cbType)
              || "document".equals(cbType)
              || "tool_use".equals(cbType)
              || "server_tool_use".equals(cbType)
              || "mcp_tool_use".equals(cbType)
              || (cbType != null && cbType.endsWith("tool_result"));
      if (!knownAnthropicBlock) {
        flushContiguousScanText(extractedText, contiguousAnthText, truncated);
        appendScanChunkTracked(extractedText, StrictJson.stringify(cb), truncated);
        continue;
      }
      boolean isPlainTextBlock =
          "text".equals(cbType)
              && cb.get("thinking") == null
              && cb.get("data") == null
              && cb.get("signature") == null
              && cb.get("thought_signature") == null
              && cb.get("thoughtSignature") == null
              && cb.get("source") == null
              && cb.get("title") == null
              && cb.get("context") == null
              && cb.get("citations") == null
              && cb.get("citation") == null
              && cb.get("content") == null;
      if (isPlainTextBlock) {
        if (cb.get("text") != null) {
          appendContiguousBoundedText(contiguousAnthText, String.valueOf(cb.get("text")), truncated);
        }
        continue;
      }
      flushContiguousScanText(extractedText, contiguousAnthText, truncated);
      if (cb.get("thinking") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("thinking")), truncated);
      }
      if (cb.get("text") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("text")), truncated);
      }
      if (cb.get("title") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("title")), truncated);
      }
      if (cb.get("context") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("context")), truncated);
      }
      if (cb.get("data") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("data")), truncated);
      }
      if (cb.get("signature") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("signature")), truncated);
      }
      if (cb.get("thought_signature") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("thought_signature")), truncated);
      }
      if (cb.get("thoughtSignature") != null) {
        appendScanChunkTracked(extractedText, String.valueOf(cb.get("thoughtSignature")), truncated);
      }
      if (cb.get("source") != null) {
        Map<String, Object> srcMap = GlobMatcher.asMap(cb.get("source"));
        String decodedSrc =
            (srcMap != null && srcMap.get("data") instanceof String)
                ? RequestRouterAndTranscoderCallout.decodeBase64TextForScan(
                    (String) srcMap.get("data"),
                    firstNonEmpty(
                        GlobMatcher.asString(srcMap.get("media_type")),
                        GlobMatcher.asString(srcMap.get("mime_type"))),
                    truncated,
                    false)
                : null;
        appendScanChunkTracked(
            extractedText,
            decodedSrc != null ? decodedSrc : StrictJson.stringify(cb.get("source")),
            truncated);
        if (srcMap != null && decodedSrc != null) {
          for (Map.Entry<String, Object> se : srcMap.entrySet()) {
            String sk = se.getKey();
            if (se.getValue() != null
                && !"type".equals(sk)
                && !"data".equals(sk)
                && !"media_type".equals(sk)
                && !"mime_type".equals(sk)) {
              appendScanChunkTracked(
                  extractedText,
                  se.getValue() instanceof String
                      ? (String) se.getValue()
                      : StrictJson.stringify(se.getValue()),
                  truncated);
            }
          }
        }
      }
      if (cb.get("citations") != null) {
        appendScanChunkTracked(
            extractedText, StrictJson.stringify(cb.get("citations")), truncated);
      }
      if (cb.get("citation") != null) {
        appendScanChunkTracked(
            extractedText, StrictJson.stringify(cb.get("citation")), truncated);
      }
      if ("tool_use".equals(cbType)
          || "server_tool_use".equals(cbType)
          || "mcp_tool_use".equals(cbType)) {
        String tName = cb.get("name") != null ? String.valueOf(cb.get("name")) : "tool";
        Object tIn = cb.get("input") != null ? cb.get("input") : new LinkedHashMap<>();
        appendScanChunkTracked(extractedText, tName + ": " + StrictJson.stringify(tIn), truncated);
      }
      if (cb.get("content") != null) {
        Object trc = cb.get("content");
        if (trc instanceof String) {
          appendScanChunkTracked(extractedText, (String) trc, truncated);
        } else if (trc instanceof List) {
          extractAnthropicBlocksForScan(GlobMatcher.asList(trc), extractedText, truncated, depth + 1);
        } else if (trc instanceof Map) {
          extractAnthropicBlocksForScan(
              java.util.Collections.singletonList(trc), extractedText, truncated, depth + 1);
        } else {
          appendScanChunkTracked(extractedText, StrictJson.stringify(trc), truncated);
        }
      }
    }
    flushContiguousScanText(extractedText, contiguousAnthText, truncated);
  }

  private static final Pattern SAFE_METADATA_ID_PATTERN =
      Pattern.compile("^[A-Za-z0-9._:/@-]{1,128}$");

  private static final Pattern SAFE_THOUGHT_SIG_PATTERN =
      Pattern.compile("^[A-Za-z0-9+/=._:-]{1,4096}$");

  private static final Pattern SAFE_EMBEDDING_META_KEY_PATTERN =
      Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

  private static final Pattern SAFE_EMBEDDING_MODEL_ID_PATTERN =
      Pattern.compile("^[A-Za-z0-9._/:@-]{1,128}$");

  static String sanitizeUpstreamId(
      Object rawVal, String replaceFrom, String replaceTo, String fallbackPrefix, int randomLen) {
    if (rawVal instanceof String) {
      String s = ((String) rawVal).trim();
      if (replaceFrom != null && replaceTo != null) {
        s = s.replace(replaceFrom, replaceTo);
      }
      if (SAFE_METADATA_ID_PATTERN.matcher(s).matches()) {
        return s;
      }
    }
    return fallbackPrefix + randomId(randomLen);
  }

  static String sanitizeUpstreamPrefixedId(
      Object rawVal, String prefix, int randomLen) {
    if (rawVal instanceof String) {
      String s = ((String) rawVal).trim();
      if (SAFE_METADATA_ID_PATTERN.matcher(s).matches()) {
        String candidate = s.startsWith(prefix) ? s : (prefix + s);
        if (candidate.length() <= 140) {
          return candidate;
        }
      }
    }
    return prefix + randomId(randomLen);
  }

  static String sanitizeUpstreamModelName(Object rawVal, String fallbackModel) {
    if (rawVal instanceof String) {
      String s = ((String) rawVal).trim();
      if (SAFE_METADATA_ID_PATTERN.matcher(s).matches()) {
        return s;
      }
    }
    return fallbackModel;
  }

  static String sanitizeStopReason(Object rawVal, String fallback) {
    if (rawVal instanceof String) {
      String s = ((String) rawVal).trim();
      if (SAFE_EMBEDDING_META_KEY_PATTERN.matcher(s).matches()) {
        return s;
      }
    }
    return fallback;
  }

  private static final int MAX_EMITTED_THOUGHT_SIG_COUNT = 8;
  private static final int MAX_EMITTED_THOUGHT_SIG_TOTAL_CHARS = 8192;

  static String sanitizeThoughtSignatureForEmission(
      String rawSig, StringBuilder scanBuf, boolean[] scanTruncated) {
    return sanitizeThoughtSignatureForEmission(rawSig, scanBuf, scanTruncated, null);
  }

  static String sanitizeThoughtSignatureForEmission(
      String rawSig, StringBuilder scanBuf, boolean[] scanTruncated, int[] sigBudget) {
    if (rawSig == null || rawSig.isEmpty()) {
      return null;
    }
    if (scanBuf != null) {
      appendScanChunkTracked(scanBuf, rawSig, scanTruncated);
    }
    if (!SAFE_THOUGHT_SIG_PATTERN.matcher(rawSig).matches()) {
      return null;
    }
    if (sigBudget != null) {
      if (sigBudget[0] >= MAX_EMITTED_THOUGHT_SIG_COUNT
          || sigBudget[1] + rawSig.length() > MAX_EMITTED_THOUGHT_SIG_TOTAL_CHARS) {
        return null;
      }
      sigBudget[0]++;
      sigBudget[1] += rawSig.length();
    }
    return rawSig;
  }

  private static String canonicalizeOpenAiArgsForScan(Object rawArgs) {
    if (rawArgs == null) {
      return "{}";
    }
    if (rawArgs instanceof String) {
      String s = (String) rawArgs;
      try {
        return StrictJson.stringify(StrictJson.parse(s, true));
      } catch (Exception ignored) {
        return StrictJson.extractAllDecodedTextForScan(s, MAX_ARMOR_SCAN_CHARS);
      }
    }
    return StrictJson.stringify(rawArgs);
  }

  static void extractStructuredScanTextFromMap(
      Map<String, Object> parsedResp, StringBuilder extractedText, boolean[] truncated) {
    extractStructuredScanTextFromMap(parsedResp, extractedText, null, truncated);
  }

  static void extractStructuredScanTextFromMap(
      Map<String, Object> parsedResp,
      StringBuilder extractedText,
      StringBuilder contiguousGeminiText,
      boolean[] truncated) {
    if (parsedResp == null || extractedText == null) {
      return;
    }
    if (parsedResp.get("error") != null) {
      Object errObj = parsedResp.get("error");
      appendScanChunkTracked(
          extractedText,
          errObj instanceof String ? (String) errObj : StrictJson.stringify(errObj),
          truncated);
    }
    if (parsedResp.get("promptFeedback") != null) {
      appendScanChunkTracked(
          extractedText, StrictJson.stringify(parsedResp.get("promptFeedback")), truncated);
    }
    if (parsedResp.get("prompt_feedback") != null) {
      appendScanChunkTracked(
          extractedText, StrictJson.stringify(parsedResp.get("prompt_feedback")), truncated);
    }
    List<Object> choices = GlobMatcher.asList(parsedResp.get("choices"));
    List<Object> contentBlocks = GlobMatcher.asList(parsedResp.get("content"));
    List<Object> candidates = GlobMatcher.asList(parsedResp.get("candidates"));
    if (choices != null && !choices.isEmpty()) {
      for (Object chObj : choices) {
        Map<String, Object> ch = GlobMatcher.asMap(chObj);
        if (ch == null) {
          if (chObj != null) {
            appendScanChunkTracked(extractedText, String.valueOf(chObj), truncated);
          }
          continue;
        }
        if (ch.get("text") != null) {
          appendScanChunkTracked(extractedText, String.valueOf(ch.get("text")), truncated);
        }
        if (ch.get("logprobs") != null) {
          appendScanChunkTracked(
              extractedText, StrictJson.stringify(ch.get("logprobs")), truncated);
        }
        Map<String, Object> msg = GlobMatcher.asMap(ch.get("message"));
        if (msg == null) {
          continue;
        }
        if (msg.get("annotations") != null) {
          appendScanChunkTracked(
              extractedText, StrictJson.stringify(msg.get("annotations")), truncated);
        }
        if (msg.get("reasoning_details") != null) {
          appendScanChunkTracked(
              extractedText, StrictJson.stringify(msg.get("reasoning_details")), truncated);
        }
        if (msg.get("reasoning_content") != null) {
          appendScanChunkTracked(extractedText, String.valueOf(msg.get("reasoning_content")), truncated);
        }
        if (msg.get("reasoning") != null) {
          appendScanChunkTracked(extractedText, String.valueOf(msg.get("reasoning")), truncated);
        }
        if (msg.get("refusal") != null) {
          appendScanChunkTracked(extractedText, String.valueOf(msg.get("refusal")), truncated);
        }
        if (msg.get("thought_signature") != null) {
          appendScanChunkTracked(extractedText, String.valueOf(msg.get("thought_signature")), truncated);
        }
        if (msg.get("thoughtSignature") != null) {
          appendScanChunkTracked(extractedText, String.valueOf(msg.get("thoughtSignature")), truncated);
        }
        Map<String, Object> audio = GlobMatcher.asMap(msg.get("audio"));
        if (audio != null) {
          if (audio.get("transcript") != null) {
            appendScanChunkTracked(extractedText, String.valueOf(audio.get("transcript")), truncated);
          }
          if (audio.get("data") != null) {
            appendScanChunkTracked(extractedText, String.valueOf(audio.get("data")), truncated);
          }
        }
        Object msgContent = msg.get("content");
        if (msgContent instanceof String) {
          appendScanChunkTracked(extractedText, (String) msgContent, truncated);
        } else if (msgContent instanceof List) {
          StringBuilder contiguousOaiText = new StringBuilder();
          for (Object mcObj : (List<?>) msgContent) {
            if (mcObj instanceof String) {
              appendContiguousBoundedText(contiguousOaiText, (String) mcObj, truncated);
              continue;
            }
            Map<String, Object> mc = GlobMatcher.asMap(mcObj);
            if (mc != null) {
              String mcType = GlobMatcher.asString(mc.get("type"));
              if (mcType != null && !"text".equals(mcType) && !"refusal".equals(mcType)) {
                flushContiguousScanText(extractedText, contiguousOaiText, truncated);
                appendScanChunkTracked(extractedText, StrictJson.stringify(mc), truncated);
              } else {
                if (mc.get("text") != null) {
                  appendContiguousBoundedText(
                      contiguousOaiText, String.valueOf(mc.get("text")), truncated);
                }
                if (mc.get("refusal") != null) {
                  flushContiguousScanText(extractedText, contiguousOaiText, truncated);
                  appendScanChunkTracked(extractedText, String.valueOf(mc.get("refusal")), truncated);
                }
                for (Map.Entry<String, Object> e : mc.entrySet()) {
                  String k = e.getKey();
                  if (!"type".equals(k) && !"text".equals(k) && !"refusal".equals(k) && e.getValue() != null) {
                    flushContiguousScanText(extractedText, contiguousOaiText, truncated);
                    appendScanChunkTracked(
                        extractedText,
                        e.getValue() instanceof String
                            ? (String) e.getValue()
                            : StrictJson.stringify(e.getValue()),
                        truncated);
                  }
                }
              }
            } else if (mcObj != null) {
              flushContiguousScanText(extractedText, contiguousOaiText, truncated);
              appendScanChunkTracked(extractedText, StrictJson.stringify(mcObj), truncated);
            }
          }
          flushContiguousScanText(extractedText, contiguousOaiText, truncated);
        }
        Map<String, Object> legacyFn = GlobMatcher.asMap(msg.get("function_call"));
        if (legacyFn != null) {
          String lfName = legacyFn.get("name") != null ? String.valueOf(legacyFn.get("name")) : "function";
          appendScanChunkTracked(
              extractedText,
              lfName + ": " + canonicalizeOpenAiArgsForScan(legacyFn.get("arguments")),
              truncated);
        }
        List<Object> oaiTcs = GlobMatcher.asList(msg.get("tool_calls"));
        if (oaiTcs != null) {
          for (Object tcObj : oaiTcs) {
            Map<String, Object> tc = GlobMatcher.asMap(tcObj);
            if (tc == null) {
              if (tcObj != null) {
                appendScanChunkTracked(extractedText, StrictJson.stringify(tcObj), truncated);
              }
              continue;
            }
            Map<String, Object> fn = GlobMatcher.asMap(tc.get("function"));
            if (fn != null) {
              String tName = fn.get("name") != null ? String.valueOf(fn.get("name")) : "tool";
              appendScanChunkTracked(
                  extractedText,
                  tName + ": " + canonicalizeOpenAiArgsForScan(fn.get("arguments")),
                  truncated);
            } else {
              appendScanChunkTracked(extractedText, StrictJson.stringify(tc), truncated);
            }
            if (tc.get("custom") != null) {
              appendScanChunkTracked(extractedText, StrictJson.stringify(tc.get("custom")), truncated);
            }
            if (tc.get("thought_signature") != null) {
              appendScanChunkTracked(extractedText, String.valueOf(tc.get("thought_signature")), truncated);
            }
            if (tc.get("thoughtSignature") != null) {
              appendScanChunkTracked(extractedText, String.valueOf(tc.get("thoughtSignature")), truncated);
            }
          }
        }
      }
    }
    if (contentBlocks != null && !contentBlocks.isEmpty()) {
      extractAnthropicBlocksForScan(contentBlocks, extractedText, truncated, 0);
    }
    if (candidates != null && !candidates.isEmpty()) {
      for (Object candObj : candidates) {
        Map<String, Object> cand = GlobMatcher.asMap(candObj);
        if (cand == null) {
          if (candObj != null) {
            appendScanChunkTracked(extractedText, StrictJson.stringify(candObj), truncated);
          }
          continue;
        }
        for (String metaKey :
            new String[] {
              "groundingMetadata",
              "grounding_metadata",
              "citationMetadata",
              "citation_metadata",
              "urlContextMetadata",
              "url_context_metadata",
              "logprobsResult",
              "logprobs_result",
              "finishMessage",
              "finish_message"
            }) {
          Object mv = cand.get(metaKey);
          if (mv != null) {
            appendScanChunkTracked(
                extractedText,
                mv instanceof String ? (String) mv : StrictJson.stringify(mv),
                truncated);
          }
        }
        Map<String, Object> candContent = GlobMatcher.asMap(cand.get("content"));
        List<Object> parts = candContent != null ? GlobMatcher.asList(candContent.get("parts")) : null;
        if (parts == null) {
          continue;
        }
        StringBuilder localContiguousText = contiguousGeminiText == null ? new StringBuilder() : null;
        for (Object gpObj : parts) {
          Map<String, Object> gp = GlobMatcher.asMap(gpObj);
          if (gp == null) {
            if (gpObj != null) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              appendScanChunkTracked(extractedText, StrictJson.stringify(gpObj), truncated);
            }
            continue;
          }
          if (gp.get("text") != null) {
            String pTxt = String.valueOf(gp.get("text"));
            StringBuilder targetTextBuf =
                contiguousGeminiText != null ? contiguousGeminiText : localContiguousText;
            appendContiguousBoundedText(targetTextBuf, pTxt, truncated);
          }
          for (String fcKey : new String[] {"functionCall", "function_call"}) {
            if (gp.get(fcKey) instanceof Map) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              Map<String, Object> fc = GlobMatcher.asMap(gp.get(fcKey));
              String fcName = fc.get("name") != null ? String.valueOf(fc.get("name")) : "tool";
              Object fcArgs = fc.get("args") != null ? fc.get("args") : new LinkedHashMap<>();
              appendScanChunkTracked(extractedText, fcName + ": " + StrictJson.stringify(fcArgs), truncated);
              if (fc.get("partialArgs") != null) {
                appendScanChunkTracked(extractedText, StrictJson.stringify(fc.get("partialArgs")), truncated);
              }
              if (fc.get("partial_args") != null) {
                appendScanChunkTracked(extractedText, StrictJson.stringify(fc.get("partial_args")), truncated);
              }
            }
          }
          for (String frKey : new String[] {"functionResponse", "function_response"}) {
            if (gp.get(frKey) != null) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              appendScanChunkTracked(extractedText, StrictJson.stringify(gp.get(frKey)), truncated);
            }
          }
          for (String ecKey : new String[] {"executableCode", "executable_code"}) {
            if (gp.get(ecKey) instanceof Map) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              Map<String, Object> ec = GlobMatcher.asMap(gp.get(ecKey));
              if (ec.get("code") != null) {
                appendScanChunkTracked(extractedText, String.valueOf(ec.get("code")), truncated);
              }
            }
          }
          for (String cerKey : new String[] {"codeExecutionResult", "code_execution_result"}) {
            if (gp.get(cerKey) instanceof Map) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              Map<String, Object> cer = GlobMatcher.asMap(gp.get(cerKey));
              if (cer.get("output") != null) {
                appendScanChunkTracked(extractedText, String.valueOf(cer.get("output")), truncated);
              }
            }
          }
          for (String fdKey : new String[] {"fileData", "file_data"}) {
            if (gp.get(fdKey) != null) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              appendScanChunkTracked(extractedText, StrictJson.stringify(gp.get(fdKey)), truncated);
            }
          }
          for (String idKey : new String[] {"inlineData", "inline_data"}) {
            if (gp.get(idKey) instanceof Map) {
              if (localContiguousText != null) {
                flushContiguousScanText(extractedText, localContiguousText, truncated);
              }
              Map<String, Object> idMap = GlobMatcher.asMap(gp.get(idKey));
              String idMime =
                  firstNonEmpty(
                      GlobMatcher.asString(idMap.get("mimeType")),
                      GlobMatcher.asString(idMap.get("mime_type")));
              String decodedInline =
                  idMap.get("data") instanceof String
                      ? RequestRouterAndTranscoderCallout.decodeBase64TextForScan(
                          (String) idMap.get("data"), idMime, truncated, false)
                      : null;
              if (decodedInline != null && !decodedInline.isEmpty()) {
                appendScanChunkTracked(extractedText, decodedInline, truncated);
              } else if (idMime != null && !idMime.isEmpty()) {
                appendScanChunkTracked(extractedText, idMime, truncated);
              }
              for (Map.Entry<String, Object> ie : idMap.entrySet()) {
                String ik = ie.getKey();
                if (ie.getValue() != null
                    && !"data".equals(ik)
                    && !"mimeType".equals(ik)
                    && !"mime_type".equals(ik)) {
                  appendScanChunkTracked(
                      extractedText,
                      ie.getValue() instanceof String
                          ? (String) ie.getValue()
                          : StrictJson.stringify(ie.getValue()),
                      truncated);
                }
              }
            }
          }
          if (gp.get("thoughtSignature") != null) {
            if (localContiguousText != null) {
              flushContiguousScanText(extractedText, localContiguousText, truncated);
            }
            appendScanChunkTracked(extractedText, String.valueOf(gp.get("thoughtSignature")), truncated);
          }
          if (gp.get("thought_signature") != null) {
            if (localContiguousText != null) {
              flushContiguousScanText(extractedText, localContiguousText, truncated);
            }
            appendScanChunkTracked(extractedText, String.valueOf(gp.get("thought_signature")), truncated);
          }
        }
        if (localContiguousText != null) {
          flushContiguousScanText(extractedText, localContiguousText, truncated);
        }
      }
    }
  }

  static String capRawResponseForScan(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = collapseWhitespaceForScan(raw);
    if (trimmed.length() <= MAX_ARMOR_SCAN_CHARS) {
      return trimmed;
    }
    throw new IllegalStateException(
        "Model response exceeds Model Armor maximum scan limit ("
            + MAX_ARMOR_SCAN_CHARS
            + " chars).");
  }

  static boolean isNumericVectorList(Object obj) {
    if (!(obj instanceof List)) {
      return false;
    }
    List<?> list = (List<?>) obj;
    if (list.isEmpty()) {
      return false;
    }
    for (Object item : list) {
      if (!(item instanceof Number)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isSafeBoundedEmbeddingIdOrNull(Object obj) {
    if (obj == null) {
      return true;
    }
    if (!(obj instanceof String)) {
      return false;
    }
    return SAFE_EMBEDDING_MODEL_ID_PATTERN.matcher((String) obj).matches();
  }

  private static boolean isExpectedLiteralOrNull(Object obj, String expected) {
    return obj == null || (obj instanceof String && expected.equals(obj));
  }

  private static boolean isNonNegativeIntOrNull(Object obj) {
    if (obj == null) {
      return true;
    }
    if (!(obj instanceof Number)) {
      return false;
    }
    double d = ((Number) obj).doubleValue();
    return !Double.isNaN(d) && !Double.isInfinite(d) && d >= 0.0d && d == Math.floor(d);
  }

  private static boolean isBooleanOrNull(Object obj) {
    return obj == null || obj instanceof Boolean;
  }

  private static boolean isFlatNumericOrBooleanMapOrNull(Object obj) {
    if (obj == null) {
      return true;
    }
    if (!(obj instanceof Map)) {
      return false;
    }
    Map<?, ?> m = (Map<?, ?>) obj;
    if (m.size() > 16) {
      return false;
    }
    for (Map.Entry<?, ?> entry : m.entrySet()) {
      if (!(entry.getKey() instanceof String)) {
        return false;
      }
      String k = (String) entry.getKey();
      if (!SAFE_EMBEDDING_META_KEY_PATTERN.matcher(k).matches()) {
        return false;
      }
      Object v = entry.getValue();
      if (v != null && !(v instanceof Number) && !(v instanceof Boolean)) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasOnlyAllowedKeys(Map<String, Object> m, String... allowed) {
    for (String k : m.keySet()) {
      boolean ok = false;
      for (String a : allowed) {
        if (a.equals(k)) {
          ok = true;
          break;
        }
      }
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static boolean isNumericEmbeddingObject(Map<String, Object> obj) {
    if (obj == null || !isNumericVectorList(obj.get("values"))) {
      return false;
    }
    return hasOnlyAllowedKeys(obj, "values", "statistics", "truncated")
        && isFlatNumericOrBooleanMapOrNull(obj.get("statistics"))
        && isBooleanOrNull(obj.get("truncated"));
  }

  static boolean isGenuineEmbeddingResponseMap(Map<String, Object> parsedResp) {
    if (parsedResp == null) {
      return false;
    }
    if (parsedResp.get("choices") != null
        || parsedResp.get("content") != null
        || parsedResp.get("candidates") != null
        || parsedResp.get("text") != null
        || parsedResp.get("message") != null
        || parsedResp.get("messages") != null
        || parsedResp.get("output") != null) {
      return false;
    }
    if (parsedResp.get("data") instanceof List) {
      List<?> dataList = (List<?>) parsedResp.get("data");
      if (dataList.isEmpty()) {
        return false;
      }
      for (Object itemObj : dataList) {
        Map<String, Object> item = GlobMatcher.asMap(itemObj);
        if (item == null
            || !isNumericVectorList(item.get("embedding"))
            || !hasOnlyAllowedKeys(item, "object", "embedding", "index")
            || !isExpectedLiteralOrNull(item.get("object"), "embedding")
            || !isNonNegativeIntOrNull(item.get("index"))) {
          return false;
        }
      }
      return hasOnlyAllowedKeys(parsedResp, "object", "data", "model", "usage")
          && isExpectedLiteralOrNull(parsedResp.get("object"), "list")
          && isSafeBoundedEmbeddingIdOrNull(parsedResp.get("model"))
          && isFlatNumericOrBooleanMapOrNull(parsedResp.get("usage"));
    }
    if (parsedResp.get("predictions") instanceof List) {
      List<?> preds = (List<?>) parsedResp.get("predictions");
      if (preds.isEmpty()) {
        return false;
      }
      for (Object predObj : preds) {
        Map<String, Object> pred = GlobMatcher.asMap(predObj);
        if (pred == null) {
          return false;
        }
        if (pred.get("embeddings") instanceof Map) {
          if (!hasOnlyAllowedKeys(pred, "embeddings", "statistics")
              || !isFlatNumericOrBooleanMapOrNull(pred.get("statistics"))
              || !isNumericEmbeddingObject(GlobMatcher.asMap(pred.get("embeddings")))) {
            return false;
          }
        } else if (!isNumericEmbeddingObject(pred)) {
          return false;
        }
      }
      return hasOnlyAllowedKeys(
              parsedResp,
              "predictions",
              "metadata",
              "deployedModelId",
              "model",
              "modelDisplayName",
              "modelVersionId")
          && isFlatNumericOrBooleanMapOrNull(parsedResp.get("metadata"))
          && isSafeBoundedEmbeddingIdOrNull(parsedResp.get("deployedModelId"))
          && isSafeBoundedEmbeddingIdOrNull(parsedResp.get("model"))
          && isSafeBoundedEmbeddingIdOrNull(parsedResp.get("modelDisplayName"))
          && isSafeBoundedEmbeddingIdOrNull(parsedResp.get("modelVersionId"));
    }
    if (parsedResp.get("embedding") instanceof Map) {
      return isNumericEmbeddingObject(GlobMatcher.asMap(parsedResp.get("embedding")))
          && hasOnlyAllowedKeys(parsedResp, "embedding", "metadata")
          && isFlatNumericOrBooleanMapOrNull(parsedResp.get("metadata"));
    }
    if (parsedResp.get("embeddings") instanceof List) {
      List<?> embs = (List<?>) parsedResp.get("embeddings");
      if (embs.isEmpty()) {
        return false;
      }
      for (Object embObj : embs) {
        if (!isNumericEmbeddingObject(GlobMatcher.asMap(embObj))) {
          return false;
        }
      }
      return hasOnlyAllowedKeys(parsedResp, "embeddings", "metadata")
          && isFlatNumericOrBooleanMapOrNull(parsedResp.get("metadata"));
    }
    return false;
  }

  private void executeGeminiToAnthropicResp(VarCache vars) {
    enforceUncompressedResponse(vars);
    String respContent = vars.getNonEmpty("response.content");
    if (respContent == null) {
      return;
    }

    Map<String, Object> resp = StrictJson.parseObject(respContent, false);
    String model = vars.getOrDefault("model", "gemini-2.0-flash-001");
    String reqFmt = vars.getOrDefault("request_format", "claude");
    boolean includeThinkingBlocks =
        "claude".equalsIgnoreCase(reqFmt)
            && "true".equals(vars.getString("anthropic_thinking_requested"));
    boolean scanResp = !"false".equals(vars.getString("model_armor_response_enabled"));

    List<Object> contentBlocks = new ArrayList<>();
    StringBuilder visibleText = scanResp ? new StringBuilder() : null;
    boolean[] scanTruncated = new boolean[] {false};
    String stopReason = "end_turn";
    long inputTokens = 0L;
    long cacheReadTokens = 0L;
    long cacheWriteTokens = 0L;
    long outputTokens = 0L;
    long thinkingTokens = 0L;
    long upstreamGeminiTotalTokens = 0L;
    String msgId = "msg_" + randomId(12);

    List<Object> choices = GlobMatcher.asList(resp.get("choices"));
    List<Object> candidates = GlobMatcher.asList(resp.get("candidates"));

    if (choices != null) {
      if (resp.get("id") != null) {
        msgId = sanitizeUpstreamId(resp.get("id"), "chatcmpl-", "msg_", "msg_", 12);
      }
      if (resp.get("model") != null) {
        model = sanitizeUpstreamModelName(resp.get("model"), model);
      }
      Map<String, Object> choice = !choices.isEmpty() ? GlobMatcher.asMap(choices.get(0)) : null;
      if (choice != null) {
        Map<String, Object> msg = GlobMatcher.asMap(choice.get("message"));
        if (msg != null) {
          Object msgContent = msg.get("content");
          if (msgContent instanceof String && !((String) msgContent).isEmpty()) {
            Map<String, Object> tb = new LinkedHashMap<>();
            tb.put("type", "text");
            tb.put("text", msgContent);
            contentBlocks.add(tb);
            appendScanChunkTracked(visibleText, (String) msgContent, scanTruncated);
          } else if (msgContent instanceof List) {
            for (Object cObj : (List<?>) msgContent) {
              Map<String, Object> cPart = GlobMatcher.asMap(cObj);
              if (cPart != null && "text".equals(cPart.get("type")) && cPart.get("text") != null) {
                Map<String, Object> tb = new LinkedHashMap<>();
                tb.put("type", "text");
                tb.put("text", cPart.get("text"));
                contentBlocks.add(tb);
                appendScanChunkTracked(visibleText, String.valueOf(cPart.get("text")), scanTruncated);
              }
            }
          }
          List<Object> toolCalls = GlobMatcher.asList(msg.get("tool_calls"));
          if (toolCalls != null) {
            for (Object tcObj : toolCalls) {
              Map<String, Object> tc = GlobMatcher.asMap(tcObj);
              if (tc == null) {
                continue;
              }
              Map<String, Object> fn = GlobMatcher.asMap(tc.get("function"));
              Object parsedInput = new LinkedHashMap<>();
              String rawArgsStr = null;
              if (fn != null) {
                Object rawArgs = fn.get("arguments");
                if (rawArgs instanceof String) {
                  rawArgsStr = (String) rawArgs;
                  try {
                    parsedInput = StrictJson.parse(rawArgsStr, false);
                  } catch (Exception e) {
                    Map<String, Object> rawMap = new LinkedHashMap<>();
                    rawMap.put("raw", rawArgs);
                    parsedInput = rawMap;
                  }
                } else if (rawArgs != null) {
                  parsedInput = rawArgs;
                }
              }
              String tName = (fn != null && fn.get("name") != null) ? String.valueOf(fn.get("name")) : "tool";
              Map<String, Object> tub = new LinkedHashMap<>();
              tub.put("type", "tool_use");
              tub.put("id", sanitizeUpstreamId(tc.get("id"), null, null, "toolu_", 10));
              tub.put("name", tName);
              tub.put("input", parsedInput);
              String rawOaiSig =
                  firstNonEmpty(
                      GlobMatcher.asString(tc.get("thought_signature")),
                      GlobMatcher.asString(tc.get("thoughtSignature")));
              if (scanResp && rawOaiSig != null && !rawOaiSig.isEmpty()) {
                appendScanChunkTracked(visibleText, rawOaiSig, scanTruncated);
              }
              contentBlocks.add(tub);
              if (scanResp) {
                String serializedArgs = StrictJson.stringify(parsedInput);
                appendScanChunkTracked(visibleText, tName + ": " + serializedArgs, scanTruncated);
              }
            }
            stopReason = "tool_use";
          }
        }
        String finishReason = GlobMatcher.asString(choice.get("finish_reason"));
        if ("tool_calls".equals(finishReason)) {
          stopReason = "tool_use";
        } else if ("length".equals(finishReason)) {
          stopReason = "max_tokens";
        } else if ("content_filter".equals(finishReason)) {
          stopReason = "refusal";
        } else if ("stop".equals(finishReason) && !"tool_use".equals(stopReason)) {
          stopReason = "end_turn";
        }
      }
      Map<String, Object> usage = GlobMatcher.asMap(resp.get("usage"));
      if (usage != null) {
        long totalPrompt = usage.get("prompt_tokens") != null
            ? GlobMatcher.asNonNegativeLong(usage.get("prompt_tokens"), 0L)
            : GlobMatcher.asNonNegativeLong(usage.get("input_tokens"), 0L);
        Map<String, Object> pDetails = GlobMatcher.asMap(usage.get("prompt_tokens_details"));
        cacheReadTokens = (pDetails != null && pDetails.get("cached_tokens") != null)
            ? GlobMatcher.asNonNegativeLong(pDetails.get("cached_tokens"), 0L)
            : GlobMatcher.asNonNegativeLong(usage.get("cache_read_input_tokens"), 0L);
        cacheWriteTokens = GlobMatcher.asNonNegativeLong(usage.get("cache_creation_input_tokens"), 0L);
        long cachedSum = GlobMatcher.saturatingAdd(cacheReadTokens, cacheWriteTokens);
        inputTokens = Math.max(0L, totalPrompt - cachedSum);
        long rawOut = usage.get("completion_tokens") != null
            ? GlobMatcher.asNonNegativeLong(usage.get("completion_tokens"), 0L)
            : GlobMatcher.asNonNegativeLong(usage.get("output_tokens"), 0L);
        Map<String, Object> cDetails = GlobMatcher.asMap(usage.get("completion_tokens_details"));
        thinkingTokens = cDetails != null ? GlobMatcher.asNonNegativeLong(cDetails.get("reasoning_tokens"), 0L) : 0L;
        long upstreamTotal = GlobMatcher.asNonNegativeLong(usage.get("total_tokens"), 0L);
        outputTokens =
            normalizeOpenAiCompletionTokens(totalPrompt, rawOut, thinkingTokens, upstreamTotal);
      }
    } else if (candidates != null) {
      Map<String, Object> cand = !candidates.isEmpty() ? GlobMatcher.asMap(candidates.get(0)) : null;
      if (cand != null) {
        Map<String, Object> content = GlobMatcher.asMap(cand.get("content"));
        List<Object> parts = content != null ? GlobMatcher.asList(content.get("parts")) : null;
        if (parts != null) {
          int[] sigBudget = new int[] {0, 0};
          for (Object pObj : parts) {
            Map<String, Object> part = GlobMatcher.asMap(pObj);
            if (part == null) {
              continue;
            }
            boolean isThought =
                Boolean.TRUE.equals(part.get("thought"))
                    || "true".equals(String.valueOf(part.get("thought")));
            if (isThought) {
              if (includeThinkingBlocks) {
                String sig =
                    sanitizeThoughtSignatureForEmission(
                        GlobMatcher.asString(part.get("thoughtSignature")),
                        visibleText,
                        scanTruncated,
                        sigBudget);
                if (part.get("text") != null || (sig != null && !sig.isEmpty())) {
                  String thinkStr = part.get("text") != null ? String.valueOf(part.get("text")) : "";
                  Map<String, Object> thinkBlock = new LinkedHashMap<>();
                  thinkBlock.put("type", "thinking");
                  thinkBlock.put("thinking", thinkStr);
                  if (sig != null && !sig.isEmpty()) {
                    thinkBlock.put("signature", sig.startsWith("gem_ts:") ? sig : ("gem_ts:" + sig));
                  } else {
                    thinkBlock.put("signature", "gem_ts:none");
                  }
                  contentBlocks.add(thinkBlock);
                  if (scanResp && !thinkStr.isEmpty()) {
                    appendScanChunkTracked(visibleText, thinkStr, scanTruncated);
                  }
                }
              }
              continue;
            }
            boolean hasFuncCall = part.get("functionCall") instanceof Map;
            if (part.get("text") != null) {
              String txt = String.valueOf(part.get("text"));
              if (!txt.isEmpty() || !hasFuncCall) {
                Map<String, Object> tb = new LinkedHashMap<>();
                tb.put("type", "text");
                tb.put("text", part.get("text"));
                contentBlocks.add(tb);
                if (!txt.isEmpty()) {
                  appendScanChunkTracked(visibleText, txt, scanTruncated);
                }
              }
            }
            if (hasFuncCall) {
              Map<String, Object> fc = GlobMatcher.asMap(part.get("functionCall"));
              String fcName = fc.get("name") != null ? String.valueOf(fc.get("name")) : "tool";
              Object fcArgs = fc.get("args") != null ? fc.get("args") : new LinkedHashMap<>();
              Map<String, Object> tub = new LinkedHashMap<>();
              tub.put("type", "tool_use");
              tub.put("id", sanitizeUpstreamId(fc.get("id"), null, null, "toolu_", 10));
              tub.put("name", fcName);
              tub.put("input", fcArgs);
              String fcSig =
                  sanitizeThoughtSignatureForEmission(
                      GlobMatcher.asString(part.get("thoughtSignature")),
                      visibleText,
                      scanTruncated,
                      sigBudget);
              if (fcSig != null && !fcSig.isEmpty()) {
                tub.put("thought_signature", fcSig);
              }
              contentBlocks.add(tub);
              stopReason = "tool_use";
              if (scanResp) {
                appendScanChunkTracked(visibleText, fcName + ": " + StrictJson.stringify(fcArgs), scanTruncated);
              }
            }
          }
        }
        String finishReason = GlobMatcher.asString(cand.get("finishReason"));
        if ("MAX_TOKENS".equals(finishReason)) {
          stopReason = "max_tokens";
        } else if (isGeminiSafetyFinishReason(finishReason) && !"tool_use".equals(stopReason)) {
          stopReason = "refusal";
        } else if ("STOP".equals(finishReason) && !"tool_use".equals(stopReason)) {
          stopReason = "end_turn";
        }
      }
      Map<String, Object> uMeta = GlobMatcher.asMap(resp.get("usageMetadata"));
      if (uMeta != null) {
        long gemTotalPrompt = GlobMatcher.asNonNegativeLong(uMeta.get("promptTokenCount"), 0L);
        long toolUsePrompt = GlobMatcher.asNonNegativeLong(uMeta.get("toolUsePromptTokenCount"), 0L);
        cacheReadTokens = GlobMatcher.asNonNegativeLong(uMeta.get("cachedContentTokenCount"), 0L);
        inputTokens =
            GlobMatcher.saturatingAdd(Math.max(0L, gemTotalPrompt - cacheReadTokens), toolUsePrompt);
        thinkingTokens = GlobMatcher.asNonNegativeLong(uMeta.get("thoughtsTokenCount"), 0L);
        outputTokens =
            GlobMatcher.saturatingAdd(
                GlobMatcher.asNonNegativeLong(uMeta.get("candidatesTokenCount"), 0L),
                thinkingTokens);
        upstreamGeminiTotalTokens = GlobMatcher.asNonNegativeLong(uMeta.get("totalTokenCount"), 0L);
      }
      if (resp.get("modelVersion") != null) {
        model = sanitizeUpstreamModelName(resp.get("modelVersion"), model);
      }
    }

    long sumPromptForFallback =
        GlobMatcher.saturatingAdd(
            GlobMatcher.saturatingAdd(inputTokens, cacheReadTokens), cacheWriteTokens);
    if (GlobMatcher.saturatingAdd(sumPromptForFallback, outputTokens) == 0L
        && resp.get("error") == null) {
      long promptChars = GlobMatcher.asNonNegativeLong(vars.get("prompt_char_len"), 0L);
      inputTokens = Math.max(1L, GlobMatcher.saturatingAdd(promptChars, 3L) / 4L);
      outputTokens = Math.max(1L, (Math.min(respContent.length(), 131072) + 3L) / 4L);
    }

    if (contentBlocks.isEmpty()) {
      Map<String, Object> emptyText = new LinkedHashMap<>();
      emptyText.put("type", "text");
      emptyText.put("text", "");
      contentBlocks.add(emptyText);
    }

    Map<String, Object> usageMap = new LinkedHashMap<>();
    usageMap.put("input_tokens", inputTokens);
    usageMap.put("cache_read_input_tokens", cacheReadTokens);
    usageMap.put("cache_creation_input_tokens", cacheWriteTokens);
    usageMap.put("output_tokens", outputTokens);

    Map<String, Object> anthropicResp = new LinkedHashMap<>();
    anthropicResp.put("id", msgId);
    anthropicResp.put("type", "message");
    anthropicResp.put("role", "assistant");
    anthropicResp.put("model", model);
    anthropicResp.put("content", contentBlocks);
    anthropicResp.put("stop_reason", stopReason);
    anthropicResp.put("stop_sequence", null);
    anthropicResp.put("usage", usageMap);

    String serializedAnthropicResp = StrictJson.stringify(anthropicResp);
    if (scanResp && scanTruncated[0]) {
      throw new IllegalStateException(
          "Model response exceeds Model Armor maximum scan limit (32768 chars).");
    }
    vars.set("response.content", serializedAnthropicResp);
    if (scanResp && visibleText != null) {
      String trimmedVisible = visibleText.toString().trim();
      if (!trimmedVisible.isEmpty()) {
        vars.set("response_partial", trimmedVisible);
      }
    }
    vars.set("response_partial_extracted", "true");
    long totalPromptAll =
        GlobMatcher.saturatingAdd(
            GlobMatcher.saturatingAdd(inputTokens, cacheReadTokens), cacheWriteTokens);
    long totalExtractedTokens =
        Math.max(GlobMatcher.saturatingAdd(totalPromptAll, outputTokens), upstreamGeminiTotalTokens);
    if ("gemini".equalsIgnoreCase(reqFmt)) {
      vars.set("prompt_tokens", String.valueOf(totalPromptAll));
      vars.set("cached_content_tokens", String.valueOf(cacheReadTokens));
      vars.set("thoughts_tokens", String.valueOf(thinkingTokens));
      vars.set("completion_tokens", String.valueOf(Math.max(0L, outputTokens - thinkingTokens)));
    } else {
      vars.set("prompt_tokens", String.valueOf(inputTokens));
      vars.set("uncached_prompt_tokens", String.valueOf(inputTokens));
      vars.set("cache_read_input_tokens", String.valueOf(cacheReadTokens));
      vars.set("cache_creation_input_tokens", String.valueOf(cacheWriteTokens));
      vars.set("thinking_tokens", String.valueOf(thinkingTokens));
      vars.set("completion_tokens", String.valueOf(outputTokens));
    }
    vars.set("total_tokens", String.valueOf(totalExtractedTokens));
    vars.set("response_tokens_extracted", "true");
  }

  static String unwrapMarkdownJsonFenceIfRequested(VarCache vars, String content) {
    if (content != null
        && !content.isEmpty()
        && "true".equals(vars.getString("openai_json_response_format"))) {
      String trimmed = content.trim();
      if (trimmed.startsWith("```") && trimmed.endsWith("```") && trimmed.length() >= 6) {
        int firstNl = trimmed.indexOf('\n');
        if (firstNl > 0 && firstNl < trimmed.length() - 3) {
          return trimmed.substring(firstNl + 1, trimmed.length() - 3).trim();
        }
      }
    }
    return content;
  }

  private void executeGeminiToOpenAiResp(VarCache vars) {
    enforceUncompressedResponse(vars);
    String respContent = vars.getNonEmpty("response.content");
    if (respContent == null) {
      return;
    }
    Map<String, Object> geminiResp = StrictJson.parseObject(respContent, false);
    transcodeGeminiMapToOpenAiResp(vars, geminiResp, respContent);
  }

  private void handleHttp200ErrorPayloadForTranscoder(VarCache vars, String respContent) {
    if ("true".equals(vars.getString("propertyset.config.sanitize_upstream_errors"))) {
      vars.set("response.content", FallbackAndErrorCallout.sanitizeUpstreamErrorJsonText(respContent));
    }
    if (!"false".equals(vars.getString("model_armor_response_enabled"))) {
      String decoded = StrictJson.extractAllDecodedTextForScan(respContent, MAX_ARMOR_SCAN_CHARS);
      String rawCap = capRawResponseForScan(decoded);
      if (!rawCap.isEmpty()) {
        vars.set("response_partial", rawCap);
      }
      vars.set("response_partial_extracted", "true");
    }
  }

  private void transcodeGeminiMapToOpenAiResp(
      VarCache vars, Map<String, Object> geminiResp, String respContent) {
    if (geminiResp.get("error") != null) {
      handleHttp200ErrorPayloadForTranscoder(vars, respContent);
      return;
    }

    boolean scanResp = !"false".equals(vars.getString("model_armor_response_enabled"));
    StringBuilder scanBuf = scanResp ? new StringBuilder() : null;
    boolean[] scanTruncated = new boolean[] {false};
    List<String> textParts = new ArrayList<>();
    List<Object> toolCalls = new ArrayList<>();
    String finishReason = "stop";

    List<Object> candidates = GlobMatcher.asList(geminiResp.get("candidates"));
    Map<String, Object> cand =
        (candidates != null && !candidates.isEmpty())
            ? GlobMatcher.asMap(candidates.get(0))
            : null;
    if (cand != null) {
      Map<String, Object> content = GlobMatcher.asMap(cand.get("content"));
      List<Object> parts = content != null ? GlobMatcher.asList(content.get("parts")) : null;
      if (parts != null) {
        int[] sigBudget = new int[] {0, 0};
        for (Object pObj : parts) {
          Map<String, Object> part = GlobMatcher.asMap(pObj);
          if (part == null) {
            continue;
          }
          boolean isThought =
              Boolean.TRUE.equals(part.get("thought"))
                  || "true".equals(String.valueOf(part.get("thought")));
          if (isThought) {
            continue;
          }
          boolean hasFuncCall = part.get("functionCall") instanceof Map;
          if (part.get("text") != null) {
            String txt = String.valueOf(part.get("text"));
            if (!txt.isEmpty() || !hasFuncCall) {
              textParts.add(txt);
            }
          }
          if (hasFuncCall) {
            Map<String, Object> fc = GlobMatcher.asMap(part.get("functionCall"));
            String fcName = fc.get("name") != null ? String.valueOf(fc.get("name")) : "tool";
            Object fcArgs = fc.get("args") != null ? fc.get("args") : new LinkedHashMap<>();
            String argsJson = StrictJson.stringify(fcArgs);
            Map<String, Object> fnObj = new LinkedHashMap<>();
            fnObj.put("name", fcName);
            fnObj.put("arguments", argsJson);
            Map<String, Object> tcEntry = new LinkedHashMap<>();
            tcEntry.put("id", sanitizeUpstreamId(fc.get("id"), null, null, "call_", 8));
            tcEntry.put("type", "function");
            tcEntry.put("function", fnObj);
            String fcSig =
                sanitizeThoughtSignatureForEmission(
                    GlobMatcher.asString(part.get("thoughtSignature")),
                    scanBuf,
                    scanTruncated,
                    sigBudget);
            if (fcSig != null && !fcSig.isEmpty()) {
              tcEntry.put("thought_signature", fcSig);
            }
            toolCalls.add(tcEntry);
            appendScanChunkTracked(scanBuf, fcName + ": " + argsJson, scanTruncated);
          }
        }
      }
      String gemFinish = GlobMatcher.asString(cand.get("finishReason"));
      if (!toolCalls.isEmpty()) {
        finishReason = "tool_calls";
      } else if ("MAX_TOKENS".equals(gemFinish)) {
        finishReason = "length";
      } else if (isGeminiSafetyFinishReason(gemFinish)) {
        finishReason = "content_filter";
      } else {
        finishReason = "stop";
      }
    }

    Map<String, Object> uMeta = GlobMatcher.asMap(geminiResp.get("usageMetadata"));
    long uncachedInputTokens = 0L;
    long cacheReadTokens = 0L;
    long thinkingTokens = 0L;
    long outputTokens = 0L;
    long upstreamGeminiTotalTokens = 0L;
    if (uMeta != null) {
      long gemTotalPrompt = GlobMatcher.asNonNegativeLong(uMeta.get("promptTokenCount"), 0L);
      long toolUsePrompt = GlobMatcher.asNonNegativeLong(uMeta.get("toolUsePromptTokenCount"), 0L);
      cacheReadTokens = GlobMatcher.asNonNegativeLong(uMeta.get("cachedContentTokenCount"), 0L);
      uncachedInputTokens =
          GlobMatcher.saturatingAdd(Math.max(0L, gemTotalPrompt - cacheReadTokens), toolUsePrompt);
      thinkingTokens = GlobMatcher.asNonNegativeLong(uMeta.get("thoughtsTokenCount"), 0L);
      outputTokens =
          GlobMatcher.saturatingAdd(
              GlobMatcher.asNonNegativeLong(uMeta.get("candidatesTokenCount"), 0L), thinkingTokens);
      upstreamGeminiTotalTokens = GlobMatcher.asNonNegativeLong(uMeta.get("totalTokenCount"), 0L);
    }
    long totalPromptTokens = GlobMatcher.saturatingAdd(uncachedInputTokens, cacheReadTokens);
    long totalTokens =
        Math.max(
            GlobMatcher.saturatingAdd(totalPromptTokens, outputTokens), upstreamGeminiTotalTokens);
    if (totalTokens == 0L) {
      long promptChars = GlobMatcher.asNonNegativeLong(vars.get("prompt_char_len"), 0L);
      uncachedInputTokens = Math.max(1L, GlobMatcher.saturatingAdd(promptChars, 3L) / 4L);
      totalPromptTokens = uncachedInputTokens;
      outputTokens = Math.max(1L, (Math.min(respContent.length(), 131072) + 3L) / 4L);
      totalTokens = GlobMatcher.saturatingAdd(totalPromptTokens, outputTokens);
    }

    String joinedContent =
        !textParts.isEmpty() ? String.join("", textParts) : (toolCalls.isEmpty() ? "" : null);
    joinedContent = unwrapMarkdownJsonFenceIfRequested(vars, joinedContent);
    if (scanResp && joinedContent != null && !joinedContent.isEmpty()) {
      appendScanChunkTracked(scanBuf, joinedContent, scanTruncated);
    }

    Map<String, Object> messageObj = new LinkedHashMap<>();
    messageObj.put("role", "assistant");
    messageObj.put("content", joinedContent);
    if (!toolCalls.isEmpty()) {
      messageObj.put("tool_calls", toolCalls);
    }

    Map<String, Object> usageObj = new LinkedHashMap<>();
    usageObj.put("prompt_tokens", totalPromptTokens);
    usageObj.put("completion_tokens", outputTokens);
    usageObj.put("total_tokens", totalTokens);
    if (cacheReadTokens > 0L) {
      Map<String, Object> pDetails = new LinkedHashMap<>();
      pDetails.put("cached_tokens", cacheReadTokens);
      usageObj.put("prompt_tokens_details", pDetails);
    }
    if (thinkingTokens > 0L) {
      Map<String, Object> cDetails = new LinkedHashMap<>();
      cDetails.put("reasoning_tokens", thinkingTokens);
      usageObj.put("completion_tokens_details", cDetails);
    }

    Map<String, Object> choice0 = new LinkedHashMap<>();
    choice0.put("index", 0L);
    choice0.put("message", messageObj);
    choice0.put("finish_reason", finishReason);
    List<Object> choicesList = new ArrayList<>();
    choicesList.add(choice0);

    String msgId = sanitizeUpstreamPrefixedId(geminiResp.get("responseId"), "chatcmpl-", 10);
    String modelName =
        sanitizeUpstreamModelName(
            geminiResp.get("modelVersion"), vars.getOrDefault("model", "gemini-2.0-flash-001"));

    Map<String, Object> openAiResp = new LinkedHashMap<>();
    openAiResp.put("id", msgId);
    openAiResp.put("object", "chat.completion");
    openAiResp.put("created", System.currentTimeMillis() / 1000L);
    openAiResp.put("model", modelName);
    openAiResp.put("choices", choicesList);
    openAiResp.put("usage", usageObj);

    if (scanResp && scanTruncated[0]) {
      throw new IllegalStateException(
          "Model response exceeds Model Armor maximum scan limit (32768 chars).");
    }
    vars.set("response.content", StrictJson.stringify(openAiResp));
    if (scanResp && scanBuf != null) {
      String trimmedOaiText = scanBuf.toString().trim();
      if (!trimmedOaiText.isEmpty()) {
        vars.set("response_partial", trimmedOaiText);
      }
    }
    vars.set("response_partial_extracted", "true");
    vars.set("prompt_tokens", String.valueOf(totalPromptTokens));
    vars.set("uncached_prompt_tokens", String.valueOf(uncachedInputTokens));
    vars.set("cached_prompt_tokens", String.valueOf(cacheReadTokens));
    vars.set("cache_read_input_tokens", String.valueOf(cacheReadTokens));
    vars.set("cache_creation_input_tokens", "0");
    vars.set("reasoning_tokens", String.valueOf(thinkingTokens));
    vars.set("completion_tokens", String.valueOf(outputTokens));
    vars.set("total_tokens", String.valueOf(totalTokens));
    vars.set("response_tokens_extracted", "true");
  }

  private void executeAnthropicToOpenAiResp(VarCache vars) {
    enforceUncompressedResponse(vars);
    String respContent = vars.getNonEmpty("response.content");
    if (respContent == null) {
      return;
    }

    Map<String, Object> claudeResp = StrictJson.parseObject(respContent, false);
    if (claudeResp.get("error") != null) {
      handleHttp200ErrorPayloadForTranscoder(vars, respContent);
      return;
    }
    if (claudeResp.get("candidates") instanceof List) {
      transcodeGeminiMapToOpenAiResp(vars, claudeResp, respContent);
      return;
    }

    boolean scanResp = !"false".equals(vars.getString("model_armor_response_enabled"));
    StringBuilder scanBuf = scanResp ? new StringBuilder() : null;
    boolean[] scanTruncated = new boolean[] {false};
    List<String> textParts = new ArrayList<>();
    List<Object> toolCalls = new ArrayList<>();
    List<Object> contentBlocks = GlobMatcher.asList(claudeResp.get("content"));
    if (contentBlocks != null) {
      for (Object bObj : contentBlocks) {
        Map<String, Object> block = GlobMatcher.asMap(bObj);
        if (block == null) {
          continue;
        }
        String bType = GlobMatcher.asString(block.get("type"));
        if ("text".equals(bType) && block.get("text") != null) {
          String txt = String.valueOf(block.get("text"));
          textParts.add(txt);
        } else if ("tool_use".equals(bType)) {
          String argsJson =
              StrictJson.stringify(block.get("input") != null ? block.get("input") : new LinkedHashMap<>());
          String tName = block.get("name") != null ? String.valueOf(block.get("name")) : "tool";
          Map<String, Object> fnObj = new LinkedHashMap<>();
          fnObj.put("name", tName);
          fnObj.put("arguments", argsJson);
          Map<String, Object> tcEntry = new LinkedHashMap<>();
          tcEntry.put("id", sanitizeUpstreamId(block.get("id"), null, null, "call_", 8));
          tcEntry.put("type", "function");
          tcEntry.put("function", fnObj);
          String rawAnthSig =
              firstNonEmpty(
                  GlobMatcher.asString(block.get("thought_signature")),
                  GlobMatcher.asString(block.get("thoughtSignature")));
          if (scanResp && rawAnthSig != null && !rawAnthSig.isEmpty()) {
            appendScanChunkTracked(scanBuf, rawAnthSig, scanTruncated);
          }
          toolCalls.add(tcEntry);
          appendScanChunkTracked(scanBuf, tName + ": " + argsJson, scanTruncated);
        }
      }
    }

    String finishReason = "stop";
    String stopReason = GlobMatcher.asString(claudeResp.get("stop_reason"));
    if ("tool_use".equals(stopReason) || !toolCalls.isEmpty()) {
      finishReason = "tool_calls";
    } else if ("max_tokens".equals(stopReason)
        || "model_context_window_exceeded".equals(stopReason)) {
      finishReason = "length";
    } else if ("refusal".equals(stopReason)) {
      finishReason = "content_filter";
    }

    Map<String, Object> usage = GlobMatcher.asMap(claudeResp.get("usage"));
    long uncachedInputTokens = usage != null ? GlobMatcher.asNonNegativeLong(usage.get("input_tokens"), 0L) : 0L;
    long cacheReadTokens = usage != null ? GlobMatcher.asNonNegativeLong(usage.get("cache_read_input_tokens"), 0L) : 0L;
    long cacheWriteTokens = usage != null ? GlobMatcher.asNonNegativeLong(usage.get("cache_creation_input_tokens"), 0L) : 0L;
    long totalPromptTokens =
        GlobMatcher.saturatingAdd(
            GlobMatcher.saturatingAdd(uncachedInputTokens, cacheReadTokens), cacheWriteTokens);
    long outputTokens = usage != null ? GlobMatcher.asNonNegativeLong(usage.get("output_tokens"), 0L) : 0L;
    long totalTokens = GlobMatcher.saturatingAdd(totalPromptTokens, outputTokens);
    if (totalTokens == 0L) {
      long promptChars = GlobMatcher.asNonNegativeLong(vars.get("prompt_char_len"), 0L);
      uncachedInputTokens = Math.max(1L, GlobMatcher.saturatingAdd(promptChars, 3L) / 4L);
      totalPromptTokens = uncachedInputTokens;
      outputTokens = Math.max(1L, (Math.min(respContent.length(), 131072) + 3L) / 4L);
      totalTokens = GlobMatcher.saturatingAdd(totalPromptTokens, outputTokens);
    }

    String joinedContent = !textParts.isEmpty() ? String.join("", textParts) : (toolCalls.isEmpty() ? "" : null);
    joinedContent = unwrapMarkdownJsonFenceIfRequested(vars, joinedContent);
    if (scanResp && joinedContent != null && !joinedContent.isEmpty()) {
      appendScanChunkTracked(scanBuf, joinedContent, scanTruncated);
    }

    Map<String, Object> messageObj = new LinkedHashMap<>();
    messageObj.put("role", "assistant");
    messageObj.put("content", joinedContent);
    if (!toolCalls.isEmpty()) {
      messageObj.put("tool_calls", toolCalls);
    }

    Map<String, Object> usageObj = new LinkedHashMap<>();
    usageObj.put("prompt_tokens", totalPromptTokens);
    usageObj.put("completion_tokens", outputTokens);
    usageObj.put("total_tokens", totalTokens);
    if (cacheReadTokens > 0) {
      Map<String, Object> pDetails = new LinkedHashMap<>();
      pDetails.put("cached_tokens", cacheReadTokens);
      usageObj.put("prompt_tokens_details", pDetails);
    }
    if (cacheWriteTokens > 0) {
      usageObj.put("cache_creation_input_tokens", cacheWriteTokens);
    }

    Map<String, Object> choice0 = new LinkedHashMap<>();
    choice0.put("index", 0L);
    choice0.put("message", messageObj);
    choice0.put("finish_reason", finishReason);
    List<Object> choicesList = new ArrayList<>();
    choicesList.add(choice0);

    String msgId =
        sanitizeUpstreamId(claudeResp.get("id"), "msg_", "chatcmpl-", "chatcmpl-", 10);
    String modelName =
        sanitizeUpstreamModelName(claudeResp.get("model"), vars.getOrDefault("model", "claude"));

    Map<String, Object> openAiResp = new LinkedHashMap<>();
    openAiResp.put("id", msgId);
    openAiResp.put("object", "chat.completion");
    openAiResp.put("created", System.currentTimeMillis() / 1000L);
    openAiResp.put("model", modelName);
    openAiResp.put("choices", choicesList);
    openAiResp.put("usage", usageObj);

    if (scanResp && scanTruncated[0]) {
      throw new IllegalStateException(
          "Model response exceeds Model Armor maximum scan limit (32768 chars).");
    }
    vars.set("response.content", StrictJson.stringify(openAiResp));
    if (scanResp && scanBuf != null) {
      String trimmedOaiText = scanBuf.toString().trim();
      if (!trimmedOaiText.isEmpty()) {
        vars.set("response_partial", trimmedOaiText);
      }
    }
    vars.set("response_partial_extracted", "true");
    vars.set("prompt_tokens", String.valueOf(totalPromptTokens));
    vars.set("uncached_prompt_tokens", String.valueOf(uncachedInputTokens));
    vars.set("cached_prompt_tokens", String.valueOf(cacheReadTokens));
    vars.set("cache_read_input_tokens", String.valueOf(cacheReadTokens));
    vars.set("cache_creation_input_tokens", String.valueOf(cacheWriteTokens));
    vars.set("completion_tokens", String.valueOf(outputTokens));
    vars.set("total_tokens", String.valueOf(totalTokens));
    vars.set("response_tokens_extracted", "true");
  }

  private void executeCalculateTokensNonStreaming(VarCache vars) {
    enforceUncompressedResponse(vars);
    boolean vertexPredictSanitized = false;
    if ("true".equals(vars.getString("vertex_predict_embeddings"))) {
      String respStr = vars.getNonEmpty("response.content");
      if (respStr != null) {
        try {
          Map<String, Object> vertexResp = StrictJson.parseObject(respStr, true);
          List<Object> predictions = GlobMatcher.asList(vertexResp.get("predictions"));
          if (predictions != null && !predictions.isEmpty()) {
            List<Object> data = new ArrayList<>();
            long totalEmbTokens = 0L;
            boolean allVectorsNumeric = true;
            for (int i = 0; i < predictions.size(); i++) {
              Map<String, Object> pred = GlobMatcher.asMap(predictions.get(i));
              Map<String, Object> embObj = pred != null ? GlobMatcher.asMap(pred.get("embeddings")) : null;
              if (embObj == null) {
                embObj = pred;
              }
              Object values = (embObj != null && embObj.get("values") != null)
                  ? embObj.get("values")
                  : new ArrayList<>();
              if (!isNumericVectorList(values)) {
                allVectorsNumeric = false;
              }
              Map<String, Object> stats = embObj != null ? GlobMatcher.asMap(embObj.get("statistics")) : null;
              if (stats != null && stats.get("token_count") != null) {
                totalEmbTokens =
                    GlobMatcher.saturatingAdd(
                        totalEmbTokens, GlobMatcher.asNonNegativeLong(stats.get("token_count"), 0L));
              }
              Map<String, Object> item = new LinkedHashMap<>();
              item.put("object", "embedding");
              item.put("embedding", values);
              item.put("index", Long.valueOf(i));
              data.add(item);
            }
            String modelName = vars.getOrDefault("model", "gemini-embedding-001");
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt_tokens", totalEmbTokens);
            usage.put("total_tokens", totalEmbTokens);

            Map<String, Object> openaiEmbResp = new LinkedHashMap<>();
            openaiEmbResp.put("object", "list");
            openaiEmbResp.put("data", data);
            openaiEmbResp.put("model", modelName);
            openaiEmbResp.put("usage", usage);

            vars.set("response.content", StrictJson.stringify(openaiEmbResp));
            vars.set("prompt_tokens", String.valueOf(totalEmbTokens));
            vertexPredictSanitized = allVectorsNumeric;
          }
        } catch (Exception ignored) {
          // Non-strict or malformed upstream payload will fall through to fail-closed Model Armor scan
        }
      }
    }

    String reqFormat = vars.getOrDefault("request_format", "claude").toLowerCase(Locale.ROOT);
    if ("openai_responses".equals(reqFormat)
        && !"true".equals(vars.getString("response_tokens_extracted"))) {
      OpenAiResponsesSupport.extractNativeResponsesUsageAndArmorText(
          vars.getNonEmpty("response.content"), vars);
    }
    long rawPromptTokens = GlobMatcher.asNonNegativeLong(vars.get("prompt_tokens"), 0L);
    long rawCompletionTokens = GlobMatcher.asNonNegativeLong(vars.get("completion_tokens"), 0L);
    boolean partialAlreadyExtracted = "true".equals(vars.getString("response_partial_extracted"));
    String rawRespContent = null;
    String arrayExtractedText = null;
    long arrayCachedTokens = 0L;
    long arrayThoughtsTokens = 0L;
    long arrayToolUsePromptTokens = 0L;
    long arrayTotalTokens = 0L;
    long singleGeminiToolUsePromptTokens = 0L;
    long singleGeminiUpstreamTotalTokens = 0L;
    Map<String, Object> preParsedSingleGeminiResp = null;
    boolean parsedGeminiArray = false;

    if ("gemini".equals(reqFormat)) {
      rawRespContent = vars.getNonEmpty("response.content");
      if (rawRespContent != null && rawRespContent.trim().startsWith("[")) {
        try {
          Object arrObj = StrictJson.parse(rawRespContent, true);
          if (arrObj instanceof List) {
            parsedGeminiArray = true;
            long maxPrompt = rawPromptTokens;
            long maxCand = rawCompletionTokens;
            long maxCached = 0L;
            long maxThoughts = 0L;
            long maxToolUsePrompt = 0L;
            long maxTotal = 0L;
            StringBuilder sbText = new StringBuilder();
            StringBuilder contiguousGemText = new StringBuilder();
            boolean[] arrayTruncated = new boolean[] {false};
            boolean scanRespArr = !"false".equals(vars.getString("model_armor_response_enabled"));
            for (Object elemObj : (List<?>) arrObj) {
              Map<String, Object> elem = GlobMatcher.asMap(elemObj);
              if (elem == null) {
                if (scanRespArr && elemObj != null) {
                  appendScanChunkTracked(sbText, StrictJson.stringify(elemObj), arrayTruncated);
                }
                continue;
              }
              Map<String, Object> usage = GlobMatcher.asMap(elem.get("usageMetadata"));
              if (usage != null) {
                maxPrompt = Math.max(maxPrompt, GlobMatcher.asNonNegativeLong(usage.get("promptTokenCount"), 0L));
                maxCand = Math.max(maxCand, GlobMatcher.asNonNegativeLong(usage.get("candidatesTokenCount"), 0L));
                maxCached = Math.max(maxCached, GlobMatcher.asNonNegativeLong(usage.get("cachedContentTokenCount"), 0L));
                maxThoughts = Math.max(maxThoughts, GlobMatcher.asNonNegativeLong(usage.get("thoughtsTokenCount"), 0L));
                maxToolUsePrompt = Math.max(maxToolUsePrompt, GlobMatcher.asNonNegativeLong(usage.get("toolUsePromptTokenCount"), 0L));
                maxTotal = Math.max(maxTotal, GlobMatcher.asNonNegativeLong(usage.get("totalTokenCount"), 0L));
              }
              if (scanRespArr) {
                extractStructuredScanTextFromMap(elem, sbText, contiguousGemText, arrayTruncated);
              }
            }
            if (scanRespArr && contiguousGemText.length() > 0) {
              appendScanChunkTracked(sbText, contiguousGemText.toString(), arrayTruncated);
            }
            rawPromptTokens = maxPrompt;
            rawCompletionTokens = maxCand;
            arrayCachedTokens = maxCached;
            arrayThoughtsTokens = maxThoughts;
            arrayToolUsePromptTokens = maxToolUsePrompt;
            arrayTotalTokens = maxTotal;
            if (scanRespArr && arrayTruncated[0]) {
              throw new IllegalStateException(
                  "Model response exceeds Model Armor maximum scan limit (32768 chars).");
            }
            String trimmedArrText = sbText.toString().trim();
            if (!trimmedArrText.isEmpty()) {
              arrayExtractedText = trimmedArrText;
            } else if (scanRespArr && !rawRespContent.trim().isEmpty()) {
              String decodedArrValid =
                  StrictJson.extractAllDecodedTextForScan(rawRespContent, MAX_ARMOR_SCAN_CHARS);
              String rawArrCap = capRawResponseForScan(decodedArrValid);
              if (!rawArrCap.isEmpty()) {
                arrayExtractedText = rawArrCap;
              }
            }
          }
          } catch (IllegalStateException ise) {
            throw ise;
          } catch (Exception ignored) {
            // Fail-closed: decode all JSON string escapes (including Unicode escapes across duplicate keys) before Model Armor scanning
            String decodedArr =
                StrictJson.extractAllDecodedTextForScan(rawRespContent, MAX_ARMOR_SCAN_CHARS);
            String rawFallback = capRawResponseForScan(decodedArr);
            if (!rawFallback.isEmpty()) {
              arrayExtractedText = rawFallback;
            }
          }
      } else if (rawRespContent != null
          && rawRespContent.trim().startsWith("{")
          && rawRespContent.contains("usageMetadata")) {
        try {
          preParsedSingleGeminiResp = StrictJson.parseObject(rawRespContent, true);
          Map<String, Object> usage = GlobMatcher.asMap(preParsedSingleGeminiResp.get("usageMetadata"));
          if (usage != null) {
            rawPromptTokens =
                Math.max(rawPromptTokens, GlobMatcher.asNonNegativeLong(usage.get("promptTokenCount"), 0L));
            rawCompletionTokens =
                Math.max(rawCompletionTokens, GlobMatcher.asNonNegativeLong(usage.get("candidatesTokenCount"), 0L));
            singleGeminiToolUsePromptTokens =
                GlobMatcher.asNonNegativeLong(usage.get("toolUsePromptTokenCount"), 0L);
            singleGeminiUpstreamTotalTokens =
                GlobMatcher.asNonNegativeLong(usage.get("totalTokenCount"), 0L);
            arrayCachedTokens =
                Math.max(arrayCachedTokens, GlobMatcher.asNonNegativeLong(usage.get("cachedContentTokenCount"), 0L));
            arrayThoughtsTokens =
                Math.max(arrayThoughtsTokens, GlobMatcher.asNonNegativeLong(usage.get("thoughtsTokenCount"), 0L));
          }
        } catch (Exception ignored) {
          preParsedSingleGeminiResp = null;
        }
      }
    }

    long uncachedPromptTokens;
    long cacheReadTokens;
    long cacheWriteTokens = 0L;
    long thinkingTokens = 0L;
    long completionTokens = rawCompletionTokens;
    long promptTokens;
    long upstreamGeminiTotal = 0L;

    if ("gemini".equals(reqFormat)) {
      cacheReadTokens =
          Math.max(arrayCachedTokens, GlobMatcher.asNonNegativeLong(vars.get("cached_content_tokens"), 0L));
      thinkingTokens =
          Math.max(arrayThoughtsTokens, GlobMatcher.asNonNegativeLong(vars.get("thoughts_tokens"), 0L));
      long toolUsePromptTokens =
          Math.max(
              Math.max(arrayToolUsePromptTokens, singleGeminiToolUsePromptTokens),
              GlobMatcher.asNonNegativeLong(vars.get("tool_use_prompt_tokens"), 0L));
      upstreamGeminiTotal =
          Math.max(
              Math.max(arrayTotalTokens, singleGeminiUpstreamTotalTokens),
              GlobMatcher.asNonNegativeLong(vars.get("upstream_total_tokens"), 0L));
      uncachedPromptTokens =
          GlobMatcher.saturatingAdd(
              Math.max(0L, rawPromptTokens - cacheReadTokens), toolUsePromptTokens);
      promptTokens = GlobMatcher.saturatingAdd(rawPromptTokens, toolUsePromptTokens);
      completionTokens = GlobMatcher.saturatingAdd(rawCompletionTokens, thinkingTokens);
    } else if ("openai".equals(reqFormat) || "openai_responses".equals(reqFormat)) {
      String cachedPromptVar =
          vars.firstNonEmptyKey("cached_prompt_tokens", "cache_read_input_tokens");
      cacheReadTokens = GlobMatcher.asNonNegativeLong(cachedPromptVar, 0L);
      cacheWriteTokens = GlobMatcher.asNonNegativeLong(vars.get("cache_creation_input_tokens"), 0L);
      thinkingTokens = GlobMatcher.asNonNegativeLong(vars.get("reasoning_tokens"), 0L);
      String explicitUncached = vars.getNonEmpty("uncached_prompt_tokens");
      if (explicitUncached != null) {
        uncachedPromptTokens = GlobMatcher.asNonNegativeLong(explicitUncached, 0L);
      } else {
        long cachedSum = GlobMatcher.saturatingAdd(cacheReadTokens, cacheWriteTokens);
        uncachedPromptTokens = Math.max(0L, rawPromptTokens - cachedSum);
      }
      promptTokens =
          GlobMatcher.saturatingAdd(
              GlobMatcher.saturatingAdd(uncachedPromptTokens, cacheReadTokens), cacheWriteTokens);
      long upstreamTotal =
          thinkingTokens > 0L
              ? GlobMatcher.asNonNegativeLong(vars.firstNonEmptyKey("upstream_total_tokens", "total_tokens"), 0L)
              : 0L;
      completionTokens =
          normalizeOpenAiCompletionTokens(
              promptTokens, rawCompletionTokens, thinkingTokens, upstreamTotal);
    } else {
      cacheReadTokens = GlobMatcher.asNonNegativeLong(vars.get("cache_read_input_tokens"), 0L);
      cacheWriteTokens = GlobMatcher.asNonNegativeLong(vars.get("cache_creation_input_tokens"), 0L);
      thinkingTokens = GlobMatcher.asNonNegativeLong(vars.get("thinking_tokens"), 0L);
      uncachedPromptTokens = rawPromptTokens;
      promptTokens =
          GlobMatcher.saturatingAdd(
              GlobMatcher.saturatingAdd(uncachedPromptTokens, cacheReadTokens), cacheWriteTokens);
      completionTokens = rawCompletionTokens;
    }

    boolean isEmbeddings = "true".equals(vars.getString("is_embeddings"));
    boolean isVertexPredict = "true".equals(vars.getString("vertex_predict_embeddings"));
    if ((isEmbeddings || isVertexPredict) && promptTokens <= 0L) {
      if (rawRespContent == null) {
        rawRespContent = vars.getNonEmpty("response.content");
      }
      long extractedEmbTokens = 0L;
      if (rawRespContent != null && !isVertexPredict) {
        try {
          Map<String, Object> embResp = StrictJson.parseObject(rawRespContent, true);
          Map<String, Object> usageMeta = GlobMatcher.asMap(embResp.get("usageMetadata"));
          if (usageMeta != null) {
            extractedEmbTokens =
                Math.max(
                    GlobMatcher.asNonNegativeLong(usageMeta.get("promptTokenCount"), 0L),
                    GlobMatcher.asNonNegativeLong(usageMeta.get("totalTokenCount"), 0L));
          }
          if (extractedEmbTokens <= 0L) {
            Map<String, Object> singleEmb = GlobMatcher.asMap(embResp.get("embedding"));
            if (singleEmb != null) {
              Map<String, Object> stats = GlobMatcher.asMap(singleEmb.get("statistics"));
              if (stats != null) {
                extractedEmbTokens =
                    Math.max(
                        GlobMatcher.asNonNegativeLong(stats.get("token_count"), 0L),
                        GlobMatcher.asNonNegativeLong(stats.get("tokenCount"), 0L));
              }
            }
          }
          if (extractedEmbTokens <= 0L) {
            List<Object> batchEmbs = GlobMatcher.asList(embResp.get("embeddings"));
            if (batchEmbs != null) {
              for (Object itemObj : batchEmbs) {
                Map<String, Object> item = GlobMatcher.asMap(itemObj);
                Map<String, Object> stats =
                    item != null ? GlobMatcher.asMap(item.get("statistics")) : null;
                if (stats != null) {
                  long statTok =
                      Math.max(
                          GlobMatcher.asNonNegativeLong(stats.get("token_count"), 0L),
                          GlobMatcher.asNonNegativeLong(stats.get("tokenCount"), 0L));
                  extractedEmbTokens = GlobMatcher.saturatingAdd(extractedEmbTokens, statTok);
                }
              }
            }
          }
          if (extractedEmbTokens <= 0L) {
            List<Object> preds = GlobMatcher.asList(embResp.get("predictions"));
            if (preds != null) {
              for (Object predObj : preds) {
                Map<String, Object> pred = GlobMatcher.asMap(predObj);
                Map<String, Object> embObj =
                    pred != null ? GlobMatcher.asMap(pred.get("embeddings")) : null;
                if (embObj == null) {
                  embObj = pred;
                }
                Map<String, Object> stats =
                    embObj != null ? GlobMatcher.asMap(embObj.get("statistics")) : null;
                if (stats != null) {
                  long statTok =
                      Math.max(
                          GlobMatcher.asNonNegativeLong(stats.get("token_count"), 0L),
                          GlobMatcher.asNonNegativeLong(stats.get("tokenCount"), 0L));
                  extractedEmbTokens = GlobMatcher.saturatingAdd(extractedEmbTokens, statTok);
                }
              }
            }
          }
          if (extractedEmbTokens <= 0L) {
            Map<String, Object> meta = GlobMatcher.asMap(embResp.get("metadata"));
            if (meta != null && meta.get("billableCharacterCount") != null) {
              long billableChars = GlobMatcher.asNonNegativeLong(meta.get("billableCharacterCount"), 0L);
              if (billableChars > 0L) {
                extractedEmbTokens = GlobMatcher.saturatingAdd(billableChars, 3L) / 4L;
              }
            }
          }
        } catch (Exception ignored) {
          // Fall back to deterministic prompt_char_len floor below
        }
      }
      if (extractedEmbTokens <= 0L && rawRespContent != null && !rawRespContent.trim().isEmpty()) {
        long promptChars = GlobMatcher.asNonNegativeLong(vars.get("prompt_char_len"), 0L);
        if (promptChars <= 0L) {
          String extP = vars.getNonEmpty("extracted_prompt");
          if (extP != null) {
            promptChars = extP.length();
          }
        }
        extractedEmbTokens = Math.max(1L, GlobMatcher.saturatingAdd(promptChars, 3L) / 4L);
      }
      if (extractedEmbTokens > 0L) {
        uncachedPromptTokens = extractedEmbTokens;
        promptTokens = extractedEmbTokens;
        completionTokens = 0L;
      }
    }
    long totalTokens =
        Math.max(GlobMatcher.saturatingAdd(promptTokens, completionTokens), upstreamGeminiTotal);
    if (totalTokens == 0L && !isEmbeddings && !isVertexPredict) {
      if (rawRespContent == null) {
        rawRespContent = vars.getNonEmpty("response.content");
      }
      if (rawRespContent != null && !rawRespContent.trim().isEmpty()) {
        long promptChars = GlobMatcher.asNonNegativeLong(vars.get("prompt_char_len"), 0L);
        if (promptChars <= 0L) {
          String extP = vars.getNonEmpty("extracted_prompt");
          if (extP != null) {
            promptChars = extP.length();
          }
        }
        uncachedPromptTokens = Math.max(1L, GlobMatcher.saturatingAdd(promptChars, 3L) / 4L);
        promptTokens = uncachedPromptTokens;
        completionTokens = Math.max(1L, (Math.min(rawRespContent.length(), 131072) + 3L) / 4L);
        totalTokens = GlobMatcher.saturatingAdd(promptTokens, completionTokens);
      }
    }

    String promptStr = String.valueOf(promptTokens);
    String uncachedStr = String.valueOf(uncachedPromptTokens);
    String cacheReadStr = String.valueOf(cacheReadTokens);
    String cacheWriteStr = String.valueOf(cacheWriteTokens);
    String thinkingStr = String.valueOf(thinkingTokens);
    String completionStr = String.valueOf(completionTokens);
    String totalStr = String.valueOf(totalTokens);

    vars.set("prompt_tokens", promptStr);
    vars.set("usage_prompt_tokens", promptStr);
    vars.set("uncached_prompt_tokens", uncachedStr);
    vars.set("usage_uncached_prompt_tokens", uncachedStr);
    vars.set("cache_read_tokens", cacheReadStr);
    vars.set("usage_cache_read_tokens", cacheReadStr);
    vars.set("cache_write_tokens", cacheWriteStr);
    vars.set("usage_cache_write_tokens", cacheWriteStr);
    vars.set("thinking_tokens", thinkingStr);
    vars.set("usage_thinking_tokens", thinkingStr);
    vars.set("completion_tokens", completionStr);
    vars.set("usage_completion_tokens", completionStr);
    vars.set("usage_total_tokens", totalStr);
    vars.set("primary_quota_usage", totalStr);
    vars.set("secondary_quota_usage", totalStr);

    if (!partialAlreadyExtracted
        && !vertexPredictSanitized
        && !"false".equals(vars.getString("model_armor_response_enabled"))) {
      if (arrayExtractedText != null) {
        vars.set("response_partial", arrayExtractedText);
      } else if (!parsedGeminiArray) {
        if (rawRespContent == null) {
          rawRespContent = vars.getNonEmpty("response.content");
        }
        if (rawRespContent != null) {
          try {
            Map<String, Object> parsedResp =
                preParsedSingleGeminiResp != null
                    ? preParsedSingleGeminiResp
                    : StrictJson.parseObject(rawRespContent, true);
            if (isEmbeddings && isGenuineEmbeddingResponseMap(parsedResp)) {
              // Pure numeric vector embedding responses carry no generated text for Model Armor.
            } else {
              StringBuilder extractedText = new StringBuilder();
              boolean[] respTruncated = new boolean[] {false};
              extractStructuredScanTextFromMap(parsedResp, extractedText, respTruncated);
              if (respTruncated[0]) {
                throw new IllegalStateException(
                    "Model response exceeds Model Armor maximum scan limit (32768 chars).");
              }
              String trimmed = extractedText.toString().trim();
              if (!trimmed.isEmpty()) {
                vars.set("response_partial", trimmed);
              } else if (!(isEmbeddings && isGenuineEmbeddingResponseMap(parsedResp))) {
                String decodedValid =
                    StrictJson.extractAllDecodedTextForScan(rawRespContent, MAX_ARMOR_SCAN_CHARS);
                String rawFallback = capRawResponseForScan(decodedValid);
                if (!rawFallback.isEmpty()) {
                  vars.set("response_partial", rawFallback);
                }
              }
            }
          } catch (IllegalStateException ise) {
            throw ise;
          } catch (Exception ignored) {
            // Fail-closed for JSON-shaped payloads (must decode all escapes across duplicate keys);
            // plain non-JSON response text is scanned verbatim within the 32 KiB cap.
            String trimmedRaw = rawRespContent.trim();
            String scanInput =
                (trimmedRaw.startsWith("{") || trimmedRaw.startsWith("["))
                    ? StrictJson.extractAllDecodedTextForScan(rawRespContent, MAX_ARMOR_SCAN_CHARS)
                    : rawRespContent;
            String rawFallback = capRawResponseForScan(scanInput);
            if (!rawFallback.isEmpty()) {
              vars.set("response_partial", rawFallback);
            }
          }
        }
      }
    }
  }

  private static String resolveRateProperty(
      VarCache vars,
      String model,
      String bareModel,
      boolean hasBarePrefix,
      boolean isDefaultModel,
      String propBase,
      String defaultVal) {
    String v =
        vars.getNonEmpty("propertyset.monetization_rates." + model + "." + propBase + "_per_m");
    if (v != null) {
      return v;
    }
    v = vars.getNonEmpty("propertyset.monetization_rates." + model + "." + propBase);
    if (v != null) {
      return v;
    }
    if (hasBarePrefix) {
      v = vars.getNonEmpty(
          "propertyset.monetization_rates." + bareModel + "." + propBase + "_per_m");
      if (v != null) {
        return v;
      }
      v = vars.getNonEmpty("propertyset.monetization_rates." + bareModel + "." + propBase);
      if (v != null) {
        return v;
      }
    }
    if (!isDefaultModel) {
      v = vars.getNonEmpty("propertyset.monetization_rates.default." + propBase + "_per_m");
      if (v != null) {
        return v;
      }
      v = vars.getNonEmpty("propertyset.monetization_rates.default." + propBase);
      if (v != null) {
        return v;
      }
    }
    return defaultVal;
  }

  private void executeCalculateMonetizationCost(VarCache vars) {
    String model = vars.getOrDefault("model", "default");
    String primaryQuotaMode = vars.getOrDefault("primary_quota_mode", "tokens");
    String secondaryQuotaMode = vars.getOrDefault("secondary_quota_mode", "tokens");
    boolean isFaultRecovery = "true".equals(vars.getString("fault_fallback_recovery"));

    long totalPromptTokens;
    long uncachedPromptTokens;
    long cacheReadTokens;
    long cacheWriteTokens;
    long thinkingTokens;
    long completionTokens;
    long totalTokens;
    long billedTotalTokens;
    long totalCostMicro;
    String promptCostStr;
    String cacheReadCostStr;
    String completionCostStr;
    String totalCostStr;
    String totalCostMicroStr;
    String currency;

    if (isFaultRecovery && "true".equals(vars.getString("monetization_cost_computed"))) {
      totalPromptTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "tx_prompt_tokens", "usage_prompt_tokens", "prompt_tokens"),
              0L);
      uncachedPromptTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "usage_uncached_prompt_tokens", "uncached_prompt_tokens"),
              0L);
      cacheReadTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "usage_cache_read_tokens", "cache_read_tokens"),
              0L);
      cacheWriteTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "usage_cache_write_tokens", "cache_write_tokens"),
              0L);
      thinkingTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "usage_thinking_tokens", "thinking_tokens"),
              0L);
      completionTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "tx_completion_tokens", "usage_completion_tokens", "completion_tokens"),
              0L);
      totalTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "tx_total_tokens", "usage_total_tokens"),
              0L);
      billedTotalTokens =
          GlobMatcher.asNonNegativeLong(
              vars.firstNonEmptyKeyOrDefault("0", "tx_billed_total_tokens", "mint.tx_volume"),
              totalTokens);
      totalCostStr = vars.getOrDefault("tx_cost_usd", "0.000000");
      totalCostMicroStr = vars.getOrDefault("tx_cost_micro_usd", "0");
      totalCostMicro = GlobMatcher.asNonNegativeLong(totalCostMicroStr, 0L);
      promptCostStr = vars.getOrDefault("tx_prompt_cost_usd", "0.000000");
      cacheReadCostStr = vars.getOrDefault("tx_cache_read_cost_usd", "0.000000");
      completionCostStr = vars.getOrDefault("tx_completion_cost_usd", "0.000000");
      currency = vars.getOrDefault("tx_currency", "USD");
    } else {
      boolean isDefaultModel = "default".equals(model);
      String bareModel = model.indexOf('/') != -1 ? model.substring(model.indexOf('/') + 1) : model;
      boolean hasBarePrefix = !bareModel.equals(model) && !"default".equals(bareModel);

      String totalPromptVar =
          vars.firstNonEmptyKeyOrDefault("0", "usage_prompt_tokens", "prompt_tokens");
      totalPromptTokens = GlobMatcher.asNonNegativeLong(totalPromptVar, 0L);

      String cacheReadVar =
          vars.firstNonEmptyKeyOrDefault("0", "usage_cache_read_tokens", "cache_read_tokens");
      cacheReadTokens = GlobMatcher.asNonNegativeLong(cacheReadVar, 0L);

      String cacheWriteVar =
          vars.firstNonEmptyKeyOrDefault("0", "usage_cache_write_tokens", "cache_write_tokens");
      cacheWriteTokens = GlobMatcher.asNonNegativeLong(cacheWriteVar, 0L);

      String uncachedVar =
          vars.firstNonEmptyKey("usage_uncached_prompt_tokens", "uncached_prompt_tokens");
      uncachedPromptTokens = (uncachedVar != null)
          ? GlobMatcher.asNonNegativeLong(uncachedVar, 0L)
          : Math.max(0L, totalPromptTokens - GlobMatcher.saturatingAdd(cacheReadTokens, cacheWriteTokens));

      String thinkingVar =
          vars.firstNonEmptyKeyOrDefault("0", "usage_thinking_tokens", "thinking_tokens");
      thinkingTokens = GlobMatcher.asNonNegativeLong(thinkingVar, 0L);

      String completionVar =
          vars.firstNonEmptyKeyOrDefault("0", "usage_completion_tokens", "completion_tokens");
      completionTokens = GlobMatcher.asNonNegativeLong(completionVar, 0L);

      totalTokens =
          GlobMatcher.saturatingAdd(
              GlobMatcher.saturatingAdd(
                  GlobMatcher.saturatingAdd(uncachedPromptTokens, cacheReadTokens),
                  cacheWriteTokens),
              completionTokens);

      String inputRateStr =
          resolveRateProperty(
              vars, model, bareModel, hasBarePrefix, isDefaultModel, "input_rate", "0.10");
      String outputRateStr =
          resolveRateProperty(
              vars, model, bareModel, hasBarePrefix, isDefaultModel, "output_rate", "0.40");

      double inputRate = GlobMatcher.parseCleanRate(inputRateStr, 0.10, false);
      double outputRate = GlobMatcher.parseCleanRate(outputRateStr, 0.40, false);

      double cacheReadRate = inputRate;
      if (cacheReadTokens > 0) {
        String cacheReadRateStr =
            resolveRateProperty(
                vars, model, bareModel, hasBarePrefix, isDefaultModel, "cache_read_rate", null);
        if (cacheReadRateStr != null) {
          cacheReadRate = GlobMatcher.parseCleanRate(cacheReadRateStr, inputRate, false);
        }
      }

      double cacheWriteRate = inputRate;
      if (cacheWriteTokens > 0) {
        String cacheWriteRateStr =
            resolveRateProperty(
                vars, model, bareModel, hasBarePrefix, isDefaultModel, "cache_write_rate", null);
        if (cacheWriteRateStr != null) {
          cacheWriteRate = GlobMatcher.parseCleanRate(cacheWriteRateStr, inputRate, false);
        }
      }

      String markupStr =
          vars.firstNonEmptyKeyOrDefault(
              "1.0",
              "propertyset.monetization_rates." + model + ".markup",
              hasBarePrefix ? ("propertyset.monetization_rates." + bareModel + ".markup") : null,
              "propertyset.monetization_rates.platform.markup_multiplier",
              !isDefaultModel ? "propertyset.monetization_rates.default.markup" : null);
      double markupMultiplier = GlobMatcher.parseCleanRate(markupStr, 1.0, true);

      currency =
          vars.firstNonEmptyKeyOrDefault(
              "USD",
              "propertyset.monetization_rates.platform.currency",
              "propertyset.monetization_rates.default.currency");

      double uncachedPromptCost = (uncachedPromptTokens / 1000000.0) * inputRate * markupMultiplier;
      double cacheReadCost = (cacheReadTokens / 1000000.0) * cacheReadRate * markupMultiplier;
      double cacheWriteCost = (cacheWriteTokens / 1000000.0) * cacheWriteRate * markupMultiplier;
      double promptCost = uncachedPromptCost + cacheReadCost + cacheWriteCost;
      double completionCost = (completionTokens / 1000000.0) * outputRate * markupMultiplier;

      long judgeTotalTokens = GlobMatcher.asNonNegativeLong(vars.getString("judge_total_tokens"), 0L);
      if (judgeTotalTokens > 0L && "true".equals(vars.getString("judge_tokens_already_counted"))) {
        judgeTotalTokens = 0L;
      }
      double judgeCost = 0.0;
      if (judgeTotalTokens > 0L) {
        String judgeModel = vars.getOrDefault("judge_model", "gemini-3.5-flash-lite");
        boolean isDefaultJudge = "default".equals(judgeModel);
        String bareJudge =
            judgeModel.indexOf('/') != -1
                ? judgeModel.substring(judgeModel.indexOf('/') + 1)
                : judgeModel;
        boolean hasBareJudge = !bareJudge.equals(judgeModel) && !"default".equals(bareJudge);

        long judgeUncachedIn =
            GlobMatcher.asNonNegativeLong(
                vars.firstNonEmptyKeyOrDefault(
                    "0", "judge_uncached_prompt_tokens", "judge_prompt_tokens"),
                0L);
        long judgeCacheRead = GlobMatcher.asNonNegativeLong(vars.getString("judge_cache_read_tokens"), 0L);
        long judgeOut = GlobMatcher.asNonNegativeLong(vars.getString("judge_completion_tokens"), 0L);

        double jInRate =
            GlobMatcher.parseCleanRate(
                resolveRateProperty(
                    vars, judgeModel, bareJudge, hasBareJudge, isDefaultJudge, "input_rate", "0.10"),
                0.10,
                false);
        double jOutRate =
            GlobMatcher.parseCleanRate(
                resolveRateProperty(
                    vars, judgeModel, bareJudge, hasBareJudge, isDefaultJudge, "output_rate", "0.40"),
                0.40,
                false);
        double jCacheRate = jInRate;
        if (judgeCacheRead > 0L) {
          String jCrStr =
              resolveRateProperty(
                  vars, judgeModel, bareJudge, hasBareJudge, isDefaultJudge, "cache_read_rate", null);
          if (jCrStr != null) {
            jCacheRate = GlobMatcher.parseCleanRate(jCrStr, jInRate, false);
          }
        }
        String jMarkupStr =
            vars.firstNonEmptyKeyOrDefault(
                String.valueOf(markupMultiplier),
                "propertyset.monetization_rates." + judgeModel + ".markup",
                hasBareJudge ? ("propertyset.monetization_rates." + bareJudge + ".markup") : null);
        double jMarkup = GlobMatcher.parseCleanRate(jMarkupStr, markupMultiplier, true);

        judgeCost =
            (((judgeUncachedIn / 1000000.0) * jInRate)
                    + ((judgeCacheRead / 1000000.0) * jCacheRate)
                    + ((judgeOut / 1000000.0) * jOutRate))
                * jMarkup;
        vars.set("tx_judge_cost_usd", String.format(Locale.US, "%.6f", judgeCost));
        vars.set("judge_tokens_already_counted", "true");
      }

      double totalCost = promptCost + completionCost + judgeCost;
      billedTotalTokens = GlobMatcher.saturatingAdd(totalTokens, judgeTotalTokens);

      totalCostStr = String.format(Locale.US, "%.6f", totalCost);
      totalCostMicro = totalCost > 0.0 ? Math.max(1L, Math.round(totalCost * 1000000.0)) : 0L;
      totalCostMicroStr = String.valueOf(totalCostMicro);
      String billedTotalTokensStr = String.valueOf(billedTotalTokens);
      promptCostStr = String.format(Locale.US, "%.6f", promptCost);
      cacheReadCostStr = String.format(Locale.US, "%.6f", cacheReadCost);
      completionCostStr = String.format(Locale.US, "%.6f", completionCost);

      vars.set("tx_cost_usd", totalCostStr);
      vars.set("tx_cost_micro_usd", totalCostMicroStr);
      vars.set("tx_prompt_cost_usd", promptCostStr);
      vars.set("tx_uncached_prompt_cost_usd", String.format(Locale.US, "%.6f", uncachedPromptCost));
      vars.set("tx_cache_read_cost_usd", cacheReadCostStr);
      vars.set("tx_cache_write_cost_usd", String.format(Locale.US, "%.6f", cacheWriteCost));
      vars.set("tx_completion_cost_usd", completionCostStr);
      vars.set("tx_currency", currency);
      vars.set("tx_prompt_tokens", String.valueOf(totalPromptTokens));
      vars.set("tx_completion_tokens", String.valueOf(completionTokens));
      vars.set("tx_total_tokens", String.valueOf(totalTokens));
      vars.set("tx_billed_total_tokens", billedTotalTokensStr);
      vars.set(
          "primary_quota_usage",
          "usd".equals(primaryQuotaMode) ? totalCostMicroStr : billedTotalTokensStr);
      vars.set(
          "secondary_quota_usage",
          "usd".equals(secondaryQuotaMode) ? totalCostMicroStr : billedTotalTokensStr);

      vars.set("usage_uncached_prompt_tokens", String.valueOf(uncachedPromptTokens));
      vars.set("usage_cache_read_tokens", String.valueOf(cacheReadTokens));
      vars.set("usage_cache_write_tokens", String.valueOf(cacheWriteTokens));
      vars.set("usage_thinking_tokens", String.valueOf(thinkingTokens));

      vars.set("perUnitPriceMultiplier", totalCostStr);
      vars.set("currency", currency);
      vars.set("transactionSuccess", "true");
      vars.set("mint.tx_cost", totalCostStr);
      vars.set("mint.tx_volume", billedTotalTokensStr);
      vars.set("mint.tx_currency", currency);
      if (isFaultRecovery) {
        vars.set("monetization_cost_computed", "true");
      }
    }

    if (isFaultRecovery
        && "true".equals(vars.getString("fallback_succeeded"))
        && !"true".equals(vars.getString("sanitized_error_applied"))) {
      String recoveredBody = vars.getNonEmpty("fault_recovered_body");
      boolean armorPending =
          "true".equals(vars.getString("fault_armor_pending")) || recoveredBody != null;
      String smrFailed = vars.getString("SanitizeModelResponse.SMR-SanitizeFallbackInFault.failed");
      String smrMatch =
          vars.getString("SanitizeModelResponse.SMR-SanitizeFallbackInFault.filterMatchState");
      String smrSdpMatch =
          vars.getString(
              "SanitizeModelResponse.SMR-SanitizeFallbackInFault.sdpFilterResult.deidentifyResult.matchState");
      boolean smrExplicitClean =
          "false".equalsIgnoreCase(smrFailed)
              && "NO_MATCH_FOUND".equals(smrMatch)
              && !"MATCH_FOUND".equals(smrSdpMatch);
      boolean smrNotBlocked =
          !"true".equalsIgnoreCase(smrFailed)
              && !"MATCH_FOUND".equals(smrMatch)
              && !"MATCH_FOUND".equals(smrSdpMatch);
      if (armorPending ? smrExplicitClean : smrNotBlocked) {
        if (recoveredBody != null) {
          String recoveredCt =
              vars.getOrDefault("fallback_response_content_type", "application/json");
          vars.set("error.status.code", Integer.valueOf(200));
          vars.set("error.reason.phrase", "OK");
          vars.set("error.header.Content-Type", recoveredCt);
          if (recoveredCt.startsWith("text/event-stream")) {
            vars.set("error.header.Cache-Control", "no-cache");
          }
          vars.set("error.content", recoveredBody);
          vars.remove("fault_recovered_body");
          vars.remove("fault_armor_pending");
          vars.remove("fallback_response_content_type");
          vars.remove("error.header.X-Gateway-Model-Armor-Phase");
          vars.remove("error.header.X-Gateway-Model-Armor-Blocked-By");
          vars.remove("error.header.X-Gateway-Model-Armor-Template");
        }
        String fbModel = vars.getOrDefault("primary_model", model);
        vars.set(
            "error.header.X-Gateway-Requested-Model",
            vars.getOrDefault("requested_model", fbModel));
        vars.set("error.header.X-Gateway-Routed-Model", fbModel);
        vars.set("error.header.X-Gateway-Fallback-Model", fbModel);
        vars.set("error.header.X-Gateway-Fallback-Triggered", "true");
        vars.set(
            "error.header.X-Gateway-Circuit-Breaker",
            vars.getOrDefault("circuit_breaker_state", "CLOSED"));
        String rawPersona = vars.getOrDefault("identity_persona", "default");
        vars.set(
            "error.header.X-Gateway-Identity-Persona",
            GlobMatcher.isSafeSegment(rawPersona) ? rawPersona : "default");
        String costTier = vars.getNonEmpty("cost_tier");
        if (costTier != null) {
          vars.set("error.header.X-Gateway-Cost-Tier", costTier);
        }
        String enforceAllowedStr = vars.getNonEmpty("ratelimit.LTQ-EnforceOnly.allowed.count");
        if (enforceAllowedStr != null) {
          long enforceAllowed = GlobMatcher.asNonNegativeLong(enforceAllowedStr, 0L);
          long enforceUsed =
              GlobMatcher.asNonNegativeLong(
                  vars.getString("ratelimit.LTQ-EnforceOnly.used.count"), 0L);
          long usageDelta = "usd".equals(primaryQuotaMode) ? totalCostMicro : billedTotalTokens;
          long updatedUsed = GlobMatcher.saturatingAdd(enforceUsed, usageDelta);
          vars.set("error.header.x-quota-allowed", String.valueOf(enforceAllowed));
          vars.set("error.header.x-quota-used", String.valueOf(updatedUsed));
          vars.set(
              "error.header.x-quota-available",
              String.valueOf(Math.max(0L, enforceAllowed - updatedUsed)));
        }
        vars.set("error.header.x-quota-unit", primaryQuotaMode);
        vars.set("error.header.X-Gateway-Prompt-Tokens", String.valueOf(totalPromptTokens));
        vars.set(
            "error.header.X-Gateway-Uncached-Prompt-Tokens", String.valueOf(uncachedPromptTokens));
        vars.set("error.header.X-Gateway-Cache-Read-Tokens", String.valueOf(cacheReadTokens));
        vars.set("error.header.X-Gateway-Cache-Write-Tokens", String.valueOf(cacheWriteTokens));
        vars.set("error.header.X-Gateway-Completion-Tokens", String.valueOf(completionTokens));
        vars.set("error.header.X-Gateway-Thinking-Tokens", String.valueOf(thinkingTokens));
        vars.set("error.header.X-Gateway-Total-Tokens", String.valueOf(totalTokens));
        vars.set("error.header.X-Gateway-Prompt-Cost-USD", promptCostStr);
        vars.set("error.header.X-Gateway-Cache-Read-Cost-USD", cacheReadCostStr);
        vars.set("error.header.X-Gateway-Completion-Cost-USD", completionCostStr);
        vars.set("error.header.X-Gateway-Total-Cost-USD", totalCostStr);
        vars.set("error.header.X-Gateway-Total-Cost-Micro-USD", totalCostMicroStr);
        vars.set("error.header.X-Gateway-Cost-Currency", currency);
      }
    }
  }

  static boolean isGeminiSafetyFinishReason(String finishReason) {
    if (finishReason == null || finishReason.isEmpty()) {
      return false;
    }
    switch (finishReason) {
      case "SAFETY":
      case "RECITATION":
      case "BLOCKLIST":
      case "PROHIBITED_CONTENT":
      case "SPII":
      case "IMAGE_SAFETY":
      case "MODEL_ARMOR":
        return true;
      default:
        return false;
    }
  }

  static long normalizeOpenAiCompletionTokens(
      long totalPrompt, long rawCompletion, long reasoningTokens, long upstreamTotal) {
    long safePrompt = Math.max(0L, totalPrompt);
    long safeRaw = Math.max(0L, rawCompletion);
    long safeReasoning = Math.max(0L, reasoningTokens);
    long safeTotal = Math.max(0L, upstreamTotal);
    if (safeReasoning <= 0L) {
      return safeRaw;
    }
    long combinedOut = GlobMatcher.saturatingAdd(safeRaw, safeReasoning);
    long combinedAll = GlobMatcher.saturatingAdd(safePrompt, combinedOut);
    if (safeTotal > 0L && safeTotal >= combinedAll) {
      return combinedOut;
    }
    return Math.max(safeRaw, safeReasoning);
  }

  private static String randomId(int len) {
    String chars = "0123456789abcdefghijklmnopqrstuvwxyz";
    StringBuilder sb = new StringBuilder(len);
    ThreadLocalRandom rnd = ThreadLocalRandom.current();
    for (int i = 0; i < len; i++) {
      sb.append(chars.charAt(rnd.nextInt(chars.length())));
    }
    return sb.toString();
  }
}
