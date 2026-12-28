package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenSystemDialogTest {
    @Test fun classifyChinesePermissionButtons() {
        assertEquals(ScreenSystemDialog.Role.ALLOW,
            ScreenSystemDialog.classify("仅在使用该应用时允许"))
        assertEquals(ScreenSystemDialog.Role.ALLOW,
            ScreenSystemDialog.classify("仅这一次"))
        assertEquals(ScreenSystemDialog.Role.DENY,
            ScreenSystemDialog.classify("不允许"))
        assertEquals(ScreenSystemDialog.Role.DENY,
            ScreenSystemDialog.classify("拒绝"))
        assertEquals(ScreenSystemDialog.Role.DISMISS,
            ScreenSystemDialog.classify("取消"))
        assertEquals(ScreenSystemDialog.Role.DISMISS,
            ScreenSystemDialog.classify("稍后"))
    }

    @Test fun classifyEnglishAndUnknown() {
        assertEquals(ScreenSystemDialog.Role.ALLOW,
            ScreenSystemDialog.classify("Allow only while using the app"))
        assertEquals(ScreenSystemDialog.Role.DENY,
            ScreenSystemDialog.classify("Don't allow"))
        assertEquals(ScreenSystemDialog.Role.DISMISS,
            ScreenSystemDialog.classify("Cancel"))
        assertEquals(ScreenSystemDialog.Role.UNKNOWN,
            ScreenSystemDialog.classify("打开设置"))
        assertEquals(ScreenSystemDialog.Role.UNKNOWN,
            ScreenSystemDialog.classify(""))
        // Substring lookalikes must not classify.
        assertEquals(ScreenSystemDialog.Role.UNKNOWN,
            ScreenSystemDialog.classify("允许通知并继续"))
    }

    @Test fun genericConfirmLabelsNeverAllow() {
        for (label in listOf("确定", "确认", "同意", "OK", "ok", "Yes",
            "yes", "Agree", "agree")) {
            assertEquals(label, ScreenSystemDialog.Role.UNKNOWN,
                ScreenSystemDialog.classify(label))
        }
    }

    @Test fun systemWindowGate() {
        assertTrue(ScreenSystemDialog.isSystemWindow(
            "com.google.android.permissioncontroller", 1))
        assertTrue(ScreenSystemDialog.isSystemWindow(
            "com.android.systemui", 3))
        assertFalse(ScreenSystemDialog.isSystemWindow("com.example.app", 1))
        // A system window type alone does not qualify an unknown package.
        assertFalse(ScreenSystemDialog.isSystemWindow("com.example.app", 3))
        // Accessibility overlays never qualify, whoever owns them.
        assertFalse(ScreenSystemDialog.isSystemWindow("com.example.app", 4))
        assertFalse(ScreenSystemDialog.isSystemWindow(
            "com.google.android.permissioncontroller", 4))
        // IME / divider / magnification windows never qualify.
        assertFalse(ScreenSystemDialog.isSystemWindow("android", 2))
        assertFalse(ScreenSystemDialog.isSystemWindow("android", 5))
        assertFalse(ScreenSystemDialog.isSystemWindow("android", 6))
    }

    private fun candidate(label: String, pkg: String, type: Int) =
        ScreenSystemDialog.Candidate(label, pkg, type, "0,0,100,50")

    @Test fun planClicksUniqueSystemAllowWhenArmed() {
        val candidates = listOf(
            candidate("拒绝", "com.google.android.permissioncontroller", 1),
            candidate("仅这一次", "com.google.android.permissioncontroller", 1),
        )
        assertEquals(ScreenSystemDialog.Plan.Click(1),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, true, candidates))
    }

    @Test fun planRejectsThirdPartyOverlayImpersonatingDialog() {
        val candidates = listOf(
            candidate("允许", "com.evil.overlay", 4),
            candidate("允许", "com.evil.overlay", 3),
        )
        assertEquals(
            ScreenSystemDialog.Plan.Reject("REJECTED_NOT_FOUND", 0),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, true, candidates))
    }

    @Test fun planRejectsGenericConfirmInSystemWindow() {
        val candidates = listOf(
            candidate("确定", "com.android.packageinstaller", 1),
            candidate("OK", "android", 3),
        )
        assertEquals(
            ScreenSystemDialog.Plan.Reject("REJECTED_NOT_FOUND", 0),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, true, candidates))
    }

    @Test fun planFailClosedUnarmedZeroAndAmbiguous() {
        val one = listOf(
            candidate("允许", "com.google.android.permissioncontroller", 1))
        assertEquals(
            ScreenSystemDialog.Plan.Reject(
                "REJECTED_CONFIRMATION_REQUIRED", 0),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, false, one))
        assertEquals(
            ScreenSystemDialog.Plan.Reject("REJECTED_NOT_FOUND", 0),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, true, emptyList()))
        val two = one + candidate(
            "始终允许", "com.google.android.permissioncontroller", 1)
        assertEquals(
            ScreenSystemDialog.Plan.Reject("REJECTED_AMBIGUOUS", 2),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, true, two))
    }

    @Test fun planDenyDoesNotMatchAllow() {
        val candidates = listOf(
            candidate("不允许", "com.google.android.permissioncontroller", 1))
        assertEquals(ScreenSystemDialog.Plan.Click(0),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.DENY, true, candidates))
        assertEquals(
            ScreenSystemDialog.Plan.Reject("REJECTED_NOT_FOUND", 0),
            ScreenSystemDialog.plan(
                ScreenSystemDialog.Role.ALLOW, true, candidates))
    }

    @Test fun parseOp() {
        assertEquals(ScreenSystemDialog.Role.ALLOW,
            ScreenSystemDialog.parseOp("allow"))
        assertEquals(ScreenSystemDialog.Role.DENY,
            ScreenSystemDialog.parseOp(" DENY "))
        assertNull(ScreenSystemDialog.parseOp("observe"))
        assertNull(ScreenSystemDialog.parseOp("explode"))
    }
}
