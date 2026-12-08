package app.heckit.ide.latherit

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/**
 * Seitenleisten-Modus: „Ausführen“ im Kontextmenü eines Editor-Tabs (Test-Suite, -Case, -Step, Last-Test) - der Test
 * läuft in der Ansicht dieses Tabs, ohne ihn zu wählen; das Ergebnis kommt als Mitteilung der IDE.
 *
 * Beim Rechtsklick auf einen Tab liefern die Daten den Tab unter der Maus, nicht den gewählten (das `TabLabel` reicht
 * die Daten seines `EditorComposite` weiter: `VIRTUAL_FILE` und `FILE_EDITOR`).
 */
class RunNodeAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) as? LatherItNodeFile
        e.presentation.isEnabledAndVisible = e.project != null && file?.kind in LatherItRun.RUNNABLE
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) as? LatherItNodeFile ?: return
        LatherItRun.start(project, file, e.getData(PlatformCoreDataKeys.FILE_EDITOR))
    }
}

object LatherItRun {
    /** Knotenarten, die sich ausführen lassen (wie `canRun` in src/stores/tests.ts) */
    val RUNNABLE = setOf("testSuite", "testCase", "testStep", "loadTest")

    private const val GROUP = "LatherIt"

    /**
     * Ansicht des Tabs suchen und dort starten. Hat die IDE den Tab noch nicht aufgebaut (nach dem Start nie gezeigt),
     * läuft der Test im Baum (Tool Window) - die Ergebnisse stehen dann dort.
     */
    fun start(project: Project, file: LatherItNodeFile, contextEditor: FileEditor?) {
        val editor = (contextEditor as? LatherItNodeEditor)?.takeIf { it.file == file }
            ?: project.service<FileEditorManager>().getAllEditors(file).filterIsInstance<LatherItNodeEditor>().firstOrNull()
        val view = editor?.view
            ?: LatherItSidebar.getInstance(project).navView?.takeIf { it.projectFile == file.projectFile }
        if (view == null) {
            notify(project, LatherItBundle.message("run.noView", file.name), NotificationType.WARNING)
            return
        }
        view.runNode(file.nodeId)
    }

    /** Ergebnis aus der Oberfläche (`run_finished`); [status] wie `RunStatus` in src/lib/testing/runner.ts oder `busy`. */
    fun finished(project: Project, projectFile: VirtualFile, nodeId: String, name: String, status: String) {
        val (key, type) = when (status) {
            "passed" -> "run.passed" to NotificationType.INFORMATION
            "failed" -> "run.failed" to NotificationType.ERROR
            "cancelled" -> "run.cancelled" to NotificationType.WARNING
            "busy" -> "run.busy" to NotificationType.WARNING
            else -> "run.done" to NotificationType.INFORMATION
        }
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
            .createNotification(LatherItBundle.message(key, name), type)
        if (status != "busy") {
            notification.addAction(NotificationAction.createSimpleExpiring(LatherItBundle.message("run.show")) {
                project.service<FileEditorManager>().openFiles
                    .firstOrNull { it is LatherItNodeFile && it.projectFile == projectFile && it.nodeId == nodeId }
                    ?.let { OpenFileDescriptor(project, it).navigate(true) }
            })
        }
        notification.notify(project)
    }

    private fun notify(project: Project, text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP).createNotification(text, type).notify(project)
    }
}
