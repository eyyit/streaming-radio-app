// Plugin versions are pinned centrally in settings.gradle.kts.
// Resolve both plugins here for application modules without applying them to the root.
plugins {
    id("com.android.application") apply false
    id("org.jetbrains.kotlin.android") apply false
}
