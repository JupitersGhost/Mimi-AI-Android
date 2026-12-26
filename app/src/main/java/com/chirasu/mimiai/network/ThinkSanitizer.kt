package com.chirasu.mimiai.network

object ThinkSanitizer {
    fun clean(text: String): String {
        var s = text
        while (true) {
            val start = s.indexOf("<think>", ignoreCase = true)
            if (start < 0) break
            val end = s.indexOf("</think>", startIndex = start + 7, ignoreCase = true)
            s = if (end >= 0) {
                s.removeRange(start, end + 8)
            } else {
                s.substring(0, start)
            }
        }
        s = s.replace("</think>", "", ignoreCase = true)
        s = s.replace("<think>", "", ignoreCase = true)
        return s.trimStart()
    }
}
