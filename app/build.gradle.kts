import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// Стук уведомлением (#817). Настройки Firebase в открытом репозитории не лежат, поэтому
// плагин применяется, только если файл рядом. Библиотека подключена всегда — код от неё
// собирается у любого, — а без настроек Firebase просто не поднимается, и Point работает
// как раньше: просьба компьютера разбирается, когда человек откроет Point сам.
if (file("google-services.json").exists()) {
    apply(plugin = libs.plugins.google.services.get().pluginId)
}

// Номер сборки выводится из версии (#1470). Play принимает сборку, только если номер больше
// прежнего, а набранный числом он стоял на 3 от 0.3.0 до 0.3.7: второе обновление закрытого
// теста упёрлось бы в отказ. Бамп версии теперь двигает и номер: 0.3.7 → 3007.
val pointVersion = providers.gradleProperty("pointVersion").get()
val pointVersionCode = pointVersion.substringBefore('-').split('.').map(String::toInt)
    .let { (major, minor, patch) ->
        require(minor < 1000 && patch < 1000) {
            "pointVersion=$pointVersion: минор и патч до 999, иначе номер сборки повторится"
        }
        major * 1_000_000 + minor * 1_000 + patch
    }

android {
    namespace = "com.point"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        // Пакет в Google Play — `app.leerio.point` (решение владельца 2026-11-26): `com.point` и
        // `com.point.app` там заняты чужими приложениями. Пакеты кода остаются `com.point`
        // (`namespace` выше). Прежние сборки `com.point` встают рядом отдельным приложением.
        applicationId = "app.leerio.point"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()

        versionCode = pointVersionCode
        versionName = pointVersion

        // 32-битный ARM — ради штатных магнитол и недорогих планшетов (владелец 27.11.2026:
        // «давай поставим point на магнитолу»; магнитола Subaru — RK3326, система 32-битная,
        // и сборка только под arm64 на неё не вставала). Каждому устройству Play отдаёт
        // библиотеки только его ABI, так что вес загрузки у остальных не растёт.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    val localProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val releaseStore = localProps.getProperty("RELEASE_STORE_FILE")?.let { rootProject.file(it) }

    signingConfigs {
        if (releaseStore != null && releaseStore.exists()) {
            create("release") {
                storeFile = releaseStore
                storePassword = localProps.getProperty("RELEASE_STORE_PASSWORD")
                keyAlias = localProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = localProps.getProperty("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {

            // Эмулятор — x86_64, и arm64-библиотеку он тянет через трансляцию. Движок
            // распознавания на ней падает ещё при загрузке, в своей инициализации CPU,
            // и уносит процесс целиком. Отладочной сборке нужен родной для машины ABI,
            // иначе локальную проверку чтения провести негде (#747).
            ndk { abiFilters += "x86_64" }
        }

        release {

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }

        create("dogfood") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }

        // Своя сборка владельца: dogfood с ключами моделей (их подставляет :data). Подпись та же,
        // поэтому встаёт поверх dogfood и ничего не стирает. Никуда не выкладывается.
        create("personal") {
            initWith(getByName("dogfood"))
            matchingFallbacks.clear()
            matchingFallbacks += listOf("dogfood", "release")
        }
    }

    buildFeatures {
        compose = true

        // Тип сборки читается в рантайме: режим YOLO приходит включённым только в debug —
        // на машине разработчика, — а dogfood с лендинга и релиз спрашивают согласие
        // (#795, #1265).
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    // Мёртвый вес (#539): pdfbox тянет Bouncy Castle ради зашифрованных PDF, а с ним — таблицы
    // постквантовых схем (Picnic, SIKE), ~8 МБ, которыми Point не пользуется. Классы R8 и так
    // выбрасывает; таблицы — ресурсы, и их приходится исключать руками.
    packaging {
        resources {
            excludes += "org/bouncycastle/pqc/**"
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    implementation(project(":core:model"))
    implementation(project(":core:flow"))
    implementation(project(":core:ui"))
    implementation(project(":data"))
    implementation(project(":executors"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // Point не пишет ни одного Worker — WorkManager приходит транзитивно с ML Kit, и
    // приходит версией 2.7.0 от 2021 года: она старше и Android 14 с его правилами о
    // foreground-сервисах, и targetSdk, под который Point собирается. Библиотека, живущая
    // в приложении, но не знающая правил его целевой системы, — это отложенный отказ на
    // чужой стороне. Зависимость объявлена явно только ради версии.
    implementation(libs.androidx.work.runtime)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    testDebugImplementation(libs.robolectric)
    testDebugImplementation(platform(libs.androidx.compose.bom))
    testDebugImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
