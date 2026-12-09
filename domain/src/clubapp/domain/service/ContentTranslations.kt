package clubapp.domain.service

import clubapp.domain.port.ContentTranslator

data class BilingualText(val en: String, val zh: String)

private val han = Regex("\\p{IsHan}")
private val latin = Regex("\\p{IsLatin}")

suspend fun ContentTranslator.localize(texts: List<String>, limits: List<Int>): List<BilingualText> {
    val localized = texts.map { BilingualText(it, it) }.toMutableList()
    val chinese = texts.indices.filter { han.containsMatchIn(texts[it]) }
    val english = texts.indices.filter { it !in chinese && latin.containsMatchIn(texts[it]) }
    val toEnglish = chinese.takeIf { it.isNotEmpty() }?.let { translate(it.map(texts::get), "zh", "en") }
    val toChinese = english.takeIf { it.isNotEmpty() }?.let { translate(it.map(texts::get), "en", "zh") }
    toEnglish?.forEachIndexed { index, text ->
        val field = chinese[index]
        localized[field] = localized[field].copy(en = text.fit(limits[field], texts[field]))
    }
    toChinese?.forEachIndexed { index, text ->
        val field = english[index]
        localized[field] = localized[field].copy(zh = text.fit(limits[field], texts[field]))
    }
    return localized
}

private fun String.fit(limit: Int, original: String): String =
    trim().ifBlank { original }.take(limit).trimEnd { it.isHighSurrogate() }
