import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun prop(key: String, default: String = "") = "\"${localProps.getProperty(key, default)}\""

// Ключи моделей и адрес relay из local.properties (он в .gitignore). Попадают только в сборки,
// которые никому не раздаются: debug и personal. Релиз и dogfood уходят людям — в них пусто.
val secretProps = listOf(
    "GEMINI_API_KEY", "RELAY_URL", "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "OPENROUTER_API_KEY",
    "GROQ_API_KEY", "MISTRAL_API_KEY", "CEREBRAS_API_KEY", "SAMBANOVA_API_KEY", "ZHIPU_API_KEY",
    "OCRSPACE_API_KEY", "CLOUDFLARE_API_KEY", "CLOUDFLARE_ACCOUNT_ID", "MODELSCOPE_API_KEY",
    "NVIDIA_API_KEY", "OVH_API_KEY", "COHERE_API_KEY",
)

android {
    namespace = "com.point.data"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()

        buildConfigField("String", "GEMINI_API_KEY", "\"\"")

        buildConfigField("String", "RELAY_URL", "\"\"")

        buildConfigField("String", "GEMINI_MODELS", prop("GEMINI_MODELS", "gemini-flash-latest,gemini-flash-lite-latest"))

        buildConfigField("String", "ANTHROPIC_API_KEY", "\"\"")
        buildConfigField("String", "ANTHROPIC_BASE_URL", prop("ANTHROPIC_BASE_URL", "https://api.anthropic.com"))
        buildConfigField("String", "CLAUDE_MODEL", prop("CLAUDE_MODEL", "claude-opus-5-5"))

        buildConfigField("String", "OPENAI_API_KEY", "\"\"")
        buildConfigField("String", "OPENAI_BASE_URL", prop("OPENAI_BASE_URL", "https://api.openai.com/v1"))
        buildConfigField("String", "OPENAI_MODELS", prop("OPENAI_MODELS", "gpt-4o-mini"))

        buildConfigField("String", "OPENROUTER_API_KEY", "\"\"")
        buildConfigField("String", "OPENROUTER_BASE_URL", prop("OPENROUTER_BASE_URL", "https://openrouter.ai/api/v1"))
        buildConfigField("String", "OPENROUTER_MODELS", prop("OPENROUTER_MODELS", "nvidia/nemotron-3.5-super-vl:free,google/gemma-4-26b-a4b-it:free,google/gemma-4-31b-it:free"))
        buildConfigField("String", "GROQ_API_KEY", "\"\"")
        buildConfigField("String", "GROQ_BASE_URL", prop("GROQ_BASE_URL", "https://api.groq.com/openai/v1"))

        buildConfigField("String", "GROQ_MODELS", prop("GROQ_MODELS", "qwen/qwen3.8-27b,openai/gpt-oss-120b"))

        buildConfigField("String", "GROQ_WHISPER_MODEL", prop("GROQ_WHISPER_MODEL", "whisper-large-v3-turbo"))
        buildConfigField("String", "MISTRAL_API_KEY", "\"\"")
        buildConfigField("String", "MISTRAL_BASE_URL", prop("MISTRAL_BASE_URL", "https://api.mistral.ai/v1"))

        buildConfigField("String", "MISTRAL_MODELS", prop("MISTRAL_MODELS", "pixtral-12b-2409,mistral-medium-latest,mistral-small-latest"))
        buildConfigField("String", "CEREBRAS_API_KEY", "\"\"")
        buildConfigField("String", "CEREBRAS_BASE_URL", prop("CEREBRAS_BASE_URL", "https://api.cerebras.ai/v1"))

        buildConfigField("String", "CEREBRAS_MODELS", prop("CEREBRAS_MODELS", "gpt-oss-120b,gemma-4-31b"))

        buildConfigField("String", "SAMBANOVA_API_KEY", "\"\"")
        buildConfigField("String", "SAMBANOVA_BASE_URL", prop("SAMBANOVA_BASE_URL", "https://api.sambanova.ai/v1"))
        buildConfigField("String", "SAMBANOVA_MODELS", prop("SAMBANOVA_MODELS", "gemma-4-31B-it"))

        buildConfigField("String", "ZHIPU_API_KEY", "\"\"")
        buildConfigField("String", "ZHIPU_BASE_URL", prop("ZHIPU_BASE_URL", "https://api.z.ai/api/paas/v4"))
        buildConfigField("String", "ZHIPU_MODELS", prop("ZHIPU_MODELS", "glm-4.6v-flash"))

        // Workers AI живёт под номером аккаунта: адрес собирается из него, поэтому без
        // номера провайдера нет, даже если ключ задан.
        buildConfigField("String", "CLOUDFLARE_API_KEY", "\"\"")
        buildConfigField("String", "CLOUDFLARE_ACCOUNT_ID", "\"\"")
        buildConfigField("String", "CLOUDFLARE_BASE_URL", prop("CLOUDFLARE_BASE_URL", "https://api.cloudflare.com/client/v4/accounts"))
        buildConfigField("String", "CLOUDFLARE_MODELS", prop("CLOUDFLARE_MODELS", "@cf/mistralai/mistral-small-3.1-24b-instruct,@cf/meta/llama-3.3-70b-instruct-fp8-fast"))

        // Каталог NVIDIA говорит по OpenAI-протоколу; крупные модели поднимаются по запросу
        // и первый ответ может ждать минуту, мелкие отвечают сразу.
        buildConfigField("String", "NVIDIA_API_KEY", "\"\"")
        buildConfigField("String", "NVIDIA_BASE_URL", prop("NVIDIA_BASE_URL", "https://integrate.api.nvidia.com/v1"))
        buildConfigField("String", "NVIDIA_MODELS", prop("NVIDIA_MODELS", "nvidia/nemotron-3.5-super-vl-120b-a12b,nvidia/nemotron-3-ultra-550b-a55b"))

        // Домен важен: .cn отвечает на токен 401, международный .ai — работает.
        buildConfigField("String", "MODELSCOPE_API_KEY", "\"\"")
        buildConfigField("String", "MODELSCOPE_BASE_URL", prop("MODELSCOPE_BASE_URL", "https://api-inference.modelscope.ai/v1"))
        buildConfigField("String", "MODELSCOPE_MODELS", prop("MODELSCOPE_MODELS", "Qwen/Qwen3.8-27B,OpenGVLab/InternVL3_5-241B-A28B"))

        // Cohere — OpenAI-совместимый адрес и модели те же, что в «Ключах AI» (AiProviders.kt).
        buildConfigField("String", "COHERE_API_KEY", "\"\"")
        buildConfigField("String", "COHERE_BASE_URL", prop("COHERE_BASE_URL", "https://api.cohere.ai/compatibility/v1"))
        buildConfigField("String", "COHERE_MODELS", prop("COHERE_MODELS", "command-a-vision-07-2025,command-a-03-2025"))


        buildConfigField("String", "OVH_API_KEY", "\"\"")
        buildConfigField("String", "OVH_BASE_URL", prop("OVH_BASE_URL", "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1"))
        buildConfigField("String", "OVH_MODEL", prop("OVH_MODEL", "Qwen2.5-VL-72B-Instruct"))

        buildConfigField("String", "OCRSPACE_API_KEY", "\"\"")
        buildConfigField("String", "OCRSPACE_URL", prop("OCRSPACE_URL", "https://api.ocr.space/parse/image"))
    }

    buildTypes {
        debug {
            secretProps.forEach { buildConfigField("String", it, prop(it)) }
        }

        create("dogfood") {
            initWith(getByName("release"))
            buildConfigField("String", "RELAY_URL", prop("RELAY_URL"))
        }

        // Своя сборка владельца с ключами (11.12.2026: ключи «встраивать в мою сборку, которая
        // для меня»). Как dogfood, но с ключами из local.properties. Не выкладывается:
        // publish-dogfood.sh собирает и сканирует только dogfood.
        create("personal") {
            initWith(getByName("dogfood"))
            matchingFallbacks += listOf("dogfood", "release")
            secretProps.forEach { buildConfigField("String", it, prop(it)) }
        }
    }

    // Своё чтение на устройстве — только в тех сборках, где его меряют (#747, решение
    // владельца «только в dogfood, пока не померяем»): модели и распознаватель лежат
    // отдельно и в релиз не попадают.
    sourceSets {
        listOf("debug", "dogfood", "personal").forEach { variant ->
            getByName(variant) {
                kotlin.srcDir("src/localOcr/kotlin")
                assets.srcDir("src/localOcr/assets")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":core:model"))
    api(project(":core:flow"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.pdfbox.android)
    implementation(libs.commons.compress)
    implementation(libs.tukaani.xz)
    implementation(libs.junrar)
    implementation(libs.tesseract4android)
    debugImplementation(libs.onnxruntime)
    "dogfoodImplementation"(libs.onnxruntime)
    "personalImplementation"(libs.onnxruntime)
    implementation(libs.mlkit.entity.extraction)
    implementation(libs.mlkit.barcode)
    implementation(libs.mlkit.subject.segmentation)
    implementation(libs.mlkit.translate)
    implementation(libs.mlkit.language.id)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.zxing.core)
    implementation(libs.androidx.security.crypto)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json)
}
