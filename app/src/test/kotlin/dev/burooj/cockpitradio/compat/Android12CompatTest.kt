package dev.burooj.cockpitradio.compat

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import com.danielealbano.androidremotecontrolmcp.data.model.OptionalToolPermission
import com.danielealbano.androidremotecontrolmcp.data.model.OptionalToolPermissions
import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("Android 12 compatibility helpers")
class Android12CompatTest {
    @Test
    fun `isAndroid12 matches API 31 and 32 only`() {
        assertFalse(isAndroid12(0))
        assertFalse(isAndroid12(Build.VERSION_CODES.R))
        assertTrue(isAndroid12(Build.VERSION_CODES.S))
        assertTrue(isAndroid12(Build.VERSION_CODES.S_V2))
        assertFalse(isAndroid12(Build.VERSION_CODES.TIRAMISU))
        assertFalse(isAndroid12(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    @Test
    fun `isBelowApi34 matches API 1 through 33 only`() {
        assertFalse(isBelowApi34(0))
        assertTrue(isBelowApi34(Build.VERSION_CODES.S))
        assertTrue(isBelowApi34(Build.VERSION_CODES.S_V2))
        assertTrue(isBelowApi34(Build.VERSION_CODES.TIRAMISU))
        assertFalse(isBelowApi34(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    @Test
    fun `foregroundServiceTypeSpecialUseCompat returns 0 below API 34`() {
        assertEquals(0, foregroundServiceTypeSpecialUseCompat(Build.VERSION_CODES.S))
        assertEquals(0, foregroundServiceTypeSpecialUseCompat(Build.VERSION_CODES.TIRAMISU))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            foregroundServiceTypeSpecialUseCompat(Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            foregroundServiceTypeSpecialUseCompat(0),
        )
    }

    @Test
    fun `accessibilityServiceFlagsCompat strips FLAG_INPUT_METHOD_EDITOR on Android 12`() {
        val flags =
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
        val on12 = accessibilityServiceFlagsCompat(flags, Build.VERSION_CODES.S)
        assertEquals(0, on12 and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR)
        assertEquals(AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS, on12 and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS)
        assertEquals(flags, accessibilityServiceFlagsCompat(flags, Build.VERSION_CODES.TIRAMISU))
        assertEquals(flags, accessibilityServiceFlagsCompat(flags, 0))
    }

    @Test
    fun `telephony feature checks fall back to FEATURE_TELEPHONY on Android 12`() {
        val pm = mockk<PackageManager>()
        every { pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) } returns true
        every { pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) } returns false
        every { pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING) } returns false

        assertTrue(hasCallingFeatureCompat(pm, Build.VERSION_CODES.S))
        assertTrue(hasCallingFeatureCompat(pm, Build.VERSION_CODES.S_V2))
        assertFalse(hasCallingFeatureCompat(pm, Build.VERSION_CODES.TIRAMISU))
        assertFalse(hasCallingFeatureCompat(pm, 0))

        assertTrue(hasMessagingFeatureCompat(pm, Build.VERSION_CODES.S))
        assertFalse(hasMessagingFeatureCompat(pm, Build.VERSION_CODES.TIRAMISU))
    }

    @Test
    fun `media permissions map to READ_EXTERNAL_STORAGE on Android 12`() {
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            readMediaPermissionCompat(Manifest.permission.READ_MEDIA_IMAGES, Build.VERSION_CODES.S),
        )
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            readMediaPermissionCompat(Manifest.permission.READ_MEDIA_VIDEO, Build.VERSION_CODES.S_V2),
        )
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            readMediaPermissionCompat(Manifest.permission.READ_MEDIA_AUDIO, Build.VERSION_CODES.S),
        )
        assertNull(readMediaPermissionCompat(null, Build.VERSION_CODES.S))
        assertEquals(
            Manifest.permission.READ_MEDIA_IMAGES,
            readMediaPermissionCompat(Manifest.permission.READ_MEDIA_IMAGES, Build.VERSION_CODES.TIRAMISU),
        )
        assertFalse(hasVisualUserSelectedCompat({ true }, Build.VERSION_CODES.S))
        assertFalse(hasVisualUserSelectedCompat({ true }, Build.VERSION_CODES.TIRAMISU))
        assertTrue(hasVisualUserSelectedCompat({ it == Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED }, 34))
        assertEquals(
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            requestMediaPermissionsCompat(
                listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO),
                includeVisualSelected = true,
                sdkInt = Build.VERSION_CODES.S,
            ),
        )
        assertEquals(
            emptyList<String>(),
            requestMediaPermissionsCompat(emptyList(), includeVisualSelected = true, sdkInt = Build.VERSION_CODES.S),
        )
        assertEquals(
            listOf(Manifest.permission.READ_MEDIA_IMAGES),
            requestMediaPermissionsCompat(
                listOf(Manifest.permission.READ_MEDIA_IMAGES),
                includeVisualSelected = true,
                sdkInt = Build.VERSION_CODES.TIRAMISU,
            ),
        )
        assertEquals(
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED),
            requestMediaPermissionsCompat(
                listOf(Manifest.permission.READ_MEDIA_IMAGES),
                includeVisualSelected = true,
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            ),
        )
    }

    @Test
    fun `registerReceiverCompat omits API 33 flags on Android 12`() {
        val context = mockk<Context>(relaxed = true)
        val receiver = mockk<android.content.BroadcastReceiver>()
        val filter = mockk<android.content.IntentFilter>()

        registerReceiverNotExportedCompat(context, receiver, filter, Build.VERSION_CODES.S)
        io.mockk.verify(exactly = 1) { context.registerReceiver(receiver, filter) }

        registerReceiverNotExportedCompat(context, receiver, filter, Build.VERSION_CODES.TIRAMISU)
        io.mockk.verify(exactly = 1) { context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) }

        registerReceiverExportedCompat(context, receiver, filter, "perm", null, Build.VERSION_CODES.S)
        io.mockk.verify(exactly = 1) { context.registerReceiver(receiver, filter, "perm", null) }
    }

    @Test
    fun `getParcelableExtraCompat uses legacy overload on Android 12`() {
        val intent = mockk<Intent>()
        @Suppress("DEPRECATION")
        every { intent.getParcelableExtra<android.net.Uri>("uri") } returns null
        every { intent.getParcelableExtra("uri", android.net.Uri::class.java) } returns null

        getParcelableExtraCompat(intent, "uri", android.net.Uri::class.java, Build.VERSION_CODES.S)
        @Suppress("DEPRECATION")
        io.mockk.verify(exactly = 1) { intent.getParcelableExtra<android.net.Uri>("uri") }

        getParcelableExtraCompat(intent, "uri", android.net.Uri::class.java, Build.VERSION_CODES.TIRAMISU)
        io.mockk.verify(exactly = 1) { intent.getParcelableExtra("uri", android.net.Uri::class.java) }
    }

    @Test
    fun `Android12TextEdits preserves existing text for append insert and replace`() {
        assertEquals("", Android12TextEdits.nodeActualText(isShowingHintText = true, text = "Search..."))
        assertEquals("abc", Android12TextEdits.nodeActualText(isShowingHintText = false, text = "abc"))
        assertEquals("hello world", Android12TextEdits.computeAppend("hello ", "world"))
        assertEquals("heXXllo", Android12TextEdits.computeInsert("hello", "XX", 2, "n1"))
        assertThrows(McpToolException.InvalidParams::class.java) {
            Android12TextEdits.computeInsert("hi", "x", 3, "n1")
        }
        assertEquals("a B c foo", Android12TextEdits.computeReplace("a foo c foo", "foo", "B", "n1"))
        assertThrows(McpToolException.NodeNotFound::class.java) {
            Android12TextEdits.computeReplace("abc", "xyz", "1", "n1")
        }
    }

    @Test
    fun `Android12UnsupportedTools hides listed tools on Android 12 only`() {
        val sample = setOf("example_api33_only_tool")
        assertEquals(sample, Android12UnsupportedTools.disabledForDevice(Build.VERSION_CODES.S, sample))
        assertEquals(sample, Android12UnsupportedTools.disabledForDevice(Build.VERSION_CODES.S_V2, sample))
        assertEquals(emptySet<String>(), Android12UnsupportedTools.disabledForDevice(Build.VERSION_CODES.TIRAMISU, sample))
        assertEquals(emptySet<String>(), Android12UnsupportedTools.disabledForDevice(0, sample))

        val effective12 =
            OptionalToolPermissions.effectivePermissions(
                stored = ToolPermissionsConfig(),
                granted = OptionalToolPermission.entries.toSet(),
                callingSupported = true,
                messagingSupported = true,
                sdkInt = Build.VERSION_CODES.S,
            )
        val effective13 =
            OptionalToolPermissions.effectivePermissions(
                stored = ToolPermissionsConfig(),
                granted = OptionalToolPermission.entries.toSet(),
                callingSupported = true,
                messagingSupported = true,
                sdkInt = Build.VERSION_CODES.TIRAMISU,
            )
        assertTrue(effective12.disabledTools.containsAll(Android12UnsupportedTools.UNSUPPORTED_TOOLS))
        Android12UnsupportedTools.UNSUPPORTED_TOOLS.forEach { tool ->
            assertFalse(effective13.disabledTools.contains(tool))
        }
    }
}
