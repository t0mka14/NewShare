plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "ShareAppNewDemo"

include(":app")
include(":updater")
// The updater's Swing progress window, run on the bundled JRE; embedded in :updater as a resource.
include(":updater-ui")
include(":shared")
// Assembles the §9 install layout and the published release artifacts from :app and :updater.
include(":packaging")
