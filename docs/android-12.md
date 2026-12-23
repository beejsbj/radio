# Android 12 (API 31–32) Compatibility

Radio's base app (Android Remote Control MCP) targets Android 13+ APIs in several places. Radio's test phone (Galaxy S10) runs Android 12 (API 31), so compatibility shims live in `app/src/main/kotlin/dev/burooj/cockpitradio/compat/`.

## Shims and fallbacks

- **PackageManager flag objects** (`PackageManagerCompat.kt`): uses the `Int` flag overloads on Android 12.
- **Accessibility input method & typing** (`AccessibilityInputMethodCompat.kt`, `Android12TextInput.kt`):
  - Android 12 lacks `AccessibilityService.onCreateInputMethod()` and `AccessibilityInputConnection`.
  - `McpAccessibilityService` strips `FLAG_INPUT_METHOD_EDITOR` on Android 12 and isolates `InputMethod` references behind `AccessibilityInputMethodCompat`.
  - `type_append_text`, `type_insert_text`, `type_replace_text`, and `type_clear_text` fall back to atomic `ACTION_SET_TEXT` on the target editable node (or its first editable descendant), preserving existing text where the tool contract requires it (ignoring hint text via `isShowingHintText`).
  - Non-editable targets without an editable descendant fail immediately instead of clicking through to a previously focused field.
  - `typing_speed` and `typing_speed_variance` have no effect on Android 12.
  - Non-empty password fields refuse `append`/`insert`/`replace` because `ACTION_SET_TEXT` cannot preserve masked text safely (`clear` and `set_text` still work).
  - If a field returns `false` from `ACTION_SET_TEXT` or reads back unchanged, the tool returns an explicit error.
- **Framework accessibility cache refresh** (`clearFrameworkNodeCacheCompat`):
  - `AccessibilityService.clearCache()` is API 33+. On Android 12 we call `refresh()` on each window root (or active root) as a cheap public fallback.
  - Deep WebView DOM changes may still return stale cached nodes on Android 12.
- **Reverse geocoding** (`reverseGeocodeCompat`): uses the blocking `Geocoder.getFromLocation` overload on `Dispatchers.IO`.
- **Calls & SMS** (`Android12Compat.kt`):
  - `hasCallingFeatureCompat` and `hasMessagingFeatureCompat` fall back to `PackageManager.FEATURE_TELEPHONY`.
  - `getPhoneNumberCompat` falls back to `TelephonyManager.createForSubscriptionId(subId).line1Number`.
  - `getParcelableExtraCompat` uses the legacy `getParcelableExtra(name)` overload.
  - `registerReceiverNotExportedCompat` / `registerReceiverExportedCompat` omit API 33 receiver flags.
- **Foreground service type** (`foregroundServiceTypeSpecialUseCompat`): returns `0` (`FOREGROUND_SERVICE_TYPE_NONE`) below API 34 instead of `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`.
- **Media permissions** (`Android12Compat.kt`, `AndroidManifest.xml`):
  - Maps `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, and `READ_MEDIA_AUDIO` to `READ_EXTERNAL_STORAGE` (declared with `android:maxSdkVersion="32"`).
  - Never reports `READ_MEDIA_VISUAL_USER_SELECTED` below API 34.
- **Notifications** (`isNotificationPermissionGrantedCompat`, `notifyIfPermittedCompat`): checks `NotificationManagerCompat.areNotificationsEnabled()` instead of `POST_NOTIFICATIONS` on Android 12.
  - Note: `services/shell/approval/ElevationApprovalNotifierImpl.kt` is left untouched while `:radio:termux` and `:radio:adb` work proceeds; it silently skips posting on Android 12 and cannot crash.

## Lint enforcement

- `app/build.gradle.kts` sets `error += "NewApi"` inside `lint { }` at `minSdk = 31`.
- `.github/workflows/ci.yml` runs `:app:lintGmsDebug`, failing CI on any `NewApi` (or other lint) error.

## Tools hidden on Android 12

`Android12UnsupportedTools.UNSUPPORTED_TOOLS` is the single source of truth wired into `OptionalToolPermissions.effectivePermissions()` (and covered by `Android12CompatTest`).

**Currently hidden: none.** All 97 MCP tools register on Android 12 with the shims above; none of the tested tools proved incompatible with API 31. Any tool later found genuinely unsupported on Android 12 should be added to `Android12UnsupportedTools.UNSUPPORTED_TOOLS` and listed here.

## S10 verification summary

Run with `tools/verify-android-12.sh` (97 tools registered, prefix `android_`):

- **Core proofs (11/11 passed, each verified via fresh screen read or image bytes):**
  - `open_app` (`com.android.settings`)
  - `scroll` (screen changed)
  - `tap_named_button` (`content_desc="Search settings"`, search field visible)
  - `type_append_text` (`"alpha"` verified in fresh screen read)
  - `type_insert_text` (`"BETA "` at offset 0 → `"BETA alpha"` verified in fresh screen read)
  - `type_replace_text` (`"alpha"` → `"gamma"` → `"BETA gamma"` verified in fresh screen read)
  - `type_clear_text` (text gone in fresh screen read)
  - `type_refuses_non_editable` (plainly returned error on `"Navigate up"`)
  - `press_back` (screen changed)
  - `notification_list` (read an invented `cmd notification post` notification)
  - `screenshot` (valid JPEG, 40,739 bytes)
- **Safe read-only sweep (26/26 passed, 1 skipped):**
  - Passed: `get_screen_state`, `find_nodes`, `wait_for_node`, `wait_for_idle`, `dismiss_keyboard`, `list_apps`, `list_storage_locations`, `list_files` (`builtin:downloads`, `builtin:pictures`, `builtin:music`), `list_cameras`, `list_camera_photo_resolutions`, `list_camera_video_resolutions`, `get_location`, `list_contact_accounts`, `search_contacts`, `list_contact_groups`, `list_phone_accounts`, `get_call_state`, `search_call_log`, `list_sms`, `list_calendars`, `search_calendar_events`, `get_shared_content`, `get_clipboard`, `shell_list`.
  - Skipped: `get_sim_phone_numbers` (registered; requires `confirm=true` to read device phone numbers).
- **Not invoked on the phone (destructive / side-effecting / unconfigured):**
  - `send_sms`, `place_call`, `answer_call`, `reject_call`, `end_call`, `create_*`/`update_*`/`delete_*`/`rename_*`/`respond_*` (contacts, calendar, files), `write_file`/`append_file`/`file_replace`/`download_from_url`/`share_file_via_web`, `set_clipboard`, `take_camera_photo`/`save_camera_photo`/`save_camera_video`, `notification_open`/`dismiss`/`snooze`/`action`/`reply`, `shell_exec`/`start`/`output`/`kill`, `open_uri`/`send_intent`/`close_app`/`lock_screen`, `long_press`/`double_tap`/`tap`/`swipe`/`pinch`/`custom_gesture`/`tap_node`/`long_click_node`/`perform_node_action`/`scroll_node`/`scroll_to_node`/`get_node_details`/`get_node_screenshots`/`open_notifications`/`open_quick_settings`/`press_home`/`press_key`/`press_recents`.
