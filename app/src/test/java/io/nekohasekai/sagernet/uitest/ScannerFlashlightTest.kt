package io.nekohasekai.sagernet.uitest

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import androidx.camera.core.TorchState
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ui.ScannerActivity
import io.nekohasekai.sagernet.ui.displayTorchState
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class ScannerFlashlightTest : UiTestBase() {
    @Test
    fun flashlightExposesItsNameActionAndReportedState() {
        val scanner = ui.launch<ScannerActivity>().get()
        val button = scanner.findViewById<ImageButton>(R.id.ivFlashlight)
        assertEquals("Flashlight", button.createAccessibilityNodeInfo().contentDescription)
        assertTrue(button.isClickable)
        for (state in listOf(null, TorchState.OFF, TorchState.ON, TorchState.OFF)) {
            button.displayTorchState(state)
            val node = button.createAccessibilityNodeInfo()
            assertEquals(state != null, node.isEnabled)
            assertEquals(state == TorchState.ON, node.isSelected)
            assertEquals(if (state == TorchState.ON) "On" else "Off", node.stateDescription)
        }
    }

    // 顶部栏曾是 FrameLayout 的第一个子视图，相机预览与取景框盖在上面接走点击：「从文件中导入」点了没反应
    @Test
    fun toolbarButtonsTakeTouchesAboveTheCameraPreview() {
        val scanner = ui.launch<ScannerActivity>().get()
        val button = scanner.findViewById<View>(R.id.action_import_file)
        val location = IntArray(2).also(button::getLocationInWindow)
        val x = location[0] + button.width / 2f
        val y = location[1] + button.height / 2f
        val root = scanner.window.decorView
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            MotionEvent.obtain(now, now, action, x, y, 0).also {
                root.dispatchTouchEvent(it)
                it.recycle()
            }
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // 启动时还会请求相机权限：取出全部已启动的 Activity，只看其中有没有文件选择
        val started = generateSequence { shadowOf(scanner).nextStartedActivityForResult?.intent?.action }.toList()
        assertTrue("$started", Intent.ACTION_GET_CONTENT in started)
    }
}
