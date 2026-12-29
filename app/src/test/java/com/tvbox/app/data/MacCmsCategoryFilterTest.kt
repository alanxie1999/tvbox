package com.tvbox.app.data

import com.tvbox.app.domain.ApiLine
import org.junit.Assert.assertEquals
import org.junit.Test

class MacCmsCategoryFilterTest {
    private val line = ApiLine(id = "test", name = "Test", baseUrls = listOf("https://example.test/"))

    @Test
    fun blocksSanjiAndEthicsCategoriesAndTheirMovies() {
        val response = MacCmsResponse(
            categories = listOf(
                CategoryDto(typeId = 1, typePid = 0, typeName = "电影"),
                CategoryDto(typeId = 2, typePid = 1, typeName = "动作片"),
                CategoryDto(typeId = 3, typePid = 0, typeName = "三级片"),
                CategoryDto(typeId = 4, typePid = 3, typeName = "港台"),
                CategoryDto(typeId = 5, typePid = 0, typeName = "伦理剧"),
                CategoryDto(typeId = 6, typePid = 0, typeName = "倫理電影"),
            ),
            list = listOf(
                VodDto(vodId = 11, typeId = 2, typeName = "动作片", vodName = "正常动作片"),
                VodDto(vodId = 12, typeId = 3, typeName = "三级片", vodName = "某片"),
                VodDto(vodId = 13, typeId = 4, typeName = "港台", vodName = "子分类影片"),
                VodDto(vodId = 14, typeId = 99, typeName = "伦理片", vodName = "无分类表影片"),
                VodDto(vodId = 15, typeId = 2, typeName = "动作片", vodName = "三级跳高手", vodClass = "动作"),
                VodDto(vodId = 16, typeId = 2, typeName = "动作片", vodName = "普通影片", vodClass = "三级"),
            ),
        )

        val paged = response.toPagedMovies(line)

        assertEquals(listOf(1, 2), paged.categories.map { it.id })
        assertEquals(listOf(11, 15), paged.movies.map { it.id })
    }
}
