package app.heckit.ide.latherit.screenshot

import app.heckit.ide.latherit.LatherItNodeEditor
import app.heckit.ide.latherit.LatherItSidebar
import app.heckit.ide.latherit.LatherItView
import com.intellij.openapi.fileEditor.FileEditorManager
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities

/**
 * Erzeugt die Marketplace-Screenshots in der Sandbox-IDE (./gradlew runIde -Pscreenshots=...).
 * Zeichnet den Frame selbst in ein Bild (keine Bildschirmaufnahme-Rechte nötig) und legt die
 * Aufnahme der Oberfläche aus den Chromium-DevTools an die Stelle des Browsers.
 * Ist nur in Builds mit -Pscreenshots enthalten.
 */
object ScreenshotMaker {
    private const val SCALE = 2.0
    private val log = logger<ScreenshotMaker>()

    /** Zugriff auf die Stores der Oberfläche (Pinia). */
    private const val STORES = "const store = (id) => document.querySelector('#app').__vue_app__.config.globalProperties.\$pinia._s.get(id);"

    @JvmStatic
    fun start(project: Project, view: LatherItView, dir: String) {
        val out = File(dir).apply { mkdirs() }
        Thread({
            try {
                run(project, view, out)
            } catch (e: Throwable) {
                log.error("Screenshots failed", e)
            }
        }, "LatherIt screenshots").start()
    }

    private fun run(project: Project, view: LatherItView, out: File) {
        outDir = out
        val frame = edt { WindowManager.getInstance().getFrame(project) } ?: error("no frame")
        edt {
            frame.extendedState = JFrame.NORMAL
            frame.setBounds(60, 40, 1440, 860)
            ToolWindowManager.getInstance(project).getToolWindow("Project")?.hide()
        }
        // Saubere Ausgangslage (keine Collections, Tabs o. Ä. aus früheren Sandbox-Sitzungen), nebeneinander,
        // dann neu laden, damit die Oberfläche es übernimmt
        waitFor(view, "return !!document.querySelector('#app')")
        js(view, "localStorage.clear(); localStorage.setItem('latherit.splitOrientation', JSON.stringify('side')); " +
            "localStorage.setItem('latherit.activeEnvironment', JSON.stringify({ 'demo-project': 'env-local' })); location.reload()")
        Thread.sleep(2000)
        waitFor(view, "$STORES return store('workspace').projects.length > 0")

        // Mock starten, damit die Requests eine Antwort bekommen
        js(view, "$STORES store('mocks').start('mock-shop')")
        Thread.sleep(800)

        select(view, "req-order-get", expand = listOf("rest-shop", "res-orders", "res-order", "m-order-get", "m-orders-get", "m-orders-post"))
        js(view, "document.querySelector('button.send').click()")
        Thread.sleep(1500)
        shot(frame, view, File(out, "01-request.png"))

        js(view, "document.querySelector('button[title^=\"Response unter\"], button[title^=\"Show response below\"]').click()")
        Thread.sleep(800)
        shot(frame, view, File(out, "02-stacked.png"))
        js(view, "document.querySelector('button[title^=\"Response neben\"], button[title^=\"Show response next\"]').click()")

        // Antwortverlauf: zweites Senden liefert per Sequenz "shipped", Vergleich mit der vorherigen Antwort
        js(view, "document.querySelector('button.send').click()")
        Thread.sleep(1500)
        js(view, "document.querySelector('button.history-button').click()")
        Thread.sleep(400)
        js(view, "[...document.querySelectorAll('.action-menu button')].find((b) => /Compare with previous|Mit vorheriger/.test(b.textContent))?.click()")
        Thread.sleep(1200)
        shot(frame, view, File(out, "03-history.png"))
        js(view, "[...document.querySelectorAll('button')].find((b) => /End comparison|Vergleich beenden/.test(b.textContent))?.click()")

        select(view, "req-orders-create")
        js(view, "document.querySelector('button.send').click()")
        Thread.sleep(1200)
        select(view, "mock-shop", expand = listOf("mock-shop"))
        js(view, "document.querySelector('.log tbody tr, .log li, .log button')?.click()")
        Thread.sleep(800)
        shot(frame, view, File(out, "04-mock.png"))

        select(view, "case-orders", expand = listOf("suite-smoke", "case-orders"))
        js(view, "$STORES store('tests').runCase('case-orders')")
        Thread.sleep(2500)
        shot(frame, view, File(out, "05-tests.png"))

        // Projektübersicht mit Umgebungen
        select(view, "demo-project")
        js(view, "document.querySelector('.project-view h2:nth-of-type(2)')?.scrollIntoView({ block: 'start' })")
        Thread.sleep(600)
        shot(frame, view, File(out, "07-environments.png"))

        js(view, "$STORES store('mocks').stop('mock-shop')")
        sidebarModule(project, frame, view)
        log.warn("LatherIt: screenshots written to $out")
    }

    /** Seitenleisten-Modul: Baum im Tool Window, Requests als eigene Editor-Tabs. */
    private fun sidebarModule(project: Project, frame: JFrame, view: LatherItView) {
        val sidebar = LatherItSidebar.getInstance(project)
        edt {
            val file = FileEditorManager.getInstance(project).selectedFiles.first()
            sidebar.enableFor(file)
            ToolWindowManager.getInstance(project).getToolWindow(LatherItSidebar.TOOL_WINDOW_ID)?.let { tw ->
                tw.activate(null)
            }
        }
        var nav: LatherItView? = null
        repeat(60) { if (nav == null) { nav = edt { sidebar.navView }; Thread.sleep(500) } }
        val tree = nav ?: error("no nav view")
        waitFor(tree, "$STORES return store('workspace').projects.length > 0")
        js(tree, "$STORES store('mocks').start('mock-shop')")
        Thread.sleep(3000)
        val expand = listOf("rest-shop", "res-orders", "res-order", "m-order-get", "m-orders-get", "m-orders-post")
        for (id in listOf("req-orders-create", "req-order-get")) {
            select(tree, id, expand)
            js(tree, "document.querySelector('.row.selected')?.dispatchEvent(new MouseEvent('dblclick', { bubbles: true }))")
            Thread.sleep(2500)
        }
        val detail = edt { (FileEditorManager.getInstance(project).selectedEditor as? LatherItNodeEditor)?.view } ?: error("no request tab")
        waitFor(detail, "return !!document.querySelector('button.send')")
        // Der Mock im Baum braucht nach dem Wechsel etwas, bis er antwortet - notfalls erneut senden
        for (attempt in 1..5) {
            js(detail, "document.querySelector('button.send').click()")
            Thread.sleep(1500)
            if (js(detail, "return !document.querySelector('.response .error, .response-error, [class*=error]')").contains("true")) break
        }
        shot(frame, listOf(tree, detail), File(outDir!!, "06-sidebar.png"))
        js(tree, "$STORES store('mocks').stop('mock-shop')")
    }

    private var outDir: File? = null

    private fun select(view: LatherItView, id: String, expand: List<String> = emptyList()) {
        val ids = expand.joinToString(",") { "'$it'" }
        js(view, "$STORES const ws = store('workspace'); for (const id of [$ids]) ws.expanded.add(id); ws.select('$id')")
        Thread.sleep(900)
    }

    private fun js(view: LatherItView, script: String): String = view.devTools(
        "Runtime.evaluate",
        """{"expression":${Gson().toJson("(async () => { $script })()")},"awaitPromise":true,"returnByValue":true}""",
    ).get(30, TimeUnit.SECONDS)

    /** Wartet, bis `script` (mit `return`) true liefert. */
    private fun waitFor(view: LatherItView, script: String) {
        repeat(120) {
            val result = runCatching { js(view, script) }.getOrNull()
            if (result != null && result.contains("\"value\":true")) return
            Thread.sleep(500)
        }
        error("Timeout: $script")
    }

    /** Zeichnet den Frame und legt die Aufnahme der Oberfläche über den Browser-Bereich. */
    private fun shot(frame: JFrame, view: LatherItView, file: File) = shot(frame, listOf(view), file)

    private fun shot(frame: JFrame, views: List<LatherItView>, file: File) {
        val contents = views.map { view ->
            val page = view.devTools("Page.captureScreenshot", """{"format":"png"}""").get(30, TimeUnit.SECONDS)
            val data = JsonParser.parseString(page).asJsonObject.get("data").asString
            view to ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(data)))
        }
        edt {
            val root = frame.rootPane
            val image = BufferedImage((root.width * SCALE).toInt(), (root.height * SCALE).toInt(), BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            g.scale(SCALE, SCALE)
            root.paint(g)
            for ((view, content) in contents) {
                val browser = view.component
                val at = SwingUtilities.convertPoint(browser.parent, browser.location, root)
                g.drawImage(content, at.x, at.y, browser.width, browser.height, null)
            }
            g.dispose()
            ImageIO.write(image, "png", file)
        }
    }

    private fun <T> edt(block: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
