package com.chirasu.mimiai.network

import org.json.JSONObject

/**
 * Android's [JSONObject.optString] does NOT return the fallback for a JSON `null`. It routes the
 * `JSONObject.NULL` sentinel through `String.valueOf(...)`, which yields the literal four-character
 * string "null". OpenAI-style streaming sends an opening chunk of
 * `{"delta":{"role":"assistant","content":null}}`, so every reply was getting "null" glued to the
 * front of it.
 *
 * This checks [JSONObject.isNull] first, which correctly treats both "key absent" and
 * "key present but JSON null" as empty.
 */
internal fun JSONObject.optStringOrEmpty(key: String): String =
    if (isNull(key)) "" else optString(key, "")
