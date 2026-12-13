plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Resolve shared artwork relative to this library instead of the consuming
// Gradle root so standalone viewer applications can include viewer-common.
val themeSource = layout.projectDirectory.dir("../themes/icon-theme/default theme")
val customIconSource = layout.projectDirectory.dir("../themes/icon-theme/icon/place-category-artwork")
val customIconBases = layout.projectDirectory.dir("../themes/icon-theme/icon/bases")
val fileIconOverrides = layout.projectDirectory.file("../themes/icon-theme/icon/file-icon-overrides.csv")
val themeBuilder = layout.projectDirectory.file("../themes/icon-theme/icon/scripts/build_icon_theme.py")
val themeBuildRoot = layout.buildDirectory.dir("generated/default-icon-theme")
val themePython = providers.gradleProperty("iconThemePython").orElse("python3")
val themeSvgoVersion = providers.exec {
    commandLine(themePython.get(), "-c",
        """
        import shutil
        import subprocess

        svgo = shutil.which("svgo")
        print(subprocess.check_output([svgo, "--version"], text=True).strip() if svgo else "unavailable")
        """.trimIndent())
}.standardOutput.asText.map { it.trim() }
val prepareDefaultIconTheme by tasks.registering(Exec::class) {
    description = "Package the default icon theme directly from its submodule"
    inputs.dir(themeSource.dir("svg"))
    inputs.dir(customIconSource)
    inputs.dir(customIconBases)
    inputs.file(fileIconOverrides)
    inputs.file(themeSource.file("metadata.csv"))
    inputs.file(themeBuilder)
    inputs.file(layout.projectDirectory.file("../themes/icon-theme/icon/scripts/generate_icons.py"))
    inputs.file(layout.projectDirectory.file("../themes/icon-theme/icon/scripts/icon_style.py"))
    inputs.file(layout.projectDirectory.file("../themes/icon-theme/icon/scripts/svg_artwork.py"))
    inputs.file(layout.projectDirectory.file("../themes/icon-theme/icon/scripts/artwork_catalog.py"))
    inputs.file(layout.projectDirectory.file("../themes/icon-theme/icon/scripts/optimize_icons.py"))
    inputs.file(layout.projectDirectory.file("../themes/icon-theme/icon/scripts/svgo.config.cjs"))
    inputs.property("svgoVersion", themeSvgoVersion)
    outputs.dir(themeBuildRoot)
    commandLine(themePython.get(),
        themeBuilder.asFile.absolutePath, "--no-layout", "--compact-aliases",
        "--assets-dir", themeBuildRoot.get().dir("assets").asFile.absolutePath,
        "--kotlin-dir", themeBuildRoot.get().dir("kotlin").asFile.absolutePath,
        "--overlays-dir", themeBuildRoot.get().dir("generated-overlays").asFile.absolutePath)
}

android {
    namespace = "com.infinifolder.viewer.common"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
    sourceSets.getByName("main") {
        assets.srcDir(themeBuildRoot.map { it.dir("assets") })
        java.srcDir(themeBuildRoot.map { it.dir("kotlin") })
    }
}
tasks.named("preBuild").configure { dependsOn(prepareDefaultIconTheme) }
dependencies {
    api("org.infiniforge.libinfinibug:bug-android:0.1.0")
    api("io.github.gretchycat.libinfinicanvas:canvas-android:0.1.0")
    api("io.github.gretchycat.libinfiniscribe:scribe-core:0.1.0")
    api("androidx.core:core:1.15.0")
    api("io.github.gretchycat.libinfinicore:core-android:0.1.0")
    api("io.github.gretchycat.libinfiniselect:select-storage:0.2.6")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// This fixture is read from a declared dependency, never by searching parent checkouts.
tasks.withType<Test>().configureEach {
    val fontFixture = gradle.includedBuild("libinfinicanvas").projectDir
        .resolve("canvas-android/src/main/assets/fonts/cp437.ttf")
    inputs.file(fontFixture)
    systemProperty("infini.fixture.cp437", fontFixture.absolutePath)
}

// App-facing document access is owned by the pinned selector dependency.
val verifyStorageBoundary by tasks.registering(Exec::class) {
    val selector = (System.getProperty("infini.dependencies")?.let(::file)
        ?: rootProject.file("dependencies")).resolve("libinfiniselect")
    commandLine(providers.gradleProperty("iconThemePython").orElse("python3").get(),
        selector.resolve("scripts/check-client-storage.py").absolutePath, rootProject.projectDir.absolutePath)
}
tasks.named("preBuild").configure { dependsOn(verifyStorageBoundary) }
