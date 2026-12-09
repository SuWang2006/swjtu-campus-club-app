package clubapp.domain.service

import clubapp.domain.port.ContentTranslator

data class BilingualText(val en: String, val zh: String)

private val han = Regex("\\p{IsHan}")
private val latin = Regex("\\p{IsLatin}")

suspend fun ContentTranslator.localize(
    texts: List<String>, limits: List<Int>
): List<BilingualText> {
    val localized = texts.map { BilingualText(it, it) }.toMutableList()
    val chinese = texts.indices.filter { han.containsMatchIn(texts[it]) }
    val english = texts.indices.filter { it !in chinese && latin.containsMatchIn(texts[it]) }
    for ((indices, source, target) in listOf(Triple(chinese, "zh", "en"), Triple(english, "en", "zh"))) {
        if (indices.isEmpty()) continue
        val translations = translate(indices.map(texts::get), source, target)
            ?.takeIf { it.size == indices.size }
        translations?.forEachIndexed { index, text ->
            val field = indices[index]
            val translated = text.fit(limits[field], texts[field])
            localized[field] = if (target == "en") localized[field].copy(en = translated)
                else localized[field].copy(zh = translated)
        }
    }
    return localized
}

private fun String.fit(limit: Int, original: String): String =
    trim().ifBlank { original }.take(limit).trimEnd { it.isHighSurrogate() }
