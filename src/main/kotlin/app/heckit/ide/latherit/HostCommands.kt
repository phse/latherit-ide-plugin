package app.heckit.ide.latherit

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.find.FindManager
import com.intellij.find.findInProject.FindInProjectManager
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.EnvironmentUtil
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap

/** Fehler, deren Text die Oberfläche so anzeigen soll. */
class HostException(message: String) : Exception(message)

/**
 * Die Befehle, die in der Desktop-App das Rust-Backend ausführt (siehe src/lib/backend.ts) -
 * gleiche Namen, Parameter und Ergebnisse - plus Dialoge und Zwischenablage aus der IDE.
 * Die Mock-Server laufen in [MockServers].
 */
class HostCommands(
    private val project: Project,
    private val file: VirtualFile,
    private val mocks: MockServers,
    /** Die Oberfläche hat einen veralteten Stand und muss neu laden (siehe [writeTextFile]). */
    private val reload: () -> Unit = {},
    /** Die Oberfläche ist geladen und gezeichnet (Ladekreis ausblenden). */
    private val ready: () -> Unit = {},
    /** Seitenleisten-Modus: Knoten als eigenen Editor-Tab öffnen (siehe [LatherItSidebar]). */
    private val openNode: (node: LatherItSidebar.NodeInfo, preview: Boolean) -> Unit = { _, _ -> },
    /** Ein per Tab-Menü gestarteter Test ist fertig (siehe [LatherItRun]): Knoten-ID, Name, Status. */
    private val runFinished: (id: String, name: String, status: String) -> Unit = { _, _, _ -> },
    /** Testläufe in der Testansicht der IDE (siehe [LatherItTestConsole]); `null` in Tests */
    private val testConsole: LatherItTestConsole? = null,
    /** ⌘W: den eigenen Editor-Tab schließen (im Seitenleisten-Modus der Request-Tab, nicht die Projektdatei). */
    private val closeEditor: () -> Unit = { project.service<FileEditorManager>().closeFile(file) },
) {
    /** Aufgeklappte Knoten und Auswahl im Baum (siehe [LatherItTreeStates]). */
    private val treeStates get() = project.getService(LatherItTreeStates::class.java)

    private val gson = Gson()

    /** Dokumente, die gerade von dieser Oberfläche selbst geschrieben werden (nur auf dem EDT benutzt). */
    private val ownWrites = mutableSetOf<Document>()

    /** Stand jedes Dokuments (`modificationStamp`), den diese Oberfläche zuletzt gelesen oder geschrieben hat. */
    private val knownStamps = ConcurrentHashMap<Document, Long>()

    /**
     * Pfad der Projektdatei beim Öffnen des Tabs. Die Oberfläche kennt nur diesen; nach Umbenennen oder
     * Verschieben steht er weiter für [file], sonst entstünde unter dem alten Namen eine neue Datei.
     */
    private val startPath: Path = Path.of(file.path)

    private fun findFile(path: Path): VirtualFile? =
        if (path == startPath && file.isValid) file else LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)

    /** Die Änderung am Dokument stammt von dieser Oberfläche - nicht neu laden. */
    fun isOwnWrite(document: Document): Boolean = document in ownWrites

    fun run(command: String, args: JsonObject): CompletableFuture<Any?> = when (command) {
        "http_request" -> background { HttpBackend.execute(gson.fromJson(args.get("request"), HttpRequestData::class.java)) }
        "load_resource" -> background { HttpBackend.loadResource(args.string("url")) }
        "read_text_file" -> background { readTextFile(args.string("path")) }
        "write_text_file" -> background { writeTextFile(args.string("path"), args.string("content")); null }
        "system_info" -> background { systemInfo() }
        "tree_state_get" -> CompletableFuture.completedFuture(treeStates.get(file.url))
        "tree_state_set" -> { treeStates.set(file.url, args.string("state")); CompletableFuture.completedFuture(null) }
        "open_dialog" -> onEdt { openDialog(filters(args)) }
        "save_dialog" -> onEdt { saveDialog(args.optString("defaultPath"), filters(args)) }
        "clipboard_read" -> onEdt { CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor) ?: "" }
        "clipboard_write" -> onEdt { CopyPasteManager.getInstance().setContents(StringSelection(args.string("text"))); null }
        "open_url" -> background { BrowserUtil.browse(args.string("url")); null }
        // Projekte gehören im Plugin je zu einer Datei mit eigenem Tab (siehe LatherItProjects)
        "new_project" -> onEdt { LatherItProjects.createNew(project, file.parent); null }
        "open_project" -> onEdt { LatherItProjects.chooseAndOpen(project, file.parent); null }
        // ⌘W ohne offenen LatherIt-Tab: wie in der IDE den Editor (das Projekt) schließen
        "close_editor" -> onEdt { closeEditor(); null }
        "input_dialog" -> onEdt {
            Messages.showInputDialog(project, null, args.string("title"), null, args.optString("value"), null)
        }
        // ⇧⌘F im LatherIt-Tab: Find in Files der IDE mit dem dort markierten Text
        "ui_ready" -> onEdt { ready(); null }
        "test_run_started" -> onEdt { testConsole?.started(args.string("runId"), args.string("name")); null }
        "test_run_finished" -> onEdt {
            val messages = args.getAsJsonArray("messages")?.map { it.asString }.orEmpty()
            testConsole?.finished(args.string("runId"), messages, args.string("status")); null
        }
        "run_finished" -> onEdt { runFinished(args.string("id"), args.string("name"), args.string("status")); null }
        "open_node" -> onEdt { openNode(nodeInfo(args), args.get("preview")?.asBoolean == true); null }
        "sidebar_nodes" -> onEdt {
            val nodes = args.getAsJsonArray("nodes")?.map { nodeInfo(it.asJsonObject) }.orEmpty()
            LatherItSidebar.getInstance(project).syncNodes(file, nodes); null
        }
        "sidebar_module_on" -> onEdt { LatherItSidebar.getInstance(project).enableFor(file); null }
        "find_in_files" -> onEdt { findInFiles(args.string("text")); null }
        "open_project_path" -> onEdt { LatherItProjects.openPath(project, args.string("path")); null }
        "import_dialog" -> onEdt {
            val dialog = ImportDefinitionDialog(project)
            if (dialog.showAndGet()) dialog.result() else null
        }
        "new_rest_dialog" -> onEdt {
            val dialog = NewRestRequestDialog(project, args.get("url")?.asString.orEmpty())
            if (dialog.showAndGet()) dialog.result() else null
        }
        "import_soapui" -> onEdt { LatherItProjects.importSoapUi(project, file.parent); null }
        "mock_start" -> background { mocks.start(args.string("mockId"), args.int("port"), args.get("public")?.asBoolean == true) }
        "mock_stop" -> background { mocks.stop(args.string("mockId")); null }
        "mock_running" -> CompletableFuture.completedFuture(mocks.running())
        "mock_respond" -> background {
            mocks.respond(args.long("requestId"), gson.fromJson(args.get("response"), MockAnswer::class.java)); null
        }
        else -> CompletableFuture.failedFuture(HostException("Unbekannter Befehl: $command"))
    }

    // ---------- Dateien ----------

    /** Ist die Datei in der IDE geöffnet, gilt der Stand im Editor (auch ungespeichert). */
    private fun findInFiles(text: String) {
        val model = FindManager.getInstance(project).findInProjectModel.clone()
        if (text.isNotEmpty()) model.stringToFind = text
        FindInProjectManager.getInstance(project).findInProject(SimpleDataContext.getProjectContext(project), model)
    }

    private fun readTextFile(path: String): String {
        val file = findFile(Path.of(path)) ?: throw HostException("$path: Datei nicht gefunden")
        FileDocumentManager.getInstance().getCachedDocument(file)?.let { document ->
            return ApplicationManager.getApplication().runReadAction<String> {
                knownStamps[document] = document.modificationStamp
                document.text
            }
        }
        return HttpBackend.decode(file.contentsToByteArray(), null)
    }

    /**
     * Schreibt über das Dokument der IDE, wenn die Datei geöffnet ist (sonst würde die IDE einen Konflikt
     * zwischen Datei und Editor melden), andernfalls atomar wie die Desktop-App und meldet es dem VFS.
     *
     * Hat sich das Dokument seit dem letzten Lesen oder Schreiben dieser Oberfläche geändert (Text-Tab, Git,
     * zweiter LatherIt-Tab), wird nicht geschrieben, sondern neu geladen - sonst überschriebe das
     * verzögerte automatische Speichern die fremde Änderung mit dem alten Stand.
     */
    private fun writeTextFile(path: String, content: String) {
        val file = findFile(Path.of(path))
        val nioPath = file?.toNioPath() ?: Path.of(path)
        val document = file?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
        if (document != null) {
            val text = StringUtil.convertLineSeparators(content)
            var conflict = false
            ApplicationManager.getApplication().invokeAndWait({
                val known = knownStamps[document]
                if (known != null && known != document.modificationStamp) {
                    conflict = true
                    return@invokeAndWait
                }
                // Auch das Speichern zählt als eigene Änderung: Die IDE kann dabei z. B. einen
                // Zeilenumbruch am Dateiende ergänzen, das soll die Oberfläche nicht neu laden.
                ownWrites.add(document)
                try {
                    if (document.text != text) {
                        WriteCommandAction.runWriteCommandAction(project, LatherItBundle.message("command.save"), null, {
                            document.setText(text)
                        })
                    }
                    FileDocumentManager.getInstance().saveDocument(document)
                    knownStamps[document] = document.modificationStamp
                } finally {
                    ownWrites.remove(document)
                }
            }, ModalityState.defaultModalityState())
            if (conflict) {
                reload()
                throw HostException("${nioPath.fileName} wurde außerhalb von LatherIt geändert - nicht gespeichert, die Ansicht lädt neu")
            }
            return
        }
        try {
            val temp = nioPath.resolveSibling(".${nioPath.fileName}.tmp")
            Files.writeString(temp, content)
            Files.move(temp, nioPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            throw HostException("$path: ${e.message}")
        }
        LocalFileSystem.getInstance().refreshNioFiles(listOf(nioPath))
    }

    // ---------- System ----------

    /** Für `${#System#…}` und `${#Env#…}`. Die IDE hat die Variablen der Login-Shell schon geladen. */
    private fun systemInfo(): Map<String, Map<String, String>> {
        val keys = listOf(
            "user.home", "user.name", "user.dir", "java.io.tmpdir",
            "os.name", "os.arch", "file.separator", "line.separator",
        )
        return mapOf(
            "properties" to keys.associateWith { System.getProperty(it).orEmpty() },
            "env" to EnvironmentUtil.getEnvironmentMap(),
        )
    }

    // ---------- Dialoge ----------

    private data class Filter(val name: String, val extensions: List<String>)

    private fun filters(args: JsonObject): List<Filter> =
        args.getAsJsonArray("filters")?.map { element ->
            val filter = element.asJsonObject
            Filter(filter.string("name"), filter.getAsJsonArray("extensions").map { it.asString })
        }.orEmpty()

    private fun openDialog(filters: List<Filter>): String? {
        var descriptor = FileChooserDescriptorFactory.singleFile().withTitle(LatherItBundle.message("dialog.open.title"))
        filters.firstOrNull()?.let { descriptor = descriptor.withExtensionFilter(it.name, *it.extensions.toTypedArray()) }
        return FileChooser.chooseFile(descriptor, project, null)?.path
    }

    private fun saveDialog(defaultPath: String?, filters: List<Filter>): String? {
        val title = LatherItBundle.message("dialog.save.title")
        val extension = filters.firstOrNull()?.extensions?.firstOrNull()
        val descriptor = if (extension != null) FileSaverDescriptor(title, "", extension) else FileSaverDescriptor(title, "")
        val default = defaultPath?.let { Path.of(it) }
        val directory = default?.parent ?: project.basePath?.let { Path.of(it) }
        val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
        return dialog.save(directory, default?.fileName?.toString())?.file?.path
    }

    // ---------- Hilfen ----------

    private fun <T> background(action: () -> T): CompletableFuture<Any?> =
        CompletableFuture.supplyAsync({ action() }, { ApplicationManager.getApplication().executeOnPooledThread(it) })

    private fun <T> onEdt(action: () -> T): CompletableFuture<Any?> {
        val future = CompletableFuture<Any?>()
        ApplicationManager.getApplication().invokeLater({
            runCatching(action).fold(future::complete, future::completeExceptionally)
        }, ModalityState.defaultModalityState())
        return future
    }

    private fun nodeInfo(o: JsonObject) =
        LatherItSidebar.NodeInfo(
            o.string("id"), o.string("name"), o.optString("method"), o.optString("kind"),
            o.getAsJsonArray("path")?.map { it.asString }.orEmpty(),
        )

    private fun JsonObject.string(name: String): String =
        optString(name) ?: throw HostException("Parameter fehlt: $name")

    private fun JsonObject.int(name: String): Int =
        get(name)?.takeUnless { it.isJsonNull }?.asInt ?: throw HostException("Parameter fehlt: $name")

    private fun JsonObject.long(name: String): Long =
        get(name)?.takeUnless { it.isJsonNull }?.asLong ?: throw HostException("Parameter fehlt: $name")

    private fun JsonObject.optString(name: String): String? =
        get(name)?.takeUnless { it.isJsonNull }?.asString

    companion object {
        /** Fehlertext für die Oberfläche. */
        fun describe(error: Throwable): String {
            val cause = if (error is CompletionException) error.cause ?: error else error
            return if (cause is HostException) cause.message.orEmpty() else "Fehler: ${cause.message ?: cause.javaClass.simpleName}"
        }
    }
}
