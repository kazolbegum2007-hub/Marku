// Makru live preview engine (ByteLoom Labs), step 1.
// Separate module so upstream Code on the Go merges stay clean.
// compileSdk/minSdk/flavors/Java version come from the root project's
// configureAndroidModule, like every other Android library module here.
// No third-party dependencies.
plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "com.byteloomlabs.makru.preview"

	sourceSets {
		getByName("main") {
			java.srcDirs("preview-api/src", "preview-host/src")
			assets.srcDirs("src/main/assets")
			manifest.srcFile("AndroidManifest.xml")
		}
	}
}
