package dev.finalish.ui.members

import dev.finalish.R
import dev.finalish.testing.FakeFrameio.Companion.page
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings › People in the account: roles are "admin" or "member", set on the account itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AccountPeopleTest : ViewModelTest() {
    private val owner = """{"role":"owner","user":{"id":"u0","name":"Owen"}}"""
    private val bo = """{"role":"member","user":{"id":"u2","name":"Bo"}}"""

    private fun bind(myRoles: String): MembersViewModel {
        frameio.on("GET accounts", page("""{"id":"acc","display_name":"Studio","roles":$myRoles}"""))
        frameio.on("GET accounts/acc/users", page(owner, bo))
        val vm = MembersViewModel(app, frameio.repository)
        vm.onEvent(MembersEvent.Bind("acc", ACCOUNT_SCOPE, "acc"))
        awaitValue(vm.state) { it.members != null }
        return vm
    }

    @Test fun `the account's people come from the account, with no groups`() {
        val vm = bind("""["admin"]""")
        assertEquals(listOf("owner", "member"), vm.state.value.members!!.map { it.role })
        assertTrue(frameio.calls.none { "groups" in it })
        assertEquals(true, awaitValue(vm.canManage) { it != null })
    }

    @Test fun `only owners and admins manage account roles`() {
        val vm = bind("""["member"]""")
        assertEquals(false, awaitValue(vm.canManage) { it != null })
    }

    @Test fun `making someone admin patches the account user`() {
        val vm = bind("""["owner"]""")
        frameio.on("PATCH accounts/acc/users/u2", "", code = 204)
        val messages = record(vm.messages)

        vm.onEvent(MembersEvent.SetRole(vm.state.value.members!![1], "admin"))

        assertTrue(frameio.bodies.any { it.first == "PATCH accounts/acc/users/u2" && "\"role\":\"admin\"" in it.second })
        val expected = app.getString(R.string.members_is_now_role, "Bo", app.getString(R.string.members_role_account_admin))
        assertEquals(listOf(expected), awaitValue(messages) { it.isNotEmpty() })
    }

    @Test fun `tapping an account member loads and dismisses their memberships`() {
        val vm = bind("""["owner"]""")
        frameio.on(
            "GET accounts/acc/users/u2/memberships",
            page(
                """{"type":"group","id":"g1","name":"Editors"}""",
                """{"type":"workspace","id":"ws1","name":"Commercial","role":"editor"}""",
                """{"type":"project","id":"p1","name":"Saltmarsh","role":"full_access"}""",
            ),
        )

        val member = vm.state.value.members!![1]
        vm.onEvent(MembersEvent.InspectMemberships(member))
        val loaded = awaitValue(vm.state) { it.inspectedMemberships != null }
        assertEquals("u2", loaded.inspectedUser?.user?.id)
        assertEquals(listOf("group", "workspace", "project"), loaded.inspectedMemberships!!.map { it.type })
        assertEquals(listOf(null, "editor", "full_access"), loaded.inspectedMemberships.map { it.role })

        vm.onEvent(MembersEvent.DismissMemberships)
        assertEquals(null, vm.state.value.inspectedUser)
        assertEquals(null, vm.state.value.inspectedMemberships)
    }

    @Test fun `memberships error can be retried`() {
        val vm = bind("""["owner"]""")
        frameio.on("GET accounts/acc/users/u2/memberships", """{"errors":[{"detail":"Unavailable"}]}""", code = 500)

        vm.onEvent(MembersEvent.InspectMemberships(vm.state.value.members!![1]))
        val failed = awaitValue(vm.state) { it.inspectedMembershipsError != null }
        assertEquals(null, failed.inspectedMemberships)

        frameio.on(
            "GET accounts/acc/users/u2/memberships",
            page("""{"type":"project","id":"p1","name":"Saltmarsh","role":"viewer"}"""),
        )
        vm.onEvent(MembersEvent.RetryMemberships)
        val recovered = awaitValue(vm.state) { it.inspectedMemberships != null }
        assertEquals(1, recovered.inspectedMemberships!!.size)
        assertEquals(null, recovered.inspectedMembershipsError)
    }
}
