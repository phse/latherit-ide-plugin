package app.heckit.ide.latherit

import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import java.io.OutputStream
import javax.swing.Icon

/**
 * Testläufe der Oberfläche (Suite, Case, Step) in der Testansicht der IDE (Run-Fenster): grün/rot je Step, Dauer,
 * Fehlermeldungen der Assertions. Die Oberfläche meldet den Start (`test_run_started`) und am Ende das Ergebnis als
 * TeamCity-Service-Messages (`test_run_finished`, erzeugt in src/lib/testing/serviceMessages.ts); hier werden sie nur
 * durchgereicht. Stop im Run-Fenster bricht den Lauf in der Oberfläche ab.
 *
 * Eine Instanz je Ansicht ([LatherItView]); läuft nur auf dem EDT.
 */
class LatherItTestConsole(private val project: Project, private val cancel: () -> Unit) {
    private var current: Run? = null

    private class Run(val runId: String, val handler: TestProcessHandler)

    /** Prozess ohne Prozess: Er trägt nur die Ausgabe für die Testansicht */
    private class TestProcessHandler(private val onStop: () -> Unit) : ProcessHandler() {
        /** Exit-Code nach Ende des Laufs (0 = bestanden); `null`, solange er läuft */
        var resultCode: Int? = null
        override fun destroyProcessImpl() {
            // Stop im Run-Fenster: Lauf in der Oberfläche abbrechen - beendet wird mit ihrem Ergebnis ([finished])
            if (resultCode == null) onStop() else notifyProcessTerminated(resultCode!!)
        }
        override fun detachProcessImpl() = notifyProcessDetached()
        override fun detachIsDefault() = false
        override fun getProcessInput(): OutputStream? = null

        fun end(code: Int) {
            if (isProcessTerminated) return
            resultCode = code
            notifyProcessTerminated(code)
        }

        fun endNow() = end(1)

        fun print(line: String) = notifyTextAvailable("$line\n", ProcessOutputTypes.STDOUT)
    }

    private class LatherItRunProfile(private val title: String) : RunProfile {
        override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? = null
        override fun getName() = title
        override fun getIcon(): Icon = ICON
    }

    fun started(runId: String, name: String) {
        current?.takeIf { !it.handler.isProcessTerminated }?.handler?.endNow()
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val title = "LatherIt: $name"
        val properties = SMTRunnerConsoleProperties(project, LatherItRunProfile(title), FRAMEWORK, executor)
        lateinit var handler: TestProcessHandler
        handler = TestProcessHandler {
            // Gehört der Lauf nicht mehr zur Oberfläche (ersetzt), sofort beenden
            if (current?.handler === handler) cancel() else handler.endNow()
        }
        val console = SMTestRunnerConnectionUtil.createAndAttachConsole(FRAMEWORK, handler, properties)
        val descriptor = RunContentDescriptor(console, handler, console.component, title, ICON)
        Disposer.register(descriptor, console)
        RunContentManager.getInstance(project).showRunContent(executor, descriptor)
        handler.startNotify()
        // Ohne Tests meldet die Testansicht sonst „Test framework quit unexpectedly“
        handler.print("##teamcity[enteredTheMatrix]")
        current = Run(runId, handler)
    }

    fun finished(runId: String, messages: List<String>, status: String) {
        val run = current?.takeIf { it.runId == runId } ?: return
        current = null
        if (run.handler.isProcessTerminated) return
        messages.forEach(run.handler::print)
        // Direkt beenden: Nach Stop steht der Handler schon auf „wird beendet“, ein zweites destroyProcess() wirkt nicht
        run.handler.end(if (status == "passed") 0 else 1)
    }

    /** Ansicht geschlossen: Ein laufender Lauf meldet sich nicht mehr */
    fun dispose() {
        current?.handler?.endNow()
        current = null
    }

    companion object {
        const val FRAMEWORK = "LatherIt"
        private val ICON: Icon = IconLoader.getIcon("/icons/latherit.svg", LatherItTestConsole::class.java)
    }
}
