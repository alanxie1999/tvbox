package com.tvbox.app.domain

private val blockedKeywords = listOf("伦理", "电影解说")

private val blockedCategoryKeywords = listOf("三级", "三級", "伦理", "倫理", "写真", "寫真", "擦边", "擦邊", "两性", "兩性")

private val categoryNameSeparators = Regex("[\\s\\u3000·・\\-_/|\\[\\]【】()（）:：]+")

/**
 * True when a source category name is a blocked category (三级/伦理/写真/擦边/两性 variants).
 * Matches on the category dimension only, so ordinary titles are not affected.
 */
fun isBlockedCategoryName(vararg names: String?): Boolean {
    return names.any { name ->
        val normalized = name.orEmpty().replace(categoryNameSeparators, "")
        blockedCategoryKeywords.any { keyword -> normalized.contains(keyword, ignoreCase = true) }
    }
}

fun isBlockedContent(vararg fields: String?): Boolean {
    return fields.any { field ->
        val value = field.orEmpty()
        blockedKeywords.any { keyword -> value.contains(keyword, ignoreCase = true) }
    }
}
