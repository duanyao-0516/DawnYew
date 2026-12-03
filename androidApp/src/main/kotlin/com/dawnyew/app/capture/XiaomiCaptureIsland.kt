package com.dawnyew.app.capture

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import com.dawnyew.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Local HyperOS 3 template for an explicitly initiated, short-lived review. No bill data is exposed. */
internal object XiaomiCaptureIsland {
    private const val REVIEW_BUSINESS = "com.dawnyew.app.XIAOMI_REVIEW_BUSINESS"
    private const val ICON = "miui.focus.pic_review"
    private const val ACTION = "miui.focus.action_review"

    suspend fun pendingReviewExtras(context: Context, openReview: PendingIntent): Bundle? = withContext(Dispatchers.IO) {
        val business = approvedReviewBusiness(context) ?: return@withContext null
        val icon = Icon.createWithResource(context, R.drawable.ic_capture_shortcut)
        val action = Notification.Action.Builder(icon, "去核对", openReview).build()
        Bundle().apply {
            putBundle("miui.focus.pics", Bundle().apply { putParcelable(ICON, icon) })
            putBundle("miui.focus.actions", Bundle().apply { putParcelable(ACTION, action) })
            putString("miui.focus.param", reviewParameters(business).toString())
        }
    }

    // Both calls may cross process boundaries. Query each time to honor a revoked grant immediately.
    @Suppress("DEPRECATION")
    private fun approvedReviewBusiness(context: Context): String? {
        return try {
            val metadata = context.packageManager
                .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData ?: return null
            val business = metadata.getString(REVIEW_BUSINESS)?.takeIf { it.isNotBlank() } ?: return null
            if (Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) != 3) return null
            val args = Bundle().apply { putString("package", context.packageName) }
            val grant = context.contentResolver.call(
                Uri.parse("content://miui.statusbar.notification.public"), "canShowFocus", null, args
            )
            business.takeIf { grant?.getBoolean("canShowFocus") == true }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            // ROMs without the provider, disabled profiles and denied permissions use the original notification.
            null
        }
    }

    private fun reviewParameters(business: String): JSONObject {
        val icon = JSONObject().put("type", 1).put("pic", ICON)
        val largeIsland = JSONObject().put("imageTextInfoLeft", JSONObject()
            .put("type", 1)
            .put("picInfo", icon)
            .put("textInfo", JSONObject().put("title", "待核对")))
        val island = JSONObject()
            .put("islandProperty", 2)
            .put("islandTimeout", 120)
            .put("bigIslandArea", largeIsland)
            .put("smallIslandArea", JSONObject().put("picInfo", icon))
        val parameters = JSONObject()
            .put("protocol", 1)
            .put("business", business)
            .put("timeout", 2)
            .put("islandFirstFloat", true)
            .put("enableFloat", false)
            .put("filterWhenNoPermission", false)
            .put("param_island", island)
            .put("aodTitle", "记账待核对")
            .put("aodPic", ICON)
            .put("baseInfo", JSONObject().put("type", 2).put("title", "记账待核对").put("content", "DawnYew"))
            .put("picInfo", JSONObject().put("type", 1))
            .put("hintInfo", JSONObject()
                .put("type", 2)
                .put("content", "处理方式")
                .put("title", "核对这笔账目")
                .put("actionInfo", JSONObject().put("action", ACTION).put("clickWithCollapse", true)))
        return JSONObject().put("param_v2", parameters)
    }
}
