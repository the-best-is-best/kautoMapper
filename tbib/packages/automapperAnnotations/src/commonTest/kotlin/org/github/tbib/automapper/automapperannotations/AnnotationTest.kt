package org.github.tbib.automapper.automapperannotations

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnnotationTest {
    private data class TargetModel(val name: String)

    @AutoMapper(to = TargetModel::class, reverse = true)
    private data class SourceModel(@AutoMapperName(to = "name") val sourceName: String)

    @Test
    fun annotationArgumentsArePortable() {
        val annotation = AutoMapper(TargetModel::class, reverse = true)
        assertEquals(TargetModel::class, annotation.to)
        assertTrue(annotation.reverse)
        assertEquals("name", AutoMapperName("name").to)
        assertEquals("Alice", SourceModel("Alice").sourceName)
    }
}