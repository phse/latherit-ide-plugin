package app.heckit.ide.latherit

import com.intellij.DynamicBundle
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLoadingPanel
import java.awt.BorderLayout
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import org.cef.browser.CefBrowser
import org.cef.callback.CefContextMenuParams
import org.cef.callback.CefMenuModel
import org.cef.handler.CefContextMenuHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.browser.CefFrame
import java.awt.Toolkit
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import java.util.concurrent.CompletableFuture
import javax.swing.KeyStroke

/**
 * Die LatherIt-Oberfläche in einem eingebetteten Chromium (JCEF) und die Brücke dorthin:
 * Die Oberfläche ruft `window.__latheritIde.call(befehl, args)` auf, das Plugin führt den Befehl
 * aus ([HostCommands]) und meldet das Ergebnis per `_settle` zurück.
 */
class LatherItView(
    private val project: Project,
    private val file: VirtualFile,
    parent: Disposable,
    /** `full` (ganze Oberfläche), `nav` (nur Baum, Tool Window) oder `detail` (nur [nodeId]) - siehe src/lib/ide.ts */
    private val viewMode: String = "full",
    private val nodeId: String? = null,
) : Disposable {
    // Seit 2026.x läuft JCEF im Remote-Modus und rendert immer offscreen - setOffScreenRendering(false)
    // würde nur ignoriert (mit Warnung im Log). Das Mausrad glättet die Oberfläche selbst, mit nur passiven
    // Listenern (siehe lib/smoothWheel.ts und lib/monacoWheel.ts im Web-Projekt).
    private val browser = JBCefBrowser.createBuilder().build()
    private val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
    /**
     * Mocks laufen im Seitenleisten-Modus nur im Baum (Tool Window): Er beantwortet die Anfragen, Request-Tabs
     * starten und stoppen über ihn. Sonst (und ohne offenen Baum) hat jede Ansicht ihre eigenen.
     */
    private val sharedMocks: MockServers? = if (viewMode == "detail") LatherItSidebar.getInstance(project).navView?.mocks else null
    internal val mocks: MockServers = sharedMocks ?: MockServers(::emit)
    private val testConsole = LatherItTestConsole(project) { emit("cancel-run", null) }
    private val commands = HostCommands(
        project, file, mocks,
        reload = ::reloadLater,
        ready = ::onReady,
        runFinished = { id, name, status -> LatherItRun.finished(project, file, id, name, status) },
        testConsole = testConsole,
        openNode = { node, preview -> LatherItSidebar.openNode(project, file, node, preview) },
        closeEditor = ::closeEditor,
    )

    /** Die Oberfläche ist geladen; bis dahin gesammelte Ereignisse jetzt zustellen (nur auf dem EDT benutzt). */
    private var uiReady = false
    private val pendingEvents = mutableListOf<Pair<String, Any?>>()

    private fun onReady() {
        loading.stopLoading()
        uiReady = true
        // Import aus dem Projektbaum, der vor dem Laden dieser Ansicht angefragt wurde
        if (viewMode != "detail") LatherItImports.takePending(project, file)?.let { importDefinitions(it) }
        pendingEvents.forEach { (event, payload) -> emit(event, payload) }
        pendingEvents.clear()
    }

    /** Projektdatei dieser Ansicht */
    internal val projectFile: VirtualFile get() = file

    /** WSDL/OpenAPI-Dateien ins Projekt dieser Ansicht importieren (siehe [LatherItImports]). Läuft auf dem EDT. */
    fun importDefinitions(locations: List<String>) {
        val payload = mapOf("locations" to locations)
        if (uiReady) emit("import-definitions", payload) else pendingEvents += "import-definitions" to payload
    }

    /** Ganze Oberfläche oder Baum - nur dort lässt sich importieren */
    internal val canImport: Boolean get() = viewMode != "detail"

    /**
     * Test-Knoten ausführen (Tab-Menü „Ausführen“), auch wenn die Ansicht verdeckt ist. War die Datei inzwischen
     * anderswo geändert, liest die Oberfläche sie vorher neu. Läuft auf dem EDT.
     */
    fun runNode(id: String) {
        val payload = mapOf("id" to id, "reload" to changedElsewhere)
        changedElsewhere = false
        if (uiReady) emit("run-node", payload) else pendingEvents += "run-node" to payload
    }

    private fun closeEditor() {
        val manager = project.service<FileEditorManager>()
        if (viewMode != "detail") return manager.closeFile(file)
        manager.openFiles.filter { it is LatherItNodeFile && it.projectFile == file && it.nodeId == nodeId }
            .forEach(manager::closeFile)
    }

    /**
     * Ladekreis bis die Oberfläche gezeichnet ist (wie die Markdown-Vorschau) - sonst ist beim Öffnen erst
     * eine leere Fläche und kurz das leere Editor-„Dashboard“ der IDE zu sehen.
     */
    private val loading = JBLoadingPanel(BorderLayout(), this).apply {
        // Deckend in der Farbe der Oberfläche (--surface in src/styles.css): Durch das durchsichtige
        // Panel schien sonst das leere Editor-„Dashboard“ der IDE unter dem Ladekreis durch.
        isOpaque = true
        background = JBColor(0xFFFFFF, 0x1E1E20)
        add(browser.component)
        startLoading()
    }

    private val gson = Gson()

    /** Die Datei wurde außerhalb der Oberfläche geändert (Text-Tab, Git, …), während sie nicht sichtbar war. */
    private var changedElsewhere = false

    val component: JComponent get() = loading

    init {
        Disposer.register(parent, this)
        Disposer.register(this, browser)
        // Nach dem Browser registriert = vor ihm freigegeben
        Disposer.register(this, query)
        // Mocks enden mit dem Tab - vor dem Browser, damit kein Request mehr an ihn geht
        if (sharedMocks == null) Disposer.register(this) { mocks.stopAll() }
        Disposer.register(this) { testConsole.dispose() }
        LatherItImports.register(this)

        query.addHandler { request ->
            onCall(request)
            JBCefJSQuery.Response("")
        }
        browser.jbCefClient.addRequestHandler(WebResources(::bridgeScript), browser.cefBrowser)
        browser.jbCefClient.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onAfterCreated(cefBrowser: CefBrowser?) = applyTheme()
        }, browser.cefBrowser)
        browser.jbCefClient.addContextMenuHandler(BrowserMenuCleanup, browser.cefBrowser)
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(LafManagerListener.TOPIC, LafManagerListener { applyTheme() })
        installShortcuts()
        watchDocument()
        // Wieder sichtbar (Editor-Tab gewählt, Tool Window aufgeklappt): Änderungen von außen übernehmen. Für das
        // Tool Window gibt es kein selectNotify wie beim Editor - der Baum bliebe sonst veraltet und sein
        // nächstes Speichern scheiterte am Konflikt.
        loading.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && loading.isShowing) {
                reloadIfChangedElsewhere()
            }
        }
        browser.loadURL(WebResources.START_URL)
        startScreenshots()
    }

    /** Ruft eine Methode der Chromium-DevTools auf (Ergebnis als JSON). */
    internal fun devTools(method: String, params: String): CompletableFuture<String> =
        browser.cefBrowser.devToolsClient.executeDevToolsMethod(method, params)

    /** Nur in Builds mit -Pscreenshots (siehe README): Marketplace-Screenshots erzeugen. */
    private fun startScreenshots() {
        val dir = System.getProperty("latherit.screenshots") ?: return
        if (screenshotsStarted) return
        screenshotsStarted = true
        runCatching {
            Class.forName("app.heckit.ide.latherit.screenshot.ScreenshotMaker")
                .getMethod("start", Project::class.java, LatherItView::class.java, String::class.java)
                .invoke(null, project, this, dir)
        }.onFailure { thisLogger().warn("Screenshots nicht verfügbar", it) }
    }

    /** Wird beim Wechsel auf den Tab aufgerufen: Änderungen von außen übernehmen. */
    fun reloadIfChangedElsewhere() {
        if (!changedElsewhere) return
        changedElsewhere = false
        reloadProject()
    }

    /** Die Oberfläche hat einen veralteten Stand: sofort neu laden, wenn sichtbar, sonst beim nächsten Anzeigen. */
    private fun reloadLater() {
        ApplicationManager.getApplication().invokeLater {
            if (component.isShowing) reloadProject() else changedElsewhere = true
        }
    }

    /** Die Oberfläche liest die Projektdatei neu - ohne die Seite neu zu laden (das flackert und schließt Dialoge). */
    private fun reloadProject() = emit("reload-project", null)

    /** Ereignis an die Oberfläche (siehe `onIdeEvent` in src/lib/ide.ts). */
    fun emit(event: String, payload: Any?) {
        browser.cefBrowser.executeJavaScript(
            "window.__latheritIde && window.__latheritIde._emit(${gson.toJson(event)}, ${gson.toJson(payload)})",
            WebResources.ORIGIN,
            0,
        )
    }

    private fun onCall(request: String) {
        val message = runCatching { JsonParser.parseString(request).asJsonObject }.getOrNull() ?: return
        val id = message.get("id")?.asLong ?: return
        val command = message.get("command")?.asString ?: return
        val args = message.getAsJsonObject("args") ?: JsonObject()
        commands.run(command, args).whenComplete { result, error ->
            val (ok, value) = if (error == null) true to result else false to HostCommands.describe(error)
            browser.cefBrowser.executeJavaScript(
                "window.__latheritIde._settle($id, $ok, ${gson.toJson(value)})",
                WebResources.ORIGIN,
                0,
            )
        }
    }

    /**
     * Läuft vor allen Skripten der Seite. `cefQuery_…` ist die Funktion, die JCEF für [query] bereitstellt;
     * Antworten kommen nicht über deren Rückruf, sondern später per `_settle` (Befehle laufen asynchron).
     */
    private fun bridgeScript(): String = """
        (() => {
          const pending = new Map()
          const listeners = new Map()
          let nextId = 1
          const send = (request) => { ${query.inject("request")} }
          window.__latheritIde = {
            projectPath: ${gson.toJson(file.path)},
            importFrom: ${gson.toJson(consumeImport())},
            locale: ${gson.toJson(DynamicBundle.getLocale().toLanguageTag())},
            view: ${gson.toJson(viewMode)},
            nodeId: ${gson.toJson(nodeId)},
            sidebar: ${gson.toJson(LatherItSidebar.getInstance(project).clickSettings())},
            call(command, args) {
              return new Promise((resolve, reject) => {
                const id = nextId++
                pending.set(id, { resolve, reject })
                send(JSON.stringify({ id, command, args: args || {} }))
              })
            },
            on(event, listener) {
              if (!listeners.has(event)) listeners.set(event, new Set())
              listeners.get(event).add(listener)
              return () => listeners.get(event).delete(listener)
            },
            _settle(id, ok, value) {
              const entry = pending.get(id)
              if (!entry) return
              pending.delete(id)
              if (ok) entry.resolve(value)
              else entry.reject(new Error(value))
            },
            _emit(event, payload) {
              for (const listener of listeners.get(event) || []) listener(payload)
            },
          }
        })()
    """.trimIndent()

    /** Nur beim ersten Laden importieren - ein späteres Neuladen öffnet die dann gefüllte Datei. */
    private fun consumeImport(): String? =
        file.getUserData(LatherItProjects.IMPORT_FROM)?.also { file.putUserData(LatherItProjects.IMPORT_FROM, null) }

    /** Hell/Dunkel wie die IDE: `prefers-color-scheme` der Seite wird per DevTools vorgegeben. */
    private fun applyTheme() {
        val scheme = if (JBColor.isBright()) "light" else "dark"
        runCatching {
            browser.cefBrowser.devToolsClient.executeDevToolsMethod(
                "Emulation.setEmulatedMedia",
                """{"features":[{"name":"prefers-color-scheme","value":"$scheme"}]}""",
            )
        }.onFailure { thisLogger().warn("Farbschema konnte nicht gesetzt werden", it) }
    }

    /**
     * Kürzel, die die IDE sonst selbst ausführen würde (⌘S, ⌘B, ⌘1, …), gehen an die Oberfläche.
     * Die Namen entsprechen `ideShortcuts` in src/App.vue.
     */
    private fun installShortcuts() {
        val mod = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
        val shift = InputEvent.SHIFT_DOWN_MASK
        val shortcuts = listOf(
            "send" to KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, mod),
            "save" to KeyStroke.getKeyStroke(KeyEvent.VK_S, mod),
            "saveAs" to KeyStroke.getKeyStroke(KeyEvent.VK_S, mod or shift),
            "importWsdl" to KeyStroke.getKeyStroke(KeyEvent.VK_I, mod),
            "newRest" to KeyStroke.getKeyStroke(KeyEvent.VK_N, mod or shift),
            "board" to KeyStroke.getKeyStroke(KeyEvent.VK_B, mod),
            // ⇧⌘F: Find in Files der IDE - über die Oberfläche, die den markierten Text mitgibt
            "findInFiles" to KeyStroke.getKeyStroke(KeyEvent.VK_F, mod or shift),
            "filter" to KeyStroke.getKeyStroke(KeyEvent.VK_F, mod or InputEvent.ALT_DOWN_MASK),
            "focusTree" to KeyStroke.getKeyStroke(KeyEvent.VK_1, mod),
            "focusEditor" to KeyStroke.getKeyStroke(KeyEvent.VK_2, mod),
            "selectAll" to KeyStroke.getKeyStroke(KeyEvent.VK_A, mod),
            "undo" to KeyStroke.getKeyStroke(KeyEvent.VK_Z, mod),
            "redo" to KeyStroke.getKeyStroke(KeyEvent.VK_Z, mod or shift),
            "format" to KeyStroke.getKeyStroke(KeyEvent.VK_F, shift or InputEvent.ALT_DOWN_MASK),
            "insertProperty" to KeyStroke.getKeyStroke(KeyEvent.VK_P, mod or shift),
            "extractProperty" to KeyStroke.getKeyStroke(KeyEvent.VK_V, mod or shift),
            "quickOpen" to KeyStroke.getKeyStroke(KeyEvent.VK_P, mod),
            "back" to KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, mod or InputEvent.ALT_DOWN_MASK),
            "forward" to KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, mod or InputEvent.ALT_DOWN_MASK),
            "reveal" to KeyStroke.getKeyStroke(KeyEvent.VK_F1, InputEvent.ALT_DOWN_MASK),
            // Tabs der Oberfläche: wechseln wie im Browser, ⌘W schließt den Tab (ohne Tab den Editor)
            "nextTab" to KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK),
            "previousTab" to KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.CTRL_DOWN_MASK or shift),
            "nextTab" to KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, InputEvent.CTRL_DOWN_MASK),
            "previousTab" to KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, InputEvent.CTRL_DOWN_MASK),
            "closeTab" to KeyStroke.getKeyStroke(KeyEvent.VK_W, mod),
        ) + if (SystemInfo.isMac) {
            // ⌘↑ ist auf dem Mac die Navigationsleiste der IDE; sonst Strg+Pos1 (geht ohnehin)
            listOf("jumpToStart" to KeyStroke.getKeyStroke(KeyEvent.VK_UP, mod))
        } else {
            listOf("redo" to KeyStroke.getKeyStroke(KeyEvent.VK_Y, mod))
        }
        for ((name, keyStroke) in shortcuts) {
            LatherItShortcutAction(name) { emit("shortcut", it) }
                .registerCustomShortcutSet(CustomShortcutSet(keyStroke), browser.component, this)
        }
        // Formatieren auch mit dem Kürzel der IDE (Reformat Code, ⌥⌘L in der Standard-Keymap) - aus der
        // aktiven Keymap, damit es auch mit VSCode-, Eclipse- oder eigener Belegung passt
        // Umbenennen mit dem Kürzel der IDE (Rename, ⇧F6 in der Standard-Keymap) - ebenfalls aus der aktiven Keymap
        val rename = KeymapManager.getInstance().activeKeymap.getShortcuts(IdeActions.ACTION_RENAME)
        if (rename.isNotEmpty()) {
            LatherItShortcutAction("rename") { emit("shortcut", it) }
                .registerCustomShortcutSet(CustomShortcutSet(*rename), browser.component, this)
        }
        val reformat = KeymapManager.getInstance().activeKeymap.getShortcuts(IdeActions.ACTION_EDITOR_REFORMAT)
        if (reformat.isNotEmpty()) {
            LatherItShortcutAction("format") { emit("shortcut", it) }
                .registerCustomShortcutSet(CustomShortcutSet(*reformat), browser.component, this)
        }
    }

    /** Änderungen am Dokument, die nicht von der Oberfläche selbst kommen, laden die Oberfläche neu. */
    private fun watchDocument() {
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return
        document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (commands.isOwnWrite(document)) return
                if (component.isShowing) reloadProject() else changedElsewhere = true
            }
        }, this)
    }

    override fun dispose() = Unit

    private companion object {
        var screenshotsStarted = false
    }
}

/**
 * Chromiums eigenes Kontextmenü zeigt Browser-Befehle (Zurück, Neu laden, Drucken …, Seitenquelltext), die in
 * der eingebetteten Oberfläche nichts verloren haben. Übrig bleiben nur Bearbeiten-Befehle in Eingabefeldern
 * und an markiertem Text; ist dann nichts mehr übrig, erscheint gar kein Menü.
 */
private object BrowserMenuCleanup : CefContextMenuHandlerAdapter() {
    private val browserCommands = setOf(
        CefMenuModel.MenuId.MENU_ID_BACK,
        CefMenuModel.MenuId.MENU_ID_FORWARD,
        CefMenuModel.MenuId.MENU_ID_RELOAD,
        CefMenuModel.MenuId.MENU_ID_RELOAD_NOCACHE,
        CefMenuModel.MenuId.MENU_ID_STOPLOAD,
        CefMenuModel.MenuId.MENU_ID_PRINT,
        CefMenuModel.MenuId.MENU_ID_VIEW_SOURCE,
    )

    override fun onBeforeContextMenu(browser: CefBrowser?, frame: CefFrame?, params: CefContextMenuParams?, model: CefMenuModel?) {
        model ?: return
        for (i in model.count - 1 downTo 0) {
            if (model.getCommandIdAt(i) in browserCommands) model.removeAt(i)
        }
        // Übrig gebliebene Trennlinien am Anfang, am Ende und doppelte entfernen
        for (i in model.count - 1 downTo 0) {
            val separator = model.getTypeAt(i) == CefMenuModel.MenuItemType.MENUITEMTYPE_SEPARATOR
            val redundant = i == 0 || i == model.count - 1 ||
                model.getTypeAt(i - 1) == CefMenuModel.MenuItemType.MENUITEMTYPE_SEPARATOR
            if (separator && redundant) model.removeAt(i)
        }
    }
}
