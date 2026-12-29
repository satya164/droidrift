import com.android.ide.common.vectordrawable.Svg2Vector

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "org.satya164.droidrift"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.satya164.droidrift"
        minSdk = 33
        targetSdk = 37
        versionCode = System.getenv("BUILD_NUMBER")?.toInt() ?: 1
        versionName = "1.0"
    }

    signingConfigs {
        val keystore = System.getenv("ANDROID_KEYSTORE_FILE")

        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = "droidrift"
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.material3)
    implementation(libs.activity.compose)
    implementation(libs.code.scanner)
}

androidComponents {
    onVariants { variant ->
        val generateIcons = tasks.register<GenerateIcons>("generate${variant.name.replaceFirstChar(Char::uppercase)}Icons") {
            iconsDirectory = rootProject.layout.projectDirectory.dir("../assets/icons")
            appIconConfig = rootProject.layout.projectDirectory.file("../macos/DroidRift/AppIcon.icon/icon.json")
        }

        variant.sources.res?.addGeneratedSourceDirectory(generateIcons, GenerateIcons::outputDirectory)
    }
}

abstract class GenerateIcons : DefaultTask() {
    @get:InputDirectory
    abstract val iconsDirectory: DirectoryProperty

    @get:InputFile
    abstract val appIconConfig: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val drawable = outputDirectory.dir("drawable").get().asFile

        drawable.mkdirs()

        val content = { name: String ->
            val svg = iconsDirectory.file(name).get().asFile.readText()
            val match = Regex("<svg[^>]*>(.*)</svg>", RegexOption.DOT_MATCHES_ALL).find(svg)

            requireNotNull(match) { "$name has no <svg> element" }.groupValues[1]
        }

        val white = { svg: String ->
            Regex("""(fill|stroke)="(?!none)[^"]*"""").replace(svg, "$1=\"#FFFFFF\"")
        }

        val convert = { name: String, viewBox: String, size: Int, body: String ->
            val svg = temporaryDir.resolve("$name.svg")

            svg.writeText("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="$viewBox" width="$size" height="$size">$body</svg>""")

            val errors = drawable.resolve("$name.xml").outputStream().use {
                Svg2Vector.parseSvgToXml(svg.toPath(), it)
            }

            if (errors.isNotEmpty()) {
                throw GradleException("Failed to convert $name: $errors")
            }
        }

        convert("ic_notification", "-3 -1.36 20 20", 24, white(content("status.svg")))

        convert("ic_launcher_foreground", "0 0 108 108", 108, content("app-board.svg") + content("app-droid.svg"))
        convert("ic_launcher_monochrome", "0 0 108 108", 108, white(content("app-board-mono.svg") + content("app-droid.svg")))

        val stop = """"extended-srgb:([\d.]+),([\d.]+),([\d.]+),[\d.]+""""
        val gradient = Regex(""""linear-gradient"\s*:\s*\[\s*$stop\s*,\s*$stop""").find(appIconConfig.get().asFile.readText())
        val channels = requireNotNull(gradient) { "The app icon config has no linear gradient fill" }.groupValues.drop(1).map(String::toDouble)
        val color = (0..2).joinToString("") { "%02X".format(Math.round((channels[it] + channels[it + 3]) / 2 * 255)) }

        drawable.resolve("ic_launcher_background.xml").writeText(
            """
            <vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
                <path android:fillColor="#FF$color" android:pathData="M0,0 H108 V108 H0 Z" />
            </vector>
            """.trimIndent()
        )
    }
}
