package dev.burooj.cockpitradio.command

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Handles instant volume and flashlight commands locally without any model or network. */
@Singleton
class AndroidDeviceActions
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : DeviceActions {
        override fun adjustVolume(mode: String): Boolean =
            runCatching {
                val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                when (mode.lowercase()) {
                    "up" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    "down" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    "mute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    "unmute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    else -> {
                        val pct = mode.toIntOrNull()?.coerceIn(0, 100) ?: return false
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val target = (max * pct) / 100
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                    }
                }
                true
            }.getOrDefault(false)

        override fun setFlashlight(on: Boolean): Boolean =
            runCatching {
                val cam = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val backWithFlash =
                    cam.cameraIdList.firstOrNull { id ->
                        val chars = cam.getCameraCharacteristics(id)
                        chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                    } ?: cam.cameraIdList.firstOrNull { id ->
                        cam.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    } ?: return false
                cam.setTorchMode(backWithFlash, on)
                true
            }.getOrDefault(false)
    }
