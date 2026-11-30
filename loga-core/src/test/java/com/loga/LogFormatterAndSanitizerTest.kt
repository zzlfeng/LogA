package com.loga

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogFormatterAndSanitizerTest {

    @After
    fun tearDown() {
        LogSanitizer.clearCustomRules()
    }

    @Test
    fun formatAndParseSingleAndMultilineStackTrace() {
        val ts = 1763800000123L
        val e1 = LogEntry(
            timestampMillis = ts,
            level = LogLevel.INFO,
            tag = "MainActivity",
            threadName = "main",
            message = "Service connected"
        )
        val e2 = LogEntry(
            timestampMillis = ts + 50L,
            level = LogLevel.ERROR,
            tag = "NetworkClient",
            threadName = "io-worker",
            message = "Parse failed",
            throwableStack = "java.lang.IllegalStateException: bad payload\n\tat com.example.Test.run(Test.kt:42)"
        )

        val formatted = listOf(LogFormatter.format(e1), LogFormatter.format(e2)).joinToString("\n")
        val parsed = LogFormatter.parseLines(formatted.lineSequence())

        assertEquals(2, parsed.size)
        assertEquals(LogLevel.INFO, parsed[0].level)
        assertEquals("MainActivity", parsed[0].tag)
        assertEquals("main", parsed[0].threadName)
        assertEquals("Service connected", parsed[0].message)
        assertNull(parsed[0].throwableStack)

        assertEquals(LogLevel.ERROR, parsed[1].level)
        assertEquals("NetworkClient", parsed[1].tag)
        assertEquals("io-worker", parsed[1].threadName)
        assertEquals("Parse failed", parsed[1].message)
        assertNotNull(parsed[1].throwableStack)
        assertTrue(parsed[1].throwableStack!!.contains("IllegalStateException"))
        assertTrue(parsed[1].throwableStack!!.contains("Test.kt:42"))
    }

    @Test
    fun sanitizeMasksSensitiveFieldsAndSupportsCustomRules() {
        val rawJson = """{"cmd":"login","username":"alice","password":"mySecret123","passwordSHA256":"abcdef123456","accessToken":"tok_999","verificationCode":"482910"}"""
        val sanitizedJson = LogSanitizer.sanitize(rawJson)

        assertTrue(sanitizedJson.contains("\"cmd\":\"login\""))
        assertTrue(sanitizedJson.contains("\"username\":\"alice\""))
        assertFalse(sanitizedJson.contains("mySecret123"))
        assertFalse(sanitizedJson.contains("abcdef123456"))
        assertFalse(sanitizedJson.contains("tok_999"))
        assertFalse(sanitizedJson.contains("482910"))
        assertTrue(sanitizedJson.contains("\"password\":\"***\""))
        assertTrue(sanitizedJson.contains("\"passwordSHA256\":\"***\""))
        assertTrue(sanitizedJson.contains("\"accessToken\":\"***\""))
        assertTrue(sanitizedJson.contains("\"verificationCode\":\"***\""))

        val rawHeaders = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret, X-Token: rhqwneioca193yhew"
        val sanitizedHeaders = LogSanitizer.sanitize(rawHeaders)
        assertFalse(sanitizedHeaders.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(sanitizedHeaders.contains("rhqwneioca193yhew"))
        assertTrue(sanitizedHeaders.contains("Authorization: Bearer ***"))
        assertTrue(sanitizedHeaders.contains("X-Token: ***"))

        val rawQuery = "https://api.example.com/login?user=alice&password=123456&verify_code=8888"
        val sanitizedQuery = LogSanitizer.sanitize(rawQuery)
        assertTrue(sanitizedQuery.contains("user=alice"))
        assertFalse(sanitizedQuery.contains("123456"))
        assertFalse(sanitizedQuery.contains("8888"))

        // Custom rule: mask 11-digit phone number
        val phoneRegex = Regex("""\b1[3-9]\d{9}\b""")
        LogSanitizer.addCustomRule { input -> phoneRegex.replace(input, "1**********") }
        val customOut = LogSanitizer.sanitize("Calling phone 13812345678 now")
        assertFalse(customOut.contains("13812345678"))
        assertTrue(customOut.contains("1**********"))
    }
}
