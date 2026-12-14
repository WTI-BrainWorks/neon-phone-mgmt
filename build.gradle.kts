// AGP 9 compiles Kotlin itself (built-in Kotlin), so there is no kotlin-android
// plugin here. The Kotlin version is the one that AGP brings: no override, so
// an AGP update is the only version change to make and to test.

plugins {
    id("com.android.application") version "9.5.3" apply false
}
