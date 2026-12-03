package app.heckit.ide.latherit

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.DocumentAdapter
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/**
 * „REST-Request anlegen“ als Dialog der IDE - wie [ImportDefinitionDialog] für das Seitenleisten-Modul.
 * Hier werden nur Adresse (oder cURL-Befehl) und Methoden abgefragt; anlegen macht die Oberfläche.
 */
class NewRestRequestDialog(project: Project, url: String) : DialogWrapper(project) {

    data class Result(val text: String, val methods: List<String>)

    private val methods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
        .associateWith { JBCheckBox(it, it == "GET") }

    /** Mehrzeilig, damit eingefügte cURL-Befehle ihre Zeilenumbrüche behalten. */
    private val text = JBTextArea(url, 4, 60).apply {
        lineWrap = true
        emptyText.text = LatherItBundle.message("restNew.placeholder")
    }

    init {
        title = LatherItBundle.message("restNew.title")
        setOKButtonText(LatherItBundle.message("restNew.create"))
        isResizable = true
        init()
        // Nach einem abgelehnten „Create“ bleibt OK sonst deaktiviert: bei jeder Änderung neu prüfen
        text.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = initValidation()
        })
        methods.values.forEach { box -> box.addItemListener { initValidation() } }
    }

    /** Größe und Lage merkt sich die IDE. */
    override fun getDimensionServiceKey() = "LatherIt.NewRestRequest"

    override fun getPreferredFocusedComponent(): JComponent = text

    override fun createCenterPanel(): JComponent = panel {
        row { comment(LatherItBundle.message("restNew.sub")) }
        row(LatherItBundle.message("restNew.methods")) { methods.values.forEach { cell(it) } }
        row { scrollCell(text).align(Align.FILL) }.resizableRow()
    }

    override fun doValidate(): ValidationInfo? = when {
        text.text.isBlank() -> ValidationInfo(LatherItBundle.message("restNew.empty"), text)
        methods.values.none { it.isSelected } -> ValidationInfo(LatherItBundle.message("restNew.noMethod"), methods.getValue("GET"))
        else -> null
    }

    fun result() = Result(text.text.trim(), methods.filterValues { it.isSelected }.keys.toList())
}
