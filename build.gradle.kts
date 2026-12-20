import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import java.util.Properties

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.20"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

// ./gradlew runIde -Pscreenshots=<ordner> baut den Screenshot-Helfer mit ein (nie für Releases verwenden).
val screenshotDir: String? = providers.gradleProperty("screenshots").orNull

// Rechnerspezifische Einstellungen (nicht eingecheckt), z. B. platformLocalPath=/Applications/PhpStorm.app
val localProperties = Properties().apply {
    file("local.properties").takeIf { it.exists() }?.reader()?.use { load(it) }
}
val platformLocalPath: String? = localProperties.getProperty("platformLocalPath")?.takeIf { file(it).exists() }

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(25)
    // Keine Brücken-Methoden für Interface-Defaults: Sonst „überschreibt und ruft“ z. B. LatherItToolWindowFactory
    // jede (auch veraltete) Default-Methode von ToolWindowFactory, und verifyPlugin meldet sie als Nutzung.
    compilerOptions {
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        if (platformLocalPath != null) {
            local(platformLocalPath)
        } else {
            create(IntelliJPlatformType.PhpStorm, providers.gradleProperty("platformVersion").get())
        }
        bundledPlugin("com.intellij.modules.jcef")
        // Testansicht (SMTestRunner) für Testläufe - ab 2026.2 ein eigenes mitgeliefertes Plugin
        bundledPlugin("intellij.testRunner.plugin")
        // Für Tests mit echter IDE-Umgebung (Dokumente, VFS, Befehle), siehe HostCommandsTest
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

intellijPlatform {
    pluginConfiguration {
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
        changeNotes = """
            <h3>1.6.1</h3>
            <ul>
              <li>Response history: keeps every response of the session again, not only the latest one, so
                  <i>Compare with previous</i> works.</li>
            </ul>
            <h3>1.6.0</h3>
            <ul>
              <li><b>Response history</b> per request: look at earlier responses and compare any of them side by side
                  with the latest one.</li>
              <li><b>Test runs in the IDE's test runner</b> (Run tool window): passed and failed steps with their
                  assertion messages; <i>Stop</i> cancels the run.</li>
              <li><b>Import into LatherIt</b>: right-click a WSDL or OpenAPI file in the Project view or its editor tab.
                  Without a LatherIt project, a new one is created next to the file.</li>
              <li>Copy a sent request as code: JavaScript (fetch), Python (requests), PHP (Guzzle) or Kotlin (OkHttp),
                  besides cURL.</li>
            </ul>
            <h3>1.5.0</h3>
            <ul>
              <li><b>Search by word starts</b> like the IDE's <i>Go to File</i>: <code>exedate</code> finds
                  <code>executeVacancyDateComponent</code> (camelCase, snake_case, kebab-case) - in Go to (Cmd+P / Ctrl+P),
                  the tree filter and the request picker.</li>
              <li>The endpoint field lists all known servers, including the addresses used by requests and test steps of the
                  same interface or service - handy after a server move or to switch between test, staging and live.</li>
              <li><b>Run tests from the tab menu</b>: right-click the tab of a test suite, case, step or load test and choose
                  <i>Run</i> without switching to it. In the sidebar module this is in the IDE's editor tab menu, the result
                  shows up as a notification.</li>
              <li>Editor view: tabs in several rows and a maximum number of tabs (LatherIt settings).</li>
            </ul>
            <h3>1.4.1</h3>
            <ul>
              <li>Fixed: 1.4.0 did not run in IDEs 2026.2 (NoSuchClassError for FileEditorManager.Companion).</li>
            </ul>
            <h3>1.4.0</h3>
            <ul>
              <li><b>Cancel a running request</b>: while a request runs, <i>Send</i> becomes <i>Cancel</i> (also ⌘↵ / Ctrl+Enter).
                  Cancelling a test or load test no longer waits for a hanging request.</li>
              <li>Sidebar module: <i>New REST Request</i> (Shift+Cmd+N / Shift+Ctrl+N) opens as an IDE dialog like the import;
                  both dialogs can be moved and resized and remember their size and position.</li>
            </ul>
            <h3>1.3.1</h3>
            <ul>
              <li>Sidebar module: double-click the project in the tree to open its overview (environments, properties,
                  authentication); <i>Open</i> in the tree's context menu opens any node, also services, suites and mocks.</li>
            </ul>
            <h3>1.3.0</h3>
            <ul>
              <li><b>OpenAPI/Swagger import</b>: <i>Import WSDL / OpenAPI</i> (Cmd+I / Ctrl+I) reads OpenAPI 3.x and
                  Swagger 2.0 as JSON or YAML from a URL or file - servers, paths, parameters and a sample request
                  per operation, the body from the example or generated from the schema.</li>
              <li>The import can log in (Basic, Bearer, Digest, NTLM) for specifications behind a login and use the
                  same authentication for the imported requests. In the sidebar module the import is an IDE dialog.</li>
              <li><b>Environments</b> (project overview): values replace project properties of the same name while the
                  environment is active; switch next to <i>Send</i>. The active environment is remembered per computer.</li>
              <li><b>cURL</b>: paste a cURL command into <i>New REST request</i> (e.g. "Copy as cURL" from the browser),
                  or copy a sent request as cURL from the <i>Sent</i> tab.</li>
              <li><b>Hex view</b> for binary responses.</li>
              <li>Certificate errors explain what to do: expired certificates (choose the server certificate in the
                  IDE dialog) and wrong host names.</li>
            </ul>
            <h3>1.2.1</h3>
            <ul>
              <li>Sidebar module: opening a request tab no longer stops running mock services.</li>
            </ul>
            <h3>1.2.0</h3>
            <ul>
              <li>Optional sidebar module, per project: the LatherIt tree as a tool window next to Project, every request,
                  test and mock in its own editor tab. Turn it on in <i>Settings | Tools | LatherIt</i>, via
                  <i>Tools | LatherIt as Sidebar Module</i> or with the new button in the LatherIt editor.
                  Without it everything stays as before.</li>
              <li>The tool window follows the IDE's <i>Behavior</i> options: preview tab, open files or directories with a
                  single click, always select the opened file. Tabs with the same name show their parent.</li>
              <li>Context menu in the tree with Rename; the IDE's Rename shortcut (Shift+F6) works in the tree.</li>
            </ul>
            <h3>1.1.0</h3>
            <ul>
              <li>English user interface. LatherIt follows the language of the IDE (English or German);
                  it can be changed in LatherIt's settings.</li>
              <li>Dates, times and sizes are formatted for the chosen language.</li>
            </ul>
            <h3>1.0.0</h3>
            <ul>
              <li>Tabs for open requests, tests and mocks: pin, rename, reorder by dragging, close from the context menu,
                  switch with Ctrl+Tab; a list of all tabs when they don't fit.</li>
              <li>Breadcrumb navigation above the editor (like the IDE's), back and forward, Go to (Cmd+P) across all
                  open projects, reveal the selection in the tree.</li>
              <li>Collapsible tree with a slim navigation bar; Board and Collections (stored in the project file) in the sidebar; <code>*.latherit.yml</code> opens too.</li>
              <li>Create items from the context menu: requests, test suites, cases and steps, mock services and more.</li>
              <li>Copy the JSONPath or XPath of the element under the cursor from the editor's context menu.</li>
              <li>Smooth scrolling everywhere and no more lag when changing direction.</li>
              <li>Editor: word-wise navigation, move lines, comments, multiple cursors, find and replace;
                  Reformat Code shortcut formats the body; Find in Files, tree filter and Go to use the selected text.</li>
              <li>Binary responses show a short note instead of garbled text; clearer XPath Match messages.</li>
              <li>REST requests keep a clean address when it was pasted with trailing punctuation.</li>
              <li>Opening a project shows a loading indicator instead of empty or intermediate screens.</li>
              <li>Coloured feedback for tree actions; status dots on tabs, tree and board.</li>
            </ul>
            <h3>0.2.2</h3>
            <ul>
              <li>New plugin icon.</li>
            </ul>
            <h3>0.2.1</h3>
            <ul>
              <li>No more deprecated API when opening a new or imported project file.</li>
            </ul>
            <h3>0.2.0</h3>
            <ul>
              <li>Editing a request no longer reloads the view - selection and expanded tree stay as they were.</li>
              <li>XML in requests and responses can be folded by tag (also comments and CDATA).</li>
              <li>Much smoother trackpad and mouse wheel scrolling in the editors.</li>
            </ul>
            <h3>0.1.0</h3>
            <ul>
              <li>First preview: LatherIt as an editor for <code>*.latherit.yaml</code> project files.</li>
              <li>New project and SoapUI import from <i>File | New</i>.</li>
              <li>SOAP and REST requests, tests, property expansion; projects are saved automatically.</li>
              <li>Mock services and Basic, Bearer, Digest and NTLM authentication.</li>
            </ul>
        """.trimIndent()
    }

    // Optional: Plugin signieren (Zertifikat wie beim Runners Bar). Ohne Umgebungsvariablen wird nicht signiert.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    // Für ./gradlew publishPlugin. Token aus der Umgebung oder global aus ~/.gradle/gradle.properties
    // (jetbrainsMarketplaceToken=…, wie beim Runners Bar).
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
            .orElse(providers.gradleProperty("jetbrainsMarketplaceToken"))
    }

    pluginVerification {
        ides {
            platformLocalPath?.let { local(it) }
            // Älteste unterstützte Version: 1.4.0 lief dort nicht (FileEditorManager.Companion, 2026-12-03)
            create(IntelliJPlatformType.PhpStorm, providers.gradleProperty("platformVersion").get())
            // Neueste EAP: Der Marketplace prüft auch neuere Builds und meldet dort Deprecations
            create(IntelliJPlatformType.PhpStorm, providers.gradleProperty("verifyNewestVersion").get())
        }
    }
}

// Release nie gegen die lokale IDE bauen: 1.4.0 war gegen 2026.3 gebaut und lief unter 2026.2 nicht
// (FileEditorManager.Companion, 2026-12-03). Vor dem Veröffentlichen local.properties wegbenennen.
tasks.named("publishPlugin") {
    // Plain value, not the script variable: doFirst must not reference the script (configuration cache).
    val localPlatform = platformLocalPath != null
    doFirst {
        if (localPlatform) throw GradleException(
            "platformLocalPath is set (local.properties): rename local.properties and rebuild against platformVersion before publishing."
        )
    }
}

// Die Oberfläche ist dieselbe wie in der Desktop-App: Vite-Build aus dem LatherIt-Checkout (latheritDir),
// als Ressource unter /latherit-web/ ins Plugin gepackt.
val appDir = layout.projectDirectory.dir(
    localProperties.getProperty("latheritDir") ?: providers.gradleProperty("latheritDir").get()
)

val buildWeb = tasks.register<Exec>("buildWeb") {
    workingDir = appDir.asFile
    commandLine(providers.gradleProperty("npmCommand").get(), "run", "build")
    inputs.dir(appDir.dir("src"))
    inputs.files(appDir.file("index.html"), appDir.file("package.json"), appDir.file("package-lock.json"), appDir.file("vite.config.ts"))
    outputs.dir(appDir.dir("dist"))
}

val webResources = layout.buildDirectory.dir("web")

val copyWeb = tasks.register<Sync>("copyWeb") {
    dependsOn(buildWeb)
    from(appDir.dir("dist"))
    into(webResources.map { it.dir("latherit-web") })
}

sourceSets {
    main {
        resources.srcDir(webResources)
        if (screenshotDir != null) kotlin.srcDir("src/screenshot/kotlin")
    }
}

// Für Screenshots wird das Demo-Projekt an einen neutralen Ort kopiert, damit kein lokaler
// Benutzerpfad im Bild erscheint. Jeder Lauf startet mit dem Zustand aus marketplace/demo-project.
val screenshotProjectDir = "/Users/Shared/latherit-demo"

val prepareScreenshotProject = tasks.register<Sync>("prepareScreenshotProject") {
    from("marketplace/demo-project")
    into(screenshotProjectDir)
}

// Ohne -Pscreenshots bleibt aus dem Build-Cache sonst ein leeres screenshot/-Verzeichnis in den Jars.
tasks.withType<Zip>().configureEach {
    includeEmptyDirs = false
}

tasks.processResources {
    dependsOn(copyWeb)
}

// Apache 2.0 verlangt, dass LICENSE und NOTICE mit dem Plugin verteilt werden.
tasks.jar {
    from(files("LICENSE", "NOTICE")) { into("META-INF") }
}

tasks.runIde {
    if (screenshotDir != null) {
        dependsOn(prepareScreenshotProject)
        args(screenshotProjectDir, "$screenshotProjectDir/shop-api.latherit.yaml")
        jvmArgs("-Dlatherit.screenshots=${file(screenshotDir).absolutePath}")
    } else {
        // ./gradlew runIde -PopenProject=/pfad/zum/projekt öffnet direkt ein Projekt in der Sandbox.
        providers.gradleProperty("openProject").orNull?.let { args(it) }
    }
    // Chromium-DevTools der Sandbox unter http://localhost:9222 (nur zum Entwickeln)
    providers.gradleProperty("cefDebugPort").orNull?.let { jvmArgs("-Dide.browser.jcef.debug.port=$it") }
}
