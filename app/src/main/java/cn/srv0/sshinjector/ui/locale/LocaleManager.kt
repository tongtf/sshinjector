package cn.srv0.sshinjector.ui.locale

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

object LocaleManager {
    const val LANGUAGE_SYSTEM = "system"
    const val LANGUAGE_CHINESE = "zh_CN"
    const val LANGUAGE_ENGLISH = "en"
    const val LANGUAGE_RUSSIAN = "ru"

    fun getDisplayLabel(
        langCode: String,
        context: Context,
    ): String =
        when (langCode) {
            LANGUAGE_SYSTEM -> context.getString(cn.srv0.sshinjector.R.string.language_system)
            LANGUAGE_CHINESE -> context.getString(cn.srv0.sshinjector.R.string.language_chinese)
            LANGUAGE_ENGLISH -> context.getString(cn.srv0.sshinjector.R.string.language_english)
            LANGUAGE_RUSSIAN -> context.getString(cn.srv0.sshinjector.R.string.language_russian)
            else -> langCode
        }

    fun applyLanguageBase(
        base: Context,
        langCode: String,
    ): Context {
        val locale =
            when (langCode) {
                LANGUAGE_CHINESE -> Locale.SIMPLIFIED_CHINESE
                LANGUAGE_ENGLISH -> Locale.ENGLISH
                LANGUAGE_RUSSIAN -> Locale.forLanguageTag("ru")
                // 跟随系统: 直接返回原 context。旧实现 `config.setLocale(Locale.getDefault())`
                // 会把系统 LocaleList (多语言偏好) 塌缩成单一 locale, 且 `createConfigurationContext`
                // 之后与系统语言变更脱钩 —— 系统模式下应当保持宿主配置不动。
                else -> return base
            }
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
