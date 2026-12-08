package dev.brahmkshatriya.echo.extension
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
class LocalizationTest {
    @Test fun translations() {
        assertEquals("Modalità prioritaria", Localization.text("Priority Mode", Locale.ITALIAN))
        assertEquals("Priority Mode", Localization.text("Priority Mode", Locale.ENGLISH))
        assertEquals("Priority Mode", Localization.text("Priority Mode", Locale.forLanguageTag("nl")))
        assertEquals("2nd Alternative Stream Extension", Localization.alternative(2, Locale.ENGLISH))
        assertEquals("Qualità 320", Localization.numbered("Quality {number}", 320, Locale.ITALIAN))
        for (lang in listOf("it", "fr", "es", "de", "pt", "ru", "pl", "tr", "ja", "zh", "ko", "ar")) {
            val locale = Locale.forLanguageTag(lang)
            assertNotEquals("Priority Mode", Localization.text("Priority Mode", locale))
            assertTrue(Localization.alternative(10, locale).contains("10"))
        }
    }
}
