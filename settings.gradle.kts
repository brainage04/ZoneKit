pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "ZoneKit"
include(":zones-core", ":zones-android", ":focusblock-shared", ":focusblock-app", ":focusblock-desktop")
