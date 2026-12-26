package com.chirasu.mimiai.util

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechSanitizerTest {

    @Test
    fun `speakable strips markdown formatting and code blocks`() {
        val raw = "Hello **world**! Here is `var x = 1` and:\n```kotlin\nval y = 2\n```\nAll done."
        val result = SpeechOutput.speakable(raw)
        assertEquals("Hello world! Here is var x = 1 and: code block All done.", result)
    }

    @Test
    fun `speakable strips think tags`() {
        val raw = "<think>Let me reason about this...</think>The answer is 42."
        val result = SpeechOutput.speakable(raw)
        assertEquals("The answer is 42.", result)
    }

    @Test
    fun `speakable strips unclosed think tags during streaming`() {
        val raw = "<think>Still generating reasoning"
        val result = SpeechOutput.speakable(raw)
        assertEquals("", result)
    }

    @Test
    fun `speakable handles markdown links by keeping title`() {
        val raw = "Check out [the official documentation](https://example.com/docs) for details."
        val result = SpeechOutput.speakable(raw)
        assertEquals("Check out the official documentation for details.", result)
    }

    @Test
    fun `speakable strips citations and image references`() {
        val raw = "According to sources [1], [2, 3], Mimi is an AI companion. ![avatar](https://example.com/pic.png)"
        val result = SpeechOutput.speakable(raw)
        assertEquals("According to sources, Mimi is an AI companion.", result)
    }

    @Test
    fun `speakable cleans bullet lists and math`() {
        val raw = "Here are the options:\n* Option A\n* Option B\nFormula: \$E = mc^2\$ and \$x\$"
        val result = SpeechOutput.speakable(raw)
        assertEquals("Here are the options: Option A Option B Formula: E = mc^2 and x", result)
    }
}
