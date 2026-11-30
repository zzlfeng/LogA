package com.loga

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 自定义脱敏规则，允许宿主应用扩展额外的正则脱敏策略。
 */
fun interface SanitizeRule {
    fun apply(input: String): String
}

/**
 * 日志敏感信息脱敏器。
 * 默认对密码、验证码、token、Authorization / X-Token 等字段进行掩码处理，
 * 内置零分配快路径预检：普通日志不含敏感关键词特征时跳过全部 3 轮正则引擎；
 * 并支持通过 [addCustomRule] 注册业务侧自定义脱敏规则。
 */
object LogSanitizer {

    const val MASK = "***"

    private val customRules = CopyOnWriteArrayList<SanitizeRule>()

    private val SENSITIVE_KEYS_PATTERN =
        "(?:passwordSHA256|password_s_h_a256|oldPassword|newPassword|old_password|new_password|" +
            "password|passwd|pwd|accessToken|access_token|refreshToken|refresh_token|" +
            "verificationCode|verification_code|verifyCode|verify_code|authCode|auth_code|" +
            "smsCode|sms_code|captcha|secret|token)"

    // JSON 字段："password": "xxx" 或 \"password\":\"xxx\"
    private val jsonStringFieldRegex = Regex(
        """("?$SENSITIVE_KEYS_PATTERN"?\s*:\s*")([^"]*)(")""",
        RegexOption.IGNORE_CASE
    )

    // HTTP Header：Authorization: Bearer xxx 或 X-Token: xxx
    private val authHeaderRegex = Regex(
        """\b(Authorization\s*:\s*(?:Bearer\s+|Basic\s+)?|X-Token\s*:\s*)([^\s,;'"}\]]+)""",
        RegexOption.IGNORE_CASE
    )

    // Key=Value 或 Key: Value（不含引号的表单/URL/日志文本）
    private val kvFieldRegex = Regex(
        """\b($SENSITIVE_KEYS_PATTERN\s*[=:]\s*)([^\s,&;'"}\]]+)""",
        RegexOption.IGNORE_CASE
    )

    // 覆盖 SENSITIVE_KEYS_PATTERN 与 authHeaderRegex 中全部关键词的最小词根集
    private val FAST_CHECK_STEMS = arrayOf(
        "pass",
        "pwd",
        "token",
        "code",
        "captcha",
        "secret",
        "auth"
    )

    @JvmStatic
    fun addCustomRule(rule: SanitizeRule) {
        customRules.add(rule)
    }

    @JvmStatic
    fun clearCustomRules() {
        customRules.clear()
    }

    @JvmStatic
    fun sanitize(input: String): String {
        if (input.isEmpty()) return input

        var result = input
        if (mightContainBuiltInSensitiveKey(result)) {
            result = jsonStringFieldRegex.replace(result) { m ->
                "${m.groupValues[1]}$MASK${m.groupValues[3]}"
            }
            result = authHeaderRegex.replace(result) { m ->
                "${m.groupValues[1]}$MASK"
            }
            result = kvFieldRegex.replace(result) { m ->
                "${m.groupValues[1]}$MASK"
            }
        }

        if (customRules.isNotEmpty()) {
            for (rule in customRules) {
                result = try {
                    rule.apply(result)
                } catch (_: Throwable) {
                    result
                }
            }
        }
        return result
    }

    /**
     * 快速零分配预检：所有内置脱敏模式都必须同时包含 `:` 或 `=`，且包含至少一个敏感词根。
     */
    private fun mightContainBuiltInSensitiveKey(text: String): Boolean {
        if (text.indexOf(':') < 0 && text.indexOf('=') < 0) {
            return false
        }
        for (i in FAST_CHECK_STEMS.indices) {
            if (text.contains(FAST_CHECK_STEMS[i], ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
