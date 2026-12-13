import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.kotlin.compose)
}

kotlin { jvmToolchain(17) }

sourceSets.main {

    // Значки и цвета действий — один исходник на два устройства (#849). До этого файл лежал
    // копией в `desktop/ui/BubbleIcons.kt` с припиской «меняется там — переносится сюда»:
    // сторож ловил пропавший ключ, но не ловил разъехавшийся цвет.
    kotlin.srcDir(rootProject.file("core/ui/src/shared/kotlin"))

    // Шрифт — Ubuntu из макета 19.10.2026, один файл на два устройства: лежит в шрифтах телефона
    // (`core/ui/src/main/res/font`), а лицензия к нему — в его `assets/fonts/UFL.txt`. Тем же
    // швом, что звуки ниже: общий файл, а не копия (#650).
    resources.srcDir(rootProject.file("core/ui/src/main/res/font"))
    resources.srcDir(rootProject.file("core/ui/src/main/assets"))

    // Звуки-порталы лежат там же, откуда их берёт телефон: общий файл — общий тембр (#650).
    resources.srcDir(rootProject.file("data/src/main/res/raw"))

    // Зрение страницы — один код OpenCV на телефон и компьютер (#1379): исходник лежит у
    // телефона и собирается обоими, как значки выше.
    kotlin.srcDir(rootProject.file("executors/src/shared/kotlin"))
    resources.srcDir(rootProject.file("executors/src/shared/resources"))
}

/**
 * OpenCV компьютера (#1379). Сборка openpnp несёт нативную библиотеку для семи систем — 110 МБ,
 * а установщику Windows нужна одна. В Point едет копия только с Windows x64; тесты берут
 * полную сборку — им нужна библиотека той машины, где они идут.
 */
val opencvJvm: Configuration by configurations.creating { isTransitive = false }

val opencvForWindows by tasks.registering(Jar::class) {
    archiveFileName.set("opencv-windows-x64.jar")
    destinationDirectory.set(layout.buildDirectory.dir("opencv"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from({ opencvJvm.map { zipTree(it) } }) {
        exclude("nu/pattern/opencv/linux/**", "nu/pattern/opencv/osx/**", "nu/pattern/opencv/windows/x86_32/**")
    }
}

tasks.test {
    // Свой офисный файл вместо фикстуры из дерева (#1251). `point.test.server`/`point.test.pass`
    // пробрасывались рядом, но их не читал ни один тест `:desktop` — проброс убран.
    System.getProperty("point.test.office")?.let { systemProperty("point.test.office", it) }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:flow"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)

    // Плашки действий на ПК рисуются теми же иконками, что и на телефоне (#626-соседнее):
    // общего модуля у Android-UI и Compose Desktop нет, значит набор берётся напрямую.
    implementation(compose.materialIconsExtended)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.pdfbox)

    opencvJvm(libs.opencv.jvm)
    compileOnly(libs.opencv.jvm)
    runtimeOnly(files(opencvForWindows))
    testImplementation(libs.opencv.jvm)

    // Секреты на диске защищаются ключом пользователя Windows (DPAPI, #1095): свой шифр
    // изобретать нельзя, а пароль хранить было бы негде — он лежал бы рядом.
    implementation(libs.jna.platform)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // Окно ПК под тестом (#1056, #1250): что человек читает на экране, берётся из собранного
    // экрана — как на телефоне через Robolectric, — а не из чистой функции рядом с ним и не из
    // факта «композиция не упала». Вид объекта, знание и действие в первом кадре спрашиваются
    // у сцены размером с компакт.
    testImplementation(compose.desktop.uiTestJUnit4)
}

compose.desktop {
    application {
        mainClass = "com.point.desktop.MainKt"
        nativeDistributions {
            targetFormats(
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Exe,
            )
            packageName = "Point"

            // Номер установщика тот же, что у приложения (#886). Раньше здесь стояло 3.0.0,
            // а Point в настройках говорил 0.3.0 — одна сборка под двумя номерами.
            packageVersion = providers.gradleProperty("pointVersion").get()

            vendor = "Point"

            description = "Point for PC - share from your phone, act instantly"

            windows {
                iconFile.set(project.file("src/main/resources/point.ico"))
                menu = true
                shortcut = true

                // Своим именем, а не «Unknown». Без этого jpackage кладёт ярлык в папку меню
                // «Пуск» с таким названием — и человек ищет Point там, где написано, что
                // программа неизвестна.
                menuGroup = "Point"

                // Один и тот же продукт от версии к версии. Без этого номера Windows не
                // видит в новом установщике обновление старого: установка упирается в
                // «уже установлено» (1638), и прежний Point приходится сносить руками.
                upgradeUuid = "6f2b1c34-4d5e-4a7b-9c81-2f0a5e7d3b64"
            }
        }
    }
}

/**
 * Версия и дата сборки — в самой сборке (#822). Живой случай: у человека стоял Point от
 * 6 августа, действие приехало 10-го, и падение выглядело загадкой. Теперь «у меня старое»
 * видно в настройках окна, не спрашивая никого.
 */
val buildInfoDir = layout.buildDirectory.dir("generated/source/buildinfo")

val generateBuildInfo by tasks.registering {
    val version = providers.gradleProperty("pointVersion").get()
    val out = buildInfoDir
    inputs.property("version", version)
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile.resolve("com/point/desktop").apply { mkdirs() }
        val day = SimpleDateFormat("yyyy-MM-dd").format(Date())
        val text = buildString {
            appendLine("package com.point.desktop")
            appendLine()
            appendLine("/** Что за сборка сейчас работает (#822). */")
            appendLine("object BuildInfo {")
            appendLine("    const val VERSION: String = \"" + version + "\"")
            appendLine("    const val BUILT_ON: String = \"" + day + "\"")
            appendLine("}")
        }
        dir.resolve("BuildInfo.kt").writeText(text)
    }
}

kotlin.sourceSets["main"].kotlin.srcDir(buildInfoDir)

tasks.named("compileKotlin") { dependsOn(generateBuildInfo) }

tasks.register<JavaExec>("fontSample") {
    group = "verification"
    description = "Показывает варианты сглаживания шрифтов рядом (#590)"
    mainClass.set("com.point.desktop.FontSampleKt")
    classpath = sourceSets["test"].runtimeClasspath
}

/**
 * Установщик сам закрывает работающий Point перед заменой файлов (#1408): иначе Windows
 * откладывает удаление занятых jar до перезагрузки, и после неё Point не запускается. Как и
 * почему правится готовый MSI — в самом скрипте.
 */
tasks.matching { it.name == "packageMsi" || it.name == "packageReleaseMsi" }.configureEach {
    // Capture a plain File in the task action, never the Kotlin build script instance.
    val script = project.layout.projectDirectory.file("msi/close-point-before-upgrade.ps1").asFile
    inputs.file(script)
    doLast {
        val packages = outputs.files.asFileTree.matching { include("**/*.msi") }.files
        check(packages.isNotEmpty()) { "No MSI output to patch (#1408)" }
        packages.forEach { msi ->
            val run = ProcessBuilder(
                "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-File", script.absolutePath, "-Msi", msi.absolutePath,
            ).inheritIO().start()
            check(run.waitFor() == 0) { "Не удалось научить ${msi.name} закрывать Point (#1408)" }
            logger.lifecycle("Point MSI close action installed: ${msi.name}")
        }
    }
}
