package dev.finalish.core.i18n

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.finalish.R
import dev.finalish.core.feedback.DeviceInfo
import dev.finalish.core.feedback.FramePlan
import dev.finalish.core.media.ExifPeek
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MetadataField
import dev.finalish.core.network.PlanLimits
import dev.finalish.core.network.userMessage
import dev.finalish.core.notify.ActivityEvent
import dev.finalish.core.notify.ActivityEvent.Kind
import dev.finalish.core.util.Format
import dev.finalish.ui.notifications.headline
import dev.finalish.ui.viewer.formatLine
import dev.finalish.ui.viewer.prettyValue
import dev.finalish.ui.viewer.technicalFormat
import java.time.Instant
import java.util.Locale
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalizationTest {

    private fun localizedContext(tag: String): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(Locale.forLanguageTag(tag))
        return base.createConfigurationContext(cfg)
    }

    private fun event(kind: Kind, actors: List<String>, count: Int) = ActivityEvent(
        id = "e1", kind = kind, accountId = "a", projectId = "p", title = "Cut.mp4",
        actors = actors, count = count, at = "2026-10-01T10:00:00Z",
    )

    @Test fun notificationHeadlinesUseSingularOrPluralVerbAcrossAllSixLanguages() {
        val singleComments = event(Kind.Comments, listOf("Marco"), 5)
        val multiComments = event(Kind.Comments, listOf("Anna", "Luca", "Marco"), 5)
        val singleReplies = event(Kind.Replies, listOf("Marco"), 3)
        val multiReplies = event(Kind.Replies, listOf("Anna", "Marco"), 3)
        val singleLink = event(Kind.ShareViewed, listOf("Marco"), 1)
        val multiLink = event(Kind.ShareViewed, listOf("Anna", "Marco"), 2)
        val singleMention = event(Kind.Mention, listOf("Marco"), 1)
        val multiMention = event(Kind.Mention, listOf("Anna", "Marco"), 2)

        // Italian
        val it = localizedContext("it").resources
        assertTrue(headline(singleComments, it).contains("ha lasciato 5 commenti"))
        assertTrue(headline(multiComments, it).contains("hanno lasciato 5 commenti"))
        assertTrue(headline(singleReplies, it).contains("ti ha lasciato 3 risposte"))
        assertTrue(headline(multiReplies, it).contains("ti hanno lasciato 3 risposte"))
        assertTrue(headline(singleLink, it).contains("ha aperto il tuo link"))
        assertTrue(headline(multiLink, it).contains("hanno aperto il tuo link"))
        assertTrue(headline(singleMention, it).contains("ti ha menzionato"))
        assertTrue(headline(multiMention, it).contains("ti hanno menzionato"))

        // German
        val de = localizedContext("de").resources
        assertTrue(headline(singleComments, de).contains("hat 5 Kommentare"))
        assertTrue(headline(multiComments, de).contains("haben 5 Kommentare"))
        assertTrue(headline(singleReplies, de).contains("hat dir 3 Antworten"))
        assertTrue(headline(multiReplies, de).contains("haben dir 3 Antworten"))
        assertTrue(headline(singleLink, de).contains("hat deinen Link"))
        assertTrue(headline(multiLink, de).contains("haben deinen Link"))

        // Spanish
        val es = localizedContext("es").resources
        assertTrue(headline(singleComments, es).contains("dejó 5 comentarios"))
        assertTrue(headline(multiComments, es).contains("dejaron 5 comentarios"))
        assertTrue(headline(singleReplies, es).contains("te dejó 3 respuestas"))
        assertTrue(headline(multiReplies, es).contains("te dejaron 3 respuestas"))
        assertTrue(headline(singleLink, es).contains("abrió tu enlace"))
        assertTrue(headline(multiLink, es).contains("abrieron tu enlace"))

        // French
        val fr = localizedContext("fr").resources
        assertTrue(headline(singleComments, fr).contains("a laissé 5 commentaires"))
        assertTrue(headline(multiComments, fr).contains("ont laissé 5 commentaires"))
        assertTrue(headline(singleReplies, fr).contains("vous a laissé 3 réponses"))
        assertTrue(headline(multiReplies, fr).contains("vous ont laissé 3 réponses"))
        assertTrue(headline(singleLink, fr).contains("a ouvert votre lien"))
        assertTrue(headline(multiLink, fr).contains("ont ouvert votre lien"))

        // Portuguese (Brazil)
        val pt = localizedContext("pt-BR").resources
        assertTrue(headline(singleComments, pt).contains("deixou 5 comentários"))
        assertTrue(headline(multiComments, pt).contains("deixaram 5 comentários"))
        assertTrue(headline(singleReplies, pt).contains("deixou 3 respostas"))
        assertTrue(headline(multiReplies, pt).contains("deixaram 3 respostas"))
        assertTrue(headline(singleLink, pt).contains("abriu seu link"))
        assertTrue(headline(multiLink, pt).contains("abriram seu link"))

        // English keeps natural past tense for both
        val en = localizedContext("en").resources
        assertEquals("Marco left 5 comments on Cut.mp4", headline(singleComments, en))
        assertEquals("Marco and 2 others left 5 comments on Cut.mp4", headline(multiComments, en))
    }

    @Test fun formatRemainingUsesLocalizedShortUnits() {
        val now = Instant.parse("2026-10-13T12:00:00Z")
        val sevenDays = "2026-10-20T11:59:30Z"
        val fiveHours = "2026-10-13T16:10:00Z"
        val twentyMins = "2026-10-13T12:20:00Z"

        assertEquals("7d", Format.remaining(localizedContext("en"), sevenDays, now))
        assertEquals("7 g", Format.remaining(localizedContext("it"), sevenDays, now))
        assertEquals("5 h", Format.remaining(localizedContext("it"), fiveHours, now))
        assertEquals("20 min", Format.remaining(localizedContext("it"), twentyMins, now))
        assertEquals("7 T.", Format.remaining(localizedContext("de"), sevenDays, now))
        assertEquals("7 j", Format.remaining(localizedContext("fr"), sevenDays, now))
        assertEquals("7 d", Format.remaining(localizedContext("es"), sevenDays, now))
        assertEquals("7 d", Format.remaining(localizedContext("pt-BR"), sevenDays, now))
    }

    @Test fun planLimitsCoversAllFreeMissingFeaturesAndFrenchHasNoFixedArticle() {
        val itCtx = localizedContext("it")
        for (feature in PlanLimits.FREE_MISSING) {
            val label = PlanLimits.label(itCtx, feature)
            assertNotEquals("Expected localized label for $feature", feature.replace('_', ' '), label)
        }
        val frCtx = localizedContext("fr")
        val msg = PlanLimits.message(frCtx, listOf("restricted_projects", "custom_branding"))
        assertFalse(msg, msg.contains("pas les "))
        assertTrue(msg, msg.contains("projets restreints"))
        assertTrue(msg, msg.contains("personnalisation de marque"))
    }

    @Test fun networkUserMessageUsesLocalizedErrorsForGenericHttpAndPreservesAdobeLinkCheck() {
        val itCtx = localizedContext("it")
        fun httpError(code: Int, detail: String): HttpException {
            val body = """{"errors":[{"detail":"$detail"}]}""".toResponseBody("application/json".toMediaType())
            return HttpException(Response.error<Any>(code, body))
        }

        assertEquals(itCtx.getString(R.string.core_error_session_expired), httpError(401, "Unauthorized").userMessage(itCtx))
        assertEquals(itCtx.getString(R.string.core_error_forbidden), httpError(403, "Forbidden").userMessage(itCtx))
        assertEquals(itCtx.getString(R.string.core_error_not_found), httpError(404, "Not found").userMessage(itCtx))
        assertEquals(itCtx.getString(R.string.core_error_http, 502), httpError(502, "Bad Gateway").userMessage(itCtx))

        // Preserve explicit detection for unlinked Frame.io accounts (ProjectsTab.kt)
        val unlinked = httpError(401, "Frame user is not linked to an Adobe ID").userMessage(itCtx)
        assertTrue(unlinked, unlinked.contains("linked to an Adobe ID", ignoreCase = true))
    }

    @Test fun audioExifMetadataAndDeviceInfoLabelsAreLocalized() {
        val itRes = localizedContext("it").resources
        val deRes = localizedContext("de").resources

        // ExifPeek
        assertEquals("Fotocamera", itRes.getString(ExifPeek.labelRes("Camera")!!))
        assertEquals("Obiettivo", itRes.getString(ExifPeek.labelRes("Lens")!!))

        // Audio channels & bit depth
        val audio = Asset(
            id = "a1", name = "mix.wav", mediaType = "audio/wav",
            metadata = listOf(
                MetadataField(fieldType = "text", name = "Audio Codec", value = JsonPrimitive("PCM")),
                MetadataField(fieldType = "number", name = "Audio Sample Rate", value = JsonPrimitive(48000)),
                MetadataField(fieldType = "number", name = "Audio Bit Depth", value = JsonPrimitive(24)),
                MetadataField(fieldType = "number", name = "Audio Channels", value = JsonPrimitive(6)),
            ),
        )
        assertEquals("PCM · 48 kHz · 6 can.", technicalFormat(audio, itRes))
        assertEquals("PCM · 48 kHz · 6 Kan.", technicalFormat(audio, deRes))
        assertEquals("48 kHz · 24 bit · 6 can.", formatLine(audio, itRes))
        assertEquals("48 kHz · 24 Bit · 6 Kan.", formatLine(audio, deRes))

        // MetadataEditors prettyValue
        val toggleYes = MetadataField(fieldType = "toggle", name = "Approved", value = JsonPrimitive(true))
        val toggleNo = MetadataField(fieldType = "toggle", name = "Approved", value = JsonPrimitive(false))
        val bitDepth = MetadataField(fieldType = "number", name = "Bit Depth", value = JsonPrimitive(24))
        assertEquals("Sì", toggleYes.prettyValue(itRes))
        assertEquals("Nein", toggleNo.prettyValue(deRes))
        assertEquals("24 bit", bitDepth.prettyValue(itRes))
        assertEquals("24 Bit", bitDepth.prettyValue(deRes))

        // DeviceInfo UI labels
        assertEquals("Schermata", itRes.getString(DeviceInfo.keyLabelRes("Screen at report")!!))
        assertEquals("Sin conexión", localizedContext("es").resources.getString(DeviceInfo.valueLabelRes("Network", "offline")!!))
        assertEquals("Non lo so", itRes.getString(DeviceInfo.valueLabelRes("Frame.io plan", FramePlan.Unknown.label)!!))
    }
}
