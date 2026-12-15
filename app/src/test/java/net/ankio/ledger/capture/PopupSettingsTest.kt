package net.ankio.ledger.capture

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PopupSettingsTest {
    private val saved = ResultPopupConfig(
        ResultTemplate.C,
        ResultStyle(ResultSize.SMALL, 61, 15, 9, 4),
        ResultStyle(ResultSize.LARGE, 83, 18, 21, 9),
        ResultStyle(ResultSize.SMALL, 99, 21, 31, 14),
    )

    @Test fun defaultsAndDrafts() {
        val defaults = ResultPopupConfig.defaults()
        assertEquals(ResultTemplate.B, defaults.selected)
        assertEquals(ResultStyle(ResultSize.STANDARD, 70, 16, 32, 6), defaults.a)
        assertEquals(ResultStyle(ResultSize.STANDARD, 85, 16, 20, 6), defaults.style())
        assertEquals(ResultStyle(ResultSize.STANDARD, 95, 16, 16, 6), defaults.c)
        val encoded = saved.encode()
        val draft = saved.copy(selected = ResultTemplate.A).withStyle(ResultTemplate.A, defaults.a)
        assertEquals(saved.copy(a = defaults.a), draft.copy(selected = saved.selected))
        assertEquals(saved, ResultPopupConfig.decode(encoded))
        assertEquals(defaults, ResultPopupConfig.decode(null))
        assertEquals(defaults, ResultPopupConfig.decode("{bad"))
        val unknown = JSONObject(encoded).put("selected", "D")
        assertEquals(saved.copy(selected = ResultTemplate.B), ResultPopupConfig.decode(unknown.toString()))
    }

    @Test fun eachInvalidFieldFallsBackIndependently() {
        for (template in ResultTemplate.entries) {
            val original = saved.style(template)
            val default = ResultPopupConfig.defaultStyle(template)
            fun check(field: String, value: Any, expected: ResultStyle) {
                val json = JSONObject(saved.encode())
                json.getJSONObject(template.name).put(field, value)
                assertEquals("$template.$field=$value", saved.withStyle(template, expected), ResultPopupConfig.decode(json.toString()))
            }
            check("size", "XL", original.copy(size = default.size))
            check("size", JSONObject.NULL, original.copy(size = default.size))
            for (value in listOf(59, 101, 60.5, "61")) check("widthPercent", value, original.copy(widthPercent = default.widthPercent))
            for (value in listOf(13, 23)) check("textSp", value, original.copy(textSp = default.textSp))
            for (value in listOf(7, 33)) check("radiusDp", value, original.copy(radiusDp = default.radiusDp))
            for (value in listOf(2, 16)) check("durationSeconds", value, original.copy(durationSeconds = default.durationSeconds))
            for (value in listOf(60, 100)) check("widthPercent", value, original.copy(widthPercent = value))
            for (value in listOf(14, 22)) check("textSp", value, original.copy(textSp = value))
            for (value in listOf(8, 32)) check("radiusDp", value, original.copy(radiusDp = value))
            for (value in listOf(3, 15)) check("durationSeconds", value, original.copy(durationSeconds = value))
        }
    }
}
