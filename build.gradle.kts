plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()

// -----------------------------------------------------------------------------
// Plugin version resolution.
//
// The git tag is the source of truth for RELEASED versions: .github/workflows/
// release.yml computes the next version from the latest v* tag and injects it via
// -PpluginVersion. So that a LOCAL build never stamps a stale, already-released
// number (the old static gradle.properties default), the version is resolved in
// this order:
//
//   1. -PpluginVersion=<x>     explicit override — the release workflow passes this → used verbatim.
//   2. latest v* git tag       local dev build → the next PATCH as a -SNAPSHOT, e.g. tag v1.0.3
//                              → 1.0.4-SNAPSHOT (clearly ahead of the last release, never colliding
//                              with a published version).
//   3. pluginVersionFallback   git/tags unavailable (shallow clone, source tarball) → the static
//                              base version from gradle.properties.
//
// Note: with the configuration cache on, the derived (2) value is cached until the CC
// entry is invalidated (build-script/gradle.properties change, or a new tag after
// `--no-configuration-cache`). The release build passes both -PpluginVersion and
// --no-configuration-cache, so releases are always exact.
// -----------------------------------------------------------------------------
val resolvedPluginVersion: String = run {
    // (1) `providers.gradleProperty("pluginVersion")` resolves a -P override even though the
    // key is intentionally absent from gradle.properties; it is null for a plain local build.
    val explicit = providers.gradleProperty("pluginVersion").orNull
    if (!explicit.isNullOrBlank()) {
        explicit
    } else {
        val fallback = providers.gradleProperty("pluginVersionFallback").get()
        // (2) Latest v* tag by descending version order. runCatching swallows a missing git /
        // non-repo checkout so the build still works from a tarball.
        val latestTag = runCatching {
            providers.exec {
                commandLine("git", "tag", "--list", "v*", "--sort=-v:refname")
            }.standardOutput.asText.get()
                .lineSequence()
                .map(String::trim)
                .firstOrNull { it.isNotEmpty() }
        }.getOrNull()

        if (latestTag.isNullOrBlank()) {
            fallback // (3)
        } else {
            val base = latestTag.removePrefix("v")
            val parts = base.split(".")
            val patch = parts.getOrNull(2)?.toIntOrNull()
            if (parts.size == 3 && patch != null) {
                "${parts[0]}.${parts[1]}.${patch + 1}-SNAPSHOT"
            } else {
                // Unexpected tag shape (not MAJOR.MINOR.PATCH): still mark it a snapshot.
                "$base-SNAPSHOT"
            }
        }
    }
}
version = resolvedPluginVersion

// javaVersion in gradle.properties is the authoritative compile target (sinceBuild=241 → 17).
kotlin {
    jvmToolchain(providers.gradleProperty("javaVersion").get().toInt())
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "com.swaroop.excalidraw.plugin"
        name = "Excalidraw"
        version = resolvedPluginVersion

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            // Open-ended upper bound: the plugin uses stable platform APIs, so don't cap
            // the IDE build. Prevents "incompatible with build NNN" errors when the IDE is
            // upgraded (e.g. WS-261). Set a concrete pluginUntilBuild only if a future
            // platform change requires it.
            untilBuild = provider { null }
        }
    }

    // buildSearchableOptions launches a headless IDE to pre-index the Settings UI for
    // search. It is optional (the plugin is fully functional without it) and crashes on
    // recent JetBrains Runtimes (ClassNotFoundException: MultiRoutingFileSystemProvider),
    // which broke plain `./gradlew buildPlugin`. Disable it so the documented build works
    // out of the box, locally and in CI, without needing -x buildSearchableOptions.
    buildSearchableOptions = false
}

val localIdePath: String? = providers.gradleProperty("localIdePath").orNull
    ?: run {
        // Auto-detect a local JetBrains IDE when localIdePath is not explicitly set.
        // Uses whichever IDE version is installed locally. Falls back to the
        // configured platformVersion (2026.1) when no local IDE is found.
        val home = System.getenv("HOME") ?: ""
        listOf(
            // macOS — standard install paths
            "/Applications/WebStorm.app/Contents",
            "/Applications/IntelliJ IDEA CE.app/Contents",
            "/Applications/IntelliJ IDEA.app/Contents",
            "/Applications/PyCharm CE.app/Contents",
            "/Applications/PyCharm.app/Contents",
            "/Applications/Rider.app/Contents",
            "/Applications/GoLand.app/Contents",
            "/Applications/CLion.app/Contents",
            "/Applications/PhpStorm.app/Contents",
            // macOS — Toolbox-managed installs
            "$home/Library/Application Support/JetBrains/WebStorm",
            "$home/Library/Application Support/JetBrains/IntelliJIdea",
            "$home/Library/Application Support/JetBrains/IntelliJIdeaCE",
            // Linux — snap and Toolbox
            "$home/snap/jetbrains-webstorm/current",
            "$home/snap/jetbrains-intellij-idea-ce/current",
            "$home/.local/share/JetBrains/WebStorm",
            // Windows (for WSL/cross-platform)
            "C:/Program Files/JetBrains/WebStorm",
            "C:/Program Files/JetBrains/IntelliJ IDEA",
        ).firstOrNull { c ->
            file(c).isDirectory && file("$c/bin").isDirectory
        }
    }

dependencies {
    intellijPlatform {
        if (localIdePath != null) {
            // Offline / local IDE build. macOS: pass the Contents/ directory explicitly
            // because the plugin does not resolve the macOS app-bundle layout automatically.
            local(localIdePath)
        } else {
            webstorm(providers.gradleProperty("platformVersion").get())
        }
        // JCEF is provided by the bundled Web Browser (JCEF) plugin since 2026.2; without
        // this dependency the org.cef.* classes are missing from the compile classpath.
        bundledPlugin("com.intellij.modules.jcef")
    }

    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// buildWebBundle: installs npm dependencies and produces the Excalidraw web bundle
// into src/main/resources/webview/ (via webpack output path in webpack.config.js).
// AD-2: the bundle is loaded by JCEF via a custom excalidraw:// scheme — no remote URL.
// Uses sh -c so that '&&' is interpreted by the shell on POSIX systems (macOS/Linux).
// npm ci requires package-lock.json; npm install bootstraps it on first run.
val buildWebBundle = tasks.register<Exec>("buildWebBundle") {
    group = "build"
    description = "Install npm deps and build Excalidraw web bundle into src/main/resources/webview/."
    workingDir = file("excalidraw-bundle")
    commandLine(
        "sh", "-c",
        "if [ -f package-lock.json ]; then npm ci; else npm install; fi && npm run build"
    )
    inputs.files(fileTree("excalidraw-bundle/src"))
    inputs.file("excalidraw-bundle/package.json")
    inputs.file("excalidraw-bundle/webpack.config.js")
    outputs.dir("src/main/resources/webview")
}

// testWebBundle: runs the web bundle's Vitest unit tests (excalidraw-bundle/src/*.test.js),
// which pin the JS side of the Kotlin<->JS bridge contract. Runs as part of `test`.
// Depends on buildWebBundle so node_modules is installed (npm ci) first.
val testWebBundle = tasks.register<Exec>("testWebBundle") {
    group = "verification"
    description = "Run the Excalidraw web bundle's Vitest unit tests."
    dependsOn(buildWebBundle)
    workingDir = file("excalidraw-bundle")
    commandLine("sh", "-c", "npm test")
    inputs.files(fileTree("excalidraw-bundle/src"))
    inputs.file("excalidraw-bundle/package.json")
    // Marker output so Gradle can skip the task when nothing changed.
    val marker = layout.buildDirectory.file("test-results/web-bundle.ok")
    outputs.file(marker)
    doLast { marker.get().asFile.apply { parentFile.mkdirs(); writeText("ok") } }
}

tasks {
    // processResources depends on buildWebBundle so that the web assets are bundled
    // before they are copied into the plugin jar.
    named("processResources") {
        dependsOn(buildWebBundle)
    }

    // Same local-IDE nio-fs.jar bootclasspath workaround as the test task, so
    // `./gradlew runIde` also works against a local macOS IDE bundle (localIdePath).
    // No effect on CI (localIdePath is null there).
    named<JavaExec>("runIde") {
        if (localIdePath != null) {
            jvmArgs("-Xbootclasspath/a:$localIdePath/lib/nio-fs.jar")
        }
    }

    test {
        dependsOn(testWebBundle)
        useJUnitPlatform()
        systemProperty("user.dir", projectDir.absolutePath)

        // When using a local macOS IDE bundle, the IntelliJ Platform Gradle Plugin v2 computes
        // the nio-fs.jar bootclasspath without the Contents/ segment (plugin bug).
        // Apply the correct path only when localIdePath is set.
        if (localIdePath != null) {
            jvmArgs("-Xbootclasspath/a:$localIdePath/lib/nio-fs.jar")
        }
    }
}
