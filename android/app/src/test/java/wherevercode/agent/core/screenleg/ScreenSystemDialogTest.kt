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

    @Test fun systemWindowGate() {
        assertTrue(ScreenSystemDialog.isSystemWindow(
            "com.google.android.permissioncontroller", 1))
        assertTrue(ScreenSystemDialog.isSystemWindow("com.example.app", 3))
        assertFalse(ScreenSystemDialog.isSystemWindow("com.example.app", 1))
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
