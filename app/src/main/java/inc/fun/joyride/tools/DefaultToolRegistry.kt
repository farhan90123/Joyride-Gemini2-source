package inc.`fun`.joyride.tools

/**
 * Factory registering all implemented, working Android tools for Gemini.
 */
object DefaultToolRegistry {
    fun create(): ToolRegistry = ToolRegistry(
        listOf(
            // Screen observation & verification
            ObserveScreenTool(),
            AnalyzeScreenshotTool(),
            GetCurrentAppTool(),
            GetAccessibilityTreeTool(),
            FindUiElementTool(),
            CaptureScreenTool(),
            WaitForUiChangeTool(),
            VerifyActionTool(),
            // UI interaction & visual overlays
            TapElementTool(),
            TapCoordinatesTool(),
            LongPressTool(),
            DoubleTapTool(),
            SwipeScreenTool(),
            ScrollScreenTool(),
            DragAndDropTool(),
            TypeTextTool(),
            EditTextActionTool(),
            PressBackTool(),
            PressHomeTool(),
            OpenRecentsTool(),
            ShowAnnotationTool(),
            ClearAnnotationsTool(),
            // App management
            ListInstalledAppsTool(),
            OpenAppTool(),
            OpenUrlTool(),
            // Device controls
            AdjustVolumeTool(),
            MediaControlTool(),
            SetBrightnessTool(),
            ToggleFlashlightTool(),
            OpenSystemSettingsTool(),
            OpenNotificationsTool(),
            OpenQuickSettingsTool(),
            GetDeviceStatusTool(),
            // Communication & content
            ReadClipboardTool(),
            WriteClipboardTool(),
            ShareContentTool(),
            PrepareMessageTool(),
            // Files & media (scoped storage)
            ListAccessibleFilesTool(),
            FindFilesTool(),
            GetFileMetadataTool()
        )
    )
}
