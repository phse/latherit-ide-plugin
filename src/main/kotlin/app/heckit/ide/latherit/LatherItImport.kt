package app.heckit.ide.latherit

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Projektbaum › Rechtsklick auf eine WSDL- oder OpenAPI-Datei › „In LatherIt importieren“: Die Datei landet im
 * gewählten LatherIt-Projekt (bei mehreren wird gefragt, ohne eins wird eins angelegt). Den Import selbst macht
 * die Oberfläche (`importDefinition` wie im Import-Dialog), hier wird nur die Ansicht des Projekts geöffnet und
 * ihr der Auftrag geschickt.
 */
class ImportDefinitionAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        e.presentation.isEnabledAndVisible = e.project != null && !files.isNullOrEmpty() && files.all(LatherItImports::isDefinition)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.filter(LatherItImports::isDefinition).orEmpty()
        if (files.isEmpty()) return
        LatherItImports.chooseTarget(project, files.first()) { target -> LatherItImports.request(project, target, files.map { it.path }) }
    }
}

object LatherItImports {
    /** Wie viele Bytes vom Dateianfang reichen, um WSDL bzw. OpenAPI zu erkennen */
    private const val HEAD = 4096

    private val views = ConcurrentHashMap.newKeySet<LatherItView>()
    /** Aufträge für Projektdateien, deren Ansicht noch lädt (Datei-URL → Orte) */
    private val pending = ConcurrentHashMap<String, List<String>>()

    fun register(view: LatherItView) {
        views += view
        Disposer.register(view) { views -= view }
    }

    /** WSDL (Endung oder Namespace) oder OpenAPI/Swagger (JSON/YAML mit `openapi`/`swagger` am Anfang) */
    fun isDefinition(file: VirtualFile): Boolean {
        if (file.isDirectory || !file.isInLocalFileSystem || file.length == 0L) return false
        if (!candidateName(file.name)) return false
        if (file.name.lowercase().endsWith(".wsdl")) return true
        val head = runCatching { file.inputStream.use { String(it.readNBytes(HEAD), file.charset) } }.getOrNull() ?: return false
        return looksLikeDefinition(file.name, head)
    }

    /** Endung, bei der es eine WSDL/OpenAPI sein kann (keine LatherIt-Projektdatei) */
    internal fun candidateName(name: String): Boolean {
        val lower = name.lowercase()
        if (LatherItEditorProvider.isProjectFile(name)) return false
        return lower.endsWith(".wsdl") || listOf(".xml", ".json", ".yaml", ".yml").any(lower::endsWith)
    }

    /** Am Dateianfang erkennen: WSDL-Namespace bzw. Schlüssel `openapi`/`swagger` */
    internal fun looksLikeDefinition(name: String, head: String): Boolean {
        val lower = name.lowercase()
        if (lower.endsWith(".wsdl")) return true
        if (lower.endsWith(".xml")) return "schemas.xmlsoap.org/wsdl" in head || "www.w3.org/ns/wsdl" in head
        return Regex("""(^|[\s{,])["']?(openapi|swagger)["']?\s*:""", RegexOption.MULTILINE).containsMatchIn(head)
    }

    /** Zielprojekt: das einzige, nach Auswahl bei mehreren, sonst ein neues neben der Datei */
    fun chooseTarget(project: Project, source: VirtualFile, then: (VirtualFile) -> Unit) {
        if (DumbService.isDumb(project)) {
            Messages.showInfoMessage(project, LatherItBundle.message("importFile.indexing"), LatherItBundle.message("importFile.title"))
            return
        }
        val sidebar = LatherItSidebar.getInstance(project)
        val files = sidebar.allProjectFiles()
        when (files.size) {
            0 -> LatherItProjects.createForImport(project, source)?.let(then)
            1 -> then(files.first())
            else -> {
                val remembered = sidebar.projectFile()
                val base = project.guessProjectDir()
                val step = object : BaseListPopupStep<VirtualFile>(LatherItBundle.message("importFile.chooseProject"), files) {
                    override fun getTextFor(value: VirtualFile) = base?.let { VfsUtilCore.getRelativePath(value, it) } ?: value.path
                    override fun getDefaultOptionIndex() = files.indexOf(remembered).coerceAtLeast(0)
                    override fun onChosen(selectedValue: VirtualFile, finalChoice: Boolean): PopupStep<*>? {
                        // Erst nach dem Schließen des Popups öffnen (sonst holt es sich den Fokus zurück)
                        return doFinalStep { then(selectedValue) }
                    }
                }
                JBPopupFactory.getInstance().createListPopup(step).showCenteredInCurrentWindow(project)
            }
        }
    }

    /** Projekt öffnen (Editor-Tab bzw. Tool Window im Seitenleisten-Modus) und der Ansicht den Import schicken */
    fun request(project: Project, target: VirtualFile, locations: List<String>) {
        val sidebarOn = LatherItSidebar.getInstance(project).enabled
        if (sidebarOn) {
            LatherItSidebar.getInstance(project).showProject(target)
            ToolWindowManager.getInstance(project).getToolWindow(LatherItSidebar.TOOL_WINDOW_ID)?.activate(null)
        } else {
            OpenFileDescriptor(project, target).navigate(true)
        }
        val view = views.firstOrNull { it.canImport && it.projectFile == target }
        if (view != null) view.importDefinitions(locations) else pending.merge(target.url, locations) { a, b -> a + b }
    }

    fun takePending(project: Project, file: VirtualFile): List<String>? =
        if (project.isDisposed) null else pending.remove(file.url)
}
