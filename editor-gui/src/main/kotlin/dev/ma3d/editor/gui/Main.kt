package dev.ma3d.editor.gui

import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Desktop entry point.
 *
 * Modes:
 * - no arguments: open the editor window on the demo scene,
 * - `--scene <file>`: open the window on a saved scene,
 * - `--capture <png>` / `--capture-all <dir>`: render headlessly through
 *   [ImageComposeScene][androidx.compose.ui.ImageComposeScene] and exit
 *   (CI screenshots; no display required).
 */
public fun main(args: Array<String>) {
    val options =
        try {
            parseEditorArgs(args)
        } catch (e: IllegalArgumentException) {
            System.err.println("editor-gui: ${e.message}")
            System.err.println(editorUsage())
            exitProcess(2)
        }
    when {
        options.showHelp -> {
            println(editorUsage())
            return
        }
        options.captureAllDir != null -> {
            captureAllVariants(options.captureAllDir)
            return
        }
        options.captureFile != null -> {
            val state = EditorGuiState()
            val bytes = captureEditorPng(state, options.captureFile, options.width, options.height)
            println(
                "capture editor: ${options.width}x${options.height} -> ${options.captureFile} ($bytes bytes)",
            )
            return
        }
        else -> runEditorWindow(options)
    }
}

private fun runEditorWindow(options: EditorArgs) {
    application {
        val state =
            remember {
                EditorGuiState().also { created ->
                    // Real GPU viewport in the live window (Vulkan, then
                    // OpenGL, then the software rasterizer with the
                    // reason in the stats overlay). Headless captures
                    // keep the deterministic software source.
                    created.viewportBridge.connectSource(GpuViewportAdapter())
                }
            }
        val host =
            remember {
                AwtEditorHost(state) { exitApplication() }
            }
        if (options.sceneFile != null && state.sceneFile == null) {
            state.loadSceneFrom(options.sceneFile)
        }
        Window(
            onCloseRequest = { exitApplication() },
            title = state.windowTitle(),
            state = WindowState(width = 1600.dp, height = 1000.dp),
        ) {
            EditorApp(state = state, host = host)
        }
    }
}

/**
 * Window host: native AWT file dialogs for scene open/save and quit.
 * AWT dialogs are used instead of a Compose file picker so the module needs
 * no extra dependency; they are only reachable from the live window, never
 * from headless captures.
 */
private class AwtEditorHost(
    private val state: EditorGuiState,
    private val quit: () -> Unit,
) : EditorHost {
    override fun onHostAction(action: EditorAction) {
        when (action) {
            EditorAction.Quit -> quit()
            EditorAction.OpenScene -> {
                val file = chooseFile(load = true) ?: return
                state.loadSceneFrom(file.toPath())
            }
            EditorAction.SaveScene, EditorAction.SaveSceneAs -> {
                val file = chooseFile(load = false) ?: return
                state.saveSceneTo(file.toPath())
            }
            else -> Unit
        }
    }

    private fun chooseFile(load: Boolean): File? {
        val dialog =
            FileDialog(
                null as Frame?,
                if (load) "Open Scene" else "Save Scene",
                if (load) FileDialog.LOAD else FileDialog.SAVE,
            )
        dialog.file = if (load) "*.ma3dscene" else "scene.ma3dscene"
        dialog.isVisible = true
        val directory = dialog.directory ?: return null
        val name = dialog.file ?: return null
        return Path.of(directory, name).toFile()
    }
}
