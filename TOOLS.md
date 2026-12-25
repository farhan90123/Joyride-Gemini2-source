# TOOLS — Gemini-Compatible Android Tool Inventory

All tools are registered in `DefaultToolRegistry.kt` and exposed to Gemini via structured `functionDeclarations` JSON schemas. Total: **40 implemented tools**.

## Screen Observation & Verification (8)
| Tool | Requires Accessibility | Requires Capture | Status |
|---|---|---|---|
| `observe_screen` | Yes | Optional | Implemented |
| `analyze_screenshot` | No | Yes | Implemented |
| `get_current_app` | Yes | No | Implemented |
| `get_accessibility_tree` | Yes | No | Implemented |
| `find_ui_element` | Yes | No | Implemented |
| `capture_screen` | No | Yes | Implemented |
| `wait_for_ui_change` | Yes | Optional | Implemented |
| `verify_action` | Yes | Optional | Implemented |

## UI Interaction & Visual Overlays (14)
| Tool | Method | Status |
|---|---|---|
| `tap_element` | Semantic `ACTION_CLICK` with gesture fallback | Implemented |
| `tap_coordinates` | Gesture tap (pixel or normalized 0..1000) | Implemented |
| `long_press` | 600ms gesture press | Implemented |
| `double_tap` | Double gesture tap | Implemented |
| `swipe_screen` | Directional or coordinate swipe | Implemented |
| `scroll_screen` | Semantic `ACTION_SCROLL_*` with gesture fallback | Implemented |
| `drag_and_drop` | Continuous drag gesture | Implemented |
| `type_text` | `SkydiveEditor` (blocks password/sensitive fields) | Implemented |
| `edit_text_action` | `select_all`, `clear`, `backspace`, `delete`, `enter`, `tab` | Implemented |
| `press_back` | `GLOBAL_ACTION_BACK` | Implemented |
| `press_home` | `GLOBAL_ACTION_HOME` | Implemented |
| `open_recents` | `GLOBAL_ACTION_RECENTS` | Implemented |
| `show_annotation` | Floating pointer + banner (`SkydiveOverlays`) | Implemented |
| `clear_annotations` | Clears ink and banner overlays | Implemented |

## App Management (3)
| Tool | Method | Status |
|---|---|---|
| `list_installed_apps` | `PackageManager.queryIntentActivities` | Implemented |
| `open_app` | Exact package or fuzzy label launch | Implemented |
| `open_url` | `Intent.ACTION_VIEW` | Implemented |

## Device Controls (8)
| Tool | Method | Notes / Android Restrictions |
|---|---|---|
| `adjust_volume` | `AudioManager` | Supports get/set/up/down/mute/unmute |
| `media_control` | `AudioManager.dispatchMediaKeyEvent` | play/pause/toggle/next/previous |
| `set_brightness` | `Settings.System` | Opens `ACTION_MANAGE_WRITE_SETTINGS` if permission missing |
| `toggle_flashlight` | `CameraManager.setTorchMode` | Uses rear flash when present |
| `open_system_settings` | `Settings.ACTION_*` | Wi-Fi, Bluetooth, Display, Sound, Battery, Accessibility, App Info |
| `open_notifications` | `GLOBAL_ACTION_NOTIFICATIONS` | Requires Accessibility |
| `open_quick_settings` | `GLOBAL_ACTION_QUICK_SETTINGS` | Requires Accessibility |
| `get_device_status` | `BatteryManager`, `ConnectivityManager`, `StatFs` | Read-only device telemetry |

## Communication & Content (4)
| Tool | Risk Level | Status |
|---|---|---|
| `read_clipboard` | Safe | Implemented (respects Android background clipboard limits) |
| `write_clipboard` | Safe | Implemented |
| `share_content` | Safe | Implemented (`ACTION_SEND` chooser) |
| `prepare_message` | **Confirm Required** | Implemented (opens SMS draft; never auto-sends) |

## Files & Media (3)
| Tool | Method | Notes |
|---|---|---|
| `list_accessible_files` | Scoped storage dirs | App dir, Downloads, Documents |
| `find_files` | Substring search | Within accessible directories |
| `get_file_metadata` | `File` + `MimeTypeMap` | Respects Android scoped storage |
