// Makru AI agent (ByteLoom Labs), step 2.
// Separate module so upstream Code on the Go merges stay clean, same as
// :makru-preview. compileSdk/minSdk/flavors/Java version come from the root
// project's configureAndroidModule, like every other Android library module
// here. No third-party dependencies: provider HTTP, tools, agent loop, UI and
// Keystore-backed settings are all plain Java/Android APIs.
plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "com.byteloomlabs.makru.agent"

	sourceSets {
		getByName("main") {
			java.srcDirs("src/main/java")
			manifest.srcFile("AndroidManifest.xml")
		}
	}
}

dependencies {
	// Unit tests only: real org.json (android.jar's is a runtime stub) + JUnit4
	// (catalog: org-json, tests-junit).
	testImplementation(libs.org.json)
	testImplementation(libs.tests.junit)
}
