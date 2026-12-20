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
(function () {
'use strict';

var varMemo = {};
function getVar(k) {
    if (Object.prototype.hasOwnProperty.call(varMemo, k)) {
        return varMemo[k];
    }
    var val = context.getVariable(k);
    varMemo[k] = val;
    return val;
}
function setVar(k, val) {
    varMemo[k] = val;
    context.setVariable(k, val);
}
function remVar(k) {
    varMemo[k] = null;
    context.removeVariable(k);
}

var rawContent = getVar("response.event.current.content");
(function enforceUncompressedSseResponse() {
    var countKeys = [
        "response.header.Content-Encoding.values.count",
        "response.header.content-encoding.values.count"
    ];
    for (var ci = 0; ci < countKeys.length; ci++) {
        var cVal = parseInt(getVar(countKeys[ci]) || "0", 10);
        if (cVal > 1) {
            throw new Error("Multiple Content-Encoding SSE response headers are not permitted.");
        }
    }
    var valKeys = [
        "response.header.Content-Encoding.values.string",
        "response.header.content-encoding.values.string",
        "response.header.Content-Encoding",
        "response.header.content-encoding"
    ];
    for (var vi = 0; vi < valKeys.length; vi++) {
        var rawEnc = getVar(valKeys[vi]);
        if (!rawEnc) {
            continue;
        }
        var encStr = String(rawEnc).trim();
        if (encStr.charAt(0) === "[" && encStr.charAt(encStr.length - 1) === "]") {
            encStr = encStr.substring(1, encStr.length - 1);
        }
        var encParts = encStr.split(",");
        for (var pi = 0; pi < encParts.length; pi++) {
            var normEnc = encParts[pi].trim().toLowerCase();
            if (normEnc && normEnc !== "identity") {
                throw new Error("Compressed SSE upstream response (" + normEnc + ") is not permitted.");
            }
        }
    }
})();

function stringifyScanValue(val) {
    if (val === undefined || val === null) {
        return "";
    }
    if (typeof val === "string") {
        return val;
    }
    if (Array.isArray(val)) {
        var parts = [];
        for (var i = 0; i < val.length; i++) {
            var item = val[i];
            var onlyTypeAndText = false;
            if (item && typeof item === "object" && !Array.isArray(item) && item.type === "text" && typeof item.text === "string") {
                var itemKeys = Object.keys(item);
                onlyTypeAndText = true;
                for (var ik = 0; ik < itemKeys.length; ik++) {
                    if (itemKeys[ik] !== "text" && itemKeys[ik] !== "type") {
                        onlyTypeAndText = false;
                        break;
                    }
                }
            }
            if (onlyTypeAndText) {
                parts.push(item.text);
            } else {
                parts.push(stringifyScanValue(item));
            }
        }
        return parts.join(" ");
    }
    if (typeof val === "object") {
        try {
            return JSON.stringify(val);
        } catch (e) {
            return String(val);
        }
    }
    return String(val);
}

function sanitizeSseEventName(rawEvt) {
    if (typeof rawEvt !== "string") {
        return "";
    }
    var cleaned = rawEvt.replace(/[\r\n]/g, "").trim();
    return /^[A-Za-z0-9._-]{1,64}$/.test(cleaned) ? cleaned : "";
}
var SAFE_SSE_META_ID_RE = /^[A-Za-z0-9._:/@-]{1,128}$/;
var SAFE_SSE_THOUGHT_SIG_RE = /^[A-Za-z0-9+/=._:-]{1,4096}$/;
function sanitizeSseId(rawVal, replaceFrom, replaceTo, fallbackPrefix, extraScans) {
    if (typeof rawVal === "string") {
        var s = rawVal.trim();
        if (replaceFrom && replaceTo) {
            s = s.replace(replaceFrom, replaceTo);
        }
        if (SAFE_SSE_META_ID_RE.test(s)) {
            return s;
        }
        if (s && extraScans) {
            extraScans.push(s);
        }
    } else if (rawVal !== undefined && rawVal !== null && extraScans) {
        var rawIdStr = stringifyScanValue(rawVal);
        if (rawIdStr) {
            extraScans.push(rawIdStr);
        }
    }
    return fallbackPrefix + Math.random().toString(36).substring(2, 12);
}
function sanitizeSseModelName(rawVal, fallbackModel, extraScans) {
    if (typeof rawVal === "string") {
        var s = rawVal.trim();
        if (SAFE_SSE_META_ID_RE.test(s)) {
            return s;
        }
        if (s && extraScans) {
            extraScans.push(s);
        }
    } else if (rawVal !== undefined && rawVal !== null && extraScans) {
        var rawModStr = stringifyScanValue(rawVal);
        if (rawModStr) {
            extraScans.push(rawModStr);
        }
    }
    return fallbackModel;
}
function isValidNonNegativeTokenCount(v) {
    return typeof v === "number" && isFinite(v) && v >= 0;
}
function parseSafeTokenInt(rawVal, fallbackNum) {
    var n = parseInt(rawVal, 10);
    if (!isNaN(n) && isFinite(n) && n >= 0) {
        return n;
    }
    return isValidNonNegativeTokenCount(fallbackNum) ? Math.floor(fallbackNum) : 0;
}
function normalizeSseMime(rawMime) {
    if (typeof rawMime !== "string") {
        return "";
    }
    var lm = rawMime.trim().toLowerCase();
    var semi = lm.indexOf(";");
    if (semi !== -1) {
        lm = lm.substring(0, semi).trim();
    }
    return lm;
}
function isTextSseMime(rawMime) {
    var lm = normalizeSseMime(rawMime);
    if (!lm) {
        return true;
    }
    return lm.indexOf("text/") === 0 ||
        lm === "application/json" ||
        lm === "application/xml" ||
        lm === "application/javascript" ||
        lm === "application/x-yaml" ||
        lm === "application/yaml" ||
        lm === "application/csv" ||
        lm.slice(-5) === "+json" ||
        lm.slice(-4) === "+xml";
}
var B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
function decodeUtf8Bytes(bytes) {
    var out = [];
    var i = 0;
    var n = bytes.length;
    while (i < n) {
        var b0 = bytes[i++];
        if (b0 < 0x80) {
            out.push(String.fromCharCode(b0));
        } else if ((b0 & 0xE0) === 0xC0 && i < n) {
            var b1 = bytes[i++];
            if ((b1 & 0xC0) === 0x80) {
                var cp2 = ((b0 & 0x1F) << 6) | (b1 & 0x3F);
                out.push(cp2 >= 0x80 ? String.fromCharCode(cp2) : "\uFFFD");
            } else {
                out.push("\uFFFD");
            }
        } else if ((b0 & 0xF0) === 0xE0 && i + 1 < n) {
            var b1b = bytes[i++];
            var b2 = bytes[i++];
            if ((b1b & 0xC0) === 0x80 && (b2 & 0xC0) === 0x80) {
                var cp3 = ((b0 & 0x0F) << 12) | ((b1b & 0x3F) << 6) | (b2 & 0x3F);
                out.push((cp3 >= 0x800 && (cp3 < 0xD800 || cp3 > 0xDFFF)) ? String.fromCharCode(cp3) : "\uFFFD");
            } else {
                out.push("\uFFFD");
            }
        } else if ((b0 & 0xF8) === 0xF0 && i + 2 < n) {
            var b1c = bytes[i++];
            var b2c = bytes[i++];
            var b3 = bytes[i++];
            if ((b1c & 0xC0) === 0x80 && (b2c & 0xC0) === 0x80 && (b3 & 0xC0) === 0x80) {
                var cp4 = ((b0 & 0x07) << 18) | ((b1c & 0x3F) << 12) | ((b2c & 0x3F) << 6) | (b3 & 0x3F);
                if (cp4 >= 0x10000 && cp4 <= 0x10FFFF) {
                    var u = cp4 - 0x10000;
                    out.push(String.fromCharCode(0xD800 + (u >> 10), 0xDC00 + (u & 0x3FF)));
                } else {
                    out.push("\uFFFD");
                }
            } else {
                out.push("\uFFFD");
            }
        } else {
            out.push("\uFFFD");
        }
    }
    return out.join("");
}
function decodeBase64TextIfTextMime(rawB64, rawMime) {
    if (typeof rawB64 !== "string" || !rawB64 || !isTextSseMime(rawMime)) {
        return "";
    }
    var clean = rawB64.replace(/[\r\n\t ]+/g, "").replace(/-/g, "+").replace(/_/g, "/");
    if (!clean) {
        return "";
    }
    if (clean.length > 49152) {
        clean = clean.substring(0, 49152);
    }
    var rem = clean.length % 4;
    if (rem === 2) {
        clean += "==";
    } else if (rem === 3) {
        clean += "=";
    } else if (rem === 1) {
        return normalizeSseMime(rawMime) ? clean : "";
    }
    var bytes = [];
    for (var bi = 0; bi < clean.length; bi += 4) {
        var c1 = B64_ALPHABET.indexOf(clean.charAt(bi));
        var c2 = B64_ALPHABET.indexOf(clean.charAt(bi + 1));
        var ch3 = clean.charAt(bi + 2);
        var ch4 = clean.charAt(bi + 3);
        var c3 = ch3 === "=" ? 0 : B64_ALPHABET.indexOf(ch3);
        var c4 = ch4 === "=" ? 0 : B64_ALPHABET.indexOf(ch4);
        if (c1 < 0 || c2 < 0 || c3 < 0 || c4 < 0) {
            return normalizeSseMime(rawMime) ? clean : "";
        }
        var triple = (c1 << 18) | (c2 << 12) | (c3 << 6) | c4;
        bytes.push((triple >> 16) & 255);
        if (ch3 !== "=") {
            bytes.push((triple >> 8) & 255);
        }
        if (ch4 !== "=") {
            bytes.push(triple & 255);
        }
    }
    var decoded = decodeUtf8Bytes(bytes);
    if (normalizeSseMime(rawMime)) {
        return decoded;
    }
    return decoded.replace(/[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]+/g, " ").trim();
}
function sanitizeSseThoughtSig(rawSig, extraScans) {
    if (rawSig === undefined || rawSig === null || rawSig === "") {
        return "";
    }
    var sigStr = stringifyScanValue(rawSig);
    if (sigStr && extraScans) {
        extraScans.push(sigStr);
    }
    if (typeof rawSig === "string" && SAFE_SSE_THOUGHT_SIG_RE.test(rawSig)) {
        return rawSig;
    }
    return "";
}
function scanGeminiPart(np, nativeTxtArr, nativeToolArr) {
    if (!np || typeof np !== "object") {
        if (np !== undefined && np !== null) {
            var rawNpScan = stringifyScanValue(np);
            if (rawNpScan) {
                nativeToolArr.push(rawNpScan);
            }
        }
        return;
    }
    if (np.text !== undefined && np.text !== null) {
        var npTxt = stringifyScanValue(np.text);
        if (npTxt) {
            nativeTxtArr.push(npTxt);
        }
    }
    var fcKeys = ["functionCall", "function_call"];
    for (var fci = 0; fci < fcKeys.length; fci++) {
        var fcObj = np[fcKeys[fci]];
        if (fcObj && typeof fcObj === "object") {
            var fcNameScan = (fcObj.name !== undefined && fcObj.name !== null) ? stringifyScanValue(fcObj.name) : "tool";
            nativeToolArr.push((fcNameScan || "tool") + ": " + JSON.stringify(fcObj.args || {}));
            if (fcObj.partialArgs !== undefined && fcObj.partialArgs !== null) {
                nativeToolArr.push(stringifyScanValue(fcObj.partialArgs));
            }
            if (fcObj.partial_args !== undefined && fcObj.partial_args !== null) {
                nativeToolArr.push(stringifyScanValue(fcObj.partial_args));
            }
        }
    }
    var frKeys = ["functionResponse", "function_response"];
    for (var fri = 0; fri < frKeys.length; fri++) {
        var frObj = np[frKeys[fri]];
        if (frObj !== undefined && frObj !== null) {
            var frNameScan = (frObj && frObj.name !== undefined && frObj.name !== null) ? stringifyScanValue(frObj.name) : "tool_response";
            nativeToolArr.push((frNameScan || "tool_response") + ": " + stringifyScanValue(frObj));
        }
    }
    var ecKeys = ["executableCode", "executable_code"];
    for (var eci = 0; eci < ecKeys.length; eci++) {
        var ecObj = np[ecKeys[eci]];
        if (ecObj && ecObj.code !== undefined && ecObj.code !== null) {
            var ecScan = stringifyScanValue(ecObj.code);
            if (ecScan) {
                nativeToolArr.push(ecScan);
            }
        }
    }
    var cerKeys = ["codeExecutionResult", "code_execution_result"];
    for (var ceri = 0; ceri < cerKeys.length; ceri++) {
        var cerObj = np[cerKeys[ceri]];
        if (cerObj && cerObj.output !== undefined && cerObj.output !== null) {
            var cerScan = stringifyScanValue(cerObj.output);
            if (cerScan) {
                nativeToolArr.push(cerScan);
            }
        }
    }
    var fdKeys = ["fileData", "file_data"];
    for (var fdi = 0; fdi < fdKeys.length; fdi++) {
        var fdObj = np[fdKeys[fdi]];
        if (fdObj !== undefined && fdObj !== null) {
            var fdScan = stringifyScanValue(fdObj);
            if (fdScan) {
                nativeToolArr.push(fdScan);
            }
        }
    }
    var idKeys = ["inlineData", "inline_data"];
    for (var idi = 0; idi < idKeys.length; idi++) {
        var idObj = np[idKeys[idi]];
        if (idObj && typeof idObj === "object") {
            var idMime = idObj.mimeType || idObj.mime_type || "";
            var idDecoded = decodeBase64TextIfTextMime(idObj.data, idMime);
            if (idDecoded) {
                nativeToolArr.push(idDecoded);
            } else if (idMime) {
                nativeToolArr.push(stringifyScanValue(idMime));
            }
        }
    }
    if (np.thoughtSignature !== undefined && np.thoughtSignature !== null) {
        sanitizeSseThoughtSig(np.thoughtSignature, nativeToolArr);
    }
    if (np.thought_signature !== undefined && np.thought_signature !== null) {
        sanitizeSseThoughtSig(np.thought_signature, nativeToolArr);
    }
}
function scanOpenAiMessageOrDelta(obj, textArr, tcArr) {
    if (!obj || typeof obj !== "object") {
        return;
    }
    if (obj.content !== undefined && obj.content !== null) {
        var cScan = stringifyScanValue(obj.content);
        if (cScan) {
            textArr.push(cScan);
        }
    }
    if (obj.reasoning_content !== undefined && obj.reasoning_content !== null) {
        var rcScan = stringifyScanValue(obj.reasoning_content);
        if (rcScan) {
            textArr.push(rcScan);
        }
    }
    if (obj.reasoning !== undefined && obj.reasoning !== null) {
        var rScan = stringifyScanValue(obj.reasoning);
        if (rScan) {
            textArr.push(rScan);
        }
    }
    if (obj.refusal !== undefined && obj.refusal !== null) {
        var refScan = stringifyScanValue(obj.refusal);
        if (refScan) {
            textArr.push(refScan);
        }
    }
    if (obj.audio) {
        if (obj.audio.transcript !== undefined && obj.audio.transcript !== null) {
            var audScan = stringifyScanValue(obj.audio.transcript);
            if (audScan) {
                textArr.push(audScan);
            }
        }
        if (obj.audio.data !== undefined && obj.audio.data !== null) {
            var audDataStr = stringifyScanValue(obj.audio.data);
            if (audDataStr) {
                textArr.push(audDataStr);
            }
        }
    }
    if (obj.annotations !== undefined && obj.annotations !== null) {
        var annScan = stringifyScanValue(obj.annotations);
        if (annScan) {
            tcArr.push(" " + annScan);
        }
    }
    if (obj.reasoning_details !== undefined && obj.reasoning_details !== null) {
        var rdScan = stringifyScanValue(obj.reasoning_details);
        if (rdScan) {
            tcArr.push(" " + rdScan);
        }
    }
    if (obj.function_call) {
        if (obj.function_call.name) {
            tcArr.push(" " + stringifyScanValue(obj.function_call.name) + ": ");
        }
        if (obj.function_call.arguments !== undefined && obj.function_call.arguments !== null) {
            tcArr.push(stringifyScanValue(obj.function_call.arguments));
        }
    }
    if (Array.isArray(obj.tool_calls)) {
        for (var ntcIdx = 0; ntcIdx < obj.tool_calls.length; ntcIdx++) {
            var ntc = obj.tool_calls[ntcIdx];
            if (ntc && ntc.function) {
                if (ntc.function.name) {
                    tcArr.push(" " + stringifyScanValue(ntc.function.name) + ": ");
                }
                if (ntc.function.arguments !== undefined && ntc.function.arguments !== null) {
                    tcArr.push(stringifyScanValue(ntc.function.arguments));
                }
            }
            if (ntc && ntc.custom !== undefined && ntc.custom !== null) {
                var custScan = stringifyScanValue(ntc.custom);
                if (custScan) {
                    tcArr.push(" " + custScan);
                }
            }
        }
    }
}
function scanClaudeContentBlock(cb, textArr, toolArr) {
    if (!cb || typeof cb !== "object") {
        return;
    }
    if (cb.type === "tool_use" || cb.type === "server_tool_use" || cb.type === "mcp_tool_use") {
        var tScan = " " + (cb.name ? stringifyScanValue(cb.name) : "tool") + ": ";
        if (cb.input !== undefined && cb.input !== null && typeof cb.input === "object" && Object.keys(cb.input).length > 0) {
            tScan += JSON.stringify(cb.input);
        } else if (typeof cb.input === "string" && cb.input) {
            tScan += cb.input;
        }
        toolArr.push(tScan);
    }
    if (cb.text !== undefined && cb.text !== null) {
        var txtScan = stringifyScanValue(cb.text);
        if (txtScan) {
            textArr.push(txtScan);
        }
    }
    if (cb.thinking !== undefined && cb.thinking !== null) {
        var thkScan = stringifyScanValue(cb.thinking);
        if (thkScan) {
            textArr.push(thkScan);
        }
    }
    if (cb.content !== undefined && cb.content !== null) {
        var cntScan = stringifyScanValue(cb.content);
        if (cntScan) {
            toolArr.push(cntScan);
        }
    }
    if (cb.citation !== undefined && cb.citation !== null) {
        var citScan = stringifyScanValue(cb.citation);
        if (citScan) {
            toolArr.push(citScan);
        }
    }
    if (cb.citations !== undefined && cb.citations !== null) {
        var citsScan = stringifyScanValue(cb.citations);
        if (citsScan) {
            toolArr.push(citsScan);
        }
    }
    if (cb.data !== undefined && cb.data !== null) {
        var cbDataScan = stringifyScanValue(cb.data);
        if (cbDataScan) {
            toolArr.push(cbDataScan);
        }
    }
}
var targetName = getVar("route.target") || getVar("target.name") || getVar("route_target");
var routeFormat = getVar("route_format") || "";
var bufferSize = parseInt(getVar("buffer_size") || "0", 10);
if (!bufferSize || isNaN(bufferSize)) {
    bufferSize = parseInt(getVar("propertyset.extract_expressions.buffer_size") || "10", 10) || 10;
    setVar("buffer_size", String(bufferSize));
    remVar("raw_client_payload");
}

// Clear per-chunk export variables only if they were populated on the previous chunk
if (getVar("usage_total_tokens") !== null) {
    remVar("usage_prompt_tokens");
    remVar("usage_completion_tokens");
    remVar("usage_total_tokens");
    remVar("tx_cost_usd");
    remVar("tx_cost_micro_usd");
    remVar("primary_quota_usage");
    remVar("secondary_quota_usage");
    remVar("perUnitPriceMultiplier");
}
if (getVar("buff_ready") === "true") {
    remVar("buff_ready");
    remVar("response_partial");
}
if (getVar("release_concurrency_slot") === "true") {
    remVar("release_concurrency_slot");
}

var chunkAccumPrimaryQuota = 0;
var chunkAccumSecondaryQuota = 0;

function emitStreamTokenVariables(uncachedIn, cacheRead, cacheWrite, outTokens, thinkingTokens, isCheckpointOnly, upstreamTotal) {
    uncachedIn = Math.max(0, Number(uncachedIn) || 0);
    cacheRead = Math.max(0, Number(cacheRead) || 0);
    cacheWrite = Math.max(0, Number(cacheWrite) || 0);
    outTokens = Math.max(0, Number(outTokens) || 0);
    thinkingTokens = Math.max(0, Number(thinkingTokens) || 0);
    var totalIn = uncachedIn + cacheRead + cacheWrite;
    var totalT = Math.max(totalIn + outTokens, Math.max(0, Number(upstreamTotal) || 0));
    if (totalT > 0) {
        var rawModel = getVar("model");
        var totalInStr = String(totalIn);
        var uncachedInStr = String(uncachedIn);
        var cacheReadStr = String(cacheRead);
        var cacheWriteStr = String(cacheWrite);
        var thinkingStr = String(thinkingTokens);
        var outTokensStr = String(outTokens);
        var totalTStr = totalT.toFixed(0);
        setVar("prompt_tokens", totalInStr);
        setVar("usage_prompt_tokens", totalInStr);
        setVar("uncached_prompt_tokens", uncachedInStr);
        setVar("usage_uncached_prompt_tokens", uncachedInStr);
        setVar("cache_read_tokens", cacheReadStr);
        setVar("usage_cache_read_tokens", cacheReadStr);
        setVar("cache_write_tokens", cacheWriteStr);
        setVar("usage_cache_write_tokens", cacheWriteStr);
        setVar("thinking_tokens", thinkingStr);
        setVar("usage_thinking_tokens", thinkingStr);
        setVar("completion_tokens", outTokensStr);
        setVar("usage_completion_tokens", outTokensStr);
        setVar("usage_total_tokens", totalTStr);
        if (isCheckpointOnly) {
            setVar("stream_prompt_checkpointed", "true");
        } else {
            setVar("stream_tokens_already_counted", "true");
        }

        // Inline Monetization & Virtual USD Spend Wallet Calculation (keeps EventFlow <= 5 policies)
        var model = rawModel || "default";
        var isDefaultModel = (model === "default");
        var bareModel = model.indexOf("/") !== -1 ? model.split("/").slice(1).join("/") : model;
        var hasBarePrefix = (bareModel !== model && bareModel !== "default");

        var inputRateStr = getVar("propertyset.monetization_rates." + model + ".input_rate_per_m") ||
                           getVar("propertyset.monetization_rates." + model + ".input_rate") ||
                           (hasBarePrefix ? (getVar("propertyset.monetization_rates." + bareModel + ".input_rate_per_m") ||
                                             getVar("propertyset.monetization_rates." + bareModel + ".input_rate")) : null) ||
                           (!isDefaultModel ? (getVar("propertyset.monetization_rates.default.input_rate_per_m") ||
                                               getVar("propertyset.monetization_rates.default.input_rate")) : null) ||
                           "0.10";

        var outputRateStr = getVar("propertyset.monetization_rates." + model + ".output_rate_per_m") ||
                            getVar("propertyset.monetization_rates." + model + ".output_rate") ||
                            (hasBarePrefix ? (getVar("propertyset.monetization_rates." + bareModel + ".output_rate_per_m") ||
                                              getVar("propertyset.monetization_rates." + bareModel + ".output_rate")) : null) ||
                            (!isDefaultModel ? (getVar("propertyset.monetization_rates.default.output_rate_per_m") ||
                                                getVar("propertyset.monetization_rates.default.output_rate")) : null) ||
                            "0.40";

        var inputRate = parseCleanRate(inputRateStr, 0.10, false);
        var outputRate = parseCleanRate(outputRateStr, 0.40, false);

        var cacheReadRate = inputRate;
        if (cacheRead > 0) {
            var cacheReadRateStr = getVar("propertyset.monetization_rates." + model + ".cache_read_rate_per_m") ||
                                   getVar("propertyset.monetization_rates." + model + ".cache_read_rate") ||
                                   (hasBarePrefix ? (getVar("propertyset.monetization_rates." + bareModel + ".cache_read_rate_per_m") ||
                                                     getVar("propertyset.monetization_rates." + bareModel + ".cache_read_rate")) : null) ||
                                   (!isDefaultModel ? (getVar("propertyset.monetization_rates.default.cache_read_rate_per_m") ||
                                                       getVar("propertyset.monetization_rates.default.cache_read_rate")) : null);
            if (cacheReadRateStr !== null && cacheReadRateStr !== undefined && cacheReadRateStr !== "") {
                cacheReadRate = parseCleanRate(cacheReadRateStr, inputRate, false);
            }
        }

        var cacheWriteRate = inputRate;
        if (cacheWrite > 0) {
            var cacheWriteRateStr = getVar("propertyset.monetization_rates." + model + ".cache_write_rate_per_m") ||
                                    getVar("propertyset.monetization_rates." + model + ".cache_write_rate") ||
                                    (hasBarePrefix ? (getVar("propertyset.monetization_rates." + bareModel + ".cache_write_rate_per_m") ||
                                                      getVar("propertyset.monetization_rates." + bareModel + ".cache_write_rate")) : null) ||
                                    (!isDefaultModel ? (getVar("propertyset.monetization_rates.default.cache_write_rate_per_m") ||
                                                        getVar("propertyset.monetization_rates.default.cache_write_rate")) : null);
            if (cacheWriteRateStr !== null && cacheWriteRateStr !== undefined && cacheWriteRateStr !== "") {
                cacheWriteRate = parseCleanRate(cacheWriteRateStr, inputRate, false);
            }
        }

        var markupStr = getVar("propertyset.monetization_rates." + model + ".markup") ||
                        (hasBarePrefix ? getVar("propertyset.monetization_rates." + bareModel + ".markup") : null) ||
                        getVar("propertyset.monetization_rates.platform.markup_multiplier") ||
                        (!isDefaultModel ? getVar("propertyset.monetization_rates.default.markup") : null) ||
                        "1.0";
        var markupMultiplier = parseCleanRate(markupStr, 1.0, true);

        var currency = getVar("propertyset.monetization_rates.platform.currency") ||
                       getVar("propertyset.monetization_rates.default.currency") ||
                       "USD";

        var uncachedPromptCost = (uncachedIn / 1000000.0) * inputRate * markupMultiplier;
        var cacheReadCost = (cacheRead / 1000000.0) * cacheReadRate * markupMultiplier;
        var cacheWriteCost = (cacheWrite / 1000000.0) * cacheWriteRate * markupMultiplier;
        var promptCost = uncachedPromptCost + cacheReadCost + cacheWriteCost;
        var completionCost = (outTokens / 1000000.0) * outputRate * markupMultiplier;
        var judgeTotalT = parseInt(getVar("judge_total_tokens") || "0", 10);
        if (isNaN(judgeTotalT) || judgeTotalT < 0) judgeTotalT = 0;
        var judgeCost = judgeTotalT > 0 ? computeJudgeStreamCost(markupMultiplier) : 0.0;
        var totalCost = promptCost + completionCost + judgeCost;
        var totalCostStr = totalCost.toFixed(6);
        var totalCostMicro = totalCost > 0 ? Math.max(1, Math.round(totalCost * 1000000)) : 0;
        var totalCostMicroStr = totalCostMicro.toFixed(0);
        var billedTotalT = totalT + judgeTotalT;

        var primaryQuotaMode = getVar("primary_quota_mode") || "tokens";
        var secondaryQuotaMode = getVar("secondary_quota_mode") || "tokens";
        var rawPrimaryUsage = primaryQuotaMode === "usd" ? totalCostMicro : billedTotalT;
        var rawSecondaryUsage = secondaryQuotaMode === "usd" ? totalCostMicro : billedTotalT;
        var prevPrimary = parseInt(getVar("billed_primary_quota") || "0", 10);
        var prevSecondary = parseInt(getVar("billed_secondary_quota") || "0", 10);
        var deltaPrimary = prevPrimary > 0 ? Math.max(0, rawPrimaryUsage - prevPrimary) : rawPrimaryUsage;
        var deltaSecondary = prevSecondary > 0 ? Math.max(0, rawSecondaryUsage - prevSecondary) : rawSecondaryUsage;
        chunkAccumPrimaryQuota += deltaPrimary;
        chunkAccumSecondaryQuota += deltaSecondary;

        setVar("tx_cost_usd", totalCostStr);
        setVar("tx_cost_micro_usd", totalCostMicroStr);
        setVar("tx_prompt_cost_usd", promptCost.toFixed(6));
        setVar("tx_uncached_prompt_cost_usd", uncachedPromptCost.toFixed(6));
        setVar("tx_cache_read_cost_usd", cacheReadCost.toFixed(6));
        setVar("tx_cache_write_cost_usd", cacheWriteCost.toFixed(6));
        setVar("tx_completion_cost_usd", completionCost.toFixed(6));
        setVar("tx_currency", currency);
        setVar("primary_quota_usage", chunkAccumPrimaryQuota.toFixed(0));
        setVar("secondary_quota_usage", chunkAccumSecondaryQuota.toFixed(0));
        setVar("billed_primary_quota", Math.max(prevPrimary, rawPrimaryUsage).toFixed(0));
        setVar("billed_secondary_quota", Math.max(prevSecondary, rawSecondaryUsage).toFixed(0));

        setVar("perUnitPriceMultiplier", totalCostStr);
        setVar("currency", currency);
        setVar("transactionSuccess", "true");
        setVar("mint.tx_cost", totalCostStr);
        setVar("mint.tx_volume", billedTotalT.toFixed(0));
        setVar("mint.tx_currency", currency);
    }
}

function parseCleanRate(rawStr, fallbackVal, minExclusive) {
    if (rawStr === null || rawStr === undefined) return fallbackVal;
    var v = parseFloat(String(rawStr).trim().replace(/^\$/, "").trim());
    if (isNaN(v) || !isFinite(v) || (minExclusive ? v <= 0 : v < 0)) return fallbackVal;
    return v;
}

function normalizeOaiStreamOut(inT, outT, reasoningT, totalT) {
    if (reasoningT <= 0) return outT;
    if (totalT > 0 && totalT >= (inT + outT + reasoningT)) return outT + reasoningT;
    return Math.max(outT, reasoningT);
}

function computeJudgeStreamCost(defaultMarkup) {
    var jm = getVar("judge_model") || "gemini-3.5-flash-lite";
    var bareJm = jm.indexOf("/") !== -1 ? jm.split("/").slice(1).join("/") : jm;
    var hasBare = (bareJm !== jm && bareJm !== "default");
    var jInStr = getVar("propertyset.monetization_rates." + jm + ".input_rate_per_m") ||
                 getVar("propertyset.monetization_rates." + jm + ".input_rate") ||
                 (hasBare ? (getVar("propertyset.monetization_rates." + bareJm + ".input_rate_per_m") ||
                             getVar("propertyset.monetization_rates." + bareJm + ".input_rate")) : null) ||
                 getVar("propertyset.monetization_rates.default.input_rate_per_m") ||
                 getVar("propertyset.monetization_rates.default.input_rate") || "0.10";
    var jOutStr = getVar("propertyset.monetization_rates." + jm + ".output_rate_per_m") ||
                  getVar("propertyset.monetization_rates." + jm + ".output_rate") ||
                  (hasBare ? (getVar("propertyset.monetization_rates." + bareJm + ".output_rate_per_m") ||
                              getVar("propertyset.monetization_rates." + bareJm + ".output_rate")) : null) ||
                  getVar("propertyset.monetization_rates.default.output_rate_per_m") ||
                  getVar("propertyset.monetization_rates.default.output_rate") || "0.40";
    var jInRate = parseCleanRate(jInStr, 0.10, false);
    var jOutRate = parseCleanRate(jOutStr, 0.40, false);
    var jUncached = parseInt(getVar("judge_uncached_prompt_tokens") || getVar("judge_prompt_tokens") || "0", 10) || 0;
    var jCached = parseInt(getVar("judge_cache_read_tokens") || "0", 10) || 0;
    var jOut = parseInt(getVar("judge_completion_tokens") || "0", 10) || 0;
    var jCost = (((jUncached + jCached) / 1000000.0) * jInRate + (jOut / 1000000.0) * jOutRate) * defaultMarkup;
    setVar("tx_judge_cost_usd", jCost.toFixed(6));
    return jCost;
}

function appendBoundedScan(base, extra) {
    if (!extra) return base;
    if (base.length >= 32768) return base;
    var sep = (base.length > 0 && base.charAt(base.length - 1) !== " " && extra.charAt(0) !== " ") ? "" : "";
    var rem = 32768 - base.length - sep.length;
    if (rem <= 0) return base;
    return base + sep + (extra.length <= rem ? extra : extra.substring(0, rem));
}

function updateArmorBuffer(scanDelta, forceFlush) {
    if (getVar("model_armor_response_enabled") === "false") {
        return;
    }
    var hasDelta = Boolean(scanDelta && scanDelta.length > 0);
    if (getVar("buff_ready") === "true") {
        if (hasDelta) {
            var curPartial = getVar("response_partial") || "";
            if (curPartial.length + scanDelta.length > 32768) {
                throw new Error("Model response exceeds Model Armor maximum scan limit (32768 chars).");
            }
            var updatedPartial = appendBoundedScan(curPartial, scanDelta);
            setVar("response_partial", updatedPartial);
            var postOverlap = updatedPartial.length > 200 ? updatedPartial.substring(updatedPartial.length - 200) : updatedPartial;
            setVar("tmp_buffer_pre", postOverlap);
        }
        setVar("tmp_buffer_has_new", "false");
        return;
    }
    var prevBuf = getVar("tmp_buffer_pre") || "";
    if (hasDelta) {
        if (prevBuf.length + scanDelta.length > 32768) {
            throw new Error("Model response exceeds Model Armor maximum scan limit (32768 chars).");
        }
        setVar("tmp_buffer_has_new", "true");
    }
    var hasNew = hasDelta || (getVar("tmp_buffer_has_new") === "true");
    var newBuf = hasDelta ? appendBoundedScan(prevBuf, scanDelta) : prevBuf;
    var idx = parseInt(getVar("response.event.current.count") || "0", 10);

    if (((idx > 0 && idx % bufferSize === 0) || newBuf.length >= 8192 || forceFlush) && newBuf.length > 0 && hasNew) {
        setVar("response_partial", newBuf);
        setVar("buff_ready", "true");
        var overlap = newBuf.length > 200 ? newBuf.substring(newBuf.length - 200) : newBuf;
        setVar("tmp_buffer_pre", overlap);
        setVar("tmp_buffer_has_new", "false");
    } else {
        setVar("buff_ready", "false");
        setVar("tmp_buffer_pre", newBuf);
    }
}

function recordStreamOutChars(charCount) {
    if (charCount > 0 && getVar("stream_tokens_already_counted") !== "true") {
        var prev = parseInt(getVar("stream_out_chars") || "0", 10);
        setVar("stream_out_chars", String(prev + charCount));
    }
}

function isSafetyStopHint(hint) {
    return hint === "SAFETY" || hint === "RECITATION" || hint === "BLOCKLIST" ||
           hint === "PROHIBITED_CONTENT" || hint === "SPII" || hint === "IMAGE_SAFETY" ||
           hint === "MODEL_ARMOR" || hint === "content_filter" || hint === "refusal";
}

function buildOpenAiStreamUsageObj(uncachedIn, cacheRead, cacheWrite, compTokens, thinkingTokens) {
    var totalPrompt = uncachedIn + cacheRead + cacheWrite;
    var usageObj = {
        prompt_tokens: totalPrompt,
        completion_tokens: compTokens,
        total_tokens: totalPrompt + compTokens
    };
    if (cacheRead > 0) {
        usageObj.prompt_tokens_details = { cached_tokens: cacheRead };
    }
    if (thinkingTokens > 0) {
        usageObj.completion_tokens_details = { reasoning_tokens: thinkingTokens };
    }
    return usageObj;
}

function getOpenToolState() {
    var mapObj = {};
    var orderArr = [];
    var rawMap = getVar("open_tool_blocks_map");
    var rawOrder = getVar("open_tool_order");
    if (rawMap) {
        try {
            var parsed = JSON.parse(rawMap);
            if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
                mapObj = parsed;
            }
        } catch (ignoreErr) {}
    }
    if (rawOrder) {
        var parts = rawOrder.split(",");
        for (var i = 0; i < parts.length; i++) {
            if (parts[i]) {
                orderArr.push(parts[i]);
            }
        }
    }
    return { map: mapObj, order: orderArr };
}

function saveOpenToolState(toolState) {
    if (toolState.order.length === 0) {
        remVar("open_tool_blocks_map");
        remVar("open_tool_order");
        remVar("open_tool_block_idx");
    } else {
        setVar("open_tool_blocks_map", JSON.stringify(toolState.map));
        setVar("open_tool_order", toolState.order.join(","));
        var lastKey = toolState.order[toolState.order.length - 1];
        setVar("open_tool_block_idx", String(toolState.map[lastKey]));
    }
}

function closeAllOpenClaudeToolBlocks(chunks) {
    var toolState = getOpenToolState();
    if (toolState.order.length > 0) {
        for (var i = 0; i < toolState.order.length; i++) {
            var k = toolState.order[i];
            if (Object.prototype.hasOwnProperty.call(toolState.map, k)) {
                chunks.push("event: content_block_stop\ndata: " + JSON.stringify({
                    "type": "content_block_stop",
                    "index": parseInt(toolState.map[k], 10)
                }));
            }
        }
        remVar("open_tool_blocks_map");
        remVar("open_tool_order");
        remVar("open_tool_block_idx");
        return true;
    }
    var legacyToolIdx = getVar("open_tool_block_idx");
    if (legacyToolIdx) {
        chunks.push("event: content_block_stop\ndata: " + JSON.stringify({
            "type": "content_block_stop",
            "index": parseInt(legacyToolIdx, 10)
        }));
        remVar("open_tool_block_idx");
        return true;
    }
    return false;
}

function buildDeferredClaudeStopChunks(stopReasonHint, uncachedIn, cacheRead, outTokens) {
    var chunks = [];
    closeOpenClaudeThinkingAndTextBlocks(chunks);
    var hadOpenToolIdx = closeAllOpenClaudeToolBlocks(chunks);
    if (getVar("next_claude_block_idx") === null && !hadOpenToolIdx) {
        chunks.push("event: content_block_start\ndata: " + JSON.stringify({
            "type": "content_block_start",
            "index": 0,
            "content_block": { "type": "text", "text": "" }
        }));
        chunks.push("event: content_block_stop\ndata: " + JSON.stringify({ "type": "content_block_stop", "index": 0 }));
        setVar("next_claude_block_idx", "1");
    }

    var prevStreamToolCount = parseInt(getVar("stream_tool_count") || "0", 10);
    var stopReasonMapped = "end_turn";
    if (stopReasonHint === "tool_use" || stopReasonHint === "tool_calls" || prevStreamToolCount > 0 || hadOpenToolIdx) {
        stopReasonMapped = "tool_use";
    } else if (stopReasonHint === "MAX_TOKENS" || stopReasonHint === "length") {
        stopReasonMapped = "max_tokens";
    } else if (isSafetyStopHint(stopReasonHint)) {
        stopReasonMapped = "refusal";
    }

    chunks.push("event: message_delta\ndata: " + JSON.stringify({
        "type": "message_delta",
        "delta": {
            "stop_reason": stopReasonMapped,
            "stop_sequence": null
        },
        "usage": {
            "input_tokens": uncachedIn,
            "cache_read_input_tokens": cacheRead,
            "cache_creation_input_tokens": 0,
            "output_tokens": outTokens
        }
    }));
    chunks.push("event: message_stop\ndata: " + JSON.stringify({ "type": "message_stop" }));
    return chunks;
}

function handleNativeGeminiFrame(parsedEvent, eventStr, tokensAlreadyCounted, frameState) {
    var eventText = "";
    var toolScanText = "";
    var isFinished = false;
    if (parsedEvent.usageMetadata) {
        var baseInT = parsedEvent.usageMetadata.promptTokenCount || 0;
        var toolUseInT = parsedEvent.usageMetadata.toolUsePromptTokenCount || 0;
        var inT = baseInT + toolUseInT;
        var cachedT = parsedEvent.usageMetadata.cachedContentTokenCount || 0;
        var outT = parsedEvent.usageMetadata.candidatesTokenCount || 0;
        var thoughtsT = parsedEvent.usageMetadata.thoughtsTokenCount || 0;
        var totalMetaT = parsedEvent.usageMetadata.totalTokenCount || 0;
        if (inT > 0 || outT > 0 || cachedT > 0 || thoughtsT > 0 || totalMetaT > 0) {
            setVar("saved_stream_prompt_tokens", String(inT));
            setVar("saved_stream_cached_tokens", String(cachedT));
            setVar("saved_stream_completion_tokens", String(outT));
            setVar("saved_stream_thinking_tokens", String(thoughtsT));
            if (totalMetaT > 0) {
                setVar("saved_stream_upstream_total_tokens", String(totalMetaT));
            }
        }
    }

    var candidates = Array.isArray(parsedEvent.candidates) ? parsedEvent.candidates : [];
    var isTrailingUsageOnly = Boolean(candidates.length === 0 && parsedEvent.usageMetadata);
    var nativeTxtArr = [];
    var nativeToolArr = [];
    var finishReason = null;
    for (var cIdx = 0; cIdx < candidates.length; cIdx++) {
        var candidate = candidates[cIdx];
        if (!candidate) {
            continue;
        }
        if (candidate.finishReason && !finishReason) {
            finishReason = candidate.finishReason;
        }
        var nativeParts = (candidate.content && Array.isArray(candidate.content.parts))
                          ? candidate.content.parts
                          : null;
        if (nativeParts) {
            for (var npIdx = 0; npIdx < nativeParts.length; npIdx++) {
                scanGeminiPart(nativeParts[npIdx], nativeTxtArr, nativeToolArr);
            }
        }
        var candMetaKeys = [
            "groundingMetadata", "grounding_metadata",
            "citationMetadata", "citation_metadata",
            "urlContextMetadata", "url_context_metadata",
            "logprobsResult", "logprobs_result",
            "finishMessage", "finish_message"
        ];
        for (var cmIdx = 0; cmIdx < candMetaKeys.length; cmIdx++) {
            var cmVal = candidate[candMetaKeys[cmIdx]];
            if (cmVal !== undefined && cmVal !== null) {
                var cmScan = stringifyScanValue(cmVal);
                if (cmScan) {
                    nativeToolArr.push(cmScan);
                }
            }
        }
    }
    if (parsedEvent.promptFeedback !== undefined && parsedEvent.promptFeedback !== null) {
        nativeToolArr.push(stringifyScanValue(parsedEvent.promptFeedback));
    }
    if (parsedEvent.prompt_feedback !== undefined && parsedEvent.prompt_feedback !== null) {
        nativeToolArr.push(stringifyScanValue(parsedEvent.prompt_feedback));
    }
    if (parsedEvent.error !== undefined && parsedEvent.error !== null) {
        var gemErrScan = stringifyScanValue(parsedEvent.error);
        if (gemErrScan) {
            nativeToolArr.push(gemErrScan);
        }
    }
    eventText = nativeTxtArr.join(candidates.length > 1 ? "\n" : "");
    if (nativeToolArr.length > 0) {
        toolScanText = (eventText ? " " : "") + nativeToolArr.join(" ");
    }
    recordStreamOutChars(eventText.length + toolScanText.length);
    if (finishReason || isTrailingUsageOnly) {
        isFinished = true;
    }

    updateArmorBuffer(eventText + toolScanText, isFinished);

    if (isFinished && (!tokensAlreadyCounted || isTrailingUsageOnly)) {
        var metaPromptFallback = parsedEvent.usageMetadata ? ((parsedEvent.usageMetadata.promptTokenCount || 0) + (parsedEvent.usageMetadata.toolUsePromptTokenCount || 0)) : 0;
        var promptTokens = parseInt(getVar("saved_stream_prompt_tokens") || metaPromptFallback || 0, 10);
        var geminiCachedTokens = parseInt(getVar("saved_stream_cached_tokens") || (parsedEvent.usageMetadata ? parsedEvent.usageMetadata.cachedContentTokenCount : 0) || 0, 10);
        var geminiUncachedPrompt = Math.max(0, promptTokens - geminiCachedTokens);
        var geminiCandidateTokens = parseInt(getVar("saved_stream_completion_tokens") || (parsedEvent.usageMetadata ? parsedEvent.usageMetadata.candidatesTokenCount : 0) || 0, 10);
        var geminiThinkingTokens = parseInt(getVar("saved_stream_thinking_tokens") || (parsedEvent.usageMetadata ? parsedEvent.usageMetadata.thoughtsTokenCount : 0) || 0, 10);
        var geminiUpstreamTotal = parseInt(getVar("saved_stream_upstream_total_tokens") || (parsedEvent.usageMetadata ? parsedEvent.usageMetadata.totalTokenCount : 0) || 0, 10);
        emitStreamTokenVariables(geminiUncachedPrompt, geminiCachedTokens, 0, geminiCandidateTokens + geminiThinkingTokens, geminiThinkingTokens, false, geminiUpstreamTotal);
    }
    if (frameState.hasSecondData) {
        frameState.multiFrameOut.push("data: " + eventStr);
    }
    return isFinished;
}

function handleAnthropicToOpenAiFrame(parsedEvent, modelName, tokensAlreadyCounted, frameState) {
    var anthToolStart = null;
    var anthToolJsonDelta = null;
    var anthStopReason = null;
    var finishReason = null;
    var isFinished = false;
    var eventText = "";
    var toolScanText = "";
    var metaScans = [];
    modelName = sanitizeSseModelName(modelName, "claude", metaScans);

    if (parsedEvent.type === "message_start") {
        var msgStartUsage = (parsedEvent.message && parsedEvent.message.usage) ? parsedEvent.message.usage : {};
        if (isValidNonNegativeTokenCount(msgStartUsage.input_tokens)) {
            setVar("saved_stream_uncached_prompt_tokens", String(Math.floor(msgStartUsage.input_tokens)));
        }
        if (isValidNonNegativeTokenCount(msgStartUsage.cache_read_input_tokens)) {
            setVar("saved_stream_cached_tokens", String(Math.floor(msgStartUsage.cache_read_input_tokens)));
        }
        if (isValidNonNegativeTokenCount(msgStartUsage.cache_creation_input_tokens)) {
            setVar("saved_stream_cache_write_tokens", String(Math.floor(msgStartUsage.cache_creation_input_tokens)));
        }
        if (parsedEvent.message && parsedEvent.message.id !== undefined && parsedEvent.message.id !== null) {
            setVar("stream_msg_id", sanitizeSseId(parsedEvent.message.id, "msg_", "chatcmpl-", "chatcmpl-", metaScans));
        }
    } else if (parsedEvent.type === "content_block_start") {
        if (parsedEvent.content_block && parsedEvent.content_block.type === "tool_use") {
            var rawAnthTool = parsedEvent.content_block;
            var anthStartName = (rawAnthTool.name !== undefined && rawAnthTool.name !== null)
                ? stringifyScanValue(rawAnthTool.name)
                : "tool";
            if (!anthStartName) {
                anthStartName = "tool";
            }
            sanitizeSseThoughtSig(rawAnthTool.thought_signature || rawAnthTool.thoughtSignature, metaScans);
            anthToolStart = {
                id: (rawAnthTool.id !== undefined && rawAnthTool.id !== null)
                    ? sanitizeSseId(rawAnthTool.id, null, null, "call_", metaScans)
                    : "",
                name: anthStartName
            };
            toolScanText = " " + anthStartName + ": ";
        }
    } else if (parsedEvent.type === "content_block_delta") {
        if (parsedEvent.delta) {
            if (parsedEvent.delta.type === "input_json_delta" && parsedEvent.delta.partial_json !== undefined && parsedEvent.delta.partial_json !== null) {
                anthToolJsonDelta = stringifyScanValue(parsedEvent.delta.partial_json);
                toolScanText = anthToolJsonDelta;
            } else if (parsedEvent.delta.type !== "thinking_delta" && parsedEvent.delta.text !== undefined && parsedEvent.delta.text !== null) {
                eventText = stringifyScanValue(parsedEvent.delta.text);
            }
        }
    } else if (parsedEvent.type === "message_delta") {
        if (parsedEvent.usage) {
            if (isValidNonNegativeTokenCount(parsedEvent.usage.input_tokens)) {
                setVar("saved_stream_uncached_prompt_tokens", String(Math.floor(parsedEvent.usage.input_tokens)));
            }
            if (isValidNonNegativeTokenCount(parsedEvent.usage.cache_read_input_tokens)) {
                setVar("saved_stream_cached_tokens", String(Math.floor(parsedEvent.usage.cache_read_input_tokens)));
            }
            if (isValidNonNegativeTokenCount(parsedEvent.usage.cache_creation_input_tokens)) {
                setVar("saved_stream_cache_write_tokens", String(Math.floor(parsedEvent.usage.cache_creation_input_tokens)));
            }
            if (isValidNonNegativeTokenCount(parsedEvent.usage.output_tokens)) {
                setVar("saved_stream_completion_tokens", String(Math.floor(parsedEvent.usage.output_tokens)));
            }
        }
        anthStopReason = (parsedEvent.delta && parsedEvent.delta.stop_reason) ? parsedEvent.delta.stop_reason : null;
        finishReason = anthStopReason === "tool_use" ? "tool_calls" : ((anthStopReason === "max_tokens" || anthStopReason === "model_context_window_exceeded") ? "length" : (isSafetyStopHint(anthStopReason) ? "content_filter" : "stop"));
        isFinished = true;
    } else if (parsedEvent.type === "message_stop") {
        isFinished = true;
    }
    if (metaScans.length > 0) {
        toolScanText += (toolScanText ? " " : "") + metaScans.join(" ");
    }
    recordStreamOutChars(eventText.length + toolScanText.length);

    var savedMsgId = getVar("stream_msg_id");
    var msgId = (typeof savedMsgId === "string" && SAFE_SSE_META_ID_RE.test(savedMsgId))
        ? savedMsgId
        : ("chatcmpl-" + Math.random().toString(36).substring(2, 12));
    var oaiToolIdxRaw = (anthToolStart || anthToolJsonDelta !== null || isFinished) ? getVar("oai_tool_idx") : null;
    var outputChunks = [];
    var nowSec = Math.floor(Date.now() / 1000);

    if (eventText) {
        outputChunks.push("data: " + JSON.stringify({
            id: msgId,
            object: "chat.completion.chunk",
            created: nowSec,
            model: modelName,
            choices: [{ index: 0, delta: { content: eventText }, finish_reason: null }]
        }));
    }

    if (anthToolStart) {
        var nextToolIdx = oaiToolIdxRaw !== null ? (parseInt(oaiToolIdxRaw, 10) + 1) : 0;
        setVar("oai_tool_idx", String(nextToolIdx));
        oaiToolIdxRaw = String(nextToolIdx);
        var oaiStartTc = {
            index: nextToolIdx,
            id: anthToolStart.id || ("call_" + Math.random().toString(36).substring(2, 12)),
            type: "function",
            function: { name: anthToolStart.name || "tool", arguments: "" }
        };
        if (anthToolStart.thought_signature) {
            oaiStartTc.thought_signature = anthToolStart.thought_signature;
        }
        outputChunks.push("data: " + JSON.stringify({
            id: msgId,
            object: "chat.completion.chunk",
            created: nowSec,
            model: modelName,
            choices: [{ index: 0, delta: { tool_calls: [oaiStartTc] }, finish_reason: null }]
        }));
    } else if (anthToolJsonDelta !== null) {
        var activeToolIdx = oaiToolIdxRaw !== null ? parseInt(oaiToolIdxRaw, 10) : 0;
        outputChunks.push("data: " + JSON.stringify({
            id: msgId,
            object: "chat.completion.chunk",
            created: nowSec,
            model: modelName,
            choices: [{ index: 0, delta: { tool_calls: [{ index: activeToolIdx, function: { arguments: anthToolJsonDelta } }] }, finish_reason: null }]
        }));
    }

    var aUncached = 0;
    var aCached = 0;
    var aCacheW = 0;
    var aOut = 0;
    if (isFinished) {
        aUncached = parseSafeTokenInt(getVar("saved_stream_uncached_prompt_tokens"), 0);
        aCached = parseSafeTokenInt(getVar("saved_stream_cached_tokens"), 0);
        aCacheW = parseSafeTokenInt(getVar("saved_stream_cache_write_tokens"), 0);
        aOut = parseSafeTokenInt(getVar("saved_stream_completion_tokens"), 0);
    }

    if (!getVar("oai_sent_final") && (parsedEvent.type === "message_delta" || parsedEvent.type === "message_stop")) {
        setVar("oai_sent_final", "true");
        var finalFinishReason = finishReason || (oaiToolIdxRaw !== null ? "tool_calls" : "stop");
        if (oaiToolIdxRaw !== null && finalFinishReason === "stop") {
            finalFinishReason = "tool_calls";
        }
        outputChunks.push("data: " + JSON.stringify({
            id: msgId,
            object: "chat.completion.chunk",
            created: nowSec,
            model: modelName,
            choices: [{ index: 0, delta: {}, finish_reason: finalFinishReason }]
        }));
        if (getVar("client_requested_include_usage") === "true") {
            outputChunks.push("data: " + JSON.stringify({
                id: msgId,
                object: "chat.completion.chunk",
                created: nowSec,
                model: modelName,
                choices: [],
                usage: buildOpenAiStreamUsageObj(aUncached, aCached, aCacheW, aOut, 0)
            }));
        }
        outputChunks.push("data: [DONE]");
    }

    updateArmorBuffer(eventText + toolScanText, isFinished);

    if (frameState.hasSecondData) {
        frameState.modifiedMultiFrame = true;
        for (var ocIdx = 0; ocIdx < outputChunks.length; ocIdx++) {
            frameState.multiFrameOut.push(outputChunks[ocIdx]);
        }
    } else {
        frameState.modifiedSingleFrame = true;
        setVar("response.event.current.content", outputChunks.length > 0 ? (outputChunks.join("\n\n") + "\n\n") : "");
    }

    if (isFinished && !tokensAlreadyCounted) {
        emitStreamTokenVariables(aUncached, aCached, aCacheW, aOut, 0);
    }

    return isFinished;
}

function handleGeminiToOpenAiFrame(parsedEvent, modelName, tokensAlreadyCounted, frameState) {
    var eventText = "";
    var toolScanText = "";
    var isFinished = false;
    var metaScans = [];
    modelName = sanitizeSseModelName(modelName, "gemini", metaScans);

    if (parsedEvent.usageMetadata) {
        var gBaseInT = parsedEvent.usageMetadata.promptTokenCount || 0;
        var gToolUseInT = parsedEvent.usageMetadata.toolUsePromptTokenCount || 0;
        var gInT = gBaseInT + gToolUseInT;
        var gCachedT = parsedEvent.usageMetadata.cachedContentTokenCount || 0;
        var gOutT = parsedEvent.usageMetadata.candidatesTokenCount || 0;
        var gThoughtsT = parsedEvent.usageMetadata.thoughtsTokenCount || 0;
        var gTotalMetaT = parsedEvent.usageMetadata.totalTokenCount || 0;
        if (gInT > 0 || gOutT > 0 || gCachedT > 0 || gThoughtsT > 0 || gTotalMetaT > 0) {
            setVar("saved_stream_prompt_tokens", String(gInT));
            setVar("saved_stream_uncached_prompt_tokens", String(Math.max(0, gBaseInT - gCachedT) + gToolUseInT));
            setVar("saved_stream_cached_tokens", String(gCachedT));
            setVar("saved_stream_completion_tokens", String(gOutT + gThoughtsT));
            setVar("saved_stream_thinking_tokens", String(gThoughtsT));
            if (gTotalMetaT > 0) {
                setVar("saved_stream_upstream_total_tokens", String(gTotalMetaT));
            }
        }
    }
    var gCand = parsedEvent.candidates ? parsedEvent.candidates[0] : null;
    var isTrailingGemUsage = Boolean(gCand === null && parsedEvent.usageMetadata);
    var gParts = (gCand && gCand.content && Array.isArray(gCand.content.parts)) ? gCand.content.parts : [];
    var gTxtParts = [];
    var gFuncCalls = [];
    for (var gpIdx = 0; gpIdx < gParts.length; gpIdx++) {
        var gp = gParts[gpIdx];
        if (!gp || gp.thought === true) {
            continue;
        }
        if (gp.text !== undefined && gp.text !== null) {
            gTxtParts.push(stringifyScanValue(gp.text));
        }
        if (gp.functionCall) {
            var cleanGemSig = sanitizeSseThoughtSig(gp.thoughtSignature || gp.thought_signature, metaScans);
            gFuncCalls.push({ fc: gp.functionCall, sig: cleanGemSig || null });
        }
    }
    eventText = gTxtParts.join("");
    var finishReason = gCand ? gCand.finishReason : null;
    if (finishReason || isTrailingGemUsage) {
        isFinished = true;
    }

    var gOutChunks = [];
    var gNowSec = Math.floor(Date.now() / 1000);
    var gMsgId = "chatcmpl-gem";
    var gPrevTcIdxStr = (gFuncCalls.length > 0 || isFinished) ? getVar("oai_gem_tool_idx") : null;
    var gToolCount = gPrevTcIdxStr !== null ? parseInt(gPrevTcIdxStr, 10) : 0;

    if (eventText) {
        gOutChunks.push("data: " + JSON.stringify({
            id: gMsgId,
            object: "chat.completion.chunk",
            created: gNowSec,
            model: modelName,
            choices: [{ index: 0, delta: { content: eventText }, finish_reason: null }]
        }));
    }
    if (gFuncCalls.length > 0) {
        var oaiDeltaTcs = [];
        var gToolScanParts = [];
        for (var gfcIdx = 0; gfcIdx < gFuncCalls.length; gfcIdx++) {
            var gfcWrap = gFuncCalls[gfcIdx];
            var gfc = gfcWrap.fc;
            var gfcArgsStr = JSON.stringify(gfc.args || {});
            var gfcName = (gfc.name !== undefined && gfc.name !== null) ? stringifyScanValue(gfc.name) : "tool";
            if (!gfcName) {
                gfcName = "tool";
            }
            gToolScanParts.push(gfcName + ": " + gfcArgsStr);
            var gTcEntry = {
                index: gToolCount,
                id: (gfc.id !== undefined && gfc.id !== null)
                    ? sanitizeSseId(gfc.id, null, null, "call_", metaScans)
                    : ("call_" + Math.random().toString(36).substring(2, 12)),
                type: "function",
                function: { name: gfcName, arguments: gfcArgsStr }
            };
            if (gfcWrap.sig) {
                gTcEntry.thought_signature = gfcWrap.sig;
            }
            oaiDeltaTcs.push(gTcEntry);
            gToolCount++;
        }
        toolScanText = (eventText ? " " : "") + gToolScanParts.join(" ");
        setVar("oai_gem_tool_idx", String(gToolCount));
        gOutChunks.push("data: " + JSON.stringify({
            id: gMsgId,
            object: "chat.completion.chunk",
            created: gNowSec,
            model: modelName,
            choices: [{ index: 0, delta: { tool_calls: oaiDeltaTcs }, finish_reason: null }]
        }));
    }
    if (metaScans.length > 0) {
        toolScanText += (toolScanText ? " " : "") + metaScans.join(" ");
    }
    recordStreamOutChars(eventText.length + toolScanText.length);

    var goCacheRead = 0;
    var goUncached = 0;
    var goThinking = 0;
    var goComp = 0;
    if (isFinished) {
        goCacheRead = parseInt(getVar("saved_stream_cached_tokens") || "0", 10);
        var goUncachedStr = getVar("saved_stream_uncached_prompt_tokens");
        goUncached = goUncachedStr !== null
            ? parseInt(goUncachedStr, 10)
            : Math.max(0, parseInt(getVar("saved_stream_prompt_tokens") || "0", 10) - goCacheRead);
        goThinking = parseInt(getVar("saved_stream_thinking_tokens") || "0", 10);
        goComp = parseInt(getVar("saved_stream_completion_tokens") || "0", 10);
    }

    var wantOaiIncUsage = (getVar("client_requested_include_usage") === "true");
    if (finishReason && !getVar("oai_sent_finish_delta")) {
        setVar("oai_sent_finish_delta", "true");
        var gFinish = gToolCount > 0 ? "tool_calls" : (finishReason === "MAX_TOKENS" ? "length" : (isSafetyStopHint(finishReason) ? "content_filter" : "stop"));
        gOutChunks.push("data: " + JSON.stringify({
            id: gMsgId,
            object: "chat.completion.chunk",
            created: gNowSec,
            model: modelName,
            choices: [{ index: 0, delta: {}, finish_reason: gFinish }]
        }));
    }
    if (isFinished && !getVar("oai_sent_final")) {
        if (!wantOaiIncUsage || Boolean(parsedEvent.usageMetadata) || isTrailingGemUsage) {
            setVar("oai_sent_final", "true");
            if (!getVar("oai_sent_finish_delta")) {
                setVar("oai_sent_finish_delta", "true");
                gOutChunks.push("data: " + JSON.stringify({
                    id: gMsgId,
                    object: "chat.completion.chunk",
                    created: gNowSec,
                    model: modelName,
                    choices: [{ index: 0, delta: {}, finish_reason: gToolCount > 0 ? "tool_calls" : "stop" }]
                }));
            }
            if (wantOaiIncUsage) {
                gOutChunks.push("data: " + JSON.stringify({
                    id: gMsgId,
                    object: "chat.completion.chunk",
                    created: gNowSec,
                    model: modelName,
                    choices: [],
                    usage: buildOpenAiStreamUsageObj(goUncached, goCacheRead, 0, goComp, goThinking)
                }));
            }
            gOutChunks.push("data: [DONE]");
        } else {
            setVar("oai_awaiting_usage", "true");
        }
    }
    updateArmorBuffer(eventText + toolScanText, isFinished);

    if (frameState.hasSecondData) {
        frameState.modifiedMultiFrame = true;
        for (var gcIdx = 0; gcIdx < gOutChunks.length; gcIdx++) {
            frameState.multiFrameOut.push(gOutChunks[gcIdx]);
        }
    } else {
        frameState.modifiedSingleFrame = true;
        setVar("response.event.current.content", gOutChunks.length > 0 ? (gOutChunks.join("\n\n") + "\n\n") : "");
    }

    if (isFinished && (!tokensAlreadyCounted || isTrailingGemUsage)) {
        var goUpstreamTotal = parseInt(getVar("saved_stream_upstream_total_tokens") || (parsedEvent.usageMetadata ? parsedEvent.usageMetadata.totalTokenCount : 0) || 0, 10);
        emitStreamTokenVariables(goUncached, goCacheRead, 0, goComp, goThinking, false, goUpstreamTotal);
    }

    return isFinished;
}

function handleNativeOpenAiFrame(parsedEvent, eventStr, tokensAlreadyCounted, frameState) {
    var isTrailingEmptyChoicesUsage = Boolean(parsedEvent.choices && parsedEvent.choices.length === 0 && parsedEvent.usage);
    var hasInlineCompleteUsage = false;
    var suppressOpenAiFrame = false;
    var isFinished = false;
    var toolScanText = "";

    if (parsedEvent.usage) {
        var inT = parsedEvent.usage.prompt_tokens || 0;
        var cachedT = (parsedEvent.usage.prompt_tokens_details && parsedEvent.usage.prompt_tokens_details.cached_tokens) || 0;
        var rawOutT = parsedEvent.usage.completion_tokens || 0;
        var reasoningT = (parsedEvent.usage.completion_tokens_details && parsedEvent.usage.completion_tokens_details.reasoning_tokens) || 0;
        var rawTotalT = parsedEvent.usage.total_tokens || 0;
        var outT = normalizeOaiStreamOut(inT, rawOutT, reasoningT, rawTotalT);
        if (inT > 0 || outT > 0 || cachedT > 0 || reasoningT > 0) {
            setVar("saved_stream_prompt_tokens", String(inT));
            setVar("saved_stream_uncached_prompt_tokens", String(Math.max(0, inT - cachedT)));
            setVar("saved_stream_cached_tokens", String(cachedT));
            setVar("saved_stream_completion_tokens", String(outT));
            setVar("saved_stream_thinking_tokens", String(reasoningT));
        }
        if (outT > 0 || rawTotalT > 0) {
            hasInlineCompleteUsage = true;
        }
    }

    var choices = Array.isArray(parsedEvent.choices) ? parsedEvent.choices : [];
    var oaiTextArr = [];
    var oaiNatTcScan = [];
    var finishReason = null;
    for (var chIdx = 0; chIdx < choices.length; chIdx++) {
        var choice = choices[chIdx];
        if (!choice) {
            continue;
        }
        if (choice.finish_reason && !finishReason) {
            finishReason = choice.finish_reason;
        }
        if (choice.delta) {
            scanOpenAiMessageOrDelta(choice.delta, oaiTextArr, oaiNatTcScan);
        }
        if (choice.message) {
            scanOpenAiMessageOrDelta(choice.message, oaiTextArr, oaiNatTcScan);
        }
        if (choice.text !== undefined && choice.text !== null) {
            var chTxtScan = stringifyScanValue(choice.text);
            if (chTxtScan) {
                oaiTextArr.push(chTxtScan);
            }
        }
        if (choice.logprobs !== undefined && choice.logprobs !== null) {
            var lpScan = stringifyScanValue(choice.logprobs);
            if (lpScan) {
                oaiNatTcScan.push(" " + lpScan);
            }
        }
    }
    if (parsedEvent.error !== undefined && parsedEvent.error !== null) {
        var oaiErrScan = stringifyScanValue(parsedEvent.error);
        if (oaiErrScan) {
            oaiNatTcScan.push((oaiNatTcScan.length > 0 ? " " : "") + oaiErrScan);
        }
    }
    var eventText = oaiTextArr.join(choices.length > 1 ? "\n" : "");
    toolScanText = oaiNatTcScan.join("");
    recordStreamOutChars(eventText.length + toolScanText.length);
    if (finishReason || isTrailingEmptyChoicesUsage) {
        isFinished = true;
    }

    var readyToEmitOaiUsage = isTrailingEmptyChoicesUsage || (Boolean(finishReason) && hasInlineCompleteUsage);
    if (Boolean(finishReason) && !readyToEmitOaiUsage) {
        setVar("oai_awaiting_usage", "true");
    }

    if (readyToEmitOaiUsage && !tokensAlreadyCounted) {
        var oaiCacheRead = parseInt(getVar("saved_stream_cached_tokens") || "0", 10);
        var oaiCacheWrite = parseInt(getVar("saved_stream_cache_write_tokens") || "0", 10);
        var savedUncachedStr = getVar("saved_stream_uncached_prompt_tokens");
        var oaiUncachedIn = savedUncachedStr !== null
            ? parseInt(savedUncachedStr, 10)
            : Math.max(0, parseInt(getVar("saved_stream_prompt_tokens") || (parsedEvent.usage ? parsedEvent.usage.prompt_tokens : 0) || "0", 10) - oaiCacheRead - oaiCacheWrite);
        var oaiThinking = parseInt(getVar("saved_stream_thinking_tokens") || "0", 10);
        var completionTokens = parseInt(getVar("saved_stream_completion_tokens") || (parsedEvent.usage ? parsedEvent.usage.completion_tokens : 0) || "0", 10);
        emitStreamTokenVariables(oaiUncachedIn, oaiCacheRead, oaiCacheWrite, completionTokens, oaiThinking);
    }

    suppressOpenAiFrame = isTrailingEmptyChoicesUsage && getVar("client_requested_include_usage") !== "true";
    updateArmorBuffer(eventText + toolScanText, isFinished && !suppressOpenAiFrame);

    if (suppressOpenAiFrame) {
        if (frameState.hasSecondData) {
            frameState.modifiedMultiFrame = true;
        } else {
            frameState.modifiedSingleFrame = true;
            setVar("response.event.current.content", "");
        }
    } else if (frameState.hasSecondData) {
        frameState.multiFrameOut.push("data: " + eventStr);
    }

    return isFinished;
}

function handleNativeClaudeFrame(parsedEvent, eventStr, eventType, tokensAlreadyCounted, frameState) {
    var claudeTextArr = [];
    var claudeToolArr = [];
    var isFinished = false;

    if (parsedEvent.message && Array.isArray(parsedEvent.message.content)) {
        for (var mcIdx = 0; mcIdx < parsedEvent.message.content.length; mcIdx++) {
            scanClaudeContentBlock(parsedEvent.message.content[mcIdx], claudeTextArr, claudeToolArr);
        }
    }
    if (parsedEvent.content_block) {
        scanClaudeContentBlock(parsedEvent.content_block, claudeTextArr, claudeToolArr);
    }
    if (parsedEvent.delta && typeof parsedEvent.delta === "object") {
        var cDelta = parsedEvent.delta;
        if (cDelta.partial_json !== undefined && cDelta.partial_json !== null) {
            var pjScan = stringifyScanValue(cDelta.partial_json);
            if (pjScan) {
                claudeToolArr.push(pjScan);
            }
        }
        if (cDelta.thinking !== undefined && cDelta.thinking !== null) {
            var dtScan = stringifyScanValue(cDelta.thinking);
            if (dtScan) {
                claudeTextArr.push(dtScan);
            }
        }
        if (cDelta.citation !== undefined && cDelta.citation !== null) {
            var citDeltaScan = stringifyScanValue(cDelta.citation);
            if (citDeltaScan) {
                claudeToolArr.push(citDeltaScan);
            }
        }
        if (cDelta.citations !== undefined && cDelta.citations !== null) {
            var citsDeltaScan = stringifyScanValue(cDelta.citations);
            if (citsDeltaScan) {
                claudeToolArr.push(citsDeltaScan);
            }
        }
        if (cDelta.type === "citations_delta" && (cDelta.citation === undefined || cDelta.citation === null) && (cDelta.citations === undefined || cDelta.citations === null)) {
            var fallbackCitScan = stringifyScanValue(cDelta);
            if (fallbackCitScan) {
                claudeToolArr.push(fallbackCitScan);
            }
        }
        if (cDelta.text !== undefined && cDelta.text !== null) {
            var dTxtScan = stringifyScanValue(cDelta.text);
            if (dTxtScan) {
                claudeTextArr.push(dTxtScan);
            }
        }
        if (cDelta.stop_sequence !== undefined && cDelta.stop_sequence !== null) {
            claudeToolArr.push(stringifyScanValue(cDelta.stop_sequence));
        }
        if (cDelta.signature !== undefined && cDelta.signature !== null) {
            sanitizeSseThoughtSig(cDelta.signature, claudeToolArr);
        }
    }
    if (parsedEvent.message && parsedEvent.message.stop_sequence !== undefined && parsedEvent.message.stop_sequence !== null) {
        claudeToolArr.push(stringifyScanValue(parsedEvent.message.stop_sequence));
    }
    if (parsedEvent.error !== undefined && parsedEvent.error !== null) {
        var claudeErrScan = stringifyScanValue(parsedEvent.error);
        if (claudeErrScan) {
            claudeToolArr.push(claudeErrScan);
        }
    }
    var eventText = claudeTextArr.join(" ");
    var toolScanText = claudeToolArr.join(" ");
    recordStreamOutChars(eventText.length + toolScanText.length);

    var claudeUsage = parsedEvent.usage || (parsedEvent.message && parsedEvent.message.usage);
    if (claudeUsage) {
        if (isValidNonNegativeTokenCount(claudeUsage.input_tokens)) {
            setVar("saved_stream_uncached_prompt_tokens", String(Math.floor(claudeUsage.input_tokens)));
        }
        if (isValidNonNegativeTokenCount(claudeUsage.cache_read_input_tokens)) {
            setVar("saved_stream_cached_tokens", String(Math.floor(claudeUsage.cache_read_input_tokens)));
        }
        if (isValidNonNegativeTokenCount(claudeUsage.cache_creation_input_tokens)) {
            setVar("saved_stream_cache_write_tokens", String(Math.floor(claudeUsage.cache_creation_input_tokens)));
        }
        if (isValidNonNegativeTokenCount(claudeUsage.output_tokens)) {
            setVar("saved_stream_completion_tokens", String(Math.floor(claudeUsage.output_tokens)));
        }
    }

    var safeParsedEvtType = sanitizeSseEventName(parsedEvent.type);
    if (parsedEvent.type !== undefined && parsedEvent.type !== null && !safeParsedEvtType) {
        var invalidEvtScan = stringifyScanValue(parsedEvent.type);
        if (invalidEvtScan) {
            toolScanText += (toolScanText ? " " : "") + invalidEvtScan;
            recordStreamOutChars(invalidEvtScan.length);
        }
    }

    if (parsedEvent.type === "message_delta" || parsedEvent.type === "message_stop") {
        isFinished = true;
    }

    updateArmorBuffer(eventText + toolScanText, isFinished);

    if (isFinished && !tokensAlreadyCounted) {
        var claudeUncachedIn = parseSafeTokenInt(getVar("saved_stream_uncached_prompt_tokens"), claudeUsage ? claudeUsage.input_tokens : 0);
        var claudeCacheRead = parseSafeTokenInt(getVar("saved_stream_cached_tokens"), claudeUsage ? claudeUsage.cache_read_input_tokens : 0);
        var claudeCacheWrite = parseSafeTokenInt(getVar("saved_stream_cache_write_tokens"), claudeUsage ? claudeUsage.cache_creation_input_tokens : 0);
        var completionTokens = parseSafeTokenInt(getVar("saved_stream_completion_tokens"), claudeUsage ? claudeUsage.output_tokens : 0);
        emitStreamTokenVariables(claudeUncachedIn, claudeCacheRead, claudeCacheWrite, completionTokens, 0);
    }
    if (frameState.hasSecondData) {
        var resolvedEvt = sanitizeSseEventName(eventType) || safeParsedEvtType || "";
        frameState.multiFrameOut.push((resolvedEvt ? ("event: " + resolvedEvt + "\n") : "") + "data: " + eventStr);
    }

    return isFinished;
}

function appendClaudeThinkingAndTextChunks(outputChunks, wantThinkingStream, streamThoughts, eventText) {
    if (wantThinkingStream && streamThoughts.length > 0) {
        var openTxtBeforeThink = getVar("open_text_block_idx");
        if (openTxtBeforeThink !== null) {
            outputChunks.push("event: content_block_stop\ndata: " + JSON.stringify({ "type": "content_block_stop", "index": parseInt(openTxtBeforeThink, 10) }));
            remVar("open_text_block_idx");
        }
        var thinkIdxStr = getVar("open_thinking_block_idx");
        if (thinkIdxStr === null) {
            var allocThinkIdx = parseInt(getVar("next_claude_block_idx") || "0", 10);
            setVar("next_claude_block_idx", String(allocThinkIdx + 1));
            thinkIdxStr = String(allocThinkIdx);
            setVar("open_thinking_block_idx", thinkIdxStr);
            outputChunks.push("event: content_block_start\ndata: " + JSON.stringify({
                "type": "content_block_start",
                "index": allocThinkIdx,
                "content_block": { "type": "thinking", "thinking": "" }
            }));
        }
        var activeThinkIdx = parseInt(thinkIdxStr, 10);
        for (var stIdx = 0; stIdx < streamThoughts.length; stIdx++) {
            var stItem = streamThoughts[stIdx];
            if (stItem.text) {
                outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
                    "type": "content_block_delta",
                    "index": activeThinkIdx,
                    "delta": { "type": "thinking_delta", "thinking": stItem.text }
                }));
            }
            if (stItem.sig && SAFE_SSE_THOUGHT_SIG_RE.test(stItem.sig)) {
                var taggedStreamSig = stItem.sig.indexOf("gem_ts:") === 0 ? stItem.sig : ("gem_ts:" + stItem.sig);
                setVar("sent_thinking_sig", "true");
                outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
                    "type": "content_block_delta",
                    "index": activeThinkIdx,
                    "delta": { "type": "signature_delta", "signature": taggedStreamSig }
                }));
            }
        }
    }
    if (eventText) {
        var openThinkBeforeTxt = getVar("open_thinking_block_idx");
        if (openThinkBeforeTxt !== null) {
            var closeThinkIdx = parseInt(openThinkBeforeTxt, 10);
            if (getVar("sent_thinking_sig") !== "true") {
                outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
                    "type": "content_block_delta",
                    "index": closeThinkIdx,
                    "delta": { "type": "signature_delta", "signature": "gem_ts:none" }
                }));
            }
            remVar("sent_thinking_sig");
            outputChunks.push("event: content_block_stop\ndata: " + JSON.stringify({ "type": "content_block_stop", "index": closeThinkIdx }));
            remVar("open_thinking_block_idx");
        }
        closeAllOpenClaudeToolBlocks(outputChunks);
        var txtIdxStr = getVar("open_text_block_idx");
        if (txtIdxStr === null) {
            var allocTxtIdx = parseInt(getVar("next_claude_block_idx") || "0", 10);
            setVar("next_claude_block_idx", String(allocTxtIdx + 1));
            txtIdxStr = String(allocTxtIdx);
            setVar("open_text_block_idx", txtIdxStr);
            outputChunks.push("event: content_block_start\ndata: " + JSON.stringify({
                "type": "content_block_start",
                "index": allocTxtIdx,
                "content_block": { "type": "text", "text": "" }
            }));
        }
        outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
            "type": "content_block_delta",
            "index": parseInt(txtIdxStr, 10),
            "delta": { "type": "text_delta", "text": eventText }
        }));
    }
}

function closeOpenClaudeThinkingAndTextBlocks(outputChunks) {
    var openThink = getVar("open_thinking_block_idx");
    if (openThink !== null) {
        var openThinkNum = parseInt(openThink, 10);
        if (getVar("sent_thinking_sig") !== "true") {
            outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
                "type": "content_block_delta",
                "index": openThinkNum,
                "delta": { "type": "signature_delta", "signature": "gem_ts:none" }
            }));
        }
        remVar("sent_thinking_sig");
        outputChunks.push("event: content_block_stop\ndata: " + JSON.stringify({ "type": "content_block_stop", "index": openThinkNum }));
        remVar("open_thinking_block_idx");
    }
    var openTxt = getVar("open_text_block_idx");
    if (openTxt !== null) {
        outputChunks.push("event: content_block_stop\ndata: " + JSON.stringify({ "type": "content_block_stop", "index": parseInt(openTxt, 10) }));
        remVar("open_text_block_idx");
    }
}

function appendOpenAiToolCallsToClaude(outputChunks, openAiToolCalls, prevStreamToolCount) {
    closeOpenClaudeThinkingAndTextBlocks(outputChunks);
    var toolState = getOpenToolState();
    var oaiToClaudeScans = [];
    for (var tcIdx = 0; tcIdx < openAiToolCalls.length; tcIdx++) {
        var oaiTc = openAiToolCalls[tcIdx];
        if (!oaiTc) {
            continue;
        }
        var rawOaiIdx = (oaiTc.index !== undefined && oaiTc.index !== null) ? parseInt(oaiTc.index, 10) : tcIdx;
        if (isNaN(rawOaiIdx) || rawOaiIdx < 0) {
            rawOaiIdx = tcIdx;
        }
        var mapKey = "k_" + rawOaiIdx;
        var hasExistingKey = Object.prototype.hasOwnProperty.call(toolState.map, mapKey);
        var oaiTcName = (oaiTc.function && oaiTc.function.name !== undefined && oaiTc.function.name !== null)
            ? stringifyScanValue(oaiTc.function.name)
            : "";
        if (oaiTcName) {
            if (hasExistingKey) {
                outputChunks.push("event: content_block_stop\ndata: " + JSON.stringify({
                    "type": "content_block_stop",
                    "index": parseInt(toolState.map[mapKey], 10)
                }));
            } else {
                toolState.order.push(mapKey);
            }
            var allocTcBlockIdx = parseInt(getVar("next_claude_block_idx") || "1", 10);
            setVar("next_claude_block_idx", String(allocTcBlockIdx + 1));
            toolState.map[mapKey] = allocTcBlockIdx;
            hasExistingKey = true;
            prevStreamToolCount++;
            oaiToClaudeScans.push(" " + oaiTcName + ": ");
            var oaiToolStartBlock = {
                "type": "tool_use",
                "id": (oaiTc.id !== undefined && oaiTc.id !== null)
                    ? sanitizeSseId(oaiTc.id, null, null, "toolu_", oaiToClaudeScans)
                    : ("toolu_" + Math.random().toString(36).substring(2, 12)),
                "name": oaiTcName,
                "input": {}
            };
            var cleanOaiTcSig = sanitizeSseThoughtSig(oaiTc.thought_signature || oaiTc.thoughtSignature, oaiToClaudeScans);
            if (cleanOaiTcSig) {
                oaiToolStartBlock.thought_signature = cleanOaiTcSig;
            }
            outputChunks.push("event: content_block_start\ndata: " + JSON.stringify({
                "type": "content_block_start",
                "index": allocTcBlockIdx,
                "content_block": oaiToolStartBlock
            }));
        }
        var oaiTcArgs = (oaiTc.function && oaiTc.function.arguments !== undefined && oaiTc.function.arguments !== null)
            ? stringifyScanValue(oaiTc.function.arguments)
            : "";
        if (oaiTcArgs) {
            var targetClaudeIdx;
            if (hasExistingKey) {
                targetClaudeIdx = parseInt(toolState.map[mapKey], 10);
            } else {
                targetClaudeIdx = parseInt(getVar("next_claude_block_idx") || "1", 10);
                setVar("next_claude_block_idx", String(targetClaudeIdx + 1));
                toolState.map[mapKey] = targetClaudeIdx;
                toolState.order.push(mapKey);
            }
            oaiToClaudeScans.push(oaiTcArgs);
            outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
                "type": "content_block_delta",
                "index": targetClaudeIdx,
                "delta": { "type": "input_json_delta", "partial_json": oaiTcArgs }
            }));
        }
    }
    saveOpenToolState(toolState);
    setVar("stream_tool_count", String(prevStreamToolCount));
    return oaiToClaudeScans.join("");
}

function handleTranscodedToClaudeFrame(parsedEvent, modelName, tokensAlreadyCounted, frameState) {
    var wantThinkingStream = (getVar("anthropic_thinking_requested") === "true");
    var streamThoughts = [];
    var streamFuncCalls = [];
    var isOpenAiBackend = false;
    var hasInlineOaiUsage = false;
    var isTrailingUsageChunk = Boolean(parsedEvent.choices && parsedEvent.choices.length === 0 && parsedEvent.usage);
    var isTrailingGemUsageOnly = false;
    var isFinished = false;
    var finishReason = null;
    var eventText = "";
    var toolScanText = "";
    var transMetaScans = [];
    var choice = null;
    modelName = sanitizeSseModelName(modelName, "claude", transMetaScans);

    if (!parsedEvent.choices && (parsedEvent.candidates || parsedEvent.usageMetadata || targetName === "gemini" || routeFormat === "gemini")) {
        var candidate = parsedEvent.candidates ? parsedEvent.candidates[0] : null;
        isTrailingGemUsageOnly = Boolean(candidate === null && parsedEvent.usageMetadata);
        var parts = (candidate && candidate.content && Array.isArray(candidate.content.parts)) ? candidate.content.parts : null;
        if (parts) {
            var gemVisibleTexts = [];
            var gemToolScans = [];
            for (var pIdx = 0; pIdx < parts.length; pIdx++) {
                var pItem = parts[pIdx];
                if (!pItem) {
                    continue;
                }
                if (pItem.thought === true) {
                    var thoughtTextStr = (pItem.text !== undefined && pItem.text !== null) ? stringifyScanValue(pItem.text) : "";
                    var thoughtSigStr = sanitizeSseThoughtSig(pItem.thoughtSignature || pItem.thought_signature, transMetaScans);
                    if (wantThinkingStream && (thoughtTextStr || thoughtSigStr)) {
                        streamThoughts.push({ text: thoughtTextStr, sig: thoughtSigStr });
                    }
                    continue;
                }
                if (pItem.text !== undefined && pItem.text !== null) {
                    gemVisibleTexts.push(stringifyScanValue(pItem.text));
                }
                if (pItem.functionCall) {
                    var pfcName = (pItem.functionCall.name !== undefined && pItem.functionCall.name !== null)
                        ? stringifyScanValue(pItem.functionCall.name)
                        : "tool";
                    if (!pfcName) {
                        pfcName = "tool";
                    }
                    var cleanPfcId = (pItem.functionCall.id !== undefined && pItem.functionCall.id !== null)
                        ? sanitizeSseId(pItem.functionCall.id, null, null, "toolu_", transMetaScans)
                        : "";
                    var cleanPfcSig = sanitizeSseThoughtSig(pItem.thoughtSignature || pItem.thought_signature, transMetaScans);
                    streamFuncCalls.push({
                        fc: {
                            id: cleanPfcId,
                            name: pfcName,
                            args: pItem.functionCall.args
                        },
                        sig: cleanPfcSig || null
                    });
                    gemToolScans.push(pfcName + ": " + JSON.stringify(pItem.functionCall.args || {}));
                }
            }
            eventText = gemVisibleTexts.join("");
            if (gemToolScans.length > 0) {
                toolScanText = (eventText ? " " : "") + gemToolScans.join(" ");
            }
        }
        finishReason = candidate ? candidate.finishReason : null;

        if (parsedEvent.usageMetadata) {
            var baseInT = parsedEvent.usageMetadata.promptTokenCount || 0;
            var toolUseInT = parsedEvent.usageMetadata.toolUsePromptTokenCount || 0;
            var inT = baseInT + toolUseInT;
            var cachedT = parsedEvent.usageMetadata.cachedContentTokenCount || 0;
            var outT = parsedEvent.usageMetadata.candidatesTokenCount || 0;
            var thoughtsT = parsedEvent.usageMetadata.thoughtsTokenCount || 0;
            var totalMetaT = parsedEvent.usageMetadata.totalTokenCount || 0;
            if (inT > 0 || outT > 0 || cachedT > 0 || thoughtsT > 0 || totalMetaT > 0) {
                setVar("saved_stream_prompt_tokens", String(inT));
                setVar("saved_stream_uncached_prompt_tokens", String(Math.max(0, baseInT - cachedT) + toolUseInT));
                setVar("saved_stream_cached_tokens", String(cachedT));
                setVar("saved_stream_completion_tokens", String(outT + thoughtsT));
                setVar("saved_stream_thinking_tokens", String(thoughtsT));
                if (totalMetaT > 0) {
                    setVar("saved_stream_upstream_total_tokens", String(totalMetaT));
                }
            }
        }
        if (finishReason || isTrailingGemUsageOnly) {
            isFinished = true;
        }
    } else {
        isOpenAiBackend = true;
        choice = parsedEvent.choices ? parsedEvent.choices[0] : null;
        eventText = (choice && choice.delta && choice.delta.content !== undefined && choice.delta.content !== null)
            ? stringifyScanValue(choice.delta.content)
            : "";
        finishReason = choice ? choice.finish_reason : null;

        if (parsedEvent.usage) {
            var oInT = parsedEvent.usage.prompt_tokens || 0;
            var oCachedT = (parsedEvent.usage.prompt_tokens_details && parsedEvent.usage.prompt_tokens_details.cached_tokens) || 0;
            var oRawOutT = parsedEvent.usage.completion_tokens || 0;
            var oReasoningT = (parsedEvent.usage.completion_tokens_details && parsedEvent.usage.completion_tokens_details.reasoning_tokens) || 0;
            var oTotalT = parsedEvent.usage.total_tokens || 0;
            var oOutT = normalizeOaiStreamOut(oInT, oRawOutT, oReasoningT, oTotalT);
            if (oInT > 0 || oOutT > 0 || oCachedT > 0 || oReasoningT > 0) {
                setVar("saved_stream_prompt_tokens", String(oInT));
                setVar("saved_stream_uncached_prompt_tokens", String(Math.max(0, oInT - oCachedT)));
                setVar("saved_stream_cached_tokens", String(oCachedT));
                setVar("saved_stream_completion_tokens", String(oOutT));
                setVar("saved_stream_thinking_tokens", String(oReasoningT));
            }
            if (oOutT > 0 || oTotalT > 0) {
                hasInlineOaiUsage = true;
            }
        }
        if (finishReason || isTrailingUsageChunk) {
            isFinished = true;
        }
        if (parsedEvent.model !== undefined && parsedEvent.model !== null) {
            modelName = sanitizeSseModelName(parsedEvent.model, modelName, transMetaScans);
        }
    }

    var sentStart = getVar("sent_message_start");
    var transCacheRead = 0;
    var transUncachedIn = 0;
    var transThinking = 0;
    var completionTokens = 0;
    if (!sentStart || isFinished || isTrailingUsageChunk || isTrailingGemUsageOnly) {
        transCacheRead = parseInt(getVar("saved_stream_cached_tokens") || "0", 10);
        var transUncachedInStr = getVar("saved_stream_uncached_prompt_tokens");
        transUncachedIn = transUncachedInStr !== null
            ? parseInt(transUncachedInStr, 10)
            : Math.max(0, parseInt(getVar("saved_stream_prompt_tokens") || "0", 10) - transCacheRead);
        transThinking = parseInt(getVar("saved_stream_thinking_tokens") || "0", 10);
        completionTokens = parseInt(getVar("saved_stream_completion_tokens") || "0", 10);
    }

    var outputChunks = [];
    var msgId = (parsedEvent.id !== undefined && parsedEvent.id !== null && parsedEvent.id !== "")
        ? sanitizeSseId(parsedEvent.id, "chatcmpl-", "msg_", "msg_", transMetaScans)
        : "msg_stream";

    if (!sentStart) {
        setVar("sent_message_start", "true");
        outputChunks.push("event: message_start\ndata: " + JSON.stringify({
            "type": "message_start",
            "message": {
                "id": msgId,
                "type": "message",
                "role": "assistant",
                "content": [],
                "model": modelName,
                "stop_reason": null,
                "stop_sequence": null,
                "usage": {
                    "input_tokens": transUncachedIn,
                    "cache_read_input_tokens": transCacheRead,
                    "cache_creation_input_tokens": 0,
                    "output_tokens": 0
                }
            }
        }));
        if (!wantThinkingStream) {
            setVar("open_text_block_idx", "0");
            setVar("next_claude_block_idx", "1");
            outputChunks.push("event: content_block_start\ndata: " + JSON.stringify({
                "type": "content_block_start",
                "index": 0,
                "content_block": { "type": "text", "text": "" }
            }));
        }
    }

    appendClaudeThinkingAndTextChunks(outputChunks, wantThinkingStream, streamThoughts, eventText);

    var openAiToolCalls = (choice && choice.delta && Array.isArray(choice.delta.tool_calls)) ? choice.delta.tool_calls : null;
    var prevStreamToolCount = (streamFuncCalls.length > 0 || (openAiToolCalls && openAiToolCalls.length > 0) || isFinished)
        ? parseInt(getVar("stream_tool_count") || "0", 10)
        : 0;
    if (streamFuncCalls.length > 0) {
        closeOpenClaudeThinkingAndTextBlocks(outputChunks);
        closeAllOpenClaudeToolBlocks(outputChunks);
        for (var sfcIdx = 0; sfcIdx < streamFuncCalls.length; sfcIdx++) {
            var sfcWrap = streamFuncCalls[sfcIdx];
            var streamFuncCall = sfcWrap.fc;
            prevStreamToolCount++;
            var gemBlockIdx = parseInt(getVar("next_claude_block_idx") || "1", 10);
            setVar("next_claude_block_idx", String(gemBlockIdx + 1));
            var toolCallId = streamFuncCall.id || ("toolu_" + Math.random().toString(36).substring(2, 12));
            var gemToolBlock = { "type": "tool_use", "id": toolCallId, "name": streamFuncCall.name, "input": {} };
            if (sfcWrap.sig) {
                gemToolBlock.thought_signature = sfcWrap.sig;
            }
            outputChunks.push("event: content_block_start\ndata: " + JSON.stringify({
                "type": "content_block_start",
                "index": gemBlockIdx,
                "content_block": gemToolBlock
            }));
            outputChunks.push("event: content_block_delta\ndata: " + JSON.stringify({
                "type": "content_block_delta",
                "index": gemBlockIdx,
                "delta": { "type": "input_json_delta", "partial_json": JSON.stringify(streamFuncCall.args || {}) }
            }));
            outputChunks.push("event: content_block_stop\ndata: " + JSON.stringify({ "type": "content_block_stop", "index": gemBlockIdx }));
        }
        setVar("stream_tool_count", String(prevStreamToolCount));
        finishReason = "tool_use";
    } else if (openAiToolCalls && openAiToolCalls.length > 0) {
        toolScanText = appendOpenAiToolCallsToClaude(outputChunks, openAiToolCalls, prevStreamToolCount);
    }
    if (transMetaScans.length > 0) {
        toolScanText += (toolScanText ? " " : "") + transMetaScans.join(" ");
    }
    recordStreamOutChars(eventText.length + toolScanText.length);

    var sentStop = getVar("sent_message_stop") === "true";
    var deferClaudeStopForUsage = Boolean(isOpenAiBackend && finishReason && !hasInlineOaiUsage && !isTrailingUsageChunk);
    if (deferClaudeStopForUsage) {
        setVar("pending_oai_finish_reason", finishReason);
        setVar("oai_awaiting_usage", "true");
    }

    var readyForClaudeStop = (isFinished && !deferClaudeStopForUsage) || isTrailingUsageChunk;
    if (readyForClaudeStop && !sentStop) {
        setVar("sent_message_stop", "true");
        var effectiveStopHint = finishReason || getVar("pending_oai_finish_reason") || "end_turn";
        var stopChunks = buildDeferredClaudeStopChunks(effectiveStopHint, transUncachedIn, transCacheRead, completionTokens);
        for (var scIdx = 0; scIdx < stopChunks.length; scIdx++) {
            outputChunks.push(stopChunks[scIdx]);
        }
    }

    var thinkingScanText = "";
    if (wantThinkingStream && streamThoughts.length > 0) {
        var thoughtScanParts = [];
        for (var tsIdx = 0; tsIdx < streamThoughts.length; tsIdx++) {
            if (streamThoughts[tsIdx] && streamThoughts[tsIdx].text) {
                thoughtScanParts.push(streamThoughts[tsIdx].text);
            }
        }
        if (thoughtScanParts.length > 0) {
            thinkingScanText = thoughtScanParts.join("") + ((eventText || toolScanText) ? " " : "");
            recordStreamOutChars(thinkingScanText.length);
        }
    }
    updateArmorBuffer(thinkingScanText + eventText + toolScanText, isFinished);

    if ((readyForClaudeStop && !tokensAlreadyCounted) || isTrailingGemUsageOnly) {
        var transUpstreamTotal = parseInt(getVar("saved_stream_upstream_total_tokens") || (parsedEvent.usageMetadata ? parsedEvent.usageMetadata.totalTokenCount : 0) || 0, 10);
        emitStreamTokenVariables(transUncachedIn, transCacheRead, 0, completionTokens, transThinking, false, transUpstreamTotal);
    }

    if (frameState.hasSecondData) {
        frameState.modifiedMultiFrame = true;
        for (var ccIdx = 0; ccIdx < outputChunks.length; ccIdx++) {
            frameState.multiFrameOut.push(outputChunks[ccIdx]);
        }
    } else {
        frameState.modifiedSingleFrame = true;
        setVar("response.event.current.content", outputChunks.length > 0 ? (outputChunks.join("\n\n") + "\n\n") : "");
    }

    return isFinished;
}

function handleDoneSentinelFrame(frameState) {
    if (getVar("concurrency_slot_released") !== "true") {
        setVar("release_concurrency_slot", "true");
        setVar("concurrency_slot_released", "true");
    }
    updateArmorBuffer("", true);

    var reqFmt = getVar("request_format") || "claude";
    var pendingFinish = getVar("pending_oai_finish_reason");

    if (getVar("stream_tokens_already_counted") !== "true") {
        var outChars = parseInt(getVar("stream_out_chars") || "0", 10);
        if (getVar("oai_awaiting_usage") === "true" || outChars > 0) {
            var fbCacheRead = parseInt(getVar("saved_stream_cached_tokens") || "0", 10);
            var fbCacheWrite = parseInt(getVar("saved_stream_cache_write_tokens") || "0", 10);
            var fbUncachedStr = getVar("saved_stream_uncached_prompt_tokens");
            var fbUncached = fbUncachedStr !== null
                ? parseInt(fbUncachedStr, 10)
                : Math.max(0, parseInt(getVar("saved_stream_prompt_tokens") || "0", 10) - fbCacheRead - fbCacheWrite);
            var fbComp = parseInt(getVar("saved_stream_completion_tokens") || "0", 10);
            var fbThink = parseInt(getVar("saved_stream_thinking_tokens") || "0", 10);
            if ((fbUncached + fbCacheRead + fbCacheWrite + fbComp) === 0) {
                var pChars = parseInt(getVar("prompt_char_len") || "0", 10);
                fbUncached = Math.max(1, Math.ceil(pChars / 4));
                fbComp = Math.max(1, Math.ceil(Math.max(1, outChars) / 4));
            }
            emitStreamTokenVariables(fbUncached, fbCacheRead, fbCacheWrite, fbComp, fbThink);
        }
    }

    if (reqFmt === "openai" && !getVar("oai_sent_final") && getVar("oai_awaiting_usage") === "true" && (targetName === "gemini" || routeFormat === "gemini")) {
        setVar("oai_sent_final", "true");
        var doneOaiChunks = [];
        if (getVar("client_requested_include_usage") === "true") {
            var dUncached = parseInt(getVar("uncached_prompt_tokens") || getVar("saved_stream_uncached_prompt_tokens") || "0", 10);
            var dCached = parseInt(getVar("cache_read_tokens") || getVar("saved_stream_cached_tokens") || "0", 10);
            var dComp = parseInt(getVar("completion_tokens") || getVar("saved_stream_completion_tokens") || "0", 10);
            var dThink = parseInt(getVar("thinking_tokens") || getVar("saved_stream_thinking_tokens") || "0", 10);
            doneOaiChunks.push("data: " + JSON.stringify({
                id: "chatcmpl-gem",
                object: "chat.completion.chunk",
                created: Math.floor(Date.now() / 1000),
                model: getVar("model") || "gemini",
                choices: [],
                usage: buildOpenAiStreamUsageObj(dUncached, dCached, 0, dComp, dThink)
            }));
        }
        doneOaiChunks.push("data: [DONE]");
        if (frameState.hasSecondData) {
            frameState.modifiedMultiFrame = true;
            for (var doIdx = 0; doIdx < doneOaiChunks.length; doIdx++) {
                frameState.multiFrameOut.push(doneOaiChunks[doIdx]);
            }
        } else {
            frameState.modifiedSingleFrame = true;
            setVar("response.event.current.content", doneOaiChunks.join("\n\n") + "\n\n");
        }
    } else if (reqFmt !== "openai" && targetName !== "claude" && routeFormat !== "anthropic") {
        if (reqFmt === "claude" && pendingFinish && getVar("sent_message_stop") !== "true") {
            setVar("sent_message_stop", "true");
            var doneUncached = parseInt(getVar("uncached_prompt_tokens") || getVar("saved_stream_uncached_prompt_tokens") || "0", 10);
            var doneCached = parseInt(getVar("cache_read_tokens") || getVar("saved_stream_cached_tokens") || "0", 10);
            var doneComp = parseInt(getVar("completion_tokens") || getVar("saved_stream_completion_tokens") || "0", 10);
            var doneStopChunks = buildDeferredClaudeStopChunks(pendingFinish, doneUncached, doneCached, doneComp);
            if (frameState.hasSecondData) {
                frameState.modifiedMultiFrame = true;
                for (var dsIdx = 0; dsIdx < doneStopChunks.length; dsIdx++) {
                    frameState.multiFrameOut.push(doneStopChunks[dsIdx]);
                }
            } else {
                frameState.modifiedSingleFrame = true;
                setVar("response.event.current.content", doneStopChunks.join("\n\n") + "\n\n");
            }
        } else if (frameState.hasSecondData) {
            frameState.modifiedMultiFrame = true;
        } else {
            frameState.modifiedSingleFrame = true;
            setVar("response.event.current.content", "");
        }
    } else if (frameState.hasSecondData) {
        frameState.multiFrameOut.push("data: [DONE]");
    }
}

function endsWithBlankSseSeparator(s) {
    if (!s || s.length < 2) {
        return false;
    }
    var n = s.length;
    if (s.charAt(n - 1) === "\n" && s.charAt(n - 2) === "\n") {
        return true;
    }
    if (n >= 4 && s.substring(n - 4) === "\r\n\r\n") {
        return true;
    }
    if (n >= 3 && s.substring(n - 3) === "\n\r\n") {
        return true;
    }
    return false;
}

function isStandaloneSseJsonLine(payload) {
    if (!payload) {
        return false;
    }
    if (payload === "[DONE]") {
        return true;
    }
    var first = payload.charAt(0);
    var last = payload.charAt(payload.length - 1);
    return (first === "{" && last === "}") || (first === "[" && last === "]");
}

function parseCoalescedSseEvents(text) {
    var events = [];
    var curEvt = "";
    var curData = [];
    var lines = text.split("\n");
    for (var i = 0; i < lines.length; i++) {
        var ln = lines[i];
        if (ln.length > 0 && ln.charAt(ln.length - 1) === "\r") {
            ln = ln.substring(0, ln.length - 1);
        }
        if (ln.length === 0) {
            if (curData.length > 0) {
                events.push({ evt: curEvt, data: curData.join("\n").trim(), completeBlock: true });
                curData = [];
            }
            curEvt = "";
        } else if (ln.indexOf("event:") === 0) {
            if (curData.length > 0) {
                events.push({ evt: curEvt, data: curData.join("\n").trim(), completeBlock: true });
                curData = [];
            }
            curEvt = ln.substring(6).trim();
        } else if (ln.indexOf("data:") === 0) {
            if (curData.length > 0 && isStandaloneSseJsonLine(curData[curData.length - 1])) {
                events.push({ evt: curEvt, data: curData.join("\n").trim(), completeBlock: true });
                curData = [];
                curEvt = "";
            }
            curData.push(ln.substring(5).trim());
        }
    }
    if (curData.length > 0) {
        events.push({
            evt: curEvt,
            data: curData.join("\n").trim(),
            completeBlock: endsWithBlankSseSeparator(text)
        });
    }
    return events;
}

function dispatchParsedSseEvent(parsedEvent, eventStr, eventType, frameState) {
    if (Array.isArray(parsedEvent)) {
        if (parsedEvent.length === 0) {
            recordStreamOutChars(eventStr.length);
            updateArmorBuffer(eventStr, true);
            return;
        }
        for (var arrIdx = 0; arrIdx < parsedEvent.length; arrIdx++) {
            var arrItem = parsedEvent[arrIdx];
            var arrItemStr = JSON.stringify(arrItem);
            if (arrItem && typeof arrItem === "object" && !Array.isArray(arrItem)) {
                dispatchParsedSseEvent(arrItem, arrItemStr, eventType, frameState);
            } else {
                recordStreamOutChars(arrItemStr.length);
                updateArmorBuffer(arrItemStr, true);
            }
        }
        return;
    }
    if (!parsedEvent || typeof parsedEvent !== "object") {
        recordStreamOutChars(eventStr.length);
        updateArmorBuffer(eventStr, true);
        return;
    }
    var requestFormat = getVar("request_format") || "claude";
    var tokensAlreadyCounted = getVar("stream_tokens_already_counted") === "true";
    var rawModel = getVar("model");
    var isFinished = false;

    if (requestFormat === "gemini") {
        isFinished = handleNativeGeminiFrame(parsedEvent, eventStr, tokensAlreadyCounted, frameState);
    } else if (requestFormat === "openai") {
        var oaiModelName = rawModel || "claude";
        if (!parsedEvent.choices && !parsedEvent.candidates && (targetName === "claude" || routeFormat === "anthropic" || parsedEvent.type)) {
            isFinished = handleAnthropicToOpenAiFrame(parsedEvent, oaiModelName, tokensAlreadyCounted, frameState);
        } else if (!parsedEvent.choices && (parsedEvent.candidates || parsedEvent.usageMetadata || targetName === "gemini")) {
            isFinished = handleGeminiToOpenAiFrame(parsedEvent, oaiModelName, tokensAlreadyCounted, frameState);
        } else {
            isFinished = handleNativeOpenAiFrame(parsedEvent, eventStr, tokensAlreadyCounted, frameState);
        }
    } else {
        var claudeModelName = rawModel || "unknown";
        if (targetName === "claude" || routeFormat === "anthropic") {
            isFinished = handleNativeClaudeFrame(parsedEvent, eventStr, eventType, tokensAlreadyCounted, frameState);
        } else {
            isFinished = handleTranscodedToClaudeFrame(parsedEvent, claudeModelName, tokensAlreadyCounted, frameState);
        }
    }

    if (isFinished && getVar("concurrency_slot_released") !== "true") {
        setVar("release_concurrency_slot", "true");
        setVar("concurrency_slot_released", "true");
    }
}

function findNextSseSep(text, startIdx) {
    if (!text) return null;
    var idxLf = text.indexOf("\n\n", startIdx);
    var idxCrLf = text.indexOf("\r\n\r\n", startIdx);
    var idxMix = text.indexOf("\n\r\n", startIdx);
    var bestIdx = -1;
    var bestLen = 0;
    if (idxLf !== -1) {
        bestIdx = idxLf;
        bestLen = 2;
    }
    if (idxCrLf !== -1 && (bestIdx === -1 || idxCrLf < bestIdx)) {
        bestIdx = idxCrLf;
        bestLen = 4;
    }
    if (idxMix !== -1 && (bestIdx === -1 || idxMix < bestIdx)) {
        bestIdx = idxMix;
        bestLen = 3;
    }
    return bestIdx === -1 ? null : { idx: bestIdx, len: bestLen };
}

function isTerminalResponsesEventName(name) {
    return name === "response.completed" || name === "response.incomplete" ||
           name === "response.failed" || name === "error";
}

function classifyResponsesFrameHeader(text) {
    if (!text) return "unknown";
    var head = text.length > 160 ? text.substring(0, 160) : text;
    var evtIdx = head.indexOf("event:");
    if (evtIdx !== -1) {
        var nlIdx = head.indexOf("\n", evtIdx);
        var evtName = (nlIdx !== -1 ? head.substring(evtIdx + 6, nlIdx) : head.substring(evtIdx + 6)).trim();
        if (evtName.length > 0) {
            return isTerminalResponsesEventName(evtName) ? "terminal" : "non_terminal";
        }
    }
    if (head.indexOf("\"response.completed\"") !== -1 ||
        head.indexOf("\"response.incomplete\"") !== -1 ||
        head.indexOf("\"response.failed\"") !== -1 ||
        head.indexOf("\"type\":\"error\"") !== -1 ||
        head.indexOf("\"type\": \"error\"") !== -1) {
        return "terminal";
    }
    return "unknown";
}

function isTerminalResponsesFrameStart(text) {
    return classifyResponsesFrameHeader(text) === "terminal";
}

function extractResponsesItemScanText(item) {
    if (!item || typeof item !== "object") return "";
    var out = [];
    var t = item.type;
    if (t === "message" && Array.isArray(item.content)) {
        for (var i = 0; i < item.content.length; i++) {
            var part = item.content[i];
            if (!part || typeof part !== "object") continue;
            if (part.type === "output_text" && typeof part.text === "string" && part.text.length > 0) {
                out.push(part.text);
            } else if (part.type === "refusal" && typeof part.refusal === "string" && part.refusal.length > 0) {
                out.push(part.refusal);
            }
        }
    } else if (t === "function_call" && typeof item.arguments === "string") {
        out.push(item.arguments);
    } else if (t === "custom_tool_call" && typeof item.input === "string") {
        out.push(item.input);
    } else if (t === "local_shell_call" && item.action) {
        try { out.push(JSON.stringify(item.action)); } catch (ignoreAction) {}
    } else if (t === "mcp_call") {
        if (typeof item.arguments === "string") out.push(item.arguments);
        if (typeof item.output === "string") out.push(item.output);
    }
    return out.join("\n");
}

function isValidResponsesUsageJson(jsonStr) {
    if (!jsonStr || jsonStr.length > 1024) return false;
    try {
        var u = JSON.parse(jsonStr);
        if (!u || typeof u !== "object" || Array.isArray(u)) return false;
        return typeof u.input_tokens === "number" && typeof u.output_tokens === "number";
    } catch (ignoreUsageErr) {
        return false;
    }
}

function advanceRootJsonDepth(combined, ovLen) {
    var seenData = getVar("rsp_root_seen_data") === "true";
    var started = getVar("rsp_root_started") === "true";
    var depth = parseInt(getVar("rsp_root_depth") || "0", 10) || 0;
    var inStr = parseInt(getVar("rsp_root_in_str") || "0", 10) || 0;
    var pos = ovLen;
    var len = combined.length;
    var rootComplete = false;

    if (!started) {
        if (!seenData) {
            var dPos = combined.indexOf("data:", Math.max(0, ovLen - 6));
            if (dPos === -1) {
                return false;
            }
            seenData = true;
            pos = Math.max(ovLen, dPos + 5);
        }
        var bPos = combined.indexOf("{", pos);
        if (bPos === -1) {
            setVar("rsp_root_seen_data", "true");
            return false;
        }
        started = true;
        depth = 1;
        inStr = 0;
        pos = bPos + 1;
    }

    while (pos < len) {
        var c = combined.charCodeAt(pos++);
        if (inStr === 2) {
            inStr = 1;
        } else if (inStr === 1) {
            if (c === 92) inStr = 2;
            else if (c === 34) inStr = 0;
        } else {
            if (c === 34) inStr = 1;
            else if (c === 123) depth++;
            else if (c === 125) {
                depth--;
                if (depth === 0) {
                    rootComplete = true;
                    break;
                }
            }
        }
    }

    if (rootComplete) {
        if (getVar("rsp_root_seen_data")) remVar("rsp_root_seen_data");
        if (getVar("rsp_root_started")) remVar("rsp_root_started");
        if (getVar("rsp_root_depth")) remVar("rsp_root_depth");
        if (getVar("rsp_root_in_str")) remVar("rsp_root_in_str");
        return true;
    }
    setVar("rsp_root_seen_data", "true");
    setVar("rsp_root_started", started ? "true" : "false");
    setVar("rsp_root_depth", String(depth));
    setVar("rsp_root_in_str", String(inStr));
    return false;
}

function scanOversizedResponsesChunk(chunk) {
    if (!chunk || chunk.length === 0) return false;
    var overlap = getVar("rsp_native_overlap") || "";
    var activeBuf = getVar("rsp_usage_active_buf") || "";
    var depth = parseInt(getVar("rsp_usage_depth") || "0", 10) || 0;
    var inStr = parseInt(getVar("rsp_usage_in_str") || "0", 10) || 0;
    var lastValid = getVar("rsp_usage_last_valid") || "";
    var combined = overlap + chunk;
    var ovLen = overlap.length;
    var pos = ovLen;
    var searchFrom = 0;
    var len = combined.length;

    while (pos < len) {
        if (depth > 0) {
            var ch = combined.charAt(pos);
            pos++;
            if (activeBuf.length < 1024) {
                activeBuf += ch;
            } else {
                depth = 0;
                activeBuf = "";
                inStr = 0;
                searchFrom = pos;
                continue;
            }
            if (inStr === 2) {
                inStr = 1;
            } else if (inStr === 1) {
                if (ch === "\\") inStr = 2;
                else if (ch === "\"") inStr = 0;
            } else {
                if (ch === "\"") inStr = 1;
                else if (ch === "{") depth++;
                else if (ch === "}") {
                    depth--;
                    if (depth === 0) {
                        if (isValidResponsesUsageJson(activeBuf)) {
                            lastValid = activeBuf;
                        }
                        activeBuf = "";
                        inStr = 0;
                        searchFrom = pos;
                    }
                }
            }
        } else {
            var uIdx = combined.indexOf("\"usage\"", searchFrom);
            if (uIdx === -1) break;
            searchFrom = uIdx + 7;
            var j = uIdx + 7;
            while (j < len && (combined.charAt(j) === " " || combined.charAt(j) === "\t" || combined.charAt(j) === "\r" || combined.charAt(j) === "\n")) {
                j++;
            }
            if (j < len && combined.charAt(j) === ":") {
                j++;
                while (j < len && (combined.charAt(j) === " " || combined.charAt(j) === "\t" || combined.charAt(j) === "\r" || combined.charAt(j) === "\n")) {
                    j++;
                }
                if (j < len && combined.charAt(j) === "{" && j >= ovLen) {
                    activeBuf = "{";
                    depth = 1;
                    inStr = 0;
                    pos = j + 1;
                    continue;
                }
            }
            pos = Math.max(pos, searchFrom);
        }
    }

    var rootComplete = advanceRootJsonDepth(combined, ovLen);
    var nextOverlap = len > 16 ? combined.substring(len - 16) : combined;
    setVar("rsp_native_overlap", nextOverlap);
    if (depth > 0 && activeBuf.length > 0) {
        setVar("rsp_usage_active_buf", activeBuf);
        setVar("rsp_usage_depth", String(depth));
        setVar("rsp_usage_in_str", String(inStr));
    } else {
        if (getVar("rsp_usage_active_buf")) remVar("rsp_usage_active_buf");
        if (getVar("rsp_usage_depth")) remVar("rsp_usage_depth");
        if (getVar("rsp_usage_in_str")) remVar("rsp_usage_in_str");
    }
    if (lastValid.length > 0) {
        setVar("rsp_usage_last_valid", lastValid);
    }
    return rootComplete;
}

function finalizeNativeResponsesTerminal(usageObj) {
    if (getVar("stream_tokens_already_counted") !== "true") {
        if (usageObj && typeof usageObj === "object" &&
            (typeof usageObj.input_tokens === "number" || typeof usageObj.output_tokens === "number")) {
            var inT = Math.max(0, parseInt(usageObj.input_tokens || 0, 10) || 0);
            var cachedT = (usageObj.input_tokens_details && typeof usageObj.input_tokens_details.cached_tokens === "number")
                ? Math.max(0, parseInt(usageObj.input_tokens_details.cached_tokens, 10) || 0) : 0;
            var uncachedIn = Math.max(0, inT - cachedT);
            var rawOutT = Math.max(0, parseInt(usageObj.output_tokens || 0, 10) || 0);
            var reasoningT = (usageObj.output_tokens_details && typeof usageObj.output_tokens_details.reasoning_tokens === "number")
                ? Math.max(0, parseInt(usageObj.output_tokens_details.reasoning_tokens, 10) || 0) : 0;
            var totalT = typeof usageObj.total_tokens === "number" ? (parseInt(usageObj.total_tokens, 10) || 0) : 0;
            var finalOut = normalizeOaiStreamOut(inT, rawOutT, reasoningT, totalT);
            emitStreamTokenVariables(uncachedIn, cachedT, 0, finalOut, reasoningT, false);
        } else {
            var estIn = Math.ceil((parseInt(getVar("prompt_char_len") || "0", 10) || 0) / 4);
            var estOut = Math.ceil((parseInt(getVar("stream_out_chars") || "0", 10) || 0) / 4);
            if ((estIn + estOut) > 0) {
                emitStreamTokenVariables(estIn, 0, 0, estOut, 0, false);
            }
        }
    }
    if (getVar("concurrency_slot_released") !== "true") {
        setVar("release_concurrency_slot", "true");
        setVar("concurrency_slot_released", "true");
    }
    updateArmorBuffer("", true);
}

function clearOversizedScannerVars() {
    var keys = [
        "rsp_native_overlap",
        "rsp_usage_active_buf",
        "rsp_usage_depth",
        "rsp_usage_in_str",
        "rsp_usage_last_valid",
        "rsp_root_seen_data",
        "rsp_root_started",
        "rsp_root_depth",
        "rsp_root_in_str",
        "rsp_obs_is_terminal",
        "rsp_obs_non_terminal"
    ];
    for (var i = 0; i < keys.length; i++) {
        if (getVar(keys[i]) !== null) {
            remVar(keys[i]);
        }
    }
}

function clearNativeResponsesObserverTemps() {
    clearOversizedScannerVars();
    if (getVar("rsp_obs_carry") !== null) remVar("rsp_obs_carry");
    if (getVar("rsp_delta_scanned_item") !== null) remVar("rsp_delta_scanned_item");
}

function finishOversizedResponsesBlock() {
    var isTerm = getVar("rsp_obs_is_terminal") === "true";
    var isNonTerm = getVar("rsp_obs_non_terminal") === "true";
    var finalUsageJson = getVar("rsp_usage_last_valid");
    var shouldFinalize = isTerm || (!isNonTerm && Boolean(finalUsageJson));
    var finalUsageObj = null;
    if (shouldFinalize && finalUsageJson) {
        try { finalUsageObj = JSON.parse(finalUsageJson); } catch (ignoreFinErr) {}
    }
    if (shouldFinalize) {
        clearNativeResponsesObserverTemps();
        finalizeNativeResponsesTerminal(finalUsageObj);
    } else {
        clearOversizedScannerVars();
        remVar("rsp_native_oversized");
    }
}

function enterOversizedResponsesBlock(text, chunkRaw) {
    var cls = classifyResponsesFrameHeader(text);
    setVar("rsp_native_oversized", "true");
    setVar("sse_frame_dropped", "false");
    setVar("rsp_obs_is_terminal", cls === "terminal" ? "true" : "false");
    setVar("rsp_obs_non_terminal", cls === "non_terminal" ? "true" : "false");
    flushHeldNativeResponsesStrictSync(chunkRaw);
    if (scanOversizedResponsesChunk(text)) {
        finishOversizedResponsesBlock();
    }
}

function flushHeldNativeResponsesStrictSync(chunkRaw) {
    var prevHeld = getVar("held_sse_frames") || "";
    if (prevHeld.length > 0) {
        setVar("response.event.current.content", prevHeld + (chunkRaw || ""));
        remVar("held_sse_frames");
        updateArmorBuffer("", true);
    }
}

function processSmallNativeResponsesBlock(block) {
    var lines = block.split("\n");
    var evtName = "";
    var dataParts = [];
    for (var i = 0; i < lines.length; i++) {
        var ln = lines[i];
        if (ln.length > 0 && ln.charAt(ln.length - 1) === "\r") {
            ln = ln.substring(0, ln.length - 1);
        }
        if (ln.indexOf("event:") === 0) {
            evtName = ln.substring(6).trim();
        } else if (ln.indexOf("data:") === 0) {
            dataParts.push(ln.substring(5).trim());
        }
    }
    var dataStr = dataParts.join("\n").trim();
    if (!dataStr) {
        return evtName.length > 0 ? "incomplete" : "empty";
    }
    if (dataStr === "[DONE]") return "empty";
    var parsed = null;
    try {
        parsed = JSON.parse(dataStr);
    } catch (ignoreParseErr) {
        return "incomplete";
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return "empty";
    var evType = (typeof parsed.type === "string" && parsed.type.length > 0) ? parsed.type : evtName;
    if (evType === "response.created" || evType === "response.in_progress") {
        return "parsed";
    }
    if (evType === "response.output_text.delta" ||
        evType === "response.reasoning_summary_text.delta" ||
        evType === "response.function_call_arguments.delta" ||
        evType === "response.custom_tool_call_input.delta") {
        var deltaText = typeof parsed.delta === "string" ? parsed.delta : "";
        if (deltaText.length > 0) {
            updateArmorBuffer(deltaText, false);
            recordStreamOutChars(deltaText.length);
            if (typeof parsed.item_id === "string" && parsed.item_id.length > 0) {
                var scanned = getVar("rsp_delta_scanned_item") || ",";
                var marker = "," + parsed.item_id + ",";
                if (scanned.indexOf(marker) === -1 && scanned.length + parsed.item_id.length + 1 <= 2048) {
                    setVar("rsp_delta_scanned_item", scanned + parsed.item_id + ",");
                }
            }
        }
        return "parsed";
    }
    if (evType === "response.output_item.done") {
        var item = parsed.item;
        var itemId = (item && typeof item.id === "string") ? item.id : "";
        var scannedItems = getVar("rsp_delta_scanned_item") || ",";
        var alreadyScanned = itemId.length > 0 && scannedItems.indexOf("," + itemId + ",") !== -1;
        if (item && !alreadyScanned) {
            var itemText = extractResponsesItemScanText(item);
            if (itemText.length > 0) {
                updateArmorBuffer(itemText, false);
                recordStreamOutChars(itemText.length);
            }
        }
        if (isStrictStreamArmorActive()) {
            updateArmorBuffer("", true);
        }
        return "parsed";
    }
    if (isTerminalResponsesEventName(evType)) {
        var respObj = (parsed.response && typeof parsed.response === "object") ? parsed.response : parsed;
        if (Array.isArray(respObj.output)) {
            var scannedAll = getVar("rsp_delta_scanned_item") || ",";
            for (var o = 0; o < respObj.output.length; o++) {
                var oItem = respObj.output[o];
                var oId = (oItem && typeof oItem.id === "string") ? oItem.id : "";
                if (oId.length > 0 && scannedAll.indexOf("," + oId + ",") !== -1) continue;
                var oText = extractResponsesItemScanText(oItem);
                if (oText.length > 0) {
                    updateArmorBuffer(oText, false);
                    recordStreamOutChars(oText.length);
                }
            }
        }
        finalizeNativeResponsesTerminal(respObj.usage || parsed.usage || null);
        clearNativeResponsesObserverTemps();
        return "terminal";
    }
    return "parsed";
}

function handleNativeResponsesFrame(chunkRaw) {
    if (!chunkRaw || chunkRaw.length === 0) return;
    if (getVar("stream_tokens_already_counted") === "true" && getVar("rsp_native_oversized") === "true") {
        flushHeldNativeResponsesStrictSync(chunkRaw);
        return;
    }
    var nativeFrameState = { hasSecondData: false, modifiedMultiFrame: false, modifiedSingleFrame: false };

    if (getVar("rsp_native_oversized") === "true") {
        flushHeldNativeResponsesStrictSync(chunkRaw);
        var prevOv = getVar("rsp_native_overlap") || "";
        var sepInOv = findNextSseSep(prevOv + chunkRaw, Math.max(0, prevOv.length - 3));
        if (sepInOv !== null) {
            var chunkEndIdx = Math.max(0, sepInOv.idx - prevOv.length);
            if (chunkEndIdx > 0) {
                scanOversizedResponsesChunk(chunkRaw.substring(0, chunkEndIdx));
            }
            finishOversizedResponsesBlock();
            var afterSepIdx = sepInOv.idx + sepInOv.len - prevOv.length;
            if (afterSepIdx < chunkRaw.length && getVar("stream_tokens_already_counted") !== "true") {
                handleNativeResponsesFrame(chunkRaw.substring(afterSepIdx));
            }
        } else if (scanOversizedResponsesChunk(chunkRaw)) {
            finishOversizedResponsesBlock();
        }
        return;
    }

    var obsCarry = getVar("rsp_obs_carry") || "";
    var obsBuf = obsCarry + chunkRaw;
    var cursor = 0;
    var enteredOversized = false;

    while (cursor < obsBuf.length) {
        var sep = findNextSseSep(obsBuf, cursor);
        if (sep === null) break;
        var block = obsBuf.substring(cursor, sep.idx);
        cursor = sep.idx + sep.len;
        if (block.length === 0) continue;
        if (block.length > 4096) {
            enteredOversized = true;
            enterOversizedResponsesBlock(block, chunkRaw);
            if (getVar("rsp_native_oversized") === "true" && getVar("stream_tokens_already_counted") !== "true") {
                finishOversizedResponsesBlock();
            }
        } else {
            processSmallNativeResponsesBlock(block);
        }
    }

    var rem = obsBuf.substring(cursor);
    if (rem.length === 0) {
        if (obsCarry.length > 0) remVar("rsp_obs_carry");
    } else if (rem.length > 4096) {
        enteredOversized = true;
        if (obsCarry.length > 0) remVar("rsp_obs_carry");
        enterOversizedResponsesBlock(rem, chunkRaw);
    } else {
        var remStatus = processSmallNativeResponsesBlock(rem);
        if (remStatus !== "incomplete") {
            if (obsCarry.length > 0) remVar("rsp_obs_carry");
        } else if (isTerminalResponsesFrameStart(rem)) {
            enteredOversized = true;
            if (obsCarry.length > 0) remVar("rsp_obs_carry");
            enterOversizedResponsesBlock(rem, chunkRaw);
        } else {
            setVar("rsp_obs_carry", rem);
        }
    }

    if (!enteredOversized) {
        applyStrictStreamArmorHold(chunkRaw, nativeFrameState);
    }
}

function isStrictStreamArmorActive() {
    if (getVar("propertyset.config.model_armor_strict_stream_sync") !== "true") {
        return false;
    }
    if (getVar("model_armor_response_enabled") === "false") {
        return false;
    }
    var tpl = getVar("model_armor_response_template") ||
              getVar("propertyset.config.model_armor_response_template") ||
              getVar("propertyset.config.model_armor_template") || "";
    return Boolean(tpl && tpl.toLowerCase() !== "none");
}

function applyStrictStreamArmorHold(originalRaw, frameState) {
    if (!isStrictStreamArmorActive()) {
        return;
    }
    var currentWire = (frameState.modifiedSingleFrame || (frameState.hasSecondData && frameState.modifiedMultiFrame))
        ? (getVar("response.event.current.content") || "")
        : (originalRaw || "");
    var prevHeld = getVar("held_sse_frames") || "";
    var combinedWire = prevHeld + currentWire;

    if (combinedWire.length >= 49152 && getVar("tmp_buffer_has_new") === "true" && getVar("buff_ready") !== "true") {
        updateArmorBuffer("", true);
    }

    if (getVar("buff_ready") === "true" || getVar("tmp_buffer_has_new") !== "true") {
        if (prevHeld.length > 0) {
            setVar("response.event.current.content", combinedWire);
            remVar("held_sse_frames");
        }
    } else {
        setVar("held_sse_frames", combinedWire);
        setVar("response.event.current.content", "");
    }
}

function findLineStartDataIndex(s) {
    if (!s) {
        return -1;
    }
    if (s.indexOf("data:") === 0) {
        return 0;
    }
    var lfIdx = s.indexOf("\ndata:");
    var crlfIdx = s.indexOf("\r\ndata:");
    if (lfIdx === -1 && crlfIdx === -1) {
        return -1;
    }
    if (lfIdx !== -1 && (crlfIdx === -1 || lfIdx < crlfIdx)) {
        return lfIdx + 1;
    }
    return crlfIdx + 2;
}

function hasTrailingNonEmptyLine(s, afterPos) {
    var nl = s.indexOf("\n", afterPos);
    if (nl === -1) {
        return false;
    }
    for (var i = nl + 1; i < s.length; i++) {
        var ch = s.charAt(i);
        if (ch !== "\r" && ch !== "\n" && ch !== " " && ch !== "\t") {
            return true;
        }
    }
    return false;
}

function normalizeSseLineEndingsAndBom(s) {
    if (!s) {
        return s;
    }
    var out = s;
    if (out.charCodeAt(0) === 0xFEFF) {
        out = out.substring(1);
    }
    if (out.indexOf("\r") !== -1) {
        out = out.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
    }
    return out;
}

function isSseCommentOrBlankOnly(s) {
    if (!s) {
        return true;
    }
    var lines = s.split("\n");
    for (var i = 0; i < lines.length; i++) {
        var ln = lines[i];
        if (ln.length === 0) {
            continue;
        }
        if (ln.charAt(0) === ":") {
            continue;
        }
        if (ln.trim().length === 0) {
            continue;
        }
        return false;
    }
    return true;
}

if (getVar("request_format") === "openai_responses" && getVar("upstream_protocol") === "responses_native") {
    handleNativeResponsesFrame(rawContent);
    return;
}

var prevPartialCarry = getVar("sse_partial_carry");
var normalizedRaw = normalizeSseLineEndingsAndBom(rawContent || "");
var effectiveRaw = prevPartialCarry ? (prevPartialCarry + normalizedRaw) : normalizedRaw;
if (prevPartialCarry) {
    remVar("sse_partial_carry");
}

var dataIdx = findLineStartDataIndex(effectiveRaw);
if (effectiveRaw && dataIdx !== -1) {
    var hasSecondData = Boolean(prevPartialCarry) ||
                        hasTrailingNonEmptyLine(effectiveRaw, dataIdx + 5);
    var frameState = {
        hasSecondData: hasSecondData,
        multiFrameOut: [],
        modifiedMultiFrame: Boolean(prevPartialCarry),
        modifiedSingleFrame: false
    };

    if (!hasSecondData) {
        var lineEnd = effectiveRaw.indexOf("\n", dataIdx + 5);
        var singleStr = (lineEnd !== -1 ? effectiveRaw.substring(dataIdx + 5, lineEnd) : effectiveRaw.substring(dataIdx + 5)).trim();
        var singleEvtType = "";
        if (dataIdx > 0) {
            var hdrSlice = effectiveRaw.substring(0, dataIdx);
            var evtPos = hdrSlice.indexOf("event:");
            if (evtPos !== -1) {
                var evtEnd = hdrSlice.indexOf("\n", evtPos);
                singleEvtType = (evtEnd !== -1 ? hdrSlice.substring(evtPos + 6, evtEnd) : hdrSlice.substring(evtPos + 6)).trim();
            }
        }
        if (singleStr === "[DONE]") {
            handleDoneSentinelFrame(frameState);
        } else if (singleStr) {
            var singleParsed = null;
            var singleParseFailed = false;
            try {
                singleParsed = JSON.parse(singleStr);
            } catch (singleErr) {
                singleParseFailed = true;
                if (!endsWithBlankSseSeparator(effectiveRaw) && effectiveRaw.length <= 65536) {
                    setVar("sse_partial_carry", effectiveRaw);
                    setVar("response.event.current.content", "");
                    return;
                }
                recordStreamOutChars(singleStr.length);
                updateArmorBuffer(singleStr, true);
                print("JSON Error: " + singleErr);
            }
            if (!singleParseFailed) {
                dispatchParsedSseEvent(singleParsed, singleStr, singleEvtType, frameState);
            }
        }
    } else {
        var sseEvents = parseCoalescedSseEvents(effectiveRaw);
        for (var fIdx = 0; fIdx < sseEvents.length; fIdx++) {
            var evObj = sseEvents[fIdx];
            var eventStr = evObj.data;
            if (!eventStr) {
                continue;
            }
            if (eventStr === "[DONE]") {
                handleDoneSentinelFrame(frameState);
            } else {
                var parsedEvent = null;
                var multiParseFailed = false;
                try {
                    parsedEvent = JSON.parse(eventStr);
                } catch (multiErr) {
                    multiParseFailed = true;
                    var isLastEv = (fIdx === sseEvents.length - 1);
                    if (isLastEv && !evObj.completeBlock) {
                        var carryRaw = (evObj.evt ? ("event: " + evObj.evt + "\n") : "") + "data: " + eventStr;
                        if (carryRaw.length <= 65536) {
                            setVar("sse_partial_carry", carryRaw);
                            frameState.modifiedMultiFrame = true;
                            break;
                        }
                    }
                    recordStreamOutChars(eventStr.length);
                    updateArmorBuffer(eventStr, true);
                    print("JSON Error: " + multiErr);
                }
                if (!multiParseFailed) {
                    dispatchParsedSseEvent(parsedEvent, eventStr, evObj.evt, frameState);
                }
            }
        }
    }

    if (getVar("stream_prompt_checkpointed") === null && getVar("stream_tokens_already_counted") !== "true") {
        if (getVar("propertyset.config.stream_prompt_checkpoint") !== "true") {
            setVar("stream_prompt_checkpointed", "skip");
        } else if (getVar("saved_stream_uncached_prompt_tokens") !== null || getVar("saved_stream_prompt_tokens") !== null || getVar("saved_stream_cached_tokens") !== null || getVar("saved_stream_cache_write_tokens") !== null) {
            var ckptCacheRead = parseInt(getVar("saved_stream_cached_tokens") || "0", 10);
            var ckptCacheWrite = parseInt(getVar("saved_stream_cache_write_tokens") || "0", 10);
            var ckptUncachedStr = getVar("saved_stream_uncached_prompt_tokens");
            var ckptUncached = ckptUncachedStr !== null
                ? parseInt(ckptUncachedStr, 10)
                : Math.max(0, parseInt(getVar("saved_stream_prompt_tokens") || "0", 10) - ckptCacheRead - ckptCacheWrite);
            if ((ckptUncached + ckptCacheRead + ckptCacheWrite) > 0) {
                emitStreamTokenVariables(ckptUncached, ckptCacheRead, ckptCacheWrite, 0, 0, true);
            }
        }
    }

    if (frameState.hasSecondData && frameState.modifiedMultiFrame) {
        setVar("response.event.current.content", frameState.multiFrameOut.length > 0 ? (frameState.multiFrameOut.join("\n\n") + "\n\n") : "");
    }

    applyStrictStreamArmorHold(rawContent, frameState);
} else if (effectiveRaw && !isSseCommentOrBlankOnly(effectiveRaw)) {
    if (!endsWithBlankSseSeparator(effectiveRaw) && effectiveRaw.length <= 65536) {
        setVar("sse_partial_carry", effectiveRaw);
        setVar("response.event.current.content", "");
    } else {
        recordStreamOutChars(effectiveRaw.length);
        updateArmorBuffer(effectiveRaw, true);
        applyStrictStreamArmorHold(rawContent, {
            hasSecondData: false,
            multiFrameOut: [],
            modifiedMultiFrame: false,
            modifiedSingleFrame: false
        });
    }
}

})();
