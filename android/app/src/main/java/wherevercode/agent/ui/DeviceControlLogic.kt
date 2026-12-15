package wherevercode.agent.ui

import kotlin.math.floor
import kotlin.math.min

/**
 * 设备控制纯逻辑（截图 / 点击 / 状态，与 iOS DeviceControlLogic 同口径）。
 *
 * 数据来自 Hand device_admin 动作（screen_capture / screen_click /
 * device_status）的回包 args（Map<String, String>，见
 * HandClient.requestHandAdmin）。这里只做可单测的换算与摘要，不触网、
 * 不碰 View；失败文案由调用方原样显示服务端错误，不在这里编造成功。
 */
object DeviceControlLogic {

    /**
     * fitCenter 显示时图片在容器内的实际矩形（letterbox 后）。
     * 返回 [left, top, width, height]；任一尺寸非正返回 null。
     */
    fun displayedImageRect(
        viewWidth: Double,
        viewHeight: Double,
        imageWidth: Int,
        imageHeight: Int,
    ): DoubleArray? {
        if (viewWidth <= 0.0 || viewHeight <= 0.0 || imageWidth <= 0 || imageHeight <= 0) {
            return null
        }
        val scale = min(viewWidth / imageWidth, viewHeight / imageHeight)
        val width = imageWidth * scale
        val height = imageHeight * scale
        return doubleArrayOf(
            (viewWidth - width) / 2.0,
            (viewHeight - height) / 2.0,
            width,
            height,
        )
    }

    /**
     * 用户点在显示图上的位置 → 原图坐标（screen_click 的 x/y）。
     * 点在 letterbox 空白处、或尺寸无效时返回 null（不发点击）；
     * 贴边点钳到 [0, imageWidth-1] × [0, imageHeight-1]。
     */
    fun mapTapToImageCoords(
        tapX: Double,
        tapY: Double,
        viewWidth: Double,
        viewHeight: Double,
        imageWidth: Int,
        imageHeight: Int,
    ): Pair<Int, Int>? {
        val rect = displayedImageRect(viewWidth, viewHeight, imageWidth, imageHeight)
            ?: return null
        val (left, top, width, height) = rect
        if (tapX < left || tapX > left + width || tapY < top || tapY > top + height) {
            return null
        }
        val x = floor((tapX - left) / width * imageWidth).toInt()
            .coerceIn(0, imageWidth - 1)
        val y = floor((tapY - top) / height * imageHeight).toInt()
            .coerceIn(0, imageHeight - 1)
        return x to y
    }

    /**
     * screen_capture 回包里的 PNG base64。format 存在且不是 png、
     * 或 image_b64 缺失/为空时返回 null（调用方如实报错，不假装有图）。
     */
    fun screenshotBase64(args: Map<String, String>): String? {
        val format = args["format"]?.trim()?.lowercase()
        if (!format.isNullOrEmpty() && format != "png") return null
        return args["image_b64"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** device_status 回包摘要：只列已知字段，缺哪个就不写哪个。 */
    fun deviceStatusSummary(args: Map<String, String>): String {
        val lines = mutableListOf<String>()
        args["display_name"]?.takeIf { it.isNotBlank() }?.let { lines += "设备：$it" }
        args["platform"]?.takeIf { it.isNotBlank() }?.let { lines += "平台：$it" }
        args["hand_version"]?.takeIf { it.isNotBlank() }?.let { lines += "Hand 版本：$it" }
        args["uptime_seconds"]?.toDoubleOrNull()?.let {
            lines += "运行时长：${formatUptime(it)}"
        }
        args["agents_count"]?.takeIf { it.isNotBlank() }?.let { lines += "Agent 数：$it" }
        when (args["gui_available"]?.trim()?.lowercase()) {
            "true" -> lines += "屏幕控制：可用"
            "false" -> lines += "屏幕控制：不可用（该设备无 GUI 后端）"
        }
        args["events_pending"]?.takeIf { it.isNotBlank() }?.let { lines += "待处理事件：$it" }
        return if (lines.isEmpty()) {
            "服务端未返回状态字段。"
        } else {
            lines.joinToString("\n")
        }
    }

    /** 秒 → 「1 小时 2 分 3 秒」式短文案；负数按 0 处理。 */
    fun formatUptime(seconds: Double): String {
        val total = seconds.toLong().coerceAtLeast(0L)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val secs = total % 60
        return when {
            hours > 0 -> "$hours 小时 $minutes 分 $secs 秒"
            minutes > 0 -> "$minutes 分 $secs 秒"
            else -> "$secs 秒"
        }
    }
}
