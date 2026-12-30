package dev.finalish.core.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Demo mode answers the people, groups, fields and template screens, and keeps edits. */
class DemoInterceptorTest {
    private val api = Network.api(OkHttpClient.Builder().addInterceptor(DemoInterceptor { true }).build())

    @Test fun peopleAndGroups() = runBlocking {
        assertEquals(6, api.accountUsers("acc-demo").data.size)
        assertEquals(4, api.members("acc-demo", "projects", "p1").data.size)
        val groups = api.groups("acc-demo").data
        assertEquals(listOf("Client", "Editors", "Sound team"), groups.map { it.name })
        assertEquals(3, api.groupUsers("acc-demo", "g1").data.size)
        assertEquals("editor", api.projectGroups("acc-demo", "p1").data.first().role)
        assertEquals("editor", api.workspaceGroups("acc-demo", "ws1").data.first().role)

        val g = api.createGroup("acc-demo", buildJsonObject { putJsonObject("data") { put("name", "Color"); put("emoji", "🎨") } }).data
        api.addGroupUsers("acc-demo", g.id, buildJsonObject { putJsonObject("data") { putJsonArray("user_ids") { add(JsonPrimitive("u2")) } } })
        assertEquals(1, api.groups("acc-demo").data.first { it.id == g.id }.memberCount)
        val renamed = api.updateGroup("acc-demo", g.id, buildJsonObject { putJsonObject("data") { put("name", "Grading"); put("emoji", "🎨") } }).data
        assertEquals("Grading", renamed.name)
        api.deleteGroup("acc-demo", g.id)
        assertTrue(api.groups("acc-demo").data.none { it.id == g.id })
    }

    @Test fun fieldsAndTemplates() = runBlocking {
        val fields = api.fieldDefinitions("acc-demo").data
        assertEquals(listOf("Exterior", "Interior", "Day", "Night"), fields.first { it.name == "Scene" }.options)
        val f = api.createFieldDefinition("acc-demo", buildJsonObject { putJsonObject("data") { put("field_type", "text"); put("name", "Lens") } }).data
        assertEquals("Lens", api.updateFieldDefinition("acc-demo", f.id, buildJsonObject { putJsonObject("data") { put("field_type", "text"); put("name", "Lens") } }).data.name)
        api.deleteFieldDefinition("acc-demo", f.id)
        assertEquals(fields.size, api.fieldDefinitions("acc-demo").data.size)
        assertEquals("Email · Time · bottom right", api.watermarkTemplates("acc-demo").data.first().summary)
        val created = api.createWatermarkTemplate(
            "acc-demo",
            buildJsonObject {
                putJsonObject("data") {
                    put("name", "Agency Cut")
                    putJsonArray("watermark_blocks") {
                        add(
                            buildJsonObject {
                                put("position", "top_left")
                                putJsonArray("data_points") {
                                    add(buildJsonObject { put("type", "email"); put("order", 1) })
                                }
                            },
                        )
                    }
                }
            },
        ).data
        assertEquals("Agency Cut", created.name)
        assertTrue(api.watermarkTemplates("acc-demo").data.any { it.id == created.id && it.name == "Agency Cut" })
        val updated = api.updateWatermarkTemplate(
            "acc-demo",
            created.id,
            buildJsonObject { putJsonObject("data") { put("name", "Agency Final") } },
        ).data
        assertEquals("Agency Final", updated.name)
        assertEquals("Agency Final", api.watermarkTemplates("acc-demo").data.first { it.id == created.id }.name)
        assertTrue(api.fileStatus("acc-demo", "x").data.uploadComplete == true)
    }

    @Test fun shareReviewersMembershipsAndBulkFiles() = runBlocking {
        // Secure share reviewers: initial list, invite, remove by user_id and by email.
        val initial = api.shareReviewers("acc-demo", "sh2").data
        assertEquals(2, initial.size)
        api.addShareReviewers(
            "acc-demo",
            "sh2",
            buildJsonObject {
                putJsonObject("data") {
                    put("message", "Please review")
                    put("notify_by_email", true)
                    putJsonObject("reviewers") {
                        putJsonArray("emails") { add(JsonPrimitive("guest@example.com")) }
                    }
                }
            },
        )
        assertEquals(3, api.shareReviewers("acc-demo", "sh2").data.size)
        api.removeShareReviewers(
            "acc-demo",
            "sh2",
            buildJsonObject {
                putJsonObject("data") {
                    putJsonObject("reviewers") {
                        putJsonArray("user_ids") { add(JsonPrimitive(initial.first().id!!)) }
                    }
                }
            },
        )
        assertEquals(2, api.shareReviewers("acc-demo", "sh2").data.size)
        api.removeShareReviewers(
            "acc-demo",
            "sh2",
            buildJsonObject {
                putJsonObject("data") {
                    putJsonObject("reviewers") {
                        putJsonArray("emails") { add(JsonPrimitive("guest@example.com")) }
                    }
                }
            },
        )
        assertEquals(1, api.shareReviewers("acc-demo", "sh2").data.size)

        // User memberships: groups, workspaces, and projects.
        val memberships = api.userMemberships("acc-demo", "u2").data
        assertTrue(memberships.any { it.type == "group" && it.name == "Editors" })
        assertTrue(memberships.any { it.type == "workspace" && it.role == "full_access" })
        assertTrue(memberships.any { it.type == "project" && it.role == "full_access" })

        // Bulk file get: returns 200 with file for known IDs and 404 entry for missing IDs.
        val bulk = api.bulkFiles(
            "acc-demo",
            buildJsonObject {
                putJsonObject("data") {
                    putJsonArray("file_ids") {
                        add(JsonPrimitive("v1"))
                        add(JsonPrimitive("missing-id"))
                    }
                }
            },
        ).data
        assertEquals(2, bulk.size)
        assertEquals(200, bulk[0].status)
        assertEquals("v1", bulk[0].file?.id)
        assertEquals(404, bulk[1].status)
        assertEquals(null, bulk[1].file)
    }
}
